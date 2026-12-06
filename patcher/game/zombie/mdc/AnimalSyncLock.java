package zombie.mdc;

import java.util.Collection;
import java.util.HashSet;
import java.util.Locale;

import zombie.debug.DebugLog;
import zombie.network.GameServer;

/**
 * W119 動物同步 {@code sendToClients} 寫入端加鎖（2026-12-07；docs/patches.md 2dz）。
 *
 * <p>{@code AnimalSynchronizationManager.update()} 已在 {@code synchronized (sendToClients)} 內走訪並清空
 * {@code sendToClients}，但兩個 {@code setSendToClients} 多載沒有拿鎖，背景載入執行緒經 {@code setHealth}／
 * {@code sendExtraUpdateToClients} 寫入時偶爾觸發 {@code ConcurrentModificationException}。將兩個 setter 內的
 * {@code HashSet.add}／{@code addAll} 改道到這裡，對同一個 {@code sendToClients} 實例加鎖。
 *
 * <p>鎖內不呼叫任何外部方法、沒有第二把鎖；心跳只在主執行緒每 4096 次且離開鎖後檢查，避免熱路徑額外開銷與鎖內 I/O。
 * kill switch：{@code -Dmdc.animalSyncLock=0|off}（回原版，需重啟）。
 */
public final class AnimalSyncLock {

    static final boolean ENABLED = parseEnabled(System.getProperty("mdc.animalSyncLock"));
    private static final long BEAT_NS = 300_000_000_000L;
    private static final String TAG = "[MinidoracatJavaPatch][AnimalSyncLock] ";

    // 均在 synchronized (set) 內讀寫；非競爭路徑只有鎖與兩次欄位遞增，不取時間。
    private static long calls;
    private static long offThread;
    private static final String[] THREADS = new String[4];
    private static int threadCount;

    // 僅主執行緒讀寫；lastBeatNs 與 announced 在 synchronized (set) 內決定心跳時更新，logErrors 在出鎖後讀寫
    private static long lastBeatNs;
    private static boolean announced;
    private static long logErrors;

    private AnimalSyncLock() {
    }

    static boolean parseEnabled(String raw) {
        if (raw == null) {
            return true;
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        return !"0".equals(norm) && !"off".equals(norm);
    }

    /** {@code AnimalSynchronizationManager.setSendToClients(Short)} 內 {@code HashSet.add} 的同形改道。 */
    @SuppressWarnings({"rawtypes", "unchecked"})
    public static boolean add(HashSet set, Object o) {
        if (!ENABLED) {
            return set.add(o);
        }
        boolean doBeat = false;
        boolean snapFirst = false;
        long snapCalls = 0L;
        long snapOffThread = 0L;
        String[] snapThreads = null;
        boolean result;
        synchronized (set) {
            calls++;
            Thread main = GameServer.mainThread;
            if (main != null) {
                if (Thread.currentThread() != main) {
                    offThread++;
                    recordThreadName(Thread.currentThread().getName());
                } else if (!announced || (calls & 4095L) == 0L) {
                    long now = System.nanoTime();
                    if (!announced || now - lastBeatNs >= BEAT_NS) {
                        doBeat = true;
                        snapFirst = !announced;
                        announced = true;
                        lastBeatNs = now;
                        snapCalls = calls;
                        snapOffThread = offThread;
                        snapThreads = snapshotThreads();
                    }
                }
            }
            result = set.add(o);
        }
        if (doBeat) {
            maybeBeat(snapFirst, snapCalls, snapOffThread, snapThreads);
        }
        return result;
    }

    /** {@code AnimalSynchronizationManager.setSendToClients(HashSet)} 內 {@code HashSet.addAll} 的同形改道。 */
    @SuppressWarnings({"rawtypes", "unchecked"})
    public static boolean addAll(HashSet set, Collection c) {
        if (!ENABLED) {
            return set.addAll(c);
        }
        boolean doBeat = false;
        boolean snapFirst = false;
        long snapCalls = 0L;
        long snapOffThread = 0L;
        String[] snapThreads = null;
        boolean result;
        synchronized (set) {
            calls++;
            Thread main = GameServer.mainThread;
            if (main != null) {
                if (Thread.currentThread() != main) {
                    offThread++;
                    recordThreadName(Thread.currentThread().getName());
                } else if (!announced || (calls & 4095L) == 0L) {
                    long now = System.nanoTime();
                    if (!announced || now - lastBeatNs >= BEAT_NS) {
                        doBeat = true;
                        snapFirst = !announced;
                        announced = true;
                        lastBeatNs = now;
                        snapCalls = calls;
                        snapOffThread = offThread;
                        snapThreads = snapshotThreads();
                    }
                }
            }
            result = set.addAll(c);
        }
        if (doBeat) {
            maybeBeat(snapFirst, snapCalls, snapOffThread, snapThreads);
        }
        return result;
    }

    private static void recordThreadName(String name) {
        if (threadCount >= THREADS.length || name == null) {
            return;
        }
        for (int i = 0; i < threadCount; i++) {
            if (name.equals(THREADS[i])) {
                return;
            }
        }
        THREADS[threadCount++] = name;
    }

    private static String[] snapshotThreads() {
        int count = threadCount;
        String[] out = new String[count];
        System.arraycopy(THREADS, 0, out, 0, count);
        return out;
    }

    private static void maybeBeat(boolean first, long snapCalls, long snapOffThread, String[] snapThreads) {
        String head = first ? "首次生效（-Dmdc.animalSyncLock=0|off 停用） " : "";
        StringBuilder sb = new StringBuilder(96);
        sb.append(TAG).append(head)
                .append("calls=").append(snapCalls)
                .append(" offThread=").append(snapOffThread)
                .append(" threads=[");
        for (int i = 0; i < snapThreads.length; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(snapThreads[i]);
        }
        sb.append(']');
        try {
            DebugLog.log(sb.toString());
        } catch (RuntimeException | LinkageError e) {
            logErrors++;
        }
    }

    // ---- 測試用 ----

    static boolean enabledForTest() {
        return ENABLED;
    }

    static long callsForTest() {
        return calls;
    }

    static long offThreadForTest() {
        return offThread;
    }

    static long logErrorsForTest() {
        return logErrors;
    }

    static String[] threadsForTest() {
        String[] out = new String[threadCount];
        System.arraycopy(THREADS, 0, out, 0, threadCount);
        return out;
    }
}
