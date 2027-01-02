package zombie.mdc;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.stream.Stream;

import gnu.trove.impl.hash.MdcTHash;
import gnu.trove.impl.hash.THash;
import gnu.trove.impl.hash.TObjectHash;
import gnu.trove.set.hash.THashSet;
import zombie.ZomboidFileSystem;
import zombie.core.logger.LoggerManager;
import zombie.core.logger.ZLogger;
import zombie.debug.DebugLog;
import zombie.debug.DebugType;
import zombie.debug.LogSeverity;
import zombie.util.Pool;
import zombie.util.PooledObject;

/**
 * W149 物件池登記表快沒有空白格時先重建：真 {@code Pool}、真 {@code THashSet}。物件池只留 {@value #KEEP} 個備用，一波歸還超過這個數就會做出
 * 新物件，空白格才會被吃掉。借到的物件逐個和「後進先出、滿了就丟」的模型比，四種組態都要相同。
 * argv：{@code vanilla}（只有 jar）與 {@code off} 是負對照，{@code on} 是出貨組態，{@code logthrow} 的日誌一寫就拋例外。
 */
public final class PoolTableRebuildTest {
    private static final java.io.PrintStream OUT = System.out;
    private static final ByteArrayOutputStream console = new ByteArrayOutputStream();
    private static final int KEEP = 100;
    private static final List<Object> alive = new ArrayList<>();   // helper 用弱參照記表，測試期間不讓它們被回收
    private static int failed;
    private static boolean on;

    static class Item extends PooledObject {
    }

    static final class Other extends Item {
    }

    /** 重建了但不重設計數的表（{@code frozen} 之後），負對照用。 */
    static final class NoReset extends THashSet<Object> {
        boolean frozen;

        @Override
        protected void computeMaxSize(int capacity) {
            if (!frozen) {
                super.computeMaxSize(capacity);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        switch (mode) {
            case "on", "logthrow" -> on = true;
            case "off", "vanilla" -> { }
            default -> throw new IllegalArgumentException(mode);
        }
        expect("自驗：Pool 的來源（vanilla＝遊戲 jar，其他＝手術後的 class）",
                Pool.class.getProtectionDomain().getCodeSource().getLocation().getPath().endsWith(".jar") == "vanilla".equals(mode));
        if (!"vanilla".equals(mode)) {
            expect("自驗：argv=" + mode + " 與 -Dmdc.poolTableRebuild=" + System.getProperty("mdc.poolTableRebuild") + " 相符", PoolTableRebuild.ENABLED == on);
            expect("parse：null／亂寫→on、0／ OFF →off", PoolTableRebuild.parseEnabled(null) && PoolTableRebuild.parseEnabled("x")
                    && !PoolTableRebuild.parseEnabled("0") && !PoolTableRebuild.parseEnabled(" OFF "));
        }

        Pool<Item> pool = pool(false, KEEP);
        churn("一張大表", pool, 6000, 60_000);
        churn("同一個 Pool 的小表（另一個執行緒自己的）", pool, 1500, 20_000, true);
        churn("同一個 Pool 的另一張大表（另一個執行緒自己的）", pool, 6000, 60_000, true);
        churn("另一個 Pool 的大表", pool(true, KEEP), 6000, 60_000);
        releasedElsewhere();
        if (on) {
            noReset();
        }
        boolean none = on && helperThreads() == 0;
        if (!"vanilla".equals(mode)) {
            reading(mode);
        }
        if (on) {
            helpersFromTheMainLoop(none);
            sameAsVanilla();
            stuckHelpers();
            readFails();
        }
        if (failed > 0) {
            OUT.println("pool-table-rebuild FAIL " + failed);
            System.exit(1);
        }
        OUT.println("pool-table-rebuild OK mode=" + mode);
        System.exit(0);
    }

    private static Pool<Item> pool(boolean other, int keep) throws Exception {
        Pool<Item> pool = new Pool<>(other ? Other::new : Item::new);
        field(Pool.class, "maxFree").setInt(pool, keep);
        alive.add(pool);
        return pool;
    }

    private static void churn(String what, Pool<Item> pool, int live, int allocs, boolean ownThread) throws Exception {
        Throwable[] thrown = {null};
        Thread t = new Thread(() -> {
            try {
                churn(what, pool, live, allocs);
            } catch (Throwable e) {
                thrown[0] = e;
            }
        });
        t.start();
        t.join();
        expect(what + "：沒有例外；實際=" + thrown[0], thrown[0] == null);
    }

    /** 先借到 {@code live} 個，再一波波隨機歸還 1～500 個、借回同樣多，直到又借了 {@code allocs} 次。 */
    private static void churn(String what, Pool<Item> pool, int live, int allocs) throws Exception {
        THashSet<?> table = pool.getPoolStacks().get().getInUse();
        alive.add(table);
        Random random = new Random(947);
        List<Item> held = new ArrayList<>(), spare = new ArrayList<>();
        Set<Item> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        int wrong = 0, dishonest = 0, resized = 0;
        long rebuilds = 0;
        double lowest = 1.0;
        while (held.size() < live) {
            wrong += borrow(pool, held, spare, seen);
        }
        int capacity = table.capacity();
        long before = on ? PoolTableRebuild.rebuildsForTest() : 0;
        for (int done = 0; done < allocs; ) {
            int wave = 1 + random.nextInt(500);
            for (int i = 0; i < wave; i++) {
                Item item = held.set(random.nextInt(held.size()), held.getLast());
                held.removeLast();
                // 拿到的剛好是最後一個時，set 已經把它換成自己
                item.release();
                if (spare.size() < KEEP) {
                    spare.add(item);
                }
            }
            for (int i = 0; i < wave; i++, done++) {
                wrong += borrow(pool, held, spare, seen);
                lowest = Math.min(lowest, (double) free(table) / table.capacity());
                resized += table.capacity() == capacity ? 0 : 1;
                if (on && PoolTableRebuild.rebuildsForTest() - before > rebuilds) {
                    rebuilds = PoolTableRebuild.rebuildsForTest() - before;
                    dishonest += honest(table, held.size()) && free(table) == capacity - held.size() ? 0 : 1;
                }
            }
        }
        boolean big = capacity > 4096;
        expect(what + "：容量 " + capacity + (big ? " 大於" : " 不到") + " 4096，途中沒變", big == (live > 4096 / 2) && resized == 0);
        expect(what + "：借到的每一個都和原版的規則一樣（先拿最後歸還的，沒有備用才做新的）", wrong == 0);
        expect(what + "：結束時表裡恰好是還沒歸還的 " + held.size() + " 個，計數等於實際", honest(table, held.size()) && held.stream().allMatch(table::contains));
        if (on && big) {
            long most = allocs / (capacity * 4L / 10) + 1;
            expect(what + "：每次借用後空白格都有一成（先檢查再新增，所以可以少一格）；最低 " + percent(lowest), lowest >= 0.1 - 1.0 / capacity);
            expect(what + "：重建 " + rebuilds + " 次，至少 1 次、不超過 " + most + " 次，每次之後計數都重設成實際的空白格", rebuilds >= 1 && rebuilds <= most && dishonest == 0);
        } else {
            expect(what + "：" + (on ? "小表照原版" : "負對照") + "，空白格會掉到一成以下；最低 " + percent(lowest) + "，重建 " + rebuilds + " 次", lowest < 0.1 && rebuilds == 0);
        }
        Item once = held.getFirst();
        for (Item item : held) {
            item.release();
        }
        String refused = null;
        try {
            once.getPoolReference().release(once);
        } catch (UnsupportedOperationException e) {
            refused = e.getMessage();
        }
        expect(what + "：全部歸還得掉，表是空的；再歸還一次照原版拒絕；實際=" + refused, table.isEmpty() && "Cannot release item. Already released.".equals(refused));
    }

    /** 借一個，和模型不同回 1。 */
    private static int borrow(Pool<Item> pool, List<Item> held, List<Item> spare, Set<Item> seen) {
        Item expected = spare.isEmpty() ? null : spare.removeLast();
        Item got = pool.alloc();
        held.add(got);
        return (expected == null ? seen.add(got) : got == expected) && !got.isFree() ? 0 : 1;
    }

    /** 主執行緒一直借，另外兩個執行緒負責歸還。不留備用：每次借都是新物件，不管排程怎麼交錯，空白格一定會被吃掉。 */
    private static void releasedElsewhere() throws Exception {
        Pool<Item> pool = pool(false, 0);
        THashSet<?> table = pool.getPoolStacks().get().getInUse();
        alive.add(table);
        LinkedBlockingQueue<Item> back = new LinkedBlockingQueue<>(500);
        Item stop = new Item();
        Throwable[] thrown = {null};
        Thread[] workers = new Thread[2];
        for (int i = 0; i < workers.length; i++) {
            workers[i] = new Thread(() -> {
                try {
                    for (Item item = back.take(); item != stop; item = back.take()) {
                        item.release();
                    }
                } catch (Throwable e) {
                    thrown[0] = e;
                }
            });
            workers[i].start();
        }
        java.util.ArrayDeque<Item> held = new java.util.ArrayDeque<>();
        while (held.size() < 5000) {
            held.add(pool.alloc());
        }
        long before = on ? PoolTableRebuild.rebuildsForTest() : 0;
        for (int i = 0; i < 80_000; i++) {
            held.add(pool.alloc());
            hand(back, held.poll(), thrown);
        }
        long rebuilds = on ? PoolTableRebuild.rebuildsForTest() - before : 0;
        for (Thread worker : workers) {
            hand(back, stop, thrown);
        }
        for (Thread worker : workers) {
            worker.join();
        }
        expect("別的執行緒歸還：沒有例外，這段期間重建了 " + rebuilds + " 次，表裡恰好是還沒歸還的 " + held.size() + " 個；實際=" + thrown[0],
                thrown[0] == null && rebuilds > 0 == on && honest(table, held.size()) && held.stream().allMatch(table::contains));
    }

    private static void hand(LinkedBlockingQueue<Item> back, Item item, Throwable[] thrown) throws InterruptedException {
        if (!back.offer(item, 60, java.util.concurrent.TimeUnit.SECONDS)) {
            throw new AssertionError("歸還的執行緒 60 秒沒有動靜", thrown[0]);
        }
    }

    private static void noReset() throws Exception {
        THashSet<Object> normal = new THashSet<>();
        NoReset broken = new NoReset();
        long normalExtra = extraRebuilds(normal), brokenExtra = extraRebuilds(broken);
        expect("重建後再新增 200 次：不再重建（" + normalExtra + "）；不重設計數的表每次都重建（負對照，" + brokenExtra + "）", normalExtra == 0 && brokenExtra == 200);
    }

    /** 換到第一次重建為止，之後再新增 200 次，回這 200 次裡重建了幾次。 */
    private static long extraRebuilds(THashSet<Object> table) {
        alive.add(table);
        table.setAutoCompactionFactor(0.0F);
        java.util.ArrayDeque<Object> held = new java.util.ArrayDeque<>();
        while (held.size() < 6000) {
            held.add(new Object());
            PoolTableRebuild.add(table, held.getLast());
        }
        if (table instanceof NoReset broken) {
            broken.frozen = true;
        }
        long before = PoolTableRebuild.rebuildsForTest();
        for (int i = 0; PoolTableRebuild.rebuildsForTest() == before; i++) {
            if (i == 100_000) {
                return -1;   // 一直沒有重建
            }
            table.remove(held.poll());
            held.add(new Object());
            PoolTableRebuild.add(table, held.getLast());
        }
        before = PoolTableRebuild.rebuildsForTest();
        for (int i = 0; i < 200; i++) {
            table.remove(held.poll());
            held.add(new Object());
            PoolTableRebuild.add(table, held.getLast());
        }
        return PoolTableRebuild.rebuildsForTest() - before;
    }

    /** 幫手由主迴圈第一圈（{@link #reading} 呼叫的 tick）開，借用的時候（拿著物件池的鎖）不開執行緒；沒有幫手也照樣重建（前面幾段就是）。 */
    private static void helpersFromTheMainLoop(boolean before) throws Exception {
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (t.getName().equals("MdcPoolTableWarmUp")) {
                t.join(60_000);
            }
        }
        expect("借用不開執行緒，主迴圈第一圈才開幫手；開好的 " + helperThreads() + " 條", before && helperThreads() > 0
                && helperThreads() == ((Thread[]) field(MdcTHash.class, "helpers").get(null)).length);
    }

    private static final String HELPER = "MdcPoolTableHash-";

    private static boolean helpersParked() {
        return Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().startsWith(HELPER)).allMatch(t -> t.getState() == Thread.State.WAITING);
    }

    private static long helperThreads() {
        return Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().startsWith(HELPER)).count();
    }

    /** 雜湊由測試指定；{@code trap} 有設就在被問雜湊時先跑它。 */
    private static final class Fixed {
        final int hash;
        Runnable trap;

        Fixed(int hash) {
            this.hash = hash;
        }

        @Override
        public int hashCode() {
            if (trap != null) {
                trap.run();
            }
            return hash;
        }
    }

    /** 重建後每一格放的是誰，要和原版 {@code rehash} 到同樣容量完全一樣；雜湊含 0、負數與大量相撞。 */
    private static void sameAsVanilla() throws Exception {
        int same = 0, dirty = 0, tables = 0;
        for (int live : new int[] {1, 1500, 6000, 30_000}) {
            for (int seed = 0; seed < 5; seed++, tables++) {
                THashSet<Object> ours = worn(live, seed), vanilla = copy(ours);
                dirty += List.of(cells(ours)).contains(TObjectHash.REMOVED) ? 1 : 0;
                rehash(vanilla);
                MdcTHash.rebuild(ours);
                same += sameCells(cells(ours), cells(vanilla)) && free(ours) == free(vanilla) && honest(ours, live) ? 1 : 0;
            }
        }
        expect("重建的結果和原版 rehash 逐格相同：" + same + "／" + tables + " 張（重建前有「已移除」的 " + dirty + " 張）", same == tables && dirty >= 15);
    }

    private static Object[] cells(THashSet<?> table) throws Exception {
        return (Object[]) field(TObjectHash.class, "_set").get(table);
    }

    private static boolean sameCells(Object[] a, Object[] b) {
        boolean same = a.length == b.length;
        for (int i = 0; same && i < a.length; i++) {
            same = a[i] == b[i];
        }
        return same;
    }

    private static THashSet<Object> copy(THashSet<Object> table) throws Exception {
        THashSet<Object> copy = new THashSet<>();
        for (String name : new String[] {"_size", "_free", "_maxSize"}) {
            field(THash.class, name).setInt(copy, field(THash.class, name).getInt(table));
        }
        field(TObjectHash.class, "_set").set(copy, cells(table).clone());
        return copy;
    }

    /** 原版自己重建的那兩步。 */
    private static void rehash(THashSet<Object> table) throws Exception {
        int capacity = cells(table).length;
        for (String name : new String[] {"rehash", "computeMaxSize"}) {
            java.lang.reflect.Method step = THash.class.getDeclaredMethod(name, int.class);
            step.setAccessible(true);
            step.invoke(table, capacity);
        }
    }

    /** 剩 {@code live} 個使用中，其餘格子大多用過又移除。 */
    private static THashSet<Object> worn(int live, int seed) {
        THashSet<Object> table = new THashSet<>();
        table.setAutoCompactionFactor(0.0F);
        Random random = new Random(seed);
        List<Object> held = new ArrayList<>();
        for (int i = 0; i < live * 3; i++) {
            if (held.size() == live) {
                table.remove(held.remove(random.nextInt(live)));
            }
            int hash = switch (i % 50) {
                case 0 -> 0;
                case 1 -> Integer.MIN_VALUE;
                case 2 -> 947;
                default -> random.nextInt();
            };
            held.add(new Fixed(hash));
            table.add(held.getLast());
        }
        return table;
    }

    /** 讀到一半出錯（配置不到記憶體也是這樣）：例外外拋，舊表原封不動，還能照常用。 */
    private static void readFails() throws Exception {
        THashSet<Object> table = worn(6000, 1);
        Fixed bad = new Fixed(7);
        table.add(bad);
        Object[] before = cells(table), content = before.clone();
        int free = free(table), max = field(THash.class, "_maxSize").getInt(table);
        RuntimeException injected = new IllegalStateException("<test> hashCode");
        injected.setStackTrace(new StackTraceElement[0]);
        bad.trap = () -> {
            throw injected;
        };
        Throwable thrown = null;
        try {
            MdcTHash.rebuild(table);
        } catch (IllegalStateException e) {
            thrown = e;
        }
        bad.trap = null;
        expect("重建到一半出錯：例外外拋，表還是原來那張、逐格與計數都沒動、東西找得到", thrown == injected && cells(table) == before && sameCells(before, content)
                && free(table) == free && field(THash.class, "_maxSize").getInt(table) == max && table.size() == 6001 && table.contains(bad));
    }

    /** 幫手全部卡在讀到一半（例如被系統擱著）：呼叫端不等，自己讀完，結果和原版相同；幫手之後醒來也動不到新表。 */
    private static void stuckHelpers() throws Exception {
        THashSet<Object> table = worn(30_000, 2), vanilla = copy(table);
        rehash(vanilla);
        var release = new java.util.concurrent.CountDownLatch(1);
        var stuck = new java.util.concurrent.CountDownLatch((int) helperThreads());
        var resumed = new java.util.concurrent.CountDownLatch((int) helperThreads());
        Runnable trap = () -> {
            try {
                if (Thread.currentThread().getName().startsWith(HELPER)) {
                    stuck.countDown();
                    release.await();
                    resumed.countDown();
                } else {
                    stuck.await(10, java.util.concurrent.TimeUnit.SECONDS);
                }
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        };
        for (Object cell : cells(table)) {
            if (cell instanceof Fixed item) {
                item.trap = trap;
            }
        }
        var rebuilt = new java.util.concurrent.FutureTask<>(() -> {
            MdcTHash.rebuild(table);
            return cells(table);
        });
        Thread.ofPlatform().daemon().start(rebuilt);
        Object[] got = null;
        try {
            got = rebuilt.get(60, java.util.concurrent.TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            // got 是 null，下面會紅
        }
        boolean ok = got != null && stuck.getCount() == 0 && release.getCount() == 1 && sameCells(got, cells(vanilla)) && honest(table, 30_000);
        release.countDown();
        boolean woke = resumed.await(10, java.util.concurrent.TimeUnit.SECONDS);
        for (int i = 0; i < 1000 && !helpersParked(); i++) {
            Thread.sleep(10);
        }
        expect("幫手全部卡住：重建照樣做完，結果和原版逐格相同，幫手醒來之後也沒變，舊表沒有被留著", ok && woke && helpersParked() && field(MdcTHash.class, "current").get(null) == null && cells(table) == got && sameCells(got, cells(vanilla)));
    }

    private static void reading(String mode) throws Exception {
        Path cache = Files.createTempDirectory("mdc-pool");
        ZomboidFileSystem.instance.setCacheDir(cache.toString());
        DebugType.General.setLogSeverity(LogSeverity.All);
        int[] writes = {0};
        Throwable[] poison = {new IllegalStateException("<test> logger")};
        DebugLog.getInstance().setStdOut("logthrow".equals(mode) ? new java.io.OutputStream() {
            @Override
            public void write(int b) {
                writes[0]++;
                if (poison[0] instanceof Error e) {
                    throw e;
                }
                throw (RuntimeException) poison[0];
            }
        } : console);
        try {
            // 走真的掛點；on 與 off 那兩個 JVM 各自的看門狗開關不影響
            MainLoopWatchdog.tick(null);
            MainLoopWatchdog.tick(null);
            int first = writes[0];
            long now = System.nanoTime();
            PoolTableRebuild.tick(now + PoolTableRebuild.LOG_INTERVAL_NS / 2);
            String quiet = text();
            PoolTableRebuild.tick(now + 2 * PoolTableRebuild.LOG_INTERVAL_NS);
            String line = text().substring(quiet.length());
            if ("logthrow".equals(mode)) {
                expect("日誌一寫就拋例外：生效狀態與讀數兩行都真的拋了，主迴圈不受影響", first > 0 && writes[0] > first);
                poison[0] = new OutOfMemoryError("<test> logger");
                Throwable thrown = null;
                try {
                    PoolTableRebuild.tick(now + 4 * PoolTableRebuild.LOG_INTERVAL_NS);
                } catch (Throwable t) {
                    thrown = t;
                }
                expect("日誌拋 OutOfMemoryError：不吞、原封外拋；實際=" + thrown, thrown == poison[0]);
                poison[0] = new IllegalStateException("<test> logger");
                return;
            }
            String head = "[MinidoracatJavaPatch][PoolTableRebuild] ";
            expect("console：生效狀態恰一行，寫明 mode", quiet.contains(head + "首次生效") && quiet.indexOf(head) == quiet.lastIndexOf(head)
                    && quiet.contains("poolTableRebuild=0|off 照原版）mode=" + (on ? "on" : "off")));
            // 大表共六張：三個 churn、別的執行緒歸還、noReset 兩張；最大的容量相同時取先登記的
            expect("console：未滿 10 分鐘不印，滿了" + (on ? "印一行讀數" : "也不印（off）") + "；實際=" + line.strip(),
                    on ? line.contains(head + "tables=6 rebuilds=" + PoolTableRebuild.rebuildsForTest() + " maxMs=")
                            && line.matches("(?s).*maxMs=\\d+\\.\\d biggest=Item capacity=\\d+ free=\\d+% used=\\d+\\R") : line.isEmpty());
        } finally {
            for (ZLogger log : ((java.util.Map<?, ?>) field(LoggerManager.class, "s_loggers").get(null)).values().toArray(new ZLogger[0])) {
                log.close();
            }
            if (field(DebugLog.class, "logFileLogger").get(DebugLog.getInstance()) instanceof ZLogger own) {
                own.close();
            }
            try (Stream<Path> files = Files.walk(cache)) {
                files.sorted(java.util.Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
            }
        }
    }

    private static String text() {
        return console.toString(StandardCharsets.UTF_8);
    }

    /** 計數和實際數出來的一樣：空白格、使用中，以及要長大的門檻。 */
    private static boolean honest(THashSet<?> table, int live) throws Exception {
        Object[] cells = (Object[]) field(TObjectHash.class, "_set").get(table);
        int free = 0, used = 0;
        for (Object cell : cells) {
            if (cell == TObjectHash.FREE) {
                free++;
            } else if (cell != TObjectHash.REMOVED) {
                used++;
            }
        }
        return free == free(table) && used == live && table.size() == live
                && field(THash.class, "_maxSize").getInt(table) == Math.min(cells.length - 1, (int) (cells.length * 0.5F));
    }

    private static final Field FREE = field(THash.class, "_free");

    private static int free(THashSet<?> table) throws Exception {
        return FREE.getInt(table);
    }

    private static Field field(Class<?> owner, String name) {
        try {
            Field f = owner.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static String percent(double ratio) {
        return String.format("%.2f%%", ratio * 100);
    }

    private static void expect(String what, boolean ok) {
        OUT.println((ok ? "  ok   " : "  FAIL ") + what);
        if (!ok) {
            failed++;
        }
    }
}
