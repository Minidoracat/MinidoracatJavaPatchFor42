package zombie.mdc;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import zombie.ZomboidFileSystem;
import zombie.characters.IsoPlayer;
import zombie.core.Core;
import zombie.core.logger.LoggerManager;
import zombie.core.logger.ZLogger;
import zombie.core.network.ByteBufferReader;
import zombie.core.network.ByteBufferWriter;
import zombie.core.raknet.UdpConnection;
import zombie.core.raknet.UdpEngine;
import zombie.debug.DebugLog;
import zombie.debug.DebugType;
import zombie.debug.LogSeverity;
import zombie.network.ConnectionManager;
import zombie.network.GameServer;
import zombie.network.PVPLogTool;
import zombie.network.PacketTypes;
import zombie.network.ServerOptions;
import zombie.network.ServerWorldDatabase;
import zombie.network.chat.ChatServer;
import zombie.network.packets.AddUserlogPacket;
import zombie.network.packets.AddWarningPointPacket;
import zombie.network.packets.INetworkPacket;
import zombie.network.packets.RemoveUserlogPacket;
import zombie.network.packets.connection.GoogleAuthPacket;
import zombie.network.packets.connection.LoginPacket;

/**
 * W131 引擎紀錄檔一筆一行：真的封包（位元組流進）、真的 {@code ChatServer}／{@code PVPLogTool}／{@code ConnectionManager} 寫進真的 {@code ZLogger}
 * （暫存快取目錄）。連線只替換 RakNet 的送出端。
 * argv：{@code vanilla}（只有 jar）／{@code off} 是負對照，{@code on} 是出貨組態。
 */
public final class LogLineGuardTest {
    private static final java.io.PrintStream OUT = System.out;
    private static final String STAMP = "\\[\\d\\d-\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d\\.\\d{3}\\]";
    private static final Pattern ROW = Pattern.compile(STAMP + "(.*)", Pattern.DOTALL);
    /** Python str.splitlines 認得的斷行字元（分析工具會用到的最寬標準）。 */
    private static final Pattern BREAKS = Pattern.compile("[\\r\\u000B\\f\\u001C-\\u001E\\u0085\\u2028\\u2029]");
    /** 帶換行的內容。 */
    private static final String TWO = "x\nsecond line";
    private static final String TWO_SHOWN = "x\u240Asecond line";
    private static final List<String> LINES = List.of("chat", "user", "admin", "connections", "item", "map", "pvp");
    /** 帶換行的帳號名。 */
    private static final String NAME = "ab\ncd";
    private static final String NAME_SHOWN = "ab\u240Acd";

    private static int failed;
    private static boolean on;
    private static final ByteArrayOutputStream console = new ByteArrayOutputStream();

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        on = "on".equals(mode);
        Path cache = Files.createTempDirectory("mdc-logline");
        ZomboidFileSystem.instance.setCacheDir(cache.toString());
        GameServer.server = true;
        DebugType.General.setLogSeverity(LogSeverity.All);
        DebugLog.getInstance().setStdOut(console);
        try {
            if (!"vanilla".equals(mode)) {
                expect("自驗：argv=" + mode + " 與 -Dmdc.logLineGuard=" + System.getProperty("mdc.logLineGuard") + " 相符", LogLineGuard.ON == on);
                expect("parse：null／亂寫→on、0／ OFF →off", LogLineGuard.parse(null) && LogLineGuard.parse("x")
                        && !LogLineGuard.parse("0") && !LogLineGuard.parse(" OFF "));
                banner(mode);
            }
            normal();
            otherFiles();
            endings();
            breaks();
            lengths();
            setUpNetwork();
            userFile();
            adminFile();
            chatFile();
            accountNames(mode);
            threads();
            rotating(mode);
            timing();
        } finally {
            closeAll();
            try (Stream<Path> files = Files.walk(cache)) {
                files.sorted(java.util.Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
            }
            expect("暫存目錄刪乾淨了（開過的檔都關了）", !Files.exists(cache));
        }
        if (failed > 0) {
            OUT.println("log-line-guard FAIL " + failed);
            System.exit(1);
        }
        OUT.println("log-line-guard OK mode=" + mode);
        System.exit(0);
    }

    /** 正常內容：三種組態、七個檔、三個多載與接續寫，都逐字元等於原版格式。 */
    private static void normal() throws Exception {
        String text = "76561190000000001 \"小明🐱 é\" say \"hi\" @ 1,2,3 100% \\n path\\to (owner=2)";
        List<String> bad = new ArrayList<>();
        for (String name : LINES) {
            ZLogger log = fresh(name);
            log.write(text);
            log.write(text, "info");
            log.write(text, "", false);
            log.write("接續 " + text, null, true);
            log.write(text + "\n");
            log.write("x".repeat(4096), "IMPORTANT");
            if (!bodies(name).equals(List.of(" " + text + ".", "[info] " + text + ".", " " + text + ".", "接續 " + text, " " + text + ".",
                    "[IMPORTANT] " + "x".repeat(4096) + "."))) {
                bad.add(name);
            }
        }
        expect("正常內容逐字元等於原版（" + LINES.size() + " 個檔 × 6 種寫法，含中文、emoji、引號、反斜線、句尾換行、4,096 字）" + bad, bad.isEmpty());
    }

    /** 其他檔：Tab 分欄與一次寫多行是 MOD 的正常內容，一個字都不動；例外堆疊照原版多行。 */
    private static void otherFiles() throws Exception {
        List<String> bad = new ArrayList<>();
        String text = "a\tb\tc\r\nsecond\u2028" + "z".repeat(9_000);
        // null：MOD 的 writeLog(nil, …)
        for (String name : Arrays.asList("MinidoracatQuest", "PerkLog", "ClientActionLog", "cmd", "Chat2", "users", null)) {
            fresh(name).write(text);
            if (!read(name).replaceAll(STAMP, "[T]").equals("[T] " + text + "." + System.lineSeparator())) {
                bad.add(name);
            }
        }
        expect("不在清單的 7 個檔（含名稱是 null 的）逐字元等於原版（Tab、多行、9,000 字）" + bad, bad.isEmpty());
        fresh("chat").write(new IllegalStateException("one\ntwo"));
        expect("例外堆疊照原版多行", read("chat").startsWith("java.lang.IllegalStateException: one\ntwo") && read("chat").lines().count() > 3);
    }

    /** 句尾換行只丟一個；空字串、null 照原版由 write 接住例外、一行都不寫。 */
    private static void endings() throws Exception {
        ZLogger log = fresh("chat");
        log.write("a\n\n");
        log.write("b\r\n");
        log.write("\n");
        log.write("");
        log.write((String) null);
        log.write("c\nd\n", null, true);
        String want = on ? "[T] a\u240A.\n[T] b\u240D.\n[T] .\nc\u240Ad\n" : "[T] a\n.\n[T] b\r.\n[T] .\nc\nd\n";
        expect("句尾：只丟一個換行，其餘" + (on ? "換成看得見的字" : "原樣（負對照）") + "；空字串與 null 都不寫",
                read("chat").replace(System.lineSeparator(), "\n").replaceAll(STAMP, "[T]").equals(want));
    }

    private static void breaks() throws Exception {
        StringBuilder raw = new StringBuilder("s");
        StringBuilder shown = new StringBuilder("s");
        for (char c = 0; c < 0x20; c++) {
            raw.append(c);
            shown.append((char) (0x2400 + c));
        }
        raw.append("\u007F\u0080\u0085\u009F\u2028\u2029\u061C\u200E\u200F\u202A\u202E\u2066\u2069\u00A0\u200D\u202Fe");
        shown.append("\u2421").append("\uFFFD".repeat(12)).append("\u00A0\u200D\u202Fe");
        List<String> bad = new ArrayList<>();
        for (String name : LINES) {
            fresh(name).write(raw.toString(), "info");
            String text = read(name);
            if (!text.replaceAll(STAMP, "[T]").equals("[T][info] " + (on ? shown : raw) + "." + System.lineSeparator())
                    || BREAKS.matcher(text.replace(System.lineSeparator(), "\n")).find() == on) {
                bad.add(name);
            }
        }
        expect((on ? "控制字元、斷行、雙向文字控制符一對一換字，七個檔都是一筆一行" : "負對照：同一筆在七個檔都是原字串，斷成好幾行") + bad, bad.isEmpty());
    }

    /** 上限：4,096 字原樣，4,097 字起留前 3,000 後 1,000。 */
    private static void lengths() throws Exception {
        ZLogger log = fresh("user");
        log.write("h".repeat(3_000) + "t".repeat(1_096) + "\n");
        log.write("h".repeat(3_000) + "x".repeat(97) + "t".repeat(1_000) + "\n");
        // 第 3,000 個字是 emoji 的前半、倒數第 1,000 個字是另一個 emoji 的後半
        log.write("h".repeat(2_999) + "🐱" + "x".repeat(500) + "🐱" + "t".repeat(999));
        log.write("h\n".repeat(20_000));
        List<String> rows = bodies("user");
        if (on) {
            expect("4,096 字原樣；4,097 字留頭尾並標明拿掉 97 字；切點不切開 emoji；頭尾也換字", rows.equals(List.of(
                    " " + "h".repeat(3_000) + "t".repeat(1_096) + ".",
                    " " + "h".repeat(3_000) + "[...cut 97 chars...]" + "t".repeat(1_000) + ".",
                    " " + "h".repeat(2_999) + "[...cut 504 chars...]" + "t".repeat(999) + ".",
                    " " + "h\u240A".repeat(1_500) + "[...cut 35999 chars...]" + "\u240Ah".repeat(500) + ".")));
        } else {
            expect("負對照：原版四筆寫成 " + rows.size() + " 行，最長的一筆照寫", rows.size() == 20_003 && file("user").length() > 45_000);
        }
    }

    /** 使用者：真的 LoginPacket（版本不符）與 GoogleAuthPacket。 */
    private static void userFile() throws Exception {
        fresh("user");
        CaptureConnection c = conn("76561190000000001", null);
        LoginPacket login = new LoginPacket();
        receive(login, c, TWO, "pw", TWO);
        String version = Core.getInstance().getVersionNumber();
        String shown = " access denied: user \"" + TWO_SHOWN + "\" client version (" + TWO_SHOWN + ") does not match server version (" + version + ").";
        List<String> rows = bodies("user");
        OUT.println("llg info  使用者檔：LoginPacket 一筆寫成 " + rows.size() + " 行");
        expect(on ? "登入版本不符：一筆一行，兩個換行都看得見" : "負對照：登入版本不符，一筆寫成 " + rows.size() + " 行",
                on ? rows.equals(List.of(shown)) : rows.size() == 3 && rows.get(1).startsWith("second line"));
        expect("回給客戶端的拒絕理由仍是原字串", c.sent(PacketTypes.PacketType.AccessDenied, "ClientVersionMismatch##" + TWO + "##" + version));

        fresh("user");
        receive(new LoginPacket(), c, "u".repeat(32_000), "pw", "v".repeat(32_000));
        rows = bodies("user");
        OUT.println("llg info  使用者檔：兩欄各 32,000 字的一筆寫成 " + rows.getFirst().length() + " 字");
        expect("兩欄各 32,000 字：" + (on ? "整筆 4,000 字左右" : "負對照：原版整筆 64,000 字以上"),
                rows.size() == 1 && (on ? rows.getFirst().length() < 4_096 : rows.getFirst().length() > 64_000));

        fresh("user");
        receive(new GoogleAuthPacket(), c, TWO, "000000");
        rows = bodies("user");
        expect(on ? "Google 驗證碼不符：一筆一行" : "負對照：Google 驗證碼不符，一筆寫成 " + rows.size() + " 行",
                rows.size() == (on ? 1 : 2) && rows.getFirst().startsWith(" access denied: user \"" + (on ? TWO_SHOWN : "x")));
    }

    /** 管理員：三個封包的理由與內容；資料庫裡存的仍是原字串。 */
    private static void adminFile() throws Exception {
        CaptureConnection c = conn("76561190000000001", "Mod");
        fresh("admin");
        receive(new AddUserlogPacket(), c, "target", "WarningPoint", TWO);
        List<String> add = bodies("admin");
        String stored = userlogText();
        fresh("admin");
        ByteBuffer bb = ByteBuffer.allocate(1_024);
        ByteBufferWriter w = new ByteBufferWriter(bb);
        w.putUTF("target");
        w.putUTF(TWO);
        w.putInt(3);
        bb.flip();
        AddWarningPointPacket warn = new AddWarningPointPacket();
        warn.parse(new ByteBufferReader(bb), c);
        warn.processServer(PacketTypes.PacketType.AddWarningPoint, c);
        List<String> point = bodies("admin");
        fresh("admin");
        receive(new RemoveUserlogPacket(), c, "target", TWO, TWO);
        List<String> remove = bodies("admin");
        OUT.println("llg info  管理員檔：三個封包各一筆，寫成 " + add.size() + "／" + point.size() + "／" + remove.size() + " 行");
        if (on) {
            expect("三個管理員封包各一筆一行", add.equals(List.of(" Mod added log on user target, log: " + TWO_SHOWN + "."))
                    && point.equals(List.of(" Mod added 3 warning point(s) on target, reason:" + TWO_SHOWN + "."))
                    && remove.equals(List.of(" Mod removed log on user target, type:" + TWO_SHOWN + ", log: " + TWO_SHOWN + ".")));
        } else {
            expect("負對照：三個管理員封包各寫成 2、2、3 行", add.size() == 2 && point.size() == 2 && remove.size() == 3);
        }
        expect("資料庫存的紀錄仍是原字串", TWO.equals(stored));
    }

    /** 聊天：玩家訊息、密語、公告；別的玩家收到的仍是原字串。 */
    private static void chatFile() throws Exception {
        ChatServer chat = ChatServer.getInstance();
        LoggerManager.getLogger("chat").close();   // init 會換一個新的 chat logger，舊的沒人關
        chat.init();
        CaptureConnection a = conn("76561190000000001", "Alice");
        CaptureConnection b = conn("76561190000000002", "Bob");
        chat.initPlayer(a.playerIds[0]);
        chat.initPlayer(b.playerIds[0]);
        fresh("chat");
        b.packets.clear();
        ByteBuffer bb = ByteBuffer.allocate(8_192);
        ByteBufferWriter w = new ByteBufferWriter(bb);
        w.putInt(generalId());
        w.putUTF("Alice");
        w.putUTF(TWO);
        w.putBoolean(false);
        bb.flip();
        chat.processMessageFromPlayerPacket(new ByteBufferReader(bb), a);
        List<String> rows = bodies("chat").stream().map(r -> r.replaceFirst("chat=[^,]*,", "chat=T,")).toList();
        String said = "ChatMessage{chat=T, author='Alice', text='" + TWO_SHOWN + "'}";
        OUT.println("llg info  聊天檔：一則訊息記兩筆，寫成 " + rows.size() + " 行");
        expect(on ? "聊天訊息：收到與送出各一筆一行" : "負對照：一則聊天訊息記兩筆，寫成 " + rows.size() + " 行", on
                ? rows.equals(List.of("[info] Got message:" + said + ".", "[info] Message " + said + " sent to chat (id = " + generalId() + ") members."))
                : rows.size() == 4 && rows.get(1).startsWith("second line"));
        expect("別的玩家收到的聊天仍是原字串", b.packets.stream().anyMatch(p -> new String(p, StandardCharsets.UTF_8).contains(TWO)));

        fresh("chat");
        bb = ByteBuffer.allocate(65_536);
        w = new ByteBufferWriter(bb);
        w.putUTF(TWO);
        w.putUTF("d".repeat(32_000));
        bb.flip();
        chat.processPlayerStartWhisperChatPacket(new ByteBufferReader(bb), a);
        rows = bodies("chat");
        int longest = rows.stream().mapToInt(String::length).max().orElse(0);
        expect(on ? "密語：兩個名字原樣來自封包，三筆三行、最長 " + longest + " 字" : "負對照：密語三筆寫成 " + rows.size() + " 行，最長 " + longest + " 字",
                on ? rows.size() == 3 && longest < 4_096 : rows.size() == 5 && longest > 32_000);

        String notice = "伺服器公告 7 行：\n1. 第一點\n2. 第二點\n\n3. 100% 🐱\n4. 結尾\n最後一行";
        fresh("chat");
        b.packets.clear();
        chat.sendServerAlertMessageToServerChat("管理員", notice);
        chat.sendServerAlertMessageToServerChat(notice);
        String text = read("chat").replace(System.lineSeparator(), "\n").replaceAll(STAMP, "[T]");
        String want = "[T] Server alert message: '" + notice + "' by '管理員' sent.\n.\n[T] Server alert message: '" + notice + "' sent..\n";
        want = want.replace(" sent.\n.\n", " sent..\n");
        expect("正常多行公告：" + (on ? "兩筆兩行，把 \u240A 換回換行就是原文，一個字都沒少" : "負對照：原版兩筆寫成 " + text.lines().count() + " 行"),
                on ? text.lines().count() == 2 && text.replace('\u240A', '\n').equals(want) : text.equals(want));
        expect("玩家收到的公告仍是原字串", b.packets.stream().filter(p -> new String(p, StandardCharsets.UTF_8).contains(notice)).count() == 2);
    }

    /** 帶換行的帳號名：連線、PVP 用真的流程；item、map 用原版那幾行的寫法。 */
    private static void accountNames(String mode) throws Exception {
        CaptureConnection c = conn("76561190000000001", NAME);
        fresh("connections");
        ConnectionManager.log("receive-packet", "login", c);
        IsoPlayer other = alloc(IsoPlayer.class);
        other.username = "victim";
        fresh("pvp");
        PVPLogTool.logKill(c.players[0], other);
        PVPLogTool.logCombat(c.players[0], other, "Axe", 1F);
        fresh("item").write(c.getIDStr() + " \"" + c.getUserName() + "\" container -1 1,2,0 [Base.Axe]");
        fresh("map").write(String.format("%s threw %s at %d,%d,%d", NAME, "Base.PipeBomb", 1, 2, 0));
        for (String name : List.of("connections", "pvp", "item", "map")) {
            List<String> rows = bodies(name);
            int records = name.equals("pvp") ? 2 : 1;
            expect(name + "：帶換行的帳號名" + (on ? "，一筆一行、名字還認得" : "，負對照：" + records + " 筆寫成 " + rows.size() + " 行"), on
                    ? rows.size() == records && rows.stream().allMatch(r -> r.contains(NAME_SHOWN))
                    : rows.size() == 2 * records && rows.get(1).startsWith("cd"));
        }
        expect("連線與角色身上的名字沒有被改", NAME.equals(c.getUserName()) && NAME.equals(c.players[0].getUsername()));
        if (!"vanilla".equals(mode)) {
            ServerOptions.instance.pvp.setValue(false);
            other.setAttackedBy(c.players[0]);
            console.reset();
            PveDeathLog.getAttackedBy(other);
            expect("本 repo 自己印的帳號名（W88）：" + (on ? "換過字" : "off 時原樣"), console.toString(StandardCharsets.UTF_8)
                    .contains("PVP=false: victim died with attackedBy=" + (on ? NAME_SHOWN : NAME) + ", logged"));
        }
    }

    /** 首次進主迴圈印一次目前的設定；看門狗關掉也要印。 */
    private static void banner(String mode) {
        MainLoopWatchdog.tick(null);
        MainLoopWatchdog.tick(null);
        String text = console.toString(StandardCharsets.UTF_8);
        String line = "[MinidoracatJavaPatch][LogLineGuard] mode=" + mode + "（";
        expect("console：目前設定恰一行（看門狗開關=" + System.getProperty("mdc.mainLoopWatchdog") + "）", text.indexOf(line) >= 0 && text.indexOf(line) == text.lastIndexOf(line));
    }

    /** 8 個執行緒同寫一檔：每筆恰一次。 */
    private static void threads() throws Exception {
        ZLogger log = fresh("connections");
        Thread[] ts = new Thread[8];
        for (int t = 0; t < ts.length; t++) {
            int id = t;
            ts[t] = new Thread(() -> IntStream.range(0, 500).forEach(i -> log.write("t" + id + "\n" + i)));
            ts[t].start();
        }
        for (Thread t : ts) {
            t.join();
        }
        TreeSet<String> want = new TreeSet<>();
        for (int i = 0; i < 4_000; i++) {
            want.add(" t" + i / 500 + (on ? "\u240A" : "\n") + i % 500 + ".");
        }
        String text = read("connections").replace(System.lineSeparator(), "\n");
        List<String> got = Arrays.asList(text.substring(0, text.length() - 1).split("\n(?=\\[)"));
        expect("8 個執行緒各 500 筆：每筆恰一次", got.size() == 4_000
                && new TreeSet<>(got.stream().map(r -> r.replaceFirst(STAMP, "")).toList()).equals(want));
    }

    /** 和 W130 同開：寫滿的那一刻，舊檔與新檔都還是一筆一行。 */
    private static void rotating(String mode) throws Exception {
        ZLogger log = fresh("user");
        File part = new File(file("user") + ".1");
        int n = 0;
        do {
            log.write("n" + n++ + "\n" + "x".repeat(4_000));
        } while (n < 5_000 && file("user").length() > 4_000);
        log.write("after\nroll");
        boolean kept = !"vanilla".equals(mode);
        List<String> old = kept ? Files.readString(part.toPath()).replace(System.lineSeparator(), "\n").lines().toList() : List.of();
        expect("寫滿一次（" + n + " 筆）：" + (on ? "舊檔與新檔都一筆一行" : "負對照：" + (kept ? "舊檔一筆兩行" : "原版清空")),
                part.exists() == kept && (!kept || old.size() == (on ? n : 2 * n)) && bodies("user").size() == (on ? 1 : 2));
    }

    /** 只報告、不設閾值。 */
    private static void timing() throws Exception {
        String text = "Got message:ChatMessage{chat=General, author='Player1', text='hello there, how are you doing'}";
        for (String name : List.of("chat", "MinidoracatQuest")) {
            ZLogger log = fresh(name);
            int n = 40_000;
            long[] ns = new long[n];
            for (int round = 0; round < 3; round++) {   // 前兩輪暖機
                log.recreateLogFile();
                for (int i = 0; i < n; i++) {
                    long t0 = System.nanoTime();
                    log.write(text, "info");
                    ns[i] = System.nanoTime() - t0;
                }
            }
            Arrays.sort(ns);
            OUT.println("llg timing " + name + "（on=" + on + "）寫一筆 " + n + " 次：p50=" + ns[n / 2] + " ns p99=" + ns[n * 99 / 100] + " ns");
        }
    }

    // ---- 共用 ----

    private static void setUpNetwork() throws Exception {
        Core.gameSaveWorld("w131test");
        Class.forName("org.sqlite.JDBC");
        Connection db = DriverManager.getConnection("jdbc:sqlite::memory:");
        try (Statement st = db.createStatement()) {
            st.executeUpdate("CREATE TABLE whitelist (id INTEGER PRIMARY KEY NOT NULL, world TEXT, username TEXT, googleKey TEXT)");
            st.executeUpdate("CREATE TABLE userlog (id INTEGER PRIMARY KEY NOT NULL, username TEXT, type TEXT, text TEXT, issuedBy TEXT, amount INTEGER, lastUpdate TEXT)");
        }
        set(ServerWorldDatabase.class, ServerWorldDatabase.instance, "conn", db);
        UdpEngine engine = alloc(UdpEngine.class);
        set(UdpEngine.class, engine, "connections", new ArrayList<UdpConnection>());
        set(UdpEngine.class, engine, "connectionMap", new java.util.HashMap<Long, UdpConnection>());
        GameServer.udpEngine = engine;
    }

    @SuppressWarnings("unchecked")
    private static Map<Long, UdpConnection> connectionMap() throws Exception {
        return (Map<Long, UdpConnection>) get(UdpEngine.class, GameServer.udpEngine, "connectionMap");
    }

    private static String userlogText() throws Exception {
        Connection db = (Connection) get(ServerWorldDatabase.class, ServerWorldDatabase.instance, "conn");
        try (Statement st = db.createStatement(); ResultSet rs = st.executeQuery("SELECT text FROM userlog")) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    private static int generalId() throws Exception {
        return ((zombie.chat.ChatBase) get(ChatServer.class, null, "generalChat")).getID();
    }

    /** 每個字串一欄，走封包自己的 parse 與 processServer。 */
    private static void receive(INetworkPacket packet, UdpConnection c, String... fields) {
        ByteBuffer bb = ByteBuffer.allocate(200_000);
        ByteBufferWriter w = new ByteBufferWriter(bb);
        for (String s : fields) {
            byte[] b = s.getBytes(StandardCharsets.UTF_8);
            bb.putShort((short) b.length).put(b);
        }
        w.putInt(1);   // LoginPacket 的 authType；其他封包不讀
        bb.flip();
        packet.parse(new ByteBufferReader(bb), c);
        packet.processServer(null, c);
    }

    private static ZLogger fresh(String name) {
        ZLogger log = LoggerManager.getLogger(name);
        log.recreateLogFile();
        return log;
    }

    private static File file(String name) {
        return new File(LoggerManager.getLogFilePath(name));
    }

    private static String read(String name) throws Exception {
        return Files.readString(file(name).toPath());
    }

    /** 每一行去掉時間戳；不是時間戳開頭的行原樣回傳。 */
    private static List<String> bodies(String name) throws Exception {
        List<String> out = new ArrayList<>();
        String text = read(name).replace(System.lineSeparator(), "\n");
        if (text.isEmpty()) {
            return out;
        }
        for (String l : text.substring(0, text.length() - 1).split("\n", -1)) {
            Matcher m = ROW.matcher(l);
            out.add(m.matches() ? m.group(1) : l);
        }
        return out;
    }

    private static CaptureConnection conn(String idStr, String login) throws Exception {
        CaptureConnection c = alloc(CaptureConnection.class);
        c.buffer = ByteBuffer.allocate(200_000);
        c.writer = new ByteBufferWriter(c.buffer);
        c.packets = new ArrayList<>();
        c.usernames = new String[4];
        c.players = new IsoPlayer[4];
        c.playerIds = new short[4];
        Arrays.fill(c.playerIds, (short) -1);
        c.setIDStr(idStr);
        c.setUserName(login);
        c.setIP("203.0.113.7");
        c.setRole(alloc(zombie.characters.Role.class));
        set(zombie.characters.Role.class, c.getRole(), "capabilities", new java.util.HashSet<>());
        List<UdpConnection> all = GameServer.udpEngine.connections;
        if (login != null) {
            short id = (short) (all.size() * 4);
            IsoPlayer p = alloc(IsoPlayer.class);
            p.username = login;
            p.onlineId = id;
            c.usernames[0] = login;
            c.players[0] = p;
            c.playerIds[0] = id;
            set(UdpConnection.class, c, "connectedGuid", id + 1L);
            connectionMap().put(id + 1L, c);
            GameServer.PlayerToAddressMap.put(p, id + 1L);
        }
        set(UdpConnection.class, c, "fullyConnected", true);
        all.add(c);
        return c;
    }

    /** 只替換 RakNet 送出端與 native 查詢的真連線：封包內容仍由原版寫出。 */
    private static final class CaptureConnection extends UdpConnection {
        ByteBuffer buffer;
        ByteBufferWriter writer;
        ArrayList<byte[]> packets;

        /** 永不執行：實例一律以 Unsafe 配置。 */
        private CaptureConnection() {
            super(null, 0L, 0);
        }

        @Override
        public ByteBufferWriter startPacket() {
            writer.clear();
            return writer;
        }

        @Override
        public void endPacket(int priority, int reliability, byte ordering) {
            packets.add(Arrays.copyOf(buffer.array(), buffer.position()));
            buffer.clear();
        }

        @Override
        public INetworkPacket getPacket(PacketTypes.PacketType type) {
            try {
                return type.handler.getDeclaredConstructor().newInstance();
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public ConnectionType getConnectionType() {
            return ConnectionType.UDPRakNet;
        }

        @Override
        public void forceDisconnect(String description) {
        }

        boolean sent(PacketTypes.PacketType type, String text) {
            return packets.stream().anyMatch(p -> ByteBuffer.wrap(p, 1, 2).getShort() == type.getId() && new String(p, StandardCharsets.UTF_8).contains(text));
        }
    }

    @SuppressWarnings("unchecked")
    private static void closeAll() throws Exception {
        for (ZLogger log : ((Map<String, ZLogger>) get(LoggerManager.class, null, "s_loggers")).values()) {
            log.close();
        }
        if (get(DebugLog.class, DebugLog.getInstance(), "logFileLogger") instanceof ZLogger own) {
            own.close();
        }
    }

    private static Object get(Class<?> owner, Object on, String name) throws Exception {
        Field f = owner.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(on);
    }

    private static void set(Class<?> owner, Object on, String name, Object value) throws Exception {
        Field f = owner.getDeclaredField(name);
        f.setAccessible(true);
        f.set(on, value);
    }

    @SuppressWarnings({"deprecation", "removal", "unchecked"})
    private static <T> T alloc(Class<T> type) throws Exception {
        Field theUnsafe = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        return (T) ((sun.misc.Unsafe) theUnsafe.get(null)).allocateInstance(type);
    }

    private static void expect(String what, boolean ok) {
        OUT.println((ok ? "llg pass  " : "llg FAIL  ") + what);
        if (!ok) {
            failed++;
        }
    }
}
