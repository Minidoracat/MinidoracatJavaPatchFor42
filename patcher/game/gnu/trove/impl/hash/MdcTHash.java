package gnu.trove.impl.hash;

import gnu.trove.set.hash.THashSet;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.locks.LockSupport;

/**
 * W149：{@link zombie.mdc.PoolTableRebuild} 要用的 Trove 內部（protected，只有同 package 拿得到）。
 * 本 class 不被主迴圈的 tick 碰到：{@code patcher/tests-listing} 的原版組把 helper 當 loose class 放在簽章 jar 旁邊，
 * 在這裡載入會和 {@link THash} 的簽章者不同。
 */
public final class MdcTHash {
    private static final int BLOCK = 8192;
    /** 幫忙讀雜湊的執行緒，{@link #warmUp} 開好之後才有；還沒有就由呼叫端自己讀完。 */
    private static volatile Thread[] helpers = {};
    /** 正在重建的那張表要讀的部分。兩張表同時重建時只有後來的有幫手，先來的自己讀完。 */
    private static volatile Runnable current;

    private MdcTHash() {
    }

    /** 還沒被任何元素用過的格子數。移除元素不會加回來，只有重建才會。 */
    public static int free(THash table) {
        return table._free;
    }

    /**
     * 容量不變地重建，丟掉「已移除」的記號；每個物件落在哪一格，和原版 {@code rehash} 到同樣容量完全相同，只是比較快。
     * 原版照 {@code postInsertHook} 在空白格歸零時的那兩步：{@code rehash}，再用 {@code computeMaxSize} 重設計數。少了後者，之後每次新增都會再重建一次。
     *
     * <p>慢在讀：垃圾回收搬過物件之後，表裡每一格第一次讀都要先修正位址，再到各個物件身上讀雜湊，整張表一格接一格等。
     * 所以分段讓幫手一起讀；放進新表由呼叫端照原版的順序一個一個放。呼叫端拿著物件池的鎖，這段期間沒有人會改舊表。
     *
     * <p>呼叫端不等幫手讀完：分完之後還沒讀好的段落（幫手被系統擱著、根本沒空），自己再讀一次，雜湊不會變，兩邊寫的是同一個數字。
     * 幫手只讀雜湊、不拿鎖，叫醒它們不必排隊也不會開執行緒。新表全部放好才換上去：配置不到記憶體時舊表原封不動。
     */
    public static void rebuild(THashSet<?> table) {
        Object[] old = table._set;
        int capacity = old.length;
        Object[] fresh = new Object[capacity];
        Arrays.fill(fresh, TObjectHash.FREE);
        int[] hashes = new int[capacity];
        AtomicIntegerArray read = new AtomicIntegerArray((capacity - 1) / BLOCK + 1);
        AtomicInteger next = new AtomicInteger();
        Runnable work = () -> {
            for (int block; (block = next.getAndIncrement()) < read.length(); ) {
                readHashes(old, hashes, block);
                read.set(block, 1);
            }
        };
        if (read.length() > 1) {
            current = work;
            for (Thread helper : helpers) {
                LockSupport.unpark(helper);
            }
        }
        work.run();
        current = null;   // 沒醒過來的幫手不必做，也不留住舊表
        for (int block = 0; block < read.length(); block++) {
            if (read.get(block) == 0) {
                readHashes(old, hashes, block);
            }
        }
        for (int i = capacity; i-- > 0; ) {
            Object item = old[i];
            if (item != TObjectHash.FREE && item != TObjectHash.REMOVED) {
                int index = hashes[i] % capacity;
                if (fresh[index] != TObjectHash.FREE) {
                    int probe = 1 + hashes[i] % (capacity - 2);
                    do {
                        index -= probe;
                        if (index < 0) {
                            index += capacity;
                        }
                    } while (fresh[index] != TObjectHash.FREE);
                }
                fresh[index] = item;
            }
        }
        table._set = fresh;
        table.computeMaxSize(capacity);
    }

    private static void readHashes(Object[] cells, int[] hashes, int block) {
        for (int i = block * BLOCK, end = Math.min(i + BLOCK, cells.length); i < end; i++) {
            Object item = cells[i];
            if (item != TObjectHash.FREE && item != TObjectHash.REMOVED) {
                hashes[i] = item.hashCode() & 0x7fffffff;
            }
        }
    }

    private static void help() {
        while (true) {
            Runnable work = current;
            if (work != null) {
                work.run();
                work = null;
            }
            LockSupport.park();
        }
    }

    /**
     * 開好幫手，再拿自己的小表重建兩百次讓 JIT 先編譯好，遊戲第一次重建才不會特別久。不碰遊戲的表，在自己的執行緒跑一次。
     */
    public static void warmUp() {
        Thread[] started = new Thread[Math.clamp(Runtime.getRuntime().availableProcessors() - 1, 1, 7)];
        for (int i = 0; i < started.length; i++) {
            started[i] = Thread.ofPlatform().daemon().inheritInheritableThreadLocals(false).name("MdcPoolTableHash-" + i).start(MdcTHash::help);
            helpers = started;   // 每開好一條就公布；還沒開的是 null，unpark 會略過
        }
        THashSet<Object> small = new THashSet<>();
        small.setAutoCompactionFactor(0.0F);
        Object[] items = new Object[5000];
        for (int i = 0; i < items.length; i++) {
            small.add(items[i] = new Object());
        }
        for (int i = 0; i < 200; i++) {
            small.remove(items[i]);
            rebuild(small);
        }
    }
}
