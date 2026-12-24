package zombie.mdc;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Stream;

import zombie.ZomboidFileSystem;
import zombie.characters.IsoPlayer;
import zombie.characters.Roles;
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
import zombie.network.GameServer;
import zombie.network.PacketTypes;
import zombie.network.ServerOptions;
import zombie.network.ServerWorldDatabase;
import zombie.chat.ChatBase;
import zombie.network.chat.ChatServer;
import zombie.network.packets.INetworkPacket;
import zombie.network.packets.connection.ConnectCoopPacket;
import zombie.network.packets.connection.GoogleAuthKeyPacket;
import zombie.network.packets.connection.GoogleAuthPacket;
import zombie.network.packets.connection.LoginPacket;
import zombie.network.packets.connection.MdcCoopNameGuard;
import zombie.popman.LoadedAreas;
import zombie.popman.ZombiePopulationManager;

/**
 * W132 帳號名檢查：四條流程都用真的封包（位元組流進 parse、再 processServer）、原版自己建的 SQLite 使用者資料庫與角色表、真的 {@code ZLogger}。
 * 連線只替換 RakNet 的送出端與 native 查詢。伺服器的位置塞滿，所以放行的登入會停在原版的「no-free-slot」，不進載入流程。
 * argv：{@code enforce} 是出貨組態，{@code observe}、{@code off}、{@code vanilla}（只有 jar）是負對照。
 */
public final class NameGuardTest {
    private static final PrintStream OUT = System.out;
    private static final ByteArrayOutputStream console = new ByteArrayOutputStream();
    private static final String KEY = "JBSWY3DPEHPK3PXP";
    private static final String[] ENTRIES = {"login", "authkey", "auth", "coop"};
    /** 真人會用的名字：空白、中日韓俄文、全形、表情（含 ZWJ 與變體選擇符）、波斯文 ZWNJ、方向控制字、各種零寬字、私用區字。 */
    private static final String[] GOOD = {
            "Player One", "小明 你好", "さくらサクラ", "한국 사람", "Иван Привет", "ＡＢＣ　１２３", "cat🐱", "👨\u200D👩\u200D👧", "❤\uFE0Fok", "🏴\uDB40\uDC67\uDB40\uDC7F",
            "می\u200Cخواهم", "\u200Fשלום\u200E", "a\u202Dbc\u202C", "\u2067ab\u2069", "a\u061Cb", "ab\u200Bcd", "ab\u2060c", "ab\uFEFFc",
            "ab\u00ADcd", "ab\u00A0cd", "\uE000ab", "ab\uFFFDcd"};

    /** W131 開著時，使用者紀錄才保證一筆一行。 */
    private static final boolean ONE_LINE = !"off".equals(System.getProperty("mdc.logLineGuard"));

    private static int failed;
    private static boolean enforce;
    /** W52 在這個 JVM 裡會不會拒絕、改名。 */
    private static boolean w52;
    private static int seq;

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        enforce = "enforce".equals(mode);
        w52 = !"vanilla".equals(mode) && "enforce".equals(System.getProperty("mdc.coopNameGuard", "enforce"));
        Path cache = Files.createTempDirectory("mdc-name");
        ZomboidFileSystem.instance.setCacheDir(cache.toString());
        GameServer.server = true;
        DebugType.General.setLogSeverity(LogSeverity.All);
        DebugLog.getInstance().setStdOut(console);
        setUp();
        try {
            if (!"vanilla".equals(mode)) {
                expect("自驗：argv=" + mode + " 與 -Dmdc.nameGuard=" + System.getProperty("mdc.nameGuard") + " 相符", NameGuard.MODE.equals(mode));
                expect("自驗：-Dmdc.logLineGuard=" + System.getProperty("mdc.logLineGuard") + " 與 W131 的實際狀態相符", LogLineGuard.ON == ONE_LINE);
                expect("parse：null／亂寫／ENFORCE→enforce、2／ Observe →observe、0／ OFF →off",
                        NameGuard.parse(null).equals("enforce") && NameGuard.parse("x").equals("enforce") && NameGuard.parse("ENFORCE").equals("enforce")
                                && NameGuard.parse("2").equals("observe") && NameGuard.parse(" Observe ").equals("observe")
                                && NameGuard.parse("0").equals("off") && NameGuard.parse(" OFF ").equals("off"));
                charset();
                faults();
            }
            goodNames();
            badNames(mode);
            edges(mode);
            respawn();
            notInChat();
            if (!"vanilla".equals(mode)) {
                staleConnection();
                cap();
                expect("「首次生效」那一行：" + (NameGuard.MODE.equals("off") ? "off 不印" : "只印一次"),
                        guardLines("首次生效 mode=" + mode).size() == (NameGuard.MODE.equals("off") ? 0 : 1));
            }
        } finally {
            closeAll();
            try (Stream<Path> files = Files.walk(cache)) {
                files.sorted(java.util.Comparator.reverseOrder()).map(Path::toFile).forEach(java.io.File::delete);
            }
        }
        expect("暫存目錄刪乾淨了", !Files.exists(cache));
        if (failed > 0) {
            OUT.println("name-guard FAIL " + failed);
            System.exit(1);
        }
        OUT.println("name-guard OK mode=" + mode);
        System.exit(0);
    }

    /** 要擋的字＝Unicode 的控制字元、行分隔、段落分隔三類，一個不多一個不少；紀錄的換字程式每一個都會換掉。 */
    private static void charset() {
        List<String> bad = new ArrayList<>();
        int n = 0;
        for (int c = 0; c <= 0xFFFF; c++) {
            int type = Character.getType(c);
            boolean want = type == Character.CONTROL || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR;
            boolean got = NameGuard.hidden((char) c);
            n += got ? 1 : 0;
            if (got != want || got && CommandLogGuard.field(String.valueOf((char) c)).charAt(0) == c) {
                bad.add(String.format("%04X", c));
            }
        }
        expect("65,536 個字逐一比對 Unicode 類別，要擋的共 " + n + " 個" + bad, bad.isEmpty() && n == 67);
    }

    /** 檢查自己出錯：放行、記一次。 */
    private static void faults() throws Exception {
        boolean off = NameGuard.MODE.equals("off");
        expect("名字是 null：不丟例外、放行" + (off ? "（off 連看都不看）" : "、計 2 次 anomaly、只印一行"),
                !NameGuard.refuse(null, "login") && !NameGuard.refuse(null, "login") && NameGuard.anomalies == (off ? 0 : 2)
                        && guardLines("anomaly").size() == (off ? 0 : 1));
        for (Supplier<Throwable> fault : List.<Supplier<Throwable>>of(() -> new IllegalStateException("console"), () -> new NoClassDefFoundError("console"),
                () -> new OutOfMemoryError("console"))) {
            boolean fatal = fault.get() instanceof VirtualMachineError;
            int[] writes = new int[1];
            DebugLog.getInstance().setStdOut(new java.io.OutputStream() {
                @Override
                public void write(int b) {
                    writes[0]++;
                    NameGuardTest.<RuntimeException>sneaky(fault.get());
                }
            });
            Boolean refused = null;
            try {
                refused = NameGuard.refuse("ab\ncd", "login");
            } catch (OutOfMemoryError e) {
                // 照常往外丟
            } finally {
                DebugLog.getInstance().setStdOut(console);
            }
            expect("console 丟 " + fault.get().getClass().getSimpleName() + "：" + (off ? "off 不寫" : fatal ? "致命錯誤照常往外丟" : "判斷不變") + "（寫了 " + writes[0] + " 次）",
                    off ? writes[0] == 0 && !refused : writes[0] > 0 && (fatal ? refused == null : refused != null && refused == enforce));
        }
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> void sneaky(Throwable t) throws T {
        throw (T) t;
    }

    /** 放行的名字：四條流程在每一種組態都和 jar 原版相同，沒有任何一行 NameGuard。 */
    private static void goodNames() throws Exception {
        int before = guardLines("refuse").size();
        for (String entry : ENTRIES) {
            List<String> bad = new ArrayList<>();
            for (String name : GOOD) {
                forget(name);
                Result r = run(entry, name);
                if (!r.accepted(name)) {
                    bad.add(show(name) + r);
                }
            }
            expect(entry + "：" + GOOD.length + " 個真人會用的名字全部照常使用" + bad, bad.isEmpty());
        }
        expect("放行的名字沒有留下拒絕紀錄", guardLines("refuse").size() == before);
    }

    /** 要擋的 67 個字各放在名字中間；不擋的組態必須和 jar 原版相同。 */
    private static void badNames(String mode) throws Exception {
        List<Character> chars = new ArrayList<>();
        for (char c = 0; c < 0x20; c++) {
            chars.add(c);
        }
        for (char c = 0x7F; c <= 0x9F; c++) {
            chars.add(c);
        }
        chars.add('\u2028');
        chars.add('\u2029');
        for (String entry : ENTRIES) {
            List<String> bad = new ArrayList<>();
            int lines = guardLines("refuse").size();
            for (char c : chars) {
                String name = "ab" + c + "cd";
                boolean vanillaRefuses = c == 0 && (entry.equals("login") || entry.equals("authkey"));
                resetWindow(mode);
                forget(name);
                Result r = run(entry, name);
                if (enforce || vanillaRefuses ? !r.refused(name) : !r.accepted(name)) {
                    bad.add(show(name) + r);
                }
            }
            int logged = guardLines("refuse").size() - lines;
            expect(entry + "：" + chars.size() + " 個看不見的字" + (enforce ? "全部拒絕，沒有建帳號、連線上沒有名字" + (ONE_LINE ? "，使用者紀錄一筆一行" : "") : "維持原本的結果（負對照）") + bad, bad.isEmpty());
            expect(entry + "：console 每次恰一行（" + logged + "）", logged == (enforce || "observe".equals(mode) ? chars.size() : 0));
        }
        if (enforce || "observe".equals(mode)) {
            String line = guardLines("refuse").getFirst();
            expect("console 行：名字換過字、不斷行：" + line, line.contains((enforce ? "] refused" : "] would-refuse") + " entry=login total=") && line.endsWith(" name=\"ab\u2400cd\""));
            expect("console 行：每一個名字都完整留在同一行", guardLines("refuse").stream().allMatch(l -> l.endsWith("cd\"")));
        }
    }

    /** 頭尾的字；資料庫裡的舊帳號。 */
    private static void edges(String mode) throws Exception {
        Result r = run("login", "\n edge" + ++seq + "\t\n");
        expect("一般登入：頭尾的空白與換行由原版 trim 掉，照樣登入", "no-free-slot".equals(r.reason) && ("edge" + seq).equals(r.login));

        // 資料庫裡已經有的舊帳號（例如裝上這一刀之前建的）
        for (String entry : new String[]{"login", "auth"}) {
            String old = "old\n" + ++seq;
            insert(old, entry.equals("auth") ? 3 : 1);
            String before = row(old);
            resetWindow(mode);
            Result o = run(entry, old);
            expect(entry + "：資料庫裡的舊帳號" + (enforce ? "也拒絕，那一列完全沒動" : "維持原本的結果（負對照）"),
                    enforce ? o.refused(null) && before.equals(row(old)) : o.accepted(old));
        }

        // 分割畫面用已經有的帳號名：W52 先拒絕，這一刀只負責告訴他名字有問題
        for (String name : new String[]{"old\n" + ++seq, "old " + seq}) {
            insert(name, 1);
            String before = row(name);
            boolean told = enforce && name.contains("\n");
            Result o = run("coop", name);
            expect("coop：" + show(name) + " 是別人的帳號：" + (told ? "拒絕、本人收到一則提示" : w52 ? "W52 拒絕、沒有提示" : "維持原本的結果"),
                    (told ? o.refused(null) : w52 ? o.login == null && "No username given".equals(o.reason) && o.userLines == 0 : o.accepted(name))
                            && before.equals(row(name)));
        }
    }

    /** 0 號重生送來別的名字：W52 換回登入名，不因為送來的字被踢。 */
    private static void respawn() throws Exception {
        CaptureConnection c = conn();
        c.setUserName("host");
        c.usernames[0] = "host";
        boolean granted = coop(c, 0, "ho\nst")[3] == 1;
        expect("0 號重生送帶換行的名字：" + (w52 ? "W52 換回登入名，照樣重生" : enforce ? "W52 沒開時拒絕" : "維持原本的結果（負對照）"),
                granted == (w52 || !enforce) && c.usernames[0].equals(w52 || enforce ? "host" : "ho\nst"));
    }

    /** 還沒加入聊天的連線收不到提示，照樣拒絕。 */
    private static void notInChat() throws Exception {
        java.util.Collection<Short> members = chatMembers();
        CaptureConnection c = conn();
        c.setUserName("host");
        c.usernames[0] = "host";
        boolean granted;
        members.clear();
        try {
            granted = coop(c, 1, "no\nchat")[3] == 1;
        } finally {
            members.add((short) -1);
        }
        expect("分割畫面的人還沒加入聊天：" + (enforce ? "送不出提示，照樣拒絕" : "維持原本的結果"),
                granted == !enforce && c.notices == 0 && (enforce ? c.usernames[1] == null : "no\nchat".equals(c.usernames[1])));
    }

    /** 上一包留下的連線不會收到下一個人的提示。 */
    private static void staleConnection() throws Exception {
        CaptureConnection first = conn();
        MdcCoopNameGuard.begin(new ConnectCoopPacket(), first);   // stage 2 只走到開頭，不讀名稱
        CaptureConnection second = conn();
        second.setUserName("host");
        coop(second, 1, "st\nale");
        expect("提示只給這一包的連線（" + second.notices + " 則）", first.packets.isEmpty() && second.notices == (enforce ? 1 : 0));
    }

    /** 每 10 秒最多 20 行；拒絕本身不受影響。 */
    private static void cap() {
        resetWindow("");
        int before = guardLines("refuse").size();
        long hits = NameGuard.hits;
        int refused = 0;
        for (int i = 0; i < 50; i++) {
            refused += NameGuard.refuse("ab\n" + i, "coop") ? 1 : 0;
        }
        boolean off = NameGuard.MODE.equals("off");
        expect("連送 50 次：" + (off ? "off 不計數" : "計數 50、只印 " + NameGuard.WINDOW_CAP + " 行"), refused == (enforce ? 50 : 0)
                && NameGuard.hits - hits == (off ? 0 : 50) && guardLines("refuse").size() - before == (off ? 0 : NameGuard.WINDOW_CAP));
        NameGuard.windowStartNs -= 10_000_000_000L;
        NameGuard.refuse("ab\ncd", "coop");
        expect("過了 10 秒又會印", guardLines("refuse").size() - before == (off ? 0 : NameGuard.WINDOW_CAP + 1));
    }

    // ---- 四個入口 ----

    /** 一次登入的結果。 */
    private record Result(String entry, String login, String reason, boolean invalidName, boolean saved, int userLines) {
        @Override
        public String toString() {
            return "→" + (login == null ? "" : show(login)) + "/" + reason + "/invalidName=" + invalidName + "/saved=" + saved + "/lines=" + userLines;
        }

        boolean accepted(String name) {
            return name.equals(login) && !invalidName && switch (entry) {
                case "login" -> "no-free-slot".equals(reason) && saved;
                case "authkey" -> "google-key-saved".equals(reason) && saved;
                case "auth" -> "no-free-slot".equals(reason);
                default -> "granted".equals(reason);
            };
        }

        /** {@code name} 是 null：這個帳號本來就在資料庫裡，不看有沒有多出一列。 */
        boolean refused(String name) {
            if (entry.equals("coop")) {
                return login == null && "No username given".equals(reason) && userLines == 1;   // 恰一則只給他的提示
            }
            // authkey 的名字 enforce 時不放上連線
            return (login == null || entry.equals("authkey") && !enforce) && invalidName && "access-denied-unauthorized".equals(reason)
                    && (name == null || entry.equals("auth") || !saved) && (!ONE_LINE || userLines == (entry.equals("auth") ? 1 : 2));
        }
    }

    private static Result run(String entry, String name) throws Exception {
        LoggerManager.getLogger("user").recreateLogFile();
        CaptureConnection c = conn();
        String version = Core.getInstance().getVersionNumber();
        switch (entry) {
            case "login" -> receive(new LoginPacket(), c, 1, name, "pw", version);
            case "authkey" -> receive(new GoogleAuthKeyPacket(), c, 2, name, "pw", KEY, version);
            case "auth" -> {
                insert(name, 3);
                receive(new GoogleAuthPacket(), c, 0, name, code());
                if (c.sent("InvalidGoogleAuthCode")) {   // 剛好跨過 30 秒的邊界
                    c = conn();
                    LoggerManager.getLogger("user").recreateLogFile();
                    receive(new GoogleAuthPacket(), c, 0, name, code());
                }
            }
            default -> {
                c.setUserName("host");
                c.usernames[0] = "host";
                byte[] reply = coop(c, 1, name);
                String reason = reply[3] == 1 ? "granted" : new String(reply, 7, reply.length - 7, StandardCharsets.UTF_8);
                return new Result(entry, c.usernames[1], reason, c.notices > 0, false, c.notices);
            }
        }
        String log = Files.readString(Path.of(LoggerManager.getLogFilePath("user")));
        int lines = (int) log.lines().count();
        if (enforce && ONE_LINE && log.replace("\r\n", "").replace("\n", "").chars().anyMatch(ch -> NameGuard.hidden((char) ch))) {
            lines = -1;
        }
        return new Result(entry, c.getUserName(), c.reason, c.sent("InvalidUsername"), count(name) > 0, lines);
    }

    /** {@code number}：LoginPacket 與 GoogleAuthKeyPacket 最後的 authType；GoogleAuthPacket 不讀。 */
    private static void receive(INetworkPacket packet, UdpConnection c, int number, String... fields) {
        ByteBuffer bb = ByteBuffer.allocate(1_024);
        ByteBufferWriter w = new ByteBufferWriter(bb);
        for (String s : fields) {
            w.putUTF(s);
        }
        w.putInt(number);
        bb.flip();
        packet.parse(new ByteBufferReader(bb), c);
        packet.processServer(null, c);
    }

    /** ConnectCoop stage 1，回伺服器送出的那一包（標頭 3、granted 1、玩家 1、理由長度 2、理由）。 */
    private static byte[] coop(CaptureConnection c, int playerIndex, String name) {
        ByteBuffer bb = ByteBuffer.allocate(1_024);
        ByteBufferWriter w = new ByteBufferWriter(bb);
        w.putByte((byte) 1);
        w.putByte((byte) playerIndex);
        w.putUTF(name);
        w.putFloat(10_776.5F);
        w.putFloat(9_764.5F);
        bb.flip();
        new ConnectCoopPacket().parse(new ByteBufferReader(bb), c);
        c.notices = (int) c.packets.stream().filter(p -> id(p) == PacketTypes.PacketType.ChatMessageToPlayer.getId()
                && new String(p, StandardCharsets.UTF_8).contains("Please choose another name.")).count();
        List<byte[]> replies = c.packets.stream().filter(p -> id(p) == PacketTypes.PacketType.ConnectedCoop.getId()).toList();
        if (replies.size() != 1 || c.packets.size() != 1 + c.notices) {
            throw new IllegalStateException("ConnectCoop 回了 " + c.packets.size() + " 包");
        }
        return replies.getFirst();
    }

    private static short id(byte[] packet) {
        return ByteBuffer.wrap(packet, 1, 2).getShort();
    }

    // ---- 共用 ----

    private static Connection db;

    private static void setUp() throws Exception {
        GameServer.serverName = "w132test";
        Core.gameSaveWorld("w132test");
        ServerWorldDatabase.instance.commandLineAdminPassword = "pw";   // 不然原版會停下來等主控台輸入
        ServerWorldDatabase.instance.create();
        Roles.init();
        db = (Connection) get(ServerWorldDatabase.class, ServerWorldDatabase.instance, "conn");
        db.setAutoCommit(false);   // 幾百次登入，不必每次落盤
        ServerOptions.instance.allowNonAsciiUsername.setValue(true);
        UdpEngine engine = alloc(UdpEngine.class);
        set(UdpEngine.class, engine, "connections", new ArrayList<UdpConnection>());
        set(UdpEngine.class, engine, "connectionMap", new HashMap<Long, UdpConnection>());
        set(UdpEngine.class, engine, "maxConnections", 1);
        GameServer.udpEngine = engine;
        GameServer.SlotToConnection[0] = conn();
        engine.connections.clear();
        for (int i = 0; i < LoadedAreas.MAX_AREAS; i++) {
            GameServer.Players.add(alloc(IsoPlayer.class));   // LoadedAreas 塞滿，分割畫面的 set() 不進 native
        }
        ((LoadedAreas) get(ZombiePopulationManager.class, ZombiePopulationManager.instance, "loadedAreas")).set();
        ChatServer.getInstance().init();
        chatMembers().add((short) -1);   // 測試連線的玩家編號都是 -1
    }

    @SuppressWarnings("unchecked")
    private static java.util.Collection<Short> chatMembers() throws Exception {
        return (java.util.Collection<Short>) get(ChatBase.class, get(ChatServer.class, null, "serverChat"), "members");
    }

    private static String code() {
        return ServerWorldDatabase.instance.getTOTPCode(KEY);
    }

    private static void insert(String name, int authType) throws Exception {
        try (PreparedStatement st = db.prepareStatement("INSERT OR IGNORE INTO whitelist (world, username, password, authType, googleKey, role) VALUES (?, ?, 'pw', ?, ?, ?)")) {
            st.setString(1, Core.gameSaveWorld());
            st.setString(2, name);
            st.setInt(3, authType);
            st.setString(4, authType == 1 ? null : KEY);
            st.setInt(5, Roles.getDefaultForUser().getId());
            st.executeUpdate();
        }
    }

    private static void forget(String name) throws Exception {
        try (PreparedStatement st = db.prepareStatement("DELETE FROM whitelist WHERE username = ?")) {
            st.setString(1, name);
            st.executeUpdate();
        }
    }

    private static int count(String name) throws Exception {
        try (PreparedStatement st = db.prepareStatement("SELECT count(*) FROM whitelist WHERE username = ?")) {
            st.setString(1, name);
            try (ResultSet rs = st.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    /** 整列的內容。 */
    private static String row(String name) throws Exception {
        try (PreparedStatement st = db.prepareStatement("SELECT * FROM whitelist WHERE username = ?")) {
            st.setString(1, name);
            try (ResultSet rs = st.executeQuery()) {
                StringBuilder out = new StringBuilder();
                while (rs.next()) {
                    for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) {
                        out.append(rs.getString(i)).append('|');
                    }
                }
                return out.toString();
            }
        }
    }

    private static void resetWindow(String mode) {
        if (!"vanilla".equals(mode)) {
            NameGuard.windowCount = 0;
            NameGuard.windowStartNs = System.nanoTime();
        }
    }

    private static List<String> guardLines(String word) {
        return console.toString(StandardCharsets.UTF_8).lines().filter(l -> l.contains("[NameGuard] ") && l.contains(word)).toList();
    }

    private static String show(String s) {
        StringBuilder out = new StringBuilder();
        s.chars().forEach(c -> out.append(c >= 0x21 && c < 0x7F ? String.valueOf((char) c) : String.format("\\u%04X", c)));
        return out.toString();
    }

    private static CaptureConnection conn() throws Exception {
        CaptureConnection c = alloc(CaptureConnection.class);
        c.buffer = ByteBuffer.allocate(4_096);
        c.writer = new ByteBufferWriter(c.buffer);
        c.packets = new ArrayList<>();
        c.usernames = new String[4];
        c.players = new IsoPlayer[4];
        c.releventPos = new zombie.iso.Vector3[4];
        c.connectArea = new zombie.iso.Vector3[4];
        c.playerIds = new short[4];
        Arrays.fill(c.playerIds, (short) -1);
        c.setChunkGridWidth(13);
        c.setRole(Roles.getDefaultForUser());
        set(UdpConnection.class, c, "validator", new zombie.network.anticheats.PacketValidator(c));
        GameServer.udpEngine.connections.clear();
        GameServer.udpEngine.connections.add(c);
        return c;
    }

    /** 只替換 RakNet 送出端與 native 查詢的真連線。 */
    private static final class CaptureConnection extends UdpConnection {
        ByteBuffer buffer;
        ByteBufferWriter writer;
        ArrayList<byte[]> packets;
        String reason;
        int notices;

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
        public InetSocketAddress getInetSocketAddress() {
            return InetSocketAddress.createUnresolved("203.0.113.7", 16261);
        }

        @Override
        public void updatePing() {
        }

        @Override
        public void forceDisconnect(String description) {
            if (reason == null) {
                reason = description;
            }
        }

        boolean sent(String deniedReason) {
            byte[] want = deniedReason.getBytes(StandardCharsets.UTF_8);
            return packets.stream().anyMatch(p -> id(p) == PacketTypes.PacketType.AccessDenied.getId()
                    && p.length >= want.length && Arrays.equals(want, Arrays.copyOfRange(p, p.length - want.length, p.length)));
        }
    }

    @SuppressWarnings("unchecked")
    private static void closeAll() throws Exception {
        db.close();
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
        OUT.println((ok ? "ngt pass  " : "ngt FAIL  ") + what);
        if (!ok) {
            failed++;
        }
    }
}
