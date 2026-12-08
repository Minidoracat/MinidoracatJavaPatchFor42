package zombie.network.packets;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.Locale;

import zombie.characterTextures.BloodBodyPartType;
import zombie.characterTextures.BloodClothingType;
import zombie.characters.IsoPlayer;
import zombie.core.MdcTimedActionProbe;
import zombie.core.network.ByteBufferReader;
import zombie.core.raknet.UdpConnection;
import zombie.core.skinnedmodel.visual.ItemVisual;
import zombie.core.skinnedmodel.visual.ItemVisuals;
import zombie.debug.DebugLog;
import zombie.inventory.InventoryItem;
import zombie.inventory.ItemContainer;
import zombie.inventory.types.Clothing;
import zombie.network.GameServer;
import zombie.network.IConnection;
import zombie.network.PacketTypes;
import zombie.network.fields.ContainerID;

/**
 * W115 衣物狀態同步的伺服器端驗證（docs/patches.md 2dw）。
 *
 * <p>涵蓋三個封包的衣物狀態（補丁、破洞、各部位血與髒、以及 SyncVisuals 尾端耐久）：
 * <ul>
 *   <li>補丁（新增、移除、等級、布料、hasHole 與補丁外觀）：一律留伺服器的。</li>
 *   <li>破洞：送出者自己身上只收「伺服器該部位沒有補丁」的新增，不收移除；其他容器一律留伺服器的。</li>
 *   <li>各部位血、髒：送出者自己身上取 {@code max(伺服器, 客戶端)}，其他容器一律留伺服器的。{@code SyncVisuals} 收下變高的部位時重算總量；
 *       {@code SyncItemFields} 跟原版一樣不動伺服器的總量。</li>
 *   <li>{@code SyncVisuals} 尾端耐久：一律留伺服器的（鞋子踩踏走 {@code SyncItemFields}，由 W112 管）。</li>
 * </ul>
 * 背包等不是 {@code Clothing} 的穿戴物照原版。原版會把地上物品的 {@code SyncItemFields} 轉發給附近玩家；
 * on 時轉發的補丁、外觀與總血髒換成伺服器的，這一包的衣物處理出過例外就不轉發。有 {@code EditItem} 權限的連線照原版。
 *
 * <p>開關：{@code -Dmdc.clothingStateGuard=on|observe|off}，預設 on；observe 只記不改。要重啟。
 */
public final class MdcClothingStateGuard {
    private static final String TAG = "[MinidoracatJavaPatch][ClothingStateGuard]";

    static final int OFF = 0;
    static final int OBSERVE = 1;
    static final int ON = 2;
    static final int MODE = mode();

    private static final int PARTS = BloodBodyPartType.MAX.index();
    /** ItemVisual 的血／髒存成 unsigned byte（1/255 ≈ 0.00392）；差 1 步以內不算差異。 */
    private static final float BLOOD_DIRT_EPS = 1.0F / 255.0F + 1e-6F;
    /** 送出者自己身上血／髒降幅超過此門檻才印行，否則只計 quiet。 */
    private static final float LOUD_BLOOD_DIRT = 0.05F;
    /** log 行的差異備註上限（字元）。 */
    private static final int NOTE_CAP = 256;
    private static final long WINDOW_NS = 10_000_000_000L;
    private static final int WINDOW_CAP = 20;

    // 封包處理在主迴圈單執行緒（同 W112／W114）：per-packet 狀態放 static，入口先清。
    private static boolean announced;
    private static long refused;
    private static long quiet;
    private static long suppressed;
    private static long anomalies;
    private static long windowStartNs;
    private static int windowCount;

    // ---- SyncItemFieldsPacket (fields / removeAllPatches / addPatchForSync) ----
    private static boolean fieldsKeepPatches;
    private static boolean fieldsActive;
    private static boolean fieldsSwapped;
    private static int fieldsSkipCount;
    private static boolean fieldsOwn;
    private static SyncItemFieldsPacket fieldsPacket;
    private static UdpConnection fieldsConn;
    private static Clothing fieldsClothing;
    private static List<?> fieldsServerPatches;
    private static int fieldsExpectedPatches;
    private static int fieldsSeenPatches;
    private static final Clothing.ClothingPatch[] FIELDS_SRV_PATCHES = new Clothing.ClothingPatch[PARTS];
    private static final boolean[] FIELDS_SEEN_PART = new boolean[PARTS];
    private static final StringBuilder FIELDS_NOTE = new StringBuilder();
    private static boolean fieldsHasDiff;
    private static boolean fieldsLoud;
    /** on 時衣物處理出過例外的那一包：轉發內容不可信，{@link #forward} 不轉發。下一包 {@link #fields} 開頭清掉。 */
    private static SyncItemFieldsPacket fieldsNoForward;

    // ---- SyncClothingPacket (clothingParse / clothingItem) ----
    private static ByteBufferReader clothingBuf;
    private static IConnection clothingConn;

    // ---- SyncVisualsPacket (visualsList / visualsApply) ----
    private static IsoPlayer visPlayer;
    private static UdpConnection visConn;
    private static boolean visExempt;
    private static ItemVisual[] visServer;
    private static ItemVisual[] visScratch;
    private static ItemVisual[] visBefore;
    private static Clothing.ClothingPatch[][] visPatchesBefore;
    private static int[] visCondBefore;

    private MdcClothingStateGuard() {
    }

    // =========================================================================
    // 入口 1–3：SyncItemFieldsPacket
    // =========================================================================

    /** {@code MdcItemStatsGuard.fieldsBegin} 第三行（W114 之後、W112 開關之前）。不得把例外丟給原版。 */
    public static void fields(SyncItemFieldsPacket p, UdpConnection c) {
        fieldsNoForward = null;
        clearFieldsState();
        announce();
        if (MODE == OFF) {
            return;
        }
        try {
            if (MdcItemStatsGuard.exempt(c)) {
                return;   // 先判豁免：EditItem 的包不讀容器，反射出錯也不會被標成不轉發
            }
            ContainerID cid = (ContainerID) MdcItemModDataGuard.CONTAINER_ID.get(p);
            ItemContainer container = cid.getContainer();
            InventoryItem item = container != null ? container.getItemWithID(p.itemId) : null;
            if (!(item instanceof Clothing clothing)) {
                return;
            }
            boolean own = MdcItemStatsGuard.own(cid);
            for (int i = 0; i < PARTS; i++) {
                FIELDS_SRV_PATCHES[i] = clothing.getPatchType(BloodBodyPartType.FromIndex(i));
                FIELDS_SEEN_PART[i] = false;
            }

            ItemVisual srvVisual = clothing.getVisual();
            if (p.itemVisual != null && srvVisual != null) {
                ItemVisual merged = MODE == ON ? new ItemVisual() : null;
                boolean[] visFlags = mergeVisual(
                        srvVisual, p.itemVisual, merged, FIELDS_SRV_PATCHES, own,
                        FIELDS_NOTE, false, null, null);
                if (visFlags[0]) {
                    fieldsHasDiff = true;
                }
                if (visFlags[1]) {
                    fieldsLoud = true;
                }
                if (MODE == ON) {
                    p.itemVisual = merged;
                }
            }

            if (MODE == ON) {
                // 原版只轉發地上的物品（processServer 末段：容器沒有 parent 且有 sourceGrid）；轉發內容一律換成伺服器的。
                boolean forwards = container.getParent() == null && container.getSourceGrid() != null;
                if (srvVisual == null) {
                    p.itemVisual = null;
                } else if (p.itemVisual == null && forwards) {
                    p.itemVisual = copyVisual(srvVisual);
                }
                p.dirtyness = clothing.getDirtiness();
                p.bloodLevel = clothing.getBloodLevel();
                fieldsKeepPatches = true;
                fieldsServerPatches = forwards ? buildServerPatches(clothing) : null;
            }
            fieldsActive = true;
            fieldsOwn = own;
            fieldsPacket = p;
            fieldsConn = c;
            fieldsClothing = clothing;
            fieldsExpectedPatches = p.patches != null ? p.patches.size() : 0;
            fieldsSeenPatches = 0;
            fieldsSwapped = false;
        } catch (RuntimeException | ReflectiveOperationException | LinkageError e) {
            anomalies++;
            clearFieldsState();
            if (MODE == ON) {
                // 讀不到伺服器狀態時，伺服器的補丁與外觀不動，這一包也不轉發。
                fieldsKeepPatches = true;
                p.itemVisual = null;
                assignPatches(p, null);
                fieldsNoForward = p;
            }
            reportAnomaly("SyncItemFields", e);
        }
    }

    /** {@code SyncItemFieldsPacket.processClothing} 裡 {@code Clothing.removeAllPatches} 的同形改道。 */
    public static void removeAllPatches(Clothing clothing) {
        boolean block = fieldsKeepPatches && (fieldsClothing == null || clothing == fieldsClothing);
        if (!block) {
            clothing.removeAllPatches();
        }
        try {
            if (fieldsActive && clothing == fieldsClothing && fieldsExpectedPatches == 0) {
                int missing = countMissingPatches(FIELDS_SRV_PATCHES, FIELDS_SEEN_PART);
                if (missing > 0) {
                    FIELDS_NOTE.append(" patch-=").append(missing);
                    fieldsHasDiff = true;
                    if (!fieldsOwn) {
                        fieldsLoud = true;
                    }
                }
                finishFields();
                if (MODE == ON && fieldsPacket != null) {
                    assignPatches(fieldsPacket, fieldsServerPatches);
                    if (fieldsServerPatches != null && !fieldsServerPatches.isEmpty()) {
                        fieldsSwapped = true;
                        fieldsSkipCount = fieldsServerPatches.size();
                        fieldsActive = false;
                        return;
                    }
                }
                clearFieldsState();
            }
        } catch (RuntimeException | LinkageError e) {
            anomalies++;
            SyncItemFieldsPacket p = fieldsPacket;
            clearFieldsState();
            if (MODE == ON) {
                fieldsKeepPatches = true;
                if (p != null) {
                    assignPatches(p, null);
                    fieldsNoForward = p;
                }
            }
            reportAnomaly("SyncItemFields", e);
        }
    }

    /** {@code SyncItemFieldsPacket.processClothing} 裡 {@code Clothing.addPatchForSync} 的同形改道。 */
    public static void addPatchForSync(Clothing clothing, int partIdx, int tailorLvl, int fabricType, boolean hasHole) {
        if (fieldsSwapped) {
            if (--fieldsSkipCount <= 0) {
                clearFieldsState();
            }
            return;
        }
        boolean block = fieldsKeepPatches && (fieldsClothing == null || clothing == fieldsClothing);
        try {
            if (fieldsActive && clothing == fieldsClothing) {
                if (fieldsSeenPatches == 0 && MODE == ON && fieldsPacket != null) {
                    assignPatches(fieldsPacket, fieldsServerPatches);
                }
                if (notePatch(FIELDS_SRV_PATCHES, FIELDS_SEEN_PART, partIdx, tailorLvl, fabricType, hasHole, FIELDS_NOTE)) {
                    fieldsHasDiff = true;
                    fieldsLoud = true;
                }
                fieldsSeenPatches++;
                // observe：這筆補丁原版建不起來時下一行就丟例外，先把這一包的記錄寫出去。
                if (fieldsSeenPatches >= fieldsExpectedPatches
                        || (!block && Clothing.ClothingPatchFabricType.fromIndex(fabricType) == null)) {
                    int missing = countMissingPatches(FIELDS_SRV_PATCHES, FIELDS_SEEN_PART);
                    if (missing > 0) {
                        FIELDS_NOTE.append(" patch-=").append(missing);
                        fieldsHasDiff = true;
                        if (!fieldsOwn) {
                            fieldsLoud = true;
                        }
                    }
                    finishFields();
                    clearFieldsState();
                }
            }
        } catch (RuntimeException | LinkageError e) {
            anomalies++;
            SyncItemFieldsPacket p = fieldsPacket;
            clearFieldsState();
            if (MODE == ON) {
                fieldsKeepPatches = true;
                if (p != null) {
                    assignPatches(p, null);
                    fieldsNoForward = p;
                }
            }
            reportAnomaly("SyncItemFields", e);
        }
        if (!block) {
            clothing.addPatchForSync(partIdx, tailorLvl, fabricType, hasHole);
        }
    }

    /**
     * {@code SyncItemFieldsPacket.processServer} 裡唯一的 {@code sendToRelativeClients} 同形改道（原版只在地上的物品轉發）。
     * on 時這一包的衣物處理出過例外就不轉發，其他照原版。
     */
    public static void forward(SyncItemFieldsPacket p, PacketTypes.PacketType type, UdpConnection excluded, float x, float y) {
        SyncItemFieldsPacket skip = fieldsNoForward;
        fieldsNoForward = null;
        if (p == skip) {
            return;
        }
        p.sendToRelativeClients(type, excluded, x, y);
    }

    private static List<?> buildServerPatches(Clothing clothing) {
        if (clothing.getPatchesNumber() <= 0) {
            return null;
        }
        ItemContainer prev = clothing.getContainer();
        clothing.setContainer(null);
        SyncItemFieldsPacket tmp = new SyncItemFieldsPacket();
        try {
            tmp.setData(null, clothing);
        } catch (RuntimeException | LinkageError e) {
            clothing.setContainer(prev);
            throw e;
        }
        clothing.setContainer(prev);
        return tmp.patches;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static void assignPatches(SyncItemFieldsPacket p, List patches) {
        p.patches = patches;
    }

    private static void finishFields() {
        if (fieldsHasDiff) {
            record(fieldsConn, "SyncItemFields", fieldsOwn, fieldsClothing, FIELDS_NOTE.toString(), fieldsLoud);
        }
    }

    private static void clearFieldsState() {
        fieldsKeepPatches = false;
        fieldsActive = false;
        fieldsSwapped = false;
        fieldsSkipCount = 0;
        fieldsOwn = false;
        fieldsPacket = null;
        fieldsConn = null;
        fieldsClothing = null;
        fieldsServerPatches = null;
        fieldsExpectedPatches = 0;
        fieldsSeenPatches = 0;
        FIELDS_NOTE.setLength(0);
        fieldsHasDiff = false;
        fieldsLoud = false;
    }

    // =========================================================================
    // 入口 4–5：SyncClothingPacket
    // =========================================================================

    /** {@code SyncClothingPacket.parse} 頭部：記下這一包的 buffer 與連線，給 {@link #clothingItem} 使用。 */
    public static void clothingParse(ByteBufferReader b, IConnection c) {
        clothingBuf = b;
        clothingConn = c;
    }

    /**
     * {@code SyncClothingPacket.parseClothing} 裡 {@code ItemContainer.getItemWithID} 的同形改道。
     * <p>on 時回傳 null 讓原版吃掉補丁位元組但不修改衣物；observe 回原物品並用 absolute get 偷看差異。
     */
    public static InventoryItem clothingItem(ItemContainer container, int itemId) {
        InventoryItem item = container.getItemWithID(itemId);
        announce();
        if (MODE == OFF || !(item instanceof Clothing clothing)) {
            return item;
        }
        try {
            if (clothingBuf == null) {
                anomalies++;
                reportAnomaly("SyncClothing", new IllegalStateException("missing buffer"));
                return MODE == ON ? null : item;
            }
            if (MdcItemStatsGuard.exempt(clothingConn)) {
                return item;
            }
            ByteBuffer bb = clothingBuf.bb;
            int pos = bb.position();
            if (pos < bb.limit()) {
                int patchesNum = bb.get(pos);
                Clothing.ClothingPatch[] srvPatches = new Clothing.ClothingPatch[PARTS];
                boolean[] seen = new boolean[PARTS];
                for (int i = 0; i < PARTS; i++) {
                    srvPatches[i] = clothing.getPatchType(BloodBodyPartType.FromIndex(i));
                }
                StringBuilder note = new StringBuilder();
                boolean hasDiff = false;
                boolean loud = false;
                boolean truncated = patchesNum > 0 && pos + 1 + patchesNum * 4 > bb.limit();
                if (patchesNum > 0) {
                    for (int j = 0; j < patchesNum; j++) {
                        int off = pos + 1 + j * 4;
                        if (off + 4 > bb.limit()) {
                            break;
                        }
                        int partIdx = bb.get(off);
                        int tailorLvl = bb.get(off + 1);
                        int fabricType = bb.get(off + 2);
                        boolean hasHole = bb.get(off + 3) != 0;
                        if (notePatch(srvPatches, seen, partIdx, tailorLvl, fabricType, hasHole, note)) {
                            hasDiff = true;
                            loud = true;
                        }
                    }
                }
                if (!truncated) {
                    int missing = countMissingPatches(srvPatches, seen);
                    if (missing > 0) {
                        note.append(" patch-=").append(missing);
                        hasDiff = true;
                    }
                }
                if (hasDiff) {
                    record(clothingConn, "SyncClothing", true, clothing, note.toString(), loud);
                }
            }
            return MODE == ON ? null : item;
        } catch (RuntimeException | LinkageError e) {
            anomalies++;
            reportAnomaly("SyncClothing", e);
            return MODE == ON ? null : item;
        }
    }

    // =========================================================================
    // 入口 6–7：SyncVisualsPacket
    // =========================================================================

    /**
     * {@code SyncVisualsPacket.parse} 裡 {@code IsoPlayer.getItemVisuals} 的同形改道。
     * <p>on 時保留真陣列，並把 {@code out} 裡衣物那幾格換成空白 {@code ItemVisual}（零寫入伺服器的衣物）；
     * 背包等非 {@code Clothing} 的格子留給原版照寫。observe 時拍下真物件的視覺、補丁與耐久快照。
     */
    public static void visualsList(IsoPlayer player, ItemVisuals out) {
        player.getItemVisuals(out);
        clearVisualsState();
        announce();
        if (MODE == OFF) {
            return;
        }
        try {
            UdpConnection conn = GameServer.udpEngine != null ? GameServer.getConnectionFromPlayer(player) : null;
            if (MdcItemStatsGuard.exempt(conn)) {
                visExempt = true;
                return;
            }
            int n = out.size();
            visPlayer = player;
            visConn = conn;
            visServer = new ItemVisual[n];
            if (MODE == ON) {
                visScratch = new ItemVisual[n];
                for (int i = 0; i < n; i++) {
                    ItemVisual srv = out.get(i);
                    visServer[i] = srv;
                    if (srv != null && srv.getInventoryItem() instanceof Clothing) {
                        ItemVisual scratch = new ItemVisual();
                        visScratch[i] = scratch;
                        out.set(i, scratch);
                    }
                }
            } else {
                visBefore = new ItemVisual[n];
                visPatchesBefore = new Clothing.ClothingPatch[n][PARTS];
                visCondBefore = new int[n];
                for (int i = 0; i < n; i++) {
                    ItemVisual srv = out.get(i);
                    visServer[i] = srv;
                    visBefore[i] = copyVisual(srv);
                    if (srv != null && srv.getInventoryItem() instanceof Clothing cl) {
                        visCondBefore[i] = cl.getCondition();
                        for (int j = 0; j < PARTS; j++) {
                            visPatchesBefore[i][j] = cl.getPatchType(BloodBodyPartType.FromIndex(j));
                        }
                    }
                }
            }
        } catch (RuntimeException | LinkageError e) {
            anomalies++;
            clearVisualsState();
            reportAnomaly("SyncVisuals", e);
            if (MODE == ON) {
                try {
                    for (int i = 0; i < out.size(); i++) {
                        out.set(i, new ItemVisual());
                    }
                } catch (RuntimeException | LinkageError e2) {
                    anomalies++;
                }
            }
        }
    }

    /**
     * {@code SyncVisualsPacket.processServer} 頭部。on 時逐件合併並重算總量；observe 時比對快照與現值只記。
     * <p>每件各自照規則合併：中途出例外時，前面幾件已合併，後面的留伺服器值。
     */
    public static void visualsApply(SyncVisualsPacket packet, UdpConnection c) {
        IsoPlayer player = visPlayer;
        UdpConnection expectedConn = visConn;
        boolean exempt = visExempt;
        ItemVisual[] srvArr = visServer;
        ItemVisual[] scratchArr = visScratch;
        ItemVisual[] beforeArr = visBefore;
        Clothing.ClothingPatch[][] patchesBeforeArr = visPatchesBefore;
        int[] condBeforeArr = visCondBefore;
        clearVisualsState();

        announce();
        if (MODE == OFF || exempt || srvArr == null) {
            return;
        }
        boolean connMatch = expectedConn != null ? expectedConn == c : isPlayerOnConnection(player, c);
        if (!connMatch) {
            anomalies++;
            reportAnomaly("SyncVisuals", new IllegalStateException("connection mismatch"));
            return;
        }
        try {
            for (int i = 0; i < srvArr.length; i++) {
                ItemVisual srv = srvArr[i];
                if (srv == null || !(srv.getInventoryItem() instanceof Clothing clothing)) {
                    continue;
                }
                if (MODE == ON) {
                    ItemVisual sent = scratchArr[i];
                    if (sent == null) {
                        continue;
                    }
                    Clothing.ClothingPatch[] srvPatches = new Clothing.ClothingPatch[PARTS];
                    for (int j = 0; j < PARTS; j++) {
                        srvPatches[j] = clothing.getPatchType(BloodBodyPartType.FromIndex(j));
                    }
                    StringBuilder note = new StringBuilder();
                    boolean[] recalc = new boolean[2]; // [0]=bloodChanged, [1]=dirtChanged
                    boolean[] visFlags = mergeVisual(
                            srv, sent, srv, srvPatches, true, note, true, recalc, null);
                    boolean hasDiff = visFlags[0];
                    boolean loud = visFlags[1];
                    if (recalc[0]) {
                        BloodClothingType.calcTotalBloodLevel(clothing);
                    }
                    if (recalc[1]) {
                        BloodClothingType.calcTotalDirtLevel(clothing);
                    }
                    if (hasDiff) {
                        record(c, "SyncVisuals", true, clothing, note.toString(), loud);
                    }
                } else {
                    ItemVisual before = beforeArr[i];
                    Clothing.ClothingPatch[] pBefore = patchesBeforeArr[i];
                    if (before == null) {
                        continue;
                    }
                    StringBuilder note = new StringBuilder();
                    boolean[] visFlags = mergeVisual(
                            before, srv, null, pBefore, true, note, false, null, clothing);
                    boolean hasDiff = visFlags[0];
                    boolean loud = visFlags[1];
                    int curCond = clothing.getCondition();
                    if (curCond != condBeforeArr[i]) {
                        note.append(" cond=").append(curCond).append('\u2192').append(condBeforeArr[i]);
                        hasDiff = true;
                        loud = true;
                    }
                    if (hasDiff) {
                        record(c, "SyncVisuals", true, clothing, note.toString(), loud);
                    }
                }
            }
        } catch (RuntimeException | LinkageError e) {
            anomalies++;
            reportAnomaly("SyncVisuals", e);
        }
    }

    private static boolean isPlayerOnConnection(IsoPlayer player, UdpConnection c) {
        if (player == null || c == null || c.players == null) {
            return false;
        }
        for (IsoPlayer p : c.players) {
            if (p == player) {
                return true;
            }
        }
        return false;
    }

    private static ItemVisual copyVisual(ItemVisual src) {
        if (src == null) {
            return null;
        }
        ItemVisual copy = new ItemVisual();
        copy.copyBlood(src);
        copy.copyDirt(src);
        copy.copyHoles(src);
        copy.copyPatches(src);
        return copy;
    }

    private static void clearVisualsState() {
        visPlayer = null;
        visConn = null;
        visExempt = false;
        visServer = null;
        visScratch = null;
        visBefore = null;
        visPatchesBefore = null;
        visCondBefore = null;
    }

    // =========================================================================
    // 共用規則與記錄
    // =========================================================================

    /**
     * 比對並（當 {@code dst != null} 時）寫入合併後的 {@link ItemVisual}。
     *
     * @param srv          伺服器原始視覺（或 observe 下 parse 前的視覺快照）
     * @param sent         客戶端送來的視覺（或 observe 下 parse 後的現值）
     * @param dst          合併目標；可與 {@code srv} 相同或為新物件，{@code null} 代表只比對不寫入
     * @param srvPatches   伺服器現有 17 部位補丁
     * @param own          是否屬於送出者自己身上
     * @param note         差異備註
     * @param checkVisualPatch 是否檢查視覺補丁差異（SyncVisuals 走這條，因 SyncVisuals 沒有 patch 物件差異可看）
     * @param recalcOut    可為 null；若非 null，[0]=血有變高、[1]=髒有變高
     * @param observeCloth observe 時傳入衣物物件以比對補丁清單變化；其餘情況傳 null
     * @return {@code [hasDiff, loud]}
     */
    private static boolean[] mergeVisual(
            ItemVisual srv,
            ItemVisual sent,
            ItemVisual dst,
            Clothing.ClothingPatch[] srvPatches,
            boolean own,
            StringBuilder note,
            boolean checkVisualPatch,
            boolean[] recalcOut,
            Clothing observeCloth) {
        if (dst != null && dst != srv) {
            dst.copyPatches(srv);
        }
        int holesRemoved = 0;
        int holesAtPatch = 0;
        int holesAddedWorld = 0;
        float maxBloodDrop = 0.0F;
        float maxDirtDrop = 0.0F;
        float maxBloodGainWorld = 0.0F;
        float maxDirtGainWorld = 0.0F;
        int patchVisualMissing = 0;
        boolean hasDiff = false;
        boolean loud = false;

        for (int i = 0; i < PARTS; i++) {
            BloodBodyPartType part = BloodBodyPartType.FromIndex(i);
            boolean srvHole = srv.getHole(part) != 0.0F;
            boolean sentHole = sent.getHole(part) != 0.0F;
            boolean hasPatch = srvPatches != null && srvPatches[i] != null;

            boolean keepHole;
            if (srvHole) {
                keepHole = true;
                if (!sentHole) {
                    holesRemoved++;
                }
            } else if (sentHole) {
                if (own && !hasPatch) {
                    keepHole = true;
                } else {
                    keepHole = false;
                    if (own) {
                        holesAtPatch++;
                    } else {
                        holesAddedWorld++;
                    }
                }
            } else {
                keepHole = false;
            }
            if (dst != null) {
                if (keepHole) {
                    dst.setHole(part);
                } else if (dst == srv) {
                    dst.removeHole(i);
                }
            }

            float srvBlood = srv.getBlood(part);
            float sentBlood = sent.getBlood(part);
            float keepBlood;
            if (own) {
                if (sentBlood > srvBlood) {
                    keepBlood = sentBlood;
                    if (recalcOut != null) {
                        recalcOut[0] = true;
                    }
                } else {
                    keepBlood = srvBlood;
                    float drop = srvBlood - sentBlood;
                    if (Float.isNaN(sentBlood) || drop > BLOOD_DIRT_EPS) {
                        float d = Float.isNaN(sentBlood) ? srvBlood : drop;
                        if (d > maxBloodDrop) {
                            maxBloodDrop = d;
                        }
                    }
                }
            } else {
                keepBlood = srvBlood;
                if (Float.isNaN(sentBlood) || Math.abs(sentBlood - srvBlood) > BLOOD_DIRT_EPS) {
                    if (sentBlood > srvBlood) {
                        float g = sentBlood - srvBlood;
                        if (g > maxBloodGainWorld) {
                            maxBloodGainWorld = g;
                        }
                    } else {
                        float d = Float.isNaN(sentBlood) ? srvBlood : srvBlood - sentBlood;
                        if (d > maxBloodDrop) {
                            maxBloodDrop = d;
                        }
                    }
                }
            }
            if (dst != null && (dst != srv || keepBlood != srvBlood)) {
                if (keepBlood > 0.0F) {
                    dst.setBlood(part, keepBlood);
                }
            }

            float srvDirt = srv.getDirt(part);
            float sentDirt = sent.getDirt(part);
            float keepDirt;
            if (own) {
                if (sentDirt > srvDirt) {
                    keepDirt = sentDirt;
                    if (recalcOut != null) {
                        recalcOut[1] = true;
                    }
                } else {
                    keepDirt = srvDirt;
                    float drop = srvDirt - sentDirt;
                    if (Float.isNaN(sentDirt) || drop > BLOOD_DIRT_EPS) {
                        float d = Float.isNaN(sentDirt) ? srvDirt : drop;
                        if (d > maxDirtDrop) {
                            maxDirtDrop = d;
                        }
                    }
                }
            } else {
                keepDirt = srvDirt;
                if (Float.isNaN(sentDirt) || Math.abs(sentDirt - srvDirt) > BLOOD_DIRT_EPS) {
                    if (sentDirt > srvDirt) {
                        float g = sentDirt - srvDirt;
                        if (g > maxDirtGainWorld) {
                            maxDirtGainWorld = g;
                        }
                    } else {
                        float d = Float.isNaN(sentDirt) ? srvDirt : srvDirt - sentDirt;
                        if (d > maxDirtDrop) {
                            maxDirtDrop = d;
                        }
                    }
                }
            }
            if (dst != null && (dst != srv || keepDirt != srvDirt)) {
                if (keepDirt > 0.0F) {
                    dst.setDirt(part, keepDirt);
                }
            }

            if (observeCloth != null) {
                Clothing.ClothingPatch curPatch = observeCloth.getPatchType(part);
                Clothing.ClothingPatch oldPatch = srvPatches != null ? srvPatches[i] : null;
                if (oldPatch == null && curPatch != null) {
                    note.append(" patch+ part=").append(i).append(" lvl=").append(curPatch.tailorLvl).append(" fabric=").append(curPatch.fabricType);
                    hasDiff = true;
                    loud = true;
                } else if (oldPatch != null && curPatch == null) {
                    patchVisualMissing++;
                } else if (oldPatch != null && (oldPatch.tailorLvl != curPatch.tailorLvl
                        || oldPatch.fabricType != curPatch.fabricType || oldPatch.hasHole != curPatch.hasHole)) {
                    note.append(" patch~ part=").append(i).append(" obj=").append(patchText(oldPatch)).append('>').append(patchText(curPatch));
                    hasDiff = true;
                    loud = true;
                }
            } else if (checkVisualPatch) {
                int srvMask = visualPatchMask(srv, part);
                int sentMask = visualPatchMask(sent, part);
                if (srvMask != sentMask) {
                    if (srvMask == 0 && sentMask != 0) {
                        note.append(" patch+ part=").append(i).append(" lvl=? fabric=").append(fabricLabel(sentMask));
                        hasDiff = true;
                        loud = true;
                    } else if (sentMask == 0) {
                        patchVisualMissing++;
                    } else {
                        note.append(" patch~ part=").append(i).append(" vis=").append(srvMask).append('>').append(sentMask)
                                .append(" obj=").append(patchText(srvPatches != null ? srvPatches[i] : null));
                        hasDiff = true;
                        loud = true;
                    }
                }
            }
        }

        if (holesRemoved > 0) {
            note.append(" hole-=").append(holesRemoved);
            hasDiff = true;
            if (holesRemoved >= 2 || !own) {
                loud = true;
            }
        }
        if (holesAtPatch > 0) {
            note.append(" hole@patch=").append(holesAtPatch);
            hasDiff = true;
        }
        if (holesAddedWorld > 0) {
            note.append(" hole+=").append(holesAddedWorld);
            hasDiff = true;
            loud = true;
        }
        if (maxBloodDrop > 0.0F) {
            note.append(" blood-=").append(String.format(Locale.ROOT, "%.2f", maxBloodDrop));
            hasDiff = true;
            if (maxBloodDrop > LOUD_BLOOD_DIRT || !own) {
                loud = true;
            }
        }
        if (maxBloodGainWorld > 0.0F) {
            note.append(" blood+=").append(String.format(Locale.ROOT, "%.2f", maxBloodGainWorld));
            hasDiff = true;
            loud = true;
        }
        if (maxDirtDrop > 0.0F) {
            note.append(" dirt-=").append(String.format(Locale.ROOT, "%.2f", maxDirtDrop));
            hasDiff = true;
            if (maxDirtDrop > LOUD_BLOOD_DIRT || !own) {
                loud = true;
            }
        }
        if (maxDirtGainWorld > 0.0F) {
            note.append(" dirt+=").append(String.format(Locale.ROOT, "%.2f", maxDirtGainWorld));
            hasDiff = true;
            loud = true;
        }
        if (patchVisualMissing > 0) {
            note.append(" patch-=").append(patchVisualMissing);
            hasDiff = true;
            if (!own) {
                loud = true;
            }
        }
        return new boolean[]{hasDiff, loud};
    }

    private static int visualPatchMask(ItemVisual vis, BloodBodyPartType part) {
        int m = 0;
        if (vis.getBasicPatch(part) != 0.0F) {
            m |= 1;
        }
        if (vis.getDenimPatch(part) != 0.0F) {
            m |= 2;
        }
        if (vis.getLeatherPatch(part) != 0.0F) {
            m |= 4;
        }
        return m;
    }

    /** 單一種類印補丁布料編號（1／2／3）；多種類同時存在印原始外觀 mask {@code m<mask>}，免得和布料 3 混在一起。 */
    private static String fabricLabel(int mask) {
        return mask == 1 ? "1" : mask == 2 ? "2" : mask == 4 ? "3" : "m" + mask;
    }

    /** {@code patch~} 一端的補丁：{@code 等級/布料/hasHole(0|1)}；沒有補丁物件印 {@code -}。 */
    private static String patchText(Clothing.ClothingPatch p) {
        return p == null ? "-" : p.tailorLvl + "/" + p.fabricType + "/" + (p.hasHole ? 1 : 0);
    }

    private static boolean notePatch(
            Clothing.ClothingPatch[] srvPatches,
            boolean[] seen,
            int partIdx,
            int tailorLvl,
            int fabricType,
            boolean hasHole,
            StringBuilder note) {
        if (partIdx < 0 || partIdx >= PARTS || srvPatches[partIdx] == null) {
            note.append(" patch+ part=").append(partIdx).append(" lvl=").append(tailorLvl).append(" fabric=").append(fabricType);
            return true;
        }
        Clothing.ClothingPatch srv = srvPatches[partIdx];
        boolean dup = seen[partIdx];
        if (dup || srv.tailorLvl != tailorLvl || srv.fabricType != fabricType || srv.hasHole != hasHole) {
            note.append(" patch~ part=").append(partIdx).append(" obj=").append(patchText(srv)).append('>')
                    .append(tailorLvl).append('/').append(fabricType).append('/').append(hasHole ? 1 : 0).append(dup ? " dup" : "");
            seen[partIdx] = true;
            return true;
        }
        seen[partIdx] = true;
        return false;
    }

    private static int countMissingPatches(Clothing.ClothingPatch[] srvPatches, boolean[] seen) {
        int missing = 0;
        for (int i = 0; i < PARTS; i++) {
            if (srvPatches[i] != null && !seen[i]) {
                missing++;
            }
        }
        return missing;
    }

    private static void record(IConnection c, String via, boolean own, Clothing item, String notes, boolean loud) {
        refused++;
        if (!loud) {
            quiet++;
            return;
        }
        try {
            if (!allowLine()) {
                return;
            }
            String trimmed = notes.startsWith(" ") ? notes.substring(1) : notes;
            if (trimmed.length() > NOTE_CAP) {
                trimmed = trimmed.substring(0, NOTE_CAP) + "…";
            }
            DebugLog.log(TAG + " " + (MODE == ON ? "kept" : "logged") + " via=" + via + " where=" + (own ? "own" : "world")
                    + " item=" + (item != null ? item.getFullType() + "#" + item.getID() : "?")
                    + " " + trimmed
                    + " connectionPlayers=" + (c instanceof UdpConnection u ? MdcTimedActionProbe.connectionPlayers(u) : "?")
                    + " refused=" + refused + " quiet=" + quiet + " suppressed=" + suppressed + " anomalies=" + anomalies + ".");
        } catch (RuntimeException | LinkageError e) {
            anomalies++;
        }
    }

    private static void reportAnomaly(String via, Throwable cause) {
        try {
            if (allowLine()) {
                DebugLog.log(TAG + " anomaly via=" + via + " reason=" + cause.getClass().getSimpleName()
                        + " suppressed=" + suppressed + " anomalies=" + anomalies + ".");
            }
        } catch (RuntimeException | LinkageError e) {
            anomalies++;
        }
    }

    private static void announce() {
        if (announced) {
            return;
        }
        announced = true;
        try {
            DebugLog.log(TAG + " 首次生效 mode=" + (MODE == ON ? "on" : MODE == OBSERVE ? "observe" : "off") + ".");
        } catch (RuntimeException | LinkageError e) {
            anomalies++;
        }
    }

    private static boolean allowLine() {
        long now = System.nanoTime();
        if (windowStartNs == 0L || now - windowStartNs >= WINDOW_NS) {
            windowStartNs = now;
            windowCount = 0;
        }
        if (windowCount >= WINDOW_CAP) {
            suppressed++;
            return false;
        }
        windowCount++;
        return true;
    }

    private static int mode() {
        String m = System.getProperty("mdc.clothingStateGuard", "on").trim();
        if ("0".equals(m) || "off".equalsIgnoreCase(m)) {
            return OFF;
        }
        return "observe".equalsIgnoreCase(m) ? OBSERVE : ON;
    }

    // ---- 測試存取器 ----

    static long refusedForTest() {
        return refused;
    }

    static long quietForTest() {
        return quiet;
    }

    static long anomaliesForTest() {
        return anomalies;
    }

    static long suppressedForTest() {
        return suppressed;
    }
}
