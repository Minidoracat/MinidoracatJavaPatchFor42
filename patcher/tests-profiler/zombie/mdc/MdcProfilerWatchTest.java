package zombie.mdc;

import java.lang.ref.WeakReference;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;

import se.krka.kahlua.j2se.J2SEPlatform;
import se.krka.kahlua.stdlib.CoroutineLib;
import se.krka.kahlua.vm.Coroutine;
import se.krka.kahlua.vm.JavaFunction;
import se.krka.kahlua.vm.KahluaThread;
import se.krka.kahlua.vm.LuaClosure;
import se.krka.kahlua.vm.Prototype;
import zombie.GameWindow;
import zombie.Lua.LuaManager;
import zombie.core.PerformanceSettings;
import zombie.gameStates.GameState;
import zombie.gameStates.IngameState;
import zombie.network.GameServer;
import static zombie.mdc.ProfilerTestSupport.*;

/**
 * 平常就在看的那條執行緒：指不指得對、會不會誤報、會不會留住舊的 Lua 程式。
 * 判斷的部分用假時鐘：Lua 裡叫 spin(毫秒) 就把時鐘往前推，途中每 3～5 毫秒照正式執行緒的樣子看一眼，所以結果固定。
 */
public final class MdcProfilerWatchTest {
    private static final long MS = 1_000_000L;
    private static final Random RANDOM = new Random(724);
    private static LuaContext lua;
    private static MdcProfilerWatch watch;
    private static long clock;
    private static LuaClosure bad, other, quiet, vanilla;

    public static void main(String[] args) throws Exception {
        Path cache = cache();
        try {
            GameWindow.gameThread = Thread.currentThread();
            lua = context();
            CoroutineLib.register(J2SEPlatform.getInstance(), lua.env);
            lua.env.rawset("spin", (JavaFunction) (frame, n) -> { pass((Double) frame.get(0)); return 0; });
            bad = mod("BadMod", "return function(ms) spin(ms) end");
            other = mod("OtherMod", "\nreturn function(ms)\n spin(ms) end");
            quiet = mod("QuietMod", "return function() end");
            lua.env.rawset("bad", bad);
            vanilla = load("C:/pz/media/lua/client/ISUI/ISPanel.lua", "return function(ms) bad(ms) end");
            uncapped(true);
            blamesTheRightOne();
            doesNotGuess();
            ordinarySlownessIsNotAStall();
            longGaps();
            coroutines();
            skipsWhatDoesNotFit();
            oneWaveOneVerdict();
            boundedAndReadOnly();
            engineNames();
            lifecycle();
            failureStaysInside();
            realThread();
            System.out.println("PASS profiler watch: blame, no guessing, capped and slow frame rates, sleep vs hang, coroutines, waves, bounds, snapshot age, menu/reload lifecycle, failure isolation, real thread, unloaded Lua collected");
        } finally { clean(cache); }
    }

    // ===== 假時鐘 =====

    /** 時間往前走，旁觀照常看。 */
    private static void pass(double ms) {
        long end = clock + (long) (ms * MS);
        while (clock < end) {
            clock = Math.min(end, clock + (3 + RANDOM.nextInt(3)) * MS);
            watch.look(clock);
        }
    }
    /** 時間往前走，旁觀沒被排到。 */
    private static void unseen(double ms) { clock += (long) (ms * MS); }
    private static void frame() { watch.mark(clock); }
    private static void calm(int frames, double ms) { for (int i = 0; i < frames; i++) { call(quiet); pass(ms); frame(); } }
    /** 新的一份，已經認識平常一幀 16 毫秒。 */
    private static void fresh() {
        watch = new MdcProfilerWatch();
        clock = 1_000_000 * MS;
        frame();
        calm(200, 16);
        require(stalls().isEmpty(), "calm frames are not stalls: " + stalls());
    }
    /** 正式的判斷結果；新的在前。 */
    private static List<Map<String, Object>> stalls() {
        watch.look(clock);
        return list(watch.view(clock));
    }
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> list(Map<String, Object> view) { return (List<Map<String, Object>>) view.get("stalls"); }
    private static Map<String, Object> only() {
        List<Map<String, Object>> all = stalls();
        require(all.size() == 1, "exactly one stall: " + all);
        return all.getFirst();
    }
    private static void expect(Map<String, Object> stall, String kind, String mod) {
        require(kind.equals(stall.get("kind")) && (mod == null || mod.equals(stall.get("mod"))), "expected " + kind + "/" + mod + ": " + stall);
    }

    private static LuaClosure mod(String name, String text) throws Exception { return load("C:/x/mods/" + name + "/42/media/lua/client/" + name + ".lua", text); }
    private static LuaClosure load(String file, String text) throws Exception { return (LuaClosure) lua.call(lua.compile(file, text))[1]; }
    private static void call(LuaClosure closure, Object... args) {
        Object[] result = lua.caller.pcall(lua.thread, closure, args);
        require(Boolean.TRUE.equals(result[0]), "test Lua failed: " + java.util.Arrays.toString(result));
    }
    private static void uncapped(boolean on) { PerformanceSettings.instance.setFramerateUncapped(on); }

    // ===== 指得對 =====

    private static void blamesTheRightOne() throws Exception {
        fresh();
        call(bad, 120d); frame(); calm(3, 16);
        Map<String, Object> stall = only();
        expect(stall, "mod", "BadMod");
        require("42/media/lua/client/BadMod.lua".equals(stall.get("file")) && number(stall, "line") == 1, "file inside the mod and line: " + stall);
        require(Math.abs(decimal(stall, "ms") - 120) < 0.01 && Math.abs(decimal(stall, "modMs") - 120) < 6 && number(stall, "count") == 1, "length and how much of it was the mod: " + stall);
        require(!stall.containsKey("engine") && !stall.containsKey("who"), "one culprit, nothing else listed: " + stall);

        fresh(); call(bad, 60d); frame(); expect(only(), "mod", "BadMod");

        // 原版叫 MOD：算 MOD 的
        fresh(); call(vanilla, 100d); frame(); expect(only(), "mod", "BadMod");

        // 很多次小的加起來
        fresh(); for (int i = 0; i < 80; i++) call(bad, 1d); frame(); expect(only(), "mod", "BadMod");

        // 一半以上是它，剩下是引擎
        fresh(); call(bad, 45d); pass(30); frame(); expect(only(), "mod", "BadMod");

        // 最後一眼到這一幀結束還有一小段：算在最後看到的那支，加起來才是整幀
        fresh(); call(bad, 45d); unseen(15); frame();
        require(Math.abs(decimal(only(), "modMs") - 60) < 0.01, "the tail after the last look: " + only());

        // 行號是正在跑的那一行，不是函式第一行
        fresh(); call(other, 90d); frame();
        stall = only();
        expect(stall, "mod", "OtherMod");
        require(number(stall, "line") == 3, "line being executed: " + stall);

        // 引擎自己
        fresh(); pass(90); frame();
        stall = only();
        expect(stall, "game", null);
        require(decimal(stall, "luaMs") == 0 && decimal(stall, "modMs") == 0 && stall.get("engine") instanceof String, "engine work is not pinned on Lua: " + stall);

        // 引擎占多數，MOD 用了一點、原版腳本也用了一點：MOD 那份另外寫，不把原版的也算進去
        fresh(); call(bad, 20d); call(load("C:/pz/media/lua/client/ISUI/ISPanel.lua", "return function(ms) spin(ms) end"), 20d); pass(80); frame();
        stall = only();
        expect(stall, "game", null);
        require(Math.abs(decimal(stall, "modMs") - 20) < 6 && Math.abs(decimal(stall, "luaMs") - 40) < 6, "mods apart from vanilla scripts: " + stall);

        // 原版 Lua 自己
        fresh();
        LuaClosure own = load("C:/pz/media/lua/client/ISUI/ISInventoryPage.lua", "return function(ms) spin(ms) end");
        call(own, 100d); frame();
        stall = only();
        expect(stall, "vanilla", "vanilla");
        require("ISInventoryPage.lua".equals(stall.get("file")), "no local folder in a vanilla file name: " + stall);
    }

    private static void doesNotGuess() {
        // 兩個 MOD 差不多：不只指大的那個
        fresh(); call(bad, 40d); call(other, 30d); frame();
        Map<String, Object> stall = only();
        expect(stall, "several", null);
        require(stall.get("who") instanceof List<?> who && who.size() == 2 && who.getFirst() instanceof Map<?, ?> first && "BadMod".equals(first.get("mod")), "biggest first: " + stall);

        // 一半以上沒看到
        fresh(); call(bad, 30d); unseen(90); frame(); expect(only(), "unknown", null);
        // 整幀一眼都沒看到
        fresh(); unseen(200); frame(); expect(only(), "unknown", null);
        // 空了一大段之後才看到它：那一大段不算在它頭上
        fresh(); unseen(90); call(bad, 20d); frame(); expect(only(), "unknown", null);
        // 沒看到的不到一半，看到的那支占一半以上：照樣指名
        fresh(); call(bad, 80d); unseen(40); frame(); expect(only(), "mod", "BadMod");
    }

    // ===== 不誤報 =====

    private static void ordinarySlownessIsNotAStall() {
        // 玩家中途改成鎖 20 幀
        fresh();
        uncapped(false);
        PerformanceSettings.setLockFPS(20);
        for (int i = 0; i < 320; i++) { call(quiet); pass(48 + RANDOM.nextInt(5)); frame(); }
        require(stalls().isEmpty(), "capped at 20 FPS: " + stalls());
        call(bad, 160d); frame();
        expect(only(), "mod", "BadMod");
        uncapped(true);

        // 電腦本來就慢，而且忽快忽慢
        fresh();
        for (int i = 0; i < 100; i++) { call(bad, 8d); pass(20 + RANDOM.nextInt(60)); frame(); }
        int before = stalls().stream().mapToInt(each -> (int) number(each, "count")).sum();
        for (int i = 0; i < 100; i++) { call(bad, 8d); pass(20 + RANDOM.nextInt(60)); frame(); }
        int after = stalls().stream().mapToInt(each -> (int) number(each, "count")).sum();
        require(after == before, "a slow computer is not a stall every frame: " + before + " -> " + after);
        calm(300, 16);
        call(bad, 300d); frame();
        expect(stalls().getFirst(), "mod", "BadMod");

        // 剛開始看的那幾幀不知道平常多久
        watch = new MdcProfilerWatch();
        frame();
        for (int i = 0; i < 100; i++) { pass(100); frame(); }
        require(stalls().isEmpty(), "warm-up: " + stalls());
    }

    private static void longGaps() {
        fresh(); unseen(30_000); frame(); calm(3, 16);
        require(stalls().isEmpty(), "computer asleep: " + stalls());
        fresh(); call(bad, 9_000d); frame();
        Map<String, Object> stall = only();
        expect(stall, "mod", "BadMod");
        require(Math.abs(decimal(stall, "ms") - 9_000) < 0.01, "a nine second hang is kept whole: " + stall);
    }

    private static void coroutines() throws Exception {
        LuaClosure direct = mod("CoMod", "return function(ms) local c = coroutine.create(function() spin(ms) end) coroutine.resume(c) end");
        fresh(); call(direct, 90d); frame(); expect(only(), "mod", "CoMod");
        lua.env.rawset("vanillaSpin", load("C:/pz/media/lua/shared/Util.lua", "return function(ms) spin(ms) end"));
        LuaClosure indirect = mod("CoMod", "return function(ms) local c = coroutine.create(vanillaSpin) coroutine.resume(c, ms) end");
        fresh(); call(indirect, 90d); frame(); expect(only(), "mod", "CoMod");
    }

    private static void skipsWhatDoesNotFit() throws Exception {
        // 讀檔時是另一條執行緒在跑 Lua：不算在遊戲主執行緒頭上
        lua.env.rawset("elsewhere", (JavaFunction) (frame, n) -> {
            lua.thread.debugOwnerThread = new Thread("loader");
            pass((Double) frame.get(0));
            lua.thread.debugOwnerThread = Thread.currentThread();
            return 0;
        });
        fresh(); call(mod("LoadingMod", "return function(ms) elsewhere(ms) end"), 90d); frame(); expect(only(), "game", null);

        // 看的當下正好換函式，行號超出那支函式：不湊一個，往外一層找
        lua.env.rawset("skewed", (JavaFunction) (frame, n) -> {
            var inner = lua.thread.currentCoroutine.getCallframeStack()[lua.thread.currentCoroutine.getCallframeTop() - 2]; // 最上面是這個 Java 函式自己
            int pc = inner.pc;
            inner.pc = 9_999;
            pass((Double) frame.get(0));
            inner.pc = pc;
            return 0;
        });
        lua.env.rawset("inner", mod("InnerMod", "return function(ms) skewed(ms) end"));
        fresh(); call(mod("CallerMod", "return function(ms) inner(ms) end"), 90d); frame(); expect(only(), "mod", "CallerMod");
    }

    private static void oneWaveOneVerdict() {
        fresh();
        for (int i = 0; i < 12; i++) { if (i == 3) call(other, 57d); pass(60 + i * 10); frame(); calm(8, 16); }
        Map<String, Object> stall = only();
        expect(stall, "game", null);
        require(number(stall, "id") == 1 && number(stall, "count") == 12 && decimal(stall, "spanMs") > decimal(stall, "ms") && Math.abs(decimal(stall, "worstMs") - 170) < 0.01, "one wave, twelve stalls: " + stall);
        calm(70, 16); // 超過一秒
        call(bad, 120d); frame();
        List<Map<String, Object>> all = stalls();
        require(all.size() == 2, "a later stall is a new entry: " + all);
        expect(all.getFirst(), "mod", "BadMod");
        require(number(all.getFirst(), "id") == 2, "ids never repeat: " + all);
    }

    // ===== 上限、快照 =====

    private static void boundedAndReadOnly() throws Exception {
        fresh();
        for (int i = 0; i < 60; i++) { call(bad, 120d); frame(); calm(70, 16); }
        require(stalls().size() == 50, "newest fifty stalls: " + stalls().size());
        // 一次卡頓裡跑過很多行：總時間還是對，仍指得出是誰
        StringBuilder text = new StringBuilder("return function()\n");
        for (int i = 0; i < 600; i++) text.append("spin(4)\n");
        LuaClosure many = mod("LongMod", text.append("end").toString());
        fresh(); call(many); frame();
        Map<String, Object> stall = only();
        expect(stall, "mod", "LongMod");
        require(Math.abs(decimal(stall, "modMs") - 2_400) < 6, "time of lines past the limit still belongs to the mod: " + stall);
        try { stall.put("kind", "x"); throw new AssertionError("a published stall can be changed"); } catch (UnsupportedOperationException expected) {}
        try { stalls().clear(); throw new AssertionError("a published list can be changed"); } catch (UnsupportedOperationException expected) {}
    }

    private static void engineNames() {
        require("gpu".equals(MdcProfilerWatch.engineAt(stack("java.lang.Object.wait", "zombie.core.SpriteRenderer.waitForReadyState", "zombie.GameWindow.renderInternal"))), "waiting for the renderer");
        require("map".equals(MdcProfilerWatch.engineAt(stack("java.util.HashMap.get", "zombie.iso.IsoChunk.doLoadGridsquare", "zombie.iso.IsoWorld.update"))), "loading the map");
        require("IsoWorld.update".equals(MdcProfilerWatch.engineAt(stack("java.util.HashMap.get", "zombie.iso.IsoWorld.update"))), "topmost engine method");
        require("".equals(MdcProfilerWatch.engineAt(new StackTraceElement[0])), "nothing to show");
    }
    private static StackTraceElement[] stack(String... frames) {
        StackTraceElement[] result = new StackTraceElement[frames.length];
        for (int i = 0; i < frames.length; i++) {
            int dot = frames[i].lastIndexOf('.');
            result[i] = new StackTraceElement(frames[i].substring(0, dot), frames[i].substring(dot + 1), null, -1);
        }
        return result;
    }

    // ===== 生命週期 =====

    private static MdcProfilerWatch current() throws Exception { return (MdcProfilerWatch) field(MdcProfilerWatch.class, "on").get(null); }
    private static long threads() { return Thread.getAllStackTraces().keySet().stream().filter(each -> each.getName().equals("MdcProfiler-watch")).count(); }
    private static void state(Class<? extends GameState> type) throws Exception {
        var unsafe = (sun.misc.Unsafe) field(sun.misc.Unsafe.class, "theUnsafe").get(null);
        GameWindow.states.current = type == null ? null : (GameState) unsafe.allocateInstance(type); // 只看是哪一種狀態，不跑它的建構
    }

    private static void lifecycle() throws Exception {
        GameServer.server = true;
        require("client-only".equals(MdcProfilerWatch.poll("view").get("code")) && current() == null && threads() == 0, "dedicated servers never start it");
        GameServer.server = false;
        MdcProfiler.frame();
        require(current() == null, "frames alone do not start it");

        state(zombie.gameStates.GameLoadingState.class);
        require("looking".equals(MdcProfilerWatch.poll("on").get("code")), "starts on the first request");
        MdcProfilerWatch first = current();
        MdcProfiler.frame();
        require(current() == first, "waits while the world is loading");
        state(IngameState.class);
        MdcProfiler.frame();
        MdcProfilerWatch.poll("on");
        require(current() == first && threads() == 1, "one watcher per game");
        await(() -> MdcProfilerWatch.poll("view").containsKey("stalls"), "a view shortly after opening the page");
        Map<String, Object> seen = MdcProfilerWatch.poll("view");
        Thread.sleep(2_100); // 關頁後一秒內還會整理，整理好的再放一秒
        require(!MdcProfilerWatch.poll("view").containsKey("stalls"), "a view from before the page was closed is not handed out");
        require(seen.get("minutes") instanceof Double, "how long it has been watching: " + seen);

        // 清空：按下之後拿到的一定沒有按之前的卡頓
        first.mark(System.nanoTime() - 400 * MS);
        field(MdcProfilerWatch.class, "warm").set(first, 1_000);
        first.mark(System.nanoTime());
        await(() -> list(MdcProfilerWatch.poll("view")) instanceof List<?> found && !found.isEmpty(), "a stall to clear");
        int before = (Integer) MdcProfilerWatch.poll("view").get("rev");
        MdcProfilerWatch.poll("clear");
        require(!MdcProfilerWatch.poll("view").containsKey("stalls") || list(MdcProfilerWatch.poll("view")).isEmpty(), "nothing from before the clear");
        await(() -> MdcProfilerWatch.poll("view").containsKey("stalls"), "a view shortly after clearing");
        require(list(MdcProfilerWatch.poll("view")).isEmpty() && (Integer) MdcProfilerWatch.poll("view").get("rev") > before, "cleared, and the page can tell: " + MdcProfilerWatch.poll("view"));

        state(zombie.gameStates.MainScreenState.class);
        MdcProfiler.frame();
        require(current() == null, "back in the menu: dropped");
        await(() -> threads() == 0, "watcher thread exit");
        MdcProfiler.frame();

        state(IngameState.class);
        MdcProfilerWatch.poll("on");
        MdcProfiler.onLuaReset();
        require(current() == null, "Lua reload: dropped");
        await(() -> threads() == 0, "watcher thread exit after reload");
    }

    private static void failureStaysInside() throws Exception {
        state(IngameState.class);
        MdcProfilerWatch.poll("on");
        MdcProfiler.frame();
        MdcProfilerWatch broken = current();
        // 每一眼都壞：正式執行緒自己停，遊戲那邊照樣一幀一幀走，錄製不受影響
        LuaManager.thread = new KahluaThread(System.out, J2SEPlatform.getInstance(), lua.env);
        LuaManager.thread.currentCoroutine = new Coroutine();
        field(Coroutine.class, "callFrameStack").set(LuaManager.thread.currentCoroutine, null);
        await(() -> "failed".equals(MdcProfilerWatch.poll("view").get("code")), "the watcher gives up by itself");
        await(() -> threads() == 0, "failed watcher thread exit");
        LuaManager.thread = lua.thread;
        require(MdcProfilerWatch.poll("view").get("error").toString().contains("Exception"), "the reason is kept: " + MdcProfilerWatch.poll("view"));
        start(30, "");
        MdcProfiler.frame();
        lua.call(lua.compile("/mods/Probe/42/media/lua/client/ok.lua", "return 1"));
        MdcProfiler.frame();
        stop();
        require("complete".equals(snapshot().get("state")), "recording works with a failed watcher: " + snapshot().get("state"));
        require(current() == broken, "not restarted in the same game");
        state(zombie.gameStates.MainScreenState.class);
        MdcProfiler.frame();
        state(IngameState.class);
        require("looking".equals(MdcProfilerWatch.poll("on").get("code")) && current() != broken, "the next game starts clean");
        MdcProfiler.onLuaReset();
        await(() -> threads() == 0, "watcher thread exit");
    }

    /** 真的執行緒：遊戲一直換函式時不出錯、行號不會落到別人的檔案；重載後舊程式收得掉。 */
    private static void realThread() throws Exception {
        state(IngameState.class);
        lua.env.rawset("busy", (JavaFunction) (frame, n) -> { long end = System.nanoTime() + 200_000L; while (System.nanoTime() < end) Thread.onSpinWait(); return 0; });
        LuaClosure[] many = new LuaClosure[40];
        for (int i = 0; i < many.length; i++) many[i] = mod("Many" + i, "\n".repeat(i * 50) + "local n = 0 return function() n = n + 1\n busy()\n n = n + 3 end");
        MdcProfilerWatch.poll("on");
        MdcProfiler.frame();
        MdcProfilerWatch real = current();
        var seen = (MdcProfilerWatch.Seen) field(MdcProfilerWatch.class, "frame").get(real);
        java.util.Set<MdcProfilerWatch.Spot> spots = new java.util.HashSet<>();
        for (int round = 0; round < 12; round++) { // 一幀約 0.3 秒，每幀結束前抄下看到的行
            long end = System.nanoTime() + 300 * MS;
            while (System.nanoTime() < end) for (LuaClosure each : many) call(each);
            for (int tries = 0; tries < 50; tries++) try { spots.addAll(List.copyOf(seen.lua.keySet())); break; } catch (RuntimeException changing) {}
            MdcProfiler.frame();
        }
        require(real == current() && !"failed".equals(MdcProfilerWatch.poll("on").get("code")), "still running after fast function changes");
        require(spots.size() >= 20, "saw many different functions: " + spots.size());
        for (var spot : spots) {
            require(spot.mod().startsWith("Many"), "only the test mods ran: " + spot);
            int first = Integer.parseInt(spot.mod().substring(4)) * 50 + 1;
            require(spot.line() >= first && spot.line() <= first + 2, "a line of that very file: " + spot);
        }
        spots = null; many = null; seen = null; real = null;

        List<WeakReference<Prototype>> old = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            MdcProfilerWatch.poll("on");
            MdcProfiler.frame();
            LuaClosure reloaded = mod("Reload" + i, "return function() busy() end");
            for (int k = 0; k < 80; k++) call(reloaded);
            MdcProfiler.frame();
            old.add(new WeakReference<>(reloaded.prototype));
            reloaded = null;
            MdcProfiler.onLuaReset();
        }
        await(() -> threads() == 0, "no watcher left after twenty reloads");
        await(() -> { System.gc(); return old.stream().filter(each -> each.get() != null).count() <= 1; }, "old Lua programs to be collected"); // 最後一支還掛在 Lua 的暫存格上
        state(null);
    }
}
