package zombie.network.packets;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;

import zombie.characters.Capability;
import zombie.characters.IsoPlayer;
import zombie.characters.Role;
import zombie.core.MdcTimedActionProbe;
import zombie.core.raknet.UdpConnection;
import zombie.debug.DebugLog;
import zombie.entity.components.fluids.FluidContainer;
import zombie.inventory.InventoryItem;
import zombie.inventory.ItemContainer;
import zombie.inventory.types.DrainableComboItem;
import zombie.inventory.types.Food;
import zombie.network.IConnection;
import zombie.network.fields.ContainerID;
import zombie.network.fields.character.ConnectionPlayer;

/**
 * W112 物品數值同步的伺服器端驗證（docs/patches.md 2dt）。
 *
 * <p>客戶端送來的物品數值只在「讓物品變差」時採用：送出者自己身上的物品（背包、背包裡的袋子），耐久、電量、液體量只收較低的值；
 * 其他容器（世界物件、車、地上、屍體）的這些數值一律留伺服器的；修理次數只有伺服器修理會改，一律留伺服器的；ItemStats 的食物欄位、
 * 溫度、潮濕一律留伺服器的，食物名稱只收帶自訂名稱旗標的（原版改名選單一定帶）。掛點都在封包套用之前改寫封包欄位，原版的套用與轉發照跑，
 * 轉發出去的就是伺服器保留的值。ItemStats 的電量照送出端的編碼（{@code uses×useDelta}）還原格數，液體段不套用也不轉發。有
 * {@code EditItem} 權限的連線照原版，只有食物名稱這條一樣適用。
 *
 * <p>反方向：伺服器自己送 ItemStats 時，口渴、壓力、不開心、無聊送底值。原版送的是算過新鮮度、烹煮的值，客戶端存成底值又算一次。
 *
 * <p>開關：{@code -Dmdc.itemStatsGuard=on|observe|off}，預設 on；observe 只記不改。要重啟。
 */
public final class MdcItemStatsGuard {
    private static final String TAG = "[MinidoracatJavaPatch][ItemStatsGuard]";

    static final int OFF = 0;
    static final int OBSERVE = 1;
    static final int ON = 2;
    static final int MODE = mode();

    /** 液體量的比較容差（公升）。 */
    private static final float EPS = 0.001F;
    private static final long WINDOW_NS = 10_000_000_000L;
    private static final int WINDOW_CAP = 20;

    /** {@code SyncItemActivatedPacket.player} 是 private；找不到時 {@link #activatedBegin} 只計 anomalies、不碰封包。 */
    private static final Field ACTIVATED_PLAYER = activatedPlayerField();

    // 封包處理在主迴圈單執行緒（同 W82）：parse 的情境、這一包的記錄與計數都用 static。
    /** W127 {@code MdcItemRangeGuard.fieldsItem} 也讀這兩個。 */
    static SyncItemFieldsPacket parsePacket;
    static IConnection parseConnection;
    private static final StringBuilder NOTE = new StringBuilder();
    private static boolean loud;
    private static boolean announced;
    private static long refused;
    private static long quiet;
    private static long suppressed;
    private static long anomalies;
    private static long windowStartNs;
    private static int windowCount;

    private MdcItemStatsGuard() {
    }

    /** {@code ItemStatsPacket.processServer} 頭部：先跑 W127 的距離檢查，再夾數值。不得把例外丟給原版。 */
    public static void statsBegin(ItemStatsPacket p, UdpConnection c) {
        if (MdcItemRangeGuard.statsRefused(p, c)) {   // W127，自帶開關；不收時容器已改成「沒有」，原版不套用也不轉發
            return;
        }
        announce();
        if (MODE == OFF) {
            return;
        }
        InventoryItem item = null;
        try {
            ItemContainer container = p.containerId.getContainer();
            item = container != null ? container.getItemWithID(p.id) : null;
            if (item == null) {
                return;   // 找不到物品時原版也不套用
            }
            if (MODE == ON && p.isFood && !p.isCustomName && item instanceof Food food) {
                // 原版的改名選單一定帶旗標；沒帶的多半是送出者語言的翻譯，存下來別人看到的就是外語。和權限無關，EditItem 連線也一樣
                p.isCustomName = food.isCustomName();
                p.name = food.getDisplayName();
            }
            if (exempt(c)) {
                return;
            }
            boolean own = own(p.containerId);
            boolean apply = MODE == ON;
            NOTE.setLength(0);
            loud = false;
            int cond = item.getCondition();
            if (own ? p.condition > cond : p.condition != cond) {
                note("condition", p.condition, cond);
                if (apply) {
                    p.condition = cond;
                }
            } else if (apply && p.condition < 0) {
                p.condition = 0;   // 伺服器的 setCondition 會歸零：轉發也帶歸零後的值
            }
            if (item instanceof DrainableComboItem) {
                int max = item.getMaxUses();
                int have = item.getCurrentUses();
                float step = item.getUseDelta();
                // 送出端 usedDelta＝uses×useDelta，照 setCurrentUsesFloat 的反算還原；原版 applyItemStats 乘 maxUses 再截斷，每次同步少一格。
                // 非數值與負數先判掉：Math.round 會把它們變成 0，和真的用完分不出來
                int sent = !(step > 0.0F) ? have : p.usedDelta >= 0.0F ? Math.round(p.usedDelta / step) : -1;
                int keep = own && sent >= 0 && sent < have ? sent : have;
                if (sent != keep) {
                    noteUses(sent, have);
                }
                if (apply && max > 0) {
                    p.usedDelta = keepDelta(keep, max);
                }
            }
            if (p.isFluidContainer) {
                FluidContainer server = item.getFluidContainer();
                if (server == null) {
                    NOTE.append(" fluid=noContainer");
                    loud = true;
                } else {
                    noteFluid(p.fluidContainer, server, own);
                }
                if (apply) {
                    // 原版液體段會整份換掉伺服器那份：不套用，量只在自己身上變少時直接調
                    p.isFluidContainer = false;
                    float sent = p.fluidContainer.getAmount();
                    if (server != null && own && sent >= 0.0F && sent < server.getAmount()) {
                        server.adjustAmount(sent);
                    }
                }
            }
            if (p.isFood) {
                if (!(item instanceof Food food)) {
                    NOTE.append(" food=notFood");
                    loud = true;
                } else {
                    NOTE.append(" food");   // on 一律不套用食物段：每一包都計數；下面只列實際不同的欄位
                    if (!(Math.abs(p.calories - food.getCalories()) <= 0.5F)) {
                        NOTE.append(" cal=").append(p.calories).append('>').append(food.getCalories());
                        loud = true;
                    }
                    if (!(Math.abs(p.hungChange - food.getHungChange()) <= EPS)) {
                        NOTE.append(" hung=").append(p.hungChange).append('>').append(food.getHungChange());
                        loud = true;
                    }
                    if (p.poisonPower != food.getPoisonPower()) {
                        NOTE.append(" poison=").append(p.poisonPower).append('>').append(food.getPoisonPower());
                        loud = true;
                    }
                    if (p.isTainted != food.isTainted()) {
                        NOTE.append(" tainted=").append(p.isTainted).append('>').append(food.isTainted());
                        loud = true;
                    }
                    if (apply) {
                        // 食物改名時 SyncItemFields 帶的是 getName()（含新鮮度字樣），靠這一包寫回乾淨的名稱；沒帶旗標的上面已換成伺服器的
                        food.setCustomName(p.isCustomName);
                        food.setName(p.name);
                    }
                }
                if (apply) {
                    p.isFood = false;   // write 與 parse 都看這個旗標：伺服器與收到轉發的客戶端都跳過食物區塊
                }
            }
            if (p.heat != item.getItemHeat() || p.isWet != item.isWet() || p.isWet && p.wetCooldown != item.getWetCooldown()) {
                NOTE.append(" heatWet");   // 兩邊各自模擬、常有小差：只計數
                if (apply) {
                    p.heat = item.getItemHeat();
                    p.isWet = item.isWet();
                    p.wetCooldown = item.getWetCooldown();
                }
            }
            finish(c, "stats", item, own);
        } catch (RuntimeException | LinkageError e) {
            anomalies++;
            if (MODE == ON && item != null) {
                p.isFluidContainer = false;
                p.isFood = false;
                try {
                    p.condition = item.getCondition();
                    if (item instanceof DrainableComboItem && item.getMaxUses() > 0) {
                        p.usedDelta = keepDelta(item.getCurrentUses(), item.getMaxUses());
                    }
                    p.heat = item.getItemHeat();
                    p.isWet = item.isWet();
                    p.wetCooldown = item.getWetCooldown();
                } catch (RuntimeException | LinkageError e2) {
                    anomalies++;
                }
            }
            reportAnomaly("stats", e);
        }
    }

    /** {@code ItemStatsPacket.setData} 裡四個 {@code Food} getter 的改道（伺服器上只有伺服器送出時會呼叫）：on 送底值。 */
    public static float getThirstChange(Food food) {
        return MODE == ON ? food.getThirstChangeUnmodified() : food.getThirstChange();
    }

    public static float getStressChange(Food food) {
        return MODE == ON ? food.getStressChangeUnmodified() : food.getStressChange();
    }

    public static float getUnhappyChange(Food food) {
        return MODE == ON ? food.getUnhappyChangeUnmodified() : food.getUnhappyChange();
    }

    public static float getBoredomChange(Food food) {
        return MODE == ON ? food.getBoredomChangeUnmodified() : food.getBoredomChange();
    }

    /** {@code SyncItemFieldsPacket.processServer} 頭部：先跑 W102、W114、W115，再夾數值。不得把例外丟給原版。 */
    public static void fieldsBegin(SyncItemFieldsPacket p, UdpConnection c) {
        MdcItemModDataGuard.begin(p, c);   // W102，自帶例外紀律與開關
        MdcReadPagesGuard.begin(p, c);   // W114，自帶例外紀律與開關
        MdcClothingStateGuard.fields(p, c);   // W115，自帶例外紀律與開關
        parsePacket = null;   // 物品沒有液體時 parse 走不到 fluidLoad：別讓 static 留著上一包和它的連線
        parseConnection = null;
        announce();
        if (MODE == OFF) {
            return;
        }
        InventoryItem item = null;
        try {
            ContainerID cid = (ContainerID) MdcItemModDataGuard.CONTAINER_ID.get(p);
            ItemContainer container = cid.getContainer();
            item = container != null ? container.getItemWithID(p.itemId) : null;
            if (item == null || exempt(c)) {
                return;
            }
            boolean own = own(cid);
            boolean apply = MODE == ON;
            NOTE.setLength(0);
            loud = false;
            int cond = item.getCondition();
            if (own ? p.condition > cond : p.condition != cond) {
                note("condition", p.condition, cond);
                if (apply) {
                    p.condition = cond;
                }
            }
            if (item.hasHeadCondition()) {
                int head = item.getHeadCondition();
                if (own ? p.headCondition > head : p.headCondition != head) {
                    note("headCondition", p.headCondition, head);
                    if (apply) {
                        p.headCondition = head;
                    }
                }
            }
            int rep = item.getHaveBeenRepaired();
            // 修理次數只有伺服器的修理會改：一律留伺服器的
            if (p.haveBeenRepaired != rep) {
                note("repaired", p.haveBeenRepaired, rep);
                if (apply) {
                    p.haveBeenRepaired = rep;
                }
            }
            int uses = item.getCurrentUses();
            if (p.uses != uses) {
                NOTE.append(" fwdUses=").append(p.uses).append('>').append(uses);   // 原版不套用、只轉發：只計數
                if (apply) {
                    p.uses = uses;
                }
            }
            finish(c, "fields", item, own);
        } catch (RuntimeException | ReflectiveOperationException | LinkageError e) {
            anomalies++;
            if (MODE == ON && item != null) {
                try {
                    p.condition = item.getCondition();
                    p.headCondition = item.getHeadCondition();
                    p.haveBeenRepaired = item.getHaveBeenRepaired();
                    p.uses = item.getCurrentUses();
                } catch (RuntimeException | LinkageError e2) {
                    anomalies++;
                }
            }
            reportAnomaly("fields", e);
        }
    }

    /** {@code SyncItemFieldsPacket.parse} 頭部：記下這一包，給 {@link #fluidLoad} 與 W127 的 {@code fieldsItem} 判斷歸屬與權限。 */
    public static void parseBegin(SyncItemFieldsPacket p, IConnection c) {
        parsePacket = p;
        parseConnection = c;
    }

    /**
     * {@code SyncItemFieldsPacket.parse} 裡 {@code FluidContainer.load} 的改道。先載進暫存容器吃掉同樣的位元組，on 時伺服器那份只在
     * 「自己身上、總量變少」時調到客戶端的量，成分與其他屬性留伺服器的；observe、off、EditItem 照原版載入。暫存容器配置失敗或格式錯照原版
     * 外拋（整包不處理）；判不出歸屬（含沒經過 parseBegin）就當成別人的容器。
     */
    public static void fluidLoad(FluidContainer server, ByteBuffer bb, int version) throws IOException {
        SyncItemFieldsPacket p = parsePacket;
        IConnection c = parseConnection;
        parsePacket = null;
        parseConnection = null;
        announce();
        boolean guard = MODE != OFF;
        boolean own = false;
        try {
            guard = guard && !exempt(c);
            if (guard) {
                own = own((ContainerID) MdcItemModDataGuard.CONTAINER_ID.get(p));
            }
        } catch (RuntimeException | ReflectiveOperationException | LinkageError e) {
            anomalies++;   // 判不出歸屬就當成別人的容器：不採用
            reportAnomaly("fluid", e);
        }
        if (!guard) {
            server.load(bb, version);
            return;
        }
        int start = bb.position();
        // 不用 try/finally（helper 契約不收 catch-all）：格式錯外拋時暫存容器不還池，交給 GC
        FluidContainer sent = FluidContainer.CreateContainer();
        sent.load(bb, version);
        boolean shrink = false;
        float amount = 0.0F;
        try {
            float have = server.getAmount();
            amount = sent.getAmount();
            shrink = MODE == ON && own && amount >= 0.0F && amount < have;
            NOTE.setLength(0);
            loud = false;
            noteFluid(sent, server, own);
            finish(c, "fluid", server.getOwner() instanceof InventoryItem i ? i : null, own);
        } catch (RuntimeException | LinkageError e) {
            anomalies++;
            shrink = false;
            reportAnomaly("fluid", e);
        }
        try {
            if (shrink) {
                server.adjustAmount(amount);   // 先套已判定的減量：還池失敗不影響它
            }
            FluidContainer.DisposeContainer(sent);
        } catch (RuntimeException | LinkageError e) {
            anomalies++;
            reportAnomaly("fluid", e);
        }
        if (MODE == OBSERVE) {
            bb.position(start);
            server.load(bb, version);
        }
    }

    /** {@code SyncItemActivatedPacket.processServer} 頭部（物品只在送出者的主背包找）。不得把例外丟給原版。 */
    public static void activatedBegin(SyncItemActivatedPacket p, UdpConnection c) {
        announce();
        if (MODE == OFF) {
            return;
        }
        InventoryItem item = null;
        try {
            IsoPlayer player = ((ConnectionPlayer) ACTIVATED_PLAYER.get(p)).getPlayer();
            item = player != null ? player.getInventory().getItemWithID(p.itemId) : null;
            if (item == null || !item.canBeActivated() || exempt(c)) {
                return;
            }
            int have = item.getCurrentUses();
            if (p.uses > have || p.uses < 0) {
                NOTE.setLength(0);
                loud = false;
                noteUses(p.uses, have);
                if (MODE == ON) {
                    p.uses = have;
                }
                finish(c, "activated", item, true);
            }
        } catch (RuntimeException | ReflectiveOperationException | LinkageError e) {
            anomalies++;
            if (MODE == ON && item != null) {
                try {
                    p.uses = item.getCurrentUses();
                } catch (RuntimeException | LinkageError e2) {
                    anomalies++;
                }
            }
            reportAnomaly("activated", e);
        }
    }

    /**
     * 回寫給原版 {@code (int)(maxUses × usedDelta)} 換算的值：加半格，float 截斷後恰好是 {@code have}。maxUses 超過 2^23 時 float
     * 表示不了每一格，往下找到換算後不超過 {@code have} 的值（寧可少一格，不多給）。
     */
    static float keepDelta(int have, int max) {
        float d = (float) ((have + 0.5) / max);
        while (d > 0.0F && (int) (max * d) > have) {
            d = Math.nextDown(d);
        }
        return d;
    }

    static boolean own(ContainerID cid) {
        ContainerID.ContainerType t = cid.getContainerType();
        return t == ContainerID.ContainerType.PlayerInventory || t == ContainerID.ContainerType.InventoryContainer;
    }

    static boolean exempt(IConnection c) {
        Role role = c != null ? c.getRole() : null;
        return role != null && role.hasCapability(Capability.EditItem);
    }

    private static void note(String name, int sent, int kept) {
        NOTE.append(' ').append(name).append('=').append(sent).append('>').append(kept);
        if (Math.abs((long) sent - kept) > 1) {
            loud = true;   // 差 1 多半是伺服器剛扣、客戶端的舊值還在路上：照擋，只計數
        }
    }

    /** 電量：原版 ItemStats 換算每次少一格、伺服器手上開著的燈也自己扣電，正常差到 2：照擋，只計數。 */
    private static void noteUses(int sent, int kept) {
        NOTE.append(" uses=").append(sent).append('>').append(kept);
        if (sent < 0 || Math.abs((long) sent - kept) > 2) {
            loud = true;
        }
    }

    private static void noteFluid(FluidContainer sent, FluidContainer server, boolean own) {
        float have = server.getAmount();
        float amount = sent.getAmount();
        if (sent.getCapacity() != server.getCapacity() || (own ? !(amount >= 0.0F && amount <= have + EPS) : !(Math.abs(amount - have) <= EPS))
                || amount > EPS && sent.getPrimaryFluid() != server.getPrimaryFluid()) {
            NOTE.append(" fluid=cap").append(sent.getCapacity()).append("/amt").append(amount)
                    .append('>').append("cap").append(server.getCapacity()).append("/amt").append(have);
            loud = true;
        }
    }

    private static void finish(IConnection c, String via, InventoryItem item, boolean own) {
        if (NOTE.length() == 0) {
            return;
        }
        refused++;
        if (!loud) {
            quiet++;
            return;
        }
        try {
            if (!allowLine()) {
                return;
            }
            DebugLog.log(TAG + " " + (MODE == ON ? "kept" : "logged") + " via=" + via + " where=" + (own ? "own" : "world")
                    + " item=" + (item != null ? item.getFullType() + "#" + item.getID() : "?") + NOTE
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
            DebugLog.log(TAG + " 首次生效 mode=" + (MODE == ON ? "on" : MODE == OBSERVE ? "observe" : "off")
                    + " reflect=" + (ACTIVATED_PLAYER != null && MdcItemModDataGuard.CONTAINER_ID != null ? "ok" : "missing") + ".");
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
        String m = System.getProperty("mdc.itemStatsGuard", "on").trim();
        if ("0".equals(m) || "off".equalsIgnoreCase(m)) {
            return OFF;
        }
        return "observe".equalsIgnoreCase(m) ? OBSERVE : ON;
    }

    private static Field activatedPlayerField() {
        try {
            Field f = SyncItemActivatedPacket.class.getDeclaredField("player");
            f.setAccessible(true);
            return f;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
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
}
