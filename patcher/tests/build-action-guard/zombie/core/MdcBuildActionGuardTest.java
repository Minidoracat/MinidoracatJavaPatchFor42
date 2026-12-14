package zombie.core;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;

import se.krka.kahlua.converter.KahluaConverterManager;
import se.krka.kahlua.integration.LuaCaller;
import se.krka.kahlua.integration.LuaReturn;
import se.krka.kahlua.j2se.KahluaTableImpl;
import se.krka.kahlua.vm.JavaFunction;
import se.krka.kahlua.vm.KahluaTable;
import se.krka.kahlua.vm.KahluaThread;
import zombie.Lua.LuaManager;
import zombie.characters.Capability;
import zombie.characters.IsoPlayer;
import zombie.characters.Role;
import zombie.core.network.ByteBufferReader;
import zombie.core.network.ByteBufferWriter;
import zombie.core.raknet.UdpConnection;
import zombie.debug.DebugLog;
import zombie.debug.DebugType;
import zombie.debug.LogSeverity;
import zombie.entity.components.spriteconfig.SpriteConfigManager;
import zombie.network.GameServer;
import zombie.network.PZNetKahluaTableImpl;
import zombie.network.PacketTypes;
import zombie.network.packets.BuildActionPacket;

/**
 * W76 建造類別白名單＋W77 建造距離（MdcBuildActionGuard）行為驗證。走 dist 內手術後的真 {@code BuildAction.parse}：
 * 真 wire（Action 標頭、座標、sprite、{@code PZNetKahluaTableImpl.save} 的 Type／Arguments），Lua 環境換成最小替身
 * （{@code LuaManager.env} 放原版 derive 形狀的類別表、建構子是計次的 JavaFunction、{@code LuaManager.caller} 計次）。
 * 拒絕的請求再跑原版 {@code processServer}，驗客戶端收到 Reject。argv：{@code both}／{@code type-off}／{@code range-off}，自驗旗標。
 */
public final class MdcBuildActionGuardTest {

    private static final String TAG = "[MinidoracatJavaPatch][BuildActionGuard]";
    private static final short OWNER_ID = 3;
    private static final short ADMIN_ID = 4;
    private static final short EDGE_ID = 5;      // 站在格線上：最遠一格恰 8 格（站在格中央時距離都是 .5）
    private static final short LOW_ID = 6;       // 在地下爬梯：z 帶小數
    private static final KahluaTable MADE = new KahluaTableImpl(new LinkedHashMap<>());
    /** DebugLog 初始化後會把 System.out 換成自己的 log stream（擷取 log 時一起被收走）：結果行寫到原本的 stdout。 */
    private static final java.io.PrintStream OUT = System.out;

    private static int failed;
    private static int ctorCalls;

    public static void main(String[] args) throws Exception {
        String mode = args.length > 0 ? args[0] : "both";
        boolean wantType = !"type-off".equals(mode);
        boolean wantRange = !"range-off".equals(mode);
        expect("自驗：argv=" + mode + " 與實際旗標相符（type=" + MdcBuildActionGuard.TYPE_CHECK
                        + " range=" + MdcBuildActionGuard.RANGE_CHECK + "）",
                MdcBuildActionGuard.TYPE_CHECK == wantType && MdcBuildActionGuard.RANGE_CHECK == wantRange);

        GameServer.server = true;
        LuaManager.env = table();
        LuaManager.caller = new CountingCaller();
        KahluaTable base = classTable("ISBaseObject", null);
        KahluaTable building = classTable("ISBuildingObject", base);
        classTable("ISWoodenWall", building);
        KahluaTable isoEntity = classTable("ISBuildIsoEntity", building);   // B42 建造選單：建構參數帶 ObjectInfo
        classTable("MdcTestGateEntity", isoEntity);      // MOD 子類：自己的 new，參數順序不可知
        KahluaTable cursor = classTable("ISPickCharacterCursor", building);
        classTable("ISAnimalPickMateCursor", cursor);   // 原版唯一的二層 derive
        classTable("ISUIElement", base);                 // 有 new、但不是建造類別
        KahluaTable loopA = classTable("LoopA", null);
        KahluaTable loopB = classTable("LoopB", loopA);
        loopA.setMetatable(loopB);                       // metatable 循環：不能無限迴圈
        loopA.rawset("SuperType", loopB);                // 42.23 getLuaClassDerivedFrom 走 SuperType（32 步上限）
        // 偽造 SuperType 指向 ISBuildingObject 但 metatable 不繼承（繞過 42.23 getLuaClassDerivedFrom，W76 仍須擋）
        KahluaTable spoofedSuper = classTable("SpoofedSuper", base);
        spoofedSuper.rawset("SuperType", building);

        IsoPlayer owner = player(OWNER_ID, "builder", 100.5F, 200.5F, 0.0F, false);
        IsoPlayer admin = player(ADMIN_ID, "admin", 100.5F, 200.5F, 0.0F, true);
        player(EDGE_ID, "edge", 100.0F, 200.0F, 0.0F, false);
        player(LOW_ID, "low", 100.5F, 200.5F, -2.5F, false);
        ByteArrayOutputStream log = captureLog();

        // ---- 正常建造（兩個開關都不擋）----
        expectBuilt("原版類別、玩家旁邊（相鄰格）", OWNER_ID, "ISWoodenWall", 101, 200, 0);
        expectBuilt("二層 derive（ISAnimalPickMateCursor → ISPickCharacterCursor → ISBuildingObject）",
                OWNER_ID, "ISAnimalPickMateCursor", 100, 200, 0);
        expectBuilt("4 格寬雙門的原點格（每軸差 5 格上下）", OWNER_ID, "ISWoodenWall", 105, 195, 0);
        expectBuilt("每軸差恰 8 格（邊界）", OWNER_ID, "ISWoodenWall", 108.5F, 192.5F, 0);
        expectBuilt("樓層差 1（爬梯時游標 z 與伺服器 z 差一層）", OWNER_ID, "ISWoodenWall", 100, 200, 1);
        expectBuilt("封包 z 帶小數 1.9：引擎建在取整後的 1 層，照樓層差 1 算", OWNER_ID, "ISWoodenWall", 100, 200, 1.9F);

        // ---- W76：類別不是 ISBuildingObject 子類 ----
        // 42.23 原版已先以 getLuaClassDerivedFrom 攔下非 ISBuildingObject／循環／含點號字串（不到 protectedCall），
        // 但放過 ISBuildingObject 本身（hop 0）與只偽造 SuperType 的表，仍由 W76 擋下。
        long type0 = MdcBuildActionGuard.typeRefusedForTest();
        expectVanillaTypeBlocked("有 new 的非建造全域（ISUIElement）", "ISUIElement");
        expectTypeCase(wantType, "ISBuildingObject 本身（不是子類）", "ISBuildingObject");
        expectTypeCase(wantType, "偽造 SuperType 但 metatable 非子類（SpoofedSuper）", "SpoofedSuper");
        expectVanillaTypeBlocked("SuperType 循環的全域表", "LoopA");
        expectVanillaTypeBlocked("不存在的全域（Type 亂填、含點號）", "ISWoodenWall.SuperType");
        if (wantType) {
            expect("W76 計數恰 +2（ISBuildingObject 本身＋偽造 SuperType）", MdcBuildActionGuard.typeRefusedForTest() == type0 + 2);
            expect("W76 log：refused reason=type 帶客戶端給的 Type",
                    rows(log).stream().anyMatch(r -> r.contains(TAG + " refused reason=type type=ISBuildingObject object=? sprite=carpentry_01_24 owner=3:builder")));
        } else {
            expect("type-off：零計數", MdcBuildActionGuard.typeRefusedForTest() == type0);
        }

        // ---- W77：位置離 owner 太遠 ----
        long range0 = MdcBuildActionGuard.rangeRefusedForTest();
        expectRangeCase(wantRange, "x 差 9 格", OWNER_ID, 109.5F, 200, 0);
        expectRangeCase(wantRange, "y 差 9 格（另一軸）", OWNER_ID, 100, 191.5F, 0);
        expectRangeCase(wantRange, "遠處（地圖另一頭）", OWNER_ID, 9000, 9000, 0);
        expectRangeCase(wantRange, "樓層差 2", OWNER_ID, 100, 200, 2);
        expectRangeCase(wantRange, "封包 z −1.49：差 1.49 但格子在時引擎建在取整後的 −2 層", OWNER_ID, 100, 200, -1.49F);
        expectRangeCase(wantRange, "座標 NaN", OWNER_ID, Float.NaN, 200, 0);
        if (wantRange) {
            expect("W77 計數恰 +6", MdcBuildActionGuard.rangeRefusedForTest() == range0 + 6);
            expect("W77 log：refused reason=range 帶建造物、sprite、owner 位置與目標",
                    rows(log).stream().anyMatch(r -> r.contains(TAG + " refused reason=range type=ISWoodenWall object=? sprite=carpentry_01_24 owner=3:builder"
                            + " at=100.5,200.5,0.0 target=109.5,200.0,0.0 footprint=- typeRefused=")));
        } else {
            expect("range-off：零計數", MdcBuildActionGuard.rangeRefusedForTest() == range0);
        }

        // ---- W77 拒絕行的 object=／sprite=：ObjectInfo 由伺服器以 wire 上的名字查表還原；sprite 是客戶端任意字串 ----
        long range1 = MdcBuildActionGuard.rangeRefusedForTest();
        String entity = "ES_Makeshift_Electric_Blower_Forge_II";   // 原版最長的 entity 名（37 字，超過舊上限 32）
        BuildActionPacket far = expectRangeCase(wantRange, "B42 建造選單的實體（建構參數帶 ObjectInfo）、x 差 9 格", OWNER_ID,
                "ISBuildIsoEntity", "carpentry_01_24", objectInfo(entity), 109.5F, 200, 0);
        expectRangeCase(wantRange, "sprite 帶換行、欄位分隔符、雙向顯示控制字元、不換行空白與補充平面格式字元、超過 64 字", OWNER_ID,
                "ISWoodenWall", "evil\n[FAKE] x\u202E\u00A0\uDB40\uDC7F" + "y".repeat(80), null, 9000, 9000, 0);
        if (wantRange) {
            expect("W77 計數再 +2", MdcBuildActionGuard.rangeRefusedForTest() == range1 + 2);
            expect("W77 log：object= 是 ObjectInfo 的名字（37 字不截斷）",
                    rows(log).stream().anyMatch(r -> r.contains(TAG + " refused reason=range type=ISBuildIsoEntity object=" + entity
                            + " sprite=carpentry_01_24 owner=3:builder")));
            String cleaned = "evil__FAKE__x___" + "y".repeat(48) + "...";
            expect("W77 log：sprite 清洗（雙向顯示控制、不換行空白、補充平面格式字元各換一個底線）、保留前 64 字再接 ...，一行沒被拆開",
                    rows(log).stream().anyMatch(r -> r.contains(" object=? sprite=" + cleaned + " owner=3:builder at="))
                            && log.toString(StandardCharsets.UTF_8).lines().noneMatch(l -> l.contains("[FAKE]") || l.indexOf('\u202E') >= 0
                                    || l.indexOf('\u00A0') >= 0 || l.indexOf('\uDB40') >= 0));
            expectReject("帶 ObjectInfo 的遠距請求", far);
        } else {
            expect("range-off：零計數", MdcBuildActionGuard.rangeRefusedForTest() == range1);
        }
        long cheat0 = MdcBuildActionGuard.cheatExemptForTest();
        expectBuilt("role 有 UseBuildCheat 的管理員遠距建造（作弊建造跳過走路）", ADMIN_ID, "ISWoodenWall", 9000, 9000, 0);
        expect("管理員豁免計數（range-off 時不走到判斷）",
                MdcBuildActionGuard.cheatExemptForTest() == cheat0 + (wantRange ? 1 : 0));

        // ---- W77 多格物件：原點不過時，伺服器會建的 face 有一格在玩家每軸 8 格內就放行（玩家在 100.5,200.5,0）----
        SpriteConfigManager.ObjectInfo gate = objectInfo("MdcTestGate11");          // 11 格大門：北一排、西一列
        face(gate, "n", 11, 1, "S".repeat(11));
        face(gate, "w", 1, 11, "S".repeat(11));
        SpriteConfigManager.ObjectInfo slide = objectInfo("MdcTestSlide14");
        face(slide, "n", 14, 1, "S".repeat(14));
        SpriteConfigManager.ObjectInfo northOnly = objectInfo("MdcTestNorthOnly");
        face(northOnly, "n", 11, 1, "S".repeat(11));
        SpriteConfigManager.ObjectInfo blockingEnd = objectInfo("MdcTestBlockingEnd");   // 最後一格是擋路的空格：算占用
        face(blockingEnd, "n", 11, 1, "SSSSS.....B");
        SpriteConfigManager.ObjectInfo sparse = objectInfo("MdcTestSparse");             // 後 6 格是不擋路的空格：不算占用
        face(sparse, "n", 11, 1, "SSSSS......");
        SpriteConfigManager.ObjectInfo single = objectInfo("MdcTestSingle");             // 1×1：照舊只量原點
        face(single, "n", 1, 1, "S");
        SpriteConfigManager.ObjectInfo noFace = objectInfo("MdcTestNoFace");
        withFaces(noFace);
        SpriteConfigManager.ObjectInfo broken = objectInfo("MdcTestBroken");             // faces 是 null：getFace 拋 NPE
        SpriteConfigManager.ObjectInfo torn = objectInfo("MdcTestTorn");                 // 取得到 face，逐格時拋例外
        face(torn, "n", 11, 1, "S".repeat(11));
        Field cells = SpriteConfigManager.FaceInfo.class.getDeclaredField("tileInfos");
        cells.setAccessible(true);
        ((Object[][]) cells.get(torn.getFace(0)))[0][2] = null;                          // 第 3 格那一列不見：getTileInfo(2,0,0) 拋 NPE
        SpriteConfigManager.ObjectInfo southEast = objectInfo("MdcTestSE");              // 只有南、東兩面：nSprite 3／4 不會轉到別面
        face(southEast, "s", 11, 1, "S".repeat(11));
        face(southEast, "e", 1, 11, "S".repeat(11));
        long fp0 = MdcBuildActionGuard.footprintOkForTest();
        long cheat1 = MdcBuildActionGuard.cheatExemptForTest();
        expectFootprint(wantRange, true, "11 格大門朝北（nSprite=2）、原點 x 差 10.5、第 4 格起在 8 格內", OWNER_ID, "ISBuildIsoEntity", gate, 2.0, 90, 200, 0);
        expectFootprint(wantRange, true, "14 格滑門、原點 x 差 13.5、最後一格差 0.5", OWNER_ID, "ISBuildIsoEntity", slide, 2.0, 87, 200, 0);
        expectFootprint(wantRange, true, "11 格大門朝西（nSprite=1）、原點 y 差 10.5（西 face 往 y 排）", OWNER_ID, "ISBuildIsoEntity", gate, 1.0, 100, 190, 0);
        expectFootprint(wantRange, true, "最遠一格每軸差恰 8 格（邊界；玩家站在格線上）", EDGE_ID, "ISBuildIsoEntity", gate, 2.0, 82, 200, 0);
        expectFootprint(wantRange, true, "朝南（nSprite=4）往 x 排、原點 x 差 10.5", OWNER_ID, "ISBuildIsoEntity", southEast, 4.0, 90, 200, 0);
        expectFootprint(wantRange, true, "朝東（nSprite=3）往 y 排、原點 y 差 10.5", OWNER_ID, "ISBuildIsoEntity", southEast, 3.0, 100, 190, 0);
        expectFootprint(wantRange, true, "nSprite=1（西）但只有北 face：照原版 getFace 轉到北", OWNER_ID, "ISBuildIsoEntity", northOnly, 1.0, 90, 200, 0);
        expectFootprint(wantRange, true, "最後一格是擋路的空格（原版 getOccupiedTiles 算占用）", OWNER_ID, "ISBuildIsoEntity", blockingEnd, 2.0, 85, 200, 0);
        expect("占用格放行計數" + (wantRange ? "恰 +8" : "不變（range-off 不走到判斷）"),
                MdcBuildActionGuard.footprintOkForTest() == fp0 + (wantRange ? 8 : 0));
        long fp1 = MdcBuildActionGuard.footprintOkForTest();
        expectFootprint(wantRange, true, "大門的原點就在 8 格內", OWNER_ID, "ISBuildIsoEntity", gate, 2.0, 95, 200, 0);
        expectFootprint(wantRange, true, "管理員遠距建造大門", ADMIN_ID, "ISBuildIsoEntity", gate, 2.0, 9000, 9000, 0);
        expect("原點在 8 格內、管理員豁免都不算占用格放行；管理員豁免計數" + (wantRange ? "恰 +1" : "不變"),
                MdcBuildActionGuard.footprintOkForTest() == fp1
                && MdcBuildActionGuard.cheatExemptForTest() == cheat1 + (wantRange ? 1 : 0));

        // 拒絕行每 10 秒最多 20 行：要看 log 的七筆放前面（前面已用掉 12 行）
        long range2 = MdcBuildActionGuard.rangeRefusedForTest();
        long anomalies0 = MdcBuildActionGuard.anomaliesForTest();
        BuildActionPacket nearGate = expectFootprint(wantRange, false, "大門最近一格每軸差 8.5 格", OWNER_ID, "ISBuildIsoEntity", gate, 2.0, 82, 200, 0);
        expectFootprint(wantRange, false, "nSprite=3（東）沒有東、南 face，照原版轉到西：西 face 往 y 排，x 差 10.5", OWNER_ID, "ISBuildIsoEntity", gate, 3.0, 90, 200, 0);
        expectFootprint(wantRange, false, "nSprite=5（原版送出前已正規化成 1–4）：只量原點", OWNER_ID, "ISBuildIsoEntity", gate, 5.0, 90, 200, 0);
        expectFootprint(wantRange, false, "ObjectInfo 的 faces 是 null（算占用格時拋例外）：只量原點", OWNER_ID, "ISBuildIsoEntity", broken, 2.0, 90, 200, 0);
        expectFootprint(wantRange, false, "朝南（nSprite=4）往 x 排：原點 y 差 10.5，每格 y 都差 10.5", OWNER_ID, "ISBuildIsoEntity", southEast, 4.0, 100, 190, 0);
        expectFootprint(wantRange, false, "朝東（nSprite=3）往 y 排：原點 x 差 10.5，每格 x 都差 10.5", OWNER_ID, "ISBuildIsoEntity", southEast, 3.0, 90, 200, 0);
        expectFootprint(wantRange, false, "取得到 face、逐格時拋例外（格陣列缺一列）：只量原點", OWNER_ID, "ISBuildIsoEntity", torn, 2.0, 90, 200, 0);
        expect("算占用格時的例外（faces 是 null、格陣列缺一列）計 anomalies " + (wantRange ? "恰 +2" : "不變") + "、不 fail-open",
                MdcBuildActionGuard.anomaliesForTest() == anomalies0 + (wantRange ? 2 : 0));
        expectFootprint(wantRange, false, "原點帶小數 82.5：引擎取整到 82，最遠一格差 8.5", OWNER_ID, "ISBuildIsoEntity", gate, 2.0, 82.5F, 200, 0);
        expectFootprint(wantRange, false, "朝北大門、原點 x 差 5.5 在內，但每格 y 都差 10.5", OWNER_ID, "ISBuildIsoEntity", gate, 2.0, 95, 190, 0);
        expectFootprint(wantRange, false, "原點在玩家 +x 側 9.5 格（大門往 +x 延伸，更遠）", OWNER_ID, "ISBuildIsoEntity", gate, 2.0, 110, 200, 0);
        expectFootprint(wantRange, false, "近端 5 格有 sprite、其餘是不擋路的空格（不算占用）", OWNER_ID, "ISBuildIsoEntity", sparse, 2.0, 85, 200, 0);
        expectFootprint(wantRange, false, "挨著大門但樓層差 2（樓層只比原點）", OWNER_ID, "ISBuildIsoEntity", gate, 2.0, 90, 200, 2);
        expectFootprint(wantRange, false, "nSprite=1.5：只量原點", OWNER_ID, "ISBuildIsoEntity", gate, 1.5, 90, 200, 0);
        expectFootprint(wantRange, false, "nSprite 是整數型別（原版 Lua 數字一律 Double）：只量原點", OWNER_ID, "ISBuildIsoEntity", gate, 2, 90, 200, 0);
        expectFootprint(wantRange, false, "少了 nSprite 參數：只量原點", OWNER_ID, "ISBuildIsoEntity", gate, null, 90, 200, 0);
        expectFootprint(wantRange, false, "ISBuildIsoEntity 的子類帶同樣參數：只量原點", OWNER_ID, "MdcTestGateEntity", gate, 2.0, 90, 200, 0);
        expectFootprint(wantRange, false, "ISWoodenWall 帶同樣參數：只量原點", OWNER_ID, "ISWoodenWall", gate, 2.0, 90, 200, 0);
        expectFootprint(wantRange, false, "ObjectInfo 沒有任何 face：只量原點", OWNER_ID, "ISBuildIsoEntity", noFace, 2.0, 90, 200, 0);
        expectFootprint(wantRange, false, "單格物件、原點帶小數 x 差 8.3（取整後 7.5 也不放寬）：只量原點", OWNER_ID, "ISBuildIsoEntity", single, 2.0, 108.8F, 200, 0);
        expectFootprint(wantRange, false, "大門、座標 NaN", OWNER_ID, "ISBuildIsoEntity", gate, 2.0, Float.NaN, 200, 0);
        if (wantRange) {
            String at = TAG + " refused reason=range type=ISBuildIsoEntity object=";
            String who = " sprite=carpentry_01_24 owner=3:builder at=100.5,200.5,0.0 target=";
            expect("W77 計數恰 +20", MdcBuildActionGuard.rangeRefusedForTest() == range2 + 20);
            expect("W77 log：footprint= 是伺服器會建的 face 與大小，footprintOk= 是占用格放行累計",
                    rows(log).stream().anyMatch(r -> r.contains(at + "MdcTestGate11" + who + "82.0,200.0,0.0 footprint=n:11x1x1 typeRefused=")
                            && r.contains(" footprintOk=" + MdcBuildActionGuard.footprintOkForTest() + " ")));
            expect("W77 log：nSprite=3 轉到西 face",
                    rows(log).stream().anyMatch(r -> r.contains(at + "MdcTestGate11" + who + "90.0,200.0,0.0 footprint=w:1x11x1 ")));
            expect("W77 log：只量原點時 footprint=-",
                    rows(log).stream().anyMatch(r -> r.contains(at + "MdcTestGate11" + who + "90.0,200.0,0.0 footprint=- ")));
            expect("W77 log：nSprite=4 是南 face、nSprite=3 是東 face",
                    rows(log).stream().anyMatch(r -> r.contains(at + "MdcTestSE" + who + "100.0,190.0,0.0 footprint=s:11x1x1 "))
                            && rows(log).stream().anyMatch(r -> r.contains(at + "MdcTestSE" + who + "90.0,200.0,0.0 footprint=e:1x11x1 ")));
            expect("W77 log：算占用格時拋例外 footprint=error（取 face 時與逐格時）",
                    rows(log).stream().anyMatch(r -> r.contains(at + "MdcTestBroken" + who + "90.0,200.0,0.0 footprint=error "))
                            && rows(log).stream().anyMatch(r -> r.contains(at + "MdcTestTorn" + who + "90.0,200.0,0.0 footprint=error ")));
            expectReject("挨著大門但最近一格不在 8 格內", nearGate);
        } else {
            expect("range-off：零計數", MdcBuildActionGuard.rangeRefusedForTest() == range2);
        }

        // ---- W77 樓層：玩家 z 帶小數（地下爬梯）、目標是負的小數 z（放在 log 限流之後，只看計數）----
        long range3 = MdcBuildActionGuard.rangeRefusedForTest();
        expectBuilt("玩家 z −2.5、目標整數 −1：差恰 1.5（玩家 z 不取整）", LOW_ID, "ISWoodenWall", 100, 200, -1);
        expectBuilt("玩家 z −2.5、封包 z −2.25：取整的 −3 與向零截斷的 −2 層都差 0.5", LOW_ID, "ISWoodenWall", 100, 200, -2.25F);
        expectRangeCase(wantRange, "玩家 z −2.5、封包 z −0.9：取整的 −1 層差 1.5，但那格不存在時在向零截斷的 0 層建新格、差 2.5", LOW_ID, 100, 200, -0.9F);
        expectRangeCase(wantRange, "只有 z 是 NaN", OWNER_ID, 100, 200, Float.NaN);
        expect("W77 樓層計數" + (wantRange ? "恰 +2" : "不變"), MdcBuildActionGuard.rangeRefusedForTest() == range3 + (wantRange ? 2 : 0));

        // ---- 拒絕後原版 processServer 回 Reject（客戶端不卡）----
        if (wantType) {
            expectReject("ISBuildingObject 本身", parse(OWNER_ID, "ISBuildingObject", 100, 200, 0));
        }

        // ---- 上下文 ----
        expect("parse 結束後上下文已清（protectedCall 取用即清）", !MdcBuildActionGuard.parseBoundForTest());
        Object fn = LuaManager.getFunctionObject("ISUIElement.new");
        int before = ctorCalls;
        MdcBuildActionGuard.protectedCall(LuaManager.caller, null, fn, new Object[]{LuaManager.get("ISUIElement")});
        expect("沒有 parse 上下文（不是從 BuildAction.parse 來）：照原版呼叫", ctorCalls == before + 1);
        GameServer.server = false;
        int beforeClient = ctorCalls;
        parse(OWNER_ID, "ISWoodenWall", 9000, 9000, 0);
        expect("非伺服器：照原版呼叫（不檢查距離）", ctorCalls == beforeClient + 1);
        GameServer.server = true;
        expect("anomalies 只有算占用格時拋例外的兩筆", MdcBuildActionGuard.anomaliesForTest() == (wantRange ? 2 : 0));

        if (failed > 0) {
            OUT.println("build-action-guard FAIL " + failed + " 項");
            System.exit(1);
        }
        OUT.println("build-action-guard OK mode=" + mode);
    }

    private static void expectBuilt(String what, short who, String type, float x, float y, float z) {
        int before = ctorCalls;
        BuildActionPacket p = parse(who, type, x, y, z);
        expect("照常建造：" + what + "（建構子恰 1 次、item 建立）", ctorCalls == before + 1 && p.item == MADE);
    }

    private static void expectVanillaTypeBlocked(String what, String type) {
        int before = ctorCalls;
        BuildActionPacket p = parse(OWNER_ID, type, 100, 200, 0);
        expect("42.23 原版早退：" + what + "（不呼叫建構子、item=null）", ctorCalls == before && p.item == null);
    }

    private static void expectTypeCase(boolean typeCheck, String what, String type) {
        int before = ctorCalls;
        BuildActionPacket p = parse(OWNER_ID, type, 100, 200, 0);
        if (typeCheck) {
            expect("W76 拒絕：" + what + "（不呼叫建構子、item=null）", ctorCalls == before && p.item == null);
        } else {
            expect("type-off：檢查關閉，" + what + " 照原版呼叫建構子", ctorCalls == before + 1 && p.item == MADE);
        }
    }

    private static BuildActionPacket expectRangeCase(boolean rangeCheck, String what, short who, float x, float y, float z) {
        return expectRangeCase(rangeCheck, what, who, "ISWoodenWall", "carpentry_01_24", null, x, y, z);
    }

    private static BuildActionPacket expectRangeCase(boolean rangeCheck, String what, short who, String type, String sprite,
            SpriteConfigManager.ObjectInfo info, float x, float y, float z) {
        int before = ctorCalls;
        BuildActionPacket p = parse(who, type, sprite, info, x, y, z);
        if (rangeCheck) {
            expect("W77 拒絕：" + what + "（不呼叫建構子、item=null）", ctorCalls == before && p.item == null);
        } else {
            expect("range-off：檢查關閉，" + what + " 照原版呼叫建構子", ctorCalls == before + 1 && p.item == MADE);
        }
        return p;
    }

    /** 拒絕的請求跑原版 processServer：恰送 1 包 Reject 給送封包的人。 */
    private static void expectReject(String what, BuildActionPacket p) throws Exception {
        CaptureConnection connection = captureConnection();
        p.processServer(PacketTypes.PacketType.BuildAction, connection);
        byte[] wire = connection.packets.size() == 1 ? connection.packets.get(0) : new byte[0];
        ByteBufferReader received = new ByteBufferReader(ByteBuffer.wrap(wire));
        boolean ok = wire.length > 3
                && received.getByte() == (byte) 134
                && received.getShort() == PacketTypes.PacketType.BuildAction.getId()
                && received.getByte() == 7
                && received.getEnum(Transaction.TransactionState.class) == Transaction.TransactionState.Reject
                && received.getShort() == OWNER_ID;
        expect("拒絕的請求（" + what + "）：原版 processServer 恰送 1 包 Reject 給送封包的人", ok);
    }

    private static BuildActionPacket parse(short who, String type, float x, float y, float z) {
        return parse(who, type, "carpentry_01_24", (SpriteConfigManager.ObjectInfo) null, x, y, z);
    }

    /** 舊式建造的參數（sprite、northSprite）；{@code info} 非 null 時放在參數最後。 */
    private static BuildActionPacket parse(short who, String type, String sprite, SpriteConfigManager.ObjectInfo info,
            float x, float y, float z) {
        PZNetKahluaTableImpl arguments = new PZNetKahluaTableImpl(new LinkedHashMap<>());
        arguments.rawset("sprite", "carpentry_01_24");
        arguments.rawset("northSprite", "carpentry_01_25");
        if (info != null) {
            arguments.rawset("objectInfo", info);                       // wire 上是名字，伺服器以 GetObjectInfo 還原
        }
        return parse(who, type, sprite, arguments, x, y, z);
    }

    /** {@code ISBuildIsoEntity:new(character, objectInfo, nSprite)} 的參數；{@code nSprite} 為 null 時不帶（參數少一個）。 */
    private static BuildActionPacket expectFootprint(boolean rangeCheck, boolean built, String what, short who, String type,
            SpriteConfigManager.ObjectInfo info, Object nSprite, float x, float y, float z) {
        PZNetKahluaTableImpl arguments = new PZNetKahluaTableImpl(new LinkedHashMap<>());
        arguments.rawset("character", "builder");                       // helper 不看這個參數
        arguments.rawset("objectInfo", info);
        if (nSprite != null) {
            arguments.rawset("nSprite", nSprite);
        }
        int before = ctorCalls;
        BuildActionPacket p = parse(who, type, "carpentry_01_24", arguments, x, y, z);
        if (!rangeCheck) {
            expect("range-off：檢查關閉，" + what + " 照原版呼叫建構子", ctorCalls == before + 1 && p.item == MADE);
        } else if (built) {
            expect("照常建造：" + what + "（建構子恰 1 次、item 建立）", ctorCalls == before + 1 && p.item == MADE);
        } else {
            expect("W77 拒絕：" + what + "（不呼叫建構子、item=null）", ctorCalls == before && p.item == null);
        }
        return p;
    }

    /** 客戶端 {@code createBuildAction} 送出的 Request：Action 標頭＋座標＋sprite＋Type／Arguments 表。 */
    private static BuildActionPacket parse(short who, String type, String sprite, PZNetKahluaTableImpl arguments,
            float x, float y, float z) {
        ByteBuffer bb = ByteBuffer.allocate(1024);
        bb.put((byte) 7);                                               // Action.id
        bb.put((byte) Transaction.TransactionState.Request.ordinal());  // Action.state
        bb.putShort((short) 0);                                         // ConnectionPlayer：本連線的玩家 index（42.22）
        bb.putFloat(x);
        bb.putFloat(y);
        bb.putFloat(z);
        bb.put((byte) 1);                                               // north
        putUTF(bb, sprite);
        PZNetKahluaTableImpl item = new PZNetKahluaTableImpl(new LinkedHashMap<>());
        item.rawset("Type", type);
        item.rawset("Arguments", arguments);
        item.save(bb);
        bb.flip();
        BuildActionPacket p = new BuildActionPacket();
        p.parse(new ByteBufferReader(bb), connectionOf(who));
        return p;
    }

    /** Unsafe 配置的 ObjectInfo（只設 groupName＝{@code getName()}），登記進 {@code SpriteConfigManager.objectInfos} 讓 wire 還原得到。 */
    @SuppressWarnings("unchecked")
    private static SpriteConfigManager.ObjectInfo objectInfo(String name) throws Exception {
        SpriteConfigManager.ObjectInfo info = alloc(SpriteConfigManager.ObjectInfo.class);
        Field groupName = SpriteConfigManager.ObjectInfo.class.getDeclaredField("groupName");
        groupName.setAccessible(true);
        groupName.set(info, name);
        Field infos = SpriteConfigManager.class.getDeclaredField("objectInfos");
        infos.setAccessible(true);
        ((HashMap<String, SpriteConfigManager.ObjectInfo>) infos.get(null)).put(name, info);
        return info;
    }

    /**
     * 給 ObjectInfo 加一個 face，照 SpriteConfigManager 載入腳本的順序呼叫原版私有方法（CreateFace → CreateTile／CreateEmpty → ensureTileInfos）。
     * {@code tiles} 依 x 再 y 排：S＝有 sprite、B＝擋路的空格、.＝留給 ensureTileInfos 補成不擋路的空格。
     */
    private static void face(SpriteConfigManager.ObjectInfo info, String name, int width, int height, String tiles) throws Exception {
        withFaces(info);
        Method create = SpriteConfigManager.ObjectInfo.class.getDeclaredMethod("CreateFace", String.class, int.class, int.class, int.class);
        Method tile = SpriteConfigManager.FaceInfo.class.getDeclaredMethod("CreateTile", String.class, int.class, int.class, int.class, boolean.class);
        Method empty = SpriteConfigManager.FaceInfo.class.getDeclaredMethod("CreateEmpty", boolean.class, int.class, int.class, int.class);
        Method seal = SpriteConfigManager.FaceInfo.class.getDeclaredMethod("ensureTileInfos");
        create.setAccessible(true);
        tile.setAccessible(true);
        empty.setAccessible(true);
        seal.setAccessible(true);
        Object face = create.invoke(info, name, width, height, 1);
        for (int x = 0; x < width; x++) {
            for (int y = 0; y < height; y++) {
                char c = tiles.charAt(x * height + y);
                if (c == 'S') {
                    tile.invoke(face, name + "_" + x + "_" + y, x, y, 0, false);
                } else if (c == 'B') {
                    empty.invoke(face, true, x, y, 0);
                }
            }
        }
        seal.invoke(face);
    }

    /** Unsafe 配置的 ObjectInfo 沒跑欄位初始化：faces 補成原版的 6 格空陣列。 */
    private static void withFaces(SpriteConfigManager.ObjectInfo info) throws Exception {
        Field faces = SpriteConfigManager.ObjectInfo.class.getDeclaredField("faces");
        faces.setAccessible(true);
        if (faces.get(info) == null) {
            faces.set(info, new SpriteConfigManager.FaceInfo[6]);
        }
    }

    /** 送封包的連線：slot 0 是 {@code who}（42.22 伺服器只從送出的連線解析玩家）。 */
    private static UdpConnection connectionOf(short who) {
        try {
            UdpConnection c = alloc(UdpConnection.class);
            c.players = new IsoPlayer[4];
            c.players[0] = GameServer.IDToPlayerMap.get(who);
            return c;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 原版 {@code ISBaseObject:derive} 的形狀：類別表的 metatable 是父類別，{@code Type} 與全域名相同；每個類別有計次的 new。 */
    private static KahluaTable classTable(String name, KahluaTable parent) {
        KahluaTable t = table();
        t.rawset("Type", name);
        t.rawset("new", (JavaFunction) (frame, n) -> 0);
        if (parent != null) {
            t.setMetatable(parent);
            t.rawset("SuperType", parent);
        }
        LuaManager.env.rawset(name, t);
        return t;
    }

    private static IsoPlayer player(short id, String name, float x, float y, float z, boolean buildCheat) throws Exception {
        IsoPlayer p = alloc(IsoPlayer.class);
        p.onlineId = id;
        p.username = name;
        p.setX(x);
        p.setY(y);
        p.setZ(z);
        Field ecs = findField(p.getClass(), "ecsComponentMap");
        ecs.setAccessible(true);
        ecs.set(p, new HashMap<>());
        if (buildCheat) {
            Role role = new Role("mdc-test-admin");
            role.addCapability(Capability.UseBuildCheat);
            p.role = role;
        }
        GameServer.IDToPlayerMap.put(id, p);
        return p;
    }

    /** {@code <Type>.new} 的替身：計次並回固定 table（原版 protectedCall 成功＝LuaSuccess）。 */
    private static final class CountingCaller extends LuaCaller {
        CountingCaller() {
            super(new KahluaConverterManager());
        }

        @Override
        public LuaReturn protectedCall(KahluaThread thread, Object fn, Object... args) {
            ctorCalls++;
            return LuaReturn.createReturn(new Object[]{Boolean.TRUE, MADE});
        }
    }

    /** 只替換 RakNet 送出端：封包內容仍由原版 processServer／PacketType 寫出。 */
    private static final class CaptureConnection extends UdpConnection {
        ByteBuffer buffer;
        ByteBufferWriter writer;
        ArrayList<byte[]> packets;

        /** 永不執行：實例一律以 Unsafe 配置，只為了讓子類別能通過編譯。 */
        private CaptureConnection() {
            super(null, 0L, 0);
        }

        @Override
        public ByteBufferWriter startPacket() {
            this.writer.clear();
            return this.writer;
        }

        @Override
        public void endPacket(int priority, int reliability, byte ordering) {
            byte[] wire = new byte[this.buffer.position()];
            this.buffer.position(0);
            this.buffer.get(wire);
            this.buffer.clear();
            this.packets.add(wire);
        }
    }

    private static CaptureConnection captureConnection() throws Exception {
        CaptureConnection c = alloc(CaptureConnection.class);
        c.buffer = ByteBuffer.allocate(4096);
        c.writer = new ByteBufferWriter(c.buffer);
        c.packets = new ArrayList<>();
        return c;
    }

    private static ByteArrayOutputStream captureLog() {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        DebugType.General.setLogSeverity(LogSeverity.All);
        DebugLog.getInstance().setStdOut(buf);
        return buf;
    }

    private static List<String> rows(ByteArrayOutputStream log) {
        List<String> out = new ArrayList<>();
        for (String line : log.toString(StandardCharsets.UTF_8).split("\\R")) {
            if (line.contains(TAG)) {
                out.add(line);
            }
        }
        return out;
    }

    private static KahluaTable table() {
        return new KahluaTableImpl(new LinkedHashMap<>());
    }

    private static void putUTF(ByteBuffer bb, String s) {
        byte[] raw = s.getBytes(StandardCharsets.UTF_8);
        bb.putShort((short) raw.length);
        bb.put(raw);
    }

    private static Field findField(Class<?> type, String name) throws Exception {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                return c.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                // 往上找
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

    private static void expect(String what, boolean ok) {
        OUT.println((ok ? "bag pass  " : "bag FAIL  ") + what);
        if (!ok) {
            failed++;
        }
    }

    private MdcBuildActionGuardTest() {}
}
