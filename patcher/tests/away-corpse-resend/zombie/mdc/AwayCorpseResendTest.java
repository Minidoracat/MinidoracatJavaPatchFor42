package zombie.mdc;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import gnu.trove.list.array.TShortArrayList;
import se.krka.kahlua.j2se.J2SEPlatform;
import zombie.Lua.LuaManager;
import zombie.ZomboidFileSystem;
import zombie.characters.IsoGameCharacter;
import zombie.characters.IsoPlayer;
import zombie.characters.NetworkPlayerAI;
import zombie.characters.animals.IsoAnimal;
import zombie.core.logger.LoggerManager;
import zombie.core.logger.ZLogger;
import zombie.core.network.ByteBufferReader;
import zombie.core.network.ByteBufferWriter;
import zombie.core.raknet.UdpConnection;
import zombie.core.raknet.UdpEngine;
import zombie.core.skinnedmodel.visual.AnimalVisual;
import zombie.debug.DebugLog;
import zombie.debug.DebugType;
import zombie.debug.LogSeverity;
import zombie.iso.IsoCell;
import zombie.iso.IsoChunk;
import zombie.iso.IsoDirections;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoWorld;
import zombie.iso.Vector3;
import zombie.iso.objects.IsoDeadBody;
import zombie.iso.objects.ShadowParams;
import zombie.network.ClientChunkRequest;
import zombie.network.GameServer;
import zombie.network.PacketTypes.PacketType;
import zombie.network.PacketsCache;
import zombie.network.PlayerDownloadServer;
import zombie.network.ServerMap;
import zombie.network.id.ObjectID;
import zombie.network.id.ObjectIDManager;
import zombie.network.id.ObjectIDType;
import zombie.network.packets.ChunkObjectStateRequestPacket;
import zombie.network.packets.INetworkPacket;
import zombie.network.packets.character.DeadAnimalPacket;
import zombie.popman.animal.AnimalInstanceManager;

/**
 * W143 離線補算死掉的動物補送屍體：真 {@code IsoPlayer.onDied}、真 {@code ChunkObjectStateRequestPacket.parse}、真封包寫出的
 * 位元組；玩家端照原版收封包的規則（{@code parse}／{@code isConsistent}／{@code postpone}，本體由 SmokeCheck SHA 鎖住）做一份小模型，
 * 每個情境最後比對「玩家端那一格和伺服器一樣」「之後死在同一格的變得成屍體」。
 * argv：{@code vanilla}（只有 jar）與 {@code off} 是負對照，{@code on} 是出貨組態，{@code logthrow} 的日誌一寫就拋例外。
 */
public final class AwayCorpseResendTest {
    private static final java.io.PrintStream OUT = System.out;
    private static final ByteArrayOutputStream console = new ByteArrayOutputStream();
    private static final Map<Integer, IsoChunk> loadedOnServer = new HashMap<>();
    private static final List<Player> players = new ArrayList<>();
    private static int failed;
    private static boolean on;
    private static boolean vanilla;
    private static short nextOnlineId = 100;
    /** 補算死掉幾隻、玩家端收到幾具補送、故意弄壞幾次：和 helper 的累計對帳。 */
    private static int awayDeaths, added, broken;
    /** 正在死的動物編號：原版那一包要帶著它。 */
    private static short dying;

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        switch (mode) {
            case "on", "logthrow" -> on = true;
            case "off" -> { }
            case "vanilla" -> vanilla = true;
            default -> throw new IllegalArgumentException(mode);
        }
        expect("自驗：ChunkObjectStateRequestPacket 來自" + (vanilla ? "測試 jar（原版）" : "手術產物"),
                ChunkObjectStateRequestPacket.class.getProtectionDomain().getCodeSource().getLocation().getPath().endsWith(".jar") == vanilla);
        Path cache = Files.createTempDirectory("mdc-away-corpse");
        ZomboidFileSystem.instance.setCacheDir(cache.toString());
        GameServer.server = true;
        DebugType.General.setLogSeverity(LogSeverity.All);
        DebugLog.getInstance().setStdOut("logthrow".equals(mode) ? new java.io.OutputStream() {
            @Override
            public void write(int b) {
                throw new IllegalStateException("<test> logger");
            }
        } : console);
        try {
            setUp(cache);
            firstBackFromSave();
            loadedBeforeServer();
            servedByServer();
            diedWhileLoading();
            alreadyHadIt();
            twoOnOneSquare();
            leaveAndReturn();
            goneBeforeLoaded();
            askedAgain();
            askedThenDied();
            lateConfirm();
            passingBy();
            noDownloads();
            sameNumber();
            loggingIn();
            unregisteredId();
            ordinaryDeath();
            throwingConnection();
            if (!vanilla) {
                Helper.verify(mode);
            }
        } finally {
            DebugLog.getInstance().setStdOut(console);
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
            OUT.println("away-corpse-resend FAIL " + failed);
            System.exit(1);
        }
        OUT.println("away-corpse-resend OK mode=" + mode);
        System.exit(0);
    }

    /** issue #17 本體：A 拿到的是存檔裡的舊資料，還在載入時伺服器補算、動物死亡；A 載入完送確認。 */
    private static void firstBackFromSave() throws Exception {
        Yard yard = new Yard(1);
        Player a = new Player("A", 1);
        List<Integer> stale = yard.saved();
        serverLoads(yard);
        IsoDeadBody body = yard.dieAway(yard.animal());
        expect("還沒載入完：只有原版那一包；實際=" + a.sent, a.sent.equals(List.of("AnimalDeath")));
        a.sent.clear();
        a.load(yard, stale);
        a.confirm(yard);
        same("存檔舊資料、死在載入途中：A 載入完", yard, a, on);
        a.confirm(yard);
        same("同一塊再確認一次也不會多一具", yard, a, on);
        expect("一共只補一次；實際=" + a.sent, a.sent.equals(on ? sequence(body) : List.of()));
        done(a);
    }

    /** A 載入完的時候伺服器還沒載入那一塊（原版把確認記下來，之後不經過 parse）；動物之後才死。 */
    private static void loadedBeforeServer() throws Exception {
        Yard yard = new Yard(2);
        Player a = new Player("A", 2);
        a.load(yard, yard.saved());
        a.confirm(yard);
        expect("伺服器還沒載入那一塊：照原版記下確認、什麼都不送", a.sent.isEmpty() && a.connection.chunkObjectStateRequests.size() == 2);
        serverLoads(yard);
        IsoDeadBody body = yard.dieAway(yard.animal());
        same("A 先載入完、動物之後才死：死亡當下補送", yard, a, on);
        List<String> want = new ArrayList<>(on ? sequence(body) : List.of());
        want.add("AnimalDeath");
        expect("死亡當下恰補一次；實際=" + a.sent, a.sent.equals(want));
        done(a);
    }

    /** 晚到的 B 拿到伺服器現場序列化的資料，裡面已經有屍體：一包都不多送。 */
    private static void servedByServer() throws Exception {
        Yard yard = new Yard(3);
        serverLoads(yard);
        yard.dieAway(yard.animal());
        yard.dieAway(yard.animal());
        Player b = new Player("B", 3);
        b.load(yard, serve(b, yard));
        b.confirm(yard);
        same("晚到的 B：區塊資料已經有兩具", yard, b, true);
        expect("晚到的 B：沒有補送任何一包；實際=" + b.sent, b.sent.isEmpty());
        done(b);
    }

    /** 伺服器現場序列化之後、B 載入完之前又死一隻：只補那一隻。 */
    private static void diedWhileLoading() throws Exception {
        Yard yard = new Yard(4);
        serverLoads(yard);
        yard.dieAway(yard.animal());
        Player b = new Player("B", 4);
        List<Integer> data = serve(b, yard);
        IsoDeadBody second = yard.dieAway(yard.animal());
        b.sent.clear();
        b.load(yard, data);
        b.confirm(yard);
        same("序列化之後又死一隻：B 載入完", yard, b, on);
        expect("只補那一隻、恰一次；實際=" + b.sent, b.sent.equals(on ? sequence(second) : List.of()));
        done(b);
    }

    /** B 本來就在家、看得到那隻動物：原版會把牠變成屍體；補送之後還是恰好一具、動物不留。 */
    private static void alreadyHadIt() throws Exception {
        Yard yard = new Yard(5);
        serverLoads(yard);
        Player a = new Player("A", 5);
        Player b = new Player("B", 5);
        b.load(yard, serve(b, yard));
        b.confirm(yard);
        Animal one = yard.animal(), two = yard.animal();
        b.animals.add(one.getOnlineID());
        b.animals.add(two.getOnlineID());
        a.load(yard, yard.saved());
        a.confirm(yard);
        yard.dieAway(one);
        yard.dieAway(two);
        same("B 看得到那兩隻動物：恰好各一具", yard, b, true);
        expect("B 端沒有留下動物", b.animals.isEmpty());
        same("同時回來的 A", yard, a, on);
        List<Integer> before = List.copyOf(a.at(yard));
        a.fresh();   // A 斷線重連：新連線，拿到伺服器現場資料
        a.load(yard, serve(a, yard));
        a.confirm(yard);
        same("A 重連後重新載入", yard, a, true);
        expect("重連後沒有多送；重連前=" + before + " 實際=" + a.sent, a.sent.isEmpty());
        done(a, b);
    }

    /** 同一格原本就有一具（存檔裡的），又死兩隻：順序和伺服器一致。 */
    private static void twoOnOneSquare() throws Exception {
        Yard yard = new Yard(6);
        yard.oldCorpse();
        Player a = new Player("A", 6);
        List<Integer> stale = yard.saved();
        serverLoads(yard);
        yard.dieAway(yard.animal());
        yard.dieAway(yard.animal());
        a.load(yard, stale);
        a.confirm(yard);
        same("同一格一具舊的、兩隻死在載入途中", yard, a, on);
        done(a);
    }

    /** 回來馬上離開再回：伺服器那一塊還載入著，第二次拿到的是現場資料。 */
    private static void leaveAndReturn() throws Exception {
        Yard yard = new Yard(7);
        Player a = new Player("A", 7);
        List<Integer> stale = yard.saved();
        ask(a, yard);
        serverLoads(yard);
        a.unload(yard);            // 還沒載入完就離開：沒有確認
        yard.dieAway(yard.animal());
        a.sent.clear();
        a.load(yard, serve(a, yard));
        a.confirm(yard);
        same("離開再回來（現場資料）", yard, a, true);
        expect("沒有多送；實際=" + a.sent, a.sent.isEmpty() && stale.isEmpty());
        done(a);
    }

    /** 還沒補送就被撿走、編號被別具用了、動物編號已經給了別隻活的：不送不存在的、不刪別具、不刪活的。 */
    private static void goneBeforeLoaded() throws Exception {
        Yard yard = new Yard(8);
        Player a = new Player("A", 8);
        List<Integer> stale = yard.saved();
        serverLoads(yard);
        IsoDeadBody taken = yard.dieAway(yard.animal());
        IsoDeadBody clash = yard.dieAway(yard.animal());
        Animal reusedId = yard.animal();
        IsoDeadBody kept = yard.dieAway(reusedId);
        yard.square.getStaticMovingObjects().remove(taken);
        ObjectIDManager.getInstance().remove(taken.getObjectID());
        yard.square.getStaticMovingObjects().remove(clash);
        IsoDeadBody other = yard.body((short) -1);   // 別處的另一具拿到同一個編號
        yard.square.getStaticMovingObjects().remove(other);
        ObjectIDManager.getInstance().remove(other.getObjectID());
        other.getObjectID().set(clash.getObjectID());
        ObjectIDManager.getInstance().addObject(other);
        Animal alive = yard.animal();
        alive.setOnlineID(reusedId.getOnlineID());
        AnimalInstanceManager.getInstance().add(alive, alive.getOnlineID());
        a.sent.clear();
        a.load(yard, stale);
        a.confirm(yard);
        expect("撿走的與編號被別具用了的都不送，只送還在的那具；動物編號給了別隻活的就不刪牠；實際=" + a.sent,
                a.sent.equals(on ? List.of("delete[]", "remove " + id(kept), "add " + id(kept)) : List.of()));
        AnimalInstanceManager.getInstance().remove(alive);
        ObjectIDManager.getInstance().remove(other.getObjectID());
        done(a);
    }

    /** 離開再回來，這次伺服器已經卸載那一塊、又送了存檔舊資料：第二次載入完才補，不看上一次載入過。 */
    private static void askedAgain() throws Exception {
        Yard yard = new Yard(13);
        Player a = new Player("A", 13);
        List<Integer> stale = yard.saved();
        ask(a, yard);
        a.load(yard, stale);
        a.confirm(yard);
        a.unload(yard);
        ask(a, yard);
        serverLoads(yard);
        yard.dieAway(yard.animal());
        expect("第二次還在載入：只有原版那一包；實際=" + a.sent, a.sent.equals(List.of("AnimalDeath")));
        a.load(yard, stale);
        a.confirm(yard);
        same("離開再回來，兩次都是存檔舊資料", yard, a, on);
        done(a);
    }

    /** 離開再回來，請求剛到、伺服器還沒處理就死了：玩家端正在重新載入，一包都不多送；伺服器接著現場序列化，已經含屍體。 */
    private static void askedThenDied() throws Exception {
        Yard yard = new Yard(18);
        Player a = new Player("A", 18);
        a.load(yard, yard.saved());
        a.confirm(yard);
        a.unload(yard);
        serverLoads(yard);
        if (!vanilla) {
            Helper.queue(a.connection.getPlayerDownloadServer(), yard);
        }
        yard.dieAway(yard.animal());
        expect("請求還在排隊就死了：只有原版那一包、沒有留下屍體登記；實際=" + a.sent, a.sent.equals(List.of("AnimalDeath")) && a.index.isEmpty());
        a.load(yard, serve(a, yard));
        a.confirm(yard);
        same("請求還在排隊就死了，伺服器現場序列化", yard, a, true);
        done(a);
    }

    /** 上一次載入的確認晚到，伺服器以為第二次已經載入完，死亡當下就補了：玩家端那時有沒有格子，再確認之後都恰好一具。 */
    private static void lateConfirm() throws Exception {
        for (boolean loadedFirst : new boolean[]{false, true}) {
            Yard yard = new Yard(loadedFirst ? 21 : 20);
            Player a = new Player("A", yard.wx / 100);
            List<Integer> stale = yard.saved();
            a.load(yard, stale);
            a.unload(yard);
            ask(a, yard);
            a.confirm(yard);
            serverLoads(yard);
            if (loadedFirst) {
                a.load(yard, stale);
            }
            yard.dieAway(yard.animal());
            if (!loadedFirst) {
                a.load(yard, stale);
            }
            a.confirm(yard);
            same("上一次載入的確認晚到，" + (loadedFirst ? "已經載入完才死" : "還沒載入完就死"), yard, a, on);
            done(a);
        }
    }

    /** 沒有下載物件的連線（登入被拒、還沒斷線）：不記、不送。 */
    private static void noDownloads() throws Exception {
        Yard yard = new Yard(19);
        Player a = new Player("A", 19);
        a.connection.setPlayerDownloadServer(null);
        a.load(yard, yard.saved());
        a.confirm(yard);
        serverLoads(yard);
        yard.dieAway(yard.animal());
        a.confirm(yard);
        expect("沒有下載物件的連線：只有原版那一包；實際=" + a.sent, a.sent.equals(List.of("AnimalDeath")));
        done(a);
    }

    /** 在載入寬度內、但沒有載入那一塊的人：一包都不多收（玩家端找不到格子也會把屍體登記起來，不會自己清掉）。 */
    private static void passingBy() throws Exception {
        Yard yard = new Yard(14);
        Player a = new Player("A", 14);
        serverLoads(yard);
        yard.dieAway(yard.animal());
        expect("路過的人：只有原版那一包、沒有留下屍體登記；實際=" + a.sent, a.sent.equals(List.of("AnimalDeath")) && a.index.isEmpty());
        done(a);
    }

    /** 編號繞回：補過之後，玩家又從伺服器還沒載入的鄰近區塊讀進一具同號的舊屍體；確認那一塊時不會再動到這一具。 */
    private static void sameNumber() throws Exception {
        Yard yard = new Yard(15), near = new Yard(16);
        Player a = new Player("A", 15);
        a.load(yard, yard.saved());
        a.confirm(yard);
        serverLoads(yard);
        IsoDeadBody body = yard.dieAway(yard.animal());
        a.load(near, List.of(id(body)));
        a.confirm(near);
        same("鄰近區塊有同號舊屍體", yard, a, on);
        expect("鄰近那一具還在", a.at(near).equals(List.of(id(body))));
        done(a);
    }

    /**
     * 登入途中：載入完之前死的，確認時才補；確認已經到了、伺服器還沒處理完連線（這時還沒有他的位置）就死的，死亡當下補，
     * 之後不會有第二次確認。
     */
    private static void loggingIn() throws Exception {
        Yard yard = new Yard(11);
        Player a = new Player("A", 11);
        a.connection.inGame(false);
        Vector3 where = a.connection.releventPos[0];
        a.connection.releventPos[0] = new Vector3();
        List<Integer> stale = yard.saved();
        serverLoads(yard);
        yard.dieAway(yard.animal());
        expect("登入途中：一包都不送；實際=" + a.sent, a.sent.isEmpty());
        a.load(yard, stale);
        a.confirm(yard);
        same("登入載入完", yard, a, on);
        yard.dieAway(yard.animal());
        a.connection.releventPos[0] = where;
        a.connection.inGame(true);
        same("確認比連線完成先到，中間又死一隻", yard, a, on);
        done(a);
    }

    /** 屍體編號輪到 -1：玩家端不登記這個編號，照編號移不掉，補兩次就多一具。照原版不補。 */
    private static void unregisteredId() throws Exception {
        Object lastId = get(ObjectIDType.class, ObjectIDType.DeadBody, "lastId");
        set(ObjectIDType.class, ObjectIDType.DeadBody, "lastId", 65_534L);
        Yard yard = new Yard(12);
        Player a = new Player("A", 12);
        List<Integer> stale = yard.saved();
        serverLoads(yard);
        IsoDeadBody body = yard.dieAway(yard.animal());
        a.load(yard, stale);
        a.confirm(yard);
        expect("編號 -1 的屍體照原版不補；編號=" + id(body) + " 實際=" + a.sent, id(body) == -1 && a.sent.equals(List.of("AnimalDeath")));
        ObjectIDManager.getInstance().remove(body.getObjectID());
        set(ObjectIDType.class, ObjectIDType.DeadBody, "lastId", lastId);
        done(a);
    }

    /** 在旁邊時老死、被宰、餓死（不是補算死的）：封包和原版一模一樣，載入中的玩家也不補。 */
    private static void ordinaryDeath() throws Exception {
        Yard yard = new Yard(9);
        serverLoads(yard);
        Player a = new Player("A", 9);
        a.load(yard, serve(a, yard));
        Animal animal = yard.animal();
        a.animals.add(animal.getOnlineID());
        yard.die(animal);
        same("不是補算死的：照原版變成屍體", yard, a, true);
        expect("不是補算死的：只有原版那一包；實際=" + a.sent, a.sent.equals(List.of("AnimalDeath")));
        a.sent.clear();
        a.confirm(yard);
        expect("確認時也不多送", a.sent.isEmpty());
        done(a);
    }

    /** 補送的第 1、2、3 包各在取緩衝區、寫封包、送出時拋例外：不外拋、別人照收、緩衝區解鎖、原版照走；下次確認補得回來。 */
    private static void throwingConnection() throws Exception {
        for (Throwable fail : new Throwable[]{new NoClassDefFoundError("<test> raknet"), new java.nio.BufferOverflowException(), new IllegalStateException("<test> endPacket")}) {
            for (int nth = 1; nth <= 3; nth++) {
                String what = "第 " + nth + " 包拋 " + fail.getClass().getSimpleName();
                Yard yard = new Yard(10);
                Player a = new Player("A", 10);
                Player b = new Player("B", 10);
                List<Integer> stale = yard.saved();
                serverLoads(yard);
                a.load(yard, stale);
                a.confirm(yard);
                b.load(yard, stale);
                b.confirm(yard);
                Animal animal = yard.animal();
                a.connection.breakAt(fail, nth);
                Throwable thrown = null;
                try {
                    yard.dieAway(animal);
                } catch (Throwable t) {
                    thrown = t;
                }
                expect("死亡當下" + what + "：不外拋、緩衝區沒有留著鎖、原版那一包照送；實際=" + a.sent,
                        thrown == null && a.connection.open == 0 && b.connection.open == 0 && a.sent.getLast().equals("AnimalDeath"));
                same("排在後面的 B 照收", yard, b, on);
                a.confirm(yard);
                same("死亡當下" + what + "：A 再確認時補得到", yard, a, on);

                Player c = new Player("C", 10);
                yard.dieAway(yard.animal());   // 第二具：第一具壞了不影響它
                c.sent.clear();
                c.load(yard, stale);
                c.connection.breakAt(fail, nth);
                try {
                    c.confirm(yard);
                } catch (Throwable t) {
                    thrown = t;
                }
                expect("確認時" + what + "：不外拋、緩衝區沒有留著鎖、另一具照送；實際=" + c.sent,
                        thrown == null && c.connection.open == 0 && c.at(yard).size() == (on ? 1 : 0));
                c.confirm(yard);
                expect("確認時" + what + "：再確認時補得到、不多一具；伺服器=" + yard.ids() + " 玩家端=" + c.at(yard),
                        Set.copyOf(c.at(yard)).equals(on ? Set.copyOf(yard.ids()) : Set.of()) && c.at(yard).size() == (on ? 2 : 0));
                done(a, b, c);
            }
        }
    }

    // ---- 斷言 ----

    /** 玩家端那一格要和伺服器一致（{@code fixed}）；沒修時恰少了補算死掉的，而且之後死在同一格的卡住。 */
    private static void same(String what, Yard yard, Player player, boolean fixed) throws Exception {
        List<Integer> server = yard.ids();
        expect(what + "：玩家端那一格" + (fixed ? "和伺服器一樣" : "少了補算死掉的（負對照：原版的問題）") + "；伺服器=" + server + " 玩家端=" + player.at(yard),
                fixed ? player.at(yard).equals(server) : player.at(yard).size() < server.size());
        boolean next = player.at(yard).size() == server.size();
        expect(what + "：之後死在同一格的" + (fixed ? "變得成屍體" : "卡在死掉的動物（負對照）"), next == fixed);
    }

    private static List<String> sequence(IsoDeadBody body) {
        return List.of("delete[" + body.getCharacterOnlineID() + "]", "remove " + id(body), "add " + id(body));
    }

    // ---- 伺服器 ----

    /** 一塊只有一格的牧場。 */
    private static final class Yard {
        final int wx;
        final IsoChunk chunk = alloc(IsoChunk.class);
        final IsoGridSquare square = alloc(IsoGridSquare.class);

        Yard(int n) throws Exception {
            wx = n * 100;
            chunk.wx = wx;
            chunk.wy = 0;
            square.x = wx * 8 + 3;
            square.y = 3;
            square.chunk = chunk;
            for (String list : List.of("staticMovingObjects", "movingObjects", "objects", "specialObjects", "worldObjects")) {
                set(IsoGridSquare.class, square, list, new ArrayList<>());
            }
        }

        int key() {
            return square.x;
        }

        List<Integer> ids() {
            return square.getStaticMovingObjects().stream().map(b -> id((IsoDeadBody) b)).toList();
        }

        /** 存檔檔案裡的內容：這時候的屍體。 */
        List<Integer> saved() {
            return ids();
        }

        void oldCorpse() throws Exception {
            body((short) -1);
        }

        Animal animal() throws Exception {
            Animal animal = alloc(Animal.class);
            set(IsoGameCharacter.class, animal, "health", 1.0F);
            animal.setOnlineID(nextOnlineId++);
            return animal;
        }

        /** 真的走 AnimalAwayProbe 的補算入口死掉。 */
        IsoDeadBody dieAway(Animal animal) throws Exception {
            if (vanilla) {
                animal.updateStatsAway(800 * 24);
            } else {
                Helper.catchUp(animal);
            }
            awayDeaths++;
            return die(animal);
        }

        /** 原版順序：建立屍體（放進格子、登記編號）→ IsoPlayer.onDied 送 AnimalDeath。 */
        IsoDeadBody die(Animal animal) throws Exception {
            IsoDeadBody body = body(animal.getOnlineID());
            Method onDied = IsoPlayer.class.getDeclaredMethod("onDied", IsoGameCharacter.class, IsoDeadBody.class);
            onDied.setAccessible(true);
            dying = animal.getOnlineID();
            onDied.invoke(animal, animal, body);
            return body;
        }

        IsoDeadBody body(short onlineId) throws Exception {
            IsoDeadBody body = alloc(IsoDeadBody.class);
            set(IsoDeadBody.class, body, "id", ObjectIDManager.createObjectID(ObjectIDType.DeadBody));
            set(IsoDeadBody.class, body, "characterOnlineId", onlineId);
            set(IsoDeadBody.class, body, "baseVisual", new AnimalVisual(body));
            set(IsoDeadBody.class, body, "animalType", "rabdoe");
            set(IsoDeadBody.class, body, "animalGenome", new ArrayList<>());
            set(IsoDeadBody.class, body, "animalGeneticDisorder", new ArrayList<>());
            set(IsoDeadBody.class, body, "shadowParams", new ShadowParams(0.0F, 0.0F, 0.0F));
            body.setForwardIsoDirection(IsoDirections.N);
            body.square = square;
            body.setCurrent(square);
            body.setX(square.x + 0.5F);
            body.setY(square.y + 0.5F);
            square.getStaticMovingObjects().add(body);
            ObjectIDManager.getInstance().addObject(body);
            return body;
        }
    }

    private static final class Animal extends IsoAnimal {
        /** 永不執行：實例一律以 Unsafe 配置。 */
        private Animal() {
            super((IsoCell) null);
        }

        @Override
        public void updateStatsAway(int hours) {
            try {
                AwayCorpseResendTest.set(IsoGameCharacter.class, this, "health", 0.0F);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public boolean isDead() {
            return getHealth() <= 0.0F;
        }

        @Override
        public boolean isOnHook() {
            return false;
        }

        @Override
        public NetworkPlayerAI getNetworkCharacterAI() {
            return alloc(QuietAi.class);
        }
    }

    private static final class QuietAi extends NetworkPlayerAI {
        /** 永不執行：實例一律以 Unsafe 配置。 */
        private QuietAi() {
            super(null);
        }

        @Override
        public void syncDamage() {
        }
    }

    private static void serverLoads(Yard yard) {
        loadedOnServer.put(yard.wx, yard.chunk);
    }

    /** 玩家端要這一塊（伺服器還沒載入：接著從存檔送舊資料）。 */
    private static void ask(Player player, Yard yard) {
        if (!vanilla) {
            Helper.ask(player.connection.getPlayerDownloadServer(), yard);
        }
    }

    /** 玩家端要這一塊、伺服器現場序列化給這條連線：回傳當下的內容。 */
    private static List<Integer> serve(Player player, Yard yard) {
        ask(player, yard);
        if (!vanilla) {
            Helper.served(yard.chunk);
        }
        return yard.ids();
    }

    public static final class TestServerMap extends ServerMap {
        @Override
        public IsoChunk getChunk(int wx, int wy) {
            return loadedOnServer.get(wx);
        }
    }

    /** vanilla 模式的 classpath 沒有 helper：呼叫都集中在這裡，不讓測試本體解析到。 */
    private static final class Helper {
        static void catchUp(Animal animal) {
            AnimalAwayProbe.updateStatsAwayZone(animal, 800 * 24);
        }

        static void queue(PlayerDownloadServer pds, Yard yard) {
            ClientChunkRequest request = new ClientChunkRequest();
            ClientChunkRequest.Chunk c = request.getChunk();
            c.wx = yard.wx;
            c.wy = yard.chunk.wy;
            request.chunks.add(c);
            pds.ccrWaiting.add(request);
        }

        static void ask(PlayerDownloadServer pds, Yard yard) {
            queue(pds, yard);
            ChunkRequestPacker.packQueue(pds);   // 每次 update 去重之前的真掛點
            pds.ccrWaiting.clear();
        }

        static void served(IsoChunk chunk) {
            AwayCorpseResend.served(chunk);   // ChunkRequestPacker.saveLoadedChunk 會呼叫，由 SmokeCheck 釘住
        }

        /** 一條連線走了很遠、或還沒登入完就一直送確認：記的區塊有上限，丟最早確認的，又確認一次的算最新。 */
        static void longDrive() throws Exception {
            Yard yard = new Yard(17);
            Player a = new Player("A", 17);
            a.load(yard, yard.saved());
            a.connection.inGame(false);
            AwayCorpseResend.confirming(a.connection);
            for (int i = 0; i < 3 * AwayCorpseResend.LOADED_LIMIT; i++) {
                AwayCorpseResend.loadedChunk(ServerMap.instance, 5_000 + i, -i);
            }
            a.connection.inGame(true);
            a.confirm(yard);
            Map<?, ?> loaded = (Map<?, ?>) get(AwayCorpseResend.class, null, "LOADED");
            LinkedHashSet<?> has = (LinkedHashSet<?>) loaded.get(a.connection.getPlayerDownloadServer());
            Object mine = has.getLast();
            for (int i = 1; i < AwayCorpseResend.LOADED_LIMIT; i++) {
                AwayCorpseResend.loadedChunk(ServerMap.instance, 12_000 + i, i);
            }
            boolean oldest = mine.equals(has.getFirst());
            a.confirm(yard);
            boolean newest = mine.equals(has.getLast());
            Object next = has.getFirst();
            AwayCorpseResend.loadedChunk(ServerMap.instance, 20_000, 0);
            expect("擠掉的是最早確認的那一塊，又確認一次的移到最後", oldest && newest && !has.contains(next) && has.contains(mine));
            int size = has.size();
            serverLoads(yard);
            yard.dieAway(yard.animal());
            same("走過很多區塊之後，剛載入的那一塊照樣補送", yard, a, on);
            expect("記的區塊恰到上限、沒有下載物件的連線一塊都沒記；實際=" + size, size == AwayCorpseResend.LOADED_LIMIT && !loaded.containsKey(null));
            done(a);
        }

        static void verify(String mode) throws Exception {
            expect("自驗：argv=" + mode + " 與 -Dmdc.awayCorpseResend=" + System.getProperty("mdc.awayCorpseResend") + " 相符", AwayCorpseResend.ENABLED == on);
            if (on) {
                longDrive();
            }
            long[] s = AwayCorpseResend.statsForTest();
            boolean quiet = !"logthrow".equals(mode);
            expect("累計：died=" + s[0] + " corpses=" + s[1] + " tracked=" + s[2] + " anomalies=" + s[3] + " waiting=" + s[4] + "；測試自己數的 " + awayDeaths + "、" + added + "、" + broken,
                    on ? s[0] == awayDeaths && s[1] == added && added > 0 && s[4] == 0 && (quiet ? s[3] == broken : s[3] > broken) : s[0] == 0 && s[1] == 0 && s[2] == 0 && s[3] == 0);
            if (!quiet) {
                return;
            }
            String text = console.toString(StandardCharsets.UTF_8);
            String line = "[AwayCorpseResend] 首次生效";
            expect("console：生效狀態恰一行，寫明 mode", text.contains(line) && text.indexOf(line) == text.lastIndexOf(line) && text.contains("照原版）mode=" + (on ? "on" : "off")));
            if (on) {
                logLimit();
            }
        }

        /** console 限量：前 20 筆逐筆印，之後滿 5 分鐘才印下一行。 */
        private static void logLimit() throws Exception {
            set(AwayCorpseResend.class, null, "linesLogged", 0);
            long now = 1_000L, next = now + 300_000_000_000L;
            int[] printed = new int[4];
            for (int i = 0; i < 25; i++) {
                AwayCorpseResend.report("<limit>", now);
            }
            printed[0] = lines();
            for (int i = 0; i < 3; i++) {
                AwayCorpseResend.report("<limit>", next - 1 + i);
                printed[i + 1] = lines();
            }
            expect("console 限量：25 筆只印 20 行，5 分鐘內不再印、滿了印一行；實際累計=" + java.util.Arrays.toString(printed),
                    java.util.Arrays.equals(printed, new int[]{20, 20, 21, 21}));
        }

        private static int lines() {
            return console.toString(StandardCharsets.UTF_8).split("resent <limit>", -1).length - 1;
        }
    }

    // ---- 玩家端 ----

    /** 玩家端的小模型：只有載入了的格子上才放得下東西；規則照原版各封包的 parse／isConsistent／postpone。 */
    private static final class Player {
        final String name;
        final Set<Integer> loaded = new HashSet<>();
        final Set<Short> animals = new HashSet<>();
        final Map<Integer, List<Corpse>> corpses = new HashMap<>();
        /** 原版的全域編號表：一個編號只指得到最後登記的那一具。 */
        final Map<Integer, Corpse> index = new HashMap<>();
        final List<String> sent = new ArrayList<>();
        final int yard;
        Connection connection;

        Player(String name, int yard) throws Exception {
            this.name = name;
            this.yard = yard;
            fresh();
            players.add(this);
        }

        /** 新連線（剛登入，或斷線重連）。 */
        void fresh() throws Exception {
            GameServer.udpEngine.connections.remove(connection);
            connection = connection(this, yard * 800 + 3);
            loaded.clear();
            corpses.clear();
            index.clear();
            animals.clear();
            sent.clear();
        }

        List<Integer> at(Yard yard) {
            return corpses.getOrDefault(yard.key(), List.of()).stream().map(c -> c.id).toList();
        }

        void load(Yard yard, List<Integer> data) {
            loaded.add(yard.key());
            corpses.put(yard.key(), new ArrayList<>());
            data.forEach(id -> put(yard.key(), id));
        }

        /** 原版先登記編號再找格子：格子沒載入就只剩登記。 */
        private void put(int key, int id) {
            Corpse corpse = new Corpse(id);
            index.put(id, corpse);
            if (loaded.contains(key)) {
                corpses.get(key).add(corpse);
            }
        }

        void unload(Yard yard) {
            loaded.remove(yard.key());
            if (corpses.remove(yard.key()) instanceof List<Corpse> gone) {   // 還沒載入完就離開的什麼都沒有
                index.values().removeAll(gone);
            }
        }

        /** 載入完一塊後原版送的 ChunkObjectStateRequest：真的寫、真的在伺服器 parse。 */
        void confirm(Yard yard) {
            ChunkObjectStateRequestPacket request = new ChunkObjectStateRequestPacket();
            request.setData(new TShortArrayList(new short[]{(short) yard.wx, 0}));
            ByteBufferWriter w = new ByteBufferWriter(ByteBuffer.allocate(64));
            request.write(w);
            w.bb.flip();
            new ChunkObjectStateRequestPacket().parse(new ByteBufferReader(w.bb), connection);
        }

        void receive(PacketType type, ByteBuffer b) throws Exception {
            ByteBufferReader r = new ByteBufferReader(b);
            switch (type) {
                case AnimalDeath -> {
                    sent.add("AnimalDeath");
                    DeadAnimalPacket packet = new DeadAnimalPacket();
                    packet.parse(r, null);
                    Class<?> owner = DeadAnimalPacket.class.getSuperclass();
                    short animal = ((zombie.network.fields.character.CharacterID) get(owner, packet, "characterId")).getID();
                    int key = (int) ((zombie.network.fields.Position) get(owner, packet, "position")).getX();
                    // 沒有那隻動物就整包丟掉；有的話，格子的數目等於伺服器給的序號才變成屍體
                    if (animal != dying) {
                        expect("原版那一包帶著真的動物編號；實際=" + animal + " 應為 " + dying, false);
                    }
                    if (animals.contains(animal) && loaded.contains(key) && (short) get(owner, packet, "index") == corpses.get(key).size()) {
                        animals.remove(animal);
                        put(key, (int) ((ObjectID) get(owner, packet, "objectId")).getObjectID());
                    }
                }
                case AnimalUpdateReliable -> {
                    List<Short> gone = new ArrayList<>();
                    for (int n = r.getInt(); n > 0; n--) {
                        gone.add(r.getShort());
                    }
                    if (r.getInt() != 0 || r.getInt() != 0) {
                        throw new IllegalStateException("只該有刪除清單");
                    }
                    gone.forEach(animals::remove);
                    sent.add("delete" + gone);
                }
                case RemoveCorpseFromMap -> {
                    int id = objectId(b);
                    if (r.getShort() != -1) {   // 帶了編號，原版會把這一包掛到同號的活動物身上，等牠死了才刪
                        throw new IllegalStateException("移除那一包不該帶動物編號");
                    }
                    Corpse gone = index.remove(id);
                    corpses.values().forEach(on -> on.remove(gone));
                    sent.add("remove " + id);
                }
                case AddCorpseToMap -> {
                    int id = objectId(b);
                    if (r.getShort() != -1) {   // 帶了編號，同號的殭屍會被當成剛死、不出現
                        throw new IllegalStateException("屍體不該帶動物編號");
                    }
                    int key = r.getInt();
                    if (r.getInt() != 3 || r.getByte() != 0 || b.remaining() < 100) {
                        throw new IllegalStateException("座標或屍體內容不對，剩 " + b.remaining());
                    }
                    put(key, id);   // 原版不去重，多送就多一具
                    added++;
                    sent.add("add " + id);
                }
                case ChunkObjectStateResponse -> { }
                default -> throw new IllegalStateException("不該有 " + type);
            }
        }

        private static int objectId(ByteBuffer b) {
            ObjectID id = ObjectIDManager.createObjectID(ObjectIDType.DeadBody);
            id.load(b);
            return (int) id.getObjectID();
        }
    }

    /** 玩家端的一具屍體（比的是同一個物件）。 */
    private static final class Corpse {
        final int id;

        Corpse(int id) {
            this.id = id;
        }
    }

    private static Connection connection(Player player, int x) throws Exception {
        Connection c = alloc(Connection.class);
        c.player = player;
        c.buffer = ByteBuffer.allocate(65_536);
        c.writer = new ByteBufferWriter(c.buffer);
        c.connectArea = new Vector3[4];
        c.releventPos = new Vector3[4];
        c.releventPos[0] = new Vector3(x, 3.0F, 0.0F);
        c.setChunkGridWidth(13);
        c.setRelevantRange((byte) 8);
        set(UdpConnection.class, c, "chunkObjectStateRequests", new TShortArrayList());
        HashMap<PacketType, INetworkPacket> packets = new HashMap<>();
        packets.put(PacketType.AnimalDeath, new DeadAnimalPacket());
        set(PacketsCache.class, c, "packets", packets);
        PlayerDownloadServer pds = alloc(PlayerDownloadServer.class);
        set(PlayerDownloadServer.class, pds, "ccrWaiting", new ArrayList<>());
        c.setPlayerDownloadServer(pds);
        c.inGame(true);
        GameServer.udpEngine.connections.add(c);
        return c;
    }

    /** 只替換 RakNet 送出端的真連線：封包內容仍由原版寫出。 */
    private static final class Connection extends UdpConnection {
        Player player;
        ByteBuffer buffer;
        ByteBufferWriter writer;
        /** 第幾包壞：Error 在取緩衝區時、BufferOverflowException 在寫的時候、IllegalStateException 在 endPacket 解鎖之前。 */
        Throwable fail;
        int countdown;
        int open;

        /** 永不執行：實例一律以 Unsafe 配置。 */
        private Connection() {
            super(null, 0L, 0);
        }

        void inGame(boolean value) throws Exception {
            set(UdpConnection.class, this, "fullyConnected", value);
        }

        void breakAt(Throwable fail, int nth) {
            if (on) {
                this.fail = fail;
                countdown = nth;
                broken++;
            }
        }

        @Override
        public ByteBufferWriter startPacket() {
            boolean now = fail != null && --countdown == 0;
            if (now && fail instanceof Error e) {
                fail = null;
                throw e;
            }
            if (++open != 1) {
                throw new IllegalStateException("上一包還沒送出或取消");
            }
            writer.clear();
            if (now && fail instanceof java.nio.BufferOverflowException) {
                fail = null;
                return new ByteBufferWriter(ByteBuffer.allocate(4));   // 寫到一半就滿
            }
            return writer;
        }

        @Override
        public void cancelPacket() {
            open--;
        }

        @Override
        public void endPacket(int priority, int reliability, byte ordering) {
            if (countdown == 0 && fail instanceof IllegalStateException e) {
                fail = null;
                throw e;
            }
            open--;
            buffer.flip();
            buffer.get();
            PacketType type = null;
            short id = buffer.getShort();
            for (PacketType t : PacketType.values()) {
                if (t.getId() == id) {
                    type = t;
                }
            }
            if (type != PacketType.ChunkObjectStateResponse && (priority != 0 || reliability != 3 || ordering != 0)) {
                throw new IllegalStateException(type + " 要和 AnimalDeath 走同一個保序頻道，實際 " + priority + "/" + reliability + "/" + ordering);
            }
            try {
                player.receive(type, buffer);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }

    // ---- 共用 ----

    private static void done(Player... leaving) {
        for (Player p : leaving) {
            GameServer.udpEngine.connections.remove(p.connection);
            players.remove(p);
        }
        loadedOnServer.clear();
    }

    private static void setUp(Path cache) throws Exception {
        File media = cache.toFile();
        ZomboidFileSystem.instance.base.set(media);
        ((ZomboidFileSystem.PZFolder) get(ZomboidFileSystem.class, ZomboidFileSystem.instance, "workdir")).set(media);
        LuaManager.loaded.add(ZomboidFileSystem.instance.getMediaFile("lua/shared/defines.lua").getAbsolutePath().replace("\\", "/"));
        LuaManager.platform = J2SEPlatform.getInstance();
        IsoWorld.instance.currentCell = alloc(IsoCell.class);
        ServerMap.instance = alloc(TestServerMap.class);
        UdpEngine engine = alloc(UdpEngine.class);
        set(UdpEngine.class, engine, "connections", new ArrayList<UdpConnection>());
        GameServer.udpEngine = engine;
    }

    private static int id(IsoDeadBody body) {
        return (int) body.getObjectID().getObjectID();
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
    private static <T> T alloc(Class<T> type) {
        try {
            Field theUnsafe = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            theUnsafe.setAccessible(true);
            return (T) ((sun.misc.Unsafe) theUnsafe.get(null)).allocateInstance(type);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void expect(String what, boolean ok) {
        OUT.println((ok ? "acr pass  " : "acr FAIL  ") + what);
        if (!ok) {
            failed++;
        }
    }
}
