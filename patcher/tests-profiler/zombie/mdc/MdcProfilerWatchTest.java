package zombie.mdc;

import java.lang.ref.WeakReference;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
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
import zombie.ui.UIManager;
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
    private static long clock, nextLook;
    private static boolean loose;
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
            whichLine();
            doesNotGuess();
            acrossFrames();
            shortCalls();
            ordinarySlownessIsNotAStall();
            longGaps();
            debuggerIsNotAStall();
            memoryCleanup();
            coroutines();
            skipsWhatDoesNotFit();
            oneWaveOneVerdict();
            clearing();
            boundedAndReadOnly();
            engineNames();
            lastMinute();
            smallOnesStaySmall();
            phases();
            lifecycle();
            failureStaysInside();
            realThread();
            realStalls();
            unloadedLuaIsCollected();
            System.out.println("PASS profiler watch: blame, line vs mod total, no guessing, frame boundaries, short calls, capped and slow frame rates, sleep vs hang, Lua debugger, memory cleanup, coroutines, waves, clearing, bounds, snapshot age, menu/reload/debug-tool lifecycle, failure isolation, last minute (who the game called, shared modules, events, coroutines, own page, window, phases), real thread, unloaded Lua collected");
        } finally { clean(cache); }
    }

    // ===== 假時鐘 =====

    /** 時間往前走，旁觀照常看。loose＝看的時機和函式開始結束無關，像真的執行緒那樣。 */
    private static void pass(double ms) {
        long end = clock + (long) (ms * MS);
        while (loose && nextLook <= end) {
            clock = nextLook;
            watch.look(clock);
            nextLook += (3 + RANDOM.nextInt(3)) * MS + RANDOM.nextInt((int) MS);
        }
        if (loose) clock = end;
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

    /** 一個 MOD 分在好幾行：整個 MOD 用多少、寫出來的那一行用多少，是兩個數字。 */
    private static void whichLine() throws Exception {
        LuaClosure spread = mod("SpreadMod", "return function()\nspin(21)\nspin(20)\nspin(19)\nend");
        fresh(); call(spread); pass(40); frame();
        Map<String, Object> stall = only();
        expect(stall, "mod", "SpreadMod");
        require(Math.abs(decimal(stall, "modMs") - 60) < 6 && number(stall, "line") == 2 && Math.abs(decimal(stall, "spotMs") - 21) < 6, "the whole mod and its busiest line are two numbers: " + stall);
        fresh(); call(bad, 120d); frame();
        require(decimal(only(), "spotMs") == decimal(only(), "modMs"), "all of it on one line: " + only());

        // 玩家自訂的存檔資料夾在叫 mods 的資料夾底下：兩個 MOD 還是兩個
        LuaClosure a = load("C:/x/mods/dev/mods/ModA/42/media/lua/client/a.lua", "return function(ms) spin(ms) end");
        LuaClosure b = load("C:/x/mods/dev/mods/ModB/common/media/lua/client/b.lua", "return function(ms) spin(ms) end");
        fresh(); call(a, 60d); call(b, 50d); frame(); expect(only(), "several", null);
        fresh(); call(a, 120d); frame(); expect(only(), "mod", "ModA");
        require("42/media/lua/client/a.lua".equals(only().get("file")), "path inside the mod: " + only());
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
        // 剛好一半沒看到
        fresh(); unseen(50); watch.look(clock); call(bad, 50d); frame(); expect(only(), "unknown", null);
        // MOD 四成、遊戲兩成、四成沒看到：沒看到的那段可能就是 MOD，不能說是遊戲本身
        fresh(); call(bad, 40d); pass(20); unseen(40); frame(); expect(only(), "unknown", null);
        // 沒看到的全算 MOD 也不到一半：才說是遊戲本身；占幾成用看到的時間算
        fresh(); call(bad, 10d); pass(65); unseen(25); frame();
        stall = only();
        expect(stall, "game", null);
        require(Math.abs(decimal(stall, "seenMs") - 75) < 0.01 && decimal(stall, "ms") == 100, "how much of it was seen: " + stall);
    }

    private static void acrossFrames() throws Exception {
        // 看兩眼隔了 36 毫秒，剛好跨過幀的交界：兩邊各 18 毫秒都算沒看到，不各自當成看到
        fresh(); pass(24); call(bad, 8d); unseen(18); frame(); unseen(18); expect(only(), "unknown", null);
        fresh(); pass(8); unseen(10); frame(); unseen(15); call(bad, 45d); frame();
        Map<String, Object> stall = only();
        expect(stall, "mod", "BadMod");
        require(decimal(stall, "modMs") >= 39.99 && decimal(stall, "modMs") <= 42.01 && decimal(stall, "seenMs") == decimal(stall, "modMs"), "nothing before the first look of the frame: " + stall);

        // 看到一半換了一幀：讀到的是下一幀的 MOD，不能算進上一幀
        var labels = field(MdcProfilerWatch.class, "labels");
        fresh(); call(bad, 23d); pass(22); unseen(4);
        labels.set(watch, new java.util.IdentityHashMap<Prototype, String[]>() {
            private boolean done;
            @Override public String[] get(Object key) {
                if (!done) { done = true; clock += MS; watch.mark(clock); }
                return super.get(key);
            }
        });
        lua.env.rawset("lookNow", (JavaFunction) (frame, n) -> { watch.look(clock); return 0; });
        call(mod("BadMod", "return function() lookNow() end"));
        calm(3, 16);
        stall = only();
        expect(stall, "game", null);
        require(decimal(stall, "ms") == 50 && Math.abs(decimal(stall, "modMs") - 23) < 0.01, "the next frame's mod is not charged to this one: " + stall);

        // 相鄰兩幀換人：合成一次，兩個都列
        fresh(); call(bad, 120d); frame(); call(other, 110d); frame();
        stall = only();
        expect(stall, "several", null);
        require(number(stall, "count") == 2 && stall.get("who").toString().contains("BadMod") && stall.get("who").toString().contains("OtherMod"), "both frames: " + stall);

        // 旁觀很久沒被排到，積了一百幀：一幀都不掉
        fresh(); for (int i = 0; i < 100; i++) { unseen(60); frame(); unseen(10); frame(); }
        require(number(only(), "count") == 100 && Math.abs(decimal(only(), "ms") - 6_000) < 0.01, "late but complete: " + only());
    }

    /** 看的時機和函式開始結束無關時，很多次短呼叫夾在遊戲工作中間也不會認錯。 */
    private static void shortCalls() {
        loose = true;
        for (int round = 0; round < 20; round++) {
            fresh();
            nextLook = clock + 2 * MS;
            for (int i = 0; i < 100; i++) { call(bad, 1d); pass(0.25); }
            frame(); calm(3, 16);
            expect(only(), "mod", "BadMod");
            for (int i = 0; i < 70; i++) calm(1, 16);
            for (int i = 0; i < 100; i++) { call(bad, 0.25); pass(1); }
            frame(); calm(3, 16);
            expect(stalls().getFirst(), "game", null);
        }
        loose = false;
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
        // 剛好看到一半：留著，但說不出是誰
        fresh(); unseen(3_000); watch.look(clock); call(bad, 3_000d); frame(); expect(only(), "unknown", null);
    }

    /** 開發者在 MOD 的斷點停住：遊戲那條 Lua 還停在 MOD 裡，但不是它讓遊戲卡住。 */
    private static void debuggerIsNotAStall() throws Exception {
        KahluaThread before = UIManager.defaultthread;
        LuaManager.debugthread = new KahluaThread(System.out, J2SEPlatform.getInstance(), lua.env);
        UIManager.defaultthread = lua.thread;
        lua.env.rawset("breakpoint", (JavaFunction) (frame, n) -> {
            UIManager.defaultthread = LuaManager.debugthread;
            pass((Double) frame.get(0));
            UIManager.defaultthread = lua.thread;
            return 0;
        });
        LuaClosure paused = mod("PausedMod", "return function(ms) spin(20) breakpoint(ms) spin(20) end");
        for (double ms : new double[] { 300, 12_000 }) {
            fresh(); call(paused, ms); frame(); calm(3, 16);
            require(stalls().isEmpty(), "stopped at a breakpoint for " + ms + " ms: " + stalls());
            Map<String, Object> view = watch.view(clock);
            require(perSecond(view, "PausedMod") < 20, "nor in the last minute: " + rows(view, "mods"));
            call(bad, 120d); frame();
            expect(only(), "mod", "BadMod");
        }
        LuaManager.debugthread = null;
        UIManager.defaultthread = before;
    }

    /** 清記憶體停住的時間只算發生在那一幀裡的。 */
    private static void memoryCleanup() throws Exception {
        long[] total = { 1_000 };
        var bean = java.lang.reflect.Proxy.newProxyInstance(MdcProfilerWatchTest.class.getClassLoader(), new Class<?>[] { java.lang.management.GarbageCollectorMXBean.class },
                (self, method, args) -> method.getName().equals("getCollectionTime") ? (Object) total[0] : null);
        fresh(); field(MdcProfilerWatch.class, "collectors").set(watch, List.of(bean)); watch.look(clock);
        calm(5, 16);
        pass(8); total[0] += 15; pass(8); frame(); // 前一幀清的
        calm(3, 16);
        call(bad, 90d); frame();
        require(!only().containsKey("gcMs"), "cleanup before the stall is not part of it: " + only());
        calm(70, 16);
        call(bad, 30d); total[0] += 40; call(bad, 60d); frame();
        require(number(stalls().getFirst(), "gcMs") == 40, "cleanup during the stall: " + stalls().getFirst());
        calm(70, 16);
        call(bad, 30d); total[0] += 25; call(bad, 3_000d); frame();
        require(number(stalls().getFirst(), "gcMs") == 25, "at the start of a long stall: " + stalls().getFirst());
        calm(70, 16);
        total[0] += 200; unseen(230); frame(); // 清記憶體時旁觀自己也停住：整幀一眼都沒看到
        require(number(stalls().getFirst(), "gcMs") == 200, "nobody could look: " + stalls().getFirst());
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
        // 剛好隔一秒是兩次，不到一秒是一次
        fresh(); call(bad, 120d); frame(); calm(50, 20); call(bad, 120d); frame(); require(stalls().size() == 2, "one second apart: " + stalls());
        fresh(); call(bad, 120d); frame(); calm(49, 20); call(bad, 120d); frame(); require(number(only(), "count") == 2, "less than a second apart: " + only());
        // 前 120 幀只用來認識平常多久，第 121 幀開始算
        for (int frames : new int[] { 119, 120 }) {
            watch = new MdcProfilerWatch();
            frame(); calm(frames, 16); call(bad, 120d); frame();
            require(stalls().size() == frames - 119, "slow frame number " + (frames + 1) + ": " + stalls());
        }
    }

    private static void clearing() throws Exception {
        var clearAt = field(MdcProfilerWatch.class, "clearAt");
        fresh(); call(bad, 120d); frame(); calm(3, 16); only();
        clearAt.set(watch, clock);
        unseen(200); frame(); // 按下清空之後才卡的，旁觀還沒來得及看
        Map<String, Object> stall = only();
        require(number(stall, "id") == 2 && decimal(stall, "ms") == 200, "only what came after the clear: " + stall);
        fresh(); call(bad, 120d); frame();
        clearAt.set(watch, clock); // 卡完、還沒看就清空
        require(stalls().isEmpty(), "finished before the clear: " + stalls());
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
        require(number(stall, "line") > 1 && stall.get("file").toString().endsWith("LongMod.lua") && decimal(stall, "spotMs") < 10, "a real line, never a made-up one: " + stall);
        // 行數滿了以後才出現的 MOD：合計照算，也說得出在哪一行
        fresh(); call(many); call(bad, 6_000d); frame(); stall = only();
        expect(stall, "mod", "BadMod");
        require(number(stall, "line") == 1 && Math.abs(decimal(stall, "modMs") - 6_000) < 6, "a mod that shows up late: " + stall);
        var crowd = new MdcProfilerWatch.Seen();
        for (int i = 0; i < 3_000; i++) crowd.add(new MdcProfilerWatch.Spot("Mod" + i % 30, "a.lua", i, ""), 1);
        var twice = new MdcProfilerWatch.Seen();
        twice.addAll(crowd); twice.addAll(crowd);
        require(crowd.lines.size() <= 256 + 30 && twice.lines.size() <= 256 + 30 && twice.mods.size() == 30 && twice.mods.get("Mod7") == 200, "bounded, totals complete: " + twice.lines.size() + " " + twice.mods);
        try { stall.put("kind", "x"); throw new AssertionError("a published stall can be changed"); } catch (UnsupportedOperationException expected) {}
        try { stalls().clear(); throw new AssertionError("a published list can be changed"); } catch (UnsupportedOperationException expected) {}
    }

    private static void engineNames() {
        require("gpu".equals(MdcProfilerWatch.engineAt(stack("java.lang.Object.wait", "zombie.core.SpriteRenderer.waitForReadyState", "zombie.GameWindow.renderInternal"))), "waiting for the renderer");
        require("map".equals(MdcProfilerWatch.engineAt(stack("java.util.HashMap.get", "zombie.iso.IsoChunk.doLoadGridsquare", "zombie.iso.IsoWorld.update"))), "loading the map");
        require("map".equals(MdcProfilerWatch.engineAt(stack("zombie.iso.IsoChunk.LoadOrCreate", "zombie.iso.IsoChunkMap.LoadLeft", "zombie.iso.IsoChunkMap.ProcessChunkPos"))), "loading the map while driving");
        require("IsoChunk.update".equals(MdcProfilerWatch.engineAt(stack("java.util.HashMap.get", "zombie.iso.IsoChunk.update", "zombie.iso.IsoChunkMap.update", "zombie.iso.IsoCell.update"))), "loaded chunks are updated every frame too");
        require("IsoWorld.update".equals(MdcProfilerWatch.engineAt(stack("java.util.HashMap.get", "zombie.iso.IsoWorld.update"))), "topmost engine method");
        require("".equals(MdcProfilerWatch.engineAt(new StackTraceElement[0])), "nothing to show");
    }

    // ===== 最近一分鐘 =====

    /** 一分鐘，每幀 16 毫秒，其中 work 跑 Lua。 */
    private static Map<String, Object> minute(Runnable work) {
        fresh();
        for (long until = clock + 61_000 * MS; clock < until; ) {
            long end = clock + 16 * MS;
            work.run();
            pass((end - clock) / (double) MS);
            frame();
        }
        watch.look(clock);
        return watch.view(clock);
    }
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rows(Map<String, Object> view, String key) { return (List<Map<String, Object>>) view.get(key); }
    private static Map<String, Object> row(Map<String, Object> view, String mod) {
        return rows(view, "mods").stream().filter(each -> each.get("mod").equals(mod)).findFirst().orElse(null);
    }
    private static double perSecond(Map<String, Object> view, String mod) { return row(view, mod) == null ? 0 : decimal(row(view, mod), "ms"); }
    private static void near(double got, double want, String what) { require(Math.abs(got - want) <= want * 0.02, what + ": " + got + ", expected " + want); }

    private static void lastMinute() throws Exception {
        lua.env.rawset("trigger", (JavaFunction) (frame, n) -> { lua.caller.pcall(lua.thread, frame.get(0), new Object[] { frame.get(1) }); return 0; });
        LuaClosure library = mod("LibMod", "return function(ms) spin(ms) end");
        lua.env.rawset("lib", library);
        LuaClosure app = mod("AppMod", "return function(ms)\n lib(ms)\n end");

        // 直接叫別的 MOD 的函式：時間算叫它的那個；單次卡頓才說停在最裡面那支
        Map<String, Object> view = minute(() -> { call(app, 4d); call(library, 1d); });
        near(perSecond(view, "AppMod"), 250, "charged to the mod the game called");
        near(perSecond(view, "LibMod"), 62.5, "a shared module only pays for its own calls");
        require(rows(view, "mods").getFirst().get("mod").equals("AppMod"), "most first: " + rows(view, "mods"));
        require(number(row(view, "AppMod"), "line") == 2 && row(view, "AppMod").get("file").toString().endsWith("AppMod.lua"), "its own line, not the module's: " + row(view, "AppMod"));
        require(decimal(view, "seconds") > 58 && decimal(view, "seconds") <= 60.1, "one minute at most: " + view.get("seconds"));
        call(app, 200d); frame();
        expect(only(), "mod", "LibMod");

        // 經過遊戲（事件）叫到別的 MOD：算別的 MOD 的；Lua 自己的 pcall 不算遊戲叫的
        LuaClosure event = mod("EventMod", "return function(f, ms) trigger(f, ms) end");
        LuaClosure guarded = mod("GuardMod", "return function(ms) pcall(lib, ms) end");
        view = minute(() -> { call(event, library, 3d); call(guarded, 5d); });
        near(perSecond(view, "LibMod"), 187.5, "an event handler pays for itself");
        near(perSecond(view, "GuardMod"), 312.5, "Lua's own pcall is not a call from the game");
        require(row(view, "EventMod") == null, "nothing left for the mod that fired the event: " + rows(view, "mods"));

        // 協程：往叫它的那一層找
        LuaClosure routine = mod("CoMod", "return function(ms) local c = coroutine.create(lib) coroutine.resume(c, ms) end");
        view = minute(() -> call(routine, 4d));
        near(perSecond(view, "CoMod"), 250, "a coroutine belongs to the mod that resumed it");
        require(row(view, "LibMod") == null, "not to the module it runs: " + rows(view, "mods"));

        // 原版的入口叫 MOD：算原版的，和逐次計時一樣；分析器自己的不列
        LuaClosure self = mod("MinidoracatDevProfilerFor42", "return function(ms) spin(ms) end"), ui = mod("MinidoracatUIFor42", "return function(ms) spin(ms) end");
        view = minute(() -> { call(vanilla, 2d); call(self, 2d); call(ui, 1d); });
        require(rows(view, "mods").size() == 1 && row(view, "MinidoracatUIFor42") != null, "vanilla entries and the profiler itself are not in the list: " + rows(view, "mods"));
        near(share(view, "vanilla"), 2 / 14d, "the profiler's own time is left out of the total");

        // 總覽頁開著：介面庫那段也是在畫這一頁
        var viewed = field(MdcProfilerWatch.class, "viewedAt");
        view = minute(() -> { try { viewed.set(watch, clock); } catch (ReflectiveOperationException e) { throw new AssertionError(e); } call(ui, 1d); call(bad, 1d); });
        require(rows(view, "mods").size() == 1 && row(view, "BadMod") != null, "the UI library is drawing this page: " + rows(view, "mods"));

        // 超過一分鐘就不算了；沒看到的時間不算在誰頭上
        minute(() -> call(bad, 8d));
        calm(3_800, 16);
        view = watch.view(clock);
        require(rows(view, "mods").stream().allMatch(each -> each.get("mod").equals("QuietMod")), "older than a minute: " + rows(view, "mods"));
        fresh();
        unseen(5_000);
        call(bad, 10d); frame();
        view = watch.view(clock);
        require(decimal(view, "seconds") < 3.5, "unseen time does not count: " + view.get("seconds"));
        watch = new MdcProfilerWatch();
        frame();
        view = watch.view(clock);
        require(rows(view, "mods").isEmpty() && rows(view, "phases").isEmpty() && decimal(view, "seconds") == 0, "nothing seen yet: " + view);
    }

    /** 看的時機是隨機的：一次只跑一毫秒的 MOD，加起來還是對。 */
    private static void smallOnesStaySmall() {
        loose = true;
        nextLook = 1_000_000 * MS;
        Map<String, Object> view = minute(() -> { call(bad, 1d); call(other, 0.25); });
        loose = false;
        require(Math.abs(perSecond(view, "BadMod") - 62.5) < 6 && Math.abs(perSecond(view, "OtherMod") - 15.6) < 4, "random looks add up to the real time: " + rows(view, "mods"));
    }

    private static double share(Map<String, Object> view, String what) {
        return rows(view, "phases").stream().filter(each -> each.get("what").equals(what)).mapToDouble(each -> decimal(each, "share")).sum();
    }
    private static void phases() {
        Map<String, Object> view = minute(() -> { call(bad, 4d); call(vanilla, 2d); });
        near(share(view, "mod"), 0.25, "mods");
        near(share(view, "vanilla"), 0.125, "vanilla scripts");
        near(share(view, "other"), 0.625, "the rest is the engine"); // 這裡的主執行緒在跑測試，不在遊戲的任何一段
        double all = rows(view, "phases").stream().mapToDouble(each -> decimal(each, "share")).sum();
        require(Math.abs(all - 1) < 1e-9 && rows(view, "phases").getFirst().get("what").equals("other"), "adds up to the whole, most first: " + rows(view, "phases"));

        // 什麼時候去看引擎和有沒有在跑 Lua 無關：不然緊接在 Lua 後面的那一段會被多算
        view = minute(() -> { call(bad, 8d); renderFrameUI(4); waitForReady(4); });
        require(Math.abs(share(view, "ui") - share(view, "gpu")) < 0.15, "two engine parts of the same length: " + rows(view, "phases"));

        String step = "zombie.GameWindow.mainThreadStep", loop = "zombie.MainThread.mainLoop", frame = "zombie.GameWindow.frameStep";
        require("gpu".equals(MdcProfilerWatch.phaseAt(stack("java.lang.Object.wait", "zombie.core.SpriteRenderer.waitForReadyState", "zombie.core.Core.DoFrameReady", frame, step, loop))), "waiting for the picture");
        require("world".equals(MdcProfilerWatch.phaseAt(stack("zombie.iso.IsoCell.render", "zombie.gameStates.IngameState.render", "zombie.GameWindow.renderInternal", frame, step, loop))), "drawing the world");
        require("ui".equals(MdcProfilerWatch.phaseAt(stack("zombie.ui.UIElement.render", "zombie.ui.UIManager.render", "zombie.gameStates.IngameState.renderFrameUI", "zombie.GameWindow.renderInternal", frame, step, loop))), "drawing the interface");
        require("logic".equals(MdcProfilerWatch.phaseAt(stack("zombie.iso.IsoWorld.update", "zombie.GameWindow.logic", frame, step, loop))), "the game's own work");
        require("logic".equals(MdcProfilerWatch.phaseAt(stack("zombie.LightingThread.update", frame, step, loop))), "work between the big parts of a frame");
        require("idle".equals(MdcProfilerWatch.phaseAt(stack(step, loop))) && "idle".equals(MdcProfilerWatch.phaseAt(stack("java.lang.Thread.yield", loop))), "waiting for the next frame");
        require("other".equals(MdcProfilerWatch.phaseAt(stack("zombie.MainThread.flushInvokeQueue", loop))) && "other".equals(MdcProfilerWatch.phaseAt(stack("a.b.c"))), "anything else");
    }

    // 名字和遊戲裡那兩段的方法一樣，看堆疊時才認得
    private static void renderFrameUI(double ms) { pass(ms); }
    private static void waitForReady(double ms) { pass(ms); }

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
        Thread.sleep(3_100); // 關頁後一秒半內還會整理，整理好的再放一秒半
        require(!MdcProfilerWatch.poll("view").containsKey("stalls"), "a view from before the page was closed is not handed out");
        require(seen.get("minutes") instanceof Double, "how long it has been watching: " + seen);

        // 清空：按下之後拿到的一定沒有按之前的卡頓
        first.mark(System.nanoTime() - 400 * MS);
        field(MdcProfilerWatch.class, "warm").set(first, 1_000);
        first.mark(System.nanoTime());
        await(() -> list(MdcProfilerWatch.poll("view")) instanceof List<?> found && !found.isEmpty(), "a stall to clear");
        MdcProfilerWatch.poll("clear");
        require(!MdcProfilerWatch.poll("view").containsKey("stalls") || list(MdcProfilerWatch.poll("view")).isEmpty(), "nothing from before the clear");
        await(() -> MdcProfilerWatch.poll("view").containsKey("stalls"), "a view shortly after clearing");
        require(list(MdcProfilerWatch.poll("view")).isEmpty(), "cleared: " + MdcProfilerWatch.poll("view"));

        // 遊戲裡開了除錯工具：那段不看，同一份留著，回來接著看；離開多久都不算卡頓
        state(zombie.gameStates.DebugChunkState.class);
        MdcProfiler.frame();
        require(current() == first && (long) field(MdcProfilerWatch.class, "frameAt").get(first) == 0, "a debug tool opened inside the game");
        Thread.sleep(300);
        state(IngameState.class);
        MdcProfiler.frame();
        MdcProfiler.frame();
        MdcProfilerWatch.poll("view");
        Thread.sleep(1_200); // 每 0.9 秒整理一次：現在拿到的一定是回來之後的
        await(() -> MdcProfilerWatch.poll("view").containsKey("stalls"), "a view after coming back");
        require(current() == first && list(MdcProfilerWatch.poll("view")).isEmpty(), "time spent in the tool is not a stall: " + MdcProfilerWatch.poll("view"));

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
        KahluaThread unreadable = new KahluaThread(System.out, J2SEPlatform.getInstance(), lua.env);
        unreadable.currentCoroutine = new Coroutine();
        field(Coroutine.class, "callFrameStack").set(unreadable.currentCoroutine, null);
        // 壞一陣子又好：加起來超過兩百眼，但沒有一連兩百眼，不停
        for (int i = 0; i < 7; i++) {
            LuaManager.thread = unreadable;
            Thread.sleep(300);
            LuaManager.thread = lua.thread;
            Thread.sleep(50);
        }
        require("looking".equals(MdcProfilerWatch.poll("on").get("code")), "a bad look now and then: " + MdcProfilerWatch.poll("on"));
        // 錄到一半，每一眼都壞：旁觀自己停，遊戲照樣一幀一幀走，錄製一筆不少
        LuaClosure probe = lua.compile("/mods/Probe/42/media/lua/client/ok.lua", "return 1");
        start(30, "");
        MdcProfiler.frame();
        lua.call(probe);
        LuaManager.thread = unreadable;
        await(() -> "failed".equals(MdcProfilerWatch.poll("view").get("code")), "the watcher gives up by itself");
        await(() -> threads() == 0, "failed watcher thread exit");
        LuaManager.thread = lua.thread;
        require(MdcProfilerWatch.poll("view").get("error").toString().contains("Exception"), "the reason is kept: " + MdcProfilerWatch.poll("view"));
        lua.call(probe);
        MdcProfiler.frame();
        stop();
        require("complete".equals(snapshot().get("state")) && number(ProfilerTestSupport.row("ok.lua"), "calls") == 2, "recording goes on when the watcher fails: " + snapshot());
        require(current() == broken, "not restarted in the same game");
        nextGame();
        require("looking".equals(MdcProfilerWatch.poll("on").get("code")) && current() != broken, "the next game starts clean");

        // 不是一般例外（類別載不進來之類）：一次就停
        AtomicInteger tries = new AtomicInteger();
        field(MdcProfilerWatch.class, "labels").set(current(), new java.util.IdentityHashMap<Prototype, String[]>() {
            @Override public String[] get(Object key) { tries.incrementAndGet(); throw new LinkageError("gone"); }
        });
        MdcProfiler.frame();
        await(() -> { call(real("ErrorMod", 20)); return "failed".equals(MdcProfilerWatch.poll("on").get("code")); }, "an Error stops it at once");
        require(tries.get() == 1 && MdcProfilerWatch.poll("on").get("error").toString().contains("gone"), "one is enough: " + tries + " " + MdcProfilerWatch.poll("on"));
        nextGame();
        await(() -> threads() == 0, "watcher thread exit");
    }
    private static void nextGame() throws Exception {
        state(zombie.gameStates.MainScreenState.class);
        MdcProfiler.frame();
        state(IngameState.class);
    }

    // ===== 真的執行緒 =====

    /** 真的跑掉這麼多毫秒的 MOD 函式。 */
    private static LuaClosure real(String name, int ms) {
        lua.env.rawset("busy", (JavaFunction) (frame, n) -> { long end = System.nanoTime() + (long) ((Double) frame.get(0) * MS); while (System.nanoTime() < end) Thread.onSpinWait(); return 0; });
        try { return mod(name, "return function() busy(" + ms + ") end"); } catch (Exception e) { throw new AssertionError(e); }
    }

    /** 遊戲一直換函式時不出錯，看到的每一行都真的在那支檔案裡。 */
    private static void realThread() throws Exception {
        real("Many", 0);
        LuaClosure[] many = new LuaClosure[40];
        for (int i = 0; i < many.length; i++) many[i] = mod("Many" + i, "\n".repeat(i * 50) + "local n = 0 return function() n = n + 1\n busy(0.2)\n n = n + 3 end");
        MdcProfilerWatch.poll("on");
        MdcProfilerWatch real = current();
        for (int round = 0; round < 12; round++) {
            MdcProfiler.frame();
            long end = System.nanoTime() + 300 * MS;
            while (System.nanoTime() < end) for (LuaClosure each : many) call(each);
        }
        require(real == current() && !"failed".equals(MdcProfilerWatch.poll("on").get("code")), "still running after fast function changes");
        MdcProfiler.onLuaReset();
        await(() -> threads() == 0, "watcher thread exit"); // 它停了才能安全地讀它的帳
        List<MdcProfilerWatch.Spot> spots = new ArrayList<>();
        for (String minute : List.of("lines", "linesBefore")) for (Object each : ((Map<?, ?>) field(MdcProfilerWatch.class, minute).get(real)).keySet()) spots.add((MdcProfilerWatch.Spot) each);
        require(spots.stream().map(MdcProfilerWatch.Spot::mod).distinct().count() >= 20, "saw many different functions: " + spots.size());
        for (var spot : spots) {
            require(spot.mod().startsWith("Many"), "only the test mods ran: " + spot);
            int first = Integer.parseInt(spot.mod().substring(4)) * 50 + 1;
            require(spot.line() >= first && spot.line() <= first + 2, "a line of that very file: " + spot);
        }
    }

    /** 兩個 MOD 輪流卡住遊戲：指名的都要指對（電腦太忙、看到的不夠時可以說無法判定）。 */
    private static void realStalls() throws Exception {
        LuaClosure[] who = { real("StallA", 1), real("StallB", 1) };
        MdcProfilerWatch.poll("on");
        field(MdcProfilerWatch.class, "warm").set(current(), 1_000);
        MdcProfiler.frame();
        long[] began = new long[6];
        for (int i = 0; i < began.length; i++) {
            began[i] = System.currentTimeMillis();
            for (long end = System.nanoTime() + 120 * MS; System.nanoTime() < end; ) call(who[i % 2]);
            MdcProfiler.frame();
            for (long end = System.nanoTime() + 1_100 * MS; System.nanoTime() < end; ) { call(quiet); Thread.sleep(4); MdcProfiler.frame(); }
        }
        MdcProfilerWatch.poll("view");
        await(() -> MdcProfilerWatch.poll("view").containsKey("stalls"), "a view");
        int named = 0;
        for (Map<String, Object> stall : list(MdcProfilerWatch.poll("view"))) for (int i = 0; i < began.length; i++) {
            if (!stall.get("kind").equals("mod") || Math.abs(number(stall, "at") - began[i]) > 60) continue;
            expect(stall, "mod", i % 2 == 0 ? "StallA" : "StallB");
            named++;
        }
        require(named > 0, "at least one of six was named: " + MdcProfilerWatch.poll("view"));
        MdcProfiler.onLuaReset();
        await(() -> threads() == 0, "watcher thread exit");
    }

    private static int labelled;
    private static WeakReference<Prototype> reload(int i) throws Exception {
        MdcProfilerWatch.poll("on");
        MdcProfiler.frame();
        LuaClosure reloaded = real("Reload" + i, 1);
        for (long end = System.nanoTime() + 40 * MS; System.nanoTime() < end; ) call(reloaded);
        MdcProfiler.frame();
        MdcProfilerWatch watched = current();
        MdcProfiler.onLuaReset();
        await(() -> threads() == 0, "watcher thread exit after reload");
        if (((Map<?, ?>) field(MdcProfilerWatch.class, "labels").get(watched)).containsKey(reloaded.prototype)) labelled++;
        return new WeakReference<>(reloaded.prototype);
    }
    /** 重載二十次：每一次的舊程式旁觀都認識過，丟掉之後一支都不留。 */
    private static void unloadedLuaIsCollected() throws Exception {
        List<WeakReference<Prototype>> old = new ArrayList<>();
        for (int i = 0; i < 20; i++) old.add(reload(i));
        require(labelled >= 15, "the watcher knew the programs before they went away: " + labelled);
        state(null);
        lua = null; bad = other = quiet = vanilla = null; watch = null; // 測試自己手上的也放掉
        LuaManager.thread = null; LuaManager.env = null; LuaManager.caller = null;
        await(() -> { System.gc(); return old.stream().allMatch(each -> each.get() == null); }, "old Lua programs to be collected");
    }
}
