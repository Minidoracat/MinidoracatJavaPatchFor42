package zombie.mdc;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Locale;

import zombie.debug.DebugLog;
import zombie.iso.areas.DesignationZoneAnimal;
import zombie.network.GameServer;

/**
 * W118-2 離線補算範圍內的相連畜牧區記憶化（2026-12-07；docs/patches.md 2ea）。
 *
 * <p>{@code DesignationZoneAnimal.getFullZoneSize()} 與 {@code getHutchsConnected()} 在離線補算期間
 * 每次都對整組相連畜牧區重算 {@code getAllDZones(null, zone, null)}（外框逐格線性掃全部畜牧區，
 * 666 塊約 40–50 µs／次）。同一次補算範圍（{@code AnimalAwayProbe.delegate} 與
 * {@code liveHourGrow}）內只要畜牧區清單、順序與座標尺寸不變，{@code getAllDZones} 的結果完全相同。
 *
 * <p>範圍以 {@link #begin()}／{@link #end(boolean)}（支援巢狀 depth）在 {@code try/finally} 內界定。
 * 最外層範圍首次查詢時驗證並更新清單指紋（不符則清空記憶並遞增 {@code invalidations}）；範圍離開時
 * 若該範圍有用過記憶再驗一次指紋，不符則記 {@code exitMismatch} 並本次啟動停用。on 模式下每 256 次命中
 * 抽一次重算原版並逐項 identity 比對，不符即記 {@code mismatch}、本次啟動停用並當次回傳原版結果。
 *
 * <p>{@code -Dmdc.zoneNetMemo}：{@code 1|on}（預設，未知值當 on）、{@code 2|observe}（每次都回原版並比對）、
 * {@code 0|off}（直接委派原版）。
 */
public final class ZoneNetMemo {

    static final int MODE_OFF = 0;
    static final int MODE_ON = 1;
    static final int MODE_OBSERVE = 2;
    static final int MODE = parseMode(System.getProperty("mdc.zoneNetMemo"));

    private static final int SAMPLE_MASK = 255;
    private static final long BEAT_NS = 300_000_000_000L;
    private static final String TAG = "[MinidoracatJavaPatch][ZoneNetMemo] ";

    // 僅主執行緒存取（非主執行緒在入口即直接委派原版）
    private static int depth;
    private static boolean usedInScope;
    private static boolean verifiedAtEntry;
    private static boolean disabled;

    private static boolean hasSnap;
    private static int snapLen;
    private static DesignationZoneAnimal[] snapZones = new DesignationZoneAnimal[0];
    private static int[] snapCoords = new int[0];

    private static final IdentityHashMap<DesignationZoneAnimal, ArrayList<DesignationZoneAnimal>> CACHE =
            new IdentityHashMap<>();

    private static long scopes;
    private static long calls;
    private static long hits;
    private static long misses;
    private static long invalidations;
    private static long samples;
    private static long mismatch;
    private static long exitMismatch;
    private static long outside;
    private static long logErrors;
    private static long lastBeatNs;
    private static boolean announced;

    private ZoneNetMemo() {
    }

    static int parseMode(String raw) {
        if (raw == null) {
            return MODE_ON;
        }
        switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "0":
            case "off":
                return MODE_OFF;
            case "2":
            case "observe":
                return MODE_OBSERVE;
            default:
                return MODE_ON;
        }
    }

    private static boolean isMainThread() {
        Thread main = GameServer.mainThread;
        return main != null && Thread.currentThread() == main;
    }

    /** 開啟補算記憶範圍；非主執行緒、off 或已停用回 false。須配對 {@link #end(boolean)} 於 finally 呼叫。 */
    public static boolean begin() {
        if (MODE == MODE_OFF || disabled || !isMainThread()) {
            return false;
        }
        depth++;
        if (depth == 1) {
            usedInScope = false;
            verifiedAtEntry = false;
            scopes++;
        }
        return true;
    }

    /** 結束補算記憶範圍；最外層離開時若本範圍使用過記憶則再驗指紋，不符即本次啟動停用。 */
    public static void end(boolean opened) {
        if (!opened) {
            return;
        }
        if (depth > 0) {
            depth--;
        }
        if (depth == 0 && usedInScope && !disabled && !matchesFingerprint()) {
            exitMismatch++;
            disabled = true;
            clearCache();
            logDisable("exit fingerprint mismatch");
        }
    }

    /** {@code DesignationZoneAnimal.getFullZoneSize} 與 {@code getHutchsConnected} 內 {@code getAllDZones} 的同形改道。 */
    public static ArrayList<DesignationZoneAnimal> allDZones(
            ArrayList<DesignationZoneAnimal> list,
            DesignationZoneAnimal zone,
            DesignationZoneAnimal from) {
        if (MODE == MODE_OFF || disabled || !isMainThread()) {
            return DesignationZoneAnimal.getAllDZones(list, zone, from);
        }
        if (depth <= 0) {
            outside++;
            return DesignationZoneAnimal.getAllDZones(list, zone, from);
        }
        if (list != null || from != null || zone == null) {
            return DesignationZoneAnimal.getAllDZones(list, zone, from);
        }
        calls++;
        if (!verifiedAtEntry) {
            verifiedAtEntry = true;
            if (!matchesFingerprint()) {
                resnapshot();
            }
        } else if (!sameListLength()) {
            resnapshot();
        }
        usedInScope = true;
        ArrayList<DesignationZoneAnimal> cached = CACHE.get(zone);
        if (cached == null) {
            misses++;
            ArrayList<DesignationZoneAnimal> vanilla = DesignationZoneAnimal.getAllDZones(null, zone, null);
            CACHE.put(zone, vanilla);
            maybeBeat();
            return vanilla;
        }
        hits++;
        if (MODE == MODE_OBSERVE) {
            ArrayList<DesignationZoneAnimal> vanilla = DesignationZoneAnimal.getAllDZones(null, zone, null);
            samples++;
            if (!sameElements(cached, vanilla)) {
                mismatch++;
            }
            maybeBeat();
            return vanilla;
        }
        if ((hits & SAMPLE_MASK) == 1L) {
            ArrayList<DesignationZoneAnimal> vanilla = DesignationZoneAnimal.getAllDZones(null, zone, null);
            samples++;
            if (!sameElements(cached, vanilla)) {
                mismatch++;
                disabled = true;
                clearCache();
                logDisable("sample mismatch");
                return vanilla;
            }
        }
        maybeBeat();
        return cached;
    }

    private static boolean sameListLength() {
        if (!hasSnap) {
            return false;
        }
        ArrayList<DesignationZoneAnimal> list = DesignationZoneAnimal.designationAnimalZoneList;
        return list != null && list.size() == snapLen;
    }

    static boolean matchesFingerprint() {
        if (!hasSnap) {
            return false;
        }
        ArrayList<DesignationZoneAnimal> list = DesignationZoneAnimal.designationAnimalZoneList;
        if (list == null) {
            return false;
        }
        int n = list.size();
        if (n != snapLen) {
            return false;
        }
        DesignationZoneAnimal[] zones = snapZones;
        int[] coords = snapCoords;
        for (int i = 0; i < n; i++) {
            DesignationZoneAnimal z = list.get(i);
            if (z != zones[i] || z == null) {
                return false;
            }
            int base = i * 5;
            if (z.x != coords[base]
                    || z.y != coords[base + 1]
                    || z.z != coords[base + 2]
                    || z.w != coords[base + 3]
                    || z.h != coords[base + 4]) {
                return false;
            }
        }
        return true;
    }

    private static void resnapshot() {
        if (hasSnap) {
            invalidations++;
        }
        CACHE.clear();
        ArrayList<DesignationZoneAnimal> list = DesignationZoneAnimal.designationAnimalZoneList;
        if (list == null) {
            hasSnap = false;
            snapLen = 0;
            return;
        }
        int n = list.size();
        if (snapZones.length < n) {
            snapZones = new DesignationZoneAnimal[n];
            snapCoords = new int[n * 5];
        }
        for (int i = 0; i < n; i++) {
            DesignationZoneAnimal z = list.get(i);
            snapZones[i] = z;
            if (z != null) {
                int base = i * 5;
                snapCoords[base] = z.x;
                snapCoords[base + 1] = z.y;
                snapCoords[base + 2] = z.z;
                snapCoords[base + 3] = z.w;
                snapCoords[base + 4] = z.h;
            }
        }
        for (int i = n; i < snapLen; i++) {
            snapZones[i] = null;
        }
        snapLen = n;
        hasSnap = true;
    }

    private static void clearCache() {
        CACHE.clear();
        for (int i = 0; i < snapLen; i++) {
            snapZones[i] = null;
        }
        snapLen = 0;
        hasSnap = false;
    }

    private static boolean sameElements(
            ArrayList<DesignationZoneAnimal> a,
            ArrayList<DesignationZoneAnimal> b) {
        if (a == b) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }
        int n = a.size();
        if (n != b.size()) {
            return false;
        }
        for (int i = 0; i < n; i++) {
            if (a.get(i) != b.get(i)) {
                return false;
            }
        }
        return true;
    }

    private static void logDisable(String reason) {
        try {
            DebugLog.log(TAG + "DISABLED (" + reason + ") " + statsLine());
        } catch (RuntimeException | LinkageError e) {
            logErrors++;
        }
    }

    private static void maybeBeat() {
        if (announced && (calls & 63L) != 0L) {
            return;
        }
        long now = System.nanoTime();
        if (announced && now - lastBeatNs < BEAT_NS) {
            return;
        }
        String head = announced ? "" : "首次生效（-Dmdc.zoneNetMemo=0|off 停用、2|observe 只比對） ";
        announced = true;
        lastBeatNs = now;
        try {
            DebugLog.log(TAG + head + statsLine());
        } catch (RuntimeException | LinkageError e) {
            logErrors++;
        }
    }

    static String statsLine() {
        return "mode=" + MODE
                + " scopes=" + scopes
                + " calls=" + calls
                + " hits=" + hits
                + " misses=" + misses
                + " invalidations=" + invalidations
                + " samples=" + samples
                + " mismatch=" + mismatch
                + " exitMismatch=" + exitMismatch
                + " disabled=" + (disabled ? 1 : 0)
                + " outside=" + outside;
    }

    // ---- 測試用 ----

    static void corruptCacheForTest(DesignationZoneAnimal key, ArrayList<DesignationZoneAnimal> bad) {
        CACHE.put(key, bad);
    }

    static boolean matchesFingerprintForTest() {
        return matchesFingerprint();
    }

    static void resetForTest() {
        depth = 0;
        usedInScope = false;
        verifiedAtEntry = false;
        disabled = false;
        clearCache();
        scopes = 0L;
        calls = 0L;
        hits = 0L;
        misses = 0L;
        invalidations = 0L;
        samples = 0L;
        mismatch = 0L;
        exitMismatch = 0L;
        outside = 0L;
        logErrors = 0L;
        lastBeatNs = 0L;
        announced = false;
    }

    static int depthForTest() { return depth; }
    static boolean disabledForTest() { return disabled; }
    static long scopesForTest() { return scopes; }
    static long callsForTest() { return calls; }
    static long hitsForTest() { return hits; }
    static long missesForTest() { return misses; }
    static long invalidationsForTest() { return invalidations; }
    static long samplesForTest() { return samples; }
    static long mismatchForTest() { return mismatch; }
    static long exitMismatchForTest() { return exitMismatch; }
    static long outsideForTest() { return outside; }
    static long logErrorsForTest() { return logErrors; }
}
