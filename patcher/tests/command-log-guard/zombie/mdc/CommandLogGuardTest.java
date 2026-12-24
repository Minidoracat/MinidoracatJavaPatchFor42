package zombie.mdc;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import se.krka.kahlua.vm.KahluaTable;
import se.krka.kahlua.vm.KahluaThread;
import se.krka.kahlua.vm.LuaClosure;
import zombie.Lua.Event;
import zombie.Lua.LuaEventManager;
import zombie.Lua.LuaManager;
import zombie.ZomboidFileSystem;
import zombie.characters.IsoPlayer;
import zombie.core.logger.LoggerManager;
import zombie.core.logger.ZLogger;
import zombie.core.network.ByteBufferReader;
import zombie.core.network.ByteBufferWriter;
import zombie.core.raknet.UdpConnection;
import zombie.debug.DebugLog;
import zombie.debug.DebugType;
import zombie.debug.LogSeverity;
import zombie.network.GameServer;
import zombie.network.TableNetworkUtils;

/**
 * W128 指令紀錄檔的格式守門：真的 {@code GameServer.receiveClientCommand}（位元組流進）＋真的 {@code ZLogger}（寫進暫存快取目錄的
 * {@code _cmd.txt}）。{@code OnClientCommand} 掛一個空的 callback、執行緒不是 Lua 執行緒，事件會排進佇列，用來核對派送的內容。
 * argv：{@code vanilla}（只有 jar）／{@code off} 是負對照，{@code nolimit} 只有格式處理，{@code on} 是出貨組態，
 * {@code logthrow} 是出貨組態但 console 一寫就丟例外。
 */
public final class CommandLogGuardTest {
    private static final java.io.PrintStream OUT = System.out;
    private static final Pattern ROW = Pattern.compile("\\[\\d\\d-\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d\\.\\d{3}\\](.*)", Pattern.DOTALL);
    private static final Pattern SKIP = Pattern.compile(
            "\\[\\d\\d-\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d\\.\\d{3}\\]\\[mdc-skip\\] (.+) skipped (\\d+) commands, (\\d+) bytes, in (\\d+)s\\.");
    /** Python str.splitlines 認得的斷行字元（分析工具會用到的最寬標準）。 */
    private static final Pattern BREAKS = Pattern.compile("[\\n\\r\\u000B\\f\\u001C-\\u001E\\u0085\\u2028\\u2029]");
    private static final String ID = "76561190000000001";

    private static int failed;
    private static boolean clean;
    private static boolean limited;
    private static Method receive;
    private static List<Object> queued;
    private static final ByteBuffer BUF = ByteBuffer.allocate(80_000);
    private static ZLogger cmd;
    private static final ByteArrayOutputStream console = new ByteArrayOutputStream();
    /** logthrow：console 每次寫入丟這個。 */
    private static Throwable thrown;
    /** {@link #volume} 在檔案裡留下幾行略過行。 */
    private static int volumeSkips;

    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        String mode = args[0];
        limited = "on".equals(mode) || "logthrow".equals(mode);
        clean = limited || "nolimit".equals(mode);
        if (!"vanilla".equals(mode)) {
            expect("自驗：argv=" + mode + " 與 -Dmdc.commandLogGuard=" + System.getProperty("mdc.commandLogGuard") + " 相符",
                    CommandLogGuard.MODE.equals(limited ? "on" : mode));
            expect("parseMode：null／亂寫→on、0／ OFF →off、NoLimit→nolimit",
                    "on".equals(CommandLogGuard.parseMode(null)) && "on".equals(CommandLogGuard.parseMode("x"))
                            && "off".equals(CommandLogGuard.parseMode("0")) && "off".equals(CommandLogGuard.parseMode(" OFF "))
                            && "nolimit".equals(CommandLogGuard.parseMode("NoLimit")));
        }
        Path cache = Files.createTempDirectory("mdc-cmdlog");
        ZomboidFileSystem.instance.setCacheDir(cache.toString());
        GameServer.server = true;
        LuaManager.env = LuaManager.platform.newTable();
        LuaManager.env.rawset("Events", LuaManager.platform.newTable());
        LuaManager.thread = new KahluaThread(LuaManager.platform, LuaManager.env);
        LuaManager.thread.debugOwnerThread = null;   // 不是 Lua 執行緒：triggerEvent 只排佇列
        ((Event) call(LuaEventManager.class, "AddEvent", "OnClientCommand")).callbacks.add(alloc(LuaClosure.class));
        queued = (List<Object>) get(LuaEventManager.class, "QueuedEvents", null);
        receive = GameServer.class.getDeclaredMethod("receiveClientCommand", ByteBufferReader.class, UdpConnection.class, short.class);
        receive.setAccessible(true);
        cmd = LoggerManager.getLogger("cmd");
        DebugType.General.setLogSeverity(LogSeverity.All);

        try {
            if ("logthrow".equals(mode)) {
                logThrow();
            } else {
                DebugLog.getInstance().setStdOut(console);
                normal();
                breaks();
                tooLong();
                filter();
                volume(mode);
                if (limited) {
                    quota();
                    mainLoop();
                    brokenBookkeeping();
                    timing();
                }
                consoleLines(mode);
            }
        } finally {
            cmd.close();
            if (get(DebugLog.class, "logFileLogger", DebugLog.getInstance()) instanceof ZLogger opened) {
                opened.close();
            }
            try (Stream<Path> files = Files.walk(cache)) {
                files.sorted(java.util.Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
            }
        }
        if (failed > 0) {
            OUT.println("command-log-guard FAIL " + failed);
            System.exit(1);
        }
        OUT.println("command-log-guard OK mode=" + mode);
        System.exit(0);
    }

    /** 正常內容：四種組態都逐字元等於原版格式。 */
    private static void normal() throws Exception {
        UdpConnection c = conn(ID + " (owner=76561190000000002)", player("小明🐱", 10629.4F, 9341.2F, 1F), player("Second One", 5F, 6F, -1F));
        fresh();
        send(c, 0, "vehicle", "damageWindow", table());
        send(c, 1, "MinidoracatX", "a_b-c.d", null);
        send(c, -1, "路徑\\n", "say \"hi\" @ 1,2,3", null);
        send(conn("203.0.113.7", player("n", 0F, 0F, 0F)), 0, "", "", null);
        String head = " " + ID + " (owner=76561190000000002) \"";
        expect("正常內容逐字元等於原版（家庭共享、非 Steam、分割畫面、中文、emoji、反斜線、引號、空字串）", bodies().equals(List.of(
                head + "小明🐱\" vehicle.damageWindow @ 10629,9341,1.",
                head + "Second One\" MinidoracatX.a_b-c.d @ 5,6,-1.",
                head + "小明🐱\" 路徑\\n.say \"hi\" @ 1,2,3 @ 10629,9341,1.",
                " 203.0.113.7 \"n\" . @ 0,0,0.")));
    }

    /** 控制字元、斷行、雙向文字控制符放在 module、command、名字三處。 */
    private static void breaks() throws Exception {
        StringBuilder raw = new StringBuilder();
        StringBuilder want = new StringBuilder();
        for (char c = 0; c < 0x20; c++) {
            raw.append(c);
            want.append((char) (0x2400 + c));
        }
        raw.append('\u007F').append("\u0080\u0085\u009F\u2028\u2029\u061C\u200E\u200F\u202A\u202E\u2066\u2069");
        want.append('\u2421').append("\uFFFD".repeat(12));
        String kept = "\u00A0\u200D\u200B\u2010\u2027\u202F\u2065\u206A";   // 緊鄰範圍外的字與 ZWJ 不動
        raw.append(kept);
        want.append(kept);
        String bad = raw.toString();
        String ok = want.toString();
        UdpConnection c = conn(ID, player("a" + bad, 1F, 2F, 0F));
        fresh();
        send(c, 0, "m" + bad, "c" + bad, table());
        send(conn(ID, player("a", 1F, 2F, 0F)), 0, "m", "first\nsecond", null);
        // 超過 128 字，斷行在留下來的頭尾裡
        send(conn(ID, player("a", 1F, 2F, 0F)), 0, "m", "a\n".repeat(40) + "x".repeat(60) + "\r\u202E".repeat(12), null);
        String text = text();
        String expected = " " + ID + " \"a" + ok + "\" m" + ok + ".c" + ok + " @ 1,2,0.";
        if (clean) {
            expect("控制字元與斷行：三筆指令恰三行，每個字一對一換成看得見的字，截短的那筆頭尾也換",
                    bodies().equals(List.of(expected, " " + ID + " \"a\" m.first\u240Asecond @ 1,2,0.",
                            " " + ID + " \"a\" m." + "a\u240A".repeat(40) + "[...cut 60 chars...]" + "\u240D\uFFFD".repeat(12) + " @ 1,2,0."))
                            && text.lines().allMatch(l -> !BREAKS.matcher(l).find()));
        } else {
            expect("負對照：原版三筆指令寫成 " + text.lines().count() + " 行", text.lines().anyMatch(l -> l.equals("second @ 1,2,0.")));
        }
    }

    private static void tooLong() throws Exception {
        UdpConnection c = conn(ID, player("u".repeat(500), 1F, 2F, 0F));
        fresh();
        String huge = "h".repeat(80) + "x".repeat(32_600) + "t".repeat(24);
        send(c, 0, huge, huge, null);
        UdpConnection n = conn(ID, player("n", 1F, 2F, 0F));
        send(n, 0, "m".repeat(127), "c".repeat(128), null);
        send(n, 0, "m".repeat(129), "c", null);
        // 第 80 個字是 emoji 的前半、倒數第 24 個字是另一個 emoji 的後半
        send(n, 0, "e", "a".repeat(79) + "🐱" + "b".repeat(60) + "🐱" + "z".repeat(23), null);
        List<String> rows = bodies();
        expect("超長：四筆指令四行（實際 " + rows.size() + "）", rows.size() == 4);
        if (clean) {
            String cut = "h".repeat(80) + "[...cut 32600 chars...]" + "t".repeat(24);
            expect("超長：三欄各自留前 80、後 24，標明拿掉幾字，座標還在（該行 " + rows.get(0).length() + " 字）", rows.get(0).equals(
                    " " + ID + " \"" + "u".repeat(80) + "[...cut 396 chars...]" + "u".repeat(24) + "\" " + cut + "." + cut + " @ 1,2,0."));
            expect("上限：127、128 字原樣，129 字才截", rows.get(1).equals(" " + ID + " \"n\" " + "m".repeat(127) + "." + "c".repeat(128) + " @ 1,2,0.")
                    && rows.get(2).equals(" " + ID + " \"n\" " + "m".repeat(80) + "[...cut 25 chars...]" + "m".repeat(24) + ".c @ 1,2,0."));
            expect("切點不切開 emoji", rows.get(3).equals(
                    " " + ID + " \"n\" e." + "a".repeat(79) + "[...cut 64 chars...]" + "z".repeat(23) + " @ 1,2,0."));
        } else {
            expect("負對照：原版第一行有 " + rows.get(0).length() + " 字", rows.get(0).length() > 65_000);
        }
    }

    /** ClientCommandFilter 擋掉的不寫、照樣派送。 */
    @SuppressWarnings("unchecked")
    private static void filter() throws Exception {
        Class<?> type = Class.forName("zombie.network.GameServer$CCFilter");
        Constructor<?> ctor = type.getDeclaredConstructor();
        ctor.setAccessible(true);
        Object deny = ctor.newInstance();
        Field name = type.getDeclaredField("command");
        name.setAccessible(true);
        name.set(deny, "quiet");
        HashMap<String, Object> filters = (HashMap<String, Object>) get(GameServer.class, "ccFilters", null);
        filters.put("m", deny);
        fresh();
        UdpConnection c = conn(ID, player("n", 1F, 2F, 0F));
        send(c, 0, "m", "quiet", null);
        send(c, 0, "m", "loud", null);
        filters.clear();
        expect("過濾設定照舊：擋掉的不寫檔，沒擋的照寫", bodies().equals(List.of(" " + ID + " \"n\" m.loud @ 1,2,0.")));
    }

    /** 額度走完整收包流程：同一連線連續 1,500 筆，每筆都派送；寫出的加略過的等於送出的。 */
    private static void volume(String mode) throws Exception {
        if (limited) {
            CommandLogGuard.resetForTest(false);
        }
        fresh();
        UdpConnection c = conn(ID, player("volume", 1F, 2F, 0F), player("volume\" Two", 1F, 2F, 0F));
        String m = "m".repeat(128);
        String s = "c".repeat(128);
        int n = 1_500;
        long t0 = System.nanoTime();
        for (int i = 0; i < n; i++) {
            send(c, i & 1, m, s, null);   // 主角與名字含引號的副角色輪流：共用一份額度
            queued.clear();
        }
        long refill = (System.nanoTime() - t0) / 1_000_000L * CommandLogGuard.REFILL_PER_SEC / 1000;
        if (limited) {
            CommandLogGuard.sweep(cmd, CommandLogGuard.nowMs() + CommandLogGuard.NOTE_MS);
        }
        String text = text();
        List<String> rows = text.lines().filter(l -> l.contains("\" " + m + "." + s + " @ ")).toList();
        long bytes = rows.stream().mapToLong(l -> l.length() + System.lineSeparator().length()).sum();
        long skipped = 0;
        for (Matcher k = SKIP.matcher(text); k.find(); ) {
            volumeSkips++;
            skipped += Long.parseLong(k.group(2));
        }
        if (limited) {
            expect("同一連線兩個角色共 " + n + " 筆：寫出 " + rows.size() + "＋略過 " + skipped + "，一般行合計 " + bytes + " bytes（額度 262,144，測試期間補 " + refill + "）",
                    rows.size() + skipped == n && skipped > 0 && bytes > CommandLogGuard.BURST - 400 && bytes <= CommandLogGuard.BURST + refill);
        } else {
            expect("負對照（" + mode + "）：" + n + " 筆全部寫出 " + rows.size() + " 行，" + bytes + " bytes", rows.size() == n && skipped == 0);
        }
    }

    /** 記帳那一步：和 write 一樣拿 line 組好的行。 */
    private static boolean over(String idStr, String username, String command, long now) {
        return CommandLogGuard.overLimit(cmd, CommandLogGuard.line(idStr, username, "m", command, 1, 2, 0), now);
    }

    /** 真的寫一次，量檔案長多少。 */
    private static int cost(String username, String command) {
        fresh();
        cmd.write(CommandLogGuard.line("a", username, "m", command, 1, 2, 0));
        int cost = (int) file().length();
        fresh();
        return cost;
    }

    /** 額度：自己給時鐘，算得出每一筆的去處。 */
    private static void quota() throws Exception {
        CommandLogGuard.resetForTest(false);
        String a = "c".repeat(66);
        int cost = cost("n", a);
        long t = 5_000_000L;
        int fit = CommandLogGuard.BURST / cost;
        int wrote = 0;
        for (int i = 0; i < fit; i++) {
            wrote += over("a", "n", a, t) ? 0 : 1;
        }
        expect("額度 256 KB：同一毫秒 " + fit + " 筆、每筆 " + cost + " bytes（量自檔案）全部放行，還沒有略過行", wrote == fit && bodies().isEmpty());
        expect("下一筆略過，並立刻寫一行略過行", over("a", "n", a, t)
                && bodies().equals(List.of("[mdc-skip] a skipped 1 commands, " + cost + " bytes, in 0s.")));
        expect("另一個 idStr 不受影響；同 idStr 不同名字共用額度", !over("b", "n", "c", t) && over("a", "n2", a, t));
        int skipped = 1;   // 上一行 n2 那筆，和 a 一樣是 t 時略過
        int passed = 0;
        long bytes = cost + 1;
        for (long now = t + 100; now < t + CommandLogGuard.NOTE_MS; now += 100) {   // 每秒 10 筆，連續 59.9 秒
            if (over("a", "n", a, now)) {
                skipped++;
                bytes += cost;
            } else {
                passed++;
            }
        }
        expect("每秒補 256 bytes：59.9 秒內放行 " + passed + " 筆、略過 " + skipped + " 筆，60 秒內不再寫略過行",
                passed == ((CommandLogGuard.BURST % cost) * 1000L + 59_900L * 256) / (cost * 1000L) && bodies().size() == 1);
        CommandLogGuard.sweep(cmd, t + 59_999);
        int early = bodies().size();
        CommandLogGuard.sweep(cmd, t + 60_000);
        expect("停手後：滿 60 秒才補寫一行，筆數、bytes、秒數都對", early == 1 && bodies().size() == 2
                && bodies().get(1).equals("[mdc-skip] a skipped " + skipped + " commands, " + bytes + " bytes, in 60s."));
        CommandLogGuard.sweep(cmd, t + 140_000);
        expect("沒有新的略過就不再寫", bodies().size() == 2);

        String exact = "c".repeat(66 + 128 - cost);   // 每筆恰 128 bytes，2,048 筆剛好用完
        for (int i = 0; i < CommandLogGuard.BURST / 128; i++) {
            over("e", "n", exact, t);
        }
        int denied = 0;
        while (denied < 20 && over("e", "n", exact, t + (denied + 1) * 50L)) {
            denied++;
        }
        expect("剛好補足就放行：用完後每 50 毫秒試一次，第 10 次（滿 0.5 秒、128 bytes）放行，前面略過 " + denied + " 次", denied == 9);

        String wide = "名字🐱é";
        int wideCost = cost(wide, "c");
        int wideFit = 0;
        while (wideFit <= CommandLogGuard.BURST / wideCost && !over("w", wide, "c", t)) {
            wideFit++;
        }
        expect("非 ASCII 用 UTF-8 的 bytes 計（每筆 " + wideCost + "，量自檔案）", wideFit == CommandLogGuard.BURST / wideCost);

        CommandLogGuard.resetForTest(false);
        for (int i = 0; i < 5_000; i++) {
            over("u" + i, "n", "c", t);
        }
        CommandLogGuard.sweep(cmd, t + CommandLogGuard.FULL_MS - 1);
        int before = CommandLogGuard.trackedForTest();
        CommandLogGuard.sweep(cmd, t + CommandLogGuard.FULL_MS);
        expect("記帳不會一直長：5,000 個帳號補滿後拿掉（" + before + " → " + CommandLogGuard.trackedForTest() + "）",
                before == 5_000 && CommandLogGuard.trackedForTest() == 0);
        CommandLogGuard.resetForTest(false);
    }

    /** 沒有人再下指令時，主迴圈的 tick 自己補寫。這個 JVM 帶 {@code -Dmdc.mainLoopWatchdog=0}：看門狗關掉也要補。 */
    private static void mainLoop() throws Exception {
        CommandLogGuard.resetForTest(false);
        fresh();
        long t = CommandLogGuard.nowMs() - 61_000;
        int written = 0;
        while (written < 20_000 && !over("a", "n", "c", t)) {
            written++;
        }
        over("a", "n", "c", t);
        int before = bodies().size();
        MainLoopWatchdog.tick(null);
        List<String> rows = bodies();
        MainLoopWatchdog.tick(null);
        expect("主迴圈的 tick 補寫停手帳號的略過行，之後不重複（看門狗開關=" + System.getProperty("mdc.mainLoopWatchdog") + "）",
                "0".equals(System.getProperty("mdc.mainLoopWatchdog")) && before == 1 && rows.size() == 2
                        && rows.get(1).startsWith("[mdc-skip] a skipped 1 commands, ") && bodies().size() == 2);
        CommandLogGuard.resetForTest(false);
    }

    /** 記帳出錯：照常寫檔、照常派送。 */
    private static void brokenBookkeeping() throws Exception {
        CommandLogGuard.resetForTest(true);
        fresh();
        UdpConnection c = conn(ID, player("n", 1F, 2F, 0F));
        send(c, 0, "m", "a\nb", null);
        send(c, 0, "m", "c", null);
        expect("記帳出錯：兩筆都照常寫（格式處理還在）、照常派送", CommandLogGuard.anomaliesForTest() == 2
                && bodies().equals(List.of(" " + ID + " \"n\" m.a\u240Ab @ 1,2,0.", " " + ID + " \"n\" m.c @ 1,2,0.")));
        CommandLogGuard.resetForTest(false);
    }

    /** 首次生效、anomaly 各印一次；略過行在 console 也有一份。 */
    private static void consoleLines(String mode) {
        String text = console.toString(StandardCharsets.UTF_8);
        String tag = "[MinidoracatJavaPatch][CommandLogGuard] ";
        expect("console：首次生效" + ("vanilla".equals(mode) ? "零行" : "恰一行，帶 mode=" + mode),
                count(text, tag) == 0 ? "vanilla".equals(mode) : count(text, tag + "首次生效 mode=" + mode + "（") == 1);
        if (limited) {
            expect("console：anomaly 恰一行（記帳壞了兩次），略過行也有一份",
                    count(text, tag + "anomaly reason=NullPointerException") == 1 && count(text, tag + ID + " skipped ") == volumeSkips);
        }
    }

    private static int count(String text, String needle) {
        return (text.length() - text.replace(needle, "").length()) / needle.length();
    }

    /** console 寫不進去：RuntimeException 不影響紀錄檔與派送，OutOfMemoryError 照常外拋。 */
    private static void logThrow() throws Exception {
        DebugLog.getInstance().setStdOut(new OutputStream() {
            @Override
            public void write(int b) {
                if (thrown instanceof RuntimeException e) {
                    throw e;
                }
                if (thrown instanceof Error e) {
                    throw e;
                }
            }
        });
        thrown = new IllegalStateException("logthrow");
        expect("自驗：DebugLog.log 丟 IllegalStateException", selfCheck() == thrown);
        fresh();
        UdpConnection c = conn(ID, player("n", 1F, 2F, 0F));
        send(c, 0, "m", "a", null);
        CommandLogGuard.resetForTest(true);
        send(c, 0, "m", "b", null);
        CommandLogGuard.resetForTest(false);
        expect("首次生效與 anomaly 印不出來：照常寫檔、照常派送", CommandLogGuard.anomaliesForTest() == 1
                && bodies().equals(List.of(" " + ID + " \"n\" m.a @ 1,2,0.", " " + ID + " \"n\" m.b @ 1,2,0.")));
        String line = CommandLogGuard.line(ID, "n", "m".repeat(128), "c".repeat(128), 1, 2, 0);   // 320 bytes 左右，1,000 筆會超過額度
        fresh();
        for (int i = 0; i < 1_000; i++) {
            CommandLogGuard.write(cmd, line);
        }
        expect("略過行印不出來：紀錄檔照樣有一行", CommandLogGuard.anomaliesForTest() == 1
                && bodies().stream().filter(b -> b.startsWith("[mdc-skip] ")).count() == 1);
        thrown = new OutOfMemoryError("logthrow");
        expect("自驗：DebugLog.log 丟 OutOfMemoryError", selfCheck() == thrown);
        CommandLogGuard.resetForTest(false);
        Throwable got = null;
        try {
            for (int i = 0; i < 1_000; i++) {
                CommandLogGuard.write(cmd, line);
            }
        } catch (OutOfMemoryError e) {
            got = e;
        }
        expect("console 丟 OutOfMemoryError：照常外拋", got == thrown);
        thrown = null;
    }

    private static Throwable selfCheck() {
        try {
            DebugLog.log("[CommandLogGuardTest] self-check");
        } catch (Throwable t) {
            return t;
        }
        return null;
    }

    /** 只報告、不設閾值：同一個 JVM 交錯寫原版那一行與守門那一行，看多花多少。 */
    private static void timing() {
        int n = 40_000;   // 200 個 idStr、每個 200 筆，不會碰到額度
        long[][] ns = new long[2][n];
        long guardOnly = 0;
        String user = "Player1";
        String module = "ModuleName";
        String command = "commandName";
        for (int round = 0; round < 3; round++) {   // 前兩輪暖機
            fresh();
            CommandLogGuard.resetForTest(false);
            for (int i = 0; i < n; i++) {
                String id = "7656119000000" + (1000 + i % 200);
                for (int k = 0; k < 2; k++) {
                    int arm = i + k & 1;
                    long t0 = System.nanoTime();
                    if (arm == 0) {
                        cmd.write(id + " \"" + user + "\" " + module + "." + command + " @ " + i + "," + k + "," + round);
                    } else {
                        CommandLogGuard.write(cmd, CommandLogGuard.line(id, user, module, command, i, k, round));
                    }
                    ns[arm][i] = System.nanoTime() - t0;
                }
            }
            int m = 1_000_000;
            CommandLogGuard.resetForTest(false);
            long t0 = System.nanoTime();
            for (int i = 0; i < m; i++) {   // 每筆隔 1 秒：不碰到額度，也不寫檔
                CommandLogGuard.overLimit(cmd, CommandLogGuard.line(ID, user, module, command, i, 0, 0), i * 1_000L);
            }
            guardOnly = (System.nanoTime() - t0) / m;
        }
        for (int arm = 0; arm < 2; arm++) {
            java.util.Arrays.sort(ns[arm]);
            OUT.println("cmdlog timing " + (arm == 0 ? "原版" : "守門") + "組字串到寫完檔，交錯 " + n + " 筆：p50=" + ns[arm][n / 2]
                    + " ns p99=" + ns[arm][n * 99 / 100] + " ns mean=" + java.util.Arrays.stream(ns[arm]).sum() / n + " ns");
        }
        OUT.println("cmdlog timing 只算守門（組字串、檢查四欄、記帳，不寫檔）1,000,000 筆：平均 " + guardOnly + " ns");
        CommandLogGuard.resetForTest(false);
    }

    // ---- 共用 ----

    private static void send(UdpConnection c, int index, String module, String command, KahluaTable args) throws Exception {
        int before = queued.size();
        receive.invoke(null, packet(index, module, command, args), c, (short) 0);
        List<Object> e = queued.size() == before + 1 ? event(queued.get(before)) : List.of();
        IsoPlayer sender = c.players[Math.max(index, 0)];
        boolean same = e.size() == 4 && e.get(0).equals(module) && e.get(1).equals(command) && e.get(2) == sender
                && (args == null ? e.get(3) == null : sameTable(args, (KahluaTable) e.get(3)));
        if (!same) {
            expect("指令照常派送一次，module、command、玩家、參數都是原值", false);
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Object> event(Object q) throws Exception {
        return (List<Object>) q.getClass().getField("a").get(q);
    }

    private static boolean sameTable(KahluaTable a, KahluaTable b) {
        return b != null && b.len() == a.len() && a.rawget("text").equals(b.rawget("text")) && a.rawget("n").equals(b.rawget("n"));
    }

    private static KahluaTable table() {
        KahluaTable t = LuaManager.platform.newTable();
        t.rawset("text", "line1\nline2\u2028");
        t.rawset("n", 42.0);
        return t;
    }

    private static ByteBufferReader packet(int index, String module, String command, KahluaTable args) throws Exception {
        BUF.clear();
        BUF.put((byte) index);
        for (String s : new String[]{module, command}) {
            byte[] b = s.getBytes(StandardCharsets.UTF_8);
            BUF.putShort((short) b.length).put(b);
        }
        BUF.put((byte) (args == null ? 0 : 1));
        if (args != null) {
            TableNetworkUtils.save(args, new ByteBufferWriter(BUF));
        }
        BUF.flip();
        return new ByteBufferReader(BUF);
    }

    private static void fresh() {
        queued.clear();
        cmd.recreateLogFile();
    }

    private static File file() {
        return new File(LoggerManager.getLogFilePath("cmd"));
    }

    private static String text() throws Exception {
        return Files.readString(file().toPath()).replace(System.lineSeparator(), "\n");
    }

    /** 每一行去掉時間戳；時間戳不合格式就整行回傳（比對會紅）。 */
    private static List<String> bodies() throws Exception {
        List<String> out = new ArrayList<>();
        String text = text();
        if (text.isEmpty()) {
            return out;
        }
        for (String l : text.substring(0, text.length() - 1).split("\n", -1)) {
            Matcher m = ROW.matcher(l);
            out.add(m.matches() ? m.group(1) : l);
        }
        return out;
    }

    private static IsoPlayer player(String name, float x, float y, float z) throws Exception {
        IsoPlayer p = alloc(IsoPlayer.class);
        p.username = name;
        p.setX(x);
        p.setY(y);
        p.setZ(z);
        return p;
    }

    private static UdpConnection conn(String idStr, IsoPlayer... players) throws Exception {
        UdpConnection c = alloc(UdpConnection.class);
        c.players = java.util.Arrays.copyOf(players, 4);
        c.setIDStr(idStr);
        return c;
    }

    private static Object call(Class<?> owner, String name, String arg) throws Exception {
        Method m = owner.getDeclaredMethod(name, String.class);
        m.setAccessible(true);
        return m.invoke(null, arg);
    }

    private static Object get(Class<?> owner, String name, Object on) throws Exception {
        Field f = owner.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(on);
    }

    @SuppressWarnings({"deprecation", "removal", "unchecked"})
    private static <T> T alloc(Class<T> type) throws Exception {
        Field theUnsafe = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        return (T) ((sun.misc.Unsafe) theUnsafe.get(null)).allocateInstance(type);
    }

    private static void expect(String what, boolean ok) {
        OUT.println((ok ? "clg pass  " : "clg FAIL  ") + what);
        if (!ok) {
            failed++;
        }
    }
}
