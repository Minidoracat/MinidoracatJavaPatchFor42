package zombie.network.packets;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import se.krka.kahlua.j2se.KahluaTableImpl;
import se.krka.kahlua.vm.KahluaTable;
import se.krka.kahlua.vm.KahluaTableIterator;
import se.krka.kahlua.vm.KahluaThread;
import se.krka.kahlua.vm.LuaClosure;
import zombie.Lua.Event;
import zombie.Lua.LuaEventManager;
import zombie.Lua.LuaManager;
import zombie.characters.Capability;
import zombie.characters.IsoPlayer;
import zombie.characters.Role;
import zombie.characters.animals.IsoAnimal;
import zombie.core.network.ByteBufferReader;
import zombie.core.raknet.UdpConnection;
import zombie.core.raknet.UdpEngine;
import zombie.debug.DebugLog;
import zombie.debug.DebugType;
import zombie.debug.LogSeverity;
import zombie.inventory.ItemContainer;
import zombie.iso.IsoCell;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoMovingObject;
import zombie.iso.IsoObject;
import zombie.iso.IsoWorld;
import zombie.network.GameClient;
import zombie.network.GameServer;
import zombie.network.IConnection;
import zombie.network.PacketTypes;
import zombie.network.ServerMap;
import zombie.network.fields.ContainerID;
import zombie.network.fields.MovingObject;
import zombie.network.packets.service.ReceiveContainerModDataPacket;
import zombie.network.packets.service.ReceiveModDataPacket;
import zombie.popman.animal.AnimalInstanceManager;

/**
 * W113 物件 modData 守門行為測試。
 *
 * <p>三個封包一律序列化真實 {@link ByteBuffer} 後呼叫真的 {@code parse}（第 14 案單獨測無 {@code begin} 直接呼叫
 * {@code load}）；{@code vanilla} 模式不直接參照 helper 類別，避免載入失敗。
 */
public final class ObjectModDataGuardTest {

    private static final String TAG = "[MinidoracatJavaPatch][ObjectModDataGuard]";
    private static final String GUARD = "zombie.network.packets.MdcObjectModDataGuard";
    private static final String TRUNCATED_EXCEPTION = "java.nio.BufferUnderflowException";
    private static final int WORLD_VERSION = 251;
    /** DebugLog 初始化會替換 System.out；保留原始 stdout 輸出最終結果行。 */
    private static final PrintStream OUT = System.out;

    private static StubServerMap serverMap;
    private static IsoPlayer selfPlayer;
    private static IsoPlayer otherPlayer;
    private static IsoAnimal animal;
    private static UdpConnection userConn;
    private static UdpConnection adminConn;
    private static boolean oom;

    public static void main(String[] args) throws Exception {
        zombie.core.random.RandStandard.INSTANCE.init();
        String mode = args.length > 0 ? args[0] : "enforce";

        selfCheck(mode);
        setupWorld();

        if ("logthrow".equals(mode)) {
            runLogThrow();
            OUT.println("ObjectModDataGuardTest " + mode + " OK");
            return;
        }

        ByteArrayOutputStream log = captureLog();
        switch (mode) {
            case "enforce" -> runEnforce(log);
            case "observe" -> runObserve(log);
            case "off" -> runOff(log);
            case "vanilla" -> runVanilla();
            case "extra" -> runExtra(log);
            default -> throw new AssertionError("未知模式: " + mode);
        }

        OUT.println("ObjectModDataGuardTest " + mode + " OK");
    }

    private static void selfCheck(String mode) throws Exception {
        String packetFrom = ObjectModDataPacket.class.getProtectionDomain().getCodeSource().getLocation().getPath();
        if ("vanilla".equals(mode)) {
            boolean absent;
            try {
                Class.forName(GUARD);
                absent = false;
            } catch (ClassNotFoundException e) {
                absent = true;
            }
            check("vanilla 自驗: helper 類別應不存在且封包來自 jar (" + packetFrom + ")", absent && packetFrom.endsWith(".jar"));
            return;
        }
        check("dist 自驗: 封包應來自 dist 而非 jar (" + packetFrom + ")", !packetFrom.endsWith(".jar"));
        int actualMode = guardMode();
        int wantMode = switch (mode) {
            case "off" -> 0;
            case "observe" -> 1;
            case "enforce", "extra", "logthrow" -> 2;
            default -> throw new AssertionError("未知模式: " + mode);
        };
        checkEquals("模式旗標自驗 (" + mode + ")", wantMode, actualMode);
    }

    private static void setupWorld() throws Exception {
        GameServer.server = true;
        GameClient.client = false;

        serverMap = alloc(StubServerMap.class);
        serverMap.squares = new HashMap<>();
        ServerMap.instance = serverMap;
        IsoWorld.instance.currentCell = alloc(IsoCell.class);

        selfPlayer = player((short) 10, "p1", 100.0F, 100.0F, 0.0F);
        otherPlayer = player((short) 11, "p2", 100.0F, 100.0F, 0.0F);
        GameServer.IDToPlayerMap.put((short) 10, selfPlayer);
        GameServer.IDToPlayerMap.put((short) 11, otherPlayer);

        animal = animal((short) 20, 100.0F, 100.0F, 0.0F);
        AnimalInstanceManager.getInstance().getAnimals().put((short) 20, animal);

        userConn = conn(selfPlayer);
        adminConn = adminConn(selfPlayer);
    }

    // ---- enforce：現有 15 案＋B1–B14 新增與加嚴案例（B1 放最後驗證三桶額度精確值） ----

    private static void runEnforce(ByteArrayOutputStream log) throws Exception {
        // 案 1：非玩家目標完整增/改/刪混合保護（兼驗 B14 世界物件格子定址）
        long[] c0 = counts();
        int l0 = eventRows(log).size();
        IsoGridSquare sq1 = square(100, 100, 0, table());
        IsoObject obj1 = worldObject(sq1, case1ServerTable());
        sendObjectModData(MovingObject.OBJECT_TYPE_ISO_OBJECT, (short) 0, 100, 100, (byte) 0, true, case1ClientTable(), userConn, 0);
        KahluaTable t1 = obj1.getModData();
        checkEquals("案1 builderUid", "U1", t1.rawget("builderUid"));
        checkEquals("案1 builderOn", Boolean.TRUE, t1.rawget("builderOn"));
        checkEquals("案1 note", "b", t1.rawget("note"));
        checkEquals("案1 builderNew", null, t1.rawget("builderNew"));
        checkEquals("案1 KnoxPassHp", null, t1.rawget("KnoxPassHp"));
        KahluaTable md1 = (KahluaTable) t1.rawget("movableData");
        check("案1 movableData 應存在", md1 != null);
        checkEquals("案1 movableData.other", 2.0, md1.rawget("other"));
        checkEquals("案1 movableData.builderEntry", "E1", md1.rawget("builderEntry"));
        checkEquals("案1 movableData.builderExtra", null, md1.rawget("builderExtra"));
        List<String> rows1 = newEventRows(log, l0);
        checkEquals("案1 log 行數", 1, rows1.size());
        String row1 = rows1.get(0);
        check("案1 log 欄位不足: " + row1,
                row1.contains("pkt=ObjectModDataPacket")
                        && row1.contains("target=IsoObject@100,100,0")
                        && row1.contains("action=restored")
                        && row1.contains("set:builderUid")
                        && row1.contains("del:builderOn")
                        && row1.contains("add:builderNew"));
        assertCountDelta("案1 計數", c0, counts(), 3, 2, 1, 0, 0, 0, 0);

        // 案 2：保留鍵內容相同（5.0、巢狀表相同）、只改一般鍵 → 原表物件放回、無 log、計數不變
        c0 = counts();
        l0 = eventRows(log).size();
        IsoGridSquare sq2 = square(101, 100, 0, table());
        KahluaTable origNested2 = table("k", "v", "n", 2.0);
        IsoObject obj2 = worldObject(sq2, table(
                "builderNum", 5.0,
                "builderNested", origNested2,
                "movableData", table("builderEntry", "E1", "other", 1.0),
                "note", "a"));
        sendObjectModData(MovingObject.OBJECT_TYPE_ISO_OBJECT, (short) 0, 101, 100, (byte) 0, true, table(
                "builderNum", 5.0,
                "builderNested", table("k", "v", "n", 2.0),
                "movableData", table("builderEntry", "E1", "other", 9.0),
                "note", "b"), userConn, 0);
        KahluaTable t2 = obj2.getModData();
        checkEquals("案2 note", "b", t2.rawget("note"));
        checkEquals("案2 builderNum", 5.0, t2.rawget("builderNum"));
        check("案2 builderNested 應為同一表物件參照", t2.rawget("builderNested") == origNested2);
        checkEquals("案2 movableData.other", 9.0, ((KahluaTable) t2.rawget("movableData")).rawget("other"));
        checkEquals("案2 movableData.builderEntry", "E1", ((KahluaTable) t2.rawget("movableData")).rawget("builderEntry"));
        checkEquals("案2 無新增 log", 0, newEventRows(log, l0).size());
        assertCountDelta("案2 計數", c0, counts(), 0, 0, 0, 0, 0, 0, 0);

        // 案 3a（B9a）：封包沒有 movableData → 保留原本同一張父表參照、兄弟鍵也留下、op=del
        resetLogWindows();
        c0 = counts();
        l0 = eventRows(log).size();
        KahluaTable origMovableA = table("builderEntry", "E1", "other", 1.0);
        IsoGridSquare sq3 = square(102, 100, 0, table());
        IsoObject obj3 = worldObject(sq3, table("movableData", origMovableA, "note", "a"));
        sendObjectModData(MovingObject.OBJECT_TYPE_ISO_OBJECT, (short) 0, 102, 100, (byte) 0, true, table("note", "x"), userConn, 0);
        check("案3a movableData 應為同一表物件參照", obj3.getModData().rawget("movableData") == origMovableA);
        checkEquals("案3a builderEntry", "E1", origMovableA.rawget("builderEntry"));
        checkEquals("案3a other 兄弟鍵應留下", 1.0, origMovableA.rawget("other"));
        checkEquals("案3a note", "x", obj3.getModData().rawget("note"));
        List<String> rows3a = newEventRows(log, l0);
        checkEquals("案3a log 行數", 1, rows3a.size());
        check("案3a log 應含 del:movableData.*: " + rows3a.get(0),
                rows3a.get(0).contains("del:movableData.*") && rows3a.get(0).contains("action=restored"));
        assertCountDelta("案3a 計數", c0, counts(), 0, 0, 1, 0, 0, 0, 0);

        // 案 3b（B9b）：封包 movableData 是字串 → 仍留原本同一張父表參照、op=set、算一般額度（非 DEL_ONLY 桶）
        c0 = counts();
        l0 = eventRows(log).size();
        KahluaTable origMovableB = table("builderEntry", "E1", "other", 1.0);
        setObjectTable(obj3, table("movableData", origMovableB, "note", "a"));
        sendObjectModData(MovingObject.OBJECT_TYPE_ISO_OBJECT, (short) 0, 102, 100, (byte) 0, true,
                table("movableData", "str", "note", "y"), userConn, 0);
        check("案3b movableData 應為同一表物件參照", obj3.getModData().rawget("movableData") == origMovableB);
        checkEquals("案3b builderEntry", "E1", origMovableB.rawget("builderEntry"));
        checkEquals("案3b other 兄弟鍵應留下", 1.0, origMovableB.rawget("other"));
        checkEquals("案3b note", "y", obj3.getModData().rawget("note"));
        List<String> rows3b = newEventRows(log, l0);
        checkEquals("案3b log 行數", 1, rows3b.size());
        check("案3b log 應含 set:movableData.*: " + rows3b.get(0),
                rows3b.get(0).contains("set:movableData.*(table>str)") && rows3b.get(0).contains("action=restored"));
        assertCountDelta("案3b 計數", c0, counts(), 0, 1, 0, 0, 0, 0, 0);

        // B9b 額度歸屬：DEL_ONLY 上限為 3；重置後連送 4 包父表換字串應全數出現在 log（證明走一般額度桶）
        resetLogWindows();
        c0 = counts();
        l0 = eventRows(log).size();
        for (int i = 0; i < 4; i++) {
            setObjectTable(obj3, table("movableData", table("builderEntry", "E1", "other", 1.0), "note", "a"));
            sendObjectModData(MovingObject.OBJECT_TYPE_ISO_OBJECT, (short) 0, 102, 100, (byte) 0, true,
                    table("movableData", "str", "note", "y"), userConn, 0);
        }
        checkEquals("B9b 一般額度連 4 包 log 行數", 4, newEventRows(log, l0).size());
        assertCountDelta("B9b 一般額度連 4 包計數", c0, counts(), 0, 4, 0, 0, 0, 0, 0);

        // 案 4：無保留子鍵的 movableData 在封包缺席時照封包消失、無 log
        c0 = counts();
        l0 = eventRows(log).size();
        IsoGridSquare sq4 = square(103, 100, 0, table());
        IsoObject obj4 = worldObject(sq4, table("movableData", table("other", 1.0), "note", "a"));
        sendObjectModData(MovingObject.OBJECT_TYPE_ISO_OBJECT, (short) 0, 103, 100, (byte) 0, true, table("note", "z"), userConn, 0);
        checkEquals("案4 movableData", null, obj4.getModData().rawget("movableData"));
        checkEquals("案4 note", "z", obj4.getModData().rawget("note"));
        checkEquals("案4 無新增 log", 0, newEventRows(log, l0).size());
        assertCountDelta("案4 計數", c0, counts(), 0, 0, 0, 0, 0, 0, 0);

        // 案 5：hasData=false 走 wipe 路徑
        resetLogWindows();
        c0 = counts();
        l0 = eventRows(log).size();
        IsoGridSquare sq5 = square(104, 100, 0, table());
        IsoObject obj5 = worldObject(sq5, table("builderUid", "U1", "note", "a"));
        sendObjectModData(MovingObject.OBJECT_TYPE_ISO_OBJECT, (short) 0, 104, 100, (byte) 0, false, null, userConn, 0);
        checkEquals("案5 builderUid", "U1", obj5.getModData().rawget("builderUid"));
        checkEquals("案5 note", null, obj5.getModData().rawget("note"));
        List<String> rows5 = newEventRows(log, l0);
        checkEquals("案5 log 行數", 1, rows5.size());
        check("案5 log 應含 del:builderUid: " + rows5.get(0), rows5.get(0).contains("del:builderUid"));
        assertCountDelta("案5 計數", c0, counts(), 0, 0, 1, 0, 0, 0, 0);

        // 案 6（B4）：截斷封包例外原樣外拋、型別與原版一致且保留鍵補回
        IsoGridSquare sq6 = square(105, 100, 0, table());
        IsoObject obj6 = worldObject(sq6, table("builderUid", "U1", "note", "a"));
        RuntimeException thrown = null;
        try {
            sendObjectModData(MovingObject.OBJECT_TYPE_ISO_OBJECT, (short) 0, 105, 100, (byte) 0, true,
                    table("builderUid", "HACK", "note", "b"), userConn, 6);
        } catch (RuntimeException e) {
            thrown = e;
        }
        check("案6 應外拋 RuntimeException (實際=" + thrown + ")", thrown != null);
        checkEquals("案6 例外類別", TRUNCATED_EXCEPTION, thrown.getClass().getName());
        checkEquals("案6 builderUid 補回", "U1", obj6.getModData().rawget("builderUid"));

        // 案 7：目標是別人的玩家 → 整包不套用、foreign +1、action=refused
        resetLogWindows();
        c0 = counts();
        l0 = eventRows(log).size();
        setObjectTable(otherPlayer, table("builderUid", "U1", "note", "orig"));
        sendObjectModData(MovingObject.OBJECT_TYPE_PLAYER, (short) 11, 0, 0, (byte) 0, true,
                table("builderUid", "HACK", "note", "changed"), userConn, 0);
        checkEquals("案7 otherPlayer builderUid", "U1", otherPlayer.getModData().rawget("builderUid"));
        checkEquals("案7 otherPlayer note", "orig", otherPlayer.getModData().rawget("note"));
        List<String> rows7 = newEventRows(log, l0);
        checkEquals("案7 log 行數", 1, rows7.size());
        check("案7 log 欄位不足: " + rows7.get(0),
                rows7.get(0).contains("foreign") && rows7.get(0).contains("action=refused"));
        assertCountDelta("案7 計數", c0, counts(), 0, 0, 0, 1, 0, 0, 0);

        // 案 8：自己的玩家 → 一般鍵照封包、保留鍵守住、foreign 不變
        c0 = counts();
        setObjectTable(selfPlayer, table("builderUid", "U1", "note", "orig"));
        sendObjectModData(MovingObject.OBJECT_TYPE_PLAYER, (short) 10, 0, 0, (byte) 0, true,
                table("builderUid", "HACK", "note", "changed"), userConn, 0);
        checkEquals("案8 selfPlayer builderUid", "U1", selfPlayer.getModData().rawget("builderUid"));
        checkEquals("案8 selfPlayer note", "changed", selfPlayer.getModData().rawget("note"));
        assertCountDelta("案8 計數", c0, counts(), 0, 1, 0, 0, 0, 0, 0);

        // 案 9：IsoAnimal 繼承 IsoPlayer，不應被當成別人的玩家
        c0 = counts();
        setObjectTable(animal, table("builderUid", "U1", "note", "orig"));
        sendObjectModData(MovingObject.OBJECT_TYPE_ANIMAL, (short) 20, 0, 0, (byte) 0, true,
                table("builderUid", "HACK", "note", "changed"), userConn, 0);
        checkEquals("案9 animal builderUid", "U1", animal.getModData().rawget("builderUid"));
        checkEquals("案9 animal note", "changed", animal.getModData().rawget("note"));
        assertCountDelta("案9 計數", c0, counts(), 0, 1, 0, 0, 0, 0, 0);

        // 案 10：管理員豁免（Capability.UseDebugContextMenu）
        c0 = counts();
        l0 = eventRows(log).size();
        IsoGridSquare sq10 = square(106, 100, 0, table());
        IsoObject obj10 = worldObject(sq10, table("builderUid", "U1", "note", "orig"));
        sendObjectModData(MovingObject.OBJECT_TYPE_ISO_OBJECT, (short) 0, 106, 100, (byte) 0, true,
                table("builderUid", "ADMIN", "note", "changed"), adminConn, 0);
        checkEquals("案10 builderUid", "ADMIN", obj10.getModData().rawget("builderUid"));
        checkEquals("案10 note", "changed", obj10.getModData().rawget("note"));
        assertCountDelta("案10 計數", c0, counts(), 0, 0, 0, 0, 1, 0, 0);
        for (String r : newEventRows(log, l0)) {
            check("案10 不應記 restored/logged: " + r, !r.contains("action=restored") && !r.contains("action=logged"));
        }

        // 案 11：ReceiveModDataPacket 伺服器分支與座標格式
        resetLogWindows();
        l0 = eventRows(log).size();
        IsoGridSquare sq11 = square(123, 456, 2, table("builderUid", "U1", "note", "a"));
        sendReceiveModData(123, 456, (byte) 2, table("builderUid", "HACK", "note", "b"), userConn);
        checkEquals("案11 sq builderUid", "U1", sq11.getModData().rawget("builderUid"));
        checkEquals("案11 sq note", "b", sq11.getModData().rawget("note"));
        List<String> rows11 = newEventRows(log, l0);
        checkEquals("案11 log 行數", 1, rows11.size());
        check("案11 log 欄位不足: " + rows11.get(0),
                rows11.get(0).contains("pkt=ReceiveModDataPacket")
                        && rows11.get(0).contains("target=IsoGridSquare@123,456,2")
                        && rows11.get(0).contains("action=restored"));

        // 案 12：ReceiveContainerModDataPacket
        l0 = eventRows(log).size();
        IsoGridSquare sq12 = square(210, 320, 0, table());
        IsoObject parent12 = worldObject(sq12, table("builderUid", "U1", "note", "a"));
        ItemContainer container12 = alloc(ItemContainer.class);
        container12.parent = parent12;
        parent12.container = container12;
        sendReceiveContainerModData(210, 320, (byte) 0, (short) 0, (short) 0, table("builderUid", "HACK", "note", "b"), userConn);
        checkEquals("案12 parent builderUid", "U1", parent12.getModData().rawget("builderUid"));
        checkEquals("案12 parent note", "b", parent12.getModData().rawget("note"));
        List<String> rows12 = newEventRows(log, l0);
        checkEquals("案12 log 行數", 1, rows12.size());
        check("案12 log 欄位不足: " + rows12.get(0),
                rows12.get(0).contains("pkt=ReceiveContainerModDataPacket") && rows12.get(0).contains("action=restored"));

        // 案 14：未經 begin 直接呼叫 MdcObjectModDataGuard.load
        KahluaTable direct = table("builderUid", "U1", "note", "a");
        ByteBuffer directBuf = saveTable(table("builderUid", "HACK", "note", "b"));
        guardLoad(direct, directBuf, WORLD_VERSION);
        checkEquals("案14 direct builderUid", "U1", direct.rawget("builderUid"));
        checkEquals("案14 direct note", "b", direct.rawget("note"));

        // 案 15：GameClient.client=true 時不介入，測後還原旗標
        c0 = counts();
        l0 = eventRows(log).size();
        setObjectTable(animal, table("builderUid", "U1", "note", "a"));
        try {
            GameClient.client = true;
            GameServer.server = false;
            sendObjectModData(MovingObject.OBJECT_TYPE_ANIMAL, (short) 20, 0, 0, (byte) 0, true,
                    table("builderUid", "CLIENT", "note", "b"), userConn, 0);
        } finally {
            GameClient.client = false;
            GameServer.server = true;
        }
        checkEquals("案15 client builderUid", "CLIENT", animal.getModData().rawget("builderUid"));
        checkEquals("案15 client note", "b", animal.getModData().rawget("note"));
        checkEquals("案15 無新增 log", 0, newEventRows(log, l0).size());
        assertCountDelta("案15 計數", c0, counts(), 0, 0, 0, 0, 0, 0, 0);

        // B2：快照失敗（第 1 次 iterator() 丟例外）→ 不套用、表不變、停在表資料之前、action=dropped
        resetLogWindows();
        c0 = counts();
        l0 = eventRows(log).size();
        FailOnIteratorTable fail1 = new FailOnIteratorTable(table("builderUid", "U1", "note", "a"), 1);
        IsoGridSquare sqB2 = square(108, 100, 0, table());
        worldObject(sqB2, fail1);
        int[] b2Pos = new int[2];
        parseObjectModData(alloc(ObjectModDataPacket.class), MovingObject.OBJECT_TYPE_ISO_OBJECT, (short) 0, 108, 100, (byte) 0,
                true, table("builderUid", "HACK", "note", "b"), userConn, 0, b2Pos);
        checkEquals("B2 builderUid 不變", "U1", fail1.rawget("builderUid"));
        checkEquals("B2 note 不變", "a", fail1.rawget("note"));
        checkEquals("B2 size 不變", 2, fail1.size());
        checkEquals("B2 reader 停在表資料之前", b2Pos[0], b2Pos[1]);
        List<String> rowsB2 = newEventRows(log, l0);
        checkEquals("B2 log 行數", 1, rowsB2.size());
        check("B2 log 應含 action=dropped: " + rowsB2.get(0), rowsB2.get(0).contains("action=dropped"));
        assertCountDelta("B2 計數", c0, counts(), 0, 0, 0, 0, 0, 0, 1);

        // B3：比對失敗（第 2 次 iterator() 才丟）→ 整張表還原含一般鍵、action=dropped
        resetLogWindows();
        c0 = counts();
        l0 = eventRows(log).size();
        FailOnIteratorTable fail2 = new FailOnIteratorTable(table("builderUid", "U1", "note", "a"), 2);
        IsoGridSquare sqB3 = square(109, 100, 0, table());
        worldObject(sqB3, fail2);
        sendObjectModData(MovingObject.OBJECT_TYPE_ISO_OBJECT, (short) 0, 109, 100, (byte) 0, true,
                table("builderUid", "HACK", "note", "b", "extra", "c"), userConn, 0);
        checkEquals("B3 builderUid 還原", "U1", fail2.rawget("builderUid"));
        checkEquals("B3 note 還原", "a", fail2.rawget("note"));
        checkEquals("B3 extra 清除", null, fail2.rawget("extra"));
        checkEquals("B3 size 還原", 2, fail2.size());
        List<String> rowsB3 = newEventRows(log, l0);
        checkEquals("B3 log 行數", 1, rowsB3.size());
        check("B3 log 應含 action=dropped: " + rowsB3.get(0), rowsB3.get(0).contains("action=dropped"));
        assertCountDelta("B3 計數", c0, counts(), 0, 0, 0, 0, 0, 0, 1);

        // B5：Role 不是管理員也不是 null（有其他 capability 但無 UseDebugContextMenu）→ 照樣守門、exempt 不變
        resetLogWindows();
        c0 = counts();
        l0 = eventRows(log).size();
        UdpConnection modConn = conn(selfPlayer);
        Role modRole = new Role("mod");
        modRole.addCapability(Capability.SeePlayersConnected);
        modConn.setRole(modRole);
        IsoGridSquare sqB5 = square(110, 100, 0, table());
        IsoObject objB5 = worldObject(sqB5, table("builderUid", "U1", "note", "a"));
        sendObjectModData(MovingObject.OBJECT_TYPE_ISO_OBJECT, (short) 0, 110, 100, (byte) 0, true,
                table("builderUid", "HACK", "note", "b"), modConn, 0);
        checkEquals("B5 builderUid 守住", "U1", objB5.getModData().rawget("builderUid"));
        checkEquals("B5 note 照封包", "b", objB5.getModData().rawget("note"));
        List<String> rowsB5 = newEventRows(log, l0);
        checkEquals("B5 log 行數", 1, rowsB5.size());
        check("B5 log 應含 action=restored: " + rowsB5.get(0), rowsB5.get(0).contains("action=restored"));
        assertCountDelta("B5 計數", c0, counts(), 0, 1, 0, 0, 0, 0, 0);

        // B6：別人的玩家＋hasData=false（清空路徑）→ 表完全不變、action=refused
        resetLogWindows();
        c0 = counts();
        l0 = eventRows(log).size();
        setObjectTable(otherPlayer, table("builderUid", "U1", "note", "orig"));
        sendObjectModData(MovingObject.OBJECT_TYPE_PLAYER, (short) 11, 0, 0, (byte) 0, false, null, userConn, 0);
        checkEquals("B6 builderUid 不變", "U1", otherPlayer.getModData().rawget("builderUid"));
        checkEquals("B6 note 不變", "orig", otherPlayer.getModData().rawget("note"));
        List<String> rowsB6 = newEventRows(log, l0);
        checkEquals("B6 log 行數", 1, rowsB6.size());
        check("B6 log 欄位不足: " + rowsB6.get(0),
                rowsB6.get(0).contains("foreign") && rowsB6.get(0).contains("action=refused"));
        assertCountDelta("B6 計數", c0, counts(), 0, 0, 0, 1, 0, 0, 0);

        // B7：metatable 共用父表 → 共用表與裡面的父表都沒被改，A 自己的表不留保留子鍵
        resetLogWindows();
        c0 = counts();
        l0 = eventRows(log).size();
        KahluaTable sharedMovable = table("builderEntry", "E1");
        KahluaTable sharedS = table("movableData", sharedMovable);
        KahluaTable tableA = table("note", "a");
        tableA.setMetatable(sharedS);
        IsoGridSquare sqB7 = square(111, 100, 0, table());
        IsoObject objB7 = worldObject(sqB7, tableA);
        sendObjectModData(MovingObject.OBJECT_TYPE_ISO_OBJECT, (short) 0, 111, 100, (byte) 0, true,
                table("movableData", table("builderEntry", "X", "other", 2.0), "note", "b"), userConn, 0);
        check("B7 共用表 S 的 movableData 參照不變", sharedS.rawget("movableData") == sharedMovable);
        checkEquals("B7 共用表內 builderEntry 不變", "E1", sharedMovable.rawget("builderEntry"));
        checkEquals("B7 共用表大小不變", 1, sharedMovable.size());
        KahluaTable ownMdB7 = (KahluaTable) ((KahluaTableImpl) objB7.getModData()).delegate.get("movableData");
        check("B7 A 應有自己的 movableData 且非共用表", ownMdB7 != null && ownMdB7 != sharedMovable);
        checkEquals("B7 A 自己的 movableData.builderEntry 應拿掉", null, ownMdB7.rawget("builderEntry"));
        checkEquals("B7 A 自己的 movableData.other", 2.0, ownMdB7.rawget("other"));
        checkEquals("B7 A note", "b", objB7.getModData().rawget("note"));
        List<String> rowsB7 = newEventRows(log, l0);
        checkEquals("B7 log 行數", 1, rowsB7.size());
        check("B7 log 應含 add:movableData.builderEntry: " + rowsB7.get(0),
                rowsB7.get(0).contains("add:movableData.builderEntry") && rowsB7.get(0).contains("action=restored"));
        assertCountDelta("B7 計數", c0, counts(), 1, 0, 0, 0, 0, 0, 0);

        // B8：內容相同放回原表物件（巢狀規則下的表值也放回伺服器原本物件、無 log、計數不變）
        c0 = counts();
        l0 = eventRows(log).size();
        KahluaTable origOverlays = table("k", "v", "sub", table("n", 1.0));
        IsoGridSquare sqB8 = square(112, 100, 0, table());
        IsoObject objB8 = worldObject(sqB8, table(
                "modData", table("builderOverlays", origOverlays, "other", 1.0),
                "note", "a"));
        sendObjectModData(MovingObject.OBJECT_TYPE_ISO_OBJECT, (short) 0, 112, 100, (byte) 0, true, table(
                "modData", table("builderOverlays", table("k", "v", "sub", table("n", 1.0)), "other", 2.0),
                "note", "b"), userConn, 0);
        KahluaTable mdB8 = (KahluaTable) objB8.getModData().rawget("modData");
        check("B8 builderOverlays 應放回原本的表物件", mdB8.rawget("builderOverlays") == origOverlays);
        checkEquals("B8 modData.other", 2.0, mdB8.rawget("other"));
        checkEquals("B8 note", "b", objB8.getModData().rawget("note"));
        checkEquals("B8 無新增 log", 0, newEventRows(log, l0).size());
        assertCountDelta("B8 計數", c0, counts(), 0, 0, 0, 0, 0, 0, 0);

        // B10：巢狀超過 16 層的相同表不比內容、直接放回原物件、無 log、set 不變
        c0 = counts();
        l0 = eventRows(log).size();
        KahluaTable origDeep20 = deepTable(20, "v");
        IsoGridSquare sqB10 = square(113, 100, 0, table());
        IsoObject objB10 = worldObject(sqB10, table("builderDeep", origDeep20, "note", "a"));
        sendObjectModData(MovingObject.OBJECT_TYPE_ISO_OBJECT, (short) 0, 113, 100, (byte) 0, true,
                table("builderDeep", deepTable(20, "v"), "note", "b"), userConn, 0);
        check("B10 超過 16 層應放回原本的表物件", objB10.getModData().rawget("builderDeep") == origDeep20);
        checkEquals("B10 note", "b", objB10.getModData().rawget("note"));
        checkEquals("B10 無新增 log", 0, newEventRows(log, l0).size());
        assertCountDelta("B10 計數", c0, counts(), 0, 0, 0, 0, 0, 0, 0);

        // B11：整包不套用後走手術後的 processServer 不轉發、不發事件；restored 正常轉發與觸發事件
        resetLogWindows();
        setObjectTable(otherPlayer, table("builderUid", "U1", "note", "orig"));
        ProbeObjectModDataPacket refusedObjPkt = new ProbeObjectModDataPacket();
        parseObjectModData(refusedObjPkt, MovingObject.OBJECT_TYPE_PLAYER, (short) 11, 0, 0, (byte) 0, true,
                table("builderUid", "HACK", "note", "changed"), userConn, 0, null);
        refusedObjPkt.processServer(PacketTypes.PacketType.ObjectModData, userConn);
        checkEquals("B11 refused ObjectModDataPacket 不應轉發", 0, refusedObjPkt.relayCount);

        IsoGridSquare sqB11 = square(114, 100, 0, table());
        worldObject(sqB11, table("builderUid", "U1", "note", "a"));
        ProbeObjectModDataPacket restoredObjPkt = new ProbeObjectModDataPacket();
        parseObjectModData(restoredObjPkt, MovingObject.OBJECT_TYPE_ISO_OBJECT, (short) 0, 114, 100, (byte) 0, true,
                table("builderUid", "HACK", "note", "b"), userConn, 0, null);
        restoredObjPkt.processServer(PacketTypes.PacketType.ObjectModData, userConn);
        checkEquals("B11 restored ObjectModDataPacket 應轉發", 1, restoredObjPkt.relayCount);

        IsoGridSquare sqB11c = square(211, 320, 0, table());
        FailOnIteratorTable failContainerTable = new FailOnIteratorTable(table("builderUid", "U1", "note", "a"), 1);
        IsoObject parentB11c = worldObject(sqB11c, failContainerTable);
        ItemContainer containerB11c = alloc(ItemContainer.class);
        containerB11c.parent = parentB11c;
        parentB11c.container = containerB11c;
        ProbeReceiveContainerModDataPacket droppedContPkt = new ProbeReceiveContainerModDataPacket();
        parseReceiveContainerModData(droppedContPkt, 211, 320, (byte) 0, (short) 0, (short) 0,
                table("builderUid", "HACK", "note", "b"), userConn);
        droppedContPkt.processServer(PacketTypes.PacketType.ReceiveContainerModData, userConn);
        checkEquals("B11 dropped ReceiveContainerModDataPacket 不應轉發", 0, droppedContPkt.relayCount);

        IsoGridSquare sqB11c2 = square(212, 320, 0, table());
        IsoObject parentB11c2 = worldObject(sqB11c2, table("builderUid", "U1", "note", "a"));
        ItemContainer containerB11c2 = alloc(ItemContainer.class);
        containerB11c2.parent = parentB11c2;
        parentB11c2.container = containerB11c2;
        ProbeReceiveContainerModDataPacket restoredContPkt = new ProbeReceiveContainerModDataPacket();
        parseReceiveContainerModData(restoredContPkt, 212, 320, (byte) 0, (short) 0, (short) 0,
                table("builderUid", "HACK", "note", "b"), userConn);
        restoredContPkt.processServer(PacketTypes.PacketType.ReceiveContainerModData, userConn);
        checkEquals("B11 restored ReceiveContainerModDataPacket 應轉發", 1, restoredContPkt.relayCount);

        runB11SquarePacketFlow();

        // B12：值的 toString() 會丟例外 → 照樣放回原物件、parse 不丟例外、log 寫出類別名
        resetLogWindows();
        c0 = counts();
        l0 = eventRows(log).size();
        ExplodingToString toxic = new ExplodingToString();
        IsoGridSquare sqB12 = square(115, 100, 0, table());
        IsoObject objB12 = worldObject(sqB12, table("builderUid", toxic, "note", "a"));
        sendObjectModData(MovingObject.OBJECT_TYPE_ISO_OBJECT, (short) 0, 115, 100, (byte) 0, true,
                table("builderUid", "HACK", "note", "b"), userConn, 0);
        check("B12 保留鍵應放回原本的物件", objB12.getModData().rawget("builderUid") == toxic);
        checkEquals("B12 note", "b", objB12.getModData().rawget("note"));
        List<String> rowsB12 = newEventRows(log, l0);
        checkEquals("B12 log 行數", 1, rowsB12.size());
        check("B12 log 應含類別名與 restored: " + rowsB12.get(0),
                rowsB12.get(0).contains("set:builderUid(ExplodingToString>HACK)")
                        && rowsB12.get(0).contains("action=restored"));
        assertCountDelta("B12 計數", c0, counts(), 0, 1, 0, 0, 0, 0, 0);

        // B14：補測 OBJECT_TYPE_MOVING_OBJECT 與沒有格子的非移動 IsoObject（target=<類別>@?）
        resetLogWindows();
        l0 = eventRows(log).size();
        IsoGridSquare sqB14m = square(305, 406, 1, table());
        IsoMovingObject moving14 = alloc(IsoMovingObject.class);
        moving14.setX(305.0F);
        moving14.setY(406.0F);
        moving14.setZ(1.0F);
        setField(moving14, "table", table("builderUid", "U1", "note", "a"));
        sqB14m.getMovingObjects().add(moving14);
        sendObjectModData(MovingObject.OBJECT_TYPE_MOVING_OBJECT, (short) 0, 305, 406, (byte) 1, true,
                table("builderUid", "HACK", "note", "b"), userConn, 0);
        checkEquals("B14 movingObject builderUid", "U1", moving14.getModData().rawget("builderUid"));
        checkEquals("B14 movingObject note", "b", moving14.getModData().rawget("note"));
        List<String> rowsB14m = newEventRows(log, l0);
        checkEquals("B14 movingObject log 行數", 1, rowsB14m.size());
        check("B14 movingObject target 格式不符: " + rowsB14m.get(0),
                rowsB14m.get(0).contains("target=IsoMovingObject@305,406,1"));

        l0 = eventRows(log).size();
        IsoGridSquare sqB14n = square(306, 406, 0, table());
        IsoObject noSqParent = alloc(IsoObject.class);
        noSqParent.table = table("builderUid", "U1", "note", "a");
        sqB14n.getObjects().add(noSqParent);
        ItemContainer noSqContainer = alloc(ItemContainer.class);
        noSqContainer.parent = noSqParent;
        noSqParent.container = noSqContainer;
        sendReceiveContainerModData(306, 406, (byte) 0, (short) 0, (short) 0,
                table("builderUid", "HACK", "note", "b"), userConn);
        checkEquals("B14 無格子物件 builderUid", "U1", noSqParent.getModData().rawget("builderUid"));
        List<String> rowsB14n = newEventRows(log, l0);
        checkEquals("B14 無格子物件 log 行數", 1, rowsB14n.size());
        check("B14 無格子物件 target 格式不符: " + rowsB14n.get(0),
                rowsB14n.get(0).contains("target=IsoObject@?"));

        // C1：別人的玩家、空表與 null 表、hasData=false → relayNear 補判不轉發、foreign +1、action=refused；同封包再處理合法目標可轉發
        resetLogWindows();
        setObjectTable(otherPlayer, table());
        check("C1 空表應使 hasModData() 為 false", !otherPlayer.hasModData());
        c0 = counts();
        l0 = eventRows(log).size();
        ProbeObjectModDataPacket c1EmptyPkt = new ProbeObjectModDataPacket();
        long[][] sC1 = packetStats();
        parseObjectModData(c1EmptyPkt, MovingObject.OBJECT_TYPE_PLAYER, (short) 11, 0, 0, (byte) 0, false, null, userConn, 0, null);
        c1EmptyPkt.processServer(PacketTypes.PacketType.ObjectModData, userConn);
        checkEquals("C1 空表別人的玩家不應轉發", 0, c1EmptyPkt.relayCount);
        assertCountDelta("C1 空表計數", c0, counts(), 0, 0, 0, 1, 0, 0, 0);
        long[][] sC1b = packetStats();
        checkEquals("C1 補判的 ObjectModData 計數 seen/judged/exempt/reported 增量",
                "1,1,0,1", (sC1b[0][1] - sC1[0][1]) + "," + (sC1b[1][1] - sC1[1][1]) + "," + (sC1b[2][1] - sC1[2][1]) + ","
                        + (sC1b[3][1] - sC1[3][1]));
        List<String> rowsC1Empty = newEventRows(log, l0);
        checkEquals("C1 空表 log 行數", 1, rowsC1Empty.size());
        check("C1 空表 log 欄位不足: " + rowsC1Empty.get(0),
                rowsC1Empty.get(0).contains("foreign") && rowsC1Empty.get(0).contains("action=refused"));
        setObjectTable(selfPlayer, table("note", "a"));
        parseObjectModData(c1EmptyPkt, MovingObject.OBJECT_TYPE_PLAYER, (short) 10, 0, 0, (byte) 0, true,
                table("note", "ok"), userConn, 0, null);
        c1EmptyPkt.processServer(PacketTypes.PacketType.ObjectModData, userConn);
        checkEquals("C1 同封包改接合法自己的玩家應轉發", 1, c1EmptyPkt.relayCount);

        setObjectTable(otherPlayer, null);
        check("C1 null 表應使 hasModData() 為 false", !otherPlayer.hasModData());
        c0 = counts();
        l0 = eventRows(log).size();
        ProbeObjectModDataPacket c1NullPkt = new ProbeObjectModDataPacket();
        parseObjectModData(c1NullPkt, MovingObject.OBJECT_TYPE_PLAYER, (short) 11, 0, 0, (byte) 0, false, null, userConn, 0, null);
        c1NullPkt.processServer(PacketTypes.PacketType.ObjectModData, userConn);
        checkEquals("C1 null 表別人的玩家不應轉發", 0, c1NullPkt.relayCount);
        assertCountDelta("C1 null 表計數", c0, counts(), 0, 0, 0, 1, 0, 0, 0);
        List<String> rowsC1Null = newEventRows(log, l0);
        checkEquals("C1 null 表 log 行數", 1, rowsC1Null.size());
        check("C1 null 表 log 欄位不足: " + rowsC1Null.get(0),
                rowsC1Null.get(0).contains("foreign") && rowsC1Null.get(0).contains("action=refused"));
        IsoGridSquare sqC1Obj = square(116, 100, 0, table());
        worldObject(sqC1Obj, table("note", "a"));
        parseObjectModData(c1NullPkt, MovingObject.OBJECT_TYPE_ISO_OBJECT, (short) 0, 116, 100, (byte) 0, true,
                table("note", "ok"), userConn, 0, null);
        c1NullPkt.processServer(PacketTypes.PacketType.ObjectModData, userConn);
        checkEquals("C1 同封包改接合法非玩家物件應轉發", 1, c1NullPkt.relayCount);

        // C2：補判的放行對照（空表＋hasData=false）→ 自己的玩家、動物、非玩家物件、管理員皆轉發、foreign 不變、無新 log
        resetLogWindows();
        c0 = counts();
        l0 = eventRows(log).size();
        setObjectTable(selfPlayer, table());
        ProbeObjectModDataPacket c2Self = new ProbeObjectModDataPacket();
        parseObjectModData(c2Self, MovingObject.OBJECT_TYPE_PLAYER, (short) 10, 0, 0, (byte) 0, false, null, userConn, 0, null);
        c2Self.processServer(PacketTypes.PacketType.ObjectModData, userConn);
        checkEquals("C2a 自己的玩家應轉發", 1, c2Self.relayCount);

        setObjectTable(animal, table());
        ProbeObjectModDataPacket c2Animal = new ProbeObjectModDataPacket();
        parseObjectModData(c2Animal, MovingObject.OBJECT_TYPE_ANIMAL, (short) 20, 0, 0, (byte) 0, false, null, userConn, 0, null);
        c2Animal.processServer(PacketTypes.PacketType.ObjectModData, userConn);
        checkEquals("C2b 動物應轉發", 1, c2Animal.relayCount);

        IsoGridSquare sqC2 = square(117, 100, 0, table());
        worldObject(sqC2, table());
        ProbeObjectModDataPacket c2Obj = new ProbeObjectModDataPacket();
        parseObjectModData(c2Obj, MovingObject.OBJECT_TYPE_ISO_OBJECT, (short) 0, 117, 100, (byte) 0, false, null, userConn, 0, null);
        c2Obj.processServer(PacketTypes.PacketType.ObjectModData, userConn);
        checkEquals("C2c 非玩家物件應轉發", 1, c2Obj.relayCount);

        setObjectTable(otherPlayer, table());
        ProbeObjectModDataPacket c2Admin = new ProbeObjectModDataPacket();
        parseObjectModData(c2Admin, MovingObject.OBJECT_TYPE_PLAYER, (short) 11, 0, 0, (byte) 0, false, null, adminConn, 0, null);
        c2Admin.processServer(PacketTypes.PacketType.ObjectModData, adminConn);
        checkEquals("C2d 管理員對別人的玩家應轉發", 1, c2Admin.relayCount);

        checkEquals("C2 無新增 log", 0, newEventRows(log, l0).size());
        assertCountDelta("C2 計數（只有管理員那包算 exempt）", c0, counts(), 0, 0, 0, 0, 1, 0, 0);

        // C3：比對失敗（第 2 次 iterator() 拋例外）走 processServer → 不轉發
        resetLogWindows();
        IsoGridSquare sqC3 = square(118, 100, 0, table());
        worldObject(sqC3, new FailOnIteratorTable(table("builderUid", "U1", "note", "a"), 2));
        ProbeObjectModDataPacket c3Pkt = new ProbeObjectModDataPacket();
        parseObjectModData(c3Pkt, MovingObject.OBJECT_TYPE_ISO_OBJECT, (short) 0, 118, 100, (byte) 0, true,
                table("builderUid", "HACK", "note", "b"), userConn, 0, null);
        c3Pkt.processServer(PacketTypes.PacketType.ObjectModData, userConn);
        checkEquals("C3 比對失敗後 processServer 不應轉發", 0, c3Pkt.relayCount);

        // C4：比對失敗且還原（wipe）也丟例外 → 例外外拋、log 含 action=restore-failed、anomalies +2、processServer 不轉發
        resetLogWindows();
        c0 = counts();
        l0 = eventRows(log).size();
        RuntimeException restoreBoom = new IllegalStateException("<test> restore wipe failed");
        IsoGridSquare sqC4 = square(119, 100, 0, table());
        worldObject(sqC4, new FailOnIteratorTable(table("builderUid", "U1", "note", "a"), 2, restoreBoom));
        ProbeObjectModDataPacket c4Pkt = new ProbeObjectModDataPacket();
        RuntimeException c4Thrown = null;
        try {
            parseObjectModData(c4Pkt, MovingObject.OBJECT_TYPE_ISO_OBJECT, (short) 0, 119, 100, (byte) 0, true,
                    table("builderUid", "HACK", "note", "b"), userConn, 0, null);
        } catch (RuntimeException e) {
            c4Thrown = e;
        }
        check("C4 應外拋還原例外 (實際=" + c4Thrown + ")", c4Thrown == restoreBoom);
        List<String> rowsC4 = newEventRows(log, l0);
        checkEquals("C4 log 行數", 1, rowsC4.size());
        check("C4 log 應含 action=restore-failed: " + rowsC4.get(0), rowsC4.get(0).contains("action=restore-failed"));
        assertCountDelta("C4 計數", c0, counts(), 0, 0, 0, 0, 0, 0, 2);
        c4Pkt.processServer(PacketTypes.PacketType.ObjectModData, userConn);
        checkEquals("C4 還原失敗後 processServer 不應轉發", 0, c4Pkt.relayCount);

        // C5：深度邊界（MAX_DEPTH=16 先於大小比較；深度索引 16 不比大小、15 會比出差異）
        resetLogWindows();
        c0 = counts();
        l0 = eventRows(log).size();
        KahluaTable orig16 = nestAt(16, table("a", 1.0));
        IsoGridSquare sqC5a = square(120, 100, 0, table());
        IsoObject objC5a = worldObject(sqC5a, table("builderDeep", orig16, "note", "a"));
        sendObjectModData(MovingObject.OBJECT_TYPE_ISO_OBJECT, (short) 0, 120, 100, (byte) 0, true,
                table("builderDeep", nestAt(16, table("a", 1.0, "b", 2.0)), "note", "b"), userConn, 0);
        check("C5a 深度 16 差異應保留原表物件", objC5a.getModData().rawget("builderDeep") == orig16);
        checkEquals("C5a note", "b", objC5a.getModData().rawget("note"));
        checkEquals("C5a 無新增 log", 0, newEventRows(log, l0).size());
        assertCountDelta("C5a 計數", c0, counts(), 0, 0, 0, 0, 0, 0, 0);

        c0 = counts();
        l0 = eventRows(log).size();
        KahluaTable orig15 = nestAt(15, table("a", 1.0));
        IsoGridSquare sqC5b = square(121, 100, 0, table());
        IsoObject objC5b = worldObject(sqC5b, table("builderDeep", orig15, "note", "a"));
        sendObjectModData(MovingObject.OBJECT_TYPE_ISO_OBJECT, (short) 0, 121, 100, (byte) 0, true,
                table("builderDeep", nestAt(15, table("a", 1.0, "b", 2.0)), "note", "b"), userConn, 0);
        check("C5b 深度 15 差異應放回原表物件", objC5b.getModData().rawget("builderDeep") == orig15);
        checkEquals("C5b note", "b", objC5b.getModData().rawget("note"));
        List<String> rowsC5b = newEventRows(log, l0);
        checkEquals("C5b log 行數", 1, rowsC5b.size());
        check("C5b log 欄位不足: " + rowsC5b.get(0),
                rowsC5b.get(0).contains("set:builderDeep") && rowsC5b.get(0).contains("action=restored"));
        assertCountDelta("C5b 計數", c0, counts(), 0, 1, 0, 0, 0, 0, 0);

        // C6：只有 metatable 提供父表且封包不帶該父表 → A 自己不應出現父表、S 不受影響、無 log、計數不變
        resetLogWindows();
        c0 = counts();
        l0 = eventRows(log).size();
        KahluaTable sharedMovableC6 = table("builderEntry", "E1", "other", 1.0);
        KahluaTable sharedSC6 = table("movableData", sharedMovableC6);
        KahluaTable tableAC6 = table("note", "a");
        tableAC6.setMetatable(sharedSC6);
        IsoGridSquare sqC6 = square(122, 100, 0, table());
        IsoObject objC6 = worldObject(sqC6, tableAC6);
        sendObjectModData(MovingObject.OBJECT_TYPE_ISO_OBJECT, (short) 0, 122, 100, (byte) 0, true,
                table("note", "b"), userConn, 0);
        check("C6 A 自己的鍵不應包含 movableData", !hasOwnKey(objC6.getModData(), "movableData"));
        checkEquals("C6 A note", "b", objC6.getModData().rawget("note"));
        check("C6 S 的 movableData 參照不變", sharedSC6.rawget("movableData") == sharedMovableC6);
        checkEquals("C6 S movableData.builderEntry", "E1", sharedMovableC6.rawget("builderEntry"));
        checkEquals("C6 S movableData.other", 1.0, sharedMovableC6.rawget("other"));
        checkEquals("C6 S movableData size", 2, sharedMovableC6.size());
        checkEquals("C6 無新增 log", 0, newEventRows(log, l0).size());
        assertCountDelta("C6 計數", c0, counts(), 0, 0, 0, 0, 0, 0, 0);

        // B1（取代舊案 13）：三桶記錄額度精確值（GENERAL=20、DEL_ONLY=3、REFUSAL=5）且互不干擾
        IsoGridSquare sq13 = square(107, 100, 0, table());
        IsoObject obj13 = worldObject(sq13, table("builderUid", "U1", "note", "a"));

        // 輪 1：先 25 包 set（恰 20 行、suppressed +5），再 6 包純 del（恰再 +3 行、suppressed +3）
        resetLogWindows();
        l0 = eventRows(log).size();
        long sup0 = counts()[5];
        long rep0 = MdcObjectModDataGuard.packetStatsForTest()[3][1];
        for (int i = 0; i < 25; i++) {
            setObjectTable(obj13, table("builderUid", "U1", "note", "a"));
            sendObjectModData(MovingObject.OBJECT_TYPE_ISO_OBJECT, (short) 0, 107, 100, (byte) 0, true,
                    table("builderUid", "HACK", "note", "b"), userConn, 0);
        }
        checkEquals("B1 輪1 set log 行數", 20, newEventRows(log, l0).size());
        checkEquals("B1 輪1 set suppressed 增量", 5L, counts()[5] - sup0);
        checkEquals("B1 輪1 ObjectModData reported 增量（被額度吃掉的也算）", 25L,
                MdcObjectModDataGuard.packetStatsForTest()[3][1] - rep0);

        l0 = eventRows(log).size();
        sup0 = counts()[5];
        for (int i = 0; i < 6; i++) {
            setObjectTable(obj13, table("builderUid", "U1", "note", "a"));
            sendObjectModData(MovingObject.OBJECT_TYPE_ISO_OBJECT, (short) 0, 107, 100, (byte) 0, true,
                    table("note", "b"), userConn, 0);
        }
        checkEquals("B1 輪1 onlyDel log 行數", 3, newEventRows(log, l0).size());
        checkEquals("B1 輪1 onlyDel suppressed 增量", 3L, counts()[5] - sup0);

        // 輪 2：反順序——先 6 包純 del（恰 3 行、suppressed +3），再 25 包 set（恰 20 行、suppressed +5）
        resetLogWindows();
        l0 = eventRows(log).size();
        sup0 = counts()[5];
        for (int i = 0; i < 6; i++) {
            setObjectTable(obj13, table("builderUid", "U1", "note", "a"));
            sendObjectModData(MovingObject.OBJECT_TYPE_ISO_OBJECT, (short) 0, 107, 100, (byte) 0, true,
                    table("note", "b"), userConn, 0);
        }
        checkEquals("B1 輪2 onlyDel log 行數", 3, newEventRows(log, l0).size());
        checkEquals("B1 輪2 onlyDel suppressed 增量", 3L, counts()[5] - sup0);

        l0 = eventRows(log).size();
        sup0 = counts()[5];
        for (int i = 0; i < 25; i++) {
            setObjectTable(obj13, table("builderUid", "U1", "note", "a"));
            sendObjectModData(MovingObject.OBJECT_TYPE_ISO_OBJECT, (short) 0, 107, 100, (byte) 0, true,
                    table("builderUid", "HACK", "note", "b"), userConn, 0);
        }
        checkEquals("B1 輪2 set log 行數", 20, newEventRows(log, l0).size());
        checkEquals("B1 輪2 set suppressed 增量", 5L, counts()[5] - sup0);

        // 輪 3：8 包別人的玩家（refused，恰 5 行、suppressed +3），之後 1 包 set 仍有 1 行（三桶互不影響）
        resetLogWindows();
        l0 = eventRows(log).size();
        sup0 = counts()[5];
        for (int i = 0; i < 8; i++) {
            setObjectTable(otherPlayer, table("builderUid", "U1", "note", "orig"));
            sendObjectModData(MovingObject.OBJECT_TYPE_PLAYER, (short) 11, 0, 0, (byte) 0, true,
                    table("builderUid", "HACK", "note", "changed"), userConn, 0);
        }
        checkEquals("B1 輪3 refused log 行數", 5, newEventRows(log, l0).size());
        checkEquals("B1 輪3 refused suppressed 增量", 3L, counts()[5] - sup0);

        l0 = eventRows(log).size();
        sup0 = counts()[5];
        setObjectTable(obj13, table("builderUid", "U1", "note", "a"));
        sendObjectModData(MovingObject.OBJECT_TYPE_ISO_OBJECT, (short) 0, 107, 100, (byte) 0, true,
                table("builderUid", "HACK", "note", "b"), userConn, 0);
        checkEquals("B1 輪3 之後 1 包 set 仍有 1 行", 1, newEventRows(log, l0).size());
        checkEquals("B1 輪3 之後 1 包 set suppressed 增量", 0L, counts()[5] - sup0);

        runPacketStats(log, "enforce");
    }

    @SuppressWarnings("unchecked")
    private static void runB11SquarePacketFlow() throws Exception {
        UdpEngine oldEngine = GameServer.udpEngine;
        KahluaTable oldEnv = LuaManager.env;
        KahluaThread oldThread = LuaManager.thread;
        Field eventMapField = findField(LuaEventManager.class, "EventMap");
        eventMapField.setAccessible(true);
        HashMap<String, Event> eventMap = (HashMap<String, Event>) eventMapField.get(null);
        Event oldEvent = eventMap.get("onLoadModDataFromServer");
        Field queuedField = findField(LuaEventManager.class, "QueuedEvents");
        queuedField.setAccessible(true);
        ArrayList<?> queuedEvents = (ArrayList<?>) queuedField.get(null);
        int queuedBaseline = queuedEvents.size();

        try {
            AlwaysRelevantConn alwaysConn = alloc(AlwaysRelevantConn.class);
            alwaysConn.guid = 99L;
            UdpEngine stubEngine = alloc(UdpEngine.class);
            ArrayList<UdpConnection> conns = new ArrayList<>();
            conns.add(alwaysConn);
            setField(stubEngine, "connections", conns);
            GameServer.udpEngine = stubEngine;

            // LuaManager.thread.debugOwnerThread 留 null，triggerEvent 會把事件排進 QueuedEvents 而非真正呼叫 Kahlua closure
            LuaManager.env = table();
            LuaManager.thread = alloc(KahluaThread.class);
            Event ev = new Event("onLoadModDataFromServer", 0);
            ev.callbacks.add(alloc(LuaClosure.class));
            eventMap.put("onLoadModDataFromServer", ev);

            FailOnIteratorTable failSqTable = new FailOnIteratorTable(table("builderUid", "U1", "note", "a"), 1);
            square(124, 456, 0, failSqTable);
            ReceiveModDataPacket droppedSqPkt = sendReceiveModData(124, 456, (byte) 0,
                    table("builderUid", "HACK", "note", "b"), userConn);
            droppedSqPkt.processServer(PacketTypes.PacketType.ReceiveModData, userConn);
            checkEquals("B11 dropped 格子封包不應排入 Lua 事件", queuedBaseline, queuedEvents.size());
            checkEquals("B11 dropped 格子封包不應呼叫 isRelevantTo", 0, alwaysConn.relevantChecks);
            checkEquals("B11 dropped 後 helper relevant 應回 false", false, guardRelevant(alwaysConn, 124.0F, 456.0F));
            checkEquals("B11 dropped 後不應轉呼叫 isRelevantTo", 0, alwaysConn.relevantChecks);

            // 下一個正常封包的 begin 會清掉 refused 狀態
            square(125, 456, 0, table("builderUid", "U1", "note", "a"));
            ReceiveModDataPacket restoredSqPkt = sendReceiveModData(125, 456, (byte) 0,
                    table("builderUid", "HACK", "note", "b"), userConn);
            checkEquals("B11 下一個 begin 後 relevant 應恢復 true", true, guardRelevant(alwaysConn, 125.0F, 456.0F));
            checkEquals("B11 relevant 恢復後應轉呼叫 isRelevantTo", 1, alwaysConn.relevantChecks);

            // 同 GUID 讓 processServer 跑完 relevant() 後略過實際發包寫入
            alwaysConn.guid = userConn.getConnectedGUID();
            restoredSqPkt.processServer(PacketTypes.PacketType.ReceiveModData, userConn);
            checkEquals("B11 restored 格子封包應觸發 Lua 事件", queuedBaseline + 1, queuedEvents.size());
            checkEquals("B11 restored processServer 應呼叫 isRelevantTo", 2, alwaysConn.relevantChecks);
        } finally {
            GameServer.udpEngine = oldEngine;
            LuaManager.env = oldEnv;
            LuaManager.thread = oldThread;
            if (oldEvent == null) {
                eventMap.remove("onLoadModDataFromServer");
            } else {
                eventMap.put("onLoadModDataFromServer", oldEvent);
            }
            while (queuedEvents.size() > queuedBaseline) {
                queuedEvents.remove(queuedEvents.size() - 1);
            }
        }
    }

    /**
     * 依封包種類計數：一般、管理員（豁免）、改保留鍵、目標不存在各一包，比四個計數的差值；之後倒轉摘要時鐘，
     * 下一包到達恰印一行 {@code stats}，數字等於那一包之前的存取器與 {@code countsForTest}。
     */
    private static void runPacketStats(ByteArrayOutputStream log, String mode) throws Exception {
        resetLogWindows();
        long[][] s0 = packetStats();
        // 一般（格子封包只改一般鍵）：judged、不記
        square(300, 300, 0, table("builderUid", "U1", "note", "a"));
        sendReceiveModData(300, 300, (byte) 0, table("builderUid", "U1", "note", "b"), userConn);
        // 管理員（物件封包改保留鍵）：豁免
        worldObject(square(301, 300, 0, table()), table("builderUid", "U1", "note", "a"));
        sendObjectModData(MovingObject.OBJECT_TYPE_ISO_OBJECT, (short) 0, 301, 300, (byte) 0, true,
                table("builderUid", "HACK", "note", "b"), adminConn, 0);
        // 改保留鍵（容器封包）：要記一行
        IsoObject parent = worldObject(square(302, 300, 0, table()), table("builderUid", "U1", "note", "a"));
        ItemContainer container = alloc(ItemContainer.class);
        container.parent = parent;
        parent.container = container;
        sendReceiveContainerModData(302, 300, (byte) 0, (short) 0, (short) 0, table("builderUid", "HACK", "note", "b"), userConn);
        // 目標不存在（格子沒登錄）：原版不寫表，只算 seen
        sendReceiveModData(303, 300, (byte) 0, table("note", "x"), userConn);
        long[][] s1 = packetStats();
        long[][] want = {{2, 1, 1, 0}, {1, 1, 1, 0}, {0, 1, 0, 0}, {0, 0, 1, 0}};
        String[] names = {"seen", "judged", "exempt", "reported"};
        for (int i = 0; i < 4; i++) {
            for (int k = 0; k < 4; k++) {
                checkEquals(mode + " W113 計數 " + names[i] + "[" + k + "] 增量", want[i][k], s1[i][k] - s0[i][k]);
            }
        }

        checkEquals(mode + " 倒轉時鐘前沒有 stats 行", 0, statsRows(log).size());
        rewindStats();
        long[] c = counts();
        StringBuilder line = new StringBuilder(TAG).append(" stats mode=").append(mode);
        String[] kinds = {"ReceiveModData", "ObjectModData", "ContainerModData", "other"};
        for (int k = 0; k < 4; k++) {
            if (k == 3 && s1[0][3] + s1[1][3] + s1[2][3] + s1[3][3] == 0) {
                continue;
            }
            line.append(k == 0 ? " " : "; ").append(kinds[k]).append(" seen=").append(s1[0][k]).append(" judged=").append(s1[1][k])
                    .append(" exempt=").append(s1[2][k]).append(" reported=").append(s1[3][k]);
        }
        line.append("; add=").append(c[0]).append(" set=").append(c[1]).append(" del=").append(c[2]).append(" foreign=").append(c[3])
                .append(" suppressed=").append(c[5]).append(" anomalies=").append(c[6]).append('.');
        sendReceiveModData(300, 300, (byte) 0, table("builderUid", "U1", "note", "c"), userConn);
        sendReceiveModData(300, 300, (byte) 0, table("builderUid", "U1", "note", "d"), userConn);
        List<String> stats = statsRows(log);
        checkEquals(mode + " 倒轉時鐘後恰一行 stats（連送兩包）", 1, stats.size());
        check(mode + " stats 行與存取器相符\n  期望 " + line + "\n  實際 " + stats.get(0), stats.get(0).endsWith(line.toString()));
    }

    // ---- observe ----

    private static void runObserve(ByteArrayOutputStream log) throws Exception {
        long[] c0 = counts();
        int l0 = eventRows(log).size();
        IsoGridSquare sq1 = square(100, 100, 0, table());
        IsoObject obj1 = worldObject(sq1, case1ServerTable());
        sendObjectModData(MovingObject.OBJECT_TYPE_ISO_OBJECT, (short) 0, 100, 100, (byte) 0, true, case1ClientTable(), userConn, 0);
        KahluaTable t1 = obj1.getModData();
        checkEquals("observe 案1 builderUid", "HACK", t1.rawget("builderUid"));
        checkEquals("observe 案1 builderOn", null, t1.rawget("builderOn"));
        checkEquals("observe 案1 note", "b", t1.rawget("note"));
        checkEquals("observe 案1 builderNew", 1.0, t1.rawget("builderNew"));
        checkEquals("observe 案1 KnoxPassHp", 999.0, t1.rawget("KnoxPassHp"));
        KahluaTable md1 = (KahluaTable) t1.rawget("movableData");
        checkEquals("observe 案1 movableData.builderEntry", "X", md1.rawget("builderEntry"));
        checkEquals("observe 案1 movableData.other", 2.0, md1.rawget("other"));
        checkEquals("observe 案1 movableData.builderExtra", 7.0, md1.rawget("builderExtra"));
        List<String> rows1 = newEventRows(log, l0);
        checkEquals("observe 案1 log 行數", 1, rows1.size());
        check("observe 案1 log 應含 action=logged: " + rows1.get(0), rows1.get(0).contains("action=logged"));
        assertCountDelta("observe 案1 計數", c0, counts(), 3, 2, 1, 0, 0, 0, 0);

        c0 = counts();
        l0 = eventRows(log).size();
        setObjectTable(otherPlayer, table("builderUid", "U1", "note", "orig"));
        sendObjectModData(MovingObject.OBJECT_TYPE_PLAYER, (short) 11, 0, 0, (byte) 0, true,
                table("builderUid", "HACK", "note", "changed"), userConn, 0);
        checkEquals("observe 案7 builderUid", "HACK", otherPlayer.getModData().rawget("builderUid"));
        checkEquals("observe 案7 note", "changed", otherPlayer.getModData().rawget("note"));
        List<String> rows7 = newEventRows(log, l0);
        checkEquals("observe 案7 log 行數", 1, rows7.size());
        check("observe 案7 log 欄位不足: " + rows7.get(0),
                rows7.get(0).contains("foreign") && rows7.get(0).contains("action=logged"));
        assertCountDelta("observe 案7 計數", c0, counts(), 0, 0, 0, 1, 0, 0, 0);

        // B2 observe：快照失敗照原版套用、記 action=logged、anomalies +1
        c0 = counts();
        l0 = eventRows(log).size();
        FailOnIteratorTable fail1 = new FailOnIteratorTable(table("builderUid", "U1", "note", "a"), 1);
        IsoGridSquare sqB2 = square(108, 100, 0, table());
        worldObject(sqB2, fail1);
        int[] b2Pos = new int[2];
        parseObjectModData(alloc(ObjectModDataPacket.class), MovingObject.OBJECT_TYPE_ISO_OBJECT, (short) 0, 108, 100, (byte) 0,
                true, table("builderUid", "HACK", "note", "b"), userConn, 0, b2Pos);
        checkEquals("observe B2 builderUid 照原版", "HACK", fail1.rawget("builderUid"));
        checkEquals("observe B2 note 照原版", "b", fail1.rawget("note"));
        check("observe B2 reader 應讀過表資料", b2Pos[1] > b2Pos[0]);
        List<String> rowsB2 = newEventRows(log, l0);
        checkEquals("observe B2 log 行數", 1, rowsB2.size());
        check("observe B2 log 應含 action=logged: " + rowsB2.get(0), rowsB2.get(0).contains("action=logged"));
        assertCountDelta("observe B2 計數", c0, counts(), 0, 0, 0, 0, 0, 0, 1);

        // B3 observe：比對失敗照原版套用、記 action=logged、anomalies +1
        c0 = counts();
        l0 = eventRows(log).size();
        FailOnIteratorTable fail2 = new FailOnIteratorTable(table("builderUid", "U1", "note", "a"), 2);
        IsoGridSquare sqB3 = square(109, 100, 0, table());
        worldObject(sqB3, fail2);
        sendObjectModData(MovingObject.OBJECT_TYPE_ISO_OBJECT, (short) 0, 109, 100, (byte) 0, true,
                table("builderUid", "HACK", "note", "b", "extra", "c"), userConn, 0);
        checkEquals("observe B3 builderUid 照原版", "HACK", fail2.rawget("builderUid"));
        checkEquals("observe B3 note 照原版", "b", fail2.rawget("note"));
        checkEquals("observe B3 extra 照原版", "c", fail2.rawget("extra"));
        List<String> rowsB3 = newEventRows(log, l0);
        checkEquals("observe B3 log 行數", 1, rowsB3.size());
        check("observe B3 log 應含 action=logged: " + rowsB3.get(0), rowsB3.get(0).contains("action=logged"));
        assertCountDelta("observe B3 計數", c0, counts(), 0, 0, 0, 0, 0, 0, 1);

        // B4 observe：截斷封包例外型別與其他模式一致
        assertTruncatedException("observe");

        // C7 observe：轉發對照（三種封包皆照原版轉發／排事件）＋空表與 null 表補判僅記 action=logged
        runC7CommonRelays("observe");

        resetLogWindows();
        setObjectTable(otherPlayer, table());
        c0 = counts();
        l0 = eventRows(log).size();
        ProbeObjectModDataPacket obsEmptyPkt = new ProbeObjectModDataPacket();
        parseObjectModData(obsEmptyPkt, MovingObject.OBJECT_TYPE_PLAYER, (short) 11, 0, 0, (byte) 0, false, null, userConn, 0, null);
        obsEmptyPkt.processServer(PacketTypes.PacketType.ObjectModData, userConn);
        checkEquals("observe C7 空表應照轉發", 1, obsEmptyPkt.relayCount);
        assertCountDelta("observe C7 空表計數", c0, counts(), 0, 0, 0, 1, 0, 0, 0);
        List<String> obsEmptyRows = newEventRows(log, l0);
        checkEquals("observe C7 空表 log 行數", 1, obsEmptyRows.size());
        check("observe C7 空表 log 欄位不足: " + obsEmptyRows.get(0),
                obsEmptyRows.get(0).contains("foreign") && obsEmptyRows.get(0).contains("action=logged"));

        setObjectTable(otherPlayer, null);
        c0 = counts();
        l0 = eventRows(log).size();
        ProbeObjectModDataPacket obsNullPkt = new ProbeObjectModDataPacket();
        parseObjectModData(obsNullPkt, MovingObject.OBJECT_TYPE_PLAYER, (short) 11, 0, 0, (byte) 0, false, null, userConn, 0, null);
        obsNullPkt.processServer(PacketTypes.PacketType.ObjectModData, userConn);
        checkEquals("observe C7 null 表應照轉發", 1, obsNullPkt.relayCount);
        assertCountDelta("observe C7 null 表計數", c0, counts(), 0, 0, 0, 1, 0, 0, 0);
        List<String> obsNullRows = newEventRows(log, l0);
        checkEquals("observe C7 null 表 log 行數", 1, obsNullRows.size());
        check("observe C7 null 表 log 欄位不足: " + obsNullRows.get(0),
                obsNullRows.get(0).contains("foreign") && obsNullRows.get(0).contains("action=logged"));

        runPacketStats(log, "observe");
    }

    // ---- off ----

    private static void runOff(ByteArrayOutputStream log) throws Exception {
        IsoGridSquare sq1 = square(100, 100, 0, table());
        IsoObject obj1 = worldObject(sq1, case1ServerTable());
        sendObjectModData(MovingObject.OBJECT_TYPE_ISO_OBJECT, (short) 0, 100, 100, (byte) 0, true, case1ClientTable(), userConn, 0);
        checkEquals("off 案1 builderUid", "HACK", obj1.getModData().rawget("builderUid"));
        checkEquals("off 案1 KnoxPassHp", 999.0, obj1.getModData().rawget("KnoxPassHp"));

        setObjectTable(otherPlayer, table("builderUid", "U1", "note", "orig"));
        sendObjectModData(MovingObject.OBJECT_TYPE_PLAYER, (short) 11, 0, 0, (byte) 0, true,
                table("builderUid", "HACK", "note", "changed"), userConn, 0);
        checkEquals("off 案7 builderUid", "HACK", otherPlayer.getModData().rawget("builderUid"));
        checkEquals("off 案7 note", "changed", otherPlayer.getModData().rawget("note"));

        // B4 off：截斷封包例外型別與其他模式一致
        assertTruncatedException("off");

        // C7 off：轉發對照
        runC7CommonRelays("off");

        // 摘要時鐘到期也不印、不計：off 的 begin 什麼都不做
        rewindStats();
        square(170, 170, 0, table("note", "a"));
        sendReceiveModData(170, 170, (byte) 0, table("note", "b"), userConn);

        checkEquals("off 零 log（含 stats 行）", 0, allRows(log).size());
        assertCountDelta("off 全 0 計數", new long[7], counts(), 0, 0, 0, 0, 0, 0, 0);
        for (long[] byKind : packetStats()) {
            for (long n : byKind) {
                checkEquals("off 依種類計數全 0", 0L, n);
            }
        }
    }

    // ---- vanilla ----

    private static void runVanilla() throws Exception {
        IsoGridSquare sq1 = square(100, 100, 0, table());
        IsoObject obj1 = worldObject(sq1, case1ServerTable());
        sendObjectModData(MovingObject.OBJECT_TYPE_ISO_OBJECT, (short) 0, 100, 100, (byte) 0, true, case1ClientTable(), userConn, 0);
        checkEquals("vanilla 案1 builderUid", "HACK", obj1.getModData().rawget("builderUid"));
        checkEquals("vanilla 案1 KnoxPassHp", 999.0, obj1.getModData().rawget("KnoxPassHp"));

        setObjectTable(otherPlayer, table("builderUid", "U1", "note", "orig"));
        sendObjectModData(MovingObject.OBJECT_TYPE_PLAYER, (short) 11, 0, 0, (byte) 0, true,
                table("builderUid", "HACK", "note", "changed"), userConn, 0);
        checkEquals("vanilla 案7 builderUid", "HACK", otherPlayer.getModData().rawget("builderUid"));

        IsoGridSquare sq11 = square(123, 456, 2, table("builderUid", "U1", "note", "a"));
        sendReceiveModData(123, 456, (byte) 2, table("builderUid", "HACK", "note", "b"), userConn);
        checkEquals("vanilla 案11 builderUid", "HACK", sq11.getModData().rawget("builderUid"));

        IsoGridSquare sq12 = square(210, 320, 0, table());
        IsoObject parent12 = worldObject(sq12, table("builderUid", "U1", "note", "a"));
        ItemContainer container12 = alloc(ItemContainer.class);
        container12.parent = parent12;
        parent12.container = container12;
        sendReceiveContainerModData(210, 320, (byte) 0, (short) 0, (short) 0, table("builderUid", "HACK", "note", "b"), userConn);
        checkEquals("vanilla 案12 builderUid", "HACK", parent12.getModData().rawget("builderUid"));

        // B4 vanilla：截斷封包例外型別負對照
        assertTruncatedException("vanilla");

        // B7 vanilla 負對照：metatable 共用父表時，A 自己的表上會留下封包帶來的 movableData.builderEntry
        KahluaTable sharedMovable = table("builderEntry", "E1");
        KahluaTable sharedS = table("movableData", sharedMovable);
        KahluaTable tableA = table("note", "a");
        tableA.setMetatable(sharedS);
        IsoGridSquare sqB7 = square(111, 100, 0, table());
        IsoObject objB7 = worldObject(sqB7, tableA);
        sendObjectModData(MovingObject.OBJECT_TYPE_ISO_OBJECT, (short) 0, 111, 100, (byte) 0, true,
                table("movableData", table("builderEntry", "X", "other", 2.0), "note", "b"), userConn, 0);
        KahluaTable ownMdB7 = (KahluaTable) ((KahluaTableImpl) objB7.getModData()).delegate.get("movableData");
        check("vanilla B7 A 應有自己的 movableData", ownMdB7 != null);
        checkEquals("vanilla B7 A 自己的 movableData.builderEntry", "X", ownMdB7.rawget("builderEntry"));

        // C7 vanilla：轉發對照
        runC7CommonRelays("vanilla");
    }

    // ---- extra ----

    private static void runExtra(ByteArrayOutputStream log) throws Exception {
        IsoGridSquare sq = square(150, 150, 0, table());
        IsoObject obj = worldObject(sq, table(
                "Alpha", "S1",
                "builderUid", "U1",
                "note", "a",
                "zzz", "origZ",
                "foo", "origFoo",
                "a", table("b", "origB", "c", "origC"),
                "nest", table("BetaOne", "B1", "other", 1.0)));
        sendObjectModData(MovingObject.OBJECT_TYPE_ISO_OBJECT, (short) 0, 150, 150, (byte) 0, true, table(
                "Alpha", "HACK",
                "builderUid", "HACK",
                "note", "b",
                "zzz", "newZ",
                "foo", "newFoo",
                "a", table("b", "newB", "c", "newC"),
                "nest", table("BetaOne", "X", "BetaNew", 2.0, "other", 9.0)), userConn, 0);
        KahluaTable t = obj.getModData();
        checkEquals("extra Alpha", "S1", t.rawget("Alpha"));
        checkEquals("extra builderUid", "U1", t.rawget("builderUid"));
        checkEquals("extra note", "b", t.rawget("note"));
        checkEquals("extra zzz（* 應略過）", "newZ", t.rawget("zzz"));
        checkEquals("extra foo（.foo 應略過）", "newFoo", t.rawget("foo"));
        KahluaTable aTable = (KahluaTable) t.rawget("a");
        check("extra a 應存在", aTable != null);
        checkEquals("extra a.b（a.b.c 應略過）", "newB", aTable.rawget("b"));
        checkEquals("extra a.c（a.b.c 應略過）", "newC", aTable.rawget("c"));
        KahluaTable nest = (KahluaTable) t.rawget("nest");
        check("extra nest 應存在", nest != null);
        checkEquals("extra nest.BetaOne", "B1", nest.rawget("BetaOne"));
        checkEquals("extra nest.BetaNew", null, nest.rawget("BetaNew"));
        checkEquals("extra nest.other（nest. 應略過）", 9.0, nest.rawget("other"));

        // C8：whole.* 代表 whole 父表內所有字串鍵皆為保留鍵
        IsoGridSquare sqWhole = square(151, 150, 0, table());
        IsoObject objWhole = worldObject(sqWhole, table("whole", table("k1", "s1", "k2", "s2"), "note", "a"));
        sendObjectModData(MovingObject.OBJECT_TYPE_ISO_OBJECT, (short) 0, 151, 150, (byte) 0, true,
                table("whole", table("k1", "X", "k3", "new"), "note", "b"), userConn, 0);
        KahluaTable whole = (KahluaTable) objWhole.getModData().rawget("whole");
        check("C8 whole 應存在", whole != null);
        checkEquals("C8 whole.k1 守住", "s1", whole.rawget("k1"));
        checkEquals("C8 whole.k2 補回", "s2", whole.rawget("k2"));
        checkEquals("C8 whole.k3 拿掉", null, whole.rawget("k3"));
        checkEquals("C8 whole size", 2, whole.size());
        checkEquals("C8 頂層 note 照封包", "b", objWhole.getModData().rawget("note"));

        List<String> firstRows = new ArrayList<>();
        for (String r : allRows(log)) {
            if (r.contains(" 首次生效 ")) {
                firstRows.add(r);
            }
        }
        checkEquals("extra 首次生效行數", 1, firstRows.size());
        check("extra 首次生效行應含 ignoredSpecs=4: " + firstRows.get(0), firstRows.get(0).contains("ignoredSpecs=4"));
        check("extra 應有 log", !eventRows(log).isEmpty());
    }

    // ---- logthrow ----

    private static void runLogThrow() throws Exception {
        DebugType.General.setLogSeverity(LogSeverity.All);
        DebugLog.getInstance().setStdOut(new java.io.OutputStream() {
            @Override
            public void write(int b) {
                explode();
            }

            @Override
            public void write(byte[] b, int off, int len) {
                explode();
            }
        });
        Throwable self = null;
        try {
            DebugLog.log("[ObjectModDataGuardTest] self-check");
        } catch (Throwable t) {
            self = t;
        }
        check("logthrow 自驗: DebugLog.log 應拋 IllegalStateException (實際=" + self + ")", self instanceof IllegalStateException);

        IsoGridSquare sq = square(160, 160, 0, table());
        IsoObject obj = worldObject(sq, case1ServerTable());
        Throwable thrown = null;
        try {
            sendObjectModData(MovingObject.OBJECT_TYPE_ISO_OBJECT, (short) 0, 160, 160, (byte) 0, true, case1ClientTable(), userConn, 0);
        } catch (Throwable t) {
            thrown = t;
        }
        check("logthrow RuntimeException 不得外拋 parse (實際=" + thrown + ")", thrown == null);
        checkEquals("logthrow builderUid 仍守住", "U1", obj.getModData().rawget("builderUid"));
        checkEquals("logthrow note 照封包", "b", obj.getModData().rawget("note"));
        checkEquals("logthrow anomalies", 2L, counts()[6]);

        // 摘要行記錄失敗：不外拋、只計 anomalies +1、封包照常處理（放在上一條之後，免得改到它）
        rewindStats();
        IsoGridSquare sqStats = square(161, 160, 0, table("note", "a"));
        long a0 = counts()[6];
        thrown = null;
        try {
            sendReceiveModData(161, 160, (byte) 0, table("note", "b"), userConn);
        } catch (Throwable t) {
            thrown = t;
        }
        check("logthrow stats 記錄失敗不得外拋 (實際=" + thrown + ")", thrown == null);
        checkEquals("logthrow stats 記錄失敗 anomalies +1", a0 + 1, counts()[6]);
        checkEquals("logthrow stats 後封包照常套用", "b", sqStats.getModData().rawget("note"));
        sendReceiveModData(161, 160, (byte) 0, table("note", "c"), userConn);
        checkEquals("logthrow stats 失敗後時鐘已推進：下一包不再重試摘要、anomalies 不再增加", a0 + 1, counts()[6]);

        oom = true;
        Throwable err = null;
        try {
            setObjectTable(obj, table("builderUid", "U1", "note", "a"));
            sendObjectModData(MovingObject.OBJECT_TYPE_ISO_OBJECT, (short) 0, 160, 160, (byte) 0, true,
                    table("builderUid", "HACK", "note", "b"), userConn, 0);
        } catch (Throwable t) {
            err = t;
        }
        check("logthrow OutOfMemoryError 應照常外拋 (實際=" + err + ")", err instanceof OutOfMemoryError);
    }

    private static void explode() {
        if (oom) {
            throw new OutOfMemoryError("<test> logger oom");
        }
        throw new IllegalStateException("<test> logger exploded");
    }

    private static void assertTruncatedException(String label) throws Exception {
        IsoGridSquare sq = square(105, 100, 0, table());
        worldObject(sq, table("builderUid", "U1", "note", "a"));
        RuntimeException thrown = null;
        try {
            sendObjectModData(MovingObject.OBJECT_TYPE_ISO_OBJECT, (short) 0, 105, 100, (byte) 0, true,
                    table("builderUid", "HACK", "note", "b"), userConn, 6);
        } catch (RuntimeException e) {
            thrown = e;
        }
        check(label + " 截斷封包應外拋 RuntimeException (實際=" + thrown + ")", thrown != null);
        checkEquals(label + " 截斷封包例外類別", TRUNCATED_EXCEPTION, thrown.getClass().getName());
    }

    // ---- 封包發送（走真序列化 + 真 parse） ----

    private static ObjectModDataPacket sendObjectModData(byte objType, short objId, int sx, int sy, byte sz,
            boolean hasData, KahluaTable payload, IConnection c, int truncateTableBytes) throws Exception {
        return parseObjectModData(alloc(ObjectModDataPacket.class), objType, objId, sx, sy, sz, hasData, payload, c,
                truncateTableBytes, null);
    }

    private static ObjectModDataPacket parseObjectModData(ObjectModDataPacket pkt, byte objType, short objId,
            int sx, int sy, byte sz, boolean hasData, KahluaTable payload, IConnection c, int truncateTableBytes,
            int[] posOut) throws Exception {
        setField(pkt, "movingObject", new MovingObject());

        ByteBuffer bb = ByteBuffer.allocate(4096);
        bb.put(objType);
        bb.putShort(objId);
        if (objType == MovingObject.OBJECT_TYPE_ISO_OBJECT
                || objType == MovingObject.OBJECT_TYPE_DEAD_BODY
                || objType == MovingObject.OBJECT_TYPE_MOVING_OBJECT) {
            bb.putInt(sx);
            bb.putInt(sy);
            bb.put(sz);
        }
        bb.put((byte) (hasData ? 1 : 0));
        int tableStart = bb.position();
        if (hasData) {
            ((KahluaTableImpl) payload).save(bb);
            if (truncateTableBytes > 0) {
                bb.limit(tableStart + truncateTableBytes);
            } else {
                bb.flip();
            }
        } else {
            bb.flip();
        }
        bb.position(0);
        if (posOut != null) {
            posOut[0] = tableStart;
        }
        pkt.parse(new ByteBufferReader(bb), c);
        if (posOut != null) {
            posOut[1] = bb.position();
        }
        return pkt;
    }

    private static ReceiveModDataPacket sendReceiveModData(int x, int y, byte z, KahluaTable payload, IConnection c)
            throws Exception {
        ReceiveModDataPacket pkt = alloc(ReceiveModDataPacket.class);
        ByteBuffer bb = ByteBuffer.allocate(4096);
        bb.putInt(x);
        bb.putInt(y);
        bb.put(z);
        ((KahluaTableImpl) payload).save(bb);
        bb.flip();
        pkt.parse(new ByteBufferReader(bb), c);
        return pkt;
    }

    private static ReceiveContainerModDataPacket sendReceiveContainerModData(int x, int y, byte z, short objIdx,
            short containerIdx, KahluaTable payload, IConnection c) throws Exception {
        return parseReceiveContainerModData(alloc(ReceiveContainerModDataPacket.class), x, y, z, objIdx, containerIdx,
                payload, c);
    }

    private static ReceiveContainerModDataPacket parseReceiveContainerModData(ReceiveContainerModDataPacket pkt,
            int x, int y, byte z, short objIdx, short containerIdx, KahluaTable payload, IConnection c)
            throws Exception {
        setField(pkt, "containerId", new ContainerID());

        ByteBuffer bb = ByteBuffer.allocate(4096);
        bb.put((byte) ContainerID.ContainerType.ObjectContainer.ordinal());
        bb.putInt(x);
        bb.putInt(y);
        bb.put(z);
        bb.putShort(objIdx);
        bb.putShort(containerIdx);
        ((KahluaTableImpl) payload).save(bb);
        bb.flip();
        pkt.parse(new ByteBufferReader(bb), c);
        return pkt;
    }

    // ---- 替身與 helper 存取 ----

    public static class StubServerMap extends ServerMap {
        Map<String, IsoGridSquare> squares;

        @Override
        public IsoGridSquare getGridSquare(int x, int y, int z) {
            return squares.get(x + "," + y + "," + z);
        }
    }

    /** 供 observe、off、vanilla 共用的轉發對照（不可載入 helper 類別，免得 vanilla 失敗）。 */
    @SuppressWarnings("unchecked")
    private static void runC7CommonRelays(String label) throws Exception {
        setObjectTable(otherPlayer, table("builderUid", "U1", "note", "orig"));
        ProbeObjectModDataPacket objPkt = new ProbeObjectModDataPacket();
        parseObjectModData(objPkt, MovingObject.OBJECT_TYPE_PLAYER, (short) 11, 0, 0, (byte) 0, true,
                table("builderUid", "HACK", "note", "changed"), userConn, 0, null);
        objPkt.processServer(PacketTypes.PacketType.ObjectModData, userConn);
        checkEquals(label + " C7 ObjectModDataPacket 應轉發", 1, objPkt.relayCount);

        IsoGridSquare sqCont = square(215, 320, 0, table());
        IsoObject parentCont = worldObject(sqCont, table("builderUid", "U1", "note", "a"));
        ItemContainer cont = alloc(ItemContainer.class);
        cont.parent = parentCont;
        parentCont.container = cont;
        ProbeReceiveContainerModDataPacket contPkt = new ProbeReceiveContainerModDataPacket();
        parseReceiveContainerModData(contPkt, 215, 320, (byte) 0, (short) 0, (short) 0,
                table("builderUid", "HACK", "note", "b"), userConn);
        contPkt.processServer(PacketTypes.PacketType.ReceiveContainerModData, userConn);
        checkEquals(label + " C7 ReceiveContainerModDataPacket 應轉發", 1, contPkt.relayCount);

        UdpEngine oldEngine = GameServer.udpEngine;
        KahluaTable oldEnv = LuaManager.env;
        KahluaThread oldThread = LuaManager.thread;
        Field eventMapField = findField(LuaEventManager.class, "EventMap");
        eventMapField.setAccessible(true);
        HashMap<String, Event> eventMap = (HashMap<String, Event>) eventMapField.get(null);
        Event oldEvent = eventMap.get("onLoadModDataFromServer");
        Field queuedField = findField(LuaEventManager.class, "QueuedEvents");
        queuedField.setAccessible(true);
        ArrayList<?> queuedEvents = (ArrayList<?>) queuedField.get(null);
        int queuedBaseline = queuedEvents.size();

        try {
            AlwaysRelevantConn alwaysConn = alloc(AlwaysRelevantConn.class);
            // 與發包連線同 GUID，讓 processServer 跑完 isRelevantTo 後略過實際發包寫入
            alwaysConn.guid = userConn.getConnectedGUID();
            UdpEngine stubEngine = alloc(UdpEngine.class);
            ArrayList<UdpConnection> conns = new ArrayList<>();
            conns.add(alwaysConn);
            setField(stubEngine, "connections", conns);
            GameServer.udpEngine = stubEngine;

            LuaManager.env = table();
            LuaManager.thread = alloc(KahluaThread.class);
            Event ev = new Event("onLoadModDataFromServer", 0);
            ev.callbacks.add(alloc(LuaClosure.class));
            eventMap.put("onLoadModDataFromServer", ev);

            square(126, 456, 0, table("builderUid", "U1", "note", "a"));
            ReceiveModDataPacket sqPkt = sendReceiveModData(126, 456, (byte) 0,
                    table("builderUid", "HACK", "note", "b"), userConn);
            sqPkt.processServer(PacketTypes.PacketType.ReceiveModData, userConn);
            checkEquals(label + " C7 格子封包應觸發 Lua 事件", queuedBaseline + 1, queuedEvents.size());
            checkEquals(label + " C7 格子封包應呼叫 isRelevantTo", 1, alwaysConn.relevantChecks);
        } finally {
            GameServer.udpEngine = oldEngine;
            LuaManager.env = oldEnv;
            LuaManager.thread = oldThread;
            if (oldEvent == null) {
                eventMap.remove("onLoadModDataFromServer");
            } else {
                eventMap.put("onLoadModDataFromServer", oldEvent);
            }
            while (queuedEvents.size() > queuedBaseline) {
                queuedEvents.remove(queuedEvents.size() - 1);
            }
        }
    }

    /** 包一層在指定第 N 次 iterator() 拋例外的表；KahluaTableImpl 是 final，無法直接繼承。 */
    private static final class FailOnIteratorTable implements KahluaTable {
        private final KahluaTableImpl inner;
        private final int failOnCall;
        private final RuntimeException wipeError;
        private int iterCalls;

        FailOnIteratorTable(KahluaTable inner, int failOnCall) {
            this(inner, failOnCall, null);
        }

        FailOnIteratorTable(KahluaTable inner, int failOnCall, RuntimeException wipeError) {
            this.inner = (KahluaTableImpl) inner;
            this.failOnCall = failOnCall;
            this.wipeError = wipeError;
        }

        @Override
        public void setMetatable(KahluaTable metatable) {
            inner.setMetatable(metatable);
        }

        @Override
        public KahluaTable getMetatable() {
            return inner.getMetatable();
        }

        @Override
        public void rawset(Object key, Object value) {
            inner.rawset(key, value);
        }

        @Override
        public Object rawget(Object key) {
            return inner.rawget(key);
        }

        @Override
        public void rawset(int key, Object value) {
            inner.rawset(key, value);
        }

        @Override
        public Object rawget(int key) {
            return inner.rawget(key);
        }

        @Override
        public int len() {
            return inner.len();
        }

        @Override
        public KahluaTableIterator iterator() {
            if (++iterCalls == failOnCall) {
                throw new RuntimeException("<test> iterator failed #" + failOnCall);
            }
            return inner.iterator();
        }

        @Override
        public boolean isEmpty() {
            return inner.isEmpty();
        }

        @Override
        public void wipe() {
            // 僅外部（例如還原流程）直接呼叫 wipe() 時才觸發例外，inner.load 內部呼叫的 inner.wipe() 不受影響
            if (wipeError != null) {
                throw wipeError;
            }
            inner.wipe();
        }

        @Override
        public int size() {
            return inner.size();
        }

        @Override
        public void save(ByteBuffer output) {
            inner.save(output);
        }

        @Override
        public void load(ByteBuffer input, int worldVersion) {
            inner.load(input, worldVersion);
        }

        @Override
        public void save(DataOutputStream output) throws IOException {
            inner.save(output);
        }

        @Override
        public void load(DataInputStream input, int worldVersion) throws IOException {
            inner.load(input, worldVersion);
        }

        @Override
        public String getString(String string) {
            return inner.getString(string);
        }
    }

    public static final class ProbeObjectModDataPacket extends ObjectModDataPacket {
        int relayCount;

        @Override
        public void sendToRelativeClients(PacketTypes.PacketType packetType, UdpConnection excluded, float x, float y) {
            relayCount++;
        }
    }

    public static final class ProbeReceiveContainerModDataPacket extends ReceiveContainerModDataPacket {
        int relayCount;

        @Override
        public void sendToClients(PacketTypes.PacketType packetType, UdpConnection excluded) {
            relayCount++;
        }
    }

    public static final class AlwaysRelevantConn extends UdpConnection {
        int relevantChecks;
        long guid;

        AlwaysRelevantConn() {
            super(null, 0L, 0);
        }

        @Override
        public boolean isRelevantTo(float x, float y) {
            relevantChecks++;
            return true;
        }

        @Override
        public long getConnectedGUID() {
            return guid;
        }
    }

    private static final class ExplodingToString {
        @Override
        public String toString() {
            throw new RuntimeException("<test> value toString boom");
        }
    }

    private static IsoGridSquare square(int x, int y, int z, KahluaTable modData) throws Exception {
        IsoGridSquare sq = alloc(IsoGridSquare.class);
        sq.x = x;
        sq.y = y;
        sq.z = z;
        setField(sq, "objects", new ArrayList<IsoObject>());
        setField(sq, "movingObjects", new ArrayList<IsoMovingObject>());
        setField(sq, "table", modData);
        serverMap.squares.put(x + "," + y + "," + z, sq);
        return sq;
    }

    private static IsoObject worldObject(IsoGridSquare sq, KahluaTable modData) throws Exception {
        IsoObject obj = alloc(IsoObject.class);
        obj.square = sq;
        obj.table = modData;
        sq.getObjects().add(obj);
        return obj;
    }

    private static void setObjectTable(IsoObject obj, KahluaTable modData) throws Exception {
        setField(obj, "table", modData);
    }

    private static IsoPlayer player(short id, String name, float x, float y, float z) throws Exception {
        IsoPlayer p = alloc(IsoPlayer.class);
        p.onlineId = id;
        p.username = name;
        p.setX(x);
        p.setY(y);
        p.setZ(z);
        setField(p, "ecsComponentMap", new HashMap<>());
        return p;
    }

    private static IsoAnimal animal(short id, float x, float y, float z) throws Exception {
        IsoAnimal a = alloc(IsoAnimal.class);
        a.onlineId = id;
        a.setX(x);
        a.setY(y);
        a.setZ(z);
        setField(a, "ecsComponentMap", new HashMap<>());
        return a;
    }

    private static UdpConnection conn(IsoPlayer... players) throws Exception {
        UdpConnection c = alloc(UdpConnection.class);
        c.players = new IsoPlayer[4];
        System.arraycopy(players, 0, c.players, 0, players.length);
        return c;
    }

    private static UdpConnection adminConn(IsoPlayer... players) throws Exception {
        UdpConnection c = conn(players);
        Role role = new Role("admin");
        role.addCapability(Capability.UseDebugContextMenu);
        c.setRole(role);
        return c;
    }

    private static KahluaTable case1ServerTable() {
        return table(
                "builderUid", "U1",
                "builderOn", Boolean.TRUE,
                "note", "a",
                "movableData", table("builderEntry", "E1", "other", 1.0));
    }

    private static KahluaTable case1ClientTable() {
        return table(
                "builderUid", "HACK",
                "note", "b",
                "builderNew", 1.0,
                "KnoxPassHp", 999.0,
                "movableData", table("builderEntry", "X", "other", 2.0, "builderExtra", 7.0));
    }

    private static KahluaTable table(Object... kv) {
        KahluaTable t = new KahluaTableImpl(new LinkedHashMap<>());
        for (int i = 0; i < kv.length; i += 2) {
            t.rawset(kv[i], kv[i + 1]);
        }
        return t;
    }

    private static KahluaTable deepTable(int depth, String leafVal) {
        KahluaTable cur = table("leaf", leafVal);
        for (int i = 1; i < depth; i++) {
            cur = table("n", cur);
        }
        return cur;
    }

    /** 將 leaf 放在 differs 的指定深度索引（0 代表頂層保留鍵的值本身）。 */
    private static KahluaTable nestAt(int targetDepth, KahluaTable leaf) {
        KahluaTable cur = leaf;
        for (int i = 0; i < targetDepth; i++) {
            cur = table("n", cur);
        }
        return cur;
    }

    /** 用 iterator() 確認鍵存在於表自身（避免 rawget 退到 metatable）。 */
    private static boolean hasOwnKey(KahluaTable t, Object key) {
        KahluaTableIterator it = t.iterator();
        while (it.advance()) {
            if (key.equals(it.getKey())) {
                return true;
            }
        }
        return false;
    }

    private static ByteBuffer saveTable(KahluaTable t) {
        ByteBuffer bb = ByteBuffer.allocate(4096);
        ((KahluaTableImpl) t).save(bb);
        bb.flip();
        return bb;
    }

    private static int guardMode() throws Exception {
        Field f = Class.forName(GUARD).getDeclaredField("MODE");
        f.setAccessible(true);
        return f.getInt(null);
    }

    private static long[] counts() throws Exception {
        Method m = Class.forName(GUARD).getDeclaredMethod("countsForTest");
        m.setAccessible(true);
        return (long[]) m.invoke(null);
    }

    private static void guardLoad(KahluaTable t, ByteBuffer bb, int worldVersion) throws Exception {
        Method m = Class.forName(GUARD).getMethod("load", KahluaTable.class, ByteBuffer.class, int.class);
        m.invoke(null, t, bb, worldVersion);
    }

    private static boolean guardRelevant(UdpConnection c, float x, float y) throws Exception {
        Method m = Class.forName(GUARD).getMethod("relevant", UdpConnection.class, float.class, float.class);
        return (Boolean) m.invoke(null, c, x, y);
    }

    private static void resetLogWindows() throws Exception {
        Method m = Class.forName(GUARD).getDeclaredMethod("resetLogWindowsForTest");
        m.setAccessible(true);
        m.invoke(null);
    }

    private static long[][] packetStats() throws Exception {
        Method m = Class.forName(GUARD).getDeclaredMethod("packetStatsForTest");
        m.setAccessible(true);
        return (long[][]) m.invoke(null);
    }

    private static void rewindStats() throws Exception {
        Method m = Class.forName(GUARD).getDeclaredMethod("rewindStatsClockForTest");
        m.setAccessible(true);
        m.invoke(null);
    }

    private static List<String> statsRows(ByteArrayOutputStream log) {
        List<String> out = allRows(log);
        out.removeIf(x -> !x.contains(TAG + " stats "));
        return out;
    }

    private static ByteArrayOutputStream captureLog() {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        DebugType.General.setLogSeverity(LogSeverity.All);
        DebugLog.getInstance().setStdOut(buf);
        return buf;
    }

    private static List<String> allRows(ByteArrayOutputStream log) {
        List<String> out = new ArrayList<>();
        for (String line : log.toString(StandardCharsets.UTF_8).split("\\R")) {
            if (line.contains(TAG)) {
                out.add(line);
            }
        }
        return out;
    }

    private static List<String> eventRows(ByteArrayOutputStream log) {
        List<String> out = allRows(log);
        out.removeIf(x -> x.contains(" 首次生效 ") || x.contains(TAG + " stats "));
        return out;
    }

    private static List<String> newEventRows(ByteArrayOutputStream log, int beforeCount) {
        List<String> all = eventRows(log);
        return new ArrayList<>(all.subList(beforeCount, all.size()));
    }

    private static void assertCountDelta(String what, long[] before, long[] after,
            long add, long set, long del, long foreign, long exempt, long suppressed, long anomalies) {
        long[] want = {add, set, del, foreign, exempt, suppressed, anomalies};
        String[] names = {"add", "set", "del", "foreign", "exempt", "suppressed", "anomalies"};
        for (int i = 0; i < names.length; i++) {
            long got = after[i] - before[i];
            if (got != want[i]) {
                throw new AssertionError(what + " " + names[i] + " 增量不符: 期望 " + want[i] + "，實際 " + got);
            }
        }
    }

    private static void check(String what, boolean ok) {
        if (!ok) {
            throw new AssertionError(what);
        }
    }

    private static void checkEquals(String what, Object want, Object got) {
        if (want == null ? got != null : !want.equals(got)) {
            throw new AssertionError(what + " 不符: 期望 <" + dump(want) + ">，實際 <" + dump(got) + ">");
        }
    }

    private static String dump(Object v) {
        if (v == null) {
            return "null";
        }
        if (!(v instanceof KahluaTable t)) {
            return String.valueOf(v);
        }
        TreeMap<String, String> out = new TreeMap<>();
        KahluaTableIterator it = t.iterator();
        while (it.advance()) {
            out.put(String.valueOf(it.getKey()), dump(it.getValue()));
        }
        return out.toString();
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = findField(target.getClass(), name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static Field findField(Class<?> type, String name) throws Exception {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                return c.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                // 往父類別找
            }
        }
        throw new NoSuchFieldException(name);
    }

    @SuppressWarnings({"deprecation", "removal", "unchecked"})
    private static <T> T alloc(Class<T> type) throws Exception {
        Field theUnsafe = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        return (T) ((sun.misc.Unsafe) theUnsafe.get(null)).allocateInstance(type);
    }

    private ObjectModDataGuardTest() {
    }
}
