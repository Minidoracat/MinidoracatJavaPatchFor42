package zombie.network.packets;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import se.krka.kahlua.j2se.KahluaTableImpl;
import se.krka.kahlua.vm.KahluaTable;
import zombie.asset.Asset;
import zombie.characterTextures.BloodBodyPartType;
import zombie.characterTextures.BloodClothingType;
import zombie.characters.Capability;
import zombie.characters.IsoPlayer;
import zombie.characters.Role;
import zombie.characters.WornItems.BodyLocationGroup;
import zombie.characters.WornItems.WornItems;
import zombie.core.Color;
import zombie.core.network.ByteBufferReader;
import zombie.core.network.ByteBufferWriter;
import zombie.core.raknet.UdpConnection;
import zombie.core.raknet.UdpEngine;
import zombie.core.skinnedmodel.population.ClothingItem;
import zombie.core.skinnedmodel.visual.ItemVisual;
import zombie.debug.DebugLog;
import zombie.debug.DebugType;
import zombie.debug.LogSeverity;
import zombie.inventory.InventoryItem;
import zombie.inventory.ItemContainer;
import zombie.inventory.types.Clothing;
import zombie.inventory.types.InventoryContainer;
import zombie.inventory.types.Literature;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoObject;
import zombie.network.GameServer;
import zombie.network.PacketTypes;
import zombie.network.fields.ContainerID;
import zombie.network.fields.character.ConnectionPlayer;
import zombie.scripting.objects.Item;
import zombie.scripting.objects.ItemBodyLocation;

/**
 * W115 衣物狀態同步驗證（MdcClothingStateGuard）行為驗證。{@code SyncClothing}、{@code SyncVisuals} 走真實
 * {@code ByteBufferWriter}／{@code ByteBufferReader}、{@code parse} 與 {@code processServer}；{@code SyncItemFields}
 * 直接設欄位後跑 {@code processServer}，再用 {@code write} 與 {@code readItemVisual}／{@code readPatches} 解回驗證轉發內容；
 * 衣物、背包與玩家使用 Unsafe 配置的真 {@code Clothing}（含真 {@code ItemVisual} 與 {@code ClothingPatch}）、
 * {@code InventoryContainer} 與 {@code IsoPlayer}（含真 {@code WornItems}）。
 * argv：{@code on}（出貨組態）／{@code observe}／{@code off}（kill switch）／{@code w112off}、{@code w102off}（另兩刀關掉時這刀照擋）／
 * {@code vanilla}（classpath 不含 dist，原版負對照）／{@code logthrow}（日誌串流一寫就拋例外：保護照做、Error 照常外拋），自驗。
 */
public final class ClothingStateGuardTest {

    private static final String TAG = "[MinidoracatJavaPatch][ClothingStateGuard]";
    private static final String GUARD = "zombie.network.packets.MdcClothingStateGuard";
    private static final String ECON = "MinidoracatEconomy";
    private static final java.io.PrintStream OUT = System.out;
    private static final ContainerID.ContainerType INV = ContainerID.ContainerType.PlayerInventory;
    private static final ContainerID.ContainerType WORLD = ContainerID.ContainerType.IsoObject;
    private static final int PARTS = BloodBodyPartType.MAX.index();

    private static final BloodBodyPartType P0 = BloodBodyPartType.FromIndex(0);
    private static final BloodBodyPartType P1 = BloodBodyPartType.FromIndex(1);
    private static final BloodBodyPartType P2 = BloodBodyPartType.FromIndex(2);
    private static final BloodBodyPartType P3 = BloodBodyPartType.FromIndex(3);

    private static int failed;
    private static IsoPlayer me;
    private static IsoPlayer me2;
    private static IsoPlayer adm;
    private static IsoPlayer unmapped;
    private static UdpConnection conn;
    private static UdpConnection admin;
    private static boolean oom;
    private static int nextId = 500;
    private static final Map<Long, UdpConnection> CONN_BY_GUID = new HashMap<>();

    public static void main(String[] args) throws Exception {
        zombie.core.random.RandStandard.INSTANCE.init();
        String mode = args.length > 0 ? args[0] : "on";
        boolean guard = "on".equals(mode) || "w112off".equals(mode) || "w102off".equals(mode) || "logthrow".equals(mode);
        boolean observe = "observe".equals(mode);
        boolean active = guard || observe;
        String packetFrom = SyncItemFieldsPacket.class.getProtectionDomain().getCodeSource().getLocation().getPath();
        if ("vanilla".equals(mode)) {
            boolean absent;
            try {
                Class.forName(GUARD);
                absent = false;
            } catch (ClassNotFoundException e) {
                absent = true;
            }
            expect("自驗：vanilla＝封包類別來自 jar（" + packetFrom + "）、classpath 沒有 helper", absent && packetFrom.endsWith(".jar"));
        } else {
            int want = guard ? 2 : observe ? 1 : 0;
            expect("自驗：argv=" + mode + " 與 helper 模式 " + staticInt("MODE") + " 相符、封包類別來自 dist（" + packetFrom + "）",
                    staticInt("MODE") == want && !packetFrom.endsWith(".jar"));
            if ("w112off".equals(mode)) {
                Field f = Class.forName("zombie.network.packets.MdcItemStatsGuard").getDeclaredField("MODE");
                f.setAccessible(true);
                expect("自驗：w112off 真的關掉 W112", f.getInt(null) == 0);
            } else if ("w102off".equals(mode)) {
                Field f = Class.forName("zombie.network.packets.MdcItemModDataGuard").getDeclaredField("KEYS");
                f.setAccessible(true);
                expect("自驗：w102off 真的關掉 W102（保留鍵清單是空的）", ((String[]) f.get(null)).length == 0);
            }
        }

        GameServer.server = true;
        Engine engine = alloc(Engine.class);
        setField(UdpEngine.class, engine, "connections", new ArrayList<UdpConnection>());
        GameServer.udpEngine = engine;
        GameServer.PlayerToAddressMap.clear();

        me = player((short) 7, "tester");
        me2 = player((short) 17, "tester2");
        conn = conn(1001L, null, me, me2);
        Role editor = new Role("editor");
        editor.addCapability(Capability.EditItem);
        adm = player((short) 8, "admin");
        admin = conn(1002L, editor, adm);
        unmapped = player((short) 9, "unmapped"); // 不登錄到 PlayerToAddressMap

        if ("logthrow".equals(mode)) {
            logThrow();
            return;
        }
        ByteArrayOutputStream log = captureLog();

        // -----------------------------------------------------------------
        // 1. 三個封包各自：封包和伺服器一致，伺服器不變、不記、補丁物件是同一個
        // -----------------------------------------------------------------
        StubClothing c1 = clothing("Jacket", 10, 0.4F, 0.2F, new int[]{0}, new int[]{1}, new int[]{3}, new int[]{2}, new boolean[]{true});
        c1.loc = ItemBodyLocation.JACKET;
        c1.getPatchType(P1).conditionGain = 7;
        Clothing.ClothingPatch origPatch1 = c1.getPatchType(P1);
        me.getInventory().AddItem(c1);
        me.getWornItems().setItem(ItemBodyLocation.JACKET, c1);

        // 1a. SyncItemFields 一致
        sendFields(c1, INV, me, conn, copySpec(c1), copyPatchList(c1), c1.getCondition());
        expect("1a SyncItemFields 一致：補丁物件是同一個且 conditionGain 留著",
                guard ? (c1.getPatchType(P1) == origPatch1 && c1.getPatchType(P1).conditionGain == 7 && c1.getVisual().getHole(P0) > 0.0F)
                        : (c1.getPatchesNumber() == 1 && c1.getPatchType(P1) != null && c1.getVisual().getHole(P0) > 0.0F));
        // 1b. SyncClothing 一致
        sendClothing(me, conn, List.of(c1), List.of(copyPatchList(c1)));
        expect("1b SyncClothing 一致：補丁物件是同一個且 conditionGain 留著",
                guard ? (c1.getPatchType(P1) == origPatch1 && c1.getPatchType(P1).conditionGain == 7)
                        : (c1.getPatchesNumber() == 1 && c1.getPatchType(P1) != null));
        // 1c. SyncVisuals 一致
        sendVisuals(me, conn, List.of(copySpec(c1)), List.of(copyPatchList(c1)), new int[]{c1.getCondition()});
        expect("1c SyncVisuals 一致：補丁物件仍是同一個",
                guard ? (c1.getPatchType(P1) == origPatch1 && c1.getPatchType(P1).conditionGain == 7)
                        : (c1.getPatchesNumber() == 1 && c1.getPatchType(P1) != null));
        if (active) {
            expect("1 三封包一致不計 refused", guardLong("refusedForTest") == 0);
        }

        // -----------------------------------------------------------------
        // 2. 封包多補丁、等級/布料/hasHole 不同、補丁與伺服器不符或超出範圍：補丁與外觀不變
        // -----------------------------------------------------------------
        StubClothing c2 = clothing("Shirt2", 10, 0.0F, 0.0F, new int[0], new int[]{1}, new int[]{5}, new int[]{1}, new boolean[]{false});
        c2.getPatchType(P1).conditionGain = 4;
        Clothing.ClothingPatch p2Ref = c2.getPatchType(P1);
        me.getInventory().AddItem(c2);
        me.getWornItems().setItem(ItemBodyLocation.SHIRT, c2);

        // 2a. SyncItemFields：多一個 P2、P1 改成 lvl=10/Leather/hasHole=true + 部位 25 類型 99（超出範圍）
        ItemVisual badVis = new ItemVisual();
        badVis.setBasicPatch(P1);
        badVis.setLeatherPatch(P2);
        List<PatchSpec> badPatches = List.of(
                new PatchSpec(1, 10, 3, true),
                new PatchSpec(2, 8, 2, false),
                new PatchSpec(25, 127, 99, true));
        Throwable fieldsBadErr = null;
        try {
            sendFields(c2, INV, me, conn, badVis, badPatches, c2.getCondition());
        } catch (Throwable t) {
            fieldsBadErr = t;
        }
        expect("2a SyncItemFields 補丁與伺服器不符或超出範圍：on 不拋例外且補丁與外觀不變（實際 err=" + fieldsBadErr + "）",
                guard ? (fieldsBadErr == null && c2.getPatchType(P1) == p2Ref && c2.getPatchType(P1).tailorLvl == 5
                        && c2.getPatchType(P2) == null && c2.getVisual().getLeatherPatch(P2) == 0.0F)
                        : fieldsBadErr != null || c2.getPatchType(P1) != p2Ref);

        // 2b. SyncClothing：P1 改等級、多 P2 類型 99
        Throwable clothBadErr = null;
        try {
            sendClothing(me, conn, List.of(c1, c2), List.of(copyPatchList(c1), List.of(new PatchSpec(1, 9, 3, true), new PatchSpec(2, 5, 99, false))));
        } catch (Throwable t) {
            clothBadErr = t;
        }
        expect("2b SyncClothing 補丁與伺服器不符或超出範圍：on 不拋例外且補丁物件與外觀不變（實際 err=" + clothBadErr + "）",
                guard ? (clothBadErr == null && c2.getPatchType(P1) == p2Ref && c2.getPatchType(P2) == null
                        && c2.getVisual().getBasicPatch(P1) > 0.0F && c2.getVisual().getLeatherPatch(P1) == 0.0F)
                        : clothBadErr != null || c2.getPatchType(P1) != p2Ref);

        // 2c. SyncVisuals：把 P1 換成 DenimPatch，多 P2 補丁與外觀 + 部位 -1 超出範圍
        // 重設 c2 確保 observe/off/vanilla 沒被前一步弄壞影響對照
        StubClothing c2v = clothing("Shirt2v", 10, 0.0F, 0.0F, new int[0], new int[]{1}, new int[]{5}, new int[]{1}, new boolean[]{false});
        Clothing.ClothingPatch p2vRef = c2v.getPatchType(P1);
        me.getWornItems().setItem(ItemBodyLocation.SHIRT, c2v);
        ItemVisual badVisV = new ItemVisual();
        badVisV.setDenimPatch(P1);
        badVisV.setLeatherPatch(P2);
        Throwable visBadErr = null;
        try {
            sendVisuals(me, conn, List.of(c1.getVisual(), badVisV),
                    List.of(copyPatchList(c1), List.of(new PatchSpec(1, 10, 2, true), new PatchSpec(2, 10, 3, false), new PatchSpec(-1, 5, 99, false))),
                    new int[]{c1.getCondition(), c2v.getCondition()});
        } catch (Throwable t) {
            visBadErr = t;
        }
        expect("2c SyncVisuals 補丁與伺服器不符或超出範圍：on 不拋例外且補丁與外觀不變（實際 err=" + visBadErr + "）",
                guard ? (visBadErr == null && c2v.getPatchType(P1) == p2vRef && c2v.getPatchType(P2) == null
                        && c2v.getVisual().getBasicPatch(P1) > 0.0F && c2v.getVisual().getDenimPatch(P1) == 0.0F
                        && c2v.getVisual().getLeatherPatch(P2) == 0.0F)
                        : visBadErr != null || c2v.getPatchType(P1) != p2vRef);

        // -----------------------------------------------------------------
        // 3. 封包少補丁；SyncItemFields 沒帶外觀段（itemVisual=null）與 p.patches == null 時補丁外觀也還在
        // -----------------------------------------------------------------
        StubClothing c3 = clothing("Coat3", 10, 0.0F, 0.0F, new int[0], new int[]{1, 2}, new int[]{4, 6}, new int[]{1, 2}, new boolean[]{false, true});
        me.getInventory().AddItem(c3);
        me.getWornItems().setItem(ItemBodyLocation.SHIRT, c3);
        sendFields(c3, INV, me, conn, null, List.of(), c3.getCondition());
        expect("3a SyncItemFields 少補丁（空清單）＋沒帶外觀段：on 補丁與外觀仍在",
                guard ? (c3.getPatchesNumber() == 2 && c3.getVisual().getBasicPatch(P1) > 0.0F && c3.getVisual().getDenimPatch(P2) > 0.0F)
                        : c3.getPatchesNumber() == 0);
        // SyncClothing 少補丁
        StubClothing c3b = clothing("Coat3b", 10, 0.0F, 0.0F, new int[0], new int[]{1}, new int[]{4}, new int[]{1}, new boolean[]{false});
        me.getInventory().AddItem(c3b);
        me.getWornItems().setItem(ItemBodyLocation.SHIRT, c3b);
        sendClothing(me, conn, List.of(c1, c3b), List.of(copyPatchList(c1), List.of()));
        expect("3b SyncClothing 少補丁：on 補丁還在", guard ? c3b.getPatchesNumber() == 1 : c3b.getPatchesNumber() == 0);
        // 3c. SyncItemFields p.patches == null（真實 readPatches 在 0 筆時讓它維持 null）＋ itemVisual == null
        StubClothing c3null = clothing("Coat3null", 10, 0.0F, 0.0F, new int[0], new int[]{1, 2}, new int[]{4, 6}, new int[]{1, 2}, new boolean[]{false, true});
        me.getInventory().AddItem(c3null);
        long r3c = active ? guardLong("refusedForTest") : 0;
        long q3c = active ? guardLong("quietForTest") : 0;
        sendFields(c3null, INV, me, conn, null, null, c3null.getCondition());
        expect("3c SyncItemFields p.patches==null＋itemVisual==null：on 補丁與外觀仍在、計 refused 與 quiet",
                guard ? (c3null.getPatchesNumber() == 2 && c3null.getVisual().getBasicPatch(P1) > 0.0F
                        && c3null.getVisual().getDenimPatch(P2) > 0.0F
                        && guardLong("refusedForTest") == r3c + 1 && guardLong("quietForTest") == q3c + 1)
                        : c3null.getPatchesNumber() == 0);

        // -----------------------------------------------------------------
        // 4. 送出者身上破洞：少洞留（少 1 只計 quiet、少 2 印行）、無補丁多洞收、有補丁部位多洞不收
        // -----------------------------------------------------------------
        StubClothing c4 = clothing("Pants4", 10, 0.0F, 0.0F, new int[]{0, 1}, new int[]{2}, new int[]{5}, new int[]{1}, new boolean[]{false});
        me.getWornItems().setItem(ItemBodyLocation.SHIRT, c4);
        // 4a. 少 1 洞（只有 P0）、無補丁部位 P3 多洞：保留 P0、P1，新增 P3；少 1 洞只計 quiet
        ItemVisual v4a = new ItemVisual();
        v4a.setHole(P0);
        v4a.setHole(P3);
        v4a.setBasicPatch(P2);
        long quietBefore4a = active ? guardLong("quietForTest") : 0;
        int linesBefore4a = active ? rows(log, guard ? " kept " : " logged ").size() : 0;
        sendVisuals(me, conn, List.of(c1.getVisual(), v4a),
                List.of(copyPatchList(c1), copyPatchList(c4)), new int[]{c1.getCondition(), c4.getCondition()});
        expect("4a 少 1 洞＋無補丁 P3 多洞：on 留 P0/P1 且收 P3，且只計 quiet 不印行",
                guard ? (c4.getVisual().getHole(P0) > 0.0F && c4.getVisual().getHole(P1) > 0.0F && c4.getVisual().getHole(P3) > 0.0F
                        && guardLong("quietForTest") == quietBefore4a + 1
                        && rows(log, " kept ").size() == linesBefore4a)
                        : (c4.getVisual().getHole(P1) == 0.0F && c4.getVisual().getHole(P3) > 0.0F));

        // 4b. 少 2 洞（移除 P0, P1）+ 在有補丁的部位 P2 新增洞：留 P0/P1、不收 P2 洞、印行 hole-=2
        ItemVisual v4b = new ItemVisual();
        v4b.setHole(P2); // P2 有補丁
        v4b.setHole(P3);
        v4b.setBasicPatch(P2);
        sendVisuals(me, conn, List.of(c1.getVisual(), v4b),
                List.of(copyPatchList(c1), copyPatchList(c4)), new int[]{c1.getCondition(), c4.getCondition()});
        expect("4b 少 2 洞＋補丁部位 P2 多洞：on 留 P0/P1、不收 P2 洞",
                guard ? (c4.getVisual().getHole(P0) > 0.0F && c4.getVisual().getHole(P1) > 0.0F && c4.getVisual().getHole(P2) == 0.0F)
                        : (c4.getVisual().getHole(P0) == 0.0F && c4.getVisual().getHole(P2) > 0.0F));

        // 4c. 單獨在有補丁部位 P2 多洞（SyncItemFields）：不收、只計 quiet
        StubClothing c4c = clothing("Pants4c", 10, 0.0F, 0.0F, new int[0], new int[]{2}, new int[]{5}, new int[]{1}, new boolean[]{false});
        me.getInventory().AddItem(c4c);
        ItemVisual v4c = new ItemVisual();
        v4c.setHole(P2);
        v4c.setBasicPatch(P2);
        long q4c = active ? guardLong("quietForTest") : 0;
        int l4c = active ? rows(log, guard ? " kept " : " logged ").size() : 0;
        sendFields(c4c, INV, me, conn, v4c, copyPatchList(c4c), c4c.getCondition());
        expect("4c 補丁部位 P2 多洞：on 不收、只計 quiet 不印行",
                guard ? (c4c.getVisual().getHole(P2) == 0.0F && guardLong("quietForTest") == q4c + 1
                        && rows(log, " kept ").size() == l4c)
                        : c4c.getVisual().getHole(P2) > 0.0F);

        // -----------------------------------------------------------------
        // 5. 送出者身上血髒：較高收（重算總量）、較低留、降 <=0.05 quiet、差 1/255 不記
        // -----------------------------------------------------------------
        StubClothing c5 = clothing("Hoodie5", 10, 0.5F, 0.5F, new int[0], new int[0], new int[0], new int[0], new boolean[0]);
        c5.getVisual().setBlood(P0, 0.60F);
        c5.getVisual().setDirt(P0, 0.50F);
        c5.getVisual().setBlood(P1, 0.40F);
        c5.getVisual().setDirt(P1, 0.30F);
        BloodClothingType.calcTotalBloodLevel(c5);
        BloodClothingType.calcTotalDirtLevel(c5);
        float initTotalBlood = c5.getBloodLevel();
        me.getWornItems().setItem(ItemBodyLocation.SHIRT, c5);

        // 5a. P0 血升到 0.80、P1 血降到 0.37（降 0.03 <= 0.05）、P1 髒降 1/255（不算差）：總血應因 P0 增加重算
        ItemVisual v5a = new ItemVisual();
        v5a.setBlood(P0, 0.80F);
        v5a.setDirt(P0, 0.50F);
        v5a.setBlood(P1, 0.37F);
        int oneStepDown = Math.max(0, (int) (0.30F * 255.0F) - 1);
        v5a.setDirt(P1, oneStepDown / 255.0F);
        long r5a = active ? guardLong("refusedForTest") : 0;
        long q5a = active ? guardLong("quietForTest") : 0;
        sendVisuals(me, conn, List.of(c1.getVisual(), v5a),
                List.of(copyPatchList(c1), List.of()), new int[]{c1.getCondition(), c5.getCondition()});
        expect("5a 血較高收且總量重算、降 <=0.05 留且計 quiet（refused+1/quiet+1）",
                guard ? (c5.getVisual().getBlood(P0) >= 0.79F && c5.getVisual().getBlood(P1) >= 0.39F
                        && c5.getBloodLevel() > initTotalBlood
                        && guardLong("refusedForTest") == r5a + 1 && guardLong("quietForTest") == q5a + 1)
                        : c5.getVisual().getBlood(P1) < 0.39F);

        // 5b. 僅差 1/255（無其他差異）：完全不計 refused
        ItemVisual v5b = copySpec(c5);
        int stepB0 = Math.max(0, (int) (c5.getVisual().getBlood(P0) * 255.0F) - 1);
        v5b.setBlood(P0, stepB0 / 255.0F);
        long r5b = active ? guardLong("refusedForTest") : 0;
        sendVisuals(me, conn, List.of(c1.getVisual(), v5b),
                List.of(copyPatchList(c1), List.of()), new int[]{c1.getCondition(), c5.getCondition()});
        if (active) {
            expect("5b 血髒僅差 1/255：不計 refused", guardLong("refusedForTest") == r5b);
        }

        // 5c. 降 > 0.05（0.80 -> 0.10）：留伺服器值且印行 blood-=
        ItemVisual v5c = copySpec(c5);
        v5c.setBlood(P0, 0.10F);
        v5c.setDirt(P0, 0.10F);
        sendVisuals(me, conn, List.of(c1.getVisual(), v5c),
                List.of(copyPatchList(c1), List.of()), new int[]{c1.getCondition(), c5.getCondition()});
        expect("5c 血髒降 >0.05：on 留原值且印行",
                guard ? (c5.getVisual().getBlood(P0) >= 0.79F && c5.getVisual().getDirt(P0) >= 0.49F)
                        : c5.getVisual().getBlood(P0) < 0.2F);

        // 5d. SyncItemFields 送出者自己身上規則：沒補丁新洞收、有補丁新洞不收、血升高收、變低留、伺服器總血總髒不變
        StubClothing c5d = clothing("Hoodie5d", 10, 0.0F, 0.0F, new int[]{0}, new int[]{2}, new int[]{5}, new int[]{1}, new boolean[]{false});
        c5d.getVisual().setBlood(P0, 0.50F);
        c5d.getVisual().setBlood(P1, 0.30F);
        c5d.getVisual().setDirt(P0, 0.40F);
        c5d.getVisual().setDirt(P1, 0.20F);
        BloodClothingType.calcTotalBloodLevel(c5d);
        BloodClothingType.calcTotalDirtLevel(c5d);
        float srvTotalB5d = c5d.getBloodLevel();
        float srvTotalD5d = c5d.getDirtiness();
        me.getInventory().AddItem(c5d);
        ItemVisual v5d = new ItemVisual();
        v5d.setBasicPatch(P2);
        v5d.setHole(P2); // P2 有補丁
        v5d.setHole(P3); // P3 無補丁（P0 原本有洞，封包不帶）
        v5d.setBlood(P0, 0.46F); // 降 0.04 <= 0.05（quiet）
        v5d.setBlood(P1, 0.80F);
        v5d.setDirt(P0, 0.36F); // 降 0.04 <= 0.05（quiet）
        v5d.setDirt(P1, 0.70F);
        sendFields(c5d, INV, me, null, conn, v5d, copyPatchList(c5d), c5d.getCondition(), 99.0F, 99.0F);
        expect("5d SyncItemFields 送出者身上：無補丁洞收、有補丁洞不收、血髒升高收變低留、總血總髒不動（跟原版一樣）",
                guard ? (c5d.getVisual().getHole(P0) > 0.0F && c5d.getVisual().getHole(P2) == 0.0F && c5d.getVisual().getHole(P3) > 0.0F
                        && c5d.getVisual().getBlood(P0) >= 0.49F && c5d.getVisual().getBlood(P1) >= 0.79F
                        && c5d.getVisual().getDirt(P0) >= 0.39F && c5d.getVisual().getDirt(P1) >= 0.69F
                        && c5d.getBloodLevel() == srvTotalB5d && c5d.getDirtiness() == srvTotalD5d)
                        : (c5d.getVisual().getHole(P0) == 0.0F && c5d.getVisual().getHole(P2) > 0.0F && c5d.getVisual().getHole(P3) > 0.0F
                        && c5d.getVisual().getBlood(P0) < 0.48F && c5d.getVisual().getBlood(P1) >= 0.79F
                        && c5d.getBloodLevel() == srvTotalB5d && c5d.getDirtiness() == srvTotalD5d));

        // 5e. SyncVisuals 連續單步 1/255 增加：連送 3 包，每包都重算總血與總髒（等於 calcTotal*）
        StubClothing c5e = clothing("Hoodie5e", 10, 0.0F, 0.0F, new int[0], new int[0], new int[0], new int[0], new boolean[0]);
        float base5e = (10 + 0.5F) / 255.0F;
        c5e.getVisual().setBlood(P0, base5e);
        c5e.getVisual().setDirt(P0, base5e);
        BloodClothingType.calcTotalBloodLevel(c5e);
        BloodClothingType.calcTotalDirtLevel(c5e);
        me.getWornItems().setItem(ItemBodyLocation.SHIRT, c5e);
        boolean stepOk = true;
        long r5e = active ? guardLong("refusedForTest") : 0;
        for (int step = 1; step <= 3; step++) {
            float prevB = c5e.getBloodLevel();
            float prevD = c5e.getDirtiness();
            float val = (10 + step + 0.5F) / 255.0F;
            ItemVisual vs = copySpec(c5e);
            vs.setBlood(P0, val);
            vs.setDirt(P0, val);
            StubClothing ref = clothing("Ref5e", 10, 0.0F, 0.0F, new int[0], new int[0], new int[0], new int[0], new boolean[0]);
            ref.getVisual().setBlood(P0, val);
            ref.getVisual().setDirt(P0, val);
            BloodClothingType.calcTotalBloodLevel(ref);
            BloodClothingType.calcTotalDirtLevel(ref);
            sendVisuals(me, conn, List.of(c1.getVisual(), vs), List.of(copyPatchList(c1), List.of()), new int[]{c1.getCondition(), c5e.getCondition()});
            if (guard) {
                stepOk &= c5e.getBloodLevel() > prevB && Math.abs(c5e.getBloodLevel() - ref.getBloodLevel()) < 1e-4F
                        && c5e.getDirtiness() > prevD && Math.abs(c5e.getDirtiness() - ref.getDirtiness()) < 1e-4F;
            } else {
                stepOk &= Math.abs(c5e.getVisual().getBlood(P0) - (10 + step) / 255.0F) < 1e-5F
                        && Math.abs(c5e.getVisual().getDirt(P0) - (10 + step) / 255.0F) < 1e-5F;
            }
        }
        expect("5e SyncVisuals 連續單步 +1/255 連送 3 包：每包總血／總髒都變高且等於 calcTotal*（不計 refused）",
                stepOk && (!active || guardLong("refusedForTest") == r5e));

        // -----------------------------------------------------------------
        // 6. SyncVisuals 尾端耐久較高或較低都留伺服器值；非 Clothing 穿戴物照原版
        // -----------------------------------------------------------------
        StubClothing c6 = clothing("Coat6", 10, 0.0F, 0.0F, new int[0], new int[0], new int[0], new int[0], new boolean[0]);
        c6.setConditionWhileLoading(6);
        me.getWornItems().setItem(ItemBodyLocation.SHIRT, c6);
        sendVisuals(me, conn, List.of(c1.getVisual(), copySpec(c6)), List.of(copyPatchList(c1), List.of()), new int[]{c1.getCondition(), 10});
        expect("6a SyncVisuals 耐久較高 6→10：on 留 6", c6.getCondition() == (guard ? 6 : 10));
        c6.setConditionWhileLoading(6);
        sendVisuals(me, conn, List.of(c1.getVisual(), copySpec(c6)), List.of(copyPatchList(c1), List.of()), new int[]{c1.getCondition(), 2});
        expect("6b SyncVisuals 耐久較低 6→2：on 留 6", c6.getCondition() == (guard ? 6 : 2));

        // 6c. 非 Clothing 穿戴物（InventoryContainer 背包）：所有模式（on／observe／off／vanilla）外觀照收，同一包裡衣服照 W115 規則
        StubClothing c6c = clothing("Coat6c", 10, 0.0F, 0.0F, new int[]{0}, new int[]{2}, new int[]{5}, new int[]{1}, new boolean[]{false});
        c6c.getVisual().setBlood(P1, 0.50F);
        InventoryContainer bag6c = allocBag("Bag6c");
        bag6c.getVisual().setBlood(P0, 0.10F);
        me.getWornItems().setItem(ItemBodyLocation.SHIRT, c6c);
        me.getWornItems().setItem(ItemBodyLocation.BACK, bag6c);
        ItemVisual vBagSent = new ItemVisual();
        vBagSent.setBlood(P0, 0.80F);
        vBagSent.setHole(P0);
        ItemVisual vC6cSent = new ItemVisual();
        vC6cSent.setBlood(P1, 0.46F); // 降 0.04 <= 0.05（quiet）
        vC6cSent.setBlood(P3, 0.70F); // 升高照收
        sendVisuals(me, conn,
                List.of(c1.getVisual(), vC6cSent, vBagSent),
                List.of(copyPatchList(c1), List.of(), List.of()),
                new int[]{c1.getCondition(), c6c.getCondition(), -1});
        InventoryItem bag6cItem = bag6c;
        expect("6c 非 Clothing 穿戴物（背包）SyncVisuals：所有模式背包血升高與破洞照收，同一包衣服照 W115 規則",
                !(bag6cItem instanceof Clothing) && bag6c.getVisual() != null
                && bag6c.getVisual().getBlood(P0) >= 0.79F && bag6c.getVisual().getHole(P0) > 0.0F
                && (guard ? (c6c.getVisual().getHole(P0) > 0.0F && c6c.getVisual().getBlood(P1) >= 0.49F
                        && c6c.getVisual().getBlood(P3) >= 0.69F && c6c.getPatchesNumber() == 1)
                        : (c6c.getVisual().getHole(P0) == 0.0F && c6c.getVisual().getBlood(P1) < 0.48F
                        && c6c.getPatchesNumber() == 0)));
        me.getWornItems().remove(bag6c);

        // -----------------------------------------------------------------
        // 7. 會轉發的地上容器（7a/7b/7e/7f/7g）與不轉發容器（7c 玩家身上、7d 木箱）的 SyncItemFields
        // -----------------------------------------------------------------
        ForwardProbeConn fwdProbe = alloc(ForwardProbeConn.class);
        setField(UdpConnection.class, fwdProbe, "connectedGuid", 9999L);
        GameServer.udpEngine.connections.add(fwdProbe);
        try {
            StubClothing c7 = clothing("WorldCoat7", 10, 0.28F, 0.10F, new int[]{0}, new int[]{1}, new int[]{5}, new int[]{1}, new boolean[]{false});
            float srvB7 = c7.getBloodLevel();
            float srvD7 = c7.getDirtiness();
            ItemContainer groundBox7 = allocGroundBox(c7);
            ItemVisual v7 = new ItemVisual();
            v7.setBlood(P0, 0.90F); // 其他容器裡連增加也不收
            v7.setDirt(P0, 0.90F);
            v7.setHole(P3);
            v7.setLeatherPatch(P2);
            int fwdBefore7a = fwdProbe.calls;
            SyncItemFieldsPacket fwdPkt = sendFields(c7, WORLD, null, groundBox7, conn, v7, List.of(new PatchSpec(2, 10, 3, true)), 10, 77.0F, 66.0F);
            SyncItemFieldsPacket decodedFwd = roundtripFieldsWrite(fwdPkt);
            float[] wire7a = readWireDirtyAndBlood(fwdPkt);
            expect("7a 會轉發地上容器 SyncItemFields：血髒洞補丁留伺服器、轉發計數 +1、序列化位元組總量與 patches/visual 為伺服器值、容器不變",
                    c7.getContainer() == groundBox7 && groundBox7.getItems().contains(c7)
                    && fwdProbe.calls == fwdBefore7a + 1 && srvD7 != srvB7
                    && (guard ? (c7.getVisual().getBlood(P0) <= 0.15F && c7.getVisual().getHole(P0) > 0.0F && c7.getVisual().getHole(P3) == 0.0F
                            && c7.getPatchesNumber() == 1 && c7.getPatchType(P1) != null && c7.getPatchType(P2) == null
                            && wire7a[0] == srvD7 && wire7a[1] == srvB7
                            && decodedFwd.patches != null && decodedFwd.patches.size() == 1
                            && patchPartIndex(decodedFwd.patches.get(0)) == 1
                            && patchTailorLvl(decodedFwd.patches.get(0)) == 5
                            && patchFabricType(decodedFwd.patches.get(0)) == 1
                            && !patchHasHole(decodedFwd.patches.get(0))
                            && decodedFwd.itemVisual != null && decodedFwd.itemVisual.getBlood(P0) <= 0.15F
                            && decodedFwd.itemVisual.getHole(P0) > 0.0F && decodedFwd.itemVisual.getHole(P3) == 0.0F
                            && decodedFwd.itemVisual.getBasicPatch(P1) > 0.0F && decodedFwd.itemVisual.getLeatherPatch(P2) == 0.0F)
                            : (c7.getVisual().getBlood(P0) > 0.85F && c7.getPatchType(P2) != null
                            && wire7a[0] == 77.0F && wire7a[1] == 66.0F
                            && decodedFwd.patches != null && decodedFwd.patches.size() == 1
                            && patchPartIndex(decodedFwd.patches.get(0)) == 2
                            && decodedFwd.itemVisual != null && decodedFwd.itemVisual.getBlood(P0) > 0.85F)));

            // 7b. 地上轉發容器 + 封包沒帶外觀段（itemVisual == null）：on 補帶伺服器外觀拷貝（含補丁外觀與 P0 髒度）與伺服器補丁
            StubClothing c7b = clothing("WorldCoat7b", 10, 0.35F, 0.25F, new int[]{0}, new int[]{1}, new int[]{6}, new int[]{1}, new boolean[]{false});
            float srvB7b = c7b.getBloodLevel();
            float srvD7b = c7b.getDirtiness();
            ItemContainer groundBox7b = allocGroundBox(c7b);
            SyncItemFieldsPacket fwdPktB = sendFields(c7b, WORLD, null, groundBox7b, conn, null, List.of(), 10, 33.0F, 22.0F);
            SyncItemFieldsPacket decodedFwdB = roundtripFieldsWrite(fwdPktB);
            float[] wire7b = readWireDirtyAndBlood(fwdPktB);
            expect("7b 會轉發地上容器（封包沒帶外觀段）：on 轉發補回伺服器外觀拷貝（含 P0 髒度）、補丁與序列化位元組總量；原版不帶外觀與補丁",
                    c7b.getContainer() == groundBox7b && groundBox7b.getItems().contains(c7b) && srvD7b != srvB7b
                    && (guard ? (fwdPktB.itemVisual != null && decodedFwdB.itemVisual != null
                            && decodedFwdB.itemVisual.getHole(P0) > 0.0F
                            && Math.abs(decodedFwdB.itemVisual.getBlood(P0) - 0.25F) < 0.02F
                            && Math.abs(c7b.getVisual().getDirt(P0) - 0.35F) < 0.02F
                            && Math.abs(decodedFwdB.itemVisual.getDirt(P0) - 0.35F) < 0.02F
                            && decodedFwdB.itemVisual.getBasicPatch(P1) > 0.0F
                            && decodedFwdB.patches != null && decodedFwdB.patches.size() == 1
                            && patchPartIndex(decodedFwdB.patches.get(0)) == 1
                            && wire7b[0] == srvD7b && wire7b[1] == srvB7b)
                            : (fwdPktB.itemVisual == null && decodedFwdB.itemVisual == null && decodedFwdB.patches == null
                            && wire7b[0] == 33.0F && wire7b[1] == 22.0F)));

            // 7c. 不轉發容器（玩家身上 INV）：on 不組 patches（p.patches==null）、容器不變、p.dirtyness/bloodLevel 為伺服器值
            StubClothing c7own = clothing("OwnCoat7c", 10, 0.0F, 0.0F, new int[0], new int[]{1}, new int[]{5}, new int[]{1}, new boolean[]{false});
            c7own.getVisual().setBlood(P0, 0.30F);
            c7own.getVisual().setDirt(P0, 0.40F);
            BloodClothingType.calcTotalBloodLevel(c7own);
            BloodClothingType.calcTotalDirtLevel(c7own);
            float srvB7c = c7own.getBloodLevel();
            float srvD7c = c7own.getDirtiness();
            me.getInventory().AddItem(c7own);
            SyncItemFieldsPacket pkt7c = sendFields(c7own, INV, me, null, conn, copySpec(c7own), List.of(), 10, 88.0F, 77.0F);
            expect("7c 不轉發容器（玩家身上）：on p.patches==null、p.dirtyness/bloodLevel 為伺服器值、容器不變",
                    c7own.getContainer() == me.getInventory()
                    && (guard ? (c7own.getPatchesNumber() == 1 && pkt7c.patches == null
                            && pkt7c.dirtyness == srvD7c && pkt7c.bloodLevel == srvB7c)
                            : (c7own.getPatchesNumber() == 0 && pkt7c.dirtyness == 88.0F && pkt7c.bloodLevel == 77.0F)));

            // 7d. 不轉發容器（IsoObject 木箱，parent != null）：on 全留伺服器值、p.patches==null、p.dirtyness/bloodLevel 為伺服器值、容器清單仍有它
            StubClothing c7crate = clothing("CrateCoat7d", 10, 0.0F, 0.0F, new int[]{0}, new int[]{1}, new int[]{5}, new int[]{1}, new boolean[]{false});
            c7crate.getVisual().setBlood(P0, 0.15F);
            c7crate.getVisual().setDirt(P0, 0.20F);
            BloodClothingType.calcTotalBloodLevel(c7crate);
            BloodClothingType.calcTotalDirtLevel(c7crate);
            float srvB7d = c7crate.getBloodLevel();
            float srvD7d = c7crate.getDirtiness();
            ItemContainer crateBox7d = allocCrateBox(c7crate);
            ItemVisual vCrate = new ItemVisual();
            vCrate.setBlood(P0, 0.90F);
            vCrate.setHole(P3);
            SyncItemFieldsPacket pkt7d = sendFields(c7crate, WORLD, null, crateBox7d, conn, vCrate, List.of(new PatchSpec(2, 10, 3, true)), 10, 55.0F, 44.0F);
            expect("7d 不轉發容器（木箱）：on 留伺服器值、p.patches==null、p.dirtyness/bloodLevel 為伺服器值、容器不變",
                    c7crate.getContainer() == crateBox7d && crateBox7d.getItems().contains(c7crate)
                    && (guard ? (c7crate.getVisual().getBlood(P0) <= 0.20F && c7crate.getVisual().getHole(P0) > 0.0F
                            && c7crate.getVisual().getHole(P3) == 0.0F && c7crate.getPatchesNumber() == 1
                            && pkt7d.patches == null && pkt7d.dirtyness == srvD7d && pkt7d.bloodLevel == srvB7d)
                            : (c7crate.getVisual().getBlood(P0) > 0.85F && pkt7d.dirtyness == 55.0F && pkt7d.bloodLevel == 44.0F)));

            // 7e. 會轉發地上容器 + helper 出例外（ThrowPatchClothing）：guard 不轉發（計數不變）、observe/off/vanilla 照轉發（計數 +1）
            StubClothing c7e = alloc(ThrowPatchClothing.class);
            initClothing(c7e, "WorldErr7e", 10);
            c7e.addPatchForSync(1, 5, 1, false);
            ItemContainer groundBox7e = allocGroundBox(c7e);
            ItemVisual v7e = new ItemVisual();
            v7e.setBlood(P0, 0.90F);
            v7e.setHole(P3);
            int fwdBefore7e = fwdProbe.calls;
            long anomBefore7e = active ? guardLong("anomaliesForTest") : 0;
            Throwable err7e = null;
            try {
                sendFields(c7e, WORLD, null, groundBox7e, conn, v7e, List.of(new PatchSpec(2, 9, 3, true)), 10, 77.0F, 66.0F);
            } catch (Throwable t) {
                err7e = t;
            }
            expect("7e 會轉發地上容器（helper 例外）：guard 不轉發且計 anomalies，observe／off／vanilla 照轉發（calls=" + (fwdProbe.calls - fwdBefore7e) + ", err=" + err7e + "）",
                    err7e == null
                    && (guard ? (fwdProbe.calls == fwdBefore7e && c7e.getPatchesNumber() == 1
                            && c7e.getVisual().getBlood(P0) == 0.0F && c7e.getVisual().getHole(P3) == 0.0F
                            && guardLong("anomaliesForTest") == anomBefore7e + 1)
                            : (fwdProbe.calls == fwdBefore7e + 1 && c7e.getVisual().getBlood(P0) > 0.85F
                            && c7e.getVisual().getHole(P3) > 0.0F)));

            // 7f. 會轉發的地上容器＋伺服器衣物沒有外觀：照轉發其他欄位，guard 不附外觀
            StubClothing c7f = clothing("WorldNoVis7f", 10, 0.0F, 0.0F, new int[0], new int[0], new int[0], new int[0], new boolean[0]);
            c7f.stubVisual = null;
            setField(InventoryItem.class, c7f, "visual", null);
            ItemContainer groundBox7f = allocGroundBox(c7f);
            ItemVisual v7f = new ItemVisual();
            v7f.setBlood(P0, 0.85F);
            v7f.setHole(P2);
            int fwdBefore7f = fwdProbe.calls;
            long anomBefore7f = active ? guardLong("anomaliesForTest") : 0;
            SyncItemFieldsPacket fwdPktF = sendFields(c7f, WORLD, null, groundBox7f, conn, v7f, List.of(), 10, 50.0F, 40.0F);
            SyncItemFieldsPacket decodedFwdF = roundtripFieldsWrite(fwdPktF);
            expect("7f 會轉發地上容器（伺服器衣物沒有外觀）：照轉發其他欄位（計數 +1、不計 anomalies），guard 不附外觀",
                    fwdProbe.calls == fwdBefore7f + 1
                    && (!active || guardLong("anomaliesForTest") == anomBefore7f)
                    && (guard ? (fwdPktF.itemVisual == null && decodedFwdF.itemVisual == null)
                            : (fwdPktF.itemVisual != null && decodedFwdF.itemVisual != null
                            && decodedFwdF.itemVisual.getBlood(P0) > 0.80F && decodedFwdF.itemVisual.getHole(P2) > 0.0F)));

            // 7g. 同一個封包物件重用（原版每條連線快取封包物件）：前一包在不轉發容器出例外，下一包地上衣物照轉發
            StubClothing c7gErr = alloc(ThrowPatchClothing.class);
            initClothing(c7gErr, "OwnErr7g", 10);
            c7gErr.addPatchForSync(1, 5, 1, false);
            SyncItemFieldsPacket reused = fieldsPacket(c7gErr, INV, me, null, new ItemVisual(), List.of(), 10, 0.0F, 0.0F);
            int fwdBefore7gErr = fwdProbe.calls;
            reused.processServer(PacketTypes.PacketType.SyncItemFields, conn);
            StubClothing c7g = clothing("WorldCoat7g", 10, 0.0F, 0.0F, new int[0], new int[0], new int[0], new int[0], new boolean[0]);
            ItemContainer groundBox7g = allocGroundBox(c7g);
            fillFields(reused, c7g, WORLD, null, groundBox7g, copySpec(c7g), List.of(), 10, 0.0F, 0.0F);
            int fwdBefore7g = fwdProbe.calls;
            reused.processServer(PacketTypes.PacketType.SyncItemFields, conn);
            expect("7g 同一個封包物件：前一包在不轉發容器出例外（不轉發），下一包地上衣物照轉發（計數 +1）",
                    fwdBefore7g == fwdBefore7gErr && fwdProbe.calls == fwdBefore7g + 1);
        } finally {
            GameServer.udpEngine.connections.remove(fwdProbe);
        }

        // -----------------------------------------------------------------
        // 8. SyncVisuals 數量不符：isConsistent 為 false 不進 processServer，伺服器全不變，下一包不受殘留影響
        // -----------------------------------------------------------------
        StubClothing c8 = clothing("Shirt8", 10, 0.0F, 0.0F, new int[0], new int[0], new int[0], new int[0], new boolean[0]);
        me.getWornItems().setItem(ItemBodyLocation.SHIRT, c8);
        boolean sent8a = sendVisuals(me, conn, List.of(copySpec(c1)), List.of(copyPatchList(c1)), new int[]{c1.getCondition()}); // 只送 1 件，伺服器有 2 件
        expect("8a SyncVisuals 數量不符：isConsistent 為 false 不呼叫 processServer、伺服器 c8 不變",
                !sent8a && c8.getVisual().getBlood(P0) == 0.0F);
        ItemVisual v8next = new ItemVisual();
        v8next.setBlood(P0, 0.75F);
        boolean sent8b = sendVisuals(me, conn, List.of(copySpec(c1), v8next),
                List.of(copyPatchList(c1), List.of()), new int[]{c1.getCondition(), c8.getCondition()});
        expect("8b 數量不符後的下一包正常合併（無殘留）", sent8b && c8.getVisual().getBlood(P0) >= 0.74F);

        // -----------------------------------------------------------------
        // 9. SyncVisuals 封包截斷（第一件完整帶變更、讀第二件時截斷）：on 第一件零寫入，下一包不受殘留影響
        // -----------------------------------------------------------------
        StubClothing c9first = clothing("Jacket9", 10, 0.0F, 0.0F, new int[]{0}, new int[]{1}, new int[]{5}, new int[]{1}, new boolean[]{false});
        c9first.loc = ItemBodyLocation.JACKET;
        c9first.getVisual().setBlood(P0, 0.50F);
        BloodClothingType.calcTotalBloodLevel(c9first);
        Clothing.ClothingPatch origPatch9 = c9first.getPatchType(P1);
        float initTotalB9 = c9first.getBloodLevel();
        StubClothing c9 = clothing("Shirt9", 10, 0.0F, 0.0F, new int[0], new int[0], new int[0], new int[0], new boolean[0]);
        me.getWornItems().setItem(ItemBodyLocation.JACKET, c9first);
        me.getWornItems().setItem(ItemBodyLocation.SHIRT, c9);
        ByteBuffer truncBuf = ByteBuffer.allocate(512);
        ByteBufferWriter tw = new ByteBufferWriter(truncBuf);
        writeConnectionPlayer(tw, me, conn);
        tw.putByte(2); // 宣稱 2 件：完整寫入第 1 件的可區別變更，讀到第 2 件時才截斷
        ItemVisual v9first = new ItemVisual();
        v9first.setBlood(P0, 0.90F); // 第 1 件改高血、移除 P0 洞、清空補丁、總血 88、耐久 4
        writeVisualEntry(tw, v9first, List.of(), 0.0F, 88.0F, 4);
        tw.putByte(0); // 第 2 件只寫 1 byte 就截斷
        truncBuf.flip();
        SyncVisualsPacket truncPkt = new SyncVisualsPacket();
        Throwable truncErr = null;
        try {
            truncPkt.parse(new ByteBufferReader(truncBuf), conn);
        } catch (Throwable t) {
            truncErr = t;
        }
        expect("9a SyncVisuals 讀第 2 件截斷：on 第 1 件部位值／補丁物件／總量／耐久全未改，原版第 1 件已被改（err=" + truncErr + "）",
                truncErr instanceof BufferUnderflowException && c9.getVisual().getBlood(P0) == 0.0F
                && (guard ? (c9first.getVisual().getBlood(P0) < 0.60F && c9first.getVisual().getHole(P0) > 0.0F
                        && c9first.getPatchType(P1) == origPatch9 && c9first.getPatchesNumber() == 1
                        && c9first.getBloodLevel() == initTotalB9 && c9first.getCondition() == 10)
                        : (c9first.getVisual().getBlood(P0) > 0.85F && c9first.getVisual().getHole(P0) == 0.0F
                        && c9first.getPatchesNumber() == 0 && c9first.getBloodLevel() == 88.0F
                        && c9first.getCondition() == 4)));
        me.getWornItems().setItem(ItemBodyLocation.JACKET, c1);
        ItemVisual v9next = new ItemVisual();
        v9next.setDirt(P0, 0.65F);
        sendVisuals(me, conn, List.of(copySpec(c1), v9next),
                List.of(copyPatchList(c1), List.of()), new int[]{c1.getCondition(), c9.getCondition()});
        expect("9b 截斷包後的下一包不受殘留影響", c9.getVisual().getDirt(P0) >= 0.64F);

        // -----------------------------------------------------------------
        // 10. EditItem 連線：三個封包照原版，且被拒一包後與 EditItem 後均不殘留
        // -----------------------------------------------------------------
        StubClothing cAdm = clothing("AdmShirt", 10, 0.5F, 0.5F, new int[]{0}, new int[]{1}, new int[]{5}, new int[]{1}, new boolean[]{false});
        cAdm.getVisual().setBlood(P0, 0.80F);
        adm.getInventory().AddItem(cAdm);
        adm.getWornItems().setItem(ItemBodyLocation.SHIRT, cAdm);
        // 先對普通玩家 c4c 送一包被拒（quiet），緊接著 EditItem 連線應照原版全清空
        sendFields(c4c, INV, me, conn, new ItemVisual(), List.of(), c4c.getCondition());
        sendFields(cAdm, INV, adm, admin, new ItemVisual(), List.of(), 10);
        expect("10a EditItem SyncItemFields 照原版（洞與血與補丁都清空）",
                cAdm.getPatchesNumber() == 0 && cAdm.getVisual().getHole(P0) == 0.0F && cAdm.getVisual().getBlood(P0) == 0.0F);
        sendClothing(adm, admin, List.of(cAdm), List.of(List.of(new PatchSpec(2, 7, 2, false))));
        expect("10b EditItem SyncClothing 照原版（建立補丁 P2）", cAdm.getPatchType(P2) != null && cAdm.getPatchType(P2).tailorLvl == 7);
        ItemVisual admVis = new ItemVisual();
        admVis.setLeatherPatch(P3);
        sendVisuals(adm, admin, List.of(admVis), List.of(List.of(new PatchSpec(3, 8, 3, true))), new int[]{4});
        expect("10c EditItem SyncVisuals 照原版（補丁 P3 與耐久 4）",
                cAdm.getPatchType(P3) != null && cAdm.getCondition() == 4);
        // EditItem 後一包普通玩家不殘留
        StubClothing cAfterAdm = clothing("AfterAdm", 10, 0.0F, 0.0F, new int[]{0}, new int[]{1}, new int[]{5}, new int[]{1}, new boolean[]{false});
        me.getWornItems().setItem(ItemBodyLocation.SHIRT, cAfterAdm);
        sendVisuals(me, conn, List.of(copySpec(c1), new ItemVisual()), List.of(copyPatchList(c1), List.of()), new int[]{c1.getCondition(), 3});
        expect("10d EditItem 一包後緊接普通玩家不殘留",
                guard ? (cAfterAdm.getPatchesNumber() == 1 && cAfterAdm.getVisual().getHole(P0) > 0.0F && cAfterAdm.getCondition() == 10)
                        : cAfterAdm.getPatchesNumber() == 0);

        // -----------------------------------------------------------------
        // 11. 同連線第二個玩家；查不到連線時當作不豁免；跨連線 mismatch 記 anomaly 不合併
        // -----------------------------------------------------------------
        StubClothing cP2 = clothing("P2Shirt", 10, 0.0F, 0.0F, new int[]{0}, new int[]{1}, new int[]{5}, new int[]{1}, new boolean[]{false});
        me2.getInventory().AddItem(cP2);
        me2.getWornItems().setItem(ItemBodyLocation.SHIRT, cP2);
        sendFields(cP2, INV, me2, conn, new ItemVisual(), List.of(), 10);
        expect("11a 同連線第二個玩家（players[1]）：on 照守",
                guard ? (cP2.getPatchesNumber() == 1 && cP2.getVisual().getHole(P0) > 0.0F) : cP2.getPatchesNumber() == 0);

        StubClothing cUnmap = clothing("UnmapShirt", 10, 0.0F, 0.0F, new int[]{0}, new int[]{1}, new int[]{5}, new int[]{1}, new boolean[]{false});
        unmapped.getWornItems().setItem(ItemBodyLocation.SHIRT, cUnmap);
        UdpConnection unmapConn = conn(1099L, null, unmapped);
        GameServer.PlayerToAddressMap.remove(unmapped); // 確保 getConnectionFromPlayer 回 null
        sendVisuals(unmapped, unmapConn, List.of(new ItemVisual()), List.of(List.of()), new int[]{2});
        expect("11b 查不到連線當作不豁免（走 fallback 比對 players[]）：on 照守",
                guard ? (cUnmap.getPatchesNumber() == 1 && cUnmap.getCondition() == 10) : cUnmap.getPatchesNumber() == 0);

        if (active) {
            // 跨連線 mismatch：parse 走 conn(me)，processServer 卻傳 admin（連線不符）
            long anom0 = guardLong("anomaliesForTest");
            StubClothing cMis = clothing("MisShirt", 10, 0.0F, 0.0F, new int[]{0}, new int[]{1}, new int[]{5}, new int[]{1}, new boolean[]{false});
            me.getWornItems().setItem(ItemBodyLocation.SHIRT, cMis);
            SyncVisualsPacket pMis = writeAndParseVisuals(me, conn, List.of(copySpec(c1), new ItemVisual()),
                    List.of(copyPatchList(c1), List.of()), new int[]{c1.getCondition(), 3});
            pMis.processServer(PacketTypes.PacketType.SyncVisuals, admin);
            expect("11c SyncVisuals 連線不符：記 anomaly 且不合併（cMis 原樣保留）",
                    guardLong("anomaliesForTest") == anom0 + 1
                    && (guard ? (cMis.getPatchesNumber() == 1 && cMis.getCondition() == 10) : true));
        }

        // -----------------------------------------------------------------
        // 12. helper 例外：on 留伺服器值並計 anomalies
        // -----------------------------------------------------------------
        if (active) {
            long anomBefore = guardLong("anomaliesForTest");
            // 12a. SyncItemFields：clothing.getPatchType() 拋例外（原版 processClothing 不呼叫 getPatchType，可獨立測 helper 例外）
            StubClothing cErrF = alloc(ThrowPatchClothing.class);
            initClothing(cErrF, "ErrF", 10);
            cErrF.addPatchForSync(1, 5, 1, false);
            me.getInventory().AddItem(cErrF);
            ItemVisual errVis = new ItemVisual();
            errVis.setBlood(P0, 0.90F);
            errVis.setHole(P3);
            SyncItemFieldsPacket errPkt = null;
            Throwable ef = null;
            try {
                errPkt = sendFields(cErrF, INV, me, conn, errVis, List.of(new PatchSpec(2, 9, 3, true)), 10);
            } catch (Throwable t) {
                ef = t;
            }
            expect("12a SyncItemFields helper 例外：on 不外拋、p.patches==null、p.itemVisual==null、伺服器衣物不變（err=" + ef + "）",
                    guard ? (ef == null && errPkt != null && errPkt.patches == null && errPkt.itemVisual == null
                            && cErrF.getPatchesNumber() == 1
                            && cErrF.getVisual().getBlood(P0) == 0.0F && cErrF.getVisual().getHole(P3) == 0.0F)
                            : (ef == null && errPkt != null && errPkt.patches != null && errPkt.itemVisual != null
                            && cErrF.getVisual().getBlood(P0) > 0.85F && cErrF.getVisual().getHole(P3) > 0.0F));

            // 12b. SyncClothing：不經過 clothingParse 直接讓 clothingBuf=null 進 parseClothing
            Field cbField = Class.forName(GUARD).getDeclaredField("clothingBuf");
            cbField.setAccessible(true);
            cbField.set(null, null);
            StubClothing cErrC = clothing("ErrC", 10, 0.0F, 0.0F, new int[0], new int[]{1}, new int[]{5}, new int[]{1}, new boolean[]{false});
            me.getInventory().AddItem(cErrC);
            ByteBuffer bb12 = ByteBuffer.allocate(32);
            ByteBufferWriter bw12 = new ByteBufferWriter(bb12);
            bw12.putByte(0); // 0 patches
            bb12.flip();
            SyncClothingPacket sc12 = new SyncClothingPacket();
            ((ConnectionPlayer) getField(SyncClothingPacket.class, sc12, "player")).setPlayer(me);
            sc12.parseClothing(new ByteBufferReader(bb12), cErrC.id);
            expect("12b SyncClothing missing buffer 例外：on 補丁仍在、計 anomalies",
                    guard ? cErrC.getPatchesNumber() == 1 : cErrC.getPatchesNumber() == 0);

            // 12c. SyncVisuals：visualsList 後把 visServer 裡面的 clothing 弄成拋例外
            StubClothing cErrV = alloc(ThrowPatchClothing.class);
            initClothing(cErrV, "ErrV", 10);
            me.getWornItems().setItem(ItemBodyLocation.SHIRT, cErrV);
            Throwable ev = null;
            try {
                sendVisuals(me, conn, List.of(copySpec(c1), new ItemVisual()),
                        List.of(copyPatchList(c1), List.of()), new int[]{c1.getCondition(), 3});
            } catch (Throwable t) {
                ev = t;
            }
            expect("12c SyncVisuals helper 例外：on 不外拋、伺服器不動",
                    ev == null && cErrV.getCondition() == (guard ? 10 : 3));
            expect("12 anomalies 累計正確", guardLong("anomaliesForTest") >= anomBefore + 3);
        }

        // -----------------------------------------------------------------
        // 13. W112、W114、W102 同包照生效；鞋子耐久降低照收
        // -----------------------------------------------------------------
        boolean w102 = !"vanilla".equals(mode) && !"w102off".equals(mode);
        boolean w112 = !"vanilla".equals(mode) && !"w112off".equals(mode);
        StubClothing shoe = clothing("Shoes13", 10, 0.0F, 0.0F, new int[0], new int[]{1}, new int[]{5}, new int[]{1}, new boolean[]{false});
        shoe.setConditionWhileLoading(8);
        shoe.getModData().rawset(ECON, "server");
        me.getInventory().AddItem(shoe);
        // 鞋子踩踏耐久 8 -> 6，同時帶與伺服器不同的 W102 保留鍵與空的補丁/visual
        SyncItemFieldsPacket shoePkt = fieldsPacket(shoe, INV, me, new ItemVisual(), List.of(), 6);
        shoePkt.moddata = table(ECON, "client");
        shoePkt.processServer(null, conn);
        expect("13a 送出者鞋子耐久降低 8→6 照收、W102 保留鍵與 W115 補丁各自生效",
                shoe.getCondition() == 6
                && (w102 ? "server" : "client").equals(shoe.getModData().rawget(ECON))
                && shoe.getPatchesNumber() == (guard ? 1 : 0));
        // 同包帶比伺服器高的耐久 6->10：W112 擋耐久、W115 擋補丁
        sendFields(shoe, INV, me, conn, new ItemVisual(), List.of(), 10);
        expect("13b 同包耐久變高 6→10（W112 " + (w112 ? "開" : "關") + "）＋補丁移除（W115 " + (guard ? "開" : "關") + "）",
                shoe.getCondition() == (w112 ? 6 : 10) && shoe.getPatchesNumber() == (guard ? 1 : 0));
        // 同 JVM 書本已讀頁數跳大：W114（fieldsBegin 第 2 行）在 W115/W112/W102 開或關時都照擋
        Literature book13 = alloc(Literature.class);
        book13.id = nextId++;
        setField(InventoryItem.class, book13, "conditionMax", 10);
        book13.setConditionWhileLoading(10);
        setField(InventoryItem.class, book13, "table", new KahluaTableImpl(new LinkedHashMap<>()));
        setField(InventoryItem.class, book13, "module", "Base");
        setField(InventoryItem.class, book13, "type", "Book13");
        setField(InventoryItem.class, book13, "fullType", "Base.Book13");
        setField(Literature.class, book13, "numberOfPages", 220);
        book13.setAlreadyReadPages(0);
        me.getInventory().AddItem(book13);
        SyncItemFieldsPacket bookPkt = fieldsPacket(book13, INV, me, null, null, 10);
        bookPkt.alreadyReadPages = 220;
        bookPkt.processServer(null, conn);
        boolean w114 = !"vanilla".equals(mode);
        expect("13c 同 JVM 書本已讀頁數 0→220（W114 " + (w114 ? "開" : "關") + "）",
                book13.getAlreadyReadPages() == (w114 ? 0 : 220));

        // 13d. observe：交回原版前先寫出記錄並增加 refused
        if (active) {
            Class<?> guardCls = Class.forName(GUARD);
            Field wc = guardCls.getDeclaredField("windowCount");
            Field ws = guardCls.getDeclaredField("windowStartNs");
            wc.setAccessible(true);
            ws.setAccessible(true);
            wc.setInt(null, 0);
            ws.setLong(null, System.nanoTime());
        }
        StubClothing cBadFab = clothing("BadFab13d", 10, 0.0F, 0.0F, new int[0], new int[]{1}, new int[]{5}, new int[]{1}, new boolean[]{false});
        me.getInventory().AddItem(cBadFab);
        long ref13d = active ? guardLong("refusedForTest") : 0;
        int lines13d = active ? rows(log, guard ? " kept " : " logged ").size() : 0;
        Throwable badFabErr = null;
        try {
            sendFields(cBadFab, INV, me, conn, copySpec(cBadFab),
                    List.of(new PatchSpec(1, 10, 99, false), new PatchSpec(2, 5, 1, false)), cBadFab.getCondition());
        } catch (Throwable t) {
            badFabErr = t;
        }
        expect("13d observe：交回原版前先寫出記錄（err=" + badFabErr + "）",
                observe ? (badFabErr instanceof NullPointerException && guardLong("refusedForTest") == ref13d + 1
                        && rows(log, " logged ").size() == lines13d + 1)
                        : guard ? (badFabErr == null && cBadFab.getPatchesNumber() == 1 && cBadFab.getPatchType(P1).fabricType == 1
                                && guardLong("refusedForTest") == ref13d + 1 && rows(log, " kept ").size() == lines13d + 1)
                        : (badFabErr instanceof NullPointerException));

        // 13e. log 行差異備註超過 256 字元時截斷並加「…」
        if (guard || observe) {
            StubClothing cLongNote = clothing("LongNote13e", 10, 0.0F, 0.0F, new int[0], new int[0], new int[0], new int[0], new boolean[0]);
            me.getInventory().AddItem(cLongNote);
            List<PatchSpec> many = new ArrayList<>();
            for (int p = 0; p < 16; p++) {
                many.add(new PatchSpec(p, 10, 3, false));
            }
            int linesBefore13e = rows(log, guard ? " kept " : " logged ").size();
            sendFields(cLongNote, INV, me, conn, new ItemVisual(), many, cLongNote.getCondition());
            if (observe) {
                cLongNote.removeAllPatches();
            }
            List<String> after13e = rows(log, guard ? " kept " : " logged ");
            expect("13e 長備註超過 256 字元截斷並加「…」",
                    after13e.size() == linesBefore13e + 1 && after13e.get(after13e.size() - 1).contains("\u2026"));
        }

        // 13f. patch~ 重複部位（SyncClothing 同一部位送兩次、值都和伺服器一樣）：第二筆加 dup
        // 13g. on：補丁外觀多種類（SyncVisuals 在沒有補丁的部位送 basic＋leather）印原始 mask m5，不和布料 3 混；observe：patch~ 印兩端補丁值
        if (guard || observe) {
            StubClothing cDup = clothing("Dup13f", 10, 0.0F, 0.0F, new int[0], new int[]{1}, new int[]{4}, new int[]{2}, new boolean[]{false});
            me.getInventory().AddItem(cDup);
            me.getWornItems().setItem(ItemBodyLocation.SHIRT, cDup);
            sendClothing(me, conn, List.of(c1, cDup),
                    List.of(copyPatchList(c1), List.of(new PatchSpec(1, 4, 2, false), new PatchSpec(1, 4, 2, false))));
            expect("13f patch~ 重複部位印兩端值且加 dup", !rows(log, " patch~ part=1 obj=4/2/0>4/2/0 dup").isEmpty());
        }
        if (guard) {
            StubClothing cMix = clothing("Mix13g", 10, 0.0F, 0.0F, new int[0], new int[0], new int[0], new int[0], new boolean[0]);
            me.getInventory().AddItem(cMix);
            me.getWornItems().setItem(ItemBodyLocation.SHIRT, cMix);
            ItemVisual vMix = copySpec(cMix);
            vMix.setBasicPatch(P3);
            vMix.setLeatherPatch(P3);
            sendVisuals(me, conn, List.of(c1.getVisual(), vMix),
                    List.of(copyPatchList(c1), List.of()), new int[]{c1.getCondition(), cMix.getCondition()});
            expect("13g 補丁外觀多種類印 fabric=m5", !rows(log, " patch+ part=3 lvl=? fabric=m5").isEmpty()
                    && cMix.getVisual().getBasicPatch(P3) == 0.0F && cMix.getVisual().getLeatherPatch(P3) == 0.0F);
            // 13h. on：伺服器外觀有補丁旗標、卻沒有補丁物件的部位，SyncVisuals 的 patch~ 印 obj=-
            StubClothing cBare = clothing("Bare13h", 10, 0.0F, 0.0F, new int[0], new int[0], new int[0], new int[0], new boolean[0]);
            cBare.getVisual().setBasicPatch(P2);
            me.getInventory().AddItem(cBare);
            me.getWornItems().setItem(ItemBodyLocation.SHIRT, cBare);
            ItemVisual vBare = copySpec(cBare);
            vBare.setDenimPatch(P2);
            sendVisuals(me, conn, List.of(c1.getVisual(), vBare),
                    List.of(copyPatchList(c1), List.of()), new int[]{c1.getCondition(), cBare.getCondition()});
            expect("13h 伺服器沒有補丁物件時 patch~ 印 obj=-", !rows(log, " patch~ part=2 vis=1>3 obj=-").isEmpty());
        } else if (observe) {
            // observe 的 SyncVisuals 比對原版套用前後的補丁物件（2c 原版中途丟例外、走不到比對，這裡另送一包合法的）
            StubClothing cObs = clothing("Obs13g", 10, 0.0F, 0.0F, new int[0], new int[]{1}, new int[]{5}, new int[]{1}, new boolean[]{false});
            me.getInventory().AddItem(cObs);
            me.getWornItems().setItem(ItemBodyLocation.SHIRT, cObs);
            ItemVisual vObs = copySpec(cObs);
            vObs.setDenimPatch(P1);
            sendVisuals(me, conn, List.of(c1.getVisual(), vObs),
                    List.of(copyPatchList(c1), List.of(new PatchSpec(1, 10, 2, true))), new int[]{c1.getCondition(), cObs.getCondition()});
            expect("13g observe SyncVisuals patch~ 印套用前後兩端補丁值", !rows(log, " patch~ part=1 obj=5/1/0>10/2/1").isEmpty());
        }

        // -----------------------------------------------------------------
        // 14. log 格式（observe 帶 cond=）、off 與 vanilla 驗證
        // -----------------------------------------------------------------
        if (guard || observe) {
            String verb = guard ? " kept " : " logged ";
            List<String> rows = rows(log, verb);
            expect("14 首次生效行 mode=" + (guard ? "on" : "observe"),
                    rows(log, TAG + " 首次生效 mode=" + (guard ? "on" : "observe") + ".").size() == 1);
            expect("14 世界容器 log 含 where=world", !rows(log, verb + "via=SyncItemFields where=world item=Base.WorldCoat7#").isEmpty());
            expect("14 SyncVisuals log 含 hole-=", !rows(log, guard ? "hole-=2" : "hole-=1").isEmpty());
            expect("14 SyncVisuals log 含 blood-= 與 dirt-=", !rows(log, "blood-=").isEmpty() && !rows(log, "dirt-=").isEmpty());
            expect("14 patch+ / patch~ log 格式", !rows(log, "patch+ part=").isEmpty() && !rows(log, "patch~ part=").isEmpty());
            // 方向一律「伺服器>送來的」：2a SyncItemFields 的 P1（伺服器 5/1/0、封包 10/3/hasHole）
            expect("14 patch~ SyncItemFields 印兩端補丁值", !rows(log, " patch~ part=1 obj=5/1/0>10/3/1").isEmpty());
            if (guard) {
                // 2c SyncVisuals：P1 伺服器 basic（mask 1）、封包 denim（mask 2），伺服器補丁物件 5/1/0
                expect("14 patch~ SyncVisuals 印外觀 mask 兩端與伺服器補丁", !rows(log, " patch~ part=1 vis=1>2 obj=5/1/0").isEmpty());
            }
            if (observe) {
                expect("14 observe 帶 cond= 差異", !rows(log, "cond=10\u21926").isEmpty());
            }
            expect("14 印出的記錄不空（" + rows.size() + " 行）", !rows.isEmpty());
        } else if ("off".equals(mode)) {
            expect("14 off：零 refused、首次生效 mode=off、無 kept/logged 行",
                    guardLong("refusedForTest") == 0
                    && rows(log, TAG + " 首次生效 mode=off.").size() == 1
                    && rows(log, " kept ", " logged ").isEmpty());
        }

        // -----------------------------------------------------------------
        // 15. log 限流（每 10 秒 20 行）與 suppressed / quiet 計數
        // -----------------------------------------------------------------
        if (guard || observe) {
            long sup0 = guardLong("suppressedForTest");
            long ref0 = guardLong("refusedForTest");
            long q0 = guardLong("quietForTest");
            StubClothing c15 = clothing("Limit15", 10, 0.0F, 0.0F, new int[0], new int[0], new int[0], new int[0], new boolean[0]);
            me.getInventory().AddItem(c15);
            for (int i = 0; i < 25; i++) {
                sendFields(c15, INV, me, conn, new ItemVisual(), List.of(new PatchSpec(2, 5, 1, false)), 10);
                if (observe) {
                    c15.removeAllPatches();
                }
            }
            expect("15 連送 25 包觸發限流（refused+25、suppressed 增加、quiet 不增加）",
                    guardLong("refusedForTest") == ref0 + 25
                    && guardLong("suppressedForTest") > sup0
                    && guardLong("quietForTest") == q0);
        }

        if (failed > 0) {
            OUT.println("clothing-state-guard FAIL " + failed + " 項");
            System.exit(1);
        }
        OUT.println("clothing-state-guard OK mode=" + mode);
    }

    /** 日誌鏈拋例外：保護照做、原版照常跑完、只計 anomalies；改拋 OutOfMemoryError 時照常外拋。 */
    private static void logThrow() throws Exception {
        DebugType.General.setLogSeverity(LogSeverity.All);
        DebugLog.getInstance().setStdOut(new java.io.OutputStream() {
            @Override public void write(int b) { explode(); }
            @Override public void write(byte[] b, int off, int len) { explode(); }
        });
        Throwable t = null;
        try {
            DebugLog.log("[ClothingStateGuardTest] self-check");
        } catch (Throwable e) {
            t = e;
        }
        expect("自驗：DebugLog.log 真的拋例外（" + t + "）", t instanceof IllegalStateException);

        StubClothing c = clothing("LogThrowCloth", 10, 0.0F, 0.0F, new int[]{0}, new int[]{1}, new int[]{5}, new int[]{1}, new boolean[]{false});
        me.getInventory().AddItem(c);
        me.getWornItems().setItem(ItemBodyLocation.SHIRT, c);
        t = null;
        try {
            sendFields(c, INV, me, conn, new ItemVisual(), List.of(new PatchSpec(2, 9, 3, true)), 10);
        } catch (Throwable e) {
            t = e;
        }
        expect("首次生效與 kept 記錄拋例外：processServer 照常跑完、不外拋、補丁與洞留伺服器值、anomalies 2（" + t + "）",
                t == null && c.getPatchesNumber() == 1 && c.getPatchType(P1) != null
                && c.getVisual().getHole(P0) > 0.0F && guardLong("anomaliesForTest") == 2);

        oom = true;
        t = null;
        try {
            sendFields(c, INV, me, conn, new ItemVisual(), List.of(new PatchSpec(2, 9, 3, true)), 10);
        } catch (Throwable e) {
            t = e;
        }
        expect("Error 照常外拋：日誌鏈拋 OutOfMemoryError 時不被吞，從 processServer 拋出（" + t + "）", t instanceof OutOfMemoryError);
        OUT.println(failed == 0 ? "clothing-state-guard OK mode=logthrow" : "clothing-state-guard FAIL " + failed + " 項");
        System.exit(failed == 0 ? 0 : 1);
    }

    private static void explode() {
        if (oom) {
            throw new OutOfMemoryError("<test> logger oom");
        }
        throw new IllegalStateException("<test> logger exploded");
    }

    // ---- 真實封包流程 ----

    private static SyncItemFieldsPacket sendFields(
            InventoryItem item, ContainerID.ContainerType type, IsoPlayer owner, UdpConnection c,
            ItemVisual sentVis, List<PatchSpec> sentPatches, int cond) throws Exception {
        return sendFields(item, type, owner, null, c, sentVis, sentPatches, cond, 0.0F, 0.0F);
    }

    private static SyncItemFieldsPacket sendFields(
            InventoryItem item, ContainerID.ContainerType type, IsoPlayer owner, ItemContainer customBox, UdpConnection c,
            ItemVisual sentVis, List<PatchSpec> sentPatches, int cond, float dirtyness, float bloodLevel) throws Exception {
        SyncItemFieldsPacket p = fieldsPacket(item, type, owner, customBox, sentVis, sentPatches, cond, dirtyness, bloodLevel);
        p.processServer(PacketTypes.PacketType.SyncItemFields, c);
        return p;
    }

    private static SyncItemFieldsPacket fieldsPacket(
            InventoryItem item, ContainerID.ContainerType type, IsoPlayer owner,
            ItemVisual sentVis, List<PatchSpec> sentPatches, int cond) throws Exception {
        return fieldsPacket(item, type, owner, null, sentVis, sentPatches, cond, 0.0F, 0.0F);
    }

    private static SyncItemFieldsPacket fieldsPacket(
            InventoryItem item, ContainerID.ContainerType type, IsoPlayer owner, ItemContainer customBox,
            ItemVisual sentVis, List<PatchSpec> sentPatches, int cond, float dirtyness, float bloodLevel) throws Exception {
        return fillFields(new SyncItemFieldsPacket(), item, type, owner, customBox, sentVis, sentPatches, cond, dirtyness, bloodLevel);
    }

    /** 把封包欄位填成指定物品與容器；7g 用它重用同一個封包物件。 */
    @SuppressWarnings({"rawtypes", "unchecked"})
    private static SyncItemFieldsPacket fillFields(SyncItemFieldsPacket p,
            InventoryItem item, ContainerID.ContainerType type, IsoPlayer owner, ItemContainer customBox,
            ItemVisual sentVis, List<PatchSpec> sentPatches, int cond, float dirtyness, float bloodLevel) throws Exception {
        ContainerID cid = (ContainerID) getField(SyncItemFieldsPacket.class, p, "containerId");
        ItemContainer box = customBox != null ? customBox : (owner != null ? owner.getInventory() : allocBox(item));
        if (owner != null && customBox == null && box.getItemWithID(item.id) == null) {
            box.AddItem(item);
        }
        setField(ContainerID.class, cid, "container", box);
        setField(ContainerID.class, cid, "containerType", type);
        if (owner != null) {
            cid.player.setPlayer(owner);
        }
        p.itemId = item.id;
        p.condition = cond;
        p.headCondition = item.getHeadCondition();
        p.haveBeenRepaired = item.getHaveBeenRepaired();
        p.uses = item.getCurrentUses();
        p.dirtyness = dirtyness;
        p.bloodLevel = bloodLevel;
        p.itemVisual = sentVis;
        if (sentPatches == null) {
            p.patches = null;
        } else {
            ArrayList list = new ArrayList();
            Class<?> patchCls = Class.forName("zombie.network.packets.SyncItemFieldsPacket$Patch");
            var ctor = patchCls.getDeclaredConstructor();
            ctor.setAccessible(true);
            Field fIdx = patchCls.getDeclaredField("partIndex");
            Field fPatch = patchCls.getDeclaredField("patch");
            fIdx.setAccessible(true);
            fPatch.setAccessible(true);
            for (PatchSpec ps : sentPatches) {
                Object entry = ctor.newInstance();
                fIdx.setInt(entry, ps.part);
                Clothing.ClothingPatch cp = new Clothing.ClothingPatch();
                cp.tailorLvl = ps.lvl;
                cp.fabricType = ps.fabric;
                cp.hasHole = ps.hasHole;
                fPatch.set(entry, cp);
                list.add(entry);
            }
            p.patches = list;
        }
        return p;
    }

    /** 用真 write 寫出後，跳過前段 header 並走真 SyncItemFieldsPacket.readItemVisual／readPatches 解回轉發的視覺與補丁。 */
    private static SyncItemFieldsPacket roundtripFieldsWrite(SyncItemFieldsPacket src) throws Exception {
        ByteBuffer buf = ByteBuffer.allocate(4096);
        src.write(new ByteBufferWriter(buf));
        buf.flip();
        SyncItemFieldsPacket dst = new SyncItemFieldsPacket();
        ByteBufferReader br = new ByteBufferReader(buf);
        SyncItemFieldsPacket probe = new SyncItemFieldsPacket();
        ByteBuffer hdr = ByteBuffer.allocate(2048);
        probe.itemVisual = null;
        probe.patches = null;
        ((ContainerID) getField(SyncItemFieldsPacket.class, probe, "containerId")).copy(
                (ContainerID) getField(SyncItemFieldsPacket.class, src, "containerId"));
        probe.itemId = src.itemId;
        probe.condition = src.condition;
        probe.headCondition = src.headCondition;
        probe.remoteControlId = src.remoteControlId;
        probe.uses = src.uses;
        probe.currentAmmoCount = src.currentAmmoCount;
        probe.haveBeenRepaired = src.haveBeenRepaired;
        probe.taintedWater = src.taintedWater;
        probe.wetness = src.wetness;
        probe.dirtyness = src.dirtyness;
        probe.bloodLevel = src.bloodLevel;
        probe.isCustomColor = src.isCustomColor;
        probe.color.set(src.color);
        probe.hungChange = src.hungChange;
        probe.actualWeight = src.actualWeight;
        probe.weight = src.weight;
        probe.alreadyReadPages = src.alreadyReadPages;
        probe.isCustomName = src.isCustomName;
        probe.customName = src.customName;
        probe.attachedSlot = src.attachedSlot;
        probe.attachedSlotType = src.attachedSlotType;
        probe.attachedToModel = src.attachedToModel;
        probe.hasFluidContainer = src.hasFluidContainer;
        probe.hasSharpness = src.hasSharpness;
        probe.moddata = src.moddata;
        probe.isFavorite = src.isFavorite;
        probe.write(new ByteBufferWriter(hdr));
        // probe 多寫了 hasVisual(1 byte=0) + patchesNum(1 byte=0) + hasMap(1 byte=0)，減 3 就是 itemVisual 起始位置
        int visualOffset = hdr.position() - 3;
        br.position(visualOffset);
        Method rVis = SyncItemFieldsPacket.class.getDeclaredMethod("readItemVisual", ByteBufferReader.class);
        Method rPat = SyncItemFieldsPacket.class.getDeclaredMethod("readPatches", ByteBufferReader.class);
        rVis.setAccessible(true);
        rPat.setAccessible(true);
        rVis.invoke(dst, br);
        rPat.invoke(dst, br);
        return dst;
    }

    /** 從真實 write 寫出的位元組讀取 dirtyness（[0]）與 bloodLevel（[1]），不直接讀寫出前的欄位。 */
    private static float[] readWireDirtyAndBlood(SyncItemFieldsPacket src) throws Exception {
        ByteBuffer buf = ByteBuffer.allocate(4096);
        src.write(new ByteBufferWriter(buf));
        buf.flip();
        ByteBuffer prefix = ByteBuffer.allocate(512);
        ByteBufferWriter pw = new ByteBufferWriter(prefix);
        ((ConnectionPlayer) getField(SyncItemFieldsPacket.class, src, "player")).write(pw);
        ((ContainerID) getField(SyncItemFieldsPacket.class, src, "containerId")).write(pw);
        int base = prefix.position();
        ByteBufferReader br = new ByteBufferReader(buf);
        br.position(base);
        for (int i = 0; i < 7; i++) { // itemId, condition, headCondition, remoteControlId, uses, currentAmmoCount, haveBeenRepaired
            br.getInt();
        }
        br.getBoolean(); // taintedWater
        br.getFloat();   // wetness
        return new float[]{br.getFloat(), br.getFloat()};
    }

    private static void sendClothing(IsoPlayer p, UdpConnection c, List<StubClothing> items, List<List<PatchSpec>> patchesPerItem)
            throws Exception {
        ByteBuffer buf = ByteBuffer.allocate(2048);
        ByteBufferWriter w = new ByteBufferWriter(buf);
        writeConnectionPlayer(w, p, c);
        w.putByte(items.size());
        for (int i = 0; i < items.size(); i++) {
            StubClothing cl = items.get(i);
            SyncClothingPacket.ItemDescription d = new SyncClothingPacket.ItemDescription();
            d.itemId = cl.id;
            d.itemType = cl.getFullType();
            d.location = cl.loc;
            d.textureChoice = 0;
            d.baseTexture = 0;
            d.tint = zombie.core.ImmutableColor.white;
            d.write(w);
            List<PatchSpec> ps = patchesPerItem.get(i);
            w.putByte(ps.size());
            for (PatchSpec s : ps) {
                w.putByte(s.part);
                w.putByte(s.lvl);
                w.putByte(s.fabric);
                w.putBoolean(s.hasHole);
            }
        }
        buf.flip();
        SyncClothingPacket pkt = new SyncClothingPacket();
        pkt.parse(new ByteBufferReader(buf), c);
        pkt.processServer(PacketTypes.PacketType.SyncClothing, c);
    }

    private static boolean sendVisuals(
            IsoPlayer p, UdpConnection c, List<ItemVisual> visuals, List<List<PatchSpec>> patchesPerItem, int[] conds) throws Exception {
        SyncVisualsPacket pkt = writeAndParseVisuals(p, c, visuals, patchesPerItem, conds);
        if (!pkt.isConsistent(c)) {
            return false;
        }
        pkt.processServer(PacketTypes.PacketType.SyncVisuals, c);
        return true;
    }

    private static SyncVisualsPacket writeAndParseVisuals(
            IsoPlayer p, UdpConnection c, List<ItemVisual> visuals, List<List<PatchSpec>> patchesPerItem, int[] conds) throws Exception {
        ByteBuffer buf = ByteBuffer.allocate(8192);
        ByteBufferWriter w = new ByteBufferWriter(buf);
        writeConnectionPlayer(w, p, c);
        w.putByte(visuals.size());
        for (int i = 0; i < visuals.size(); i++) {
            writeVisualEntry(w, visuals.get(i), patchesPerItem.get(i), 0.0F, 0.0F, conds[i]);
        }
        w.putBoolean(false); // no handWeapon trailer
        buf.flip();
        SyncVisualsPacket pkt = new SyncVisualsPacket();
        pkt.parse(new ByteBufferReader(buf), c);
        return pkt;
    }

    private static void writeVisualEntry(
            ByteBufferWriter w, ItemVisual iv, List<PatchSpec> ps, float dirtiness, float bloodLevel, int cond) {
        for (int j = 0; j < PARTS; j++) {
            BloodBodyPartType part = BloodBodyPartType.FromIndex(j);
            w.putBoolean(iv.getBasicPatch(part) != 0.0F);
            w.putBoolean(iv.getDenimPatch(part) != 0.0F);
            w.putBoolean(iv.getLeatherPatch(part) != 0.0F);
            w.putBoolean(iv.getHole(part) != 0.0F);
            w.putFloat(iv.getDirt(part));
            w.putFloat(iv.getBlood(part));
        }
        w.putByte(ps.size());
        for (PatchSpec s : ps) {
            w.putByte(s.part);
            w.putByte(s.lvl);
            w.putByte(s.fabric);
            w.putBoolean(s.hasHole);
        }
        if (cond >= 0) {
            w.putBoolean(true); // clothing trailer
            w.putFloat(dirtiness);
            w.putFloat(bloodLevel);
            w.putInt(cond);
        } else {
            w.putBoolean(false); // non-Clothing wearable
        }
    }

    private static void writeConnectionPlayer(ByteBufferWriter w, IsoPlayer p, UdpConnection c) {
        short idx = -1;
        if (c != null && c.players != null) {
            for (short i = 0; i < c.players.length; i++) {
                if (c.players[i] == p) {
                    idx = i;
                    break;
                }
            }
        }
        w.putShort(idx);
    }

    // ---- 替身與工具 ----

    private record PatchSpec(int part, int lvl, int fabric, boolean hasHole) {}

    public static class StubClothing extends Clothing {
        public ItemBodyLocation loc = ItemBodyLocation.SHIRT;
        public ItemVisual stubVisual;

        public StubClothing() {
            super(null, null, null, (String) null, null, null);
        }

        @Override public ItemBodyLocation getBodyLocation() { return loc; }
        @Override public ItemVisual getVisual() { return stubVisual; }
    }

    /** 12a／12c：getPatchType() 拋例外以模擬 helper 例外。 */
    public static class ThrowPatchClothing extends StubClothing {
        @Override
        public Clothing.ClothingPatch getPatchType(BloodBodyPartType part) {
            throw new IllegalStateException("<test> patch boom");
        }
    }

    public static class Engine extends UdpEngine {
        public Engine() throws java.net.ConnectException {
            super(0, 0, 0, null, false);
        }

        @Override
        public UdpConnection getActiveConnection(long guid) {
            return CONN_BY_GUID.get(guid);
        }
    }

    private static int patchPartIndex(Object patchObj) throws Exception {
        Field f = Class.forName("zombie.network.packets.SyncItemFieldsPacket$Patch").getDeclaredField("partIndex");
        f.setAccessible(true);
        return f.getInt(patchObj);
    }

    private static Clothing.ClothingPatch patchPayload(Object patchObj) throws Exception {
        Field f = Class.forName("zombie.network.packets.SyncItemFieldsPacket$Patch").getDeclaredField("patch");
        f.setAccessible(true);
        return (Clothing.ClothingPatch) f.get(patchObj);
    }

    private static int patchTailorLvl(Object patchObj) throws Exception {
        return patchPayload(patchObj).tailorLvl;
    }

    private static int patchFabricType(Object patchObj) throws Exception {
        return patchPayload(patchObj).fabricType;
    }

    private static boolean patchHasHole(Object patchObj) throws Exception {
        return patchPayload(patchObj).hasHole;
    }

    private static StubClothing clothing(
            String type, int cond, float dirt, float blood,
            int[] holeParts, int[] patchParts, int[] lvls, int[] fabrics, boolean[] hasHoles) throws Exception {
        StubClothing c = alloc(StubClothing.class);
        initClothing(c, type, cond);
        for (int hp : holeParts) {
            c.getVisual().setHole(BloodBodyPartType.FromIndex(hp));
        }
        for (int i = 0; i < patchParts.length; i++) {
            BloodBodyPartType pt = BloodBodyPartType.FromIndex(patchParts[i]);
            c.addPatchForSync(patchParts[i], lvls[i], fabrics[i], hasHoles[i]);
            if (fabrics[i] == 1) {
                c.getVisual().setBasicPatch(pt);
            } else if (fabrics[i] == 2) {
                c.getVisual().setDenimPatch(pt);
            } else if (fabrics[i] == 3) {
                c.getVisual().setLeatherPatch(pt);
            }
        }
        if (dirt > 0.0F) {
            c.getVisual().setDirt(P0, dirt);
            BloodClothingType.calcTotalDirtLevel(c);
        }
        if (blood > 0.0F) {
            c.getVisual().setBlood(P0, blood);
            BloodClothingType.calcTotalBloodLevel(c);
        }
        return c;
    }

    private static void initClothing(StubClothing c, String type, int cond) throws Exception {
        c.id = nextId++;
        c.loc = ItemBodyLocation.SHIRT;
        setField(InventoryItem.class, c, "conditionMax", 10);
        c.setConditionWhileLoading(cond);
        setField(InventoryItem.class, c, "table", new KahluaTableImpl(new LinkedHashMap<>()));
        setField(InventoryItem.class, c, "module", "Base");
        setField(InventoryItem.class, c, "name", type);
        setField(InventoryItem.class, c, "remoteControlId", -1);
        setField(InventoryItem.class, c, "type", type);
        setField(InventoryItem.class, c, "fullType", "Base." + type);
        setField(InventoryItem.class, c, "col", new Color(1.0F, 1.0F, 1.0F, 1.0F));
        ItemVisual iv = new ItemVisual();
        iv.setInventoryItem(c);
        c.stubVisual = iv;
        setField(InventoryItem.class, c, "visual", iv);
        ArrayList<BloodClothingType> bcts = new ArrayList<>();
        bcts.add(BloodClothingType.UpperBody);
        bcts.add(BloodClothingType.Hands);
        setField(InventoryItem.class, c, "bloodClothingType", bcts);
    }

    private static ItemVisual copySpec(Clothing c) {
        ItemVisual iv = new ItemVisual();
        if (c.getVisual() != null) {
            iv.copyBlood(c.getVisual());
            iv.copyDirt(c.getVisual());
            iv.copyHoles(c.getVisual());
            iv.copyPatches(c.getVisual());
        }
        return iv;
    }

    private static List<PatchSpec> copyPatchList(Clothing c) {
        List<PatchSpec> out = new ArrayList<>();
        for (int i = 0; i < PARTS; i++) {
            Clothing.ClothingPatch p = c.getPatchType(BloodBodyPartType.FromIndex(i));
            if (p != null) {
                out.add(new PatchSpec(i, p.tailorLvl, p.fabricType, p.hasHole));
            }
        }
        return out;
    }

    private static InventoryContainer allocBag(String type) throws Exception {
        InventoryContainer bag = alloc(InventoryContainer.class);
        bag.id = nextId++;
        bag.setCanBeEquipped(ItemBodyLocation.BACK);
        setField(InventoryItem.class, bag, "conditionMax", 10);
        bag.setConditionWhileLoading(10);
        setField(InventoryItem.class, bag, "table", new KahluaTableImpl(new LinkedHashMap<>()));
        setField(InventoryItem.class, bag, "module", "Base");
        setField(InventoryItem.class, bag, "name", type);
        setField(InventoryItem.class, bag, "remoteControlId", -1);
        setField(InventoryItem.class, bag, "type", type);
        setField(InventoryItem.class, bag, "fullType", "Base." + type);
        setField(InventoryItem.class, bag, "col", new Color(1.0F, 1.0F, 1.0F, 1.0F));
        Item scriptItem = alloc(Item.class);
        ClothingItem ci = alloc(ClothingItem.class);
        Class<?> privCls = Class.forName("zombie.asset.Asset$PRIVATE");
        Object priv = alloc(privCls);
        setField(privCls, priv, "currentState", Asset.State.READY);
        setField(Asset.class, ci, "priv", priv);
        setField(Item.class, scriptItem, "clothingItemAsset", ci);
        setField(InventoryItem.class, bag, "scriptItem", scriptItem);
        ItemVisual iv = new ItemVisual();
        iv.setInventoryItem(bag);
        setField(InventoryItem.class, bag, "visual", iv);
        return bag;
    }

    private static ItemContainer allocBox(InventoryItem item) throws Exception {
        ItemContainer box = alloc(ItemContainer.class);
        ArrayList<InventoryItem> items = new ArrayList<>();
        items.add(item);
        setField(ItemContainer.class, box, "items", items);
        item.setContainer(box);
        return box;
    }

    private static ItemContainer allocGroundBox(InventoryItem item) throws Exception {
        ItemContainer box = allocBox(item);
        box.parent = null;
        box.sourceGrid = alloc(IsoGridSquare.class);
        return box;
    }

    private static ItemContainer allocCrateBox(InventoryItem item) throws Exception {
        ItemContainer box = allocBox(item);
        box.parent = alloc(IsoObject.class);
        box.sourceGrid = alloc(IsoGridSquare.class);
        return box;
    }

    private static IsoPlayer player(short id, String name) throws Exception {
        IsoPlayer p = alloc(IsoPlayer.class);
        p.onlineId = id;
        p.username = name;
        setField(p.getClass(), p, "ecsComponentMap", new HashMap<>());
        p.square = alloc(IsoGridSquare.class);
        setField(zombie.characters.IsoGameCharacter.class, p, "readBooks", new ArrayList<>());
        BodyLocationGroup group = new BodyLocationGroup("Test");
        for (ItemBodyLocation loc : List.of(ItemBodyLocation.JACKET, ItemBodyLocation.SHIRT, ItemBodyLocation.SHOES, ItemBodyLocation.BACK)) {
            group.getOrCreateLocation(loc);
        }
        setField(zombie.characters.IsoGameCharacter.class, p, "wornItems", new WornItems(group));
        ItemContainer inv = alloc(ItemContainer.class);
        setField(ItemContainer.class, inv, "items", new ArrayList<InventoryItem>());
        inv.parent = p;
        setField(zombie.characters.IsoGameCharacter.class, p, "inventory", inv);
        return p;
    }

    public static class Conn extends UdpConnection {
        public Conn() {
            super(null, 0L, 0);
        }

        @Override
        public boolean isRelevantTo(float x, float y) {
            return true;
        }
    }

    /** 7a／7e 數轉發用：isFullyConnected() 為 true，isRelevantTo 計數後回 false，避免原版真的送包。 */
    public static class ForwardProbeConn extends UdpConnection {
        public int calls;

        public ForwardProbeConn() {
            super(null, 0L, 0);
        }

        @Override
        public boolean isFullyConnected() {
            return true;
        }

        @Override
        public boolean isRelevantTo(float x, float y) {
            calls++;
            return false;
        }
    }

    private static UdpConnection conn(long guid, Role role, IsoPlayer... players) throws Exception {
        Conn c = alloc(Conn.class);
        c.players = new IsoPlayer[4];
        for (int i = 0; i < players.length; i++) {
            c.players[i] = players[i];
            GameServer.PlayerToAddressMap.put(players[i], guid);
        }
        setField(UdpConnection.class, c, "connectedGuid", guid);
        c.setRole(role != null ? role : new Role("user"));
        CONN_BY_GUID.put(guid, c);
        return c;
    }

    private static KahluaTable table(Object... kv) {
        KahluaTable t = new KahluaTableImpl(new LinkedHashMap<>());
        for (int i = 0; i < kv.length; i += 2) {
            t.rawset(kv[i], kv[i + 1]);
        }
        return t;
    }

    private static int staticInt(String name) throws Exception {
        Field f = Class.forName(GUARD).getDeclaredField(name);
        f.setAccessible(true);
        return f.getInt(null);
    }

    private static long guardLong(String name) throws Exception {
        Method m = Class.forName(GUARD).getDeclaredMethod(name);
        m.setAccessible(true);
        return (long) m.invoke(null);
    }

    private static ByteArrayOutputStream captureLog() {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        DebugType.General.setLogSeverity(LogSeverity.All);
        DebugLog.getInstance().setStdOut(buf);
        return buf;
    }

    private static List<String> rows(ByteArrayOutputStream log, String... any) {
        List<String> out = new ArrayList<>();
        for (String line : log.toString(StandardCharsets.UTF_8).split("\\R")) {
            for (String s : any) {
                if (line.contains(TAG) && line.contains(s)) {
                    out.add(line);
                    break;
                }
            }
        }
        return out;
    }

    private static Object getField(Class<?> type, Object target, String name) throws Exception {
        Field f = findField(type, name);
        f.setAccessible(true);
        return f.get(target);
    }

    private static void setField(Class<?> type, Object target, String name, Object value) throws Exception {
        Field f = findField(type, name);
        f.setAccessible(true);
        f.set(target, value);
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
        OUT.println((ok ? "csg2 pass " : "csg2 FAIL ") + what);
        if (!ok) {
            failed++;
        }
    }

    private ClothingStateGuardTest() {}
}
