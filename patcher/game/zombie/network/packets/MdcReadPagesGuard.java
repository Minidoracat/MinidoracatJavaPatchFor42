package zombie.network.packets;

import zombie.characters.IsoGameCharacter;
import zombie.core.MdcTimedActionProbe;
import zombie.core.raknet.UdpConnection;
import zombie.debug.DebugLog;
import zombie.inventory.ItemContainer;
import zombie.inventory.types.Literature;
import zombie.network.IConnection;
import zombie.network.fields.ContainerID;

/**
 * W114 書本已讀頁數同步的伺服器端驗證（docs/patches.md 2dv）。
 *
 * <p>{@code SyncItemFieldsPacket} 帶的已讀頁數，原版同時寫進物品與容器所屬角色的已讀紀錄。這裡兩邊各自和伺服器的值比：
 * 物品頁數只在送出者身上（背包、背包裡的袋子）收不高於伺服器的值，其他容器一律留伺服器的；角色紀錄只在容器屬於送出者自己的玩家時
 * 只寫和伺服器紀錄相同的值（變高、變低都不寫：紀錄只由伺服器的讀書流程改），別的角色的紀錄不寫。{@link #begin} 改寫封包欄位（物品），角色那邊由 {@link #charPages}（原版
 * {@code setAlreadyReadPagesForCharacter} 裡 {@code IsoGameCharacter.setAlreadyReadPages} 的同形改道）照 begin 判好的值寫。
 * 筆記內容（customPages）照原版。有 {@code EditItem} 權限的連線，物品頁數照原版、角色紀錄一樣適用（標另一本沒讀過的最愛就會送頁數 0）。
 *
 * <p>開關：{@code -Dmdc.readPagesGuard=on|observe|off}，預設 on；observe 只記不改。要重啟。
 */
public final class MdcReadPagesGuard {
    private static final String TAG = "[MinidoracatJavaPatch][ReadPagesGuard]";

    static final int OFF = 0;
    static final int OBSERVE = 1;
    static final int ON = 2;
    static final int MODE = mode();

    /** {@link #charPages} 照原版寫（這一包沒判過：off、observe、不是書）。 */
    private static final int UNJUDGED = Integer.MIN_VALUE;
    /** {@link #charPages} 不寫角色紀錄。 */
    private static final int SKIP = Integer.MIN_VALUE + 1;
    private static final long WINDOW_NS = 10_000_000_000L;
    private static final int WINDOW_CAP = 20;

    // 封包處理在主迴圈單執行緒（同 W112）：這一包判好的角色紀錄與計數都用 static，begin 每包先重設。
    private static int charKeep = UNJUDGED;
    private static boolean announced;
    private static long refused;
    private static long quiet;
    private static long suppressed;
    private static long anomalies;
    private static long windowStartNs;
    private static int windowCount;

    private MdcReadPagesGuard() {
    }

    /** {@code MdcItemStatsGuard.fieldsBegin} 第二行（W102 之後、W112 自己的開關之前）。不得把例外丟給原版。 */
    public static void begin(SyncItemFieldsPacket p, UdpConnection c) {
        charKeep = UNJUDGED;
        announce();
        if (MODE == OFF) {
            return;
        }
        Literature book = null;
        try {
            ContainerID cid = (ContainerID) MdcItemModDataGuard.CONTAINER_ID.get(p);
            ItemContainer container = cid.getContainer();
            if (container == null || !(container.getItemWithID(p.itemId) instanceof Literature lit)) {
                return;   // 找不到物品時原版也不套用
            }
            book = lit;
            boolean own = MdcItemStatsGuard.own(cid);
            int sent = p.alreadyReadPages;
            int have = lit.getAlreadyReadPages();
            int keep = MdcItemStatsGuard.exempt(c) || own && sent >= 0 && sent < have ? sent : have;
            int toChar = UNJUDGED;
            int rec = -1;
            if (container.parent instanceof IsoGameCharacter who) {
                rec = who.getAlreadyReadPages(lit.getFullType());
                // 用封包的原值判：物品被改回伺服器的值之後，不該拿它去降角色紀錄
                toChar = own && who == cid.player.getPlayer() && sent == rec ? sent : SKIP;
            }
            if (MODE == ON) {
                p.alreadyReadPages = keep;
                charKeep = toChar;
            }
            record(c, own, lit, sent, keep, toChar == SKIP && sent != rec, rec);
        } catch (RuntimeException | ReflectiveOperationException | LinkageError e) {
            anomalies++;
            if (MODE == ON) {
                charKeep = SKIP;   // 判不出來：角色紀錄不寫；已找到書時物品留伺服器的
                if (book != null) {
                    try {
                        p.alreadyReadPages = book.getAlreadyReadPages();
                    } catch (RuntimeException | LinkageError e2) {
                        anomalies++;
                    }
                }
            }
            reportAnomaly(e);
        }
    }

    /** {@code SyncItemFieldsPacket.setAlreadyReadPagesForCharacter} 裡 {@code IsoGameCharacter.setAlreadyReadPages} 的同形改道。 */
    public static void charPages(IsoGameCharacter who, String fullType, int pages) {
        int keep = charKeep;
        charKeep = UNJUDGED;
        if (keep == UNJUDGED) {
            who.setAlreadyReadPages(fullType, pages);
        } else if (keep != SKIP) {
            who.setAlreadyReadPages(fullType, keep);
        }
    }

    /** 物品頁數被拒、差超過 1 或是負數才記行；差 1、只有角色那邊被拒（客戶端原樣回送伺服器物品現值，正常遊玩也會）只計數。 */
    private static void record(IConnection c, boolean own, Literature book, int sent, int keep, boolean charRefused, int rec) {
        boolean itemRefused = sent != keep;
        if (!itemRefused && !charRefused) {
            return;
        }
        refused++;
        if (!itemRefused || sent >= 0 && Math.abs((long) sent - keep) <= 1) {
            quiet++;
            return;
        }
        try {
            if (!allowLine()) {
                return;
            }
            DebugLog.log(TAG + " " + (MODE == ON ? "kept" : "logged") + " where=" + (own ? "own" : "world")
                    + " item=" + book.getFullType() + "#" + book.getID() + " pages=" + sent + ">" + keep
                    + " char=" + (rec >= 0 ? String.valueOf(rec) : "-")
                    + " connectionPlayers=" + (c instanceof UdpConnection u ? MdcTimedActionProbe.connectionPlayers(u) : "?")
                    + " refused=" + refused + " quiet=" + quiet + " suppressed=" + suppressed + " anomalies=" + anomalies + ".");
        } catch (RuntimeException | LinkageError e) {
            anomalies++;
        }
    }

    private static void reportAnomaly(Throwable cause) {
        try {
            if (allowLine()) {
                DebugLog.log(TAG + " anomaly reason=" + cause.getClass().getSimpleName()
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
                    + " reflect=" + (MdcItemModDataGuard.CONTAINER_ID != null ? "ok" : "missing") + ".");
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
        String m = System.getProperty("mdc.readPagesGuard", "on").trim();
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
}
