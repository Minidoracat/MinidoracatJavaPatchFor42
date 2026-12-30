package zombie.mdc;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import se.krka.kahlua.j2se.J2SEPlatform;
import se.krka.kahlua.vm.JavaFunction;
import se.krka.kahlua.vm.KahluaTable;
import se.krka.kahlua.vm.KahluaThread;
import se.krka.kahlua.vm.LuaClosure;
import zombie.Lua.LuaEventManager;
import zombie.Lua.LuaManager;
import static zombie.mdc.ProfilerTestSupport.*;

public final class MdcProfilerBehaviorTest {
    public static void main(String[] args) throws Exception {
        Path cache = cache();
        try {
            if (!warmClock()) return; // 沒暖的那條路由收尾競賽那支（MdcProfilerRaceTest）走
            idleStopAnswersCompletely();
            passthroughAndSingleBoundary();
            failedCallbackKeepsItsOwnFailure();
            errorsBelongToTheInnermostCall();
            delegateFailurePassesThroughUnchanged();
            nestedAndRecursiveAccounting();
            identitiesAndFilterQuota();
            sourceLimitAndSingleRowSnapshot();
            addCallbacksShowTheirEvents();
            threadsAndNamedTokens();
            deadlineWithoutPolling();
            stopDuringCallbackIsIncomplete();
            stopFromItsOwnCallbackIsComplete();
            deadlineDuringGameThreadCallbackIsComplete();
            deadlineSeenInsideGameThreadCallbackIsComplete();
            overdueEntriesLeaveNoTrace();
            oldCaptureCannotConsumeNewSamples();
            unpairedRegionIsAlwaysReported();
            failedStartLeavesNoFolder(cache);
            require(!Boolean.TRUE.equals(MdcProfiler.start(Double.NaN, "").get("ok")), "NaN duration accepted");
            require(!Boolean.TRUE.equals(MdcProfiler.start(301, "").get("ok")), "unbounded duration accepted");
            System.out.println("PASS profiler behavior: real Kahlua return/failure/nesting, errors counted once on the innermost call, identity/filter quotas, source limit and single-row snapshot, event names for Add callbacks, thread/token ownership, autonomous deadline, game-thread deadline excuse, overdue entries, incomplete and next-capture isolation, unpaired regions reported by the capture they belong to");
        } finally { clean(cache); }
    }

    /** 資料夾建好之後才失敗（期限排不進 worker）：回 start-failed，captures/ 不多出空資料夾。 */
    private static void failedStartLeavesNoFolder(Path cache) throws Exception {
        Path captures = cache.resolve("Lua").resolve("MinidoracatDevProfiler").resolve("captures");
        long before;
        try (var listing = Files.list(captures)) { before = listing.count(); }
        java.lang.reflect.Field field = MdcProfiler.class.getDeclaredField("worker");
        field.setAccessible(true);
        Object worker = field.get(null);
        var refusing = new java.util.concurrent.ScheduledThreadPoolExecutor(1);
        refusing.shutdown();
        field.set(null, refusing);
        try {
            Map<String, Object> reply = MdcProfiler.start(30, "");
            require("start-failed".equals(reply.get("code")) && !MdcProfiler.isRecording(), "refused deadline did not fail the start: " + reply);
        } finally { field.set(null, worker); }
        long after;
        try (var listing = Files.list(captures)) { after = listing.count(); }
        require(after == before, "failed start left " + (after - before) + " folder(s) in captures/");
    }

    /** 沒有任何 capture 時，Lua 端仍須拿到完整欄位，不能是 nil。 */
    private static void idleStopAnswersCompletely() {
        Map<String, Object> idle = MdcProfiler.stop();
        require(Boolean.TRUE.equals(idle.get("ok")) && "already-stopped".equals(idle.get("code"))
                && "idle".equals(idle.get("state")) && "".equals(idle.get("outputDir"))
                && "".equals(idle.get("error")), "idle stop answered with missing fields: " + idle);
    }

    /** Lua 失敗的回傳形狀必須與未錄製時逐位相同，且不得讓 capture 變成不完整。 */
    private static void failedCallbackKeepsItsOwnFailure() throws Exception {
        LuaContext lua = context();
        LuaClosure boom = lua.compile("/mods/Probe/42/media/lua/client/boom.lua", "error('boom')");
        Object[] before = lua.call(boom);
        require(before.length == 4 && Boolean.FALSE.equals(before[0]) && before[3] instanceof Throwable,
                "vanilla failure boundary unexpected: " + before.length);
        start(30, "Probe");
        Object[] after = lua.call(boom);
        require(after.length == before.length && Boolean.FALSE.equals(after[0])
                && String.valueOf(before[1]).equals(String.valueOf(after[1]))
                && after[3] instanceof Throwable, "recording changed the Lua failure result");
        require(MdcProfilerHooks.pcallBoolean(lua.thread, boom, new Object[0]) == null, "failed callback stopped returning null");
        require(number(row("boom.lua"), "calls") == 2 && number(row("boom.lua"), "thrown") == 2, "failed callbacks were not measured: " + row("boom.lua"));
        stop();
        require("complete".equals(snapshot().get("state")), "a failing Lua callback poisoned the capture");
    }

    /** 錯誤只記在出錯的那次呼叫上：一次呼叫最多 1，包在外層的不算；MOD 自己用 pcall 接住的也算，被過濾掉的子入口出錯不能算到外層。 */
    private static void errorsBelongToTheInnermostCall() throws Exception {
        LuaContext lua = context();
        LuaClosure broken = lua.compile("/mods/Probe/42/media/lua/client/broken.lua", "error('inner')");
        lua.env.rawset("callBroken", (JavaFunction) (frame, count) -> {
            lua.caller.pcallvoid(lua.thread, broken, new Object[0]);
            return 0;
        });
        LuaClosure wrapper = lua.compile("/mods/Probe/42/media/lua/client/wrapper.lua", "callBroken(); return true");
        LuaClosure both = lua.compile("/mods/Probe/42/media/lua/client/both.lua", "callBroken(); error('outer')");
        LuaClosure caught = lua.compile("/mods/Probe/42/media/lua/client/caught.lua",
                "local failed = 0; for i = 1, 3 do if not pcall(function() error('caught') end) then failed = failed + 1 end end; return failed");
        LuaClosure clean = lua.compile("/mods/Probe/42/media/lua/client/clean.lua", "return true");
        start(30, "Probe");
        lua.call(clean); // 之前累積的錯誤不能算到新的呼叫
        lua.call(wrapper);
        lua.call(both);
        Object[] kept = lua.call(caught);
        require(Boolean.TRUE.equals(kept[0]) && ((Double) kept[1]) == 3d, "the callback did not catch its own three errors: " + java.util.Arrays.toString(kept));
        lua.call(clean);
        for (Object[] want : new Object[][]{{"broken.lua", 2, 2}, {"wrapper.lua", 1, 0}, {"both.lua", 1, 1}, {"caught.lua", 1, 1}, {"clean.lua", 2, 0}}) {
            Map<String, Object> row = row((String) want[0]);
            require(number(row, "calls") == (Integer) want[1] && number(row, "thrown") == (Integer) want[2],
                    want[0] + " should have " + want[2] + " failed of " + want[1] + " calls: " + row);
        }
        stop();

        start(30, "wrapper");
        lua.call(wrapper);
        require(rows().size() == 1 && number(row("wrapper.lua"), "thrown") == 0, "a filtered child's error was charged to its caller: " + rows());
        stop();

        // 引擎的錯誤計數是整個程式共用的：甲正常執行到一半，乙在別條執行緒出錯，不能算到甲頭上
        LuaClosure waiting = lua.compile("/mods/Probe/42/media/lua/client/waiting.lua", "block(); return true");
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        start(30, "Probe");
        Thread innocent = blockedCallback(waiting, entered, release, failure);
        try {
            require(entered.await(5, java.util.concurrent.TimeUnit.SECONDS), "the innocent callback did not start");
            lua.call(caught);
        } finally { release.countDown(); innocent.join(); }
        if (failure.get() != null) throw new AssertionError(failure.get());
        require(number(row("waiting.lua"), "calls") == 1 && number(row("waiting.lua"), "thrown") == 0, "another thread's error was charged to a clean call: " + row("waiting.lua"));
        stop();
    }

    /**
     * 委派拋出的 Java 例外必須原物件穿透，且該次呼叫要記成 thrown。
     * 真 Kahlua 會把 callback 內的錯誤轉成 false tuple，所以「同一 Throwable 穿透」只能用替身
     * 委派驗身分；後半段再用真 KahluaThread 走 pcall(Object,Object[]) 在保護區外讀 args.length
     * 的那條真實路徑，證明 callback 跑完才拋的例外同樣不被採樣層改寫。
     */
    private static void delegateFailurePassesThroughUnchanged() throws Exception {
        LuaContext lua = context();
        LuaClosure thrower = lua.compile("/mods/Probe/42/media/lua/client/thrower.lua", "return 1");
        LuaClosure nullArgs = lua.compile("/mods/Probe/42/media/lua/client/nullargs.lua", "calls = (calls or 0) + 1; return 1");
        IllegalStateException sentinel = new IllegalStateException("delegate failed");
        KahluaThread failing = new KahluaThread(System.out, J2SEPlatform.getInstance(), lua.env) {
            @Override public Object[] pcall(Object function, Object[] args) { throw sentinel; }
        };
        start(30, "Probe");
        Throwable seen = null;
        try {
            MdcProfilerHooks.pcall(failing, thrower, new Object[0]);
        } catch (Throwable t) { seen = t; }
        require(seen == sentinel, "hook did not pass the delegate's own exception object: " + seen);
        Map<String, Object> thrown = row("thrower.lua");
        require(number(thrown, "calls") == 1 && number(thrown, "thrown") == 1, "thrown callback was not accounted: " + thrown);

        NullPointerException vanilla = null;
        try {
            MdcProfilerHooks.pcall(lua.thread, nullArgs, null);
        } catch (NullPointerException e) { vanilla = e; }
        require(vanilla != null, "real Kahlua stopped throwing after the callback returned");
        require(((Double) lua.env.rawget("calls")) == 1d, "callback did not run exactly once before the delegate failed");
        require(number(row("nullargs.lua"), "thrown") == 1, "post-callback Java failure was not recorded as thrown");
        stop();
        require("complete".equals(snapshot().get("state")), "an exception-carrying callback poisoned the capture");
    }

    private static void passthroughAndSingleBoundary() throws Exception {
        LuaContext lua = context();
        LuaClosure callback = lua.compile("/mods/Probe/42/media/lua/client/returns.lua", "calls = (calls or 0) + 1; return 7, nil, 9");
        Object[] before = lua.call(callback);
        require(before.length == 4 && before[2] == null && ((Double) before[1]) == 7d, "vanilla return boundary unexpected");
        start(30, "Probe");
        Object[] after = lua.call(callback);
        require(after.length == 4 && after[2] == null && ((Double) after[3]) == 9d, "profiler changed multiple return values");
        lua.caller.protectedCallVoid(lua.thread, callback, new Object[0]);
        require(number(row("returns.lua"), "calls") == 2, "protectedCallVoid array wrapper was measured twice");
        require(((Double) lua.env.rawget("calls")) == 3d, "underlying callback ran more than once");
        LuaClosure nil = lua.compile("/mods/Probe/42/media/lua/client/nil.lua", "return nil");
        require(MdcProfilerHooks.pcallBoolean(lua.thread, nil, new Object[0]) == null, "nil Boolean changed");
        stop();
    }

    private static void nestedAndRecursiveAccounting() throws Exception {
        LuaContext lua = context();
        LuaClosure inner = lua.compile("/mods/Probe/42/media/lua/client/inner.lua", "local n=0; for i=1,100 do n=n+i end; return n");
        lua.env.rawset("invokeInner", (JavaFunction) (frame, count) -> {
            lua.caller.pcallvoid(lua.thread, inner, new Object[0]);
            return 0;
        });
        LuaClosure outer = lua.compile("/mods/Probe/42/media/lua/client/outer.lua", "invokeInner(); return true");
        start(30, "Probe");
        lua.call(outer);
        Map<String, Object> a = row("outer.lua"), b = row("inner.lua");
        require(number(a, "calls") == 1 && number(b, "calls") == 1, "nested call counts incorrect");
        require(Math.abs(decimal(a, "exclusiveMs") + decimal(b, "inclusiveMs") - decimal(a, "inclusiveMs")) <= rounding(3),
                "parent exclusive did not subtract child");
        stop();

        AtomicInteger depth = new AtomicInteger();
        LuaClosure recursive = lua.compile("/mods/Probe/42/media/lua/client/recursive.lua", "reenter(); return true");
        lua.env.rawset("reenter", (JavaFunction) (frame, count) -> {
            if (depth.incrementAndGet() < 3) lua.caller.pcallvoid(lua.thread, recursive, new Object[0]);
            depth.decrementAndGet();
            return 0;
        });
        start(30, "Probe");
        lua.call(recursive);
        Map<String, Object> recursiveRow = row("recursive.lua");
        require(number(recursiveRow, "calls") == 3, "real reentry count incorrect");
        require(Math.abs(decimal(recursiveRow, "exclusiveMs") - decimal(recursiveRow, "maxMs")) <= rounding(3),
                "recursive exclusive was double counted");
        stop();
    }

    private static void identitiesAndFilterQuota() throws Exception {
        LuaContext lua = context();
        LuaClosure first = lua.compile("/mods/Probe/42/media/lua/client/same.lua", "return 1");
        LuaClosure second = lua.compile("/mods/Probe/42/media/lua/client/same.lua", "return 1");
        start(30, "Probe");
        lua.call(first);
        lua.call(second);
        lua.call(new LuaClosure(first.prototype, lua.env));
        require(rows().size() == 2 && rows().stream().mapToLong(r -> number(r, "calls")).sum() == 3,
                "Prototype identity was merged or closure instances split incorrectly");
        stop();

        start(30, "TargetMod");
        for (int i = 0; i < MdcProfiler.MAX_SOURCES + 100; i++) {
            lua.call(lua.compile("/mods/Unrelated/42/media/lua/client/file" + i + ".lua", "return 1"));
        }
        LuaClosure target = lua.compile("/mods/TargetMod/42/media/lua/client/target.lua", "return 1");
        for (int i = 0; i < 1000; i++) lua.call(target);
        require(rows().size() == 1 && number(row("target.lua"), "calls") == 1000, "filtered sources starved target or short calls were dropped");
        require(((Number) snapshot().get("dropped")).longValue() == 0, "excluded sources consumed target quota");
        stop();

        start(30, "Target");
        for (int i = 0; i < 128; i++) {
            long token = MdcProfiler.beginNamed("Target:region" + i);
            require(token != 0, "matching named region was not recorded");
            MdcProfiler.endNamed(token);
        }
        require(MdcProfiler.beginNamed("Other:excluded") == 0, "excluded named region was recorded");
        require(((Number) snapshot().get("dropped")).longValue() == 0, "excluded named region counted as a lost sample after quota filled");
        stop();
    }

    /** 真的塞滿 MAX_SOURCES 個不同 prototype：第 2049 個（含具名區段）才算缺漏；snapshot(1) 的第一名與總數和完整排行一致。 */
    private static void sourceLimitAndSingleRowSnapshot() throws Exception {
        LuaContext lua = context();
        start(300, "Probe");
        require(MdcProfiler.snapshot(1).get("rowsTotal").equals(0) && ((List<?>) MdcProfiler.snapshot(1).get("rows")).isEmpty(),
                "an empty capture invented a row");
        LuaClosure early = lua.compile("/mods/Probe/42/media/lua/client/early.lua", "return 1");
        for (int i = 0; i < MdcProfiler.MAX_SOURCES - 1; i++) {
            lua.call(i == 0 ? early : lua.compile("/mods/Probe/42/media/lua/client/file" + i + ".lua", "return 1"));
        }
        long token = MdcProfiler.beginNamed("Probe:last-slot");
        // 還開著、沒有任何一次完成的來源不算列
        singleRowMatchesFullRanking(MdcProfiler.MAX_SOURCES - 1);
        MdcProfiler.endNamed(token);
        singleRowMatchesFullRanking(MdcProfiler.MAX_SOURCES);
        require(((Number) snapshot().get("dropped")).longValue() == 0, "a source within the limit was dropped");
        lua.call(lua.compile("/mods/Probe/42/media/lua/client/over.lua", "return 1"));
        require(MdcProfiler.beginNamed("Probe:over") == 0, "a named region was recorded past the source limit");
        lua.call(early);
        singleRowMatchesFullRanking(MdcProfiler.MAX_SOURCES);
        require(((Number) snapshot().get("dropped")).longValue() == 2, "the 2049th source was not reported as dropped");
        // 全部同分：和完整排行的穩定排序一樣，取先出現的
        Object capture = field(MdcProfiler.class, "active").get(null);
        List<?> sources = (List<?>) field(capture.getClass(), "sources").get(capture);
        for (Object source : sources) spent(source, 5);
        singleRowMatchesFullRanking(MdcProfiler.MAX_SOURCES);
        require(row("early.lua").equals(rows().getFirst()), "equal sources lost their order");
        for (long ticks = 1000; ticks < 1002; ticks++) { // 一格約半奈秒的時鐘上，其中一組換算後才同分
            spent(sources.getFirst(), ticks);
            spent(sources.getLast(), ticks + 1);
            singleRowMatchesFullRanking(MdcProfiler.MAX_SOURCES);
        }
        everyTickLengthGivesAGoodRow(sources.getFirst());
        Path directory = output();
        stop();
        singleRowMatchesFullRanking(MdcProfiler.MAX_SOURCES);
        var meta = metadata(directory);
        require(meta.getInt("rowsWritten") == MdcProfiler.MAX_SOURCES && meta.getInt("sourceLimit") == 2048
                && meta.getLong("dropped") == 2 && !meta.getBoolean("complete"), "a full capture was exported wrong: " + meta);
        List<String> lines = Files.readAllLines(directory.resolve("summary.csv"));
        require(lines.size() == MdcProfiler.MAX_SOURCES + 1, "summary.csv lost rows");
        List<Map<String, Object>> shown = rows(); // 介面拿檔案的前幾列和完成的快照核對，數字要一樣
        for (int i = 0; i < shown.size(); i++) {
            String[] cells = lines.get(i + 1).replace("\"", "").split(",");
            require(Double.parseDouble(cells[5]) == decimal(shown.get(i), "inclusiveMs") && Double.parseDouble(cells[6]) == decimal(shown.get(i), "exclusiveMs")
                    && Double.parseDouble(cells[7]) == decimal(shown.get(i), "maxMs"), "summary.csv and the snapshot differ: " + lines.get(i + 1) + " / " + shown.get(i));
        }
    }

    /** 不管一格幾奈秒，每一列都要過得了介面（View.lua 的 goodRow）和比較工具的檢查：最久 ≤ 總計 ≤ 次數 × 最久。每次一樣久時最緊。 */
    private static void everyTickLengthGivesAGoodRow(Object source) throws Exception {
        Object tally = field(source.getClass(), "first").get(source);
        var convert = Class.forName("zombie.mdc.MdcProfiler$Row").getDeclaredConstructor(source.getClass(), double.class);
        convert.setAccessible(true);
        for (double ns : new double[] { 0.2, 0.3125, 1 / 3d, 0.500001, 1, 100 }) for (long ticks = 1; ticks <= 2048; ticks++) for (long calls = 1; calls <= 3; calls++) {
            spent(source, calls * ticks);
            field(tally.getClass(), "calls").setLong(tally, calls);
            field(tally.getClass(), "max").setLong(tally, ticks);
            Object row = convert.newInstance(source, ns);
            long total = field(row.getClass(), "inclusiveNs").getLong(row), longest = field(row.getClass(), "maxNs").getLong(row);
            require(longest <= total && total <= calls * longest,
                    "readers would reject " + calls + " call(s) of " + ticks + " ticks at " + ns + " ns: total " + total + ", longest " + longest);
        }
    }

    private static void spent(Object source, long ticks) throws Exception {
        Object tally = field(source.getClass(), "first").get(source);
        field(tally.getClass(), "inclusive").setLong(tally, ticks);
    }

    private static void singleRowMatchesFullRanking(int total) {
        Map<String, Object> one = MdcProfiler.snapshot(1), full = snapshot();
        List<?> first = (List<?>) one.get("rows"), rows = (List<?>) full.get("rows");
        require(first.size() == 1 && first.getFirst().equals(rows.getFirst()) && one.get("rowsTotal").equals(total)
                && full.get("rowsTotal").equals(total) && one.get("sourceLimit").equals(2048),
                "snapshot(1) disagrees with the full ranking: " + first + " / " + rows.getFirst() + " total=" + one.get("rowsTotal"));
    }

    /** 用真編譯器與真事件表：Events.X.Add(function … end) 的列顯示事件名；同一函式註冊多個事件只多一個 +N；其他 Add 維持原名。 */
    private static void addCallbacksShowTheirEvents() throws Exception {
        LuaContext lua = context();
        lua.env.rawset("Events", LuaManager.platform.newTable());
        try {
            for (String name : List.of("MdcProbeTick", "MdcProbeDraw", "MdcProbeLate", "MdcProbeMany")) LuaEventManager.AddEvent(name);
            lua.call(lua.compile("/mods/Probe/42/media/lua/client/single.lua", "Events.MdcProbeTick.Add(function() return 1 end)"));
            // 同一個 prototype：Tick 註冊兩次、Draw 一次
            lua.call(lua.compile("/mods/Probe/42/media/lua/client/shared.lua",
                    "for _, e in ipairs({Events.MdcProbeTick, Events.MdcProbeTick, Events.MdcProbeDraw}) do e.Add(function() return 2 end) end"));
            lua.call(lua.compile("/mods/Probe/42/media/lua/client/named.lua", "local function onTick() return 3 end; Events.MdcProbeTick.Add(onTick)"));
            lua.call(lua.compile("/mods/Probe/42/media/lua/client/other.lua",
                    "local holder = { Add = function(f) kept = f end }; holder.Add(function() return 4 end)"));
            LuaClosure kept = (LuaClosure) lua.env.rawget("kept");
            require("Add".equals(kept.prototype.name), "the compiler stopped naming the callback Add: " + kept.prototype.name);
            LuaClosure late = lua.compile("/mods/Probe/42/media/lua/client/late.lua", "Events.MdcProbeLate.Add(function() return 5 end)");

            start(30, "");
            lua.call(late);
            for (String name : List.of("MdcProbeTick", "MdcProbeDraw", "MdcProbeLate")) LuaEventManager.triggerEvent(name);
            lua.call(kept);
            requireName("single.lua", "Events.MdcProbeTick");
            requireName("shared.lua", "Events.MdcProbeTick +1");
            require(number(row("shared.lua"), "calls") == 3, "a shared callback was split or merged wrong: " + row("shared.lua"));
            requireName("named.lua", "onTick");
            requireName("other.lua", "Add");
            require(rows().stream().anyMatch(row -> row.get("file").toString().endsWith("late.lua") && "Add".equals(row.get("name"))),
                    "a callback registered after the start should keep its own name: " + rows());
            Path directory = output();
            Object capture = field(MdcProfiler.class, "last").get(null);
            require(!((Map<?, ?>) field(capture.getClass(), "events").get(capture)).isEmpty(), "the event index was not built");
            stop();
            require(Files.readString(directory.resolve("summary.csv")).contains("\"Events.MdcProbeTick +1\""), "summary.csv and the snapshot name a source differently");

            // 重錄會重建索引；以任一個註冊的事件名都搜得到，原名 Add 也照舊
            start(30, "probedraw");
            for (String name : List.of("MdcProbeTick", "MdcProbeDraw", "MdcProbeLate")) LuaEventManager.triggerEvent(name);
            require(rows().size() == 1, "the event filter matched the wrong sources: " + rows());
            requireName("shared.lua", "Events.MdcProbeTick +1");
            stop();
            start(30, "Add");
            for (String name : List.of("MdcProbeTick", "MdcProbeDraw", "MdcProbeLate")) LuaEventManager.triggerEvent(name);
            require(rows().size() == 3, "the original name is no longer searchable: " + rows());
            requireName("late.lua", "Events.MdcProbeLate");
            MdcProfiler.onLuaReset();
            capture = field(MdcProfiler.class, "last").get(null);
            require(((Map<?, ?>) field(capture.getClass(), "events").get(capture)).isEmpty(), "the event index outlived the Lua reset");
            await(() -> !"saving".equals(snapshot().get("state")), "reset writer completion");

            // 事件名截到 120 字時剛好落在表情符號中間：不能留半個字元，不然 summary.csv 寫不成 UTF-8、整份錄製匯出失敗
            String longName = "M".repeat(112) + "\uD83D\uDE00";
            LuaEventManager.AddEvent(longName);
            lua.env.rawset("longEvent", ((KahluaTable) lua.env.rawget("Events")).rawget(longName));
            lua.call(lua.compile("/mods/Probe/42/media/lua/client/emoji.lua", "longEvent.Add(function() return 6 end)"));
            start(30, "emoji");
            LuaEventManager.triggerEvent(longName);
            requireName("emoji.lua", "Events." + "M".repeat(112));
            stop();
            require("complete".equals(snapshot().get("state")), "a cut surrogate pair broke the export: " + snapshot());

            // 索引滿了：多出來的維持 Add，來源名額與缺漏不受影響
            StringBuilder many = new StringBuilder();
            for (int i = 0; i <= MdcProfiler.MAX_EVENT_CALLBACKS; i++) many.append("Events.MdcProbeMany.Add(function() return ").append(i).append(" end)\n");
            LuaEventManager.ResetCallbacks();
            lua.call(lua.compile("/mods/Probe/42/media/lua/client/many.lua", many.toString()));
            var callbacks = LuaEventManager.AddEvent("MdcProbeMany").callbacks;
            require(callbacks.size() == MdcProfiler.MAX_EVENT_CALLBACKS + 1, "the overflow fixture did not register: " + callbacks.size());
            start(30, "Probe");
            lua.call(callbacks.get(MdcProfiler.MAX_EVENT_CALLBACKS - 1));
            lua.call(callbacks.getLast());
            require(rows().stream().map(row -> row.get("name")).collect(java.util.stream.Collectors.toSet()).equals(java.util.Set.of("Add", "Events.MdcProbeMany"))
                    && ((Number) snapshot().get("dropped")).longValue() == 0, "a full event index changed the samples: " + rows());
            stop();
        } finally { LuaEventManager.Reset(); }
    }

    private static void requireName(String file, String name) {
        require(name.equals(row(file).get("name")), file + " should be named " + name + ": " + row(file));
    }

    private static void threadsAndNamedTokens() throws Exception {
        LuaContext main = context();
        LuaClosure shared = main.compile("/mods/Probe/42/media/lua/client/thread.lua", "return 1");
        AtomicReference<Throwable> failure = new AtomicReference<>();
        start(30, "Probe");
        Runnable calls = () -> {
            try {
                LuaContext local = new LuaContext();
                LuaClosure function = new LuaClosure(shared.prototype, local.env);
                for (int i = 0; i < 50; i++) local.call(function);
            } catch (Throwable t) { failure.compareAndSet(null, t); }
        };
        Thread a = new Thread(calls), b = new Thread(calls);
        a.start(); b.start(); a.join(); b.join();
        if (failure.get() != null) throw new AssertionError(failure.get());
        require(number(row("thread.lua"), "calls") == 100 && rows().size() == 1, "cross-thread source accounting lost data");
        stop();

        // 超過舊版第32輪失效點，真的經過Lua bridge的double token轉換。
        MdcLuaBridge bridge = new MdcLuaBridge();
        long previous = 0;
        for (int i = 0; i < 36; i++) {
            start(10, "named");
            long token = MdcProfiler.beginNamed("named:sample");
            require(token > previous && (long) (double) token == token && token <= (1L << 53) - 1, "token cannot survive Lua number roundtrip");
            if (previous != 0) bridge.finish((double) previous);
            bridge.finish((double) token);
            require(rows().size() == 1 && number(rows().getFirst(), "calls") == 1, "stale or rounded token closed the wrong region");
            previous = token;
            stop();
        }

        start(30, "named");
        long ownerToken = MdcProfiler.beginNamed("named:owner");
        AtomicReference<Long> otherToken = new AtomicReference<>();
        Thread wrongOwner = new Thread(() -> {
            long own = MdcProfiler.beginNamed("named:other");
            otherToken.set(own);
            MdcProfiler.endNamed(ownerToken);
            MdcProfiler.endNamed(own);
        });
        wrongOwner.start(); wrongOwner.join();
        require(otherToken.get() != ownerToken, "two owners received the same token");
        MdcProfiler.endNamed(ownerToken);
        stop();
        require("error".equals(snapshot().get("state")), "foreign token was accepted");
    }

    private static void deadlineWithoutPolling() throws Exception {
        context();
        start(1, "Probe");
        Path directory = output();
        // 只看磁碟，不呼snapshot/isRecording/hook協助觸發期限。
        await(() -> Files.isRegularFile(directory.resolve("metadata.json")), "autonomous deadline export");
        await(() -> !"saving".equals(snapshot().get("state")), "deadline writer completion");
        require(!MdcProfiler.isRecording(), "deadline left recording active");
        var meta = metadata(directory);
        require("timeout".equals(meta.getString("stopReason")), "deadline did not finish independently");
        requireDeadlineOnTime(meta);
    }

    private static void stopDuringCallbackIsIncomplete() throws Exception {
        LuaContext main = context();
        LuaClosure template = main.compile("/mods/Probe/42/media/lua/client/blocked.lua", "block(); return true");
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        start(1, "Probe");
        Path directory = output();
        Thread blocked = blockedCallback(template, entered, release, failure);
        try {
            require(entered.await(5, java.util.concurrent.TimeUnit.SECONDS), "blocked callback did not start");
            await(() -> Files.isRegularFile(directory.resolve("metadata.json")), "deadline while callback blocked");
            await(() -> !"saving".equals(snapshot().get("state")), "blocked callback writer completion");
            var meta = metadata(directory);
            require(!meta.getBoolean("complete") && meta.getLong("dropped") > 0 && meta.getLong("unfinished") > 0,
                    "in-flight callback was silently exported as complete");
            requireDeadlineOnTime(meta);
        } finally { release.countDown(); blocked.join(); }
        if (failure.get() != null) throw new AssertionError(failure.get());
    }

    private static Thread blockedCallback(LuaClosure template, CountDownLatch entered, CountDownLatch release,
                                          AtomicReference<Throwable> failure) {
        Thread blocked = new Thread(() -> {
            try {
                LuaContext local = new LuaContext();
                local.env.rawset("block", (JavaFunction) (frame, count) -> {
                    entered.countDown();
                    try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    return 0;
                });
                local.call(new LuaClosure(template.prototype, local.env));
            } catch (Throwable t) { failure.set(t); }
        });
        blocked.start();
        return blocked;
    }

    /** 手動停止一定是從某個 Lua callback 裡呼叫的：包住這次 stop 的入口不算缺口；別條執行緒上還沒返回的照算。 */
    private static void stopFromItsOwnCallbackIsComplete() throws Exception {
        LuaContext lua = context();
        lua.env.rawset("stopNow", (JavaFunction) (frame, count) -> { MdcProfiler.stop(); return 0; });
        LuaClosure finished = lua.compile("/mods/Probe/42/media/lua/client/finished.lua", "return 1");
        LuaClosure stopper = lua.compile("/mods/Probe/42/media/lua/client/stopper.lua", "stopNow(); return true");
        start(30, "Probe");
        Path alone = output();
        lua.call(finished);
        lua.call(stopper);
        await(() -> !"saving".equals(snapshot().get("state")), "stop-from-callback writer completion");
        var meta = metadata(alone);
        require("stop".equals(meta.getString("stopReason")) && meta.getBoolean("complete")
                && meta.getLong("dropped") == 0 && meta.getLong("unfinished") == 0,
                "stopping from inside a callback marked the capture incomplete: " + meta);
        require(rows().size() == 1 && number(row("finished.lua"), "calls") == 1,
                "the call cut short by stop was exported as a finished call: " + rows());

        LuaClosure template = lua.compile("/mods/Probe/42/media/lua/client/blocked.lua", "block(); return true");
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        start(30, "Probe");
        Path shared = output();
        Thread blocked = blockedCallback(template, entered, release, failure);
        try {
            require(entered.await(5, java.util.concurrent.TimeUnit.SECONDS), "blocked callback did not start");
            lua.call(stopper);
            await(() -> !"saving".equals(snapshot().get("state")), "stop with another thread in flight");
            var other = metadata(shared);
            require(!other.getBoolean("complete") && other.getLong("unfinished") == 1 && other.getLong("dropped") == 1,
                    "stop excused a callback still running on another thread: " + other);
        } finally { release.countDown(); blocked.join(); }
        if (failure.get() != null) throw new AssertionError(failure.get());
    }

    /**
     * 期限任務（另一條執行緒）收尾時，開錄的遊戲執行緒正在 callback 裡（含裡面開著的具名區段）：
     * 那是被錄製邊界截斷，不算缺口、也不進統計；別條執行緒上還沒返回的照算。
     */
    private static void deadlineDuringGameThreadCallbackIsComplete() throws Exception {
        LuaContext lua = context();
        // 遊戲執行緒停在 callback 裡直到 capture 收尾：這段期間不會再進任何入口，只有期限任務能收尾
        lua.env.rawset("holdPastDeadline", (JavaFunction) (frame, count) -> {
            long token = MdcProfiler.beginNamed("Probe:hot");
            long end = System.nanoTime() + 120_000_000_000L;
            while (MdcProfiler.isRecording() && System.nanoTime() < end) {
                try { Thread.sleep(5); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            }
            MdcProfiler.endNamed(token);
            return 0;
        });
        LuaClosure finished = lua.compile("/mods/Probe/42/media/lua/client/finished.lua", "return 1");
        LuaClosure hot = lua.compile("/mods/Probe/42/media/lua/client/hot.lua", "holdPastDeadline(); return true");
        start(1, "Probe");
        Path alone = output();
        lua.call(finished);
        lua.call(hot);
        require(!MdcProfiler.isRecording(), "deadline task did not finish while the game thread was inside a callback");
        await(() -> !"saving".equals(snapshot().get("state")), "deadline during game-thread callback writer completion");
        var meta = metadata(alone);
        require("timeout".equals(meta.getString("stopReason")) && meta.getBoolean("complete")
                && meta.getLong("dropped") == 0 && meta.getLong("unfinished") == 0,
                "deadline cut through the game thread's callback and marked the capture incomplete: " + meta);
        requireDeadlineOnTime(meta);
        require(rows().size() == 1 && number(row("finished.lua"), "calls") == 1,
                "the call cut short by the deadline was exported as a finished call: " + rows());

        LuaClosure template = lua.compile("/mods/Probe/42/media/lua/client/blocked.lua", "block(); return true");
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        start(1, "Probe");
        Path shared = output();
        Thread blocked = blockedCallback(template, entered, release, failure);
        try {
            require(entered.await(5, java.util.concurrent.TimeUnit.SECONDS), "blocked callback did not start");
            lua.call(hot);
            await(() -> !"saving".equals(snapshot().get("state")), "deadline with another thread in flight");
            var other = metadata(shared);
            require("timeout".equals(other.getString("stopReason")) && !other.getBoolean("complete")
                    && other.getLong("unfinished") == 1 && other.getLong("dropped") == 1,
                    "deadline excused a callback still running on another thread: " + other);
        } finally { release.countDown(); blocked.join(); }
        if (failure.get() != null) throw new AssertionError(failure.get());
    }

    /** 期限任務排不上時，遊戲執行緒在 callback 裡再進一個入口才看到期限、由 enter() 自己收尾：外層這次同樣免計。 */
    private static void deadlineSeenInsideGameThreadCallbackIsComplete() throws Exception {
        LuaContext lua = context();
        LuaClosure late = lua.compile("/mods/Probe/42/media/lua/client/late.lua", "return 1");
        lua.env.rawset("enterAfterDeadline", (JavaFunction) (frame, count) -> {
            while (((Number) MdcProfiler.snapshot(1).get("remainingSeconds")).doubleValue() > 0) {
                try { Thread.sleep(5); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            }
            lua.caller.pcallvoid(lua.thread, late, new Object[0]);
            return 0;
        });
        LuaClosure outer = lua.compile("/mods/Probe/42/media/lua/client/outer-late.lua", "enterAfterDeadline(); return true");
        CountDownLatch release = blockWorker();
        Path directory;
        try {
            start(1, "Probe");
            directory = output();
            lua.call(outer);
            require(!MdcProfiler.isRecording(), "an entry after the deadline did not finish the capture");
        } finally { release.countDown(); }
        await(() -> !"saving".equals(snapshot().get("state")), "deadline seen by enter() writer completion");
        var meta = metadata(directory);
        require("timeout".equals(meta.getString("stopReason")) && meta.getBoolean("complete")
                && meta.getLong("dropped") == 0 && meta.getLong("unfinished") == 0,
                "enter() deadline check marked the game thread's own open callback as unfinished: " + meta);
        requireDeadlineOnTime(meta);
        require(meta.getInt("rowsWritten") == 0, "a call cut short or started after the deadline was exported: " + rows());
    }

    /** 佔住唯一的 worker 執行緒，期限任務跑不了：收尾只能來自入口自己的期限檢查。 */
    private static CountDownLatch blockWorker() throws Exception {
        var worker = (java.util.concurrent.ScheduledThreadPoolExecutor) field(MdcProfiler.class, "worker").get(null);
        require(worker != null, "profiler worker was not created by the earlier captures");
        CountDownLatch busy = new CountDownLatch(1), release = new CountDownLatch(1);
        worker.execute(() -> {
            busy.countDown();
            try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });
        require(busy.await(5, java.util.concurrent.TimeUnit.SECONDS), "worker blocker did not start");
        return release;
    }

    /** 過期、但期限任務還沒排上時才進來的入口：量不到的函式、新來源、新執行緒、具名區段都不能在統計留下痕跡。 */
    private static void overdueEntriesLeaveNoTrace() throws Exception {
        LuaContext lua = context();
        LuaClosure known = lua.compile("/mods/Probe/42/media/lua/client/known.lua", "return 1");
        // 分析器自己的檔案：第一次看到就會記進 internal，一次完成的呼叫都沒有也看得出痕跡
        LuaClosure fresh = lua.compile("/mods/MinidoracatDevProfilerFor42/42/media/lua/client/fresh.lua", "return 1");
        JavaFunction opaque = (frame, count) -> 0;
        Map<String, Runnable> entries = Map.of(
                "unmeasurable function", () -> MdcProfilerHooks.pcall(lua.thread, opaque, new Object[0]),
                "new source", () -> lua.call(fresh),
                "new thread", () -> {
                    Thread other = new Thread(() -> {
                        LuaContext local = new LuaContext();
                        local.call(new LuaClosure(known.prototype, local.env));
                    });
                    other.start();
                    try { other.join(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                },
                "named region", () -> require(MdcProfiler.beginNamed("Probe:late") == 0 && MdcProfiler.beginNamed("") == 0, "an overdue region was opened"));
        for (var entry : entries.entrySet()) {
            CountDownLatch release = blockWorker();
            Path directory;
            try {
                start(1, "Probe");
                directory = output();
                lua.call(known);
                while (((Number) MdcProfiler.snapshot(1).get("remainingSeconds")).doubleValue() > 0) Thread.sleep(5);
                entry.getValue().run();
                lua.call(known);
                require(!MdcProfiler.isRecording(), entry.getKey() + ": nothing finished the overdue capture");
            } finally { release.countDown(); }
            await(() -> !"saving".equals(snapshot().get("state")), entry.getKey() + " writer completion");
            var meta = metadata(directory);
            require("timeout".equals(meta.getString("stopReason")) && meta.getBoolean("complete") && meta.getLong("dropped") == 0
                    && meta.getLong("unattributed") == 0 && meta.getLong("internalRowsSuppressed") == 0 && meta.getInt("threads") == 1 && meta.getInt("rowsWritten") == 1
                    && number(row("known.lua"), "calls") == 1, "an overdue " + entry.getKey() + " changed the capture: " + meta + rows());
        }
        // 對照：同樣的入口在期限內會留下痕跡，證明上面不是因為根本沒走到
        start(30, "Probe");
        lua.call(known);
        entries.get("unmeasurable function").run();
        entries.get("new source").run();
        entries.get("new thread").run();
        MdcProfiler.endNamed(MdcProfiler.beginNamed("Probe:late"));
        Map<String, Object> live = snapshot();
        require(number(live, "unattributed") == 1 && number(live, "internal") == 1 && number(live, "threads") == 2 && rows().size() == 2
                && number(row("known.lua"), "calls") == 2, "the same entries were not measured before the deadline: " + live);
        stop();
    }

    // await 的期限只擋卡死（機器忙時要等很久）；期限有沒有準時觸發另外看 metadata：停止那一刻算的長度不該比要求的多太多
    private static void requireDeadlineOnTime(org.json.JSONObject meta) {
        require(meta.getDouble("durationSeconds") <= meta.getDouble("requestedSeconds") + 30,
                "deadline fired far too late: " + meta.getDouble("durationSeconds") + "s for " + meta.getDouble("requestedSeconds") + "s");
    }

    private static void oldCaptureCannotConsumeNewSamples() throws Exception {
        LuaContext lua = context();
        LuaClosure old = lua.compile("/mods/Probe/42/media/lua/client/old.lua", "return 1");
        LuaClosure newer = lua.compile("/mods/Probe/42/media/lua/client/new.lua", "return 2");
        start(30, "Probe"); lua.call(old); stop();
        Map<String, Object> oldSnapshot = snapshot();
        start(30, "Probe"); lua.call(newer);
        require(rows().size() == 1 && row("new.lua") != null, "next capture mixed old data");
        @SuppressWarnings("unchecked")
        var oldRows = (java.util.List<Map<String, Object>>) oldSnapshot.get("rows");
        require(oldRows.size() == 1 && oldRows.getFirst().get("file").toString().endsWith("old.lua"), "old snapshot mutated into next capture");
        stop();
    }

    /** 忘了配對的具名區段算在它開的那一輪；外層返回時那一輪剛好停掉，也不能漏寫或只算一半。 */
    private static void unpairedRegionIsAlwaysReported() throws Exception {
        LuaClosure outer = context().compile("/mods/Probe/42/media/lua/client/outer.lua", "return 1");
        Callable<MdcProfiler.Frame> fromPrevious = () -> {
            start(30, "Probe");
            MdcProfiler.Frame frame = MdcProfiler.enter(outer);
            stop();
            start(30, "Probe");
            MdcProfiler.beginNamed("Probe:one");
            MdcProfiler.beginNamed("Probe:two");
            return frame;
        };
        MdcProfiler.exit(fromPrevious.call(), false);
        require(!MdcProfiler.isRecording(), "forgotten regions under a call from the previous capture did not end their capture");
        requireEnded("error/2/2", "under a call from the previous capture");

        // 同時到期：開錄的就是這條執行緒，還開著的兩個區段都免計
        endWhileReturning(fromPrevious, () -> {
            Object capture = field(MdcProfiler.class, "active").get(null), starter = field(capture.getClass(), "starter").get(capture);
            var finish = MdcProfiler.class.getDeclaredMethod("finish", capture.getClass(), String.class, String.class, starter.getClass());
            finish.setAccessible(true);
            return finish.invoke(null, capture, "timeout", null, starter);
        });
        requireEnded("complete/0/0", "at the deadline");

        start(30, "Probe");
        endWhileReturning(() -> {
            MdcProfiler.Frame frame = MdcProfiler.enter(outer);
            MdcProfiler.beginNamed("Probe:one");
            return frame;
        }, MdcProfiler::stop);
        requireEnded("error/0/1", "while stopping");
    }
    /** 另一條執行緒準備好就返回；它卡在收尾要的鎖上時，這邊先把那一輪停掉。 */
    private static void endWhileReturning(Callable<MdcProfiler.Frame> prepare, Callable<?> end) throws Exception {
        CountDownLatch ready = new CountDownLatch(1), go = new CountDownLatch(1);
        var returning = new FutureTask<>(() -> {
            MdcProfiler.Frame frame;
            try { frame = prepare.call(); } finally { ready.countDown(); }
            go.await();
            MdcProfiler.exit(frame, false);
            return null;
        });
        Thread thread = new Thread(returning);
        thread.start();
        ready.await();
        synchronized (field(MdcProfiler.class, "LIFECYCLE").get(null)) {
            go.countDown();
            await(() -> thread.getState() == Thread.State.BLOCKED || returning.isDone(), "the returning call to reach the end of its capture");
            end.call();
        }
        returning.get();
    }
    private static void requireEnded(String expected, String when) throws Exception {
        await(() -> !"saving".equals(snapshot().get("state")), "unpaired region export");
        Map<String, Object> now = snapshot();
        String got = now.get("state") + "/" + number(now, "unfinished") + "/" + number(now, "dropped");
        require(expected.equals(got) && expected.startsWith("error") == now.get("error").toString().contains("not paired"),
                "forgotten regions " + when + " ended as " + got + " instead of " + expected + ": " + now);
    }
}
