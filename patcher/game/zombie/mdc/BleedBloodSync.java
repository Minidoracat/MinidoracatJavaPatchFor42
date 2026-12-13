package zombie.mdc;

import zombie.characterTextures.BloodBodyPartType;
import zombie.characters.BodyDamage.BodyDamage;
import zombie.characters.IsoGameCharacter;
import zombie.characters.IsoPlayer;
import zombie.characters.animals.IsoAnimal;
import zombie.core.MdcTimedActionProbe;
import zombie.debug.DebugLog;
import zombie.network.GameServer;

/**
 * W123 流血沾到衣物的血送回本人與附近玩家（docs/patches.md 2ef）。
 *
 * <p><b>原版缺陷</b>：{@code BodyDamage.Update()} 在客戶端對活著的玩家直接 return，流血加血只在伺服器執行：
 * {@code BodyPart.DamageUpdate()} 在未包紮且流血時以 {@code Rand.NextBool(Rand.AdjustForFramerate(1000))} 機率呼叫
 * {@code parentChar.addBlood(part, false, false, true)}。{@code addBlood} 只改伺服器這份 {@code HumanVisual} 與衣物
 * {@code ItemVisual}，不送外觀封包。玩家自己看不到流血沾上的血；下一次客戶端送外觀時，原版伺服器會被蓋回沒血，
 * W115 開著時則是伺服器留著衣物上的血、每次記一行 {@code kept … blood-=}。
 *
 * <p><b>手術</b>：{@code BodyPart.DamageUpdate()V} 唯一的 {@code invokevirtual IsoGameCharacter.addBlood} 同形改道
 * {@link #addBlood}；{@code BodyDamage.Update()V} 非 god mode 分支迴圈前唯一的 {@code invokevirtual getNumPartsBleeding()I}
 * 同形改道 {@link #getNumPartsBleeding}，緊接 DamageUpdate 迴圈後唯一的 {@code invokevirtual calculateOverallHealth()V}
 * 同形改道 {@link #calculateOverallHealth}。走到補送點之前必經這個入口（殭屍、動物、客戶端活人、god mode 在它之前就 return，也到不了補送點），先把可能殘留的 {@code pending} 清成 null 再照原版回傳；
 * 加血點照原版加血，在伺服器對非動物的 {@code IsoPlayer}（{@code onlineId != -1}）記下單一 {@code pending} 參考；迴圈結束後，
 * 補送點先取出並清掉 {@code pending}，再照原版算完總血量，最後比對 {@code player.getBodyDamage() == bd} 才呼叫原版
 * {@code syncVisuals()}（{@code SyncClothing}＋{@code SyncVisuals}＋{@code HumanVisual}，{@code sendToRelative} 送給本人
 * 與附近玩家）。同一次 {@code Update} 多個部位一起加血也只送一次；若前段或原版 {@code calculateOverallHealth} 拋例外，
 * 記號不會帶進後續任何一次無加血的 {@code Update}。
 *
 * <p>全服上限與 W122 共用 {@link FallDirtSync#allowRate(long)}（任意 1 秒內最多 10 次），超過的照原版不送、各自計
 * {@code throttled}：正常流血的自然頻率遠低於上限，它防異常頻繁的更新讓伺服器多送外觀。日後撤 W122 時要把限流搬過來。
 *
 * <p>首次在伺服器流血加血時印一行生效狀態；{@code requested} 與 {@code anomaly} 共用一個記錄閘，前 {@value #LOG_BURST} 行立刻印，
 * 之後每 5 分鐘最多一行，每行帶累計值；第一次 {@code anomaly} 不受記錄閘限制、一定印出以保留例外類別。{@code requested} 只表示
 * 呼叫了原版 {@code syncVisuals()} 而且沒有丟例外，不保證封包送到。
 *
 * <p>kill switch {@code -Dmdc.bleedBloodSync=0|off}：照原版（需重啟）。
 */
public final class BleedBloodSync {
    static final boolean ENABLED = parseEnabled(System.getProperty("mdc.bleedBloodSync"));
    private static final String TAG = "[MinidoracatJavaPatch][BleedBloodSync] ";
    static final int LOG_BURST = 3;
    static final long LOG_INTERVAL_NS = 5L * 60L * 1_000_000_000L;

    // BodyDamage.Update 與 BodyPart.DamageUpdate 在主執行緒：狀態與計數單執行緒寫。
    private static IsoPlayer pending;
    private static long requested;
    private static long throttled;
    private static long anomalies;
    private static boolean announced;
    private static boolean anomalyLogged;
    private static int linesLogged;
    private static long lastLineNs;

    private BleedBloodSync() {
    }

    static boolean parseEnabled(String raw) {
        return raw == null || !("0".equals(raw.trim()) || "off".equalsIgnoreCase(raw.trim()));
    }

    /** {@code BodyDamage.Update} 迴圈前 {@code getNumPartsBleeding} 的改道目標：補送點之前必經的入口，先清殘留記號再跑原版（不包 try）。 */
    public static int getNumPartsBleeding(BodyDamage bd) {
        pending = null;
        return bd.getNumPartsBleeding();
    }

    /** {@code BodyPart.DamageUpdate} 內 {@code addBlood} 的改道目標。原版呼叫不包 try：它的例外照原版外拋且不留記號。 */
    public static void addBlood(IsoGameCharacter chr, BloodBodyPartType part, boolean scratched, boolean bitten, boolean allLayers) {
        chr.addBlood(part, scratched, bitten, allLayers);
        if (GameServer.server) {
            arm(chr);
        }
    }

    private static void arm(IsoGameCharacter chr) {
        if (!announced) {
            announce();
        }
        if (ENABLED && chr instanceof IsoPlayer player && !(chr instanceof IsoAnimal) && player.onlineId != -1) {
            pending = player;
        }
    }

    /** {@code BodyDamage.Update} 內 {@code calculateOverallHealth} 的改道目標：先取出並清記號再跑原版（不包 try），身分相符才補送。 */
    public static void calculateOverallHealth(BodyDamage bd) {
        IsoPlayer player = pending;
        if (player != null) {
            pending = null;
        }
        bd.calculateOverallHealth();
        if (player != null && player.getBodyDamage() == bd) {
            request(player);
        }
    }

    private static void request(IsoPlayer player) {
        long now = System.nanoTime();
        if (!FallDirtSync.allowRate(now)) {
            throttled++;
            return;
        }
        try {
            player.syncVisuals();
        } catch (RuntimeException | LinkageError e) {
            anomalies++;
            logAnomaly("anomaly reason=" + e.getClass().getSimpleName() + " anomalies=" + anomalies, now);
            return;
        }
        requested++;
        logRequested(player, now);
    }

    /** 前 {@value #LOG_BURST} 行立刻放行，之後滿 5 分鐘才放行下一行。{@code now} 是單調時間（正式路徑 {@code System.nanoTime()}），時間值 0 也有效。 */
    static boolean lineDue(long now) {
        if (linesLogged < LOG_BURST) {
            linesLogged++;
            lastLineNs = now;
            return true;
        }
        if (now - lastLineNs < LOG_INTERVAL_NS) {
            return false;
        }
        lastLineNs = now;
        return true;
    }

    private static void announce() {
        announced = true;
        try {
            DebugLog.log(TAG + "首次生效（-Dmdc.bleedBloodSync=0|off 照原版）mode=" + (ENABLED ? "on" : "off"));
        } catch (RuntimeException | LinkageError e) {
            anomalies++;
        }
    }

    private static void logRequested(IsoPlayer player, long now) {
        try {
            if (lineDue(now)) {
                DebugLog.log(TAG + "requested player=" + MdcTimedActionProbe.safeName(player.getUsername()) + " #" + requested
                        + " throttled=" + throttled + " anomalies=" + anomalies);
            }
        } catch (RuntimeException | LinkageError e) {
            anomalies++;
        }
    }

    /** 第一次 anomaly 不受 {@link #lineDue} 限制、一定印出，之後才照共用閘。 */
    private static void logAnomaly(String line, long now) {
        boolean first = !anomalyLogged;
        anomalyLogged = true;
        try {
            if (first || lineDue(now)) {
                DebugLog.log(TAG + line);
            }
        } catch (RuntimeException | LinkageError e) {
            anomalies++;
        }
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

    static boolean hasPendingForTest() {
        return pending != null;
    }

    static void resetLogGateForTest() {
        linesLogged = 0;
        lastLineNs = 0L;
    }

    static void resetAnomalyLoggedForTest() {
        anomalyLogged = false;
    }
}
