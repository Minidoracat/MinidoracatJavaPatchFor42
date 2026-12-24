package zombie.mdc;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.foreign.Arena;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import com.sun.nio.file.ExtendedOpenOption;
import zombie.ZomboidFileSystem;
import zombie.core.logger.LoggerManager;
import zombie.core.logger.ZLogger;
import zombie.debug.DebugLog;
import zombie.debug.DebugType;
import zombie.debug.LogSeverity;
import zombie.network.GameServer;

/**
 * W130 紀錄檔寫滿時留舊檔：真的 {@code ZLogger}／{@code LoggerManager}／{@code DebugLog} 寫進暫存快取目錄的 {@code Logs}，失敗用真的檔案占用、記憶體映射與唯讀屬性做（Windows）。
 * argv：{@code vanilla}（只有 jar）／{@code off} 是負對照，{@code on} 是出貨組態。
 */
public final class LogRotateTest {
    private static final PrintStream OUT = System.out;
    /** 原版第一個會清空的大小：length/1024 &gt; 10000。 */
    private static final long FULL = 10_001L * 1024;
    private static final int EOL = System.lineSeparator().length();
    private static final String TAG = "[MinidoracatJavaPatch][LogRotate] ";

    private static int failed;
    private static boolean on;
    private static int stamp;
    private static final ByteArrayOutputStream console = new ByteArrayOutputStream();
    /** console 每次寫入丟這個。 */
    private static Throwable thrown;

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        on = "on".equals(mode);
        Path cache = Files.createTempDirectory("mdc-logrotate");
        ZomboidFileSystem.instance.setCacheDir(cache.toString());
        GameServer.server = true;
        DebugType.General.setLogSeverity(LogSeverity.All);
        DebugLog.getInstance().setStdOut(new OutputStream() {
            @Override
            public void write(int b) {
                if (thrown instanceof RuntimeException e) {
                    throw e;
                }
                if (thrown instanceof Error e) {
                    throw e;
                }
                console.write(b);
            }
        });
        LoggerManager.init();
        try {
            firstHalf();
            exactLimit();
            notFull();
            if (!"vanilla".equals(mode)) {
                expect("自驗：argv=" + mode + " 與 -Dmdc.logRotate=" + System.getProperty("mdc.logRotate") + " 相符", LogRotate.ON == on);
                expect("parse：null／亂寫→on、0／ OFF →off", LogRotate.parse(null) && LogRotate.parse("x")
                        && !LogRotate.parse("0") && !LogRotate.parse(" OFF "));
                banner(mode);
            }
            readOnly();
            if (on) {
                manyRolls();
                threads();
                copyFails();
                lowDisk();
                cannotTruncate();
                interrupted();
                busyElsewhere();
                sharedQuota();
                oldPartsUntouched();
                noTimestamp();
                stackTraces();
                debugLogItself();
                cannotReopen();
                consoleThrows();
                startupMove();
            }
            timing();
        } finally {
            closeAll();
            try (Stream<Path> files = Files.walk(cache)) {
                files.sorted(java.util.Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
            }
        }
        if (failed > 0) {
            OUT.println("log-rotate FAIL " + failed);
            System.exit(1);
        }
        OUT.println("log-rotate OK mode=" + mode);
        System.exit(0);
    }

    /** 核心：寫滿一次，前半場還在不在。 */
    private static void firstHalf() throws Exception {
        ZLogger log = fresh("cmd");
        log.write("first evidence");
        int n = fill(log, 0);
        log.write("after");
        List<String> live = bodies(file("cmd"));
        if (on) {
            List<String> old = bodies(part("cmd", 1));
            expect("寫滿一次：舊檔留成 " + part("cmd", 1).getName() + "（第一筆到寫滿那一筆共 " + (n + 1) + " 行，逐行相同），新檔從下一筆開始",
                    old.size() == n + 1 && old.getFirst().equals(" first evidence.") && old.subList(1, n + 1).equals(rows(0, n))
                            && live.equals(List.of(" after.")) && names().equals(Set.of(name("cmd"), name("cmd") + ".1")));
        } else {
            expect("負對照：原版寫滿就清空，前 " + (n + 1) + " 行都不見，只剩下一筆",
                    live.equals(List.of(" after.")) && names().equals(Set.of(name("cmd"))));
        }
    }

    /** 門檻和原版同一個 byte：差 1 byte 不動，剛好到就換檔（或原版清空）。 */
    private static void exactLimit() throws Exception {
        for (long target : new long[]{FULL - 1, FULL}) {
            ZLogger log = fresh("cmd");
            for (int i = 0; i < 12_000 && target - file("cmd").length() > 2_000; i++) {
                log.write("x".repeat(900));
            }
            log.write("x".repeat((int) (target - file("cmd").length()) - 25 - EOL));   // 25＝時間戳 23、空格、句點
            long left = file("cmd").length();
            boolean full = target == FULL;
            expect(target + " bytes：" + (full ? "滿了" : "還沒滿") + "（目前檔剩 " + left + "）",
                    left == (full ? 0 : target) && part("cmd", 1).exists() == (full && on) && (!full || !on || part("cmd", 1).length() == FULL));
        }
    }

    /** 沒寫滿：檔名與內容逐字元是原版的樣子（三種組態跑同一份）。 */
    private static void notFull() throws Exception {
        ZLogger log = fresh("user");
        log.write("中文 🐱 é");
        log.write("帶等級", "info");
        log.write("接續\n", null, true);
        log.write("換\n行");
        String text = Files.readString(file("user").toPath()).replace(System.lineSeparator(), "\n");
        expect("沒寫滿：檔名與內容照原版", names().equals(Set.of(name("user")))
                && text.replaceAll("(?m)^\\[\\d\\d-\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d\\.\\d{3}\\]", "[T]")
                .equals("[T] 中文 🐱 é.\n[T][info] 帶等級.\n接續\n[T] 換\n行.\n"));
    }

    /** 檔案變成唯讀（權限）：現在重開不了。原版關檔後開不回來，之後每一行都不見。 */
    private static void readOnly() throws Exception {
        ZLogger log = fresh("cmd");
        if (on) {
            notes();
        }
        file("cmd").setReadOnly();
        int n = fill(log, 0);
        for (int i = n; i < n + 5; i++) {
            log.write(row(i));
        }
        List<String> live = bodies(file("cmd"));
        file("cmd").setWritable(true);
        if (!on) {
            log.write("後來恢復了");
            expect("負對照：開不回來時原版從此不寫，之後 5 行都不見；權限恢復後下一筆把整檔清空、自己也不見", live.equals(rows(0, n))
                    && file("cmd").length() == 0);
            return;
        }
        expect("重開不了：不清空、不關檔，" + (n + 5) + " 行都在同一檔，30 秒內只試 1 次", live.equals(rows(0, n + 5)) && !part("cmd", 1).exists() && notes().size() == 1);
        retryNow();
        log.write("retry");
        log.write("new");
        expect("恢復後下一次重試就換檔，一行不缺", bodies(part("cmd", 1)).size() == n + 6 && bodies(part("cmd", 1)).getLast().equals(" retry.")
                && bodies(file("cmd")).equals(List.of(" new.")));
    }

    /** 連續寫滿 8 次：前 5 段留著、逐行不缺不重，之後照原版清空，段檔不再變。 */
    private static void manyRolls() throws Exception {
        ZLogger log = fresh("cmd");
        notes();
        int next = 0;
        List<byte[]> kept = new ArrayList<>();
        for (int roll = 1; roll <= 8; roll++) {
            next = fill(log, next);
            if (roll == 5) {
                for (int k = 1; k <= 5; k++) {
                    kept.add(Files.readAllBytes(part("cmd", k).toPath()));
                }
            }
        }
        log.write(row(next++));
        List<String> all = new ArrayList<>();
        boolean same = true;
        for (int k = 1; k <= 5; k++) {
            all.addAll(bodies(part("cmd", k)));
            same &= Arrays.equals(kept.get(k - 1), Files.readAllBytes(part("cmd", k).toPath()));
        }
        expect("連續寫滿 8 次：.1 到 .5 接起來是最早的 " + all.size() + " 行、順序不變、不缺不重，之後沒再變",
                same && all.equals(rows(0, all.size())) && bodies(file("cmd")).equals(rows(next - 1, next)) && names().size() == 6);
        List<String> notes = notes();
        expect("訊息：留 5 則、清空 3 則", notes.size() == 8 && notes.stream().filter(s -> s.contains(" kept as ")).count() == 5
                && notes.stream().filter(s -> s.contains(" emptied ")).count() == 3);
    }

    /** 8 個執行緒寫同一個檔、同時另有 4 個執行緒各寫自己的檔。 */
    private static void threads() throws Exception {
        ZLogger cmd = fresh("cmd");
        ZLogger[] own = new ZLogger[4];
        for (int i = 0; i < own.length; i++) {
            own[i] = LoggerManager.getLogger("t" + i);
            own[i].recreateLogFile();
        }
        int per = 2_400, solo = 12_000;   // 每個檔的總量都在一倍與兩倍門檻之間：不管怎麼排程，最後恰好換一次
        List<Thread> all = new ArrayList<>();
        for (int t = 0; t < 12; t++) {
            int id = t;
            ZLogger log = t < 8 ? cmd : own[t - 8];
            all.add(new Thread(() -> {
                for (int i = 0; i < (id < 8 ? per : solo); i++) {
                    log.write(row(id * 100_000 + i));
                }
            }));
        }
        all.forEach(Thread::start);
        for (Thread t : all) {
            t.join();
        }
        cmd.write(row(9_999_999));   // 別的檔正在留段時會先接著寫：大家都寫完了，還滿著的這一筆一定換
        List<String> got = new ArrayList<>(bodies(part("cmd", 1)));
        got.addAll(bodies(file("cmd")));
        List<String> want = new ArrayList<>(IntStream.range(0, 8).boxed().flatMap(t -> rows(t * 100_000, t * 100_000 + per).stream()).toList());
        want.add(" " + row(9_999_999) + ".");
        expect("8 個執行緒寫同一檔共 " + 8 * per + " 行：換 1 次檔，每行恰一次", LogRotate.used[0] == 1 && !part("cmd", 2).exists()
                && got.stream().sorted().toList().equals(want));
        boolean ok = true;
        for (int i = 0; i < 4; i++) {
            own[i].write(row(0));
            List<String> mine = new ArrayList<>(bodies(part("t" + i, 1)));
            mine.addAll(bodies(file("t" + i)));
            List<String> all4 = new ArrayList<>(rows((8 + i) * 100_000, (8 + i) * 100_000 + solo));
            all4.add(" " + row(0) + ".");
            ok &= !part("t" + i, 2).exists() && mine.equals(all4);
        }
        expect("同時各寫一檔的 4 個執行緒：各換 1 次檔，逐行照順序，共用額度記 4 段", ok && LogRotate.used[2] == 4);
    }

    /** 開得起來、截不短（Windows 上有人把檔案映射進記憶體；Linux 是 chattr +a）：刪掉剛複製的那份，接著寫。 */
    private static void cannotTruncate() throws Exception {
        ZLogger log = fresh("cmd");
        notes();
        log.write(row(0));
        int n;
        try (Arena arena = Arena.ofConfined(); FileChannel ch = FileChannel.open(file("cmd").toPath(), StandardOpenOption.READ)) {
            ch.map(FileChannel.MapMode.READ_ONLY, 0, 1, arena);
            n = write(log, 1, FULL + 100_000);
            List<String> notes = notes();
            expect("截不短：" + n + " 行全在同一檔，沒有多出來的複製檔，額度沒少，只試 1 次", bodies(file("cmd")).equals(rows(0, n))
                    && names().equals(Set.of(name("cmd"))) && LogRotate.used[0] == 0 && notes.size() == 1 && notes.getFirst().contains("not kept"));
        }
        ZLogger other = LoggerManager.getLogger("other");
        other.recreateLogFile();
        int m = fill(other, 0);
        expect("別的檔不必等這個檔的 30 秒", bodies(part("other", 1)).equals(rows(0, m)));
        retryNow();
        log.write(row(n));
        log.write("alive");
        expect("放開之後：下一筆就換檔，" + (n + 1) + " 行都在 .1，之後照常寫", bodies(part("cmd", 1)).equals(rows(0, n + 1))
                && bodies(file("cmd")).equals(List.of(" alive.")));
    }

    /** 複製不了（別的程式開著、不准讀）：接著寫同一檔、30 秒內不重試；超過兩倍還不行才只清空。 */
    private static void copyFails() throws Exception {
        ZLogger log = fresh("other");
        notes();
        log.write(row(0));
        int n;
        try (FileChannel hold = FileChannel.open(file("other").toPath(), StandardOpenOption.READ, ExtendedOpenOption.NOSHARE_READ)) {
            long before = System.nanoTime();
            n = write(log, 1, FULL + 1_000_000);
            long after = System.nanoTime(), wait = 30_000_000_000L;
            long again = LogRotate.retryAt.get(file("other"));
            expect("30 秒後才再試，只記在這個檔上", again - before >= wait && again - after <= wait && LogRotate.retryAt.size() == 1);
        }
        expect("複製不了：" + n + " 行全在同一檔（" + file("other").length() + " bytes），沒有半個段檔，額度沒少，只試 1 次",
                bodies(file("other")).equals(rows(0, n)) && names().equals(Set.of(name("other"))) && LogRotate.used[2] == 0 && notes().size() == 1);
        retryNow();
        log.write(row(n));
        expect("放開、過了 30 秒：下一筆就換檔，" + (n + 1) + " 行都在 .1", bodies(part("other", 1)).equals(rows(0, n + 1)) && file("other").length() == 0);
        notes();
        log.write(row(0));
        long big;
        try (FileChannel hold = FileChannel.open(file("other").toPath(), StandardOpenOption.READ, ExtendedOpenOption.NOSHARE_READ)) {
            n = write(log, 1, 2 * FULL);
            big = file("other").length();
            retryNow();
            log.write(row(n));
        }
        log.write("alive");
        List<String> notes = notes();
        expect("一直複製不了：到 " + big + " bytes 還是一行不丟，下一次重試超過兩倍就只清空、不留段，之後照常寫", big > 2 * FULL
                && notes.size() == 2 && notes.getLast().contains(" emptied after " + (big + 1_025 + EOL) + " bytes (could not keep")
                && bodies(file("other")).equals(List.of(" alive.")) && !part("other", 2).exists() && LogRotate.used[2] == 1);
    }

    /** 寫滿那一筆的執行緒帶著中斷旗標（中斷會關掉 FileChannel 和它所屬的串流）：照樣換檔或清空，下一筆寫得進去。 */
    private static void interrupted() throws Exception {
        ZLogger log = fresh("cmd");
        int n = filledByInterrupted(log, 0);
        log.write("alive");
        boolean kept = bodies(part("cmd", 1)).equals(rows(0, n)) && bodies(file("cmd")).equals(List.of(" alive."));
        LogRotate.used[0] = 5;
        filledByInterrupted(log, 0);
        log.write("alive");
        expect("執行緒被中斷：" + n + " 行都在 .1，額度用完時照樣清空，兩次之後的下一筆都寫得進去", kept
                && bodies(file("cmd")).equals(List.of(" alive.")) && !part("cmd", 2).exists());
    }

    private static int filledByInterrupted(ZLogger log, int from) throws Exception {
        int[] n = new int[1];
        Thread t = new Thread(() -> {
            Thread.currentThread().interrupt();
            try {
                n[0] = fill(log, from);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        t.start();
        t.join();
        return n[0];
    }

    /** 別的檔正在留段：這個檔滿了也不等、不清空，下一筆再換。 */
    private static void busyElsewhere() throws Exception {
        ZLogger log = fresh("cmd");
        LogRotate.busy.set(true);
        int n = fill(log, 0);
        log.write(row(n));
        boolean waits = bodies(file("cmd")).equals(rows(0, n + 1)) && names().size() == 1;
        LogRotate.busy.set(false);
        log.write(row(n + 1));
        expect("別的檔正在留段：接著寫，輪到了才換檔，" + (n + 2) + " 行都在 .1", waits && bodies(part("cmd", 1)).equals(rows(0, n + 2)) && !LogRotate.busy.get());
    }

    private static void lowDisk() throws Exception {
        ZLogger log = fresh("cmd");
        notes();
        long reserve = LogRotate.reserve;
        LogRotate.reserve = Long.MAX_VALUE / 2;
        int n = fill(log, 0) + 1;
        log.write(row(n - 1));
        LogRotate.reserve = reserve;
        List<String> notes = notes();
        expect("可用磁碟低於保留量：不留段、也不清空，" + n + " 行都在", bodies(file("cmd")).equals(rows(0, n)) && names().size() == 1
                && notes.size() == 1 && notes.getFirst().contains("free"));
        retryNow();
        log.write(row(n));
        expect("空間恢復：下一次重試就換檔，" + (n + 1) + " 行都在 .1", bodies(part("cmd", 1)).equals(rows(0, n + 1)) && file("cmd").length() == 0);
    }

    /** 其他名稱合計 10 段；用光之後 cmd 與 DebugLog-server 仍各有自己的 5 段。 */
    private static void sharedQuota() throws Exception {
        fresh("cmd");
        int kept = 0;
        String[] others = {"x_cmd", "cmd.txt.1", "cmd.txt", "xcmd", "chat", "admin", "PerkLog", "p1", "p2", "p3", "p4", "DebugLog", "p5"};
        for (String name : others) {
            ZLogger log = LoggerManager.getLogger(name);
            log.recreateLogFile();
            fill(log, 0);
            kept += part(name, 1).exists() ? 1 : 0;
        }
        expect("其他名稱共用 10 段：" + others.length + " 個檔各寫滿一次，留下 " + kept + " 段", kept == 10 && LogRotate.used[2] == 10
                && !part("p4", 1).exists() && !part("p5", 1).exists());
        ZLogger cmd = LoggerManager.getLogger("cmd");
        cmd.recreateLogFile();
        fill(cmd, 0);
        ZLogger dbg = LoggerManager.getLogger("DebugLog-server");
        dbg.recreateLogFile();
        fill(dbg, 0);
        expect("共用額度用光後 cmd 與 DebugLog-server 照樣留段", part("cmd", 1).exists() && part("DebugLog-server", 1).exists()
                && LogRotate.used[2] == 10);
    }

    /** 目錄裡已經有的段檔一個 byte 都不能動，也不回填缺號：號碼一直由舊到新。 */
    private static void oldPartsUntouched() throws Exception {
        ZLogger log = fresh("cmd");
        Files.writeString(part("cmd", 10).toPath(), "ten");
        Files.writeString(part("cmd", 11).toPath(), "eleven");
        fill(log, 0);
        fill(log, 7);
        boolean next = bodies(part("cmd", 12)).getFirst().equals(" " + row(0) + ".") && bodies(part("cmd", 13)).getFirst().equals(" " + row(7) + ".");
        Files.writeString(part("cmd", 99).toPath(), "last");
        Files.writeString(part("cmd", 100).toPath(), "hundred");
        int n = fill(log, 0);
        expect("已有的 .10、.11、.99、.100 內容不變；新段接在最大號之後，沒有號碼可用就接著寫", next
                && Files.readString(part("cmd", 10).toPath()).equals("ten") && Files.readString(part("cmd", 11).toPath()).equals("eleven")
                && Files.readString(part("cmd", 99).toPath()).equals("last") && Files.readString(part("cmd", 100).toPath()).equals("hundred")
                && LogRotate.used[0] == 2 && bodies(file("cmd")).equals(rows(0, n)));
    }

    /** {@code -useTimeStampedLogFileNames=false}：檔名沒有時間，段檔一樣接在檔名後面。 */
    private static void noTimestamp() throws Exception {
        ZLogger log = fresh("cmd");
        LoggerManager.setUseTimeStampedLogFileNames(false);
        fill(log, 0);
        boolean ok = new File(LoggerManager.getLogsDir(), "cmd.txt.1").length() >= FULL;
        LoggerManager.setUseTimeStampedLogFileNames(true);
        expect("檔名不帶時間也能留段", ok);
    }

    /** {@code write(Throwable)} 走另一條路進來。 */
    private static void stackTraces() throws Exception {
        ZLogger log = fresh("map");
        Exception e = new IllegalStateException("m".repeat(5_000));
        int n = 0;
        while (!part("map", 1).exists() && n < 3_000) {
            log.write(e);
            n++;
        }
        String old = Files.readString(part("map", 1).toPath());
        expect("例外堆疊寫滿：" + n + " 次都在 .1", file("map").length() == 0
                && (old.length() - old.replace("java.lang.IllegalStateException: ", "").length()) / "java.lang.IllegalStateException: ".length() == n);
    }

    /** 伺服器主紀錄自己寫滿：訊息由主迴圈印，不在寫檔途中回頭寫自己。 */
    private static void debugLogItself() throws Exception {
        fresh("cmd");
        DebugLog.log("start");
        Field f = DebugLog.class.getDeclaredField("logFileLogger");
        f.setAccessible(true);
        ZLogger own = (ZLogger) f.get(DebugLog.getInstance());
        own.recreateLogFile();
        notes();
        console.reset();
        String big = "d".repeat(4_000);
        int n = 0;
        while (!part("DebugLog-server", 1).exists() && n < 4_000) {
            DebugLog.log(big);
            n++;
        }
        boolean quiet = !console.toString(StandardCharsets.UTF_8).contains(TAG);
        MainLoopWatchdog.tick(null);
        MainLoopWatchdog.tick(null);
        String after = console.toString(StandardCharsets.UTF_8);
        String live = Files.readString(file("DebugLog-server").toPath());
        expect("DebugLog-server 自己寫滿（" + n + " 行）：.1 留著；訊息等主迴圈才印，恰一行，console 與新檔都有", quiet
                && Files.readString(part("DebugLog-server", 1).toPath()).lines().filter(l -> l.contains(big)).count() == n
                && count(after, TAG) == 1 && count(live, TAG) == 1 && after.contains("DebugLog-server.txt kept as "));
    }

    /** 主紀錄段數用完又重開不了：訊息寫回主紀錄也不會再產生訊息，每一筆都還在。 */
    private static void cannotReopen() throws Exception {
        fresh("cmd");
        DebugLog.log("start");
        LogRotate.used[1] = 5;
        file("DebugLog-server").setReadOnly();
        notes();
        String big = "d".repeat(4_000);
        for (int i = 0; i < 2_700; i++) {
            DebugLog.log(big);
        }
        console.reset();
        for (int i = 0; i < 20; i++) {
            MainLoopWatchdog.tick(null);
        }
        boolean kept = Files.readString(file("DebugLog-server").toPath()).lines().filter(l -> l.contains(big)).count() == 2_700;
        file("DebugLog-server").setWritable(true);
        expect("主紀錄重開不了：2,700 行都在，連走 20 幀只印 1 則訊息", kept && count(console.toString(StandardCharsets.UTF_8), TAG) == 1 && LogRotate.notes.isEmpty());
    }

    /** 開服第一幀印一行目前的模式。 */
    private static void banner(String mode) {
        console.reset();
        MainLoopWatchdog.tick(null);
        MainLoopWatchdog.tick(null);
        String out = console.toString(StandardCharsets.UTF_8);
        expect("第一幀印出 mode=" + mode, out.contains(TAG + "mode=" + mode));
    }

    /** console 寫不進去：主迴圈照跑；OutOfMemoryError 照常外拋。 */
    private static void consoleThrows() throws Exception {
        fill(fresh("cmd"), 0);
        thrown = new IllegalStateException("test");
        Throwable got = null;
        try {
            LogRotate.tick();
        } catch (Throwable t) {
            got = t;
        }
        boolean quiet = got == null && LogRotate.notes.isEmpty();
        thrown = null;
        fill(LoggerManager.getLogger("cmd"), 0);
        thrown = new OutOfMemoryError("test");
        try {
            LogRotate.tick();
        } catch (Throwable t) {
            got = t;
        }
        expect("訊息印不出來：IllegalStateException 不外拋、不重試，OutOfMemoryError 照常外拋", quiet && got == thrown);
        thrown = null;
    }

    /** 下次開服：原版把 Logs 底下的檔搬進 logs_時間 資料夾，段檔要一起走。 */
    private static void startupMove() throws Exception {
        ZLogger log = fresh("cmd");
        fill(log, 0);
        Set<String> before = names();
        closeAll();
        Method move = LoggerManager.class.getDeclaredMethod("backupOldLogFiles");
        move.setAccessible(true);
        File dir = new File(LoggerManager.getLogsDir());
        move.invoke(null);
        File[] moved = dir.listFiles(File::isDirectory);
        expect("開服搬舊檔：" + before.size() + " 個檔（含 .1）都搬進 " + moved[0].getName() + "，Logs 底下不留",
                moved.length == 1 && before.contains(name("cmd") + ".1") && Set.of(moved[0].list()).equals(before) && names().isEmpty());
    }

    /** 只報告、不設閾值。 */
    private static void timing() throws Exception {
        ZLogger log = fresh("cmd");
        List<Long> rolls = new ArrayList<>();
        long[] line = new long[60_000];
        int n = 0;
        for (int r = 0; r < 5; r++) {
            boolean rolled = false;
            for (int i = 0; i < 12_000 && !rolled; i++) {
                long before = file("cmd").length();
                long t0 = System.nanoTime();
                log.write("p".repeat(975));
                long ns = System.nanoTime() - t0;
                rolled = file("cmd").length() < before;
                if (rolled) {
                    rolls.add(ns / 1_000);
                } else if (n < line.length) {
                    line[n++] = ns;
                }
            }
        }
        Arrays.sort(line, 0, n);
        OUT.println("logrotate timing：寫滿那一筆（5 次，微秒）=" + rolls + "；一般每筆 " + n + " 筆 p50=" + line[n / 2] + " ns p99=" + line[n * 99 / 100] + " ns");
    }

    // ---- 共用 ----

    /** 換一個開服時間，等於換一場：所有 logger 都開新檔，先前的檔刪掉。 */
    private static ZLogger fresh(String name) throws Exception {
        closeAll();
        for (File f : new File(LoggerManager.getLogsDir()).listFiles(File::isFile)) {
            Files.delete(f.toPath());
        }
        Field f = ZomboidFileSystem.class.getDeclaredField("startupTimeStamp");
        f.setAccessible(true);
        f.set(null, "2026-01-01_00-%02d".formatted(stamp++));
        if (on) {
            Arrays.fill(LogRotate.used, 0);
            retryNow();
        }
        return LoggerManager.getLogger(name);
    }

    @SuppressWarnings("unchecked")
    private static void closeAll() throws Exception {
        Field f = LoggerManager.class.getDeclaredField("s_loggers");
        f.setAccessible(true);
        var all = (java.util.Map<String, ZLogger>) f.get(null);
        all.values().forEach(ZLogger::close);
        all.clear();
        Field d = DebugLog.class.getDeclaredField("logFileLogger");
        d.setAccessible(true);
        if (d.get(DebugLog.getInstance()) instanceof ZLogger own) {
            own.close();
            d.set(DebugLog.getInstance(), null);
        }
    }

    /** 當作 30 秒冷卻已過。 */
    private static void retryNow() {
        LogRotate.retryAt.clear();
    }

    private static String row(int i) {
        return "%08d".formatted(i) + "r".repeat(992);
    }

    private static List<String> rows(int from, int to) {
        return IntStream.range(from, to).mapToObj(i -> " " + row(i) + ".").collect(Collectors.toList());
    }

    /** 從第 from 筆寫到這個檔滿一次，回傳下一筆的號碼。寫滿那一筆寫完就停。 */
    private static int fill(ZLogger log, int from) throws Exception {
        Field f = ZLogger.class.getDeclaredField("file");
        f.setAccessible(true);
        File file = (File) f.get(log);
        long size = file.length();
        int line = row(0).length() + 25 + EOL;
        int n = (int) ((FULL - size + line - 1) / line);
        for (int i = from; i < from + n; i++) {
            log.write(row(i));
        }
        return from + n;
    }

    /** 寫到目前檔至少這麼大（換檔不算），回傳下一筆的號碼。 */
    private static int write(ZLogger log, int from, long bytes) {
        int n = (int) (bytes / (row(0).length() + 25 + EOL)) + 1;
        for (int i = from; i < from + n; i++) {
            log.write(row(i));
        }
        return from + n;
    }

    private static File file(String name) {
        return new File(LoggerManager.getLogFilePath(name));
    }

    private static File part(String name, int k) {
        return new File(LoggerManager.getLogFilePath(name) + "." + k);
    }

    private static String name(String name) {
        return file(name).getName();
    }

    /** Logs 底下的檔名（不含子資料夾）。 */
    private static Set<String> names() {
        return Arrays.stream(new File(LoggerManager.getLogsDir()).listFiles(File::isFile)).map(File::getName).collect(Collectors.toCollection(TreeSet::new));
    }

    /** 每一行去掉 23 字的時間戳；沒有這個檔就是空的。 */
    private static List<String> bodies(File file) throws Exception {
        if (!file.exists()) {
            return List.of();
        }
        try (Stream<String> lines = Files.lines(file.toPath())) {
            return lines.map(l -> l.startsWith("[") && l.length() > 23 ? l.substring(23) : "bad:" + l).toList();
        }
    }

    /** 取走還沒印的訊息。 */
    private static List<String> notes() {
        List<String> out = new ArrayList<>();
        for (String s; (s = LogRotate.notes.poll()) != null; ) {
            out.add(s);
        }
        return out;
    }

    private static int count(String text, String needle) {
        return (text.length() - text.replace(needle, "").length()) / needle.length();
    }

    private static void expect(String what, boolean ok) {
        OUT.println((ok ? "lr pass  " : "lr FAIL  ") + what);
        if (!ok) {
            failed++;
        }
    }
}
