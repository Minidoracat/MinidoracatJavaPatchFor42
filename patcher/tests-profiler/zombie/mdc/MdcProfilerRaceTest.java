package zombie.mdc;

import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.ref.WeakReference;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import se.krka.kahlua.vm.LuaClosure;
import static zombie.mdc.ProfilerTestSupport.*;

/**
 * 記帳不上鎖：一條執行緒正在記、另一條按停止，那一瞬間的呼叫不是整筆記進去就是整筆不記，一筆都不能少算或多算。
 * 直接叫入口與出口，不真的跑 Lua：一秒幾百萬次，才撞得到那幾奈秒。
 */
public final class MdcProfilerRaceTest {
    private static final int ROUNDS = Integer.getInteger("mdc.raceRounds", 150); // 沒有和有具名區段各跑這麼多輪；改到記帳那一段時用 600 驗收
    private static final String DIR = "/mods/Probe/42/media/lua/client/";
    private static LuaContext lua;

    public static void main(String[] args) throws Exception {
        Path cache = cache();
        PrintStream out = System.out;
        Thread.currentThread().setPriority(Thread.MAX_PRIORITY); // 寫的那幾條會繼承：建置機上有別的工作時也排得到
        try {
            lua = context();
            System.setOut(new PrintStream(OutputStream.nullOutputStream())); // 每輪一行「saved …」，幾百輪太吵
            Map<String, Integer> plain = stopWhileWriting(false), named = stopWhileWriting(true);
            manyThreadsLoseNothing();
            limitsCountEveryCall();
            stuckWriterDoesNotHangTheStop();
            unloadedLuaIsCollected();
            System.setOut(out);
            System.out.println("PASS profiler race: " + ROUNDS + " stops while another thread is recording " + plain + " " + named
                    + ", threads, thread and source limits to the last call, a stuck writer does not hang the stop, finished captures keep no Lua program");
        } finally { System.setOut(out); clean(cache); }
    }

    /** 不停地「外層 → （具名區段）→ 內層」。begun／done 是外層開始與寫完的次數，給停止的那一邊夾上下限。 */
    private static final class Writer extends Thread {
        final LuaClosure outer = compile("outer.lua"), inner = compile("inner.lua");
        final boolean named;
        volatile boolean starts, run, idle = true, quit;
        volatile long begun, done;
        volatile Throwable failure;
        Writer(boolean named) { this.named = named; setDaemon(true); start(); }

        @Override public void run() {
            try {
                while (!quit) {
                    if (!run) { idle = true; Thread.onSpinWait(); continue; }
                    idle = false;
                    if (starts) { MdcProfilerRaceTest.begin(); starts = false; }
                    begun++;
                    MdcProfiler.Frame a = MdcProfiler.enter(outer);
                    long region = named ? MdcProfiler.beginNamed("Probe:region") : 0;
                    MdcProfiler.Frame b = MdcProfiler.enter(inner);
                    MdcProfiler.exit(b, false);
                    MdcProfiler.endNamed(region);
                    MdcProfiler.exit(a, false);
                    done++;
                }
            } catch (Throwable e) { failure = e; idle = true; }
        }
        void pause() throws Exception {
            run = false;
            await(() -> idle || failure != null, "the writer to pause");
            if (failure != null) throw new AssertionError("writer", failure);
        }
    }

    /**
     * 偶數輪由這裡開錄、這裡停：寫的那條還沒返回的入口要算 unfinished。奇數輪由寫的那條開錄、這裡照「到期」收尾：它被截斷的不算。
     * 停的那一刻只可能是這幾種樣子：都沒進去、進了外層、進了區段、進了內層、內層寫完、區段也寫完。
     */
    private static Map<String, Integer> stopWhileWriting(boolean named) throws Exception {
        Writer writer = new Writer(named);
        Random random = new Random(724);
        Map<String, Integer> seen = new TreeMap<>();
        Set<String> allowed = named ? Set.of("0/0/0", "0/0/1", "0/0/2", "0/0/3", "1/0/2", "1/1/1") : Set.of("0/0/0", "0/0/1", "0/0/2", "1/0/1");
        try {
            for (int round = 0; round < ROUNDS; round++) {
                boolean itsOwn = round % 2 == 1;
                if (!itsOwn) begin();
                writer.begun = writer.done = 0;
                writer.starts = itsOwn;
                writer.run = true;
                long until = random.nextInt(400) + 1;
                while (writer.done < until && writer.failure == null) Thread.onSpinWait();
                for (int spin = random.nextInt(200); spin > 0; spin--) Thread.onSpinWait();
                long done = writer.done;
                if (itsOwn) expire(); else MdcProfiler.stop();
                long begun = writer.begun;
                await(() -> !"saving".equals(snapshot().get("state")), "race writer completion");
                List<Map<String, Object>> rows = rows();
                writer.pause();
                String what = "round " + round + (itsOwn ? " (deadline) " : " (stop) ") + snapshot();
                require(rows.equals(rows()), "calls after the stop changed the result: " + what);
                long outer = calls("outer.lua"), inner = calls("inner.lua"), region = named ? calls("<named>") : outer;
                long unfinished = number(snapshot(), "unfinished");
                if (snapshot().get("error").toString().contains("still writing")) { // 電腦太忙：寫的那條正在記一筆時被系統換下去超過一秒，照設計寫明後收尾
                    require(seen.merge("starved", 1, Integer::sum) <= Math.max(2, ROUNDS / 50), "too many stops gave up on the writer: " + seen);
                    continue;
                }
                require("complete".equals(snapshot().get("state")), "state: " + what);
                require(done <= outer && outer <= begun, "outer calls outside [" + done + ", " + begun + "]: " + what);
                require(number(snapshot(), "dropped") == unfinished && number(snapshot(), "threads") == 1, "dropped or threads: " + what);
                String state = (inner - outer) + "/" + (region - outer) + "/" + unfinished;
                if (itsOwn) require(unfinished == 0 && inner - outer <= 1 && region - outer <= inner - outer && region >= outer, "a deadline excuses its own thread: " + what);
                else require(allowed.contains(state), "half a call was recorded, " + state + ": " + what);
                if (!itsOwn) seen.merge(state, 1, Integer::sum);
                if (inner == outer) {
                    // 子入口的時間一奈秒不差地從外層扣掉
                    long children = ns("outer.lua", "inclusiveMs") - ns("outer.lua", "exclusiveMs");
                    require(children == (named ? ns("<named>", "inclusiveMs") : ns("inner.lua", "inclusiveMs")), "time does not add up: " + what);
                }
            }
            return seen;
        } finally { writer.quit = true; writer.join(); }
    }

    private static void begin() { start(300, ""); }

    /** 期限任務做的事，現在就做。 */
    private static void expire() throws Exception {
        Object capture = field(MdcProfiler.class, "active").get(null), starter = field(capture.getClass(), "starter").get(capture);
        var finish = MdcProfiler.class.getDeclaredMethod("finish", capture.getClass(), String.class, String.class, starter.getClass());
        finish.setAccessible(true);
        finish.invoke(null, capture, "timeout", null, starter);
    }

    /** 八條執行緒同時記同幾個來源，旁邊一直有人讀快照：總數一筆不差，時間加得起來。 */
    private static void manyThreadsLoseNothing() throws Exception {
        LuaClosure outer = compile("shared-outer.lua"), inner = compile("shared-inner.lua");
        int threads = 8, each = 50_000;
        start(300, "Probe");
        AtomicInteger running = new AtomicInteger(threads);
        List<Thread> all = together(threads, i -> {
            for (int n = 0; n < each; n++) {
                MdcProfiler.Frame a = MdcProfiler.enter(outer), b = MdcProfiler.enter(inner);
                MdcProfiler.exit(b, false);
                MdcProfiler.exit(a, n % 100 == 0);
            }
            running.decrementAndGet();
        });
        while (running.get() > 0) {
            for (Map<String, Object> row : rows()) require(number(row, "calls") <= (long) threads * each, "a snapshot invented calls: " + row);
            require(((List<?>) MdcProfiler.snapshot(1).get("rows")).size() <= 1, "single-row snapshot");
        }
        join(all);
        stop();
        require(calls("shared-outer.lua") == (long) threads * each && calls("shared-inner.lua") == (long) threads * each
                && number(row("shared-outer.lua"), "thrown") == (long) threads * each / 100 && number(row("shared-inner.lua"), "thrown") == 0
                && number(snapshot(), "threads") == threads && number(snapshot(), "dropped") == 0, "threads lost calls: " + snapshot());
        require(ns("shared-outer.lua", "inclusiveMs") - ns("shared-outer.lua", "exclusiveMs") == ns("shared-inner.lua", "inclusiveMs")
                && ns("shared-outer.lua", "maxMs") >= ns("shared-inner.lua", "maxMs"), "threads do not add up: " + rows());
    }

    /** 超過執行緒上限、來源上限的，每一次呼叫都要算進 dropped，不多也不少。 */
    private static void limitsCountEveryCall() throws Exception {
        LuaClosure one = compile("limit.lua");
        int threads = MdcProfiler.MAX_THREADS + 8, each = 1_000;
        start(300, "Probe");
        join(together(threads, i -> { for (int n = 0; n < each; n++) MdcProfiler.exit(MdcProfiler.enter(one), false); }));
        stop();
        require(calls("limit.lua") == (long) MdcProfiler.MAX_THREADS * each && number(snapshot(), "dropped") == 8L * each
                && number(snapshot(), "threads") == MdcProfiler.MAX_THREADS && number(snapshot(), "unfinished") == 0, "thread limit: " + snapshot());

        int over = 52, writers = 4;
        List<LuaClosure> many = new ArrayList<>();
        for (int i = 0; i < MdcProfiler.MAX_SOURCES + over; i++) many.add(compile("many" + i + ".lua"));
        start(300, "Probe");
        join(together(writers, i -> {
            for (int pass = 0; pass < 2; pass++) for (int n = 0; n < many.size(); n++) MdcProfiler.exit(MdcProfiler.enter(many.get((n + i * 500) % many.size())), false);
        }));
        stop();
        long total = 0;
        try (var lines = java.nio.file.Files.lines(output().resolve("summary.csv"))) {
            for (String line : lines.skip(1).toList()) total += Long.parseLong(line.split("\",")[3].split(",")[0]);
        }
        require(total == 2L * writers * MdcProfiler.MAX_SOURCES && number(snapshot(), "dropped") == 2L * writers * over
                && number(snapshot(), "rowsTotal") == MdcProfiler.MAX_SOURCES, "source limit: recorded " + total + " " + snapshot());
    }

    /** 正在記一筆的那條再也沒回來：停止的可能是遊戲主執行緒，等一秒就照樣收尾並寫明，不能跟著卡死。 */
    private static void stuckWriterDoesNotHangTheStop() throws Exception {
        LuaClosure one = compile("stuck.lua");
        start(300, "Probe");
        MdcProfiler.exit(MdcProfiler.enter(one), false);
        Object capture = field(MdcProfiler.class, "active").get(null), lane = ((List<?>) field(capture.getClass(), "lanes").get(capture)).getFirst();
        ((AtomicInteger) field(lane.getClass(), "writing").get(lane)).set(1);
        long began = System.nanoTime();
        stop();
        require("error".equals(snapshot().get("state")) && snapshot().get("error").toString().contains("still writing") && calls("stuck.lua") == 1,
                "a stuck writer was not reported: " + snapshot());
        require(System.nanoTime() - began > 900_000_000L, "the stop did not wait for the writer");
        start(300, "Probe");
        MdcProfiler.exit(MdcProfiler.enter(one), false);
        stop();
        require("complete".equals(snapshot().get("state")) && calls("stuck.lua") == 1, "the next capture inherited the stuck writer: " + snapshot());
    }

    /** 帳本身留在執行緒身上直到下一輪；停錄之後不能還抓著 Lua 程式，不然重載 Lua、換存檔都清不掉舊的。 */
    private static void unloadedLuaIsCollected() throws Exception {
        List<WeakReference<Object>> old = recordAndForget();
        await(() -> { System.gc(); return old.stream().allMatch(each -> each.get() == null); }, "finished captures to let go of the Lua programs");
    }
    private static List<WeakReference<Object>> recordAndForget() throws Exception {
        List<WeakReference<Object>> old = new ArrayList<>();
        start(300, "Probe");
        for (int i = 0; i < 3; i++) {
            LuaClosure closure = compile((i == 2 ? "../../../../../Other/42/media/lua/" : "") + "gone" + i + ".lua");
            MdcProfiler.exit(MdcProfiler.enter(closure), false);
            old.add(new WeakReference<>(closure.prototype));
        }
        require(rows().size() >= 2, "nothing was recorded: " + rows());
        stop();
        return old;
    }

    private interface Job { void run(int i) throws Exception; }
    private static final AtomicReference<Throwable> FAILURE = new AtomicReference<>();
    private static List<Thread> together(int threads, Job job) {
        List<Thread> all = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            int me = i;
            Thread thread = new Thread(() -> { try { job.run(me); } catch (Throwable e) { FAILURE.compareAndSet(null, e); } });
            all.add(thread);
            thread.start();
        }
        return all;
    }
    private static void join(List<Thread> all) throws Exception {
        for (Thread thread : all) thread.join();
        if (FAILURE.get() != null) throw new AssertionError(FAILURE.get());
    }

    private static LuaClosure compile(String file) {
        try { return lua.compile(DIR + file, "return 1"); } catch (Exception e) { throw new AssertionError(e); }
    }
    private static long calls(String suffix) {
        return rows().stream().filter(row -> row.get("file").toString().endsWith(suffix)).mapToLong(row -> number(row, "calls")).sum();
    }
    private static long ns(String suffix, String key) { return calls(suffix) == 0 ? 0 : Math.round(decimal(row(suffix), key) * 1_000_000d); }
}
