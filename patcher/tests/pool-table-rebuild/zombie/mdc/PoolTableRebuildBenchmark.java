package zombie.mdc;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import gnu.trove.set.hash.THashSet;
import zombie.util.Pool;
import zombie.util.PooledObject;

/**
 * W149 的量測，手動跑，不在 build.ps1（要幾十秒，關掉開關時會跑到時限）。
 * {@code waves <多> <少> <批次> <秒數上限> [gc]}：每批 36 個物件，隨機還到剩「少」批、再借回「多」批，一次一個物件計時。
 * 加 {@code gc}：每次重建前先逼出一輪垃圾回收，這是最慢的情況（表裡每一格都要先修正位址）。
 * {@code cost}：穩定狀態下一對「歸還＋借用」要幾奈秒，小表與大表各一，全部由備用的物件供應，不會吃掉空白格。
 */
public final class PoolTableRebuildBenchmark {
    private static final int PER_BATCH = 36;
    private static final boolean PATCHED = PoolTableRebuildBenchmark.class.getClassLoader().getResource("zombie/mdc/PoolTableRebuild.class") != null;
    /** 每一次重建那一下借用花的時間（微秒），依發生順序；亂數固定，同樣參數每次跑都是同一串工作，可以跨輪比同一次。 */
    private static final List<Long> rebuilds = new ArrayList<>();
    /** 同一批重建裡，借用的執行緒自己真的在跑的時間（微秒，Windows 上一格約 15.6 毫秒）；比上面少很多就是在等作業系統分 CPU。 */
    private static final List<Long> rebuildCpu = new ArrayList<>();
    private static final java.lang.management.ThreadMXBean THREADS = java.lang.management.ManagementFactory.getThreadMXBean();

    private static boolean gcFirst, collected;
    static Object garbage;

    static final class Item extends PooledObject {
        long a, b, c, d;
    }

    public static void main(String[] args) {
        if ("cost".equals(args[0])) {
            cost(1000);
            cost(100_000);
        } else {
            gcFirst = args.length > 5;
            waves(Integer.parseInt(args[1]), Integer.parseInt(args[2]), Long.parseLong(args[3]), Integer.parseInt(args[4]));
        }
        System.exit(0);
    }

    private static void waves(int high, int low, long target, int limitSeconds) {
        Pool<Item> pool = new Pool<>(Item::new);
        THashSet<?> table = pool.getPoolStacks().get().getInUse();
        Random random = new Random(947);
        List<Item[]> batches = new ArrayList<>();
        while (batches.size() < high) {
            batches.add(spawn(pool, null));
        }
        long[] worst = new long[3];   // 借用最久、歸還最久、超過 20 ms 的次數
        long start = System.nanoTime(), mark = start, recycled = 0, marked = 0, step = target / 10;
        while (recycled < target && System.nanoTime() - start < limitSeconds * 1_000_000_000L) {
            while (batches.size() > low) {
                Item[] gone = batches.set(random.nextInt(batches.size()), batches.getLast());
                batches.removeLast();
                for (Item item : gone) {
                    long t = System.nanoTime();
                    item.release();
                    long took = System.nanoTime() - t;
                    worst[1] = Math.max(worst[1], took);
                    worst[2] += took > 20_000_000L ? 1 : 0;
                }
            }
            while (batches.size() < high) {
                batches.add(spawn(pool, worst));
                recycled++;
            }
            if (recycled - marked >= step) {
                long now = System.nanoTime();
                System.out.printf("  %,d 批次：這一段每批 %.1f 微秒%n", recycled, (now - mark) / 1e3 / (recycled - marked));
                mark = now;
                marked = recycled;
            }
        }
        double seconds = (System.nanoTime() - start) / 1e9;
        System.out.printf("waves %d<->%d recycled=%d elapsed=%.1fs usPerBatch=%.1f lastSegmentUs=%.1f maxAllocMs=%.1f maxReleaseMs=%.1f over20ms=%d capacity=%d%n",
                high, low, recycled, seconds, seconds * 1e6 / recycled,
                recycled > marked ? (System.nanoTime() - mark) / 1e3 / (recycled - marked) : 0.0, worst[0] / 1e6, worst[1] / 1e6, worst[2], table.capacity());
        if (PATCHED) {
            System.out.println("  " + PoolTableRebuild.report());
            System.out.println("  rebuildUs=" + rebuilds);
            System.out.println("  rebuildCpuUs=" + rebuildCpu);
        }
    }

    private static Item[] spawn(Pool<Item> pool, long[] worst) {
        Item[] items = new Item[PER_BATCH];
        THashSet<?> table = pool.getPoolStacks().get().getInUse();
        if (PATCHED) {
            PoolTableRebuild.tick();   // 幫手由主迴圈開
        }
        for (int i = 0; i < PER_BATCH; i++) {
            if (gcFirst) {
                collect(table);
            }
            boolean rebuild = PATCHED && PoolTableRebuild.ENABLED && table.capacity() > 4096 && gnu.trove.impl.hash.MdcTHash.free(table) * 10L < table.capacity();
            long cpu = rebuild ? THREADS.getCurrentThreadCpuTime() : 0;
            long t = System.nanoTime();
            items[i] = pool.alloc();
            long took = System.nanoTime() - t;
            if (rebuild) {
                rebuilds.add(took / 1000);
                rebuildCpu.add((THREADS.getCurrentThreadCpuTime() - cpu) / 1000);
            }
            if (worst != null) {
                worst[0] = Math.max(worst[0], took);
                worst[2] += took > 20_000_000L ? 1 : 0;
            }
        }
        return items;
    }

    /** 再借不到五百個就要重建時，一直配置到跑完一輪小回收（ZGC）。 */
    private static void collect(THashSet<?> table) {
        if (table.capacity() <= 4096 || gnu.trove.impl.hash.MdcTHash.free(table) * 10L >= table.capacity() + 5000L) {
            collected = false;
        } else if (!collected) {
            collected = true;
            var gc = java.lang.management.ManagementFactory.getGarbageCollectorMXBeans().stream().filter(b -> b.getName().equals("ZGC Minor Cycles")).findFirst().orElseThrow();
            for (long done = gc.getCollectionCount(); gc.getCollectionCount() == done; ) {
                garbage = new byte[100_000];
            }
        }
    }

    private static void cost(int live) {
        Pool<Item> pool = new Pool<>(Item::new);
        Item[] held = new Item[live];
        for (int i = 0; i < live; i++) {
            held[i] = pool.alloc();
        }
        int rounds = 20_000_000, at = 0;
        double best = Double.MAX_VALUE;
        for (int round = 0; round < 7; round++) {
            long t = System.nanoTime();
            for (int i = 0; i < rounds; i++) {
                held[at].release();
                held[at] = pool.alloc();
                at = at + 1 == live ? 0 : at + 1;
            }
            best = Math.min(best, (double) (System.nanoTime() - t) / rounds);
        }
        System.out.printf("cost live=%d capacity=%d best=%.1f ns/pair%n", live, pool.getPoolStacks().get().getInUse().capacity(), best);
    }
}
