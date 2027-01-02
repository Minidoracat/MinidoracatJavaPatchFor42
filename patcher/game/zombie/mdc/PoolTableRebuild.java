package zombie.mdc;

import gnu.trove.impl.hash.MdcTHash;
import gnu.trove.set.hash.THashSet;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import zombie.debug.DebugLog;

/**
 * W149 物件池的登記表快沒有空白格時，先用同樣容量重建一次（docs/patches.md 2ff）。
 *
 * <p><b>原版缺陷</b>：{@code zombie.util.Pool} 用 {@code THashSet} 登記借出去的物件，並關掉它的自動整理。歸還物件時格子只標成
 * 「已移除」，不會變回空白；空白格愈少，找「這個物件不在表裡」要翻的格子愈多，全部用完之前會先慢到每次借用都翻過大半張表。
 *
 * <p><b>手術</b>：{@code Pool.alloc} 內唯一的 {@code invokevirtual THashSet.add} 同形改道 {@link #add}。容量大於 {@value #MIN_CAPACITY}
 * 而且空白格不到一成，就在同一把鎖裡先重建，再照原版新增；先重建是為了配置不到記憶體時表還是原樣。重建的結果和
 * 原版自己在空白格歸零時做的相同，只是提早、而且比較快（{@link MdcTHash#rebuild}）；使用中的不超過容量一半，重建後至少有一半是空白，
 * 不會接連重建。
 *
 * <p>只在借用時做：表的擁有執行緒才會借用，所以沒拿鎖就走訪自己那張表的程式不會走到一半被換掉；歸還可能來自別的執行緒。
 *
 * <p>kill switch {@code -Dmdc.poolTableRebuild=0|off}：照原版（需重啟）。
 */
public final class PoolTableRebuild {
    static final boolean ENABLED = parseEnabled(System.getProperty("mdc.poolTableRebuild"));
    static final int MIN_CAPACITY = 4096;
    static final long LOG_INTERVAL_NS = 10L * 60L * 1_000_000_000L;
    private static final String TAG = "[MinidoracatJavaPatch][PoolTableRebuild] ";

    // 以下三個由本 class 的鎖保護。借用的執行緒先拿物件池的鎖再拿這把，讀數那邊只拿這把，不會互等。
    private static final List<Map.Entry<String, WeakReference<THashSet<Object>>>> tables = new ArrayList<>();
    private static long rebuilds;
    private static long maxNs;

    // 只在主執行緒（ServerMap.preupdate 頭部）
    private static boolean started;
    private static long lastLineNs;

    private PoolTableRebuild() {
    }

    static boolean parseEnabled(String raw) {
        return raw == null || !("0".equals(raw.trim()) || "off".equalsIgnoreCase(raw.trim()));
    }

    /** {@code Pool.alloc} 內 {@code inUse.add} 的改道目標；呼叫時已經拿著那張表的鎖。這裡不寫日誌。 */
    public static boolean add(THashSet<Object> inUse, Object item) {
        if (!ENABLED) {
            return inUse.add(item);
        }
        int capacity = inUse.capacity();
        if (capacity > MIN_CAPACITY && MdcTHash.free(inUse) * 10L < capacity) {
            long start = System.nanoTime();
            MdcTHash.rebuild(inUse);
            rebuilt(System.nanoTime() - start);
        }
        boolean added = inUse.add(item);
        if (capacity <= MIN_CAPACITY && inUse.capacity() > MIN_CAPACITY) {
            remember(inUse, item);
        }
        return added;
    }

    private static synchronized void remember(THashSet<Object> inUse, Object item) {
        tables.add(Map.entry(item.getClass().getSimpleName(), new WeakReference<>(inUse)));
    }

    private static synchronized void rebuilt(long ns) {
        rebuilds++;
        maxNs = Math.max(maxNs, ns);
    }

    /** 主迴圈每圈一次。由 {@link MainLoopWatchdog#tick} 呼叫，和它的開關無關。 */
    static void tick() {
        tick(System.nanoTime());
    }

    static void tick(long now) {
        if (!started) {
            started = true;
            lastLineNs = now;
            if (ENABLED) {
                // 開服時就開好，借用時不必開執行緒：那時失敗的話，物件會登記了卻沒交出去。不寫成 MdcTHash::warmUp，那會在主執行緒載入它
                Thread.ofPlatform().daemon().inheritInheritableThreadLocals(false).name("MdcPoolTableWarmUp").start(() -> MdcTHash.warmUp());
            }
            say("首次生效（-Dmdc.poolTableRebuild=0|off 照原版）mode=" + (ENABLED ? "on" : "off"));
        } else if (ENABLED && now - lastLineNs >= LOG_INTERVAL_NS) {
            lastLineNs = now;
            String line = report();
            if (line != null) {
                say(line);
            }
        }
    }

    /** 沒有夠大的表就回 null。各表的數字沒拿它的鎖，剛好在重建時讀到的只影響這一行。 */
    static synchronized String report() {
        String biggest = null;
        int capacity = 0;
        int free = 0;
        int used = 0;
        for (Iterator<Map.Entry<String, WeakReference<THashSet<Object>>>> it = tables.iterator(); it.hasNext(); ) {
            Map.Entry<String, WeakReference<THashSet<Object>>> entry = it.next();
            THashSet<Object> table = entry.getValue().get();
            if (table == null) {
                it.remove();
            } else if (table.capacity() > capacity) {
                biggest = entry.getKey();
                capacity = table.capacity();
                free = MdcTHash.free(table);
                used = table.size();
            }
        }
        return biggest == null ? null : String.format(Locale.ROOT, "tables=%d rebuilds=%d maxMs=%.1f biggest=%s capacity=%d free=%d%% used=%d",
                tables.size(), rebuilds, maxNs / 1e6, biggest, capacity, free * 100L / capacity, used);
    }

    private static void say(String line) {
        try {
            DebugLog.log(TAG + line);
        } catch (RuntimeException | LinkageError ignored) {
            // 日誌壞了不影響主迴圈
        }
    }

    // ---- 測試 ----

    static synchronized long rebuildsForTest() {
        return rebuilds;
    }
}
