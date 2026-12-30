package zombie.mdc;

import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.ref.WeakReference;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import se.krka.kahlua.vm.LuaClosure;
import zombie.GameWindow;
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
            if (Boolean.getBoolean("mdc.fineTicks") && !warmClock()) return; // 平常不暖：走伺服器那條，直接讀 nanoTime
            lua = context();
            System.setOut(new PrintStream(OutputStream.nullOutputStream())); // 每輪一行「saved …」，幾百輪太吵
            Map<String, Integer> plain = stopWhileWriting(false), named = stopWhileWriting(true), unpaired = stopWhileUnpaired();
            stopWhileManyAreWriting();
            entryAtTheStop();
            manyThreadsLoseNothing();
            anyOrderKeepsTheSource();
            limitsCountEveryCall();
            stuckWriterDoesNotHangTheStop();
            waitingIsNotRecording();
            lateReturnsKeepOut();
            shortcutIsForTheGameThreadOnly();
            unloadedLuaIsCollected();
            forgottenRegionKeepsNoLua();
            System.setOut(out);
            System.out.println("PASS profiler race: " + ROUNDS + " stops while another thread is recording " + plain + " " + named
                    + ", while a forgotten named region is being closed " + unpaired + ", and while four threads are recording; an entry at the very stop, threads, calls in any order, thread and source limits to the last call,"
                    + " a stuck writer does not hang the stop, waiting is not recording, late returns stay out of the next capture, finished captures keep no Lua program");
        } finally { System.setOut(out); clean(cache); }
    }

    /** 不停地「外層 → （具名區段）→ 內層」。begun／done 是外層開始與寫完的次數，給停止的那一邊夾上下限；held 是拿到手的框，停下來之後才讀。 */
    private static final class Writer extends Thread {
        final LuaClosure outer, inner;
        final boolean named;
        volatile boolean starts, run, idle = true, quit;
        volatile long begun, done;
        long held;
        volatile Throwable failure;
        Writer(boolean named, String tag) {
            this.named = named;
            outer = compile("outer" + tag + ".lua");
            inner = compile("inner" + tag + ".lua");
            setDaemon(true);
            start();
        }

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
                    held += (a == null ? 0 : 1) + (region == 0 ? 0 : 1) + (b == null ? 0 : 1);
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
        Writer writer = new Writer(named, "");
        Random random = new Random(724);
        Map<String, Integer> seen = new TreeMap<>();
        Set<String> allowed = named ? Set.of("0/0/0", "0/0/1", "0/0/2", "0/0/3", "1/0/2", "1/1/1") : Set.of("0/0/0", "0/0/1", "0/0/2", "1/0/1");
        try {
            // 電腦很忙時寫的那條常停在同一個地方：還沒撞到各種樣子就多跑幾輪
            for (int round = 0; round < ROUNDS || seen.size() < 3 && round < 10 * ROUNDS; round++) {
                boolean itsOwn = round % 2 == 1;
                if (!itsOwn) begin();
                writer.begun = writer.done = writer.held = 0;
                writer.starts = itsOwn;
                writer.run = true;
                long until = random.nextInt(400) + 1;
                while (writer.done < until && writer.failure == null) Thread.onSpinWait();
                if (round == 0) flagGoesUp();
                for (int spin = random.nextInt(200); spin > 0; spin--) Thread.onSpinWait();
                long done = writer.done;
                if (itsOwn) expire(); else MdcProfiler.stop();
                long begun = writer.begun;
                await(() -> !"saving".equals(snapshot().get("state")), "race writer completion");
                writer.pause();
                String what = "round " + round + (itsOwn ? " (deadline) " : " (stop) ") + snapshot();
                long outer = calls("outer.lua"), inner = calls("inner.lua"), region = named ? calls("<named>") : outer;
                long unfinished = number(snapshot(), "unfinished");
                if (starved(seen)) continue;
                require("complete".equals(snapshot().get("state")), "state: " + what);
                require(done <= outer && outer <= begun, "outer calls outside [" + done + ", " + begun + "]: " + what);
                require(number(snapshot(), "dropped") == unfinished && number(snapshot(), "threads") == 1, "dropped or threads: " + what);
                String state = (inner - outer) + "/" + (region - outer) + "/" + unfinished;
                if (itsOwn) require(unfinished == 0 && inner - outer <= 1 && region - outer <= inner - outer && region >= outer, "a deadline excuses its own thread: " + what);
                else {
                    require(allowed.contains(state), "half a call was recorded, " + state + ": " + what);
                    // 收尾沒算進去的入口不能還拿著框：它會占用下一輪的堆疊
                    require(writer.held == outer + inner + (named ? region : 0) + unfinished, writer.held + " entries were let in, but not every one is recorded or unfinished: " + what);
                }
                if (!itsOwn) seen.merge(state, 1, Integer::sum);
                if (inner == outer) {
                    // 子入口的時間從外層扣掉（各自捨入到奈秒，最多差 1）
                    long children = ns("outer.lua", "inclusiveMs") - ns("outer.lua", "exclusiveMs"), innermost = ns("inner.lua", "inclusiveMs");
                    require(Math.abs(children - (named ? ns("<named>", "inclusiveMs") : innermost)) <= 1, "time does not add up: " + what);
                    if (named) require(Math.abs(ns("<named>", "inclusiveMs") - ns("<named>", "exclusiveMs") - innermost) <= 1, "the region's time does not add up: " + what);
                }
            }
            require(seen.size() >= 3, "the stops never landed in the middle of a call: " + seen);
            return seen;
        } finally { writer.quit = true; writer.join(); }
    }

    /** 記帳途中旗子真的舉著：按停止的那一邊只看得到它。 */
    private static void flagGoesUp() throws Exception {
        AtomicInteger writing = writing();
        long end = System.nanoTime() + 20_000_000_000L;
        while (writing.get() == 0) require(System.nanoTime() - end < 0, "nothing shows that a call is being written");
    }

    /** 電腦太忙：寫的那條正在記一筆時被系統換下去超過一秒，照設計寫明後收尾。偶爾一次可以。 */
    private static boolean starved(Map<String, Integer> seen) {
        if (!snapshot().get("error").toString().contains("still writing")) return false;
        require(seen.merge("starved", 1, Integer::sum) <= Math.max(2, ROUNDS / 50), "too many stops gave up on the writer: " + seen);
        return true;
    }

    /** 四條都正在寫時按停止：每一條的次數各自對得上，沒返回的合計也對得上。 */
    private static void stopWhileManyAreWriting() throws Exception {
        List<Writer> writers = new ArrayList<>();
        for (int i = 0; i < 4; i++) writers.add(new Writer(i % 2 == 1, String.valueOf(i)));
        Random random = new Random(725);
        Map<String, Integer> seen = new TreeMap<>();
        try {
            for (int round = 0; round < ROUNDS; round++) {
                begin();
                for (Writer writer : writers) { writer.begun = writer.done = writer.held = 0; writer.run = true; }
                long until = random.nextInt(400) + 1;
                for (Writer writer : writers) while (writer.done < until && writer.failure == null) Thread.onSpinWait();
                long[] done = writers.stream().mapToLong(writer -> writer.done).toArray();
                if (round % 2 == 0) MdcProfiler.stop(); else expire();
                long[] begun = writers.stream().mapToLong(writer -> writer.begun).toArray();
                await(() -> !"saving".equals(snapshot().get("state")), "race writer completion");
                for (Writer writer : writers) writer.pause();
                if (starved(seen)) continue;
                long[] outer = new long[writers.size()], inner = new long[writers.size()];
                for (int i = 0; i < writers.size(); i++) {
                    outer[i] = calls("outer" + i + ".lua");
                    inner[i] = calls("inner" + i + ".lua");
                    require(done[i] <= outer[i] && outer[i] <= begun[i], "round " + round + " thread " + i + ": " + outer[i] + " outside [" + done[i] + ", " + begun[i] + "]: " + snapshot());
                }
                require("complete".equals(snapshot().get("state")) && number(snapshot(), "dropped") == number(snapshot(), "unfinished") && number(snapshot(), "threads") == writers.size()
                        && possible(outer, inner, calls("<named>"), number(snapshot(), "unfinished")),
                        "round " + round + ": four threads cannot stop like this, " + Arrays.toString(inner) + "/" + Arrays.toString(outer) + ": " + snapshot());
                long held = writers.stream().mapToLong(writer -> writer.held).sum();
                require(held == Arrays.stream(outer).sum() + Arrays.stream(inner).sum() + calls("<named>") + number(snapshot(), "unfinished"),
                        "round " + round + ": " + held + " entries were let in, but not every one is recorded or unfinished: " + snapshot());
            }
            require(possible(new long[] { 10, 10, 10, 10 }, new long[] { 10, 11, 10, 10 }, 20, 2) && !possible(new long[] { 10, 10, 10, 10 }, new long[] { 10, 11, 10, 10 }, 20, 1)
                    && !possible(new long[] { 10, 10, 10, 10 }, new long[] { 10, 11, 10, 10 }, 20, 10) && possible(new long[] { 10, 10, 10, 10 }, new long[] { 10, 11, 10, 10 }, 21, 8)
                    && !possible(new long[] { 10, 10, 10, 10 }, new long[] { 10, 11, 10, 10 }, 21, 9), "the check itself lets a lost region through");
        } finally {
            for (Writer writer : writers) writer.quit = true;
            for (Writer writer : writers) writer.join();
        }
    }

    /** 每條執行緒在同一個時刻停下來會有的次數：單號的那幾條多包一層具名區段，只知道它們合計幾次。 */
    private static boolean possible(long[] outer, long[] inner, long regions, long unfinished) {
        long least = -regions, spare = 0, regionsLeast = 0, regionsMost = 0;
        for (int i = 0; i < outer.length; i++) {
            boolean named = i % 2 == 1;
            long half = inner[i] - outer[i];
            if (half < 0 || half > 1) return false;
            least += half; // 內層寫完、外層還沒
            if (half == 0) spare += named ? 3 : 2; // 剛進下一次：最多全部都進去了
            if (named) { regionsLeast += outer[i]; regionsMost += inner[i]; }
        }
        least += regionsMost; // 內層寫完、區段還沒的
        return regionsLeast <= regions && regions <= regionsMost && least <= unfinished && unfinished <= least + spare;
    }

    /**
     * 忘了配對的具名區段，外層返回的同時有人按停止：整件事在停止之前（外層記進去、寫下沒配對、丟掉一個區段）或之後（兩個都算沒返回），不會各算一半。
     */
    private static Map<String, Integer> stopWhileUnpaired() throws Exception {
        LuaClosure outer = compile("unpaired.lua");
        Random random = new Random(726);
        Map<String, Integer> seen = new TreeMap<>();
        for (int round = 0; round < 2 * ROUNDS || seen.size() < 2 && round < 20 * ROUNDS; round++) {
            begin();
            AtomicInteger step = new AtomicInteger();
            List<Thread> writer = together(1, i -> {
                MdcProfiler.Frame frame = MdcProfiler.enter(outer);
                MdcProfiler.beginNamed("Probe:forgotten");
                step.set(1);
                while (step.get() != 2) Thread.onSpinWait();
                MdcProfiler.exit(frame, false);
            });
            while (step.get() != 1 && FAILURE.get() == null) Thread.onSpinWait();
            step.set(2);
            for (int spin = random.nextInt(60); spin > 0; spin--) Thread.onSpinWait();
            MdcProfiler.stop();
            join(writer);
            await(() -> !"saving".equals(snapshot().get("state")), "race writer completion");
            Map<String, Object> now = snapshot();
            String state = calls("unpaired.lua") + "/" + number(now, "unfinished") + "/" + number(now, "dropped") + "/" + now.get("state");
            require(state.equals("1/0/1/error") && now.get("error").toString().contains("not paired") || state.equals("0/2/2/complete") && "".equals(now.get("error")),
                    "half of it was recorded, " + state + ": " + now);
            seen.merge(state, 1, Integer::sum);
        }
        require(seen.size() == 2, "the stops all landed on the same side: " + seen);
        return seen;
    }

    private static void begin() { start(300, ""); }

    /** 期限任務做的事，現在就做。 */
    private static void expire() throws Exception {
        Object capture = field(MdcProfiler.class, "active").get(null), starter = field(capture.getClass(), "starter").get(capture);
        var finish = MdcProfiler.class.getDeclaredMethod("finish", capture.getClass(), String.class, String.class, starter.getClass());
        finish.setAccessible(true);
        finish.invoke(null, capture, "timeout", null, starter);
    }

    /** 剛好在收尾那一刻進來的入口：收尾數到了就留著（它算 unfinished），沒數到就退回去，不占下一輪的堆疊。真的撞到要停幾百次，這裡直接擺成那兩個樣子。 */
    private static void entryAtTheStop() throws Exception {
        LuaClosure closure = compile("edge.lua");
        begin();
        MdcProfiler.exit(MdcProfiler.enter(closure), false);
        Object capture = field(MdcProfiler.class, "active").get(null);
        Object lane = ((List<?>) field(capture.getClass(), "lanes").get(capture)).getFirst(), state = field(lane.getClass(), "owner").get(lane);
        Object tally = ((Map<?, ?>) field(lane.getClass(), "known").get(lane)).get(closure.prototype);
        AtomicInteger open = (AtomicInteger) field(lane.getClass(), "open").get(lane);
        var depth = field(state.getClass(), "depth");
        var push = MdcProfiler.class.getDeclaredMethod("push", capture.getClass(), state.getClass(), tally.getClass(), long.class);
        push.setAccessible(true);
        stop();
        require(push.invoke(null, capture, state, tally, 0L) == null && open.get() == 0 && depth.getInt(state) == 0, "an entry the stop did not see kept its place");
        field(lane.getClass(), "openAtStop").setInt(lane, 1);
        MdcProfiler.Frame frame = (MdcProfiler.Frame) push.invoke(null, capture, state, tally, 0L);
        require(frame != null && open.get() == 1 && depth.getInt(state) == 1, "an entry the stop did see was sent back");
        MdcProfiler.exit(frame, false);
        require(depth.getInt(state) == 0 && calls("edge.lua") == 1 && field(tally.getClass(), "calls").getLong(tally) == 1, "a call after the stop was recorded: " + snapshot());
    }

    /** 八條執行緒同時記同幾個來源，旁邊一直有人讀快照：總數一筆不差，時間加得起來。 */
    private static void manyThreadsLoseNothing() throws Exception {
        LuaClosure outer = compile("shared-outer.lua"), inner = compile("shared-inner.lua");
        int threads = 8, each = 50_000;
        start(300, "Probe");
        AtomicInteger running = new AtomicInteger(threads);
        List<Thread> all = together(threads, i -> {
            try {
                for (int n = 0; n < each; n++) {
                    MdcProfiler.Frame a = MdcProfiler.enter(outer), b = MdcProfiler.enter(inner);
                    MdcProfiler.exit(b, false);
                    MdcProfiler.exit(a, n % 100 == 0);
                }
            } finally { running.decrementAndGet(); }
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
        require(Math.abs(ns("shared-outer.lua", "inclusiveMs") - ns("shared-outer.lua", "exclusiveMs") - ns("shared-inner.lua", "inclusiveMs")) <= 1
                && ns("shared-outer.lua", "maxMs") >= ns("shared-inner.lua", "maxMs"), "threads do not add up: " + rows());
    }

    /** 入口會先猜「上次接在後面的那一支」。猜錯也要記到自己的來源：每條執行緒各照自己的亂數順序叫同一批函式，夾著被篩掉不列的。 */
    private static void anyOrderKeepsTheSource() throws Exception {
        List<LuaClosure> all = new ArrayList<>();
        for (int i = 0; i < 24; i++) all.add(compile((i % 3 == 2 ? "/mods/Other/42/media/lua/" : "") + "order" + i + ".lua"));
        long[] expected = new long[all.size()];
        start(300, "Probe");
        join(together(4, thread -> {
            Random random = new Random(thread);
            long[] mine = new long[expected.length];
            for (int n = 0; n < 200_000; n++) {
                int i = random.nextInt(mine.length);
                mine[i]++;
                MdcProfiler.exit(MdcProfiler.enter(all.get(i)), false);
            }
            synchronized (expected) { for (int i = 0; i < mine.length; i++) expected[i] += mine[i]; }
        }));
        stop();
        for (int i = 0; i < expected.length; i++) {
            long recorded = calls("order" + i + ".lua");
            require(recorded == (i % 3 == 2 ? 0 : expected[i]), "a call went to another source: order" + i + " was called " + expected[i] + " times, recorded " + recorded);
        }
        require("complete".equals(snapshot().get("state")) && number(snapshot(), "dropped") == 0, "calls in any order: " + snapshot());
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
        writing().set(1);
        long began = System.nanoTime();
        stop();
        require("error".equals(snapshot().get("state")) && snapshot().get("error").toString().contains("still writing") && calls("stuck.lua") == 1,
                "a stuck writer was not reported: " + snapshot());
        var meta = metadata(output());
        require(!meta.getBoolean("complete") && meta.getString("error").contains("still writing"), "a stuck writer was exported as complete: " + meta);
        require(System.nanoTime() - began > 900_000_000L, "the stop did not wait for the writer");
        start(300, "Probe");
        MdcProfiler.exit(MdcProfiler.enter(one), false);
        stop();
        require("complete".equals(snapshot().get("state")) && calls("stuck.lua") == 1, "the next capture inherited the stuck writer: " + snapshot());
    }

    /** 等別條執行緒寫完的時間不算錄製：不然「每秒幾毫秒」的分母會變大，看起來比實際省。 */
    private static void waitingIsNotRecording() throws Exception {
        LuaClosure one = compile("slow-writer.lua");
        start(300, "Probe");
        MdcProfiler.exit(MdcProfiler.enter(one), false);
        Object capture = field(MdcProfiler.class, "active").get(null);
        var closed = field(capture.getClass(), "closed");
        AtomicInteger writing = writing();
        writing.set(1);
        AtomicLong shut = new AtomicLong();
        List<Thread> slow = together(1, i -> {
            while (!closed.getBoolean(capture)) Thread.onSpinWait(); // 關了門才開始拖
            shut.set(System.nanoTime());
            Thread.sleep(600);
            writing.set(0);
        });
        MdcProfiler.stop();
        double waited = (System.nanoTime() - shut.get()) / 1e9, recorded = (shut.get() - field(capture.getClass(), "startNs").getLong(capture)) / 1e9;
        join(slow);
        await(() -> !"saving".equals(snapshot().get("state")), "slow writer export");
        double seconds = metadata(output()).getDouble("durationSeconds");
        require("complete".equals(snapshot().get("state")) && waited > 0.5 && seconds < recorded + 0.3 && decimal(snapshot(), "elapsedSeconds") == seconds,
                "waiting for the writer counted as recording: " + seconds + " s, the gate closed after " + recorded + " s, waited " + waited + " s: " + snapshot());
    }

    /** 上一輪進來、這一輪才返回：不舉這一輪的旗子。它裡面沒配對的區段開在這一輪，就是這一輪出錯，也不留給下一輪。 */
    private static void lateReturnsKeepOut() throws Exception {
        LuaClosure outer = compile("late-outer.lua"), inner = compile("late-inner.lua");
        begin();
        MdcProfiler.Frame late = MdcProfiler.enter(outer);
        stop();
        begin();
        MdcProfiler.exit(MdcProfiler.enter(inner), false);
        AtomicInteger writing = writing();
        writing.set(7);
        MdcProfiler.exit(late, false);
        require(writing.get() == 7, "a call from the previous capture raised this capture's flag");
        writing.set(0);
        stop();
        require("complete".equals(snapshot().get("state")) && calls("late-inner.lua") == 1 && calls("late-outer.lua") == 0 && number(snapshot(), "dropped") == 0,
                "a call from the previous capture was recorded: " + snapshot());

        begin();
        late = MdcProfiler.enter(outer);
        stop();
        begin();
        MdcProfiler.beginNamed("Probe:forgotten");
        MdcProfiler.exit(late, false);
        require(!MdcProfiler.isRecording(), "an unpaired region did not end its capture");
        await(() -> !"saving".equals(snapshot().get("state")), "unpaired region export");
        require("error".equals(snapshot().get("state")) && snapshot().get("error").toString().contains("not paired") && number(snapshot(), "unfinished") == 1
                && number(snapshot(), "dropped") == 1, "an unpaired region left from the previous capture's call was not reported: " + snapshot());
        begin();
        MdcProfiler.exit(MdcProfiler.enter(inner), false);
        stop();
        require("complete".equals(snapshot().get("state")) && calls("late-inner.lua") == 1, "the next capture inherited the unpaired region: " + snapshot());
    }

    /** 遊戲主執行緒的狀態另外記著，別條執行緒不能借到它的。 */
    private static void shortcutIsForTheGameThreadOnly() throws Exception {
        LuaClosure one = compile("shortcut.lua");
        Thread before = GameWindow.gameThread;
        GameWindow.gameThread = Thread.currentThread();
        try {
            start(300, "Probe");
            for (int i = 0; i < 2; i++) MdcProfiler.exit(MdcProfiler.enter(one), false);
            join(together(1, i -> MdcProfiler.exit(MdcProfiler.enter(one), false)));
            stop();
        } finally { GameWindow.gameThread = before; }
        require("complete".equals(snapshot().get("state")) && calls("shortcut.lua") == 3 && number(snapshot(), "threads") == 2, "another thread used the game thread's state: " + snapshot());
    }

    /** 停錄或 Lua 重載之後不能還抓著 Lua 程式，不然換存檔時清不掉舊的；下一輪錄完，上一輪的帳也要放掉。那幾條執行緒都還活著，而且沒有再進來過。 */
    private static void unloadedLuaIsCollected() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        List<Thread> alive = new ArrayList<>();
        List<WeakReference<Object>> counts = new ArrayList<>(); // 每一輪的帳；最近一輪的還要拿來顯示
        try {
            for (boolean reset : new boolean[] { false, true }) {
                List<WeakReference<Object>> old = new ArrayList<>(counts);
                old.addAll(recordAndForget(reset, alive, release, counts));
                await(() -> { System.gc(); return old.stream().allMatch(each -> each.get() == null); }, "finished captures to let go of the Lua programs and the counts before the last");
            }
        } finally { release.countDown(); }
        join(alive);
    }
    private static List<WeakReference<Object>> recordAndForget(boolean reset, List<Thread> alive, CountDownLatch release, List<WeakReference<Object>> counts) throws Exception {
        List<WeakReference<Object>> old = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch begun = new CountDownLatch(1), recorded = new CountDownLatch(3);
        List<Thread> writers = together(3, i -> { begun.await(); try { recordGone(old); } finally { recorded.countDown(); } release.await(); });
        alive.addAll(writers);
        Thread before = GameWindow.gameThread;
        GameWindow.gameThread = writers.getFirst(); // 這條還另外記著每幀跑過誰；下一輪的主執行緒是別人，它不會再進來
        try {
            start(300, "Probe");
            begun.countDown();
            recordGone(old);
            recorded.await();
        } finally {
            GameWindow.gameThread = before;
            begun.countDown();
        }
        Object capture = field(MdcProfiler.class, "active").get(null);
        require(rows().size() == 8 && old.size() == 12 && ((Map<?, ?>) field(capture.getClass(), "skipped").get(capture)).size() == 4, "not what was meant to be recorded: " + rows());
        for (Object source : (List<?>) field(capture.getClass(), "sources").get(capture)) counts.add(new WeakReference<>(source));
        if (reset) MdcProfiler.onLuaReset();
        stop();
        require((reset ? "lua-reset" : "stop").equals(metadata(output()).getString("stopReason")), "ended for another reason: " + snapshot());
        return old;
    }
    /**
     * 忘了收尾的具名區段一直掛在它那條執行緒上；它的帳串得到主執行緒同名的那本，再串到同一幀跑過的 Lua 程式。停錄後一樣要放掉。
     */
    private static void forgottenRegionKeepsNoLua() throws Exception {
        List<WeakReference<Object>> old = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch begun = new CountDownLatch(1), paired = new CountDownLatch(1), left = new CountDownLatch(1), release = new CountDownLatch(1);
        List<Thread> alive = together(2, i -> {
            begun.await();
            if (i == 0) {
                recordGone(old);
                MdcProfiler.endNamed(MdcProfiler.beginNamed("Probe:left"));
                paired.countDown();
            } else {
                paired.await();
                MdcProfiler.beginNamed("Probe:left");
                left.countDown();
            }
            release.await();
        });
        Thread before = GameWindow.gameThread;
        GameWindow.gameThread = alive.getFirst();
        try {
            begin();
            begun.countDown();
            await(() -> left.getCount() == 0 || FAILURE.get() != null, "the region to be left open");
            stop();
            require(number(snapshot(), "unfinished") == 1 && old.size() == 3, "not what was meant to be recorded: " + snapshot());
            await(() -> { System.gc(); return old.stream().allMatch(each -> each.get() == null); }, "a forgotten region to let go of the Lua programs");
        } finally {
            GameWindow.gameThread = before;
            for (CountDownLatch latch : List.of(begun, paired, release)) latch.countDown();
        }
        join(alive);
    }

    /** 兩支列出來的、一支不列的（別的 MOD，被篩掉）。照同一個順序叫幾遍，入口才會記得誰接在誰後面。 */
    private static void recordGone(List<WeakReference<Object>> old) {
        List<LuaClosure> closures = new ArrayList<>();
        for (int i = 0; i < 3; i++) closures.add(compile((i == 2 ? "/mods/Other/42/media/lua/" : "") + "gone" + i + ".lua"));
        for (int n = 0; n < 3; n++) {
            if (Thread.currentThread() == GameWindow.gameThread) MdcProfiler.frame();
            for (LuaClosure closure : closures) MdcProfiler.exit(MdcProfiler.enter(closure), false);
        }
        for (LuaClosure closure : closures) old.add(new WeakReference<>(closure.prototype));
    }

    /** 正在錄的這一輪裡第一條執行緒的旗子。 */
    private static AtomicInteger writing() throws Exception {
        Object capture = field(MdcProfiler.class, "active").get(null), lane = ((List<?>) field(capture.getClass(), "lanes").get(capture)).getFirst();
        return (AtomicInteger) field(lane.getClass(), "writing").get(lane);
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

    private static synchronized LuaClosure compile(String file) {
        try { return lua.compile(file.startsWith("/") ? file : DIR + file, "return 1"); } catch (Exception e) { throw new AssertionError(e); }
    }
    private static long calls(String suffix) {
        return rows().stream().filter(row -> row.get("file").toString().endsWith(suffix)).mapToLong(row -> number(row, "calls")).sum();
    }
    private static long ns(String suffix, String key) { return calls(suffix) == 0 ? 0 : Math.round(decimal(row(suffix), key) * 1_000_000d); }
}
