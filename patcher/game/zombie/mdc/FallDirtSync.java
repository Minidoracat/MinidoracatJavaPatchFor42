package zombie.mdc;

import zombie.characters.IsoGameCharacter;
import zombie.characters.IsoPlayer;
import zombie.characters.animals.IsoAnimal;
import zombie.characters.skills.PerkFactory;
import zombie.core.MdcTimedActionProbe;
import zombie.core.random.Rand;
import zombie.debug.DebugLog;
import zombie.network.GameServer;

/**
 * W122 跌倒後伺服器把髒污送給本人與附近玩家（docs/patches.md 2ee）。
 *
 * <p><b>原版缺陷</b>：{@code IsoGameCharacter.fallenOnKnees(boolean)} 在伺服器跑：迴圈 4 次 {@code addDirt} 把髒污加在伺服器那份
 * 衣物或身體上，接著 {@code Rand.NextBool(4 + Nimble)} 沒中就直接 return，中了（破洞分支）才在最後呼叫
 * {@code IsoPlayer.syncVisuals()}。所以大多數跌倒只有伺服器知道髒了；客戶端下一次送來的外觀會把它蓋掉，W115 開著時則是
 * 兩邊一直對不上、伺服器每次都記一行 {@code kept … dirt-=}。
 *
 * <p><b>手術</b>：{@code fallenOnKnees(Z)V} 唯一的 {@code invokevirtual getPerkLevel(Perk)I}（在髒污迴圈之後、破洞判定之前，
 * god mode 與客戶端走不到）同形改道 {@link #getPerkLevel}，4 個 {@code Rand.NextBool(I)Z} 同形改道 {@link #nextBool}。
 * getPerkLevel 照原版回等級，在伺服器對非動物的 {@code IsoPlayer}（{@code onlineId != -1}）記下「下一次亂數是破洞判定」；
 * 緊接的 nextBool 先取出並清掉記下的玩家，再照原版取亂數，沒中才呼叫原版 {@code syncVisuals()}（SyncClothing＋SyncVisuals＋HumanVisual，
 * {@code sendToRelative} 送給本人與附近玩家）。中了就只留原版在破洞與流血之後的那一次：{@code HumanVisual} 的封包不保證
 * 順序，送兩份不同的快照，晚到的舊快照會蓋掉新的。
 *
 * <p>W122 發起的同步全服在任意 1 秒內最多 {@value #RATE_CAP} 次（記最近 {@value #RATE_CAP} 次的時間，上限與 W123
 * {@link BleedBloodSync} 共用），超過的照原版不送、只計 {@code throttled}：單一玩家正常跌倒相隔好幾秒、用不完名額，
 * 多人同時跌倒則共用這個上限；它防異常頻繁的跌倒讓伺服器多送外觀。
 *
 * <p>首次呼叫印一行生效狀態；每次發起同步一行，與 anomaly 行共用限量 20 行／10 秒。{@code requested} 只表示呼叫了原版
 * {@code syncVisuals()} 而且沒有丟例外，不保證封包送到（原版對沒連妥的連線不送，送出失敗只記在原版的例外記錄）。
 *
 * <p>kill switch {@code -Dmdc.fallDirtSync=0|off}：照原版（需重啟）。
 */
public final class FallDirtSync {
    static final boolean ENABLED = parseEnabled(System.getProperty("mdc.fallDirtSync"));
    private static final String TAG = "[MinidoracatJavaPatch][FallDirtSync] ";
    private static final long WINDOW_NS = 10_000_000_000L;
    private static final int WINDOW_CAP = 20;
    static final long RATE_WINDOW_NS = 1_000_000_000L;
    static final int RATE_CAP = 10;

    // fallenOnKnees 在主執行緒：計數單執行緒寫。
    private static long requested;
    private static long throttled;
    private static long suppressed;
    private static long anomalies;
    private static boolean announced;
    private static long windowStartNs;
    private static int windowCount;
    // 最近 RATE_CAP 次放行的時間（環形，rateNext 指向最舊那格）；rateFilled 是已填幾格，時間值 0 也是有效值
    private static final long[] rateTimes = new long[RATE_CAP];
    private static int rateNext;
    private static int rateFilled;
    // getPerkLevel 與緊接的 Rand.NextBool 之間只有 iadd：同一執行緒的下一次 nextBool 就是破洞判定。
    private static IsoPlayer pending;
    private static Thread pendingThread;

    private FallDirtSync() {
    }

    static boolean parseEnabled(String raw) {
        return raw == null || !("0".equals(raw.trim()) || "off".equalsIgnoreCase(raw.trim()));
    }

    /** {@code fallenOnKnees} 內 {@code getPerkLevel} 的改道目標。原版呼叫不包 try：它的例外照原版外拋。 */
    public static int getPerkLevel(IsoGameCharacter chr, PerkFactory.Perk perk) {
        int level = chr.getPerkLevel(perk);
        if (GameServer.server) {
            arm(chr);
        }
        return level;
    }

    private static void arm(IsoGameCharacter chr) {
        if (!announced) {
            announce();
        }
        if (!ENABLED || !(chr instanceof IsoPlayer player) || chr instanceof IsoAnimal || player.onlineId == -1) {
            return;
        }
        pending = player;
        pendingThread = Thread.currentThread();
    }

    /** {@code fallenOnKnees} 內 4 個 {@code Rand.NextBool(I)Z} 的改道目標：先取出記下的玩家，再照原版取亂數（不包 try）。 */
    public static boolean nextBool(int n) {
        return afterRoll(take(), Rand.NextBool(n));
    }

    /** 只有緊接在 {@link #arm} 之後、同一執行緒的那次是破洞判定。取亂數之前就清掉，亂數丟例外也不會留到下一次跌倒。 */
    private static IsoPlayer take() {
        IsoPlayer player = pending;
        if (player == null || pendingThread != Thread.currentThread()) {
            return null;
        }
        pending = null;
        pendingThread = null;
        return player;
    }

    /** 破洞判定沒中才同步；回傳值一律是原版亂數。 */
    private static boolean afterRoll(IsoPlayer player, boolean hit) {
        if (player != null && !hit) {
            request(player);
        }
        return hit;
    }

    private static void request(IsoPlayer player) {
        if (!allowRate(System.nanoTime())) {
            throttled++;
            return;
        }
        try {
            player.syncVisuals();
        } catch (RuntimeException | LinkageError e) {
            anomalies++;
            log("anomaly reason=" + e.getClass().getSimpleName() + " anomalies=" + anomalies);
            return;
        }
        requested++;
        logRequested(player);
    }

    /** 任意 1 秒內最多 {@value #RATE_CAP} 次（與 W123 {@link BleedBloodSync} 共用）：放滿且最舊那次未滿 1 秒就拒，拒絕不佔位。{@code now} 是單調時間（正式路徑 {@code System.nanoTime()}）。 */
    static boolean allowRate(long now) {
        if (rateFilled == RATE_CAP && now - rateTimes[rateNext] < RATE_WINDOW_NS) {
            return false;
        }
        rateTimes[rateNext] = now;
        rateNext = (rateNext + 1) % RATE_CAP;
        if (rateFilled < RATE_CAP) {
            rateFilled++;
        }
        return true;
    }

    private static void announce() {
        announced = true;
        try {
            DebugLog.log(TAG + "首次生效（-Dmdc.fallDirtSync=0|off 照原版）mode=" + (ENABLED ? "on" : "off"));
        } catch (RuntimeException | LinkageError e) {
            anomalies++;
        }
    }

    private static void logRequested(IsoPlayer player) {
        try {
            if (allowLine()) {
                DebugLog.log(TAG + "requested player=" + MdcTimedActionProbe.safeName(player.getUsername()) + " #" + requested
                        + " throttled=" + throttled + " suppressed=" + suppressed + " anomalies=" + anomalies);
            }
        } catch (RuntimeException | LinkageError e) {
            anomalies++;
        }
    }

    private static void log(String line) {
        try {
            if (allowLine()) {
                DebugLog.log(TAG + line);
            }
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

    // ---- 測試存取器 ----

    static long requestedForTest() {
        return requested;
    }

    static long throttledForTest() {
        return throttled;
    }

    static long anomaliesForTest() {
        return anomalies;
    }

    static long suppressedForTest() {
        return suppressed;
    }

    static void resetLogWindowForTest() {
        windowStartNs = 0L;
        windowCount = 0;
    }

    static void resetRateForTest() {
        java.util.Arrays.fill(rateTimes, 0L);
        rateNext = 0;
        rateFilled = 0;
    }
}
