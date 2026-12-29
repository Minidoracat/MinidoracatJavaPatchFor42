package zombie.mdc;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.stream.Stream;

import gnu.trove.set.hash.TIntHashSet;
import zombie.ZomboidFileSystem;
import zombie.core.Core;
import zombie.core.logger.LoggerManager;
import zombie.core.logger.ZLogger;
import zombie.debug.DebugLog;
import zombie.debug.DebugType;
import zombie.debug.LogSeverity;
import zombie.iso.IsoCell;
import zombie.iso.IsoChunk;
import zombie.iso.IsoWorld;
import zombie.network.GameServer;
import zombie.network.ServerMap;
import zombie.vehicles.VehiclesDB2;

/**
 * W144 地圖檔被刷新掉的區塊第一次載入時也讀回停在那裡的車：真 {@code ServerCell.loadVehicles}、真 {@code VehiclesDB2.init}
 * 讀暫存目錄的 vehicles.db。判定看原版自己排進去的 {@code QueueLoadChunk}：排了哪幾個區塊＝會替哪幾個區塊查一次資料庫。
 * 每次載入前照原版 {@code doLoadGridsquare} 先把整格 64 個區塊標成去過（順序由 SmokeCheck 鎖）。
 * argv：{@code vanilla}（只有 jar）與 {@code off} 是負對照，{@code on} 是出貨組態，{@code logthrow} 的日誌一寫就拋例外，
 * {@code broken} 抄不到原版那份紀錄。
 */
public final class RefreshedChunkVehiclesTest {
    private static final java.io.PrintStream OUT = System.out;
    private static final ByteArrayOutputStream console = new ByteArrayOutputStream();
    private static int failed;
    private static boolean on;

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        switch (mode) {
            case "on", "logthrow" -> on = true;
            case "off", "vanilla", "broken" -> { }
            default -> throw new IllegalArgumentException(mode);
        }
        expect("自驗：ServerCell 的來源（vanilla＝遊戲 jar，其他＝手術後的 class）",
                ServerMap.ServerCell.class.getProtectionDomain().getCodeSource().getLocation().getPath().endsWith(".jar") == "vanilla".equals(mode));
        Path cache = Files.createTempDirectory("mdc-refresh");
        ZomboidFileSystem.instance.setCacheDir(cache.toString());
        Core.gameSaveWorld("w144test");
        GameServer.server = true;
        IsoWorld.instance.currentCell = alloc(IsoCell.class);
        DebugType.General.setLogSeverity(LogSeverity.All);
        DebugLog.getInstance().setStdOut("logthrow".equals(mode) ? new java.io.OutputStream() {
            @Override
            public void write(int b) {
                throw new IllegalStateException("<test> logger");
            }
        } : console);
        try {
            // 資料庫登記的車：(80,80) 兩台、跨到隔壁載入格的 (88,80) 一台、(8,8) 一台、X 是負數的 (-80,80) 與 X、Y 都是負數的 (-80,-75) 各一台
            database(new int[][] {{1, 80, 80}, {2, 80, 80}, {3, 88, 80}, {4, 8, 8}, {5, -80, 80}, {6, -80, -75}});
            if (!"vanilla".equals(mode)) {
                firstTick("broken".equals(mode));
            }
            loads(mode);
        } finally {
            Object store = get(get(VehiclesDB2.instance, "worldStreamer"), "store");
            ((Connection) get(store, "conn")).close();
            for (ZLogger log : ((java.util.Map<?, ?>) get(LoggerManager.class, null, "s_loggers")).values().toArray(new ZLogger[0])) {
                log.close();
            }
            if (get(DebugLog.class, DebugLog.getInstance(), "logFileLogger") instanceof ZLogger own) {
                own.close();
            }
            try (Stream<Path> files = Files.walk(cache)) {
                files.sorted(java.util.Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
            }
        }
        if (failed > 0) {
            OUT.println("refreshed-chunk-vehicles FAIL " + failed);
            System.exit(1);
        }
        OUT.println("refreshed-chunk-vehicles OK mode=" + mode);
        System.exit(0);
    }

    private static void loads(String mode) throws Exception {
        TIntHashSet vanilla = (TIntHashSet) get(get(VehiclesDB2.instance, "main"), "seenChunks");
        expect("自驗：開服讀資料庫後，原版記成去過的有 4 個（X 是負數的兩個撞在一起，分不出 Y）", vanilla.size() == 4 && VehiclesDB2.instance.isChunkSeen(80, 80)
                && VehiclesDB2.instance.isChunkSeen(88, 80) && VehiclesDB2.instance.isChunkSeen(8, 8) && !VehiclesDB2.instance.isChunkSeen(81, 80)
                && VehiclesDB2.instance.isChunkSeen(-80, 999));

        // 開服後第一個載入格在 X 是負數、沒有車的地方：原版的鍵在那裡分不出 Y，走過的區塊不可以算到同一欄的下一格
        List<String> west = load(cell(-20, 10, 64)), westNext = load(cell(-20, 11, 64)), north = load(cell(10, -10, 64));
        expect("第一個載入格與同一欄的下一格（X 是負數、沒有車）、Y 是負數的一格：一次都不查；實際=" + west + westNext + north, west.isEmpty() && westNext.isEmpty() && north.isEmpty());
        List<String> westCar = load(cell(-10, 10, 64)), southCar = load(cell(-10, -10, 64));
        expect("X 是負數、有車的兩格：" + (on ? "找得到，只多查有車的那一欄（原版的紀錄分不出 Y）" : "一個都不找") + "；實際=" + westCar + southCar,
                on ? westCar.contains("-80,80") && southCar.contains("-80,-75") && westCar.size() == 8 && southCar.size() == 8
                        && Stream.concat(westCar.stream(), southCar.stream()).allMatch(c -> c.startsWith("-80,")) : westCar.isEmpty() && southCar.isEmpty());
        List<String> town = load(cell(1, 1, 64));
        expect("另一個有車的載入格：" + (on ? "只替那一個找" : "一個都不找") + "；實際=" + town, town.equals(on ? List.of("8,8") : List.of()));

        List<String> refreshed = load(cell(10, 10, 64));
        expect("刷新過的載入格（64 個區塊都沒有地圖檔，其中 1 個登記過車）：" + (on ? "只替那一個找" : "一個都不找（原版的問題）") + "；實際=" + refreshed,
                refreshed.equals(on ? List.of("80,80") : List.of()));
        List<String> next = load(cell(11, 10, 64));
        expect("隔壁那一格（跨載入格停的另一台）：" + (on ? "也只替那一個找" : "一個都不找") + "；實際=" + next, next.equals(on ? List.of("88,80") : List.of()));
        List<String> unknown = load(cell(30, 30, 64));
        expect("從沒登記過車的全新載入格：一次都不查；實際=" + unknown, unknown.isEmpty());
        List<String> lost = load(cell(30, 30, 64));
        expect("同一格馬上再載入、還是沒有地圖檔（存檔前又不見）：原版不再生車，" + (on ? "這裡就要找" : "也不找") + "；實際 " + lost.size() + " 次", lost.size() == (on ? 64 : 0));

        List<String> saved = load(cell(40, 40, 0)), inOrder = new ArrayList<>();
        for (int i = 0; i < 64; i++) {
            inOrder.add(320 + i / 8 + "," + (320 + i % 8));
        }
        expect("整格都有存檔：照原版 64 個都找，順序照原版；實際 " + saved.size() + " 次", saved.equals(inOrder));
        List<String> mixed = load(cell(50, 50, 10));
        expect("一格裡 10 個全新、54 個有存檔：只查有存檔的 54 個；實際 " + mixed.size() + " 次", mixed.size() == 54 && !mixed.contains("400,400"));

        List<String> again = load(cell(30, 30, 0));
        expect("剛才那個全新載入格存檔後再載入：照原版 64 個都找；實際 " + again.size() + " 次", again.size() == 64);

        ServerMap.ServerCell holes = cell(60, 60, 0);
        holes.chunks[3][4] = null;
        expect("沒載入成功的區塊（null）：照原版跳過", load(holes).size() == 63);

        if (!"vanilla".equals(mode)) {
            helper(mode);
        }
    }

    private static void helper(String mode) {
        expect("自驗：argv=" + mode + " 與 -Dmdc.refreshedChunkVehicles=" + System.getProperty("mdc.refreshedChunkVehicles") + " 相符",
                RefreshedChunkVehicles.ENABLED == !"off".equals(mode));
        expect("parse：null／亂寫→on、0／ OFF →off", RefreshedChunkVehicles.parseEnabled(null) && RefreshedChunkVehicles.parseEnabled("x")
                && !RefreshedChunkVehicles.parseEnabled("0") && !RefreshedChunkVehicles.parseEnabled(" OFF "));
        expect("計數：找了 " + RefreshedChunkVehicles.queriedForTest() + " 個、沒找的全新區塊 " + RefreshedChunkVehicles.freshForTest() + " 個",
                RefreshedChunkVehicles.queriedForTest() == (on ? 2 * 8 + 3 + 64 : 0)
                        && RefreshedChunkVehicles.freshForTest() == (on ? 4 * 64 + 2 * 56 + 3 * 63 + 10 : 0));
        String text = console.toString(StandardCharsets.UTF_8);
        String line = "[MinidoracatJavaPatch][RefreshedChunkVehicles] ";
        if ("logthrow".equals(mode)) {
            expect("日誌一寫就拋例外：照樣找車，記成 anomalies", RefreshedChunkVehicles.anomaliesForTest() > 0);
            OutOfMemoryError oom = new OutOfMemoryError("<test> logger");
            DebugLog.getInstance().setStdOut(new java.io.OutputStream() {
                @Override
                public void write(int b) {
                    throw oom;
                }
            });
            Throwable thrown = null;
            try {
                RefreshedChunkVehicles.report(1, 2, System.nanoTime() + 2 * RefreshedChunkVehicles.LOG_INTERVAL_NS);
            } catch (Throwable t) {
                thrown = t;
            }
            DebugLog.getInstance().setStdOut(console);
            expect("日誌拋 OutOfMemoryError：不吞、原封外拋；實際=" + thrown, thrown == oom);
            return;
        }
        expect("console：生效狀態恰一行，寫明 mode", text.contains(line + "首次生效") && text.indexOf(line + "首次生效") == text.lastIndexOf(line + "首次生效")
                && text.contains("mode=" + ("broken".equals(mode) ? "failed" : on ? "on known=4" : "off")));
        expect("console：前 20 個區塊逐個印、之後滿 5 分鐘才印一行", text.split(java.util.regex.Pattern.quote(line + "lookup chunk="), -1).length - 1 == (on ? 20 : 0));
        expect("抄不到原版紀錄時講明照原版，其他組態沒有異常", text.contains("讀不到原版的 seenChunks") == "broken".equals(mode)
                && RefreshedChunkVehicles.anomaliesForTest() == ("broken".equals(mode) ? 1 : 0));
        if (on) {
            long now = System.nanoTime();
            RefreshedChunkVehicles.report(1, 2, now + RefreshedChunkVehicles.LOG_INTERVAL_NS / 2);
            int quiet = console.toString(StandardCharsets.UTF_8).length();
            RefreshedChunkVehicles.report(1, 2, now + 2 * RefreshedChunkVehicles.LOG_INTERVAL_NS);
            expect("限量：未滿 5 分鐘不印、滿了印累計", quiet == text.length() && console.toString(StandardCharsets.UTF_8).substring(quiet).contains("queried=83 "));
        }
    }

    /** 主迴圈第一圈，走真的掛點（on 那個 JVM 關掉看門狗）：抄紀錄。{@code broken} 時讓 helper 把 {@code VehiclesDB2.main} 讀成 null，之後還原，原版的路照跑。 */
    private static void firstTick(boolean broken) throws Exception {
        Object real = get(VehiclesDB2.instance, "main");
        sun.misc.Unsafe unsafe = unsafe();
        long offset = unsafe.objectFieldOffset(VehiclesDB2.class.getDeclaredField("main"));
        if (broken) {
            unsafe.putObject(VehiclesDB2.instance, offset, null);
        }
        MainLoopWatchdog.tick(null);
        unsafe.putObject(VehiclesDB2.instance, offset, real);
        MainLoopWatchdog.tick(null);
    }

    /** 真 {@code vehicles.db}：原版 {@code create} 建表，再插入列（座標在區塊中央），重新開檔走原版 {@code init}。 */
    private static void database(int[][] rows) throws Exception {
        VehiclesDB2.instance.init();
        Object store = get(get(VehiclesDB2.instance, "worldStreamer"), "store");
        ((Connection) get(store, "conn")).close();
        set(store, "conn", null);
        try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + ZomboidFileSystem.instance.getFileNameInCurrentSave("vehicles.db"));
             Statement wipe = db.createStatement();
             PreparedStatement add = db.prepareStatement("INSERT INTO vehicles(id,wx,wy,x,y,inMeta,worldversion,data) VALUES(?,?,?,?,?,0,250,x'00')")) {
            wipe.executeUpdate("DELETE FROM vehicles");
            for (int[] r : rows) {
                add.setInt(1, r[0]);
                add.setInt(2, r[1]);
                add.setInt(3, r[2]);
                add.setFloat(4, r[1] * 8 + 4.0F);
                add.setFloat(5, r[2] * 8 + 4.0F);
                add.executeUpdate();
            }
        }
        VehiclesDB2.instance.init();
    }

    /** 一個載入格，前 {@code isNew} 個區塊沒有地圖檔（順序同原版：x 外圈、y 內圈）。 */
    private static ServerMap.ServerCell cell(int wx, int wy, int isNew) throws Exception {
        ServerMap.ServerCell cell = new ServerMap.ServerCell();
        cell.wx = wx;
        cell.wy = wy;
        for (int i = 0; i < 64; i++) {
            cell.chunks[i / 8][i % 8] = chunk(wx * 8 + i / 8, wy * 8 + i % 8, i < isNew);
        }
        return cell;
    }

    private static IsoChunk chunk(int wx, int wy, boolean isNew) throws Exception {
        IsoChunk chunk = alloc(IsoChunk.class);
        chunk.wx = wx;
        chunk.wy = wy;
        set(chunk, "addZombies", isNew);
        return chunk;
    }

    /** 照 {@code Load2} 的順序：先全部標成去過，再跑真 {@code loadVehicles}；回傳它排了哪幾個區塊去查資料庫。 */
    private static List<String> load(ServerMap.ServerCell cell) throws Exception {
        for (IsoChunk[] column : cell.chunks) {
            for (IsoChunk chunk : column) {
                if (chunk != null) {
                    VehiclesDB2.instance.setChunkSeen(chunk.wx, chunk.wy);
                }
            }
        }
        Method loadVehicles = ServerMap.ServerCell.class.getDeclaredMethod("loadVehicles");
        loadVehicles.setAccessible(true);
        loadVehicles.invoke(cell);
        List<String> out = new ArrayList<>();
        Queue<?> queue = (Queue<?>) get(get(VehiclesDB2.instance, "worldStreamer"), "queue");
        for (Object item = queue.poll(); item != null; item = queue.poll()) {
            if (!item.getClass().getSimpleName().equals("QueueLoadChunk")) {
                throw new IllegalStateException(item.getClass().getName());
            }
            out.add(get(item, "wx") + "," + get(item, "wy"));
        }
        return out;
    }

    private static Object get(Object on, String name) throws Exception {
        return field(on.getClass(), name).get(on);
    }

    private static Object get(Class<?> owner, Object on, String name) throws Exception {
        return field(owner, name).get(on);
    }

    private static void set(Object on, String name, Object value) throws Exception {
        field(on.getClass(), name).set(on, value);
    }

    private static Field field(Class<?> owner, String name) throws Exception {
        for (Class<?> c = owner; c != null; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (f.getName().equals(name)) {
                    f.setAccessible(true);
                    return f;
                }
            }
        }
        throw new NoSuchFieldException(owner.getName() + "." + name);
    }

    @SuppressWarnings({"deprecation", "removal"})
    private static sun.misc.Unsafe unsafe() throws Exception {
        Field theUnsafe = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        return (sun.misc.Unsafe) theUnsafe.get(null);
    }

    @SuppressWarnings({"deprecation", "removal", "unchecked"})
    private static <T> T alloc(Class<T> type) throws Exception {
        return (T) unsafe().allocateInstance(type);
    }

    private static void expect(String what, boolean ok) {
        OUT.println((ok ? "rcv pass  " : "rcv FAIL  ") + what);
        if (!ok) {
            failed++;
        }
    }
}
