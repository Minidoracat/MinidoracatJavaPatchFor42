package zombie.mdc;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import zombie.ZomboidFileSystem;
import zombie.characters.IsoPlayer;
import zombie.characters.Role;
import zombie.chat.ChatBase;
import zombie.core.logger.LoggerManager;
import zombie.core.logger.ZLogger;
import zombie.core.network.ByteBufferReader;
import zombie.core.network.ByteBufferWriter;
import zombie.core.random.RandAbstract;
import zombie.core.random.RandStandard;
import zombie.core.raknet.UdpConnection;
import zombie.core.raknet.UdpEngine;
import zombie.debug.DebugLog;
import zombie.debug.DebugType;
import zombie.debug.LogSeverity;
import zombie.network.GameServer;
import zombie.network.PacketTypes;
import zombie.network.ServerOptions;
import zombie.network.chat.ChatServer;

/**
 * W134 骰子與抽牌指令的回覆範圍：封包表 {@code ReceiveCommand} 的真回呼收位元組、真的 {@code ChatServer} 寫封包，兩條連線各自收。
 * 連線只替換 RakNet 的送出端。一則回覆是不是結果，看原版這一次真的回了什麼。
 * W139 骰子指令的點數：亂數源換成照順序交出每一面的，逐面核對兩個人收到的點數。
 * argv：{@code vanilla}（只有 jar）是負對照，{@code on} 是出貨組態，{@code logthrow}（出貨組態）的日誌一寫就拋例外；
 * {@code off} 只關 W134、{@code rangeoff} 只關 W139、{@code bothoff} 兩個都關。
 */
public final class DiceCardReplyTest {
    private static final java.io.PrintStream OUT = System.out;
    private static final Pattern RESULT = Pattern.compile("(Alice|Bob|Carol) (rolls a -?\\d+-sided dice and obtains \\d+|drew (a|an|the) \\w+ of \\w+)");
    private static final int RANDOM = 20_000;
    /** 隨機指令的回覆依序串起來的 SHA-256（隨機的點數與牌面換成固定的字，另記別人有沒有收到結果）；每種組態都要一樣。 */
    private static final String REPLIES = "a656db2e6b76084bc67ccbd870c165d803ebe017b394dfb9213db24bdf0e07d2";
    /** 不是結果的回覆逐則有沒有送給別人的 SHA-256；off 要和 jar 原版一樣。 */
    private static final String VANILLA_REACH = "0fbabaff14699b7618cd1d06cd5282b226d08c9c12b66badb35a182927d9b7be";
    private static final String[] PIECES = {"roll", "card", "ROLL", "Card", "roll 20", "help", "dance", "x", "中", "20", "-3", "0", "99999999999", "\"", " ", " ", "\n", "\t", "\u00a0"};

    private static int failed;
    private static boolean on;
    private static boolean fromOne;
    private static PacketTypes.CallbackServerProcess receive;
    private static CaptureConnection alice;
    private static CaptureConnection bob;
    private static final ByteArrayOutputStream console = new ByteArrayOutputStream();

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        boolean logThrow = "logthrow".equals(mode);
        switch (mode) {
            case "on", "logthrow" -> on = fromOne = true;
            case "off" -> fromOne = true;
            case "rangeoff" -> on = true;
            case "bothoff", "vanilla" -> { }
            default -> throw new IllegalArgumentException(mode);
        }
        Path cache = Files.createTempDirectory("mdc-dice");
        ZomboidFileSystem.instance.setCacheDir(cache.toString());
        GameServer.server = true;
        DebugType.General.setLogSeverity(LogSeverity.All);
        DebugLog.getInstance().setStdOut(console);
        try {
            setUp();
            if (logThrow) {
                logThrow();
            } else {
                normal();
                faces();
                random();
                noCharacter();
                notInChat();
            }
            if (!"vanilla".equals(mode)) {
                expect("自驗：argv=" + mode + " 與 -Dmdc.diceCardReply=" + System.getProperty("mdc.diceCardReply") + "、-Dmdc.diceRange=" + System.getProperty("mdc.diceRange")
                        + " 相符", DiceCardReply.ON == on && DiceCardReply.FROM_ONE == fromOne);
                expect("parse：null／亂寫→on、0／ OFF →off", DiceCardReply.parse(null) && DiceCardReply.parse("x")
                        && !DiceCardReply.parse("0") && !DiceCardReply.parse(" OFF "));
                String text = console.toString(StandardCharsets.UTF_8);
                String first = "[MinidoracatJavaPatch][DiceCardReply] 首次生效 mode=";
                String line = first + (on ? "on" : "off") + "（-Dmdc.diceCardReply=on|off） diceRange=" + (fromOne ? "on" : "off") + "（";
                expect("console：生效狀態恰一行", logThrow || text.contains(line) && text.indexOf(first) == text.lastIndexOf(first));
            }
        } finally {
            for (ZLogger log : ((Map<?, ?>) get(LoggerManager.class, null, "s_loggers")).values().toArray(new ZLogger[0])) {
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
            OUT.println("dice-card-reply FAIL " + failed);
            System.exit(1);
        }
        OUT.println("dice-card-reply OK mode=" + mode);
        System.exit(0);
    }

    /** 平常的用法：各組態只有點數從 0 或 1 起算不同。 */
    private static void normal() throws Exception {
        for (CaptureConnection from : List.of(alice, bob)) {
            for (String command : List.of("roll 20", "roll 1", "roll 100", "card")) {
                send(from, command);
                expect("/" + command + "：" + from.getUserName() + " 的結果兩個人各收到一則、內容相同（" + from.texts() + "）", from.got.size() == 1
                        && RESULT.matcher(from.got.getFirst().text).matches() && from.got.getFirst().text.startsWith(from.getUserName() + " ")
                        && alice.got.equals(bob.got) && (!command.equals("roll 1") || from.texts().getFirst().endsWith(" obtains " + (fromOne ? 1 : 0))));
            }
        }
        for (String command : List.of("dance", "safehouse", "changepwd", "abc def")) {
            send(alice, command);
            expect("/" + command + "：只有打的人收到", alice.got.size() == 1 && bob.got.isEmpty());
        }
        send(bob, "ROLL 20");
        expect("大寫的骰子指令照原版：有結果，只有打的人收到", bob.got.size() == 1 && RESULT.matcher(bob.texts().getFirst()).matches() && alice.got.isEmpty());
    }

    /** 每一面都照順序骰一次：恰抽一次亂數，兩個人都收到「原版的點數，或再加一」。 */
    private static void faces() throws Exception {
        ScriptedRandom script = new ScriptedRandom();
        Object saved = get(RandAbstract.class, RandStandard.INSTANCE, "rand");
        set(RandAbstract.class, RandStandard.INSTANCE, "rand", script);
        try {
            for (int sides : new int[]{1, 2, 6, 20, 100}) {
                int wrong = 0;
                for (int face = 0; face < sides; face++) {
                    wrong += rolled(script, sides, face, 1, face + (fromOne ? 1 : 0)) ? 0 : 1;
                }
                expect("/roll " + sides + " 的 " + sides + " 面恰好是 " + (fromOne ? "1～" + sides : "0～" + (sides - 1) + "（原版，負對照）") + "（不符 " + wrong + "）", wrong == 0);
            }
            expect("/roll " + Integer.MAX_VALUE + " 的最後一面不溢位", rolled(script, Integer.MAX_VALUE, Integer.MAX_VALUE - 1, 1, Integer.MAX_VALUE - (fromOne ? 0 : 1)));
            expect("/roll 0、/roll -3 照原版不抽亂數、回 0", rolled(script, 0, 5, 0, 0) && rolled(script, -3, 5, 0, 0));
            script.fail = true;
            Throwable t = send(alice, "roll 6");
            expect("抽亂數拋例外：照原版回用法說明，不算結果", t == null && alice.texts().equals(List.of("help-roll")) && bob.got.isEmpty() == on);
        } finally {
            set(RandAbstract.class, RandStandard.INSTANCE, "rand", saved);
        }
    }

    private static boolean rolled(ScriptedRandom script, int sides, int raw, int draws, int want) throws Exception {
        script.bounds.clear();
        script.next = raw;
        Throwable t = send(alice, "roll " + sides);
        return t == null && script.bounds.equals(Collections.nCopies(draws, sides)) && alice.got.equals(bob.got)
                && alice.texts().equals(List.of("Alice rolls a " + sides + "-sided dice and obtains " + want));
    }

    private static final class ScriptedRandom extends Random {
        final List<Integer> bounds = new ArrayList<>();
        int next;
        boolean fail;

        @Override
        public int nextInt(int bound) {
            if (fail) {
                throw new IllegalStateException("<test> random");
            }
            bounds.add(bound);
            return next;
        }
    }

    /** 隨機拼出的指令，兩個人輪流打：逐個核對回覆的字與收到的人。 */
    private static void random() throws Exception {
        Random random = new Random(134);
        MessageDigest digest = MessageDigest.getInstance("SHA-256"), reach = MessageDigest.getInstance("SHA-256");
        int results = 0, everyone = 0, others = 0, leaked = 0, wrong = 0, afterOwn = 0;   // afterOwn：上一個指令的結果只回本人，這一個又送給別人
        boolean ownResult = false;
        for (int i = 0; i < RANDOM; i++) {
            String text = command(random);
            CaptureConnection from = i % 2 == 0 ? alice : bob, other = i % 2 == 0 ? bob : alice;
            Throwable thrown = send(from, text);
            if (thrown != null) {   // 原版自己拋例外：沒有人收到回覆
                digest.update(("!" + thrown.getClass().getName() + "\n").getBytes(StandardCharsets.UTF_8));
                wrong += alice.got.isEmpty() && bob.got.isEmpty() ? 0 : 1;
                continue;
            }
            boolean result = from.got.size() == 1 && RESULT.matcher(from.got.getFirst().text).matches();
            boolean both = !other.got.isEmpty();
            digest.update(((result ? "result " + both + " " + text : String.join("|", from.texts())) + "\n").getBytes(StandardCharsets.UTF_8));
            if (!result) {
                reach.update((byte) (both ? 1 : 0));
            }
            wrong += from.got.size() == 1 && (!both || other.got.equals(from.got)) ? 0 : 1;
            results += result ? 1 : 0;
            everyone += result && both ? 1 : 0;
            others += result ? 0 : 1;
            leaked += both && !result ? 1 : 0;
            afterOwn += both && !result && ownResult ? 1 : 0;
            ownResult = result && !both;
        }
        String sha = java.util.HexFormat.of().formatHex(digest.digest());
        OUT.println("dcr info  隨機 " + RANDOM + " 個：結果 " + results + "（送給所有人 " + everyone + "），其他回覆 " + others + "，其中別人也收到 " + leaked);
        expect("打指令的人都恰收到一則，別人收到的話內容相同（不符 " + wrong + "）", wrong == 0 && results > 1_000 && everyone > 500 && others > 5_000);
        expect(on ? "不是結果的回覆，沒有一則送到別人那裡" : "負對照：有 " + leaked + " 則不是結果的回覆也送給別人（緊接在只回本人的結果之後的有 " + afterOwn + " 則）",
                on ? leaked == 0 : leaked > 1_000 && afterOwn > 50);
        expect("回覆的字、結果有沒有送給別人，都和原版相同；實際=" + sha, sha.equals(REPLIES));
        String reached = java.util.HexFormat.of().formatHex(reach.digest());
        expect("不是結果的回覆，逐則送給誰" + (on ? "和原版不同" : "和原版相同（負對照）") + "；實際=" + reached, on != reached.equals(VANILLA_REACH));
    }

    private static String command(Random random) {
        StringBuilder command = new StringBuilder();
        for (int n = 1 + random.nextInt(6); n > 0; n--) {
            command.append(PIECES[random.nextInt(PIECES.length)]);
        }
        return command.toString();
    }

    /** 連線還在聊天裡、但沒有角色：沒有結果。 */
    private static void noCharacter() throws Exception {
        IsoPlayer own = alice.players[0];
        alice.players[0] = null;
        Throwable rolled = send(alice, "roll 20");
        int mine = alice.got.size(), theirs = bob.got.size();
        Throwable drawn = send(alice, "card");
        int after = alice.got.size() + bob.got.size();
        alice.players[0] = own;
        expect("沒有角色時沒有結果，回覆" + (on ? "只給本人" : "照原版（負對照）"), rolled == null && (on ? mine == 1 && theirs == 0 : mine == 0 && theirs == 1));
        expect("沒有角色時抽牌照原版拋例外，沒有人收到", drawn instanceof NullPointerException && after == 0);
    }

    /** 還沒加入伺服器聊天的連線：結果照樣送給聊天裡的人，只回本人的回覆照原版拋例外。 */
    private static void notInChat() throws Exception {
        CaptureConnection carol = conn("76561190000000003", "Carol");
        Random random = new Random(135);
        int results = 0, leaked = 0, thrown = 0, wrong = 0;
        for (int i = 0; i < 2_000; i++) {
            Throwable t = send(carol, command(random));
            if (t != null) {   // 只能是原版「這條連線不在聊天裡」那一個例外
                thrown++;
                wrong += t.getClass() == RuntimeException.class && t.getStackTrace()[0].getClassName().equals(ChatBase.class.getName())
                        && alice.got.isEmpty() && bob.got.isEmpty() && carol.got.isEmpty() ? 0 : 1;
                continue;
            }
            boolean result = alice.got.size() == 1 && RESULT.matcher(alice.got.getFirst().text).matches();
            wrong += alice.got.size() == 1 && alice.got.equals(bob.got) && carol.got.isEmpty() ? 0 : 1;
            results += result ? 1 : 0;
            leaked += result ? 0 : 1;
        }
        expect("還沒加入聊天的人打 2,000 個：別人收到結果 " + results + "、不是結果的 " + leaked + (on ? "" : "（負對照）") + "，照原版拋例外 " + thrown + "（不符 " + wrong + "）",
                wrong == 0 && results == 63 && results + leaked + thrown == 2_000 && (on ? leaked == 0 : leaked > 100));
    }

    /** 記 log 拋例外時回給誰不變、記號照樣清掉；拋 Error 時照常外拋，下一個指令也不受影響。 */
    private static void logThrow() throws Exception {
        Error[] error = new Error[1];
        DebugLog.getInstance().setStdOut(new java.io.OutputStream() {
            @Override
            public void write(int b) {
                if (error[0] != null) {
                    throw error[0];
                }
                throw new IllegalStateException("<test> logger");
            }
        });
        Throwable own = null;
        try {
            DebugLog.log("[DiceCardReplyTest] self-check");
        } catch (RuntimeException e) {
            own = e;
        }
        expect("自驗：DebugLog.log 真的拋例外", own instanceof IllegalStateException);
        for (Error e : new Error[]{null, new NoClassDefFoundError("<test> logger"), new OutOfMemoryError("<test> logger")}) {
            for (String command : List.of("roll 20", "card")) {
                error[0] = e;
                set(DiceCardReply.class, null, "announced", false);
                Throwable t = send(alice, command);
                String what = "/" + command + " 時記 log 拋 " + (e == null ? "IllegalStateException" : e.getClass().getSimpleName());
                if (e instanceof OutOfMemoryError) {
                    expect(what + "：照常外拋", t == e);
                } else {
                    expect(what + "：結果照樣送給兩個人", t == null && alice.got.size() == 1 && alice.got.equals(bob.got)
                            && RESULT.matcher(alice.texts().getFirst()).matches());
                }
                expect(what + "：試過記 log，記號已清掉", (boolean) get(DiceCardReply.class, null, "announced") && get(DiceCardReply.class, null, "result") == null);
                noCharacter();
            }
        }
    }

    // ---- 共用 ----

    private static void setUp() throws Exception {
        UdpEngine engine = alloc(UdpEngine.class);
        set(UdpEngine.class, engine, "connections", new ArrayList<UdpConnection>());
        set(UdpEngine.class, engine, "connectionMap", new HashMap<Long, UdpConnection>());
        GameServer.udpEngine = engine;
        ServerOptions.clientOptionsList = new HashMap<>(Map.of("roll", "help-roll", "card", "help-card", "safehouse", "help-safehouse", "changepwd", "help-changepwd"));
        LoggerManager.getLogger("chat").close();   // init 會換一個新的 chat logger，舊的沒人關
        ChatServer.getInstance().init();
        alice = conn("76561190000000001", "Alice");
        bob = conn("76561190000000002", "Bob");
        ChatServer.getInstance().initPlayer(alice.playerIds[0]);
        ChatServer.getInstance().initPlayer(bob.playerIds[0]);
        receive = (PacketTypes.CallbackServerProcess) get(PacketTypes.PacketType.class, PacketTypes.PacketType.ReceiveCommand, "serverHandler");
    }

    /** 送一個指令並收下兩邊的聊天封包；原版拋的例外原樣回傳。 */
    private static Throwable send(CaptureConnection from, String command) throws Exception {
        alice.got.clear();
        bob.got.clear();
        from.got.clear();
        ByteBuffer bb = ByteBuffer.allocate(4_096);
        new ByteBufferWriter(bb).putUTF("/" + command);
        bb.flip();
        try {
            receive.call(new ByteBufferReader(bb), from, PacketTypes.PacketType.ReceiveCommand.getId());
            return null;
        } catch (Throwable t) {
            return t;
        }
    }

    /** 客戶端收到的一則聊天。 */
    private record Got(int chat, String author, String text, boolean alert, boolean server) {
    }

    private static CaptureConnection conn(String idStr, String login) throws Exception {
        CaptureConnection c = alloc(CaptureConnection.class);
        c.buffer = ByteBuffer.allocate(16_384);
        c.writer = new ByteBufferWriter(c.buffer);
        c.got = new ArrayList<>();
        c.usernames = new String[4];
        c.players = new IsoPlayer[4];
        c.playerIds = new short[4];
        Arrays.fill(c.playerIds, (short) -1);
        c.setIDStr(idStr);
        c.setUserName(login);
        Role role = alloc(Role.class);
        set(Role.class, role, "capabilities", new HashSet<>());
        c.setRole(role);
        List<UdpConnection> all = GameServer.udpEngine.connections;
        short id = (short) (all.size() * 4 + 1);
        IsoPlayer p = alloc(IsoPlayer.class);
        p.username = login;
        p.onlineId = id;
        c.usernames[0] = login;
        c.players[0] = p;
        c.playerIds[0] = id;
        set(UdpConnection.class, c, "connectedGuid", (long) id);
        @SuppressWarnings("unchecked")
        Map<Long, UdpConnection> map = (Map<Long, UdpConnection>) get(UdpEngine.class, GameServer.udpEngine, "connectionMap");
        map.put((long) id, c);
        GameServer.PlayerToAddressMap.put(p, (long) id);
        set(UdpConnection.class, c, "fullyConnected", true);
        all.add(c);
        return c;
    }

    /** 只替換 RakNet 送出端的真連線：封包內容仍由原版寫出，照客戶端的順序讀回。 */
    private static final class CaptureConnection extends UdpConnection {
        ByteBuffer buffer;
        ByteBufferWriter writer;
        ArrayList<Got> got;

        /** 永不執行：實例一律以 Unsafe 配置。 */
        private CaptureConnection() {
            super(null, 0L, 0);
        }

        List<String> texts() {
            return got.stream().map(Got::text).toList();
        }

        @Override
        public ByteBufferWriter startPacket() {
            writer.clear();
            return writer;
        }

        @Override
        public void endPacket(int priority, int reliability, byte ordering) {
            buffer.flip();
            ByteBufferReader r = new ByteBufferReader(buffer);
            r.getByte();
            if (r.getShort() == PacketTypes.PacketType.ChatMessageToPlayer.getId()) {
                got.add(new Got(r.getInt(), r.getUTF(), r.getUTF(), r.getBoolean(), r.getBoolean()));
                if (buffer.hasRemaining() || !got.getLast().author.equals("Server") || got.getLast().alert || !got.getLast().server) {
                    throw new IllegalStateException("不是一般的伺服器回覆：" + got.getLast());
                }
            }
            buffer.clear();
        }

        @Override
        public void forceDisconnect(String description) {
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
        OUT.println((ok ? "dcr pass  " : "dcr FAIL  ") + what);
        if (!ok) {
            failed++;
        }
    }
}
