package zombie.network.packets;

import zombie.characters.IsoPlayer;
import zombie.core.MdcTimedActionProbe;
import zombie.core.raknet.UdpConnection;
import zombie.debug.DebugLog;
import zombie.inventory.InventoryItem;
import zombie.inventory.ItemContainer;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoObject;
import zombie.network.IConnection;
import zombie.network.fields.ContainerID;
import zombie.vehicles.BaseVehicle;

/**
 * W127 物品同步封包的距離檢查（docs/patches.md 2ek）。
 *
 * <p>{@code SyncItemFields} 與 {@code ItemStats} 指到自己身上以外的物品時，量送出者（同一連線的任一角色）到那件物品的水平直線距離與高低差，
 * 超過 {@link #RANGE} 格或 {@link #RANGE_Z} 層就算超出。位置取伺服器解析出的實物，不用封包帶的座標；車上的容器量到車中心，坐在同一輛車裡
 * 直接放行。有 {@code EditItem} 權限的連線照原版。
 *
 * <p>開關：{@code -Dmdc.itemFieldRange=observe|on|off}，預設 observe（照原版收、只記錄）；on 時超出或量不出位置的整筆不收：把封包的容器
 * 改成「沒有」，{@code SyncItemFields} 就過不了原版的一致性檢查（parse 當下的地圖註記與液體也不會寫），{@code ItemStats} 就不套用也不轉發。
 * off 只印首次生效行。要重啟。
 */
public final class MdcItemRangeGuard {
    private static final String TAG = "[MinidoracatJavaPatch][ItemFieldRange]";

    static final int OFF = 0;
    static final int OBSERVE = 1;
    static final int ON = 2;
    static final int MODE = mode();

    static final float RANGE = 8.0F;
    static final float RANGE_Z = 1.5F;

    private static final int FIELDS = 0;
    private static final int STATS = 1;
    private static final String[] VIA = {"fields", "stats"};
    /** 距離分桶的上界（格）；最後多一桶收更遠的，再多一欄計高低差超出的包（那些包也算在距離桶裡）。 */
    private static final float[] BUCKETS = {2.0F, 3.0F, 4.0F, 5.0F, 6.0F, 8.0F, 12.0F, 25.0F};
    private static final long STATS_NS = 300_000_000_000L;
    private static final long WINDOW_NS = 10_000_000_000L;
    private static final int WINDOW_CAP = 20;

    // 封包處理在主迴圈單執行緒（同 W112）。
    /** [封包種類][容器類型][距離桶]。 */
    private static final long[][][] seenAt = new long[2][ContainerID.ContainerType.values().length][BUCKETS.length + 2];
    private static final long[] own = new long[2];
    private static final long[] exempt = new long[2];
    private static final long[] sameVehicle = new long[2];
    private static boolean announced;
    private static long over;
    private static long unmeasured;
    private static long suppressed;
    /** 檢查自己出例外的包數（on 會不收）；和日誌寫不出來的次數分開。 */
    private static long anomalies;
    private static long unlogged;
    private static long statsAtNs;
    private static long windowStartNs;
    private static int windowCount;

    private MdcItemRangeGuard() {
    }

    /**
     * {@code SyncItemFieldsPacket.parse} 裡唯一的 {@code getItemWithID} 的改道（封包與連線由同一個 parse 頭部的
     * {@code MdcItemStatsGuard.parseBegin} 記下）。不收時回 null，原版就不讀後面會直接寫進伺服器物品的欄位。
     */
    public static InventoryItem fieldsItem(ItemContainer container, int id) {
        InventoryItem item = container.getItemWithID(id);
        announce();
        if (MODE == OFF || item == null) {
            return item;
        }
        SyncItemFieldsPacket p = MdcItemStatsGuard.parsePacket;
        IConnection c = MdcItemStatsGuard.parseConnection;
        ContainerID cid = null;
        boolean bad;
        try {
            cid = (ContainerID) MdcItemModDataGuard.CONTAINER_ID.get(p);
            bad = outOfRange(FIELDS, cid, item, c);
        } catch (RuntimeException | ReflectiveOperationException | LinkageError e) {
            failed(FIELDS, cid, item, c, e);
            bad = true;
        }
        stats();
        if (!bad || MODE != ON) {
            return item;
        }
        // 原版 isConsistent 會自己再找一次物品，封包物件又重用、還帶著上一包的欄位：只回 null 會把那些欄位套到這一件
        if (cid != null) {
            drop(cid);
        } else {
            do {
                p.itemId--;   // 拿不到封包的容器：換成容器裡沒有的編號，原版一樣找不到
            } while (container.getItemWithID(p.itemId) != null);
        }
        // 原版記 not consistent 之前會先把整個封包組成字串（抑噪刀才丟掉）：不帶名稱、筆記與上一包的 modData
        p.customName = null;
        p.customPages = null;
        p.moddata = null;
        return null;
    }

    /** {@code MdcItemStatsGuard.statsBegin} 最前面（W112 自己的開關之前）；true＝這一包不收，容器已改成「沒有」。 */
    static boolean statsRefused(ItemStatsPacket p, UdpConnection c) {
        announce();
        if (MODE == OFF) {
            return false;
        }
        // 和原版 processServer 開頭的兩行相同：這裡會丟的例外，原版緊接著也會丟
        ItemContainer container = p.containerId.getContainer();
        InventoryItem item = container != null ? container.getItemWithID(p.id) : null;
        if (item == null) {
            return false;
        }
        boolean bad;
        try {
            bad = outOfRange(STATS, p.containerId, item, c);
        } catch (RuntimeException | LinkageError e) {
            failed(STATS, p.containerId, item, c, e);
            bad = true;
        }
        stats();
        if (!bad || MODE != ON) {
            return false;
        }
        drop(p.containerId);
        return true;
    }

    /** 容器改成「沒有」；座標留著：下一包若是自己袋子裡的東西，原版轉發給旁人會沿用上一包的座標。 */
    private static void drop(ContainerID cid) {
        ContainerID none = new ContainerID();
        none.x = cid.x;
        none.y = cid.y;
        none.z = cid.z;
        cid.copy(none);
    }

    private static void failed(int via, ContainerID cid, InventoryItem item, IConnection c, Throwable cause) {
        anomalies++;
        if (allowLine()) {
            line("anomaly", via, cid, " reason=" + cause.getClass().getSimpleName(), item, c);
        }
    }

    /** 量一包並記錄；true＝超出或量不出位置。 */
    private static boolean outOfRange(int via, ContainerID cid, InventoryItem item, IConnection c) {
        if (MdcItemStatsGuard.own(cid)) {
            own[via]++;
            return false;
        }
        if (MdcItemStatsGuard.exempt(c)) {
            exempt[via]++;
            return false;
        }
        ContainerID.ContainerType type = cid.getContainerType();
        BaseVehicle vehicle = type == ContainerID.ContainerType.Vehicle ? cid.getVehicle()
                : type == ContainerID.ContainerType.ObjectInVehicle ? cid.getContainer().getOutermostContainer().getVehicle() : null;
        float x = 0.0F;
        float y = 0.0F;
        float z = 0.0F;
        boolean placed = vehicle != null;
        if (placed) {
            x = vehicle.getX();
            y = vehicle.getY();
            z = vehicle.getZ();
        } else {
            // Floor 的 getObject() 是原版拿封包座標造的假物件，容器裡的東西可能在別格：看物品自己的地上物件
            IsoObject at = type == ContainerID.ContainerType.Floor ? item.getWorldItem() : cid.getObject();
            IsoGridSquare square = at != null ? at.getSquare() : null;
            placed = square != null;
            if (placed) {
                x = square.getX() + 0.5F;
                y = square.getY() + 0.5F;
                z = square.getZ();
            }
        }
        boolean any = false;
        boolean near = false;
        float dist = 0.0F;
        float dz = 0.0F;
        if (placed && c instanceof UdpConnection udp && udp.players != null) {
            for (IsoPlayer player : udp.players) {
                if (player == null) {
                    continue;
                }
                if (vehicle != null && player.getVehicle() == vehicle) {
                    sameVehicle[via]++;
                    return false;
                }
                float dx = player.getX() - x;
                float dy = player.getY() - y;
                float d = (float) Math.sqrt(dx * dx + dy * dy);
                float h = Math.abs(player.getZ() - z);
                boolean ok = d <= RANGE && h <= RANGE_Z;
                if (!any || ok && !near || ok == near && d < dist) {
                    dist = d;
                    dz = h;
                }
                any = true;
                near |= ok;
            }
        }
        if (!any) {
            unmeasured++;
            if (allowLine()) {
                line("unmeasured", via, cid, placed ? " reason=noPlayer" : " reason=noPlace", item, c);
            }
            return true;
        }
        int bucket = 0;
        while (bucket < BUCKETS.length && !(dist <= BUCKETS[bucket])) {
            bucket++;
        }
        long[] row = seenAt[via][type.ordinal()];
        row[bucket]++;
        if (!(dz <= RANGE_Z)) {
            row[BUCKETS.length + 1]++;
        }
        if (near) {
            return false;
        }
        over++;
        if (allowLine()) {
            line(MODE == ON ? "refused" : "would-refuse", via, cid,
                    " dist=" + dist + " dz=" + dz + " at=" + (int) x + "," + (int) y + "," + (int) z, item, c);
        }
        return true;
    }

    /** 逐筆一行；呼叫前先過 {@link #allowLine}，被限流的連字串都不組。 */
    private static void line(String what, int via, ContainerID cid, String detail, InventoryItem item, IConnection c) {
        try {
            DebugLog.log(TAG + " " + what + " via=" + VIA[via] + " where=" + (cid != null ? cid.getContainerType() : "?") + detail
                    + " item=" + item.getFullType() + "#" + item.getID() + " connectionPlayers="
                    + (c instanceof UdpConnection udp ? MdcTimedActionProbe.connectionPlayers(udp) : "?") + totals());
        } catch (RuntimeException | LinkageError e) {
            unlogged++;
        }
    }

    private static String totals() {
        return " over=" + over + " unmeasured=" + unmeasured + " suppressed=" + suppressed + " anomalies=" + anomalies
                + " unlogged=" + unlogged + ".";
    }

    /** 每 5 分鐘一行開服以來的累計，由下一包帶出；第一次只記起點。 */
    private static void stats() {
        try {
            long now = System.nanoTime();
            if (statsAtNs == 0L) {
                statsAtNs = now;
                return;
            }
            if (now - statsAtNs < STATS_NS) {
                return;
            }
            statsAtNs = now;   // 先推進：記錄失敗也不會每包重試
            StringBuilder out = new StringBuilder(TAG).append(" stats mode=").append(modeName());
            for (int via = 0; via < VIA.length; via++) {
                out.append(' ').append(VIA[via]).append("{own=").append(own[via]).append(" exempt=").append(exempt[via])
                        .append(" sameVehicle=").append(sameVehicle[via]);
                for (ContainerID.ContainerType type : ContainerID.ContainerType.values()) {
                    long[] row = seenAt[via][type.ordinal()];
                    boolean named = false;
                    for (int i = 0; i < row.length; i++) {
                        if (row[i] == 0L) {
                            continue;
                        }
                        out.append(named ? "," : " " + type + "=");
                        named = true;
                        out.append(i < BUCKETS.length ? "<=" + (int) BUCKETS[i] : i == BUCKETS.length ? ">25" : "dz>1.5")
                                .append(':').append(row[i]);
                    }
                }
                out.append('}');
            }
            DebugLog.log(out.append(totals()).toString());
        } catch (RuntimeException | LinkageError e) {
            unlogged++;
        }
    }

    private static void announce() {
        if (announced) {
            return;
        }
        announced = true;
        try {
            DebugLog.log(TAG + " 首次生效 mode=" + modeName() + " range=" + RANGE + " z=" + RANGE_Z
                    + " reflect=" + (MdcItemModDataGuard.CONTAINER_ID != null ? "ok" : "missing") + ".");
        } catch (RuntimeException | LinkageError e) {
            unlogged++;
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

    private static String modeName() {
        return MODE == ON ? "on" : MODE == OBSERVE ? "observe" : "off";
    }

    private static int mode() {
        String m = System.getProperty("mdc.itemFieldRange", "observe").trim();
        if ("0".equals(m) || "off".equalsIgnoreCase(m)) {
            return OFF;
        }
        return "on".equalsIgnoreCase(m) ? ON : OBSERVE;
    }

    // ---- 測試存取器 ----

    /** {over, unmeasured, suppressed, anomalies, own×2, exempt×2, sameVehicle×2, unlogged}。 */
    static long[] countsForTest() {
        return new long[] {over, unmeasured, suppressed, anomalies, own[0], own[1], exempt[0], exempt[1], sameVehicle[0], sameVehicle[1],
                unlogged};
    }

    /** 測試用：把限流視窗歸零，並把摘要時鐘倒回滿 5 分鐘，下一包到達就印一行。 */
    static void rewindClocksForTest() {
        windowStartNs = 0L;
        statsAtNs = System.nanoTime() - STATS_NS;
    }
}
