package zombie.mdc;

import gnu.trove.set.hash.TIntHashSet;

import java.lang.reflect.Field;

import zombie.debug.DebugLog;
import zombie.iso.IsoChunk;
import zombie.vehicles.VehiclesDB2;

/**
 * W144 地圖檔被刷新掉的區塊，第一次載入時也讀回停在那裡的車（docs/patches.md 2fa）。
 *
 * <p><b>原版缺陷</b>：{@code ServerMap$ServerCell.loadVehicles} 只替有存檔的區塊到 vehicles.db 找車，沒有地圖檔的區塊當成
 * 從沒去過，一律不找。離線刷新只移走地圖檔、車輛資料庫還在，所以刷新後第一個到的人看不到原本停在那裡的車，要等那一帶卸載
 * 再載入才出現。{@code doLoadGridsquare} 早就考慮過這種區塊：資料庫登記過車的（{@code isChunkSeen}）不再生原版的車。
 *
 * <p><b>手術</b>：{@code loadVehicles} 內唯一的 {@code invokevirtual IsoChunk.isNewChunk()Z} 同形改道 {@link #isNewChunk}：
 * 沒有地圖檔、但開服時登記過或這次開服走過的區塊回 false，照原版的路去找車；其餘的新區塊照樣不找。生新車的規則完全沒動。
 * 之後的事（同一台車不載入第二次、過期的查詢作廢）都是原版 {@code QueueLoadChunk.processMain}，和有存檔的區塊走同一條路。
 *
 * <p>不能在這裡問 {@code isChunkSeen}：{@code Load2} 先跑完 {@code doLoadGridsquare}，走到這裡時整格 64 個區塊都已經標成去過。
 * 所以另外記兩份：主迴圈第一圈、還沒有任何載入格時抄下的原版那份（{@code atStart}，裡面只有資料庫登記的），和這次開服走過
 * 這裡的區塊（{@code visited}）。不直接讀 vehicles.db：主執行緒會和原版背景執行緒的存檔搶鎖，搶輸的那次存檔原版不重試。
 *
 * <p>kill switch {@code -Dmdc.refreshedChunkVehicles=0|off}：照原版（需重啟）。
 */
public final class RefreshedChunkVehicles {
    static final boolean ENABLED = parseEnabled(System.getProperty("mdc.refreshedChunkVehicles"));
    private static final String TAG = "[MinidoracatJavaPatch][RefreshedChunkVehicles] ";
    static final int LOG_BURST = 20;
    static final long LOG_INTERVAL_NS = 5L * 60L * 1_000_000_000L;

    // tick 與 loadVehicles 都只在主執行緒跑（ServerMap.preupdate 頭部、preupdate → Load2）。
    private static boolean started;
    private static TIntHashSet atStart;   // null＝照原版（off，或抄不到原版那份）
    private static final TIntHashSet visited = new TIntHashSet();
    private static long chunks;
    private static long fresh;
    private static long queried;
    private static long anomalies;
    private static int linesLogged;
    private static long lastLineNs;

    private RefreshedChunkVehicles() {
    }

    static boolean parseEnabled(String raw) {
        return raw == null || !("0".equals(raw.trim()) || "off".equalsIgnoreCase(raw.trim()));
    }

    /** 主迴圈第一圈抄一次，早於任何載入格。由 {@link MainLoopWatchdog#tick} 呼叫，和它的開關無關。 */
    static void tick() {
        if (started) {
            return;
        }
        started = true;
        atStart = ENABLED ? seenChunks() : null;
        say("首次生效（-Dmdc.refreshedChunkVehicles=0|off 照原版）mode=" + (atStart != null ? "on known=" + atStart.size() : ENABLED ? "failed" : "off"));
    }

    /** {@code loadVehicles} 內 {@code isNewChunk} 的改道目標：true＝照原版不找車。 */
    public static boolean isNewChunk(IsoChunk chunk) {
        boolean isNew = chunk.isNewChunk();
        if (atStart == null) {
            return isNew;
        }
        chunks++;
        // 世界最多 ±250 格（wx、wy ±8000），各 16 位元裝得下
        boolean first = visited.add(chunk.wy << 16 | chunk.wx & 0xFFFF);
        if (!isNew) {
            return false;
        }
        // shortcut: 原版的鍵沒有遮罩，負 wx 只分得出欄，開服時有車的那幾欄每個全新區塊多查一次空的；真的常有人在那裡探索再改成讀精確座標
        if (first && !atStart.contains(chunk.wy << 16 | chunk.wx)) {
            fresh++;
            return true;
        }
        queried++;
        report(chunk.wx, chunk.wy, System.nanoTime());
        return false;
    }

    /** 抄一份原版記的「去過的區塊」（開服時由 vehicles.db 每一列填入）；兩層都是 private，只能用反射。 */
    private static TIntHashSet seenChunks() {
        try {
            Field main = VehiclesDB2.class.getDeclaredField("main");
            main.setAccessible(true);
            Object thread = main.get(VehiclesDB2.instance);
            Field seen = thread.getClass().getDeclaredField("seenChunks");
            seen.setAccessible(true);
            return new TIntHashSet((TIntHashSet) seen.get(thread));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            anomalies++;
            say("讀不到原版的 seenChunks，照原版：" + e);
            return null;
        }
    }

    /** 前 {@value #LOG_BURST} 個區塊立刻印，之後滿 5 分鐘才印下一行（數字是累計，不會漏）。 */
    static void report(int wx, int wy, long now) {
        if (linesLogged < LOG_BURST) {
            linesLogged++;
        } else if (now - lastLineNs < LOG_INTERVAL_NS) {
            return;
        }
        lastLineNs = now;
        say("lookup chunk=" + wx + "," + wy + " queried=" + queried + " fresh=" + fresh + " chunks=" + chunks + " anomalies=" + anomalies);
    }

    private static void say(String line) {
        try {
            DebugLog.log(TAG + line);
        } catch (RuntimeException | LinkageError e) {
            anomalies++;
        }
    }

    // ---- 測試 ----

    static long queriedForTest() {
        return queried;
    }

    static long freshForTest() {
        return fresh;
    }

    static long anomaliesForTest() {
        return anomalies;
    }
}
