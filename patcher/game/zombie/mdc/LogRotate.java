package zombie.mdc;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;

import zombie.core.logger.LoggerManager;
import zombie.core.logger.ZLogger;
import zombie.debug.DebugLog;

/**
 * W130 紀錄檔寫滿時留舊檔（2026-12-23；docs/patches.md 2em）。
 *
 * <p><b>原版</b>：{@code ZLogger.checkSizeUnsafe} 每寫一行看一次檔案大小，超過 10,000 KB 就用同一個檔名清空重開，不留備份，前半場的紀錄全沒了。
 * {@code Logs} 底下每個 {@code .txt}（cmd、chat、admin、user、DebugLog-server、MOD 的 writeLog…）都走這一段。
 *
 * <p><b>做法</b>：滿了才呼叫的 {@code recreateLogFileUnsafe()} 改道 {@link #roll}。先把整個檔複製成 {@code 原檔名.1}（.2、.3…，1 最舊）；再用「接在後面寫」的方式開一個新串流換上去，
 * 才把原檔截短成 0、關掉舊串流。手上隨時有一個寫得進去的串流，哪一步失敗都接著寫同一個檔，一行不丟。原版是先關舊的再開新的，新的開不起來，之後的紀錄就都不見。
 * 用複製而不是改名，Windows 與 Linux 走同一條路，目前的檔名也不變。段檔接在 {@code .txt} 後面：每個 logger 的檔名都以 {@code .txt} 結尾，什麼名稱都撞不到段檔。
 *
 * <p><b>上限</b>：每次開服 cmd 5 段、DebugLog-server 5 段、其他名稱合計 10 段，一份用完不影響另外兩份。用完就只截短：最早的段留著，不刪任何留好的檔。可用磁碟不足 2 GB 不留段。
 * 不成的那個檔 30 秒後再試，那時已超過兩倍（20,000 KB）就不留、直接截短，所以一段最多約 20 MB。
 *
 * <p>呼叫者持有那個 {@code ZLogger} 的鎖。這裡同一時間只處理一個檔，別的檔這時也滿了就先接著寫，不等；也不在裡面寫 log（DebugLog 自己就是 ZLogger）：訊息排隊，
 * 由 {@link MainLoopWatchdog#tick} 印。同一個檔被兩個 ZLogger 開著（不分大小寫的檔案系統、清理後同名）是原版就會互相清掉的情況，這裡不處理。
 * kill switch {@code -Dmdc.logRotate=on|off}，預設 on；off 呼叫原版那個方法。
 */
public final class LogRotate {
    static final boolean ON = parse(System.getProperty("mdc.logRotate"));
    /** 原版的門檻（KB）。 */
    private static final long FULL_KB = 10_000;
    /** 三份額度：0＝cmd、1＝DebugLog-server、2＝其他合計。 */
    private static final int[] QUOTA = {5, 5, 10};
    private static final long RETRY_NS = 30_000_000_000L;
    private static final String TAG = "[MinidoracatJavaPatch][LogRotate] ";
    /** 原版的私有成員；名稱與型別由 SmokeCheck 鎖，遊戲 jar 不同時 agent 整包不啟用。 */
    private static final VarHandle FILE;
    private static final VarHandle STREAMS;
    private static final VarHandle STREAM;
    private static final MethodHandle RECREATE;

    /** 有人正在處理某個檔；{@link #used}、{@link #retryAt} 只在拿到它的時候讀寫。 */
    static final AtomicBoolean busy = new AtomicBoolean();
    static final int[] used = new int[3];
    /** 失敗過的檔什麼時候可以再試；一個檔失敗不拖住別的檔。 */
    static final HashMap<File, Long> retryAt = new HashMap<>();
    /** 可用磁碟至少留這麼多；測試會改。 */
    static long reserve = 2L << 30;
    static final ArrayBlockingQueue<String> notes = new ArrayBlockingQueue<>(32);

    static {
        try {
            MethodHandles.Lookup in = MethodHandles.privateLookupIn(ZLogger.class, MethodHandles.lookup());
            Class<?> streams = in.findClass("zombie.core.logger.ZLogger$OutputStreams");
            FILE = in.findVarHandle(ZLogger.class, "file", File.class);
            STREAMS = in.findVarHandle(ZLogger.class, "outputStreams", streams);
            STREAM = in.findVarHandle(streams, "file", PrintStream.class);
            RECREATE = in.findVirtual(ZLogger.class, "recreateLogFileUnsafe", MethodType.methodType(void.class));
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
        notes.offer("mode=" + (ON ? "on" : "off") + "（-Dmdc.logRotate=on|off）");
    }

    private LogRotate() {}

    static boolean parse(String raw) {
        String s = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        return !s.equals("off") && !s.equals("0");
    }

    /** 取代 {@code checkSizeUnsafe} 裡的 {@code recreateLogFileUnsafe()}：原版已經判斷過檔案超過 10,000 KB。 */
    public static void roll(ZLogger log) throws Throwable {
        if (!ON) {
            RECREATE.invoke(log);   // 原版的例外照樣往外丟
            return;
        }
        if (!busy.compareAndSet(false, true)) {
            return;
        }
        try {
            rotate(log);
        } finally {
            busy.set(false);
        }
    }

    private static void rotate(ZLogger log) {
        File file = (File) FILE.get(log);
        Long again = retryAt.get(file);
        if (again != null && System.nanoTime() - again < 0) {
            return;
        }
        long size = file.length();
        int pool = 2;
        Path part = null;
        PrintStream spare = null;   // 最後要關掉的那一個
        try {
            pool = file.equals(new File(LoggerManager.getLogFilePath("cmd"))) ? 0
                    : file.equals(new File(LoggerManager.getLogFilePath("DebugLog-server"))) ? 1 : 2;
            boolean small = size / 1024L <= 2 * FULL_KB;
            String done = " emptied after " + size + " bytes (" + (small ? "all " + QUOTA[pool] + " copies used)" : "could not keep a copy)");
            if (small && used[pool] < QUOTA[pool]) {
                if (file.getUsableSpace() - size < reserve) {
                    throw new IOException("only " + file.getUsableSpace() + " bytes free");
                }
                int k = 99;
                while (k > 0 && !new File(file.getPath() + "." + k).exists()) {
                    k--;
                }
                Path next = Path.of(file.getPath() + "." + (k + 1));
                OutputStream out = Files.newOutputStream(next, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
                part = next;   // 真的是自己建的，失敗才可以刪；已經有同名的，上一行就丟例外、不動它
                used[pool]++;
                copy(file.toPath(), out);
                if (Files.size(part) != size) {
                    throw new IOException("copied " + Files.size(part) + " of " + size + " bytes");
                }
                done = " kept as " + part.getFileName() + ", " + size + " bytes";
            }
            spare = new PrintStream(new FileOutputStream(file, true));   // 開不起來：什麼都還沒動
            Object streams = STREAMS.get(log);
            PrintStream old = (PrintStream) STREAM.get(streams);
            STREAM.set(streams, spare);
            spare = old;
            // 截短；不行的話新串流接在後面寫，一樣不丟。不用新串流的 channel：執行緒被中斷時 channel 會連串流一起關掉
            new FileOutputStream(file).close();
            retryAt.remove(file);
            notes.offer(file.getName() + done);
        } catch (IOException | RuntimeException | LinkageError e) {
            retryAt.put(file, System.nanoTime() + RETRY_NS);
            if (part != null && file.length() == size && part.toFile().delete()) {   // 原檔確定完整才刪，刪掉了才退額度
                used[pool]--;
            }
            notes.offer(file.getName() + " not kept, still appending: " + e.getClass().getSimpleName() + " " + e.getMessage());
        }
        if (spare != null) {
            spare.close();
        }
    }

    private static void copy(Path from, OutputStream to) throws IOException {
        try (to) {
            Files.copy(from, to);
        }
    }

    /** 主迴圈每幀呼叫（在看門狗自己的開關之前）。印訊息本身也會寫紀錄檔、可能再排進新的，所以一次只印進來時已有的。 */
    static void tick() {
        for (int n = notes.size(); n > 0; n--) {
            String note = notes.poll();
            try {
                DebugLog.log(TAG + note);
            } catch (RuntimeException | LinkageError e) {
                // 印不出訊息不影響紀錄檔
            }
        }
    }
}
