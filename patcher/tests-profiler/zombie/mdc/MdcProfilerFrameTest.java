package zombie.mdc;

import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import org.json.JSONObject;
import se.krka.kahlua.vm.JavaFunction;
import se.krka.kahlua.vm.KahluaTable;
import se.krka.kahlua.vm.LuaClosure;
import zombie.FPSTracking;
import zombie.GameWindow;
import static zombie.mdc.ProfilerTestSupport.*;

/**
 * 幀摘要（frames／frameSeconds／stalls）：真時鐘、真 Kahlua，只有客戶端跑。
 * 不帶參數＝patched GameWindow 與 helper；vanilla＝jar 原版的 GameWindow（負對照：同樣兩幀，三個欄位整組不出現）。
 */
public final class MdcProfilerFrameTest {
    private static final String LUA = "/mods/Probe/42/media/lua/client/";
    private static final Set<String> TIMES_ONLY = Set.of("atSeconds", "ms");
    private static final FPSTracking FPS = new FPSTracking();

    public static void main(String[] args) throws Exception {
        Path cache = cache();
        try {
            GameWindow.gameThread = Thread.currentThread();
            if (args.length == 1 && args[0].equals("vanilla")) {
                context();
                start(30, "");
                realFrame(); realFrame();
                requireNoFrameData(finished());
                System.out.println("PASS profiler frames vanilla: jar 原版的 GameWindow 跑兩幀，沒有幀欄位（負對照）");
                return;
            }
            if (!warmClock()) return;
            captureWithoutHookHasNoFrameData();
            realGameWindowMarksEachFrame();
            helperKeepsTheOriginalCall();
            longestFiveMatchIndependentTimes();
            oneFrameAccountsForItsOwnLua();
            sourceRowsReachPastTheFirstHundred();
            crossingEntryDropsAttribution();
            filteredAndIncompleteCapturesKeepOnlyTimes();
            otherThreadsStayOut();
            wrongThreadDropsTheSummary();
            deadlineCutsTheLastFrame();
            oldCaptureCannotTouchTheNext();
            exportFailuresKeepTheSummary();
            System.out.println("PASS profiler frames: patched GameWindow, original call, longest five vs independent clock, per-frame self/longest-call sources and CSV rows, crossing entries, filter/dropped/source-limit, threads, deadline, late return, reset, export failures");
        } finally { clean(cache); }
    }

    /** 要排第一：這時整個 JVM 還沒有人呼叫過幀掛點，等於沒掛到。 */
    private static void captureWithoutHookHasNoFrameData() throws Exception {
        LuaContext lua = context();
        start(30, "");
        lua.call(lua.compile(LUA + "plain.lua", "return 1"));
        requireNoFrameData(finished());
        // 停錄之後、背景匯出之前才第一次打到掛點：這一輪照樣是沒有幀資料，不能看匯出排到什麼時候
        var worker = (java.util.concurrent.ExecutorService) field(MdcProfiler.class, "worker").get(null);
        CountDownLatch release = new CountDownLatch(1);
        worker.execute(() -> { try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } });
        try {
            start(30, "");
            MdcProfiler.stop();
            tick();
        } finally { release.countDown(); }
        await(() -> !"saving".equals(snapshot().get("state")), "blocked writer completion");
        requireNoFrameData(read());
    }

    /** 真的呼叫改過的 GameWindow.frameStep：後面的 logic 在測試環境會失敗，但幀界在它之前就記了。 */
    private static void realGameWindowMarksEachFrame() throws Exception {
        context();
        start(30, "");
        realFrame(); realFrame(); realFrame();
        require(stalls(finished(), 2).size() == 2, "three GameWindow frames did not give two intervals");
    }

    private static void helperKeepsTheOriginalCall() throws Exception {
        FPSTracking fps = new FPSTracking();
        MdcProfilerHooks.frameStep(fps);
        long elapsed = MdcProfilerHooks.frameStep(fps);
        require(field(FPSTracking.class, "last10index").getInt(fps) == 2, "the original method did not run exactly once per call");
        require(elapsed == ((long[]) field(FPSTracking.class, "last10").get(fps))[1], "the original return value changed: " + elapsed);
        context();
        start(30, "");
        tick();
        try {
            MdcProfilerHooks.frameStep(null);
            throw new AssertionError("the original exception was swallowed");
        } catch (NullPointerException expected) { /* 原方法沒有成功返回：不記幀界 */ }
        stalls(finished(), 0);
    }

    /** 七個長度不同的間隔，榜滿之後先來一個要插隊的、再來一個不該進榜的；頭尾各有一段最長的空檔，不是完整的一幀，不能進榜。 */
    private static void longestFiveMatchIndependentTimes() throws Exception {
        context();
        start(30, "");
        long startNs = field(capture().getClass(), "startNs").getLong(capture());
        spin(90);
        long[][] around = new long[8][];
        int[] lengths = {48, 12, 60, 24, 36, 42, 6};
        for (int i = 0; i < around.length; i++) {
            if (i > 0) spin(lengths[i - 1]);
            long before = System.nanoTime();
            tick();
            around[i] = new long[]{before, System.nanoTime()};
        }
        spin(90);
        require(!snapshot().containsKey("frames") && !MdcProfiler.snapshot(1).containsKey("frames"), "a running capture showed the frame summary");
        Finished done = finished();
        List<JSONObject> stalls = stalls(done, 7);
        double total = done.meta.getDouble("frameSeconds") * 1000;
        require(total >= ms(around[7][0] - around[0][1]) - 0.001 && total <= ms(around[7][1] - around[0][0]) + 0.001, "frameSeconds includes a partial frame: " + total);
        // 每一筆對回自己量的區間：起點與長度都要落在前後兩次取時鐘之間
        List<Integer> kept = new ArrayList<>();
        for (JSONObject stall : stalls) {
            for (int i = 0; i < 7; i++) {
                double at = stall.getDouble("atSeconds") * 1e9 + startNs;
                if (at < around[i][0] - 1000 || at > around[i][1] + 1000) continue;
                require(stall.getDouble("ms") >= ms(around[i + 1][0] - around[i][1]) - 0.001
                        && stall.getDouble("ms") <= ms(around[i + 1][1] - around[i][0]) + 0.001, "wrong length for interval " + i + ": " + stall);
                kept.add(i);
            }
        }
        require(kept.size() == 5 && Set.copyOf(kept).size() == 5, "stalls do not map to five measured intervals: " + kept + " " + stalls);
        for (int i = 0; i < 7; i++) {
            require(kept.contains(i) || ms(around[i + 1][0] - around[i][1]) <= stalls.getLast().getDouble("ms"), "a longer frame was left out: " + i);
        }
        require(!done.light.containsKey("frames") && !done.light.containsKey("stalls"), "snapshot(1) carried the frame summary");
    }

    /**
     * 父子、遞迴、具名、略過的分析器、同檔同名不同 prototype、同幀多次都放進同一幀，再加三幀別的工作：
     * 各幀的來源不混在一起，累計最多與單次最久是不同來源，列序號對得上 summary.csv。
     * 誰先誰後看 atSeconds、該跑多久看前一段實際量到的時間：機器忙的時候名次才不會跟著變。
     */
    private static void oneFrameAccountsForItsOwnLua() throws Exception {
        LuaContext lua = context();
        lua.env.rawset("spin", (JavaFunction) (frame, count) -> { spin((Double) frame.get(0)); return 0; });
        LuaClosure child = lua.compile(LUA + "child.lua", "spin(1)");
        LuaClosure twinA = lua.compile(LUA + "twin.lua", "spin(twinMs)"), twinB = lua.compile(LUA + "twin.lua", "spin(twinMs)");
        LuaClosure many = lua.compile(LUA + "many.lua", "spin(0.5)"), once = lua.compile(LUA + "once.lua", "spin(30)");
        LuaClosure hidden = lua.compile("/mods/MinidoracatDevProfiler/42/media/lua/client/panel.lua", "callChild(); spin(2)");
        LuaClosure other = lua.compile(LUA + "other.lua", "spin(8)");
        lua.env.rawset("callChild", (JavaFunction) (frame, count) -> { lua.caller.pcallvoid(lua.thread, child, new Object[0]); return 0; });
        LuaClosure parent = lua.compile(LUA + "parent.lua", "callChild(); spin(1)");
        LuaClosure heavy = lua.compile(LUA + "heavy.lua", "spin(25)"), wrapper = lua.compile(LUA + "wrapper.lua", "callHeavy(); spin(1)");
        lua.env.rawset("callHeavy", (JavaFunction) (frame, count) -> { lua.caller.pcallvoid(lua.thread, heavy, new Object[0]); return 0; });
        int[] depth = {0};
        LuaClosure recursive = lua.compile(LUA + "recursive.lua", "again(); spin(0.5)");
        lua.env.rawset("again", (JavaFunction) (frame, count) -> {
            if (++depth[0] < 3) lua.caller.pcallvoid(lua.thread, recursive, new Object[0]);
            depth[0]--;
            return 0;
        });
        start(30, "");
        tick();
        lua.call(parent);
        lua.call(recursive);
        lua.call(hidden);
        lua.env.rawset("twinMs", 1d);
        lua.call(twinA);
        lua.env.rawset("twinMs", 3d);
        lua.call(twinB);
        long token = MdcProfiler.beginNamed("Probe:map");
        spin(1);
        MdcProfiler.endNamed(token);
        long before = System.nanoTime();
        lua.call(once);
        double outside = ms(System.nanoTime() - before);
        int times = (int) (outside * 3); // 每次至少 0.5 ms：累計一定超過 once 那一次
        for (int i = 0; i < times; i++) lua.call(many);
        tick();
        lua.call(other);
        tick();
        lua.call(wrapper);
        tick();
        lua.call(recursive);
        tick();
        Finished done = finished();
        List<JSONObject> stalls = byTime(stalls(done, 4));
        JSONObject busy = stalls.getFirst(), quiet = stalls.get(1), nested = stalls.get(2), again = stalls.get(3);
        // 四幀都在榜上：各幀的 Lua 加起來就是整輪全部來源的自身時間，沒有漏算也沒有重複
        double all = 0, busyLua = 0;
        for (String[] row : done.csv) {
            all += Double.parseDouble(row[6]);
            if (!List.of("other.lua", "heavy.lua", "wrapper.lua").contains(row[1].substring(row[1].lastIndexOf('/') + 1))) busyLua += Double.parseDouble(row[6]);
        }
        require(Math.abs(all - stalls.stream().mapToDouble(stall -> stall.getDouble("luaMs")).sum()) <= rounding(done.csv.size() + 4), "the frames do not add up to the recorded sources: " + all + " vs " + stalls);
        require(Math.abs(busyLua - again.getDouble("luaMs") - busy.getDouble("luaMs")) <= rounding(done.csv.size() + 2), "luaMs is not the sum of the recorded sources: " + busyLua + " vs " + busy);
        // 遞迴的來源前後兩幀都有：第二次只算自己那一幀的三次
        require(done.csv.get(again.getInt("sourceRow") - 1)[1].endsWith("recursive.lua") && again.getLong("calls") == 3
                && again.getDouble("selfMs") == again.getDouble("luaMs"), "a source kept its total from an earlier frame: " + again);
        // 自身最多是子呼叫，單次最久是包住它的那個（含子呼叫）
        require(done.csv.get(nested.getInt("sourceRow") - 1)[1].endsWith("heavy.lua") && done.csv.get(nested.getInt("maxRow") - 1)[1].endsWith("wrapper.lua")
                && nested.getDouble("maxMs") > nested.getDouble("selfMs"), "the longest call lost its nested time: " + nested);
        require(done.csv.stream().noneMatch(row -> row[1].endsWith("panel.lua")) && done.csv.stream().filter(row -> row[1].endsWith("twin.lua")).count() == 2,
                "the fixture did not produce the expected rows");
        String[] most = done.csv.get(busy.getInt("sourceRow") - 1), longest = done.csv.get(busy.getInt("maxRow") - 1);
        require(most[1].endsWith("many.lua") && busy.getLong("calls") == times && Double.parseDouble(most[6]) == busy.getDouble("selfMs"),
                "the largest accumulated source is wrong: " + String.join(",", most) + " / " + busy);
        require(longest[1].endsWith("once.lua") && Double.parseDouble(longest[7]) == busy.getDouble("maxMs"),
                "the longest single call is wrong: " + String.join(",", longest) + " / " + busy);
        // 記的時候用自己的單位，寫出來要是毫秒：裡面至少空轉了 30 毫秒，外面另外量的一定比較長
        require(busy.getDouble("maxMs") >= 29.99 && busy.getDouble("maxMs") <= outside * 1.0001 + 0.001, "a call of at least 30 ms, " + outside + " ms seen from outside, was recorded as " + busy.getDouble("maxMs"));
        String[] only = done.csv.get(quiet.getInt("sourceRow") - 1);
        require(only[1].endsWith("other.lua") && quiet.getInt("maxRow") == quiet.getInt("sourceRow") && quiet.getLong("calls") == 1
                && quiet.getDouble("luaMs") == Double.parseDouble(only[6]), "the next frame inherited the previous one's Lua: " + quiet);

        // 同檔、同行、同名的兩個 prototype：列序號要指到這一幀真的在跑的那一個
        start(30, "");
        tick();
        lua.env.rawset("twinMs", 2d);
        before = System.nanoTime();
        lua.call(twinB);
        lua.env.rawset("twinMs", ms(System.nanoTime() - before) + 1);
        tick();
        lua.call(twinA);
        done = finished();
        JSONObject twins = stalls(done, 1).getFirst();
        require(done.csv.size() == 2 && done.csv.get(0)[1].equals(done.csv.get(1)[1]) && twins.getInt("sourceRow") == 2
                && Double.parseDouble(done.csv.get(1)[6]) == twins.getDouble("selfMs"), "a same-named source was picked: " + twins);
    }

    /** 整輪排在第 111 列的來源也可以是某一幀自身最多的。 */
    private static void sourceRowsReachPastTheFirstHundred() throws Exception {
        LuaContext lua = context();
        lua.env.rawset("spin", (JavaFunction) (frame, count) -> { spin((Double) frame.get(0)); return 0; });
        LuaClosure[] sources = new LuaClosure[110];
        for (int i = 0; i < sources.length; i++) sources[i] = lua.compile(LUA + "many" + i + ".lua", "spin(longer)");
        LuaClosure last = lua.compile(LUA + "last.lua", "return 1");
        lua.call(last);
        start(30, "");
        tick();
        long before = System.nanoTime();
        lua.call(last);
        lua.env.rawset("longer", ms(System.nanoTime() - before) + 0.1); // 其他每個都跑得比它久，它一定排最後
        tick();
        for (LuaClosure source : sources) lua.call(source);
        tick();
        Finished done = finished();
        JSONObject quiet = byTime(stalls(done, 2)).getFirst();
        require(quiet.getInt("sourceRow") == 111 && done.csv.get(110)[1].endsWith("last.lua") && quiet.getInt("maxRow") == 111,
                "the row index stopped at the snapshot's hundred rows: " + quiet);
    }

    /** 具名區段開著跨過幀界（包括第一個幀界之前就開的）：幀長照給，不歸屬；整輪 Lua 統計與完整與否不受影響。 */
    private static void crossingEntryDropsAttribution() throws Exception {
        LuaContext lua = context();
        LuaClosure work = lua.compile(LUA + "work.lua", "return 1");
        for (boolean first : new boolean[]{true, false}) {
            start(30, "");
            if (!first) { tick(); spin(2); }
            long token = MdcProfiler.beginNamed("Probe:open");
            tick();
            MdcProfiler.endNamed(token);
            lua.call(work);
            spin(2);
            tick();
            Finished done = finished();
            requireTimesOnly(done, first ? 1 : 2);
            require(done.meta.getBoolean("complete") && done.meta.getLong("dropped") == 0 && done.csv.size() == 2, "an open region spoiled the capture: " + done.meta);
        }
        // 上一輪的失效不留到下一輪
        start(30, "");
        tick(); lua.call(work); spin(2); tick();
        require(stalls(finished(), 1).getFirst().has("sourceRow"), "the next capture inherited the lost attribution");
    }

    private static void filteredAndIncompleteCapturesKeepOnlyTimes() throws Exception {
        LuaContext lua = context();
        LuaClosure work = lua.compile(LUA + "work.lua", "return 1");
        start(30, "Probe");
        tick(); lua.call(work); spin(2); tick();
        requireTimesOnly(finished(), 1);

        // 真的超過來源上限
        start(300, "");
        tick();
        for (int i = 0; i <= MdcProfiler.MAX_SOURCES; i++) lua.call(lua.compile(LUA + "file" + i + ".lua", "return 1"));
        tick();
        Finished over = finished();
        require(over.meta.getLong("dropped") == 1 && over.meta.getInt("rowsWritten") == MdcProfiler.MAX_SOURCES, "the source limit fixture is wrong: " + over.meta);
        requireTimesOnly(over, 1);
    }

    /** 載入執行緒開錄照樣認遊戲主執行緒；背景執行緒跑同一個來源時，不進這一幀的 Lua。 */
    private static void otherThreadsStayOut() throws Exception {
        LuaContext lua = context();
        LuaClosure shared = lua.compile(LUA + "shared.lua", "return 1");
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread loading = new Thread(() -> { try { start(30, ""); } catch (Throwable t) { failure.set(t); } }, "loading");
        loading.start(); loading.join();
        Runnable calls = () -> {
            try {
                LuaContext own = new LuaContext();
                own.env.rawset("spin", (JavaFunction) (frame, count) -> { spin(1); return 0; });
                own.call(new LuaClosure(shared.prototype, own.env));
                own.call(own.compile(LUA + "background.lua", "spin()"));
            } catch (Throwable t) { failure.set(t); }
        };
        tick();
        Thread background = new Thread(calls, "background");
        background.start(); background.join();
        spin(5);
        tick();
        lua.call(shared);
        tick0();
        if (failure.get() != null) throw new AssertionError(failure.get());
        Finished done = finished();
        List<JSONObject> stalls = byTime(stalls(done, 2));
        require(stalls.getFirst().getDouble("luaMs") == 0 && !stalls.getFirst().has("sourceRow") && !stalls.getFirst().has("maxRow"),
                "a background thread's Lua entered the frame: " + stalls.getFirst());
        require(stalls.getLast().getLong("calls") == 1 && done.csv.get(stalls.getLast().getInt("sourceRow") - 1)[1].endsWith("shared.lua")
                && done.meta.getInt("threads") == 2, "the game thread's own call was not counted once: " + stalls.getLast());
    }

    private static void wrongThreadDropsTheSummary() throws Exception {
        context();
        Thread game = Thread.currentThread();
        // 別的執行緒打到掛點
        start(30, "");
        tick(); tick0();
        Thread stranger = new Thread(MdcProfilerFrameTest::tick);
        stranger.start(); stranger.join();
        tick();
        requireNoFrameData(finished());
        // 錄製中途遊戲主執行緒換了人：不接成同一條時間線
        start(30, "");
        tick(); tick0();
        try {
            Thread next = new Thread(() -> { tick(); tick0(); });
            GameWindow.gameThread = next;
            next.start(); next.join();
        } finally { GameWindow.gameThread = game; }
        requireNoFrameData(finished());
        // 下一輪恢復正常；零個與一個幀界都是「有觀測、沒有完整的一幀」
        start(30, "");
        stalls(finished(), 0);
        start(30, "");
        tick();
        stalls(finished(), 0);
    }

    /** 期限到的那一幀還沒走完：不算完整的一幀，期限後的幀界也不補進來。 */
    private static void deadlineCutsTheLastFrame() throws Exception {
        context();
        start(1, "");
        tick(); tick0();
        await(() -> !MdcProfiler.isRecording(), "deadline");
        tick();
        await(() -> !"saving".equals(snapshot().get("state")), "deadline writer completion");
        List<JSONObject> stalls = stalls(read(), 1);
        require(stalls.getFirst().getDouble("ms") < 900, "the frame cut by the deadline was reported: " + stalls);
        // 期限已過、計時器還沒來得及結案時打到的幀界也不收
        start(1, "");
        ((java.util.concurrent.Future<?>) field(capture().getClass(), "expiry").get(capture())).cancel(false);
        tick(); tick0();
        spin(1000);
        require(MdcProfiler.isRecording(), "the fixture lost the capture before its late frame");
        tick();
        stalls = stalls(finished(), 1);
        require(stalls.getFirst().getDouble("ms") < 900, "a frame that ended after the deadline was reported: " + stalls);
    }

    /** 上一輪的 callback 到下一輪才返回：不進下一輪的幀，也不算下一輪有框跨幀。 */
    private static void oldCaptureCannotTouchTheNext() throws Exception {
        LuaContext lua = context();
        LuaClosure inner = lua.compile(LUA + "inner.lua", "return 1");
        lua.env.rawset("nextCapture", (JavaFunction) (frame, count) -> {
            try {
                stop();
                start(30, "");
            } catch (Exception e) { throw new AssertionError(e); }
            tick(); lua.call(inner); spin(2); tick();
            return 0;
        });
        start(30, "");
        tick();
        lua.call(lua.compile(LUA + "outer.lua", "nextCapture()"));
        tick0();
        Finished done = finished();
        require(done.csv.size() == 1 && done.csv.getFirst()[1].endsWith("inner.lua"), "the old callback entered the next capture");
        List<JSONObject> stalls = stalls(done, 2);
        require(stalls.stream().mapToDouble(stall -> stall.getDouble("luaMs")).sum() == Double.parseDouble(done.csv.getFirst()[6]),
                "the old callback changed the next capture's frames: " + stalls);

        // Lua 重設照舊算失敗；下一輪不繼承任何幀
        start(30, "");
        tick(); tick0();
        MdcProfiler.onLuaReset();
        await(() -> !"saving".equals(snapshot().get("state")), "reset writer completion");
        require("error".equals(snapshot().get("state")) && stalls(read(), 1).size() == 1, "a Lua reset lost the finished frame");
        start(30, "");
        stalls(finished(), 0);
    }

    private static void exportFailuresKeepTheSummary() throws Exception {
        LuaContext lua = context();
        LuaClosure work = lua.compile(LUA + "work.lua", "return 1");
        // 引擎摘要寫不出去：錄製照樣完整，幀摘要還在
        start(30, "");
        tick(); lua.call(work); spin(2); tick();
        Files.createDirectories(output().resolve("engine.csv").resolve("occupied"));
        Finished engine = finished();
        require("error".equals(engine.meta.getString("engineStatus")) && engine.meta.getBoolean("complete")
                && "write".equals(engine.meta.getString("engineError"))
                && stalls(engine, 1).getFirst().getInt("sourceRow") == 1, "an engine failure lost the frame summary: " + engine.meta);
        // 錄製檔讀回時解析失敗：同樣只少引擎摘要
        start(30, "");
        tick(); lua.call(work); spin(2); tick();
        new BrokenSample().commit();
        engine = finished();
        require("parse".equals(engine.meta.getString("engineError")) && engine.meta.getBoolean("complete")
                && stalls(engine, 1).getFirst().getInt("sourceRow") == 1, "an unreadable recording lost the frame summary: " + engine.meta);
        // summary.csv 寫不出去：照舊是失敗，不留 metadata
        start(30, "");
        tick(); lua.call(work); spin(2); tick();
        Path directory = output();
        Files.createDirectory(directory.resolve("summary.csv"));
        stop();
        require("error".equals(snapshot().get("state")) && !Files.exists(directory.resolve("metadata.json")), "a failed export claimed success");
    }

    /** 和引擎抽樣同名、卻沒有 sampledThread 欄位的事件：讀回這份錄製時真的會解析失敗。 */
    @jdk.jfr.Name("jdk.ExecutionSample")
    private static final class BrokenSample extends jdk.jfr.Event {}

    private record Finished(Map<String, Object> full, Map<String, Object> light, JSONObject meta, List<String[]> csv) {}

    private static Finished finished() throws Exception {
        stop();
        return read();
    }

    private static Finished read() throws Exception {
        Path directory = output();
        List<String[]> csv = new ArrayList<>();
        // 這支測試的檔名與名稱都不含逗號與引號，直接切就好
        for (String line : Files.readAllLines(directory.resolve("summary.csv"))) csv.add(line.replace("\"", "").split(","));
        csv.removeFirst();
        return new Finished(snapshot(), MdcProfiler.snapshot(1), metadata(directory), csv);
    }

    /** 共同契約：snapshot 與 metadata 逐欄相同、排序、長度、總和與列序號範圍；回傳 metadata 那份。 */
    private static List<JSONObject> stalls(Finished done, long frames) {
        List<?> shown = (List<?>) done.full.get("stalls");
        var saved = done.meta.optJSONArray("stalls");
        require(shown != null && saved != null && done.meta.getLong("frames") == frames && ((Number) done.full.get("frames")).longValue() == frames
                && done.meta.getDouble("frameSeconds") == ((Number) done.full.get("frameSeconds")).doubleValue()
                && saved.length() == Math.min(frames, 5) && shown.size() == saved.length(), "wrong frame summary: " + done.meta);
        KahluaTable lua = toLua(done.full);
        require(number(lua, "frames") == frames && ((KahluaTable) lua.rawget("stalls")).len() == shown.size(), "the Lua bridge changed the frame summary");
        try {
            shown.clear();
            if (!saved.isEmpty()) throw new AssertionError("a caller can change the finished summary");
        } catch (UnsupportedOperationException expected) { /* 結案後每次交出的是同一份 */ }
        List<JSONObject> result = new ArrayList<>();
        double previous = Double.MAX_VALUE, sum = 0;
        for (int i = 0; i < shown.size(); i++) {
            JSONObject stall = saved.getJSONObject(i);
            Map<?, ?> live = (Map<?, ?>) shown.get(i);
            require(stall.keySet().equals(live.keySet()), "snapshot and metadata have different fields: " + live + " / " + stall);
            KahluaTable row = (KahluaTable) ((KahluaTable) lua.rawget("stalls")).rawget(i + 1);
            for (String key : stall.keySet()) {
                require(stall.getDouble(key) == ((Number) live.get(key)).doubleValue() && stall.getDouble(key) == number(row, key), key + " differs: " + live + " / " + stall);
            }
            double ms = stall.getDouble("ms");
            require(ms > 0 && ms <= previous && stall.getDouble("atSeconds") >= 0
                    && stall.getDouble("atSeconds") + ms / 1000 <= done.meta.getDouble("durationSeconds") + 1e-9, "illegal interval: " + stall);
            if (stall.has("luaMs")) require(stall.getDouble("luaMs") <= ms + 1e-6, "more Lua than frame: " + stall);
            for (String key : List.of("selfMs", "calls", "maxRow", "maxMs")) require(stall.has("sourceRow") == stall.has(key), "half a source: " + stall);
            if (stall.has("sourceRow")) {
                String[] most = done.csv.get(stall.getInt("sourceRow") - 1), longest = done.csv.get(stall.getInt("maxRow") - 1);
                require(stall.getDouble("selfMs") <= stall.getDouble("luaMs") + 1e-6 && stall.getDouble("selfMs") <= Double.parseDouble(most[6]) + 1e-6
                        && stall.getLong("calls") <= Long.parseLong(most[4]) && stall.getDouble("maxMs") <= Double.parseDouble(longest[7]) + 1e-6
                        && stall.getDouble("maxMs") <= ms + 1e-6, "a frame claims more than its source's row: " + stall);
            }
            previous = ms;
            sum += ms;
            result.add(stall);
        }
        double total = done.meta.getDouble("frameSeconds") * 1000;
        require(sum <= total + 1e-6 && (frames > 5 || sum >= total - 1e-6), "the longest frames do not add up to the total: " + done.meta);
        return result;
    }

    /** MdcLuaBridge 把 snapshot 轉成 Lua 表的那一步；公開入口要先過整包安裝檢查，這裡直接呼叫轉換。 */
    private static KahluaTable toLua(Map<String, Object> snapshot) {
        try {
            var table = MdcLuaBridge.class.getDeclaredMethod("table", Map.class);
            table.setAccessible(true);
            return (KahluaTable) table.invoke(null, snapshot);
        } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
    }

    private static List<JSONObject> byTime(List<JSONObject> stalls) {
        return stalls.stream().sorted(java.util.Comparator.comparingDouble(stall -> stall.getDouble("atSeconds"))).toList();
    }

    private static double number(KahluaTable table, String key) { return (Double) table.rawget(key); }

    private static void requireTimesOnly(Finished done, long frames) {
        for (JSONObject stall : stalls(done, frames)) require(stall.keySet().equals(TIMES_ONLY), "an untrusted attribution was reported: " + stall);
    }

    private static void requireNoFrameData(Finished done) {
        for (String key : List.of("frames", "frameSeconds", "stalls")) {
            require(!done.full.containsKey(key) && !done.meta.has(key), "unmeasured frames were reported: " + done.meta);
        }
        require(done.meta.getBoolean("complete"), "the capture itself failed: " + done.meta);
    }

    private static void realFrame() throws Exception {
        var step = GameWindow.class.getDeclaredMethod("frameStep");
        step.setAccessible(true);
        Object fps = field(GameWindow.class, "s_fpsTracking").get(null);
        var index = field(FPSTracking.class, "last10index");
        int before = index.getInt(fps);
        try { step.invoke(null); } catch (InvocationTargetException e) { /* 測試環境沒有畫面與世界；幀界在 logic 之前 */ }
        require(index.getInt(fps) == (before + 1) % 10, "GameWindow.frameStep failed before it reached FPSTracking.frameStep");
    }

    private static Object capture() throws Exception { return field(MdcProfiler.class, "last").get(null); }

    private static void tick() { MdcProfilerHooks.frameStep(FPS); }

    /** 再走一幀：兩個幀界之間至少隔 1 ms，時鐘解析度再粗也不會是同一刻。 */
    private static void tick0() { spin(1); tick(); }

    private static void spin(double millis) {
        long end = System.nanoTime() + (long) (millis * 1_000_000);
        while (System.nanoTime() < end) Thread.onSpinWait();
    }

    private static double ms(long nanos) { return nanos / 1_000_000d; }
}
