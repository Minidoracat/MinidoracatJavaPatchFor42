package zombie.mdc;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.stream.Stream;

import se.krka.kahlua.j2se.J2SEPlatform;
import zombie.GameTime;
import zombie.Lua.LuaManager;
import zombie.SandboxOptions;
import zombie.ZomboidFileSystem;
import zombie.characters.IsoPlayer;
import zombie.characters.NetworkCharacterAI;
import zombie.core.logger.LoggerManager;
import zombie.core.logger.ZLogger;
import zombie.core.network.ByteBufferReader;
import zombie.core.network.ByteBufferWriter;
import zombie.core.raknet.UdpConnection;
import zombie.core.raknet.UdpEngine;
import zombie.core.skinnedmodel.visual.AnimalVisual;
import zombie.core.skinnedmodel.visual.HumanVisual;
import zombie.debug.DebugLog;
import zombie.debug.DebugType;
import zombie.debug.LogSeverity;
import zombie.entity.Engine;
import zombie.entity.GameEntityManager;
import zombie.iso.IsoCell;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoMetaGrid;
import zombie.iso.IsoWorld;
import zombie.iso.Vector3;
import zombie.iso.objects.IsoDeadBody;
import zombie.network.GameClient;
import zombie.network.GameServer;
import zombie.network.PacketTypes;
import zombie.network.PacketsCache;
import zombie.network.ServerMap;
import zombie.network.id.ObjectID;
import zombie.network.id.ObjectIDManager;
import zombie.network.id.ObjectIDType;
import zombie.network.packets.INetworkPacket;
import zombie.network.packets.character.RemoveCorpseFromMapPacket;

/**
 * W142 動物屍體到期被清掉時通知玩家端：真 {@code updateBodies}、真封包寫出的位元組、真 {@code processClient}。
 * 連線只替換 RakNet 的送出端；屍體與格子用 Unsafe 配置，只填這條路讀到的欄位。
 * argv：{@code vanilla}（只有 jar）與 {@code off} 是負對照，{@code on} 是出貨組態，{@code logthrow} 的日誌一寫就拋例外。
 */
public final class AnimalCorpseNotifyTest {
    private static final java.io.PrintStream OUT = System.out;
    private static final float START = 480.0F;   // 世界經過的小時（第 20 天）；到期算法是 float，不從 0 開始

    private static int failed;
    private static boolean on;
    private static final List<CaptureConnection> connections = new ArrayList<>();
    private static final ByteArrayOutputStream console = new ByteArrayOutputStream();

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        switch (mode) {
            case "on", "logthrow" -> on = true;
            case "off", "vanilla" -> { }
            default -> throw new IllegalArgumentException(mode);
        }
        Path cache = Files.createTempDirectory("mdc-corpse");
        ZomboidFileSystem.instance.setCacheDir(cache.toString());
        GameServer.server = true;
        DebugType.General.setLogSeverity(LogSeverity.All);
        DebugLog.getInstance().setStdOut(console);
        try {
            setUp(cache);
            if ("logthrow".equals(mode)) {
                logThrow();
            } else {
                expiry();
                butchered();
                removedOtherwise();
                human();
                client();
                sendFails();
                if (on) {
                    logLimit();
                }
            }
            if (!"vanilla".equals(mode)) {
                expect("自驗：argv=" + mode + " 與 -Dmdc.animalCorpseNotify=" + System.getProperty("mdc.animalCorpseNotify") + " 相符", AnimalCorpseNotify.ENABLED == on);
                expect("parse：null／亂寫→on、0／ OFF →off", AnimalCorpseNotify.parseEnabled(null) && AnimalCorpseNotify.parseEnabled("x")
                        && !AnimalCorpseNotify.parseEnabled("0") && !AnimalCorpseNotify.parseEnabled(" OFF "));
                String text = console.toString(StandardCharsets.UTF_8);
                String line = "[MinidoracatJavaPatch][AnimalCorpseNotify] 首次生效";
                expect("console：生效狀態恰一行，寫明 mode", "logthrow".equals(mode) || text.contains(line) && text.indexOf(line) == text.lastIndexOf(line)
                        && text.contains("mode=" + (on ? "on" : "off")));
            }
        } finally {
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
            OUT.println("animal-corpse-notify FAIL " + failed);
            System.exit(1);
        }
        OUT.println("animal-corpse-notify OK mode=" + mode);
        System.exit(0);
    }

    /** 同一格三具不同時間死的：到期的那一刻才送、只送那一具、每條連線一次，送出時屍體還在格子上。 */
    private static void expiry() throws Exception {
        IsoGridSquare square = square(100);
        IsoDeadBody first = animal(square, START, 0), second = animal(square, START + 0.5F, 0), third = animal(square, START + 0.5F, 0);
        tick(START + 1.24F);
        expect("到期前（1.24 小時，上限 1 小時的 1.25 倍）：三具都在、沒有送出", on(square, first, second, third) && sent().isEmpty());
        tick(START + 1.26F);
        expect("第一具到期：從格子與編號表移除，另外兩具還在", on(square, second, third) && !registered(first) && registered(second) && registered(third));
        expect("第一具到期：附近每條連線" + (on ? "恰好收到一次、編號正確" : "都沒收到（負對照：這就是原版的問題）") + "；實際=" + sent(),
                sent().equals(on ? List.of(id(first) + "@A", id(first) + "@B") : List.of()));
        expect("先通知再移除（和人類屍體同順序）", connections.stream().allMatch(c -> c.got.stream().allMatch(g -> g.stillThere)));
        clear();
        for (int i = 0; i < 100; i++) {
            tick(START + 1.27F + i * 0.004F);
        }
        expect("之後 100 幀都沒有到期的：不再送", sent().isEmpty() && on(square, second, third));
        tick(START + 1.76F);
        expect("同一幀兩具到期：各送一次、都移除；實際=" + sent(), on(square) && !registered(second) && !registered(third)
                && sent().equals(on ? List.of(id(second) + "@A", id(third) + "@A", id(second) + "@B", id(third) + "@B") : List.of()));
        clear();
    }

    /** 屠宰過的（死亡階段記成 2）在 1.0 倍時就到期，走同一個呼叫點。 */
    private static void butchered() throws Exception {
        IsoGridSquare square = square(110);
        IsoDeadBody body = animal(square, START, 2);
        tick(START + 0.99F);
        boolean before = on(square, body) && sent().isEmpty();
        tick(START + 1.01F);
        expect("屠宰過的屍體：0.99 小時還在、1.01 小時到期" + (on ? "並通知" : "、沒有通知") + "；實際=" + sent(),
                before && on(square) && sent().equals(on ? List.of(id(body) + "@A", id(body) + "@B") : List.of()));
        clear();
    }

    /** 區塊卸載（{@code removeFromWorld} 直接被呼叫）不能通知玩家端刪掉；不清屍體的設定不動。 */
    private static void removedOtherwise() throws Exception {
        IsoGridSquare square = square(120);
        IsoDeadBody unloaded = animal(square, START, 0), kept = animal(square, START, 0);
        unloaded.removeFromWorld();
        expect("區塊卸載：編號表移除、沒有送出", !registered(unloaded) && sent().isEmpty());
        SandboxOptions.instance.hoursForCorpseRemoval.setValue(0.0);
        tick(START + 1000.0F);
        expect("沙盒設成不清屍體：1,000 小時後還在、沒有送出", registered(kept) && sent().isEmpty());
        SandboxOptions.instance.hoursForCorpseRemoval.setValue(1.0);
        kept.removeFromWorld();
        clear();
    }

    /** 人類屍體走原版自己的那一段：on、off、jar 原版都恰好一次（原版送給所有連線，不分遠近）。 */
    private static void human() throws Exception {
        IsoGridSquare square = square(130);
        IsoDeadBody body = body(square, START);
        HumanVisual visual = alloc(HumanVisual.class);
        visual.zombieRotStage = 1;
        set(IsoDeadBody.class, body, "baseVisual", visual);
        set(IsoDeadBody.class, body, "wasZombie", true);
        set(IsoDeadBody.class, body, "zombieRotStageAtDeath", 1);
        long before = on ? AnimalCorpseNotify.expiredForTest() : 0;
        tick(START + 1.5F);
        expect("人類屍體到期照原版：每條連線恰好一次，不經過 helper；實際=" + sent(), on(square) && sent().equals(List.of(id(body) + "@A", id(body) + "@B", id(body) + "@far"))
                && (!on || AnimalCorpseNotify.expiredForTest() == before));
        clear();
    }

    /** 伺服器寫出的位元組交給玩家端的真 parse／isConsistent／processClient：只清掉同編號的那具，之後死在同一格的才接得上序號。 */
    private static void client() throws Exception {
        IsoGridSquare server = square(140), client = square(141);
        IsoDeadBody body = animal(server, START, 0), other = animal(server, START + 0.5F, 0);
        short id = id(body), otherId = id(other);
        tick(START + 1.26F);
        ObjectIDManager.getInstance().remove(other.getObjectID());
        IsoDeadBody copy = clientCopy(client, id), otherCopy = clientCopy(client, otherId);
        GameServer.server = false;
        GameClient.client = true;
        IsoPlayer.numPlayers = 0;   // 沒有畫面要更新
        boolean accepted = true;
        try {
            for (Got got : connections.getFirst().got) {
                RemoveCorpseFromMapPacket packet = new RemoveCorpseFromMapPacket();
                packet.parse(new ByteBufferReader(ByteBuffer.wrap(got.payload)), null);
                accepted &= packet.isConsistent(null) && !packet.isPostponed();
                packet.processClient(null);
                packet = new RemoveCorpseFromMapPacket();   // 再收到一次：找不到那具，原版不處理；硬處理也不會多刪
                packet.parse(new ByteBufferReader(ByteBuffer.wrap(got.payload)), null);
                accepted &= !packet.isConsistent(null);
                packet.processClient(null);
            }
        } finally {
            GameClient.client = false;
            GameServer.server = true;
        }
        expect("玩家端：" + (on ? "收下通知，同編號那具消失，同格另一具還在" : "那具留著（負對照）"), accepted && registered(otherCopy)
                && (on ? on(client, otherCopy) && !registered(copy) : on(client, copy, otherCopy) && registered(copy)));
        expect("之後死在同一格的：伺服器給的序號，玩家端" + (on ? "接得上，會變成屍體" : "接不上，卡在死掉的動物（負對照）"),
                isNextServerSquareIndex(client, server.getStaticMovingObjects().size()) == on);
        copy.removeFromWorld();
        otherCopy.removeFromWorld();
        clear();
    }

    /** 玩家端那一份：編號換成伺服器給的。 */
    private static IsoDeadBody clientCopy(IsoGridSquare square, short id) throws Exception {
        IsoDeadBody copy = animal(square, START, 0);
        ObjectIDManager.getInstance().remove(copy.getObjectID());
        copy.getObjectID().load(ByteBuffer.allocate(3).putShort(id).put((byte) 4).flip());
        ObjectIDManager.getInstance().addObject(copy);
        return copy;
    }

    /** 原版 {@code NetworkCharacterAI} 決定死掉的動物能不能變成屍體的那一個判斷。 */
    private static boolean isNextServerSquareIndex(IsoGridSquare square, int serverIndex) throws Exception {
        for (Class<?> c : NetworkCharacterAI.class.getDeclaredClasses()) {
            for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                if (m.getName().equals("isNextServerSquareIndex")) {
                    Object pending = alloc(c);
                    set(c, pending, "square", square);
                    set(c, pending, "serverIndex", serverIndex);
                    m.setAccessible(true);
                    return (boolean) m.invoke(pending);
                }
            }
        }
        throw new NoSuchMethodException("isNextServerSquareIndex");
    }

    /** 送出端壞掉不影響清屍體；Error 照常外拋。 */
    private static void sendFails() throws Exception {
        CaptureConnection a = connections.getFirst();
        IsoGridSquare square = square(150);
        long anomalies = on ? AnimalCorpseNotify.anomaliesForTest() : 0;
        IsoDeadBody body = animal(square, START, 0);
        a.fail = new IllegalStateException("<test> raknet");
        Throwable thrown = tryTick(START + 1.26F);
        a.fail = null;
        expect("一條連線送出拋例外：屍體照樣移除，另一條照樣收到；實際=" + sent(), thrown == null && on(square) && sent().equals(on ? List.of(id(body) + "@B") : List.of()));
        clear();
        UdpEngine engine = GameServer.udpEngine;
        body = animal(square, START, 0);
        GameServer.udpEngine = null;
        thrown = tryTick(START + 1.26F);
        GameServer.udpEngine = engine;
        expect("整個送出拋例外：屍體照樣移除" + (on ? "，記一次異常" : ""), thrown == null && on(square) && !registered(body)
                && (!on || AnimalCorpseNotify.anomaliesForTest() == anomalies + 1));
        body = animal(square, START, 0);
        a.fail = new NoClassDefFoundError("<test> raknet");
        thrown = tryTick(START + 1.26F);
        expect("送出拋 LinkageError：屍體照樣移除" + (on ? "，記一次異常" : ""), thrown == null && on(square) && !registered(body)
                && (!on || AnimalCorpseNotify.anomaliesForTest() == anomalies + 2));
        clear();
        if (on) {
            body = animal(square, START, 0);
            OutOfMemoryError oom = new OutOfMemoryError("<test> raknet");
            a.fail = oom;
            thrown = tryTick(START + 1.26F);
            a.fail = null;
            boolean kept = on(square, body) && registered(body);
            thrown = thrown == oom && tryTick(START + 1.27F) == null ? oom : null;
            expect("送出拋 OutOfMemoryError：照常外拋、那具還在，下一幀照樣清掉", thrown == oom && kept && on(square));
            expect("累計：到期 " + AnimalCorpseNotify.expiredForTest() + "、通知 " + AnimalCorpseNotify.notifiedForTest() + "、異常 " + AnimalCorpseNotify.anomaliesForTest(),
                    AnimalCorpseNotify.expiredForTest() == 10 && AnimalCorpseNotify.notifiedForTest() == 7 && AnimalCorpseNotify.anomaliesForTest() == 2);
        }
        a.fail = null;
        clear();
    }

    /** console 限量：前 20 筆逐筆印，之後滿 5 分鐘才印下一行。 */
    private static void logLimit() throws Exception {
        set(AnimalCorpseNotify.class, null, "linesLogged", 0);
        int[] printed = new int[4];
        long now = 1_000L, next = now + 300_000_000_000L;   // 文件寫的 5 分鐘
        for (int i = 0; i < 25; i++) {
            AnimalCorpseNotify.report("<limit>", now);
        }
        printed[0] = lines("expired <limit>");
        for (long t : new long[]{next - 1, next, next + 1}) {
            AnimalCorpseNotify.report("<limit>", t);
            printed[t == next - 1 ? 1 : t == next ? 2 : 3] = lines("expired <limit>");
        }
        expect("console 限量：25 筆只印 20 行，5 分鐘內不再印、滿了印一行；實際累計=" + java.util.Arrays.toString(printed),
                java.util.Arrays.equals(printed, new int[]{20, 20, 21, 21}));
    }

    private static int lines(String text) {
        return console.toString(StandardCharsets.UTF_8).split(java.util.regex.Pattern.quote(text), -1).length - 1;
    }

    /** 記 log 拋例外：照樣通知、照樣移除；拋 Error 時照常外拋。 */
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
            DebugLog.log("[AnimalCorpseNotifyTest] self-check");
        } catch (RuntimeException e) {
            own = e;
        }
        expect("自驗：DebugLog.log 真的拋例外", own instanceof IllegalStateException);
        IsoGridSquare square = square(160);
        for (Error e : new Error[]{null, new NoClassDefFoundError("<test> logger")}) {
            error[0] = e;
            set(AnimalCorpseNotify.class, null, "announced", false);
            IsoDeadBody body = animal(square, START, 0);
            Throwable thrown = tryTick(START + 1.26F);
            expect("記 log 拋 " + (e == null ? "IllegalStateException" : e.getClass().getSimpleName()) + "：照樣通知、照樣移除",
                    thrown == null && on(square) && sent().equals(List.of(id(body) + "@A", id(body) + "@B")));
            clear();
        }
        OutOfMemoryError oom = new OutOfMemoryError("<test> logger");
        error[0] = oom;
        animal(square, START, 0);
        expect("記 log 拋 OutOfMemoryError：照常外拋", tryTick(START + 1.26F) == oom);
    }

    // ---- 共用 ----

    private static void setUp(Path cache) throws Exception {
        // 空的 media：SandboxOptions 用預設值（做法同 MdcFluidDrySkipTest）
        File media = cache.toFile();
        ZomboidFileSystem.instance.base.set(media);
        ((ZomboidFileSystem.PZFolder) get(ZomboidFileSystem.class, ZomboidFileSystem.instance, "workdir")).set(media);
        LuaManager.loaded.add(ZomboidFileSystem.instance.getMediaFile("lua/shared/defines.lua").getAbsolutePath().replace("\\", "/"));
        LuaManager.platform = J2SEPlatform.getInstance();
        SandboxOptions.instance.hoursForCorpseRemoval.setValue(1.0);
        IsoCell cell = alloc(IsoCell.class);
        for (Field f : IsoCell.class.getDeclaredFields()) {
            if (List.of("objectList", "removeList", "addList", "processIsoObjectSet", "processIsoObjectRemove", "staticUpdaterObjectSet", "staticUpdaterObjectList").contains(f.getName())) {
                f.setAccessible(true);
                f.set(cell, java.util.Set.class.isAssignableFrom(f.getType()) ? new HashSet<>() : new ArrayList<>());
            }
        }
        set(IsoCell.class, cell, "safeToAdd", true);
        IsoWorld.instance.currentCell = cell;
        set(ServerMap.class, ServerMap.instance, "grid", alloc(IsoMetaGrid.class));   // 沒有載入任何區塊
        set(GameEntityManager.class, null, "engine", new Engine());
        UdpEngine engine = alloc(UdpEngine.class);
        set(UdpEngine.class, engine, "connections", new ArrayList<UdpConnection>());
        GameServer.udpEngine = engine;
        connections.add(conn("A", true, 100));
        connections.add(conn("B", true, 190));   // 離第一格 90 格：載具往前多載的那一段，原版「附近」的 64 格蓋不到
        connections.add(conn("loading", false, 100));   // 還沒進遊戲：原版不送
        connections.add(conn("far", true, 1_000));   // 在別的地方：動物不送，人類原版照送
    }

    private static void tick(float hours) {
        Throwable t = tryTick(hours);
        if (t != null) {
            throw new IllegalStateException(t);
        }
    }

    private static Throwable tryTick(float hours) {
        GameTime time = GameTime.getInstance();
        time.setNightsSurvived((int) (hours / 24.0F));
        time.setTimeOfDay(7.0F + hours % 24.0F);
        if (hours % 24.0F >= 17.0F) {
            throw new IllegalArgumentException("測試時間要落在 7:00～24:00");
        }
        try {
            IsoDeadBody.updateBodies();
            return null;
        } catch (Throwable t) {
            return t;
        }
    }

    private static IsoGridSquare square(int x) throws Exception {
        IsoGridSquare square = alloc(IsoGridSquare.class);
        square.x = x;
        square.y = 200;
        for (String list : List.of("staticMovingObjects", "movingObjects", "objects", "specialObjects")) {
            set(IsoGridSquare.class, square, list, new ArrayList<>());
        }
        return square;
    }

    private static IsoDeadBody animal(IsoGridSquare square, float deathTime, int stageAtDeath) throws Exception {
        IsoDeadBody body = body(square, deathTime);
        AnimalVisual visual = new AnimalVisual(body);
        visual.animalRotStage = stageAtDeath;
        set(IsoDeadBody.class, body, "baseVisual", visual);
        set(IsoDeadBody.class, body, "animalType", "rabdoe");
        set(IsoDeadBody.class, body, "animalRotStageAtDeath", stageAtDeath);
        return body;
    }

    private static IsoDeadBody body(IsoGridSquare square, float deathTime) throws Exception {
        IsoDeadBody body = alloc(IsoDeadBody.class);
        set(IsoDeadBody.class, body, "id", ObjectIDManager.createObjectID(ObjectIDType.DeadBody));
        set(IsoDeadBody.class, body, "deathTime", deathTime);
        set(IsoDeadBody.class, body, "characterOnlineId", (short) -1);
        body.square = square;
        body.setX(square.x + 0.5F);
        body.setY(square.y + 0.5F);
        square.getStaticMovingObjects().add(body);
        ObjectIDManager.getInstance().addObject(body);
        return body;
    }

    private static short id(IsoDeadBody body) {
        return (short) body.getObjectID().getObjectID();
    }

    private static boolean registered(IsoDeadBody body) {
        return ObjectIDType.DeadBody.getObjects().contains(body);
    }

    private static boolean on(IsoGridSquare square, IsoDeadBody... want) {
        return square.getStaticMovingObjects().equals(List.of(want));
    }

    /** 收到的通知，「編號@連線」。 */
    private static List<String> sent() {
        return connections.stream().flatMap(c -> c.got.stream().map(g -> g.id + "@" + c.name)).toList();
    }

    private static void clear() {
        connections.forEach(c -> c.got.clear());
    }

    private record Got(short id, boolean stillThere, byte[] payload) {
    }

    private static CaptureConnection conn(String name, boolean inGame, int x) throws Exception {
        CaptureConnection c = alloc(CaptureConnection.class);
        c.name = name;
        c.got = new ArrayList<>();
        c.buffer = ByteBuffer.allocate(1_024);
        c.writer = new ByteBufferWriter(c.buffer);
        c.connectArea = new Vector3[4];
        c.releventPos = new Vector3[4];
        c.releventPos[0] = new Vector3(x, 200.0F, 0.0F);
        c.setChunkGridWidth(13);   // 104 格；原版半徑 13 / 2 + 2 = 8 個 chunk
        c.setRelevantRange((byte) 8);
        HashMap<PacketTypes.PacketType, INetworkPacket> packets = new HashMap<>();
        packets.put(PacketTypes.PacketType.RemoveCorpseFromMap, new RemoveCorpseFromMapPacket());
        set(PacketsCache.class, c, "packets", packets);
        set(UdpConnection.class, c, "fullyConnected", inGame);
        GameServer.udpEngine.connections.add(c);
        return c;
    }

    /** 只替換 RakNet 送出端的真連線：封包內容仍由原版寫出。 */
    private static final class CaptureConnection extends UdpConnection {
        String name;
        ByteBuffer buffer;
        ByteBufferWriter writer;
        ArrayList<Got> got;
        Throwable fail;

        /** 永不執行：實例一律以 Unsafe 配置。 */
        private CaptureConnection() {
            super(null, 0L, 0);
        }

        @Override
        public ByteBufferWriter startPacket() {
            if (fail instanceof Error e) {
                throw e;
            }
            if (fail != null) {
                throw (RuntimeException) fail;
            }
            writer.clear();
            return writer;
        }

        @Override
        public void cancelPacket() {
            throw new IllegalStateException("封包寫出失敗");
        }

        @Override
        public void endPacket(int priority, int reliability, byte ordering) {
            buffer.flip();
            ByteBufferReader r = new ByteBufferReader(buffer);
            r.getByte();
            if (r.getShort() != PacketTypes.PacketType.RemoveCorpseFromMap.getId()) {
                throw new IllegalStateException("不該有別種封包");
            }
            byte[] payload = new byte[buffer.remaining()];
            buffer.get(payload);
            ObjectID id = ObjectIDManager.createObjectID(ObjectIDType.DeadBody);
            id.load(ByteBuffer.wrap(payload));
            IsoDeadBody body = (IsoDeadBody) id.getObject();
            got.add(new Got((short) id.getObjectID(), body != null && body.square.getStaticMovingObjects().contains(body), payload));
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
        OUT.println((ok ? "acn pass  " : "acn FAIL  ") + what);
        if (!ok) {
            failed++;
        }
    }
}
