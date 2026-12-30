package zombie.mdc;

import java.lang.ref.WeakReference;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.Random;

import se.krka.kahlua.j2se.J2SEPlatform;
import se.krka.kahlua.stdlib.CoroutineLib;
import se.krka.kahlua.vm.Coroutine;
import se.krka.kahlua.vm.JavaFunction;
import se.krka.kahlua.vm.KahluaThread;
import se.krka.kahlua.vm.LuaCallFrame;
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
        Thread.currentThread().setPriority(Thread.MAX_PRIORITY); // 建置機上有別的工作時，真執行緒那幾段也排得到；旁觀的那條自己設了最高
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
            whileTakingTheStack();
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
            endsWhileReading();
            racing();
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
            watch.look();
            nextLook += (3 + RANDOM.nextInt(3)) * MS + RANDOM.nextInt((int) MS);
        }
        if (loose) clock = end;
        while (clock < end) {
            clock = Math.min(end, clock + (3 + RANDOM.nextInt(3)) * MS);
            watch.look();
        }
    }
    /** 時間往前走，旁觀沒被排到。 */
    private static void unseen(double ms) { clock += (long) (ms * MS); }
    private static void frame() { watch.mark(clock); }
    private static void calm(int frames, double ms) { for (int i = 0; i < frames; i++) { call(quiet); pass(ms); frame(); } }
    private static void create() {
        watch = new MdcProfilerWatch();
        watch.clock = () -> clock;
    }
    /** 下一眼第 n 次看時鐘時先做這件事：模擬旁觀看到一半被系統換下去，遊戲繼續跑。看到的還是換下去之前的時間。 */
    private static void interruptedAt(int n, Runnable meanwhile) {
        int[] calls = { 0 };
        watch.clock = () -> {
            long before = clock;
            if (++calls[0] == n) meanwhile.run();
            return before;
        };
        watch.look();
        watch.clock = () -> clock;
        if (calls[0] < n) meanwhile.run(); // 沒看那麼多次時鐘就看完了：緊接著發生
    }
    private static Object peek(String name) { try { return field(MdcProfilerWatch.class, name).get(watch); } catch (Exception e) { throw new AssertionError(e); } }
    /** 新的一份，已經認識平常一幀 16 毫秒。 */
    private static void fresh() { fresh(1_000_000 * MS); }
    private static void fresh(long from) {
        create();
        clock = from;
        nextLook = clock + 2 * MS;
        frame();
        calm(200, 16);
        require(stalls().isEmpty(), "calm frames are not stalls: " + stalls());
    }
    /** 正式的判斷結果；新的在前。 */
    private static List<Map<String, Object>> stalls() {
        watch.look();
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
        // MOD 自己裡面又包了一份別的 MOD：引擎載的是外面那個，還是它的
        fresh(); call(load("C:/x/mods/ModA/42/media/lua/client/mods/Part/42/media/lua/z.lua", "return function(ms) spin(ms) end"), 120d); frame();
        expect(only(), "mod", "ModA");

        // 旁觀和錄製用的是同一個 place
        for (String[] each : new String[][] {
                { "C:/x/mods/ModA/42/media/lua/client/a.lua", "ModA", "42/media/lua/client/a.lua" },
                { "C:\\x\\mods\\ModA\\common\\media\\lua\\shared\\a.lua", "ModA", "common/media/lua/shared/a.lua" },
                { "/mods/ModA/42.13/media/lua/a.lua", "ModA", "42.13/media/lua/a.lua" },
                { "C:/x/mods/dev/mods/ModA/42/media/lua/a.lua", "ModA", "42/media/lua/a.lua" },
                { "C:/x/media/lua/mods/ModA/42/media/lua/a.lua", "ModA", "42/media/lua/a.lua" },
                { "C:/x/Workshop/Pack/Contents/mods/ModA/42/media/Lua/a.lua", "ModA", "42/media/Lua/a.lua" },
                { "C:/x/mods/ModA/42/media/lua/client/mods/Part/42/media/lua/z.lua", "ModA", "42/media/lua/client/mods/Part/42/media/lua/z.lua" },
                { "C:/mods/games/steam/pz/media/lua/client/a.lua", "vanilla", "C:/mods/games/steam/pz/media/lua/client/a.lua" },
                // 遊戲裝在叫 Mods 的資料夾底下、存檔資料夾在自訂的 media/lua 底下：不是版本也不是 common 的那一層不算
                { "C:/Mods/Games/ProjectZomboid/media/lua/client/ISUI/ISPanel.lua", "vanilla", "C:/Mods/Games/ProjectZomboid/media/lua/client/ISUI/ISPanel.lua" },
                { "C:/Mods/ProjectZomboid/media/lua/client/ISUI/ISPanel.lua", "vanilla", "C:/Mods/ProjectZomboid/media/lua/client/ISUI/ISPanel.lua" },
                { "C:/mods/dev/cache/media/lua/mods/RealMod/42/media/lua/client/A.lua", "RealMod", "42/media/lua/client/A.lua" },
        }) {
            String[] got = MdcProfiler.place(each[0]);
            require(got[0].equals(each[1]) && got[1].equals(each[2]), "whose file is " + each[0] + ": " + String.join(" | ", got));
        }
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
        fresh(); unseen(50); watch.look(); call(bad, 50d); frame(); expect(only(), "unknown", null);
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
        lua.env.rawset("lookNow", (JavaFunction) (frame, n) -> { watch.look(); return 0; });
        call(mod("BadMod", "return function() lookNow() end"));
        calm(3, 16);
        stall = only();
        expect(stall, "game", null);
        require(decimal(stall, "ms") == 50 && Math.abs(decimal(stall, "modMs") - 23) < 0.01, "the next frame's mod is not charged to this one: " + stall);

        // 正要看的時候被系統換下去 32 毫秒，這一幀在那期間結束：最後那段是誰沒看到，不能算在 BadMod 頭上
        fresh(); call(bad, 32d);
        interruptedAt(2, () -> { unseen(18); frame(); unseen(14); });
        stall = only();
        expect(stall, "mod", "BadMod");
        require(Math.abs(decimal(stall, "modMs") - 32) < 0.01 && Math.abs(decimal(stall, "seenMs") - 32) < 0.01, "time passed while the watcher was not running: " + stall);
        // 看完才換了一幀：這一眼不算，時間留給下一眼
        fresh(); pass(12); unseen(3);
        long looked = (long) peek("lastLook");
        interruptedAt(3, () -> { unseen(1); frame(); });
        require((long) peek("lastLook") == looked, "a look that ends in the next frame is thrown away");
        // 不算的那一眼看到的是 OtherMod：也不能頂替上一眼看到的 BadMod，把這一幀最後那段算到自己頭上
        lua.env.rawset("lookThenFrame", (JavaFunction) (frame, n) -> { interruptedAt(3, MdcProfilerWatchTest::frame); return 0; });
        fresh(); call(bad, 48d); unseen(12); call(mod("OtherMod", "return function() lookThenFrame() end"));
        stall = only();
        expect(stall, "mod", "BadMod");
        require(Math.abs(decimal(stall, "modMs") - 60) < 0.01, "a look that was thrown away changes nothing: " + stall);
        // 剛讀到 BadMod 就被系統換下去 22 毫秒，遊戲早就在做別的了：看到的是舊的，之後到這一幀結束都算沒看到
        LuaClosure badNow = mod("BadMod", "return function() lookNow() end"), otherNow = mod("OtherMod", "return function() lookNow() end");
        fresh(); call(bad, 26d); lateReading(22); call(badNow); unseen(12); frame();
        expect(only(), "unknown", null);
        // 做完一眼到做完下一眼都不到 20 毫秒，可是讀到的那兩個時刻隔了 29 毫秒：中間那 14 毫秒是誰不知道
        fresh(); call(bad, 30d); lateReading(15); call(badNow); unseen(14); call(otherNow); frame();
        stall = only();
        expect(stall, "mod", "BadMod");
        require(decimal(stall, "ms") == 59 && Math.abs(decimal(stall, "seenMs") - 45) < 0.01, "too long between the two readings: " + stall);
        // 這一幀最後 15 毫秒沒看到，下一眼又讀到一半被換下去 22 毫秒：讀到的那兩個時刻隔了 37 毫秒，這一幀的那段也算沒看到
        fresh(); unseen(1); lateReading(7); call(otherNow); unseen(14); call(otherNow); call(bad, 13d); unseen(15); frame();
        lateReading(22); call(otherNow);
        stall = only();
        expect(stall, "unknown", null);
        require(decimal(stall, "ms") == 50 && Math.abs(decimal(stall, "seenMs") - 21) < 0.01 && Math.abs(decimal(stall, "modMs") - 21) < 0.01, "both sides of a gap across frames: " + stall);
        // 換幀後第一眼不算（又換了一幀），隔了 22 毫秒才有下一眼：不能趁不算的那一眼先把最後那段算給 BadMod
        fresh(); call(bad, 30d); pass(20); call(bad, 5d); unseen(15); frame();
        interruptedAt(3, () -> { unseen(1); frame(); });
        unseen(6);
        stall = only();
        require(decimal(stall, "ms") == 70 && Math.abs(decimal(stall, "seenMs") - 55) < 0.01, "a look that was thrown away settles nothing: " + stall);
        // 遊戲剛記下這一幀卡住、還沒換到下一幀：這是它的最後一眼，先算進去，下一眼才收
        fresh();
        long from = clock;
        call(bad, 42d); unseen(18);
        @SuppressWarnings("unchecked") var stuck = (java.util.Queue<long[]>) peek("stuck");
        stuck.add(new long[] { from, clock - from });
        call(otherNow);
        field(MdcProfilerWatch.class, "frameAt").set(watch, clock);
        stall = only();
        expect(stall, "mod", "BadMod");
        require(Math.abs(decimal(stall, "modMs") - 42) < 0.01 && decimal(stall, "seenMs") == 60, "the last look belongs to the frame that is about to end: " + stall);
        // 遊戲主執行緒讀完時鐘就被換下去：旁觀那一眼看得比這一幀結束還晚。沒看到的不會比整幀久
        fresh(); pass(4); unseen(56);
        long end = clock;
        unseen(25); watch.look(); watch.mark(end);
        require(decimal(only(), "ms") == 60 && decimal(only(), "seenMs") == 0, "never less than nothing: " + only());

        // 相鄰兩幀換人：合成一次，兩個都列
        fresh(); call(bad, 120d); frame(); call(other, 110d); frame();
        stall = only();
        expect(stall, "several", null);
        require(number(stall, "count") == 2 && stall.get("who").toString().contains("BadMod") && stall.get("who").toString().contains("OtherMod"), "both frames: " + stall);

        // 旁觀很久沒被排到，積了一百幀：一幀都不掉
        fresh(); for (int i = 0; i < 100; i++) { unseen(60); frame(); unseen(10); frame(); }
        require(number(only(), "count") == 100 && Math.abs(decimal(only(), "ms") - 6_000) < 0.01, "late but complete: " + only());
    }

    /** 沒在跑 Lua 時要停住主執行緒拿引擎堆疊：拿的當下換了一幀、拿失敗，這一眼整個不算；拿很久，那段時間算沒看到。 */
    private static void whileTakingTheStack() throws Exception {
        for (String what : new String[] { "nothing", "next frame", "fails" }) for (boolean minute : new boolean[] { false, true }) {
            fresh(); pass(16); call(bad, 20d); unseen(4);
            field(MdcProfilerWatch.class, "lastDoing").set(watch, minute ? 0L : clock); // 為了最近一分鐘拿的，還是因為這一幀已經很久
            field(MdcProfilerWatch.class, "lastEngine").set(watch, minute ? clock : 0L);
            List<Long> want = stacks();
            lookWithStack(() -> {
                if (what.equals("fails")) throw new IllegalStateException("no stack today");
                if (what.equals("next frame")) { unseen(10); frame(); }
            });
            if (what.equals("nothing")) want = minute ? List.of(want.get(0) + 1, want.get(1), want.get(2), want.get(3) + 4) : List.of(want.get(0), want.get(1) + 1, want.get(2) + 1, want.get(3) + 4);
            require(stacks().equals(want), "a stack is counted once where it belongs, a stack that was thrown away is not (" + what + ", " + minute + "): " + stacks() + ", expected " + want);
            if (what.equals("nothing")) continue;
            if (what.equals("fails")) { unseen(10); frame(); }
            Map<String, Object> stall = only();
            expect(stall, "mod", "BadMod");
            require(decimal(stall, "ms") == 50 && Math.abs(decimal(stall, "modMs") - 34) < 0.01, "the last thing seen before it still counts: " + stall);
        }
        LuaClosure badNow = mod("BadMod", "return function() lookNow() end");
        fresh(); pass(44); field(MdcProfilerWatch.class, "lastEngine").set(watch, 0L);
        lookWithStack(() -> unseen(22)); call(badNow); frame();
        require(decimal(only(), "ms") == 66 && Math.abs(decimal(only(), "seenMs") - 44) < 0.01 && decimal(only(), "modMs") == 0, "nobody knows what ran while the stack was being taken: " + only());
    }
    /** 引擎堆疊記進去的兩個地方。最近一分鐘記了幾次；這一幀拿過幾次、記了幾次。最後是最近一分鐘看了幾毫秒。 */
    private static List<Long> stacks() throws Exception {
        long minute = 0;
        for (Object each : ((Map<?, ?>) peek("engine")).values()) minute += (long) field(each.getClass(), "sum").get(each);
        Object seen = peek("seen");
        return List.of(minute, (long) (int) peek("engineLooks"), ((MdcProfilerWatch.Seen) peek("frame")).engine.values().stream().mapToLong(each -> each).sum(), (long) field(seen.getClass(), "sum").get(seen) / MS);
    }
    /** 看一眼；拿引擎堆疊時先做這件事。拿失敗的例外由旁觀執行緒的迴圈接住，這裡也一樣。 */
    private static void lookWithStack(Runnable meanwhile) {
        Thread real = GameWindow.gameThread, owner = lua.thread.debugOwnerThread;
        boolean[] taken = { false };
        Thread game = new Thread() {
            @Override public StackTraceElement[] getStackTrace() { taken[0] = true; meanwhile.run(); return new StackTraceElement[0]; }
        };
        GameWindow.gameThread = lua.thread.debugOwnerThread = game;
        try { watch.look(); } catch (IllegalStateException e) { require("no stack today".equals(e.getMessage()), "another failure: " + e); }
        finally { GameWindow.gameThread = real; lua.thread.debugOwnerThread = owner; }
        require(taken[0], "the engine stack was not taken");
    }

    /** 下一眼剛讀到第一支函式就被系統換下去這麼久。 */
    private static void lateReading(double ms) throws Exception {
        field(MdcProfilerWatch.class, "labels").set(watch, new java.util.IdentityHashMap<Prototype, String[]>() {
            private boolean done;
            @Override public String[] get(Object key) {
                if (!done) { done = true; unseen(ms); }
                return super.get(key);
            }
        });
    }

    /** 看的時機和函式開始結束無關時，很多次短呼叫夾在遊戲工作中間也不會認錯。 */
    private static void shortCalls() {
        loose = true;
        for (int round = 0; round < 20; round++) {
            fresh();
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
        create();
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
        fresh(); unseen(3_000); watch.look(); call(bad, 3_000d); frame(); expect(only(), "unknown", null);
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
        // 剛要看就被系統換下去，那期間除錯器關掉、這一幀也結束了：它還是停在除錯器裡的那一幀
        fresh(); pass(4);
        UIManager.defaultthread = LuaManager.debugthread;
        interruptedAt(2, () -> { unseen(400); frame(); });
        UIManager.defaultthread = lua.thread;
        calm(3, 16);
        require(stalls().isEmpty(), "stopped in the debugger, seen only once: " + stalls());
        // 反過來：正要看就被換下去，那期間被 MOD 卡住的這一幀結束了，下一幀停在斷點。卡住的那一幀還是要留
        for (int at = 1; at <= 3; at++) {
            fresh(); call(bad, 60d);
            interruptedAt(at, () -> { frame(); UIManager.defaultthread = LuaManager.debugthread; });
            pass(400); frame();
            UIManager.defaultthread = lua.thread;
            calm(3, 16);
            expect(only(), "mod", "BadMod");
            require(decimal(only(), "ms") == 60, "only the frame before the breakpoint: " + only());
        }
        // 看到停住了才被換下去，那期間開發者按繼續、下一幀跑了一陣子：下一幀前面那段沒人看到，不能當成看過
        for (int at = 1; at <= 2; at++) {
            fresh(); pass(4);
            UIManager.defaultthread = LuaManager.debugthread;
            unseen(400);
            interruptedAt(at, () -> { UIManager.defaultthread = lua.thread; frame(); unseen(50); });
            pass(10); frame();
            expect(only(), "unknown", null);
            require(decimal(only(), "ms") == 60 && decimal(only(), "seenMs") <= 10, "the frame after the breakpoint, mostly unseen: " + only());
        }
        // 開始看了才停進斷點，下一眼之前又按了繼續
        for (int at = 1; at <= 3; at++) {
            fresh(); call(bad, 40d);
            interruptedAt(at, () -> { UIManager.defaultthread = LuaManager.debugthread; unseen(30); });
            UIManager.defaultthread = lua.thread;
            frame(); calm(3, 16);
            require(stalls().isEmpty(), "stopped at a breakpoint in the middle of a look: " + stalls());
        }
        // 看到一半停進斷點，這一眼又因為別的原因作廢（換了協程、拿不到引擎堆疊）：停過的還是要記得
        for (String what : new String[] { "coroutine", "stack", "no stack" }) {
            fresh(); call(bad, 40d);
            Runnable stop = () -> {
                UIManager.defaultthread = LuaManager.debugthread;
                unseen(30);
                if (what.equals("no stack")) throw new IllegalStateException("no stack today");
            };
            if (what.equals("coroutine")) switching(stop);
            else { unseen(4); field(MdcProfilerWatch.class, "lastDoing").set(watch, 0L); lookWithStack(stop); }
            UIManager.defaultthread = lua.thread;
            frame(); calm(3, 16);
            require(stalls().isEmpty(), "stopped at a breakpoint while reading (" + what + "): " + stalls());
        }
        // 每一幀都停在同一個斷點，兩幀都是看到停住才被換下去
        fresh(); pass(4);
        UIManager.defaultthread = LuaManager.debugthread;
        for (int i = 0; i < 2; i++) interruptedAt(1, () -> { unseen(400); frame(); });
        UIManager.defaultthread = lua.thread;
        calm(3, 16);
        require(stalls().isEmpty() && ((java.util.Collection<?>) peek("debugged")).isEmpty(), "two frames in a row in the debugger, both forgotten afterwards: " + stalls());
        LuaManager.debugthread = null;
        UIManager.defaultthread = before;
    }

    /** 看的當下遊戲換了協程，同時發生這件事：這一眼不算。 */
    private static void switching(Runnable also) throws Exception {
        var labels = field(MdcProfilerWatch.class, "labels");
        lua.env.rawset("lib", mod("LibMod", "return function(f, ms) f(ms) end"));
        lua.env.rawset("switching", (JavaFunction) (frame, n) -> {
            Coroutine routine = lua.thread.currentCoroutine;
            try {
                labels.set(watch, new java.util.IdentityHashMap<Prototype, String[]>() {
                    @Override public String[] get(Object key) {
                        if (lua.thread.currentCoroutine == routine) { lua.thread.currentCoroutine = routine.getParent(); also.run(); }
                        return super.get(key);
                    }
                });
                unseen(4);
                long looked = (long) peek("lastLook");
                watch.look();
                require((long) peek("lastLook") == looked, "a look during a coroutine switch is thrown away");
                labels.set(watch, new java.util.IdentityHashMap<Prototype, String[]>());
            } catch (IllegalAccessException e) { throw new AssertionError(e); }
            lua.thread.currentCoroutine = routine;
            return 0;
        });
        call(mod("CoMod", "return function() local c = coroutine.create(lib) coroutine.resume(c, switching, 0) end"));
    }

    /** 清記憶體停住的時間只算發生在那一幀裡的。 */
    private static void memoryCleanup() throws Exception {
        long[] total = { 1_000 };
        var bean = java.lang.reflect.Proxy.newProxyInstance(MdcProfilerWatchTest.class.getClassLoader(), new Class<?>[] { java.lang.management.GarbageCollectorMXBean.class },
                (self, method, args) -> method.getName().equals("getCollectionTime") ? (Object) total[0] : null);
        fresh(); field(MdcProfilerWatch.class, "collectors").set(watch, List.of(bean)); watch.look();
        calm(5, 16);
        pass(4); total[0] += 15; unseen(15); frame(); // 前一幀清的；清的時候旁觀自己也停住
        calm(3, 16);
        call(bad, 90d); frame();
        require(!only().containsKey("gcMs"), "cleanup before the stall is not part of it: " + only());
        calm(70, 16);
        call(bad, 50d); total[0] += 40; unseen(40); call(bad, 10d); frame();
        require(number(stalls().getFirst(), "gcMs") == 40, "cleanup during the stall: " + stalls().getFirst());
        calm(70, 16);
        call(bad, 30d); total[0] += 25; unseen(25); call(bad, 3_000d); frame();
        require(number(stalls().getFirst(), "gcMs") == 25, "at the start of a long stall: " + stalls().getFirst());
        calm(70, 16);
        total[0] += 200; unseen(230); frame(); // 整幀一眼都沒看到
        require(number(stalls().getFirst(), "gcMs") == 200, "nobody could look: " + stalls().getFirst());
        // 清記憶體落在兩幀的交界：這一幀裡放不下那麼久，就是別幀的
        calm(70, 16);
        call(bad, 88d); unseen(2); frame(); unseen(1); total[0] += 15; unseen(15);
        require(!stalls().getFirst().containsKey("gcMs"), "cleanup right after the stall: " + stalls().getFirst());
        pass(1); frame(); calm(70, 16);
        unseen(14); total[0] += 14; frame(); unseen(3); call(bad, 90d); frame();
        require(!stalls().getFirst().containsKey("gcMs"), "cleanup right before the stall: " + stalls().getFirst());
        // 看兩眼之間一半在這一幀、一半在下一幀：清 20 毫秒兩邊都放得下，不說是這一幀的；清 50 毫秒，至少有 20 在這一幀
        for (int[] each : new int[][] { { 20, 0 }, { 50, 20 } }) {
            pass(1); frame(); calm(70, 16);
            call(bad, 60d); total[0] += each[0]; unseen(30); frame(); unseen(30);
            var gc = stalls().getFirst().get("gcMs");
            require(each[1] == 0 ? gc == null : gc instanceof Number n && n.intValue() == each[1], each[0] + " ms of cleanup around the end of the stall: " + stalls().getFirst());
        }
        // 讀完累計、還沒看就被系統換下去，遊戲在那期間又結束了幾幀：沒有清記憶體就是沒有，不能無中生有
        for (int at = 1; at <= 3; at++) {
            pass(1); frame(); calm(70, 16);
            call(bad, 32d);
            interruptedAt(at, () -> { unseen(18); frame(); unseen(60); frame(); unseen(14); });
            require(number(stalls().getFirst(), "count") == 2 && !stalls().getFirst().containsKey("gcMs"), "no cleanup at all, interrupted at " + at + ": " + stalls().getFirst());
        }
        // 開著除錯工具時看的那一眼也一樣：看完累計之後遊戲才回來，又卡了一幀
        pass(1); frame(); calm(70, 16);
        field(MdcProfilerWatch.class, "frameAt").set(watch, 0L);
        unseen(4);
        interruptedAt(2, () -> { frame(); unseen(100); frame(); });
        require(decimal(stalls().getFirst(), "ms") == 100 && !stalls().getFirst().containsKey("gcMs"), "no cleanup at all, back from the debug tool: " + stalls().getFirst());
    }

    private static void coroutines() throws Exception {
        LuaClosure direct = mod("CoMod", "return function(ms) local c = coroutine.create(function() spin(ms) end) coroutine.resume(c) end");
        fresh(); call(direct, 90d); frame(); expect(only(), "mod", "CoMod");
        lua.env.rawset("vanillaSpin", load("C:/pz/media/lua/shared/Util.lua", "return function(ms) spin(ms) end"));
        LuaClosure indirect = mod("CoMod", "return function(ms) local c = coroutine.create(vanillaSpin) coroutine.resume(c, ms) end");
        fresh(); call(indirect, 90d); frame(); expect(only(), "mod", "CoMod");

        // 協程正在讓出（和叫它的那層已經斷開，遊戲還沒換回去）：看不出是誰叫的，不能說是被遊戲叫到的，也不能算成引擎的時間
        lua.env.rawset("lib", mod("LibMod", "return function(f, ms) f(ms) end"));
        var above = field(Coroutine.class, "parent");
        boolean[] first = { true }; // 引擎的 destroy() 先清 parent 再清 thread：只清了第一個的那一刻也算
        lua.env.rawset("yielding", (JavaFunction) (frame, n) -> {
            Coroutine routine = lua.thread.currentCoroutine, parent = routine.getParent();
            if (first[0]) try { above.set(routine, null); } catch (IllegalAccessException e) { throw new AssertionError(e); }
            else routine.destroy();
            pass((Double) frame.get(0));
            routine.resume(parent);
            return 0;
        });
        LuaClosure halfway = mod("CoMod", "return function(ms) local c = coroutine.create(lib) coroutine.resume(c, yielding, ms) end");
        Map<String, Object> view = null;
        for (boolean half : new boolean[] { true, false }) {
            first[0] = half;
            view = minute(() -> call(halfway, 8d));
            require(rows(view, "mods").isEmpty() && decimal(view, "seconds") < 31, "a coroutine on its way out has no caller: " + rows(view, "mods") + " " + view.get("seconds"));
        }
        fresh(); switching(() -> { });

        // 協程一層包一層，包到找不到是誰叫的：說不出是誰，但也不是引擎
        LuaClosure deep = mod("DeepMod", "local function deep(n, ms) if n == 0 then spin(ms) else local c = coroutine.create(deep) coroutine.resume(c, n - 1, ms) end end return function(ms) deep(9, ms) end");
        view = minute(() -> call(deep, 8d));
        require(rows(view, "mods").isEmpty() && decimal(view, "seconds") < 31, "too deep to tell, and not the engine's either: " + rows(view, "mods") + " " + view.get("seconds"));
        fresh(); call(deep, 90d); frame(); expect(only(), "mod", "DeepMod");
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
            create();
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
        fresh(); call(bad, 90d);
        clearAt.set(watch, clock); // 卡到一半按清空：那一幀從清空以前就開始了
        pass(10); frame();
        require(stalls().isEmpty(), "already stuck when it was cleared: " + stalls());
        calm(3, 16); call(bad, 120d); frame(); expect(only(), "mod", "BadMod");
        // 旁觀正在看的時候按清空，緊接著又卡一次：以前的不要，之後的要留著，也不能合成一筆
        fresh(); call(bad, 120d); frame(); calm(3, 16); only();
        interruptedAt(1, () -> { try { clearAt.set(watch, clock); } catch (IllegalAccessException e) { throw new AssertionError(e); } frame(); unseen(200); frame(); });
        stall = only();
        require(decimal(stall, "ms") == 200 && number(stall, "count") == 1, "cleared in the middle of a look: " + stall);
        // 開著除錯工具時正在看，那期間玩家回到遊戲、按清空、又卡一次。離清空前那一次不到一秒、很久，都只留新的
        for (int since : new int[] { 100, 3_000 }) for (int at = 1; at <= 3; at++) {
            fresh(); call(bad, 120d); frame(); calm(3, 16); only();
            field(MdcProfilerWatch.class, "frameAt").set(watch, 0L);
            unseen(since);
            interruptedAt(at, () -> { frame(); unseen(5); try { clearAt.set(watch, clock); } catch (IllegalAccessException e) { throw new AssertionError(e); } unseen(11); frame(); unseen(100); frame(); });
            stall = only();
            require(decimal(stall, "ms") == 100 && number(stall, "count") == 1, "back from the debug tool, cleared, then stuck: " + stall);
        }
        // 剛卡完就開了除錯工具：回到遊戲才收
        fresh(); call(bad, 120d); frame();
        field(MdcProfilerWatch.class, "frameAt").set(watch, 0L);
        pass(100);
        require(((java.util.Collection<?>) peek("stuck")).size() == 1, "nothing is taken while the debug tool is open: " + watch.view(clock));
        frame(); calm(3, 16); expect(only(), "mod", "BadMod");

        // 整理到一半按清空：晚一步放上去的那份有以前的卡頓，不能交出去
        var on = field(MdcProfilerWatch.class, "on");
        fresh(System.nanoTime() - 60_000 * MS); call(bad, 120d); frame(); calm(3, 16);
        clock = System.nanoTime(); frame(); // poll 看的是真的時鐘；跳過去的這一大段沒人看到，不算卡頓
        on.set(null, watch);
        MdcProfilerWatch.poll("view");
        interruptedAt(1, () -> { MdcProfilerWatch.poll("clear"); clock = System.nanoTime() + MS; });
        require(peek("published") != null && list(watch.view(clock)).size() == 1 && !MdcProfilerWatch.poll("view").containsKey("stalls"), "a view from before the clear: " + MdcProfilerWatch.poll("view"));
        watch.look();
        require(list(MdcProfilerWatch.poll("view")).isEmpty(), "the next one is handed out at once: " + MdcProfilerWatch.poll("view"));
        on.set(null, null);
    }

    // ===== 上限、快照 =====

    private static void boundedAndReadOnly() throws Exception {
        fresh();
        for (int i = 0; i < 60; i++) { call(bad, 120d); frame(); calm(70, 16); }
        require(stalls().size() == 50, "newest fifty stalls: " + stalls().size());
        // 一次卡頓裡跑過很多行：總時間還是對，仍指得出是誰；擠掉的加起來比哪一行都多，就不寫是哪一行
        StringBuilder text = new StringBuilder("return function()\n");
        for (int i = 0; i < 600; i++) text.append("spin(4)\n");
        LuaClosure many = mod("LongMod", text.append("end").toString());
        fresh(); call(many); frame();
        Map<String, Object> stall = only();
        expect(stall, "mod", "LongMod");
        require(Math.abs(decimal(stall, "modMs") - 2_400) < 6, "time of lines past the limit still belongs to the mod: " + stall);
        require(!stall.containsKey("line") && !stall.containsKey("spotMs"), "too many lines to say which one: " + stall);
        // 行數滿了以後才出現的 MOD：合計照算，也說得出在哪一行
        fresh(); call(many); call(bad, 6_000d); frame(); stall = only();
        expect(stall, "mod", "BadMod");
        require(number(stall, "line") == 1 && Math.abs(decimal(stall, "modMs") - 6_000) < 6, "a mod that shows up late: " + stall);
        // 同一個 MOD，行數滿了以後才跑到真正久的那一行
        fresh(); call(mod("LongMod", text.toString().replace("end", "spin(3000)\nend"))); frame(); stall = only();
        expect(stall, "mod", "LongMod");
        require(number(stall, "line") == 602 && Math.abs(decimal(stall, "spotMs") - 3_000) < 6, "the long line comes last: " + stall);
        // 最久的那一行跑在最前面：後面一直有新的行，也輪不到它被擠掉
        fresh(); call(mod("LongMod", text.toString().replaceFirst("\n", "\nspin(3000)\n"))); frame(); stall = only();
        require(number(stall, "line") == 2 && Math.abs(decimal(stall, "spotMs") - 3_000) < 6, "the long line comes first: " + stall);
        // 剩下的第二名加上擠掉的可能比第一名多：不指
        var close = new MdcProfilerWatch.Seen();
        close.add(new MdcProfilerWatch.Spot("Mod", "a.lua", 1, ""), 50);
        for (int i = 2; i <= 256; i++) close.add(new MdcProfilerWatch.Spot("Mod", "a.lua", i, ""), 60);
        close.add(new MdcProfilerWatch.Spot("Mod", "a.lua", 257, ""), 100);
        require(MdcProfilerWatch.busiest(close.lines, "Mod", 0, Long::longValue).line() == 257 && MdcProfilerWatch.busiest(close.lines, "Mod", close.lost.get("Mod"), Long::longValue) == null, "another line may have taken 110: " + close.lost);
        // 真正最久的那一行每次都被擠掉、最後又出現一點點：剩下的那幾行都不是它，不能指
        var often = new MdcProfilerWatch.Seen();
        for (int round = 0; round < 40; round++) {
            often.add(new MdcProfilerWatch.Spot("Mod", "a.lua", 1, ""), 5);
            for (int i = 0; i < 300; i++) often.add(new MdcProfilerWatch.Spot("Mod", "a.lua", 10 + round * 300 + i, ""), 6);
        }
        often.add(new MdcProfilerWatch.Spot("Mod", "a.lua", 9, ""), 100);
        require(MdcProfilerWatch.busiest(often.lines, "Mod", often.lost.get("Mod"), Long::longValue) == null, "line 1 took 200, but only 100 of another line is left: " + often.lost);
        var crowd = new MdcProfilerWatch.Seen();
        for (int i = 0; i < 3_000; i++) crowd.add(new MdcProfilerWatch.Spot("Mod" + i % 300, "a.lua", i, ""), 1);
        var twice = new MdcProfilerWatch.Seen();
        twice.addAll(crowd); twice.addAll(crowd);
        require(crowd.lines.size() == 256 && twice.lines.size() <= 256 && twice.mods.size() == 300 && twice.mods.get("Mod7") == 20, "bounded, totals complete: " + twice.lines.size() + " " + twice.mods);
        for (var each : twice.mods.entrySet()) {
            long kept = twice.lines.entrySet().stream().filter(line -> line.getKey().mod().equals(each.getKey())).mapToLong(Map.Entry::getValue).sum();
            require(kept + twice.lost.getOrDefault(each.getKey(), 0L) == each.getValue(), "what was pushed out is remembered: " + each.getKey());
        }
        try { stall.put("kind", "x"); throw new AssertionError("a published stall can be changed"); } catch (UnsupportedOperationException expected) {}
        try { stalls().clear(); throw new AssertionError("a published list can be changed"); } catch (UnsupportedOperationException expected) {}
    }

    private static void engineNames() {
        require("gpu".equals(MdcProfilerWatch.engineAt(stack("java.lang.Object.wait", "zombie.core.SpriteRenderer.waitForReadyState", "zombie.GameWindow.renderInternal"))), "waiting for the renderer");
        require("map".equals(MdcProfilerWatch.engineAt(stack("java.util.HashMap.get", "zombie.iso.IsoChunk.doLoadGridsquare", "zombie.iso.IsoWorld.update"))), "loading the map");
        require("map".equals(MdcProfilerWatch.engineAt(stack("zombie.iso.IsoChunk.LoadOrCreate", "zombie.iso.IsoChunkMap.LoadLeft", "zombie.iso.IsoChunkMap.ProcessChunkPos"))), "loading the map while driving");
        require("IsoChunkMap.Unload".equals(MdcProfilerWatch.engineAt(stack("java.util.HashMap.get", "zombie.iso.IsoChunkMap.Unload", "zombie.iso.IsoCell.update"))), "unloading is not loading");
        require("IsoChunkMap.releaseChunkBeingLoaded".equals(MdcProfilerWatch.engineAt(stack("java.util.HashMap.get", "zombie.iso.IsoChunkMap.releaseChunkBeingLoaded", "zombie.iso.IsoChunkMap.Unload", "zombie.iso.IsoCell.update"))), "nor is letting go of a chunk that was being loaded");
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
        watch.look();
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
        // 尾呼叫會蓋掉原本那支的框：看得到的只有接手的那支（錄製算在原本那支）
        LuaClosure tail = mod("TailMod", "return function(ms) return lib(ms) end");
        view = minute(() -> call(tail, 4d));
        near(perSecond(view, "LibMod"), 250, "a tail call hands the time over");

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
        // 之後一直沒排到、看到的都不能用：一分鐘以前的照樣要過期
        minute(() -> call(bad, 8d));
        for (int i = 0; i < 2_200; i++) { unseen(32); frame(); watch.look(); }
        view = watch.view(clock);
        require(rows(view, "mods").isEmpty() && decimal(view, "seconds") == 0, "nothing seen for over a minute: " + view);

        // 最常停在哪一行，也是最近一分鐘的
        LuaClosure two = mod("TwoLines", "return function(first, second)\nspin(first)\nspin(second)\nend");
        fresh();
        for (int i = 0; i < 6; i++) { call(two, 60d, 0d); calm(10, 16); }
        calm(3_700, 16);
        for (int i = 0; i < 12; i++) { call(two, 0d, 10d); calm(5, 16); }
        require(number(row(watch.view(clock), "TwoLines"), "line") == 3, "a line from over a minute ago is gone: " + row(watch.view(clock), "TwoLines"));
        // 跨過一分鐘的交界也要加在一起：一行兩邊各 50 毫秒，另一行只在其中一邊、70 毫秒
        for (int side = 0; side < 2; side++) {
            fresh();
            long begun = (long) peek("begunAt");
            while (clock < begun + 59_000 * MS) calm(1, 16);
            for (int i = 0; i < 10; i++) {
                if (i == 5) while (clock < begun + 60_050 * MS) calm(1, 16);
                call(two, 10d, i / 5 == side ? 14d : 0d); calm(5, 16);
            }
            require(number(row(watch.view(clock), "TwoLines"), "line") == 2, "one minute, not one per clock minute: " + row(watch.view(clock), "TwoLines"));
        }
        // 跑過很多行：有上限；最久的那一行比擠掉的全部加起來還多才寫，不然不寫
        StringBuilder text = new StringBuilder("return function(ms)\n");
        for (int i = 0; i < 3_000; i++) text.append("spin(5)\n");
        LuaClosure many = mod("ManyLines", text.append("spin(ms)\nend").toString());
        fresh(); call(many, 6_000d); frame();
        require(((Map<?, ?>) peek("lines")).size() == 2_048 && number(row(watch.view(clock), "ManyLines"), "line") == 3_002, "bounded, and the busiest line survives: " + row(watch.view(clock), "ManyLines"));
        fresh(); call(many, 3_000d); frame();
        near(perSecond(watch.view(clock), "ManyLines"), 1_000 * 18_000 / (3_200 + 18_000d), "all of its time is still counted");
        require(!row(watch.view(clock), "ManyLines").containsKey("line") || number(row(watch.view(clock), "ManyLines"), "line") == 0, "too many lines to say which one: " + row(watch.view(clock), "ManyLines"));
        calm(3_800, 16); call(bad, 5d); frame();
        require(((Map<?, ?>) peek("lost")).isEmpty() && number(row(watch.view(clock), "BadMod"), "line") == 1, "lines that were pushed out expire too: " + peek("lost"));

        create();
        frame();
        view = watch.view(clock);
        require(rows(view, "mods").isEmpty() && rows(view, "phases").isEmpty() && decimal(view, "seconds") == 0, "nothing seen yet: " + view);
    }

    /** 看的時機是隨機的：一次只跑一毫秒的 MOD，加起來還是對。 */
    private static void smallOnesStaySmall() {
        loose = true;
        Map<String, Object> view = minute(() -> { call(bad, 1d); call(other, 0.25); });
        loose = false;
        require(Math.abs(perSecond(view, "BadMod") - 62.5) < 6 && Math.abs(perSecond(view, "OtherMod") - 15.6) < 4, "random looks add up to the real time: " + rows(view, "mods"));
    }

    /**
     * 只跑幾微秒的函式：旁觀還在查名字，它就跑完了，最底下那一格換成下一支。時間照樣算它的。
     * 在記名字的那張表動手腳：那一眼第一次問名字時，遊戲那邊整疊都跑完。
     */
    private static void endsWhileReading() throws Exception {
        LuaCallFrame[] frames = lua.thread.currentCoroutine.getCallframeStack();
        boolean[] ending = { false };
        lua.env.rawset("ending", (JavaFunction) (frame, n) -> {
            int top = lua.thread.currentCoroutine.getCallframeTop();
            LuaClosure[] closures = new LuaClosure[top];
            JavaFunction[] functions = new JavaFunction[top];
            for (int i = 0; i < top; i++) { closures[i] = frames[i].closure; functions[i] = frames[i].javaFunction; }
            for (long end = clock + (long) ((Double) frame.get(0) * MS); clock < end; ) {
                clock = Math.min(end, clock + 4 * MS);
                ending[0] = true;
                watch.look();
                for (int i = 0; i < top; i++) { frames[i].closure = closures[i]; frames[i].javaFunction = functions[i]; }
            }
            return 0;
        });
        Runnable over = () -> {
            if (!ending[0]) return;
            ending[0] = false;
            for (int i = 0; i < lua.thread.currentCoroutine.getCallframeTop(); i++) { frames[i].closure = i == 0 ? other : null; frames[i].javaFunction = null; }
        };
        lua.env.rawset("brief", mod("BriefMod", "return function(ms)\n ending(ms) end"));
        lua.env.rawset("util", load("C:/pz/media/lua/shared/Util.lua", "return function(ms) ending(ms) end"));
        LuaClosure one = mod("OneMod", "local function inner(ms) ending(ms) end\nreturn function(ms) inner(ms) end");
        lua.env.rawset("one", one);
        LuaClosure[] calls = {
            one,
            load("C:/pz/media/lua/client/ISUI/ISButton.lua", "return function(ms) util(ms) end"),  // 只有原版
            mod("WrapMod", "return function(ms) util(ms) end"),                                      // MOD 裡面叫原版：算 MOD 的
            load("C:/pz/media/lua/client/ISUI/ISButton.lua", "return function(ms) brief(ms) end"), // 原版裡面叫 MOD：卡的是 MOD，時間算原版這個入口的
            mod("OuterMod", "return function(ms) brief(ms) end"),
            mod("EventMod", "return function(ms) trigger(brief, ms) end"),                           // 經過遊戲叫到的：算那個 MOD 的
            mod("EventMod", "return function(ms) trigger(one, ms) end"),
            mod("EventMod", "return function(ms) trigger(util, ms) end"),                            // 叫到的是原版：時間算原版的，卡的是發起的 MOD
        };
        String[] pays = { "OneMod", null, "WrapMod", null, "OuterMod", "BriefMod", "OneMod", null }; // null＝原版
        String[] stops = { "OneMod", null, "WrapMod", "BriefMod", "BriefMod", "BriefMod", "OneMod", "EventMod" };
        for (int i = 0; i < calls.length; i++) {
            LuaClosure called = calls[i];
            Map<String, Object> view = minute(() -> {
                try { if (!(peek("labels") instanceof Rigged)) field(MdcProfilerWatch.class, "labels").set(watch, new Rigged(over)); }
                catch (Exception e) { throw new AssertionError(e); }
                call(called, 8d);
            });
            String what = "call " + i + " ends while it is being read, still counts, and nobody else pays: " + rows(view, "mods");
            if (pays[i] == null) near(share(view, "vanilla"), 0.5, what);
            else near(perSecond(view, pays[i]), 500, what);
            require(rows(view, "mods").size() == (pays[i] == null ? 0 : 1), what);
            call(called, 90d); frame();
            expect(only(), stops[i] == null ? "vanilla" : "mod", stops[i]);
        }
        // 看的當下已經收掉最底下那一格、上面的還沒清完：沒在跑了，不是看不出是誰
        lua.env.rawset("leaving", (JavaFunction) (frame, n) -> {
            LuaClosure closure = frames[0].closure;
            frames[0].closure = null;
            pass((Double) frame.get(0));
            frames[0].closure = closure;
            return 0;
        });
        LuaClosure leaving = mod("LeaveMod", "local function inner(ms) leaving(ms) end\nreturn function(ms) inner(ms) end");
        Map<String, Object> idle = minute(() -> call(leaving, 8d));
        require(rows(idle, "mods").isEmpty() && decimal(idle, "seconds") > 58, "its call is over: " + rows(idle, "mods") + " " + idle.get("seconds"));
        // 剛進去、行號還是上一支的：認得出是哪支，算在它的第一行
        LuaClosure entering = mod("EnterMod", "\nreturn function(ms)\n skewed(ms) end");
        near(perSecond(minute(() -> call(entering, 8d)), "EnterMod"), 500, "a call that has just begun counts");
        call(entering, 90d); frame();
        Map<String, Object> stall = only();
        expect(stall, "mod", "EnterMod");
        require(number(stall, "line") == 3, "its first line: " + stall);
    }

    /**
     * 真的搶著讀：兩個 MOD 的函式各只跑兩三微秒、輪流被叫，中間空一段；另一條執行緒睡 1 毫秒看一眼（剛睡醒讀得慢，才像真的；一直看不睡就測不出來）。
     * 看到誰的次數要和各自真的跑多久相符：讀完才認的寫法只有兩三成。入口和停在哪要是同一個 MOD 的：兩次呼叫不能混成一次。
     */
    private static void racing() throws Exception {
        String text = "local function a(n) local x = 0 for i = 1, n do x = x + i end return x end\n"
                + "local function b(n) local x = a(n) return x end\nlocal function c(n) local x = b(n) return x end\nreturn function(n) local x = c(n) return x end";
        LuaClosure[] calls = { mod("LeftMod", text), mod("RightMod", text) };
        create();
        var running = MdcProfilerWatch.class.getDeclaredMethod("running");
        running.setAccessible(true);
        AtomicInteger[] seen = { new AtomicInteger(), new AtomicInteger(), new AtomicInteger(), new AtomicInteger() }; // 左、右、沒在跑、混在一起
        AtomicReference<Throwable> broke = new AtomicReference<>();
        Thread looking = new Thread(() -> {
            try {
                while (true) {
                    Thread.sleep(1);
                    if (!(boolean) running.invoke(watch)) continue;
                    var who = (MdcProfilerWatch.Spot) peek("nowEntry");
                    var at = (MdcProfilerWatch.Spot) peek("nowSpot");
                    seen[who == null ? at == null ? 2 : 3 : !who.mod().equals(at.mod()) ? 3 : who.mod().equals("LeftMod") ? 0 : 1].incrementAndGet();
                }
            } catch (InterruptedException e) { // 看夠了
            } catch (Throwable e) { broke.set(e); }
        }, "looking");
        double[] spent = new double[3];
        looking.start();
        try {
            for (long from = System.nanoTime(), at = from; at - from < 3_000 * MS; ) {
                for (int i = 0; i < 3; i++) {
                    if (i < 2) call(calls[i], 100d);
                    else while (System.nanoTime() - at < 4_000) Thread.onSpinWait();
                    long now = System.nanoTime();
                    spent[i] += now - at;
                    at = now;
                }
            }
        } finally {
            looking.interrupt();
            looking.join();
        }
        if (broke.get() != null) throw new AssertionError("the looking thread failed", broke.get());
        double looks = 0, time = spent[0] + spent[1] + spent[2];
        for (AtomicInteger each : seen) looks += each.get();
        String what = "short calls while another thread looks: seen " + java.util.Arrays.toString(seen) + ", spent " + java.util.Arrays.toString(spent);
        for (int i = 0; i < 2; i++) require(seen[i].get() / looks > spent[i] / time * 0.65, what); // 真的比例約 0.8～1：進出函式的那段也算在 spent 裡
        require(looks > 500 && seen[3].get() <= 2, what);
        for (Object layer : (Object[]) peek("layers")) require(field(layer.getClass(), "closure").get(layer) == null, "nothing holds on to the functions it saw");
    }

    private static final class Rigged extends IdentityHashMap<Prototype, String[]> {
        private static final long serialVersionUID = 1;
        private final transient Runnable first;
        Rigged(Runnable first) { this.first = first; }
        @Override public String[] get(Object key) { first.run(); return super.get(key); }
    }

    private static double share(Map<String, Object> view, String what) {
        return rows(view, "phases").stream().filter(each -> each.get("what").equals(what)).mapToDouble(each -> decimal(each, "share")).sum();
    }
    private static void phases() throws Exception {
        Map<String, Object> view = minute(() -> { call(bad, 4d); call(vanilla, 2d); });
        near(share(view, "mod"), 0.25, "mods");
        near(share(view, "vanilla"), 0.125, "vanilla scripts");
        near(share(view, "other"), 0.625, "the rest is the engine"); // 這裡的主執行緒在跑測試，不在遊戲的任何一段
        double all = rows(view, "phases").stream().mapToDouble(each -> decimal(each, "share")).sum();
        require(Math.abs(all - 1) < 1e-9 && rows(view, "phases").getFirst().get("what").equals("other"), "adds up to the whole, most first: " + rows(view, "phases"));

        // 什麼時候去看引擎和有沒有在跑 Lua 無關：不然緊接在 Lua 後面的那一段會被多算
        view = minute(() -> { call(bad, 8d); renderFrameUI(4); waitForReady(4); });
        require(Math.abs(share(view, "ui") - share(view, "gpu")) < 0.15 && share(view, "gpu") > 0.1 && Math.abs(share(view, "ui") + share(view, "gpu") - 0.5) < 0.02, "two engine parts of the same length: " + rows(view, "phases"));

        // 一分鐘以前在做的事也要過期
        minute(() -> waitForReady(16));
        for (int i = 0; i < 3_800; i++) { renderFrameUI(16); frame(); }
        view = watch.view(clock);
        near(share(view, "ui"), 1, "what the engine did over a minute ago is gone: " + rows(view, "phases"));

        // 還沒看過引擎在做什麼：剩下的時間也要有去處，不能只剩 MOD 那一點點、變成「主要是 MOD」
        fresh();
        field(MdcProfilerWatch.class, "lastDoing").set(watch, Long.MAX_VALUE / 2);
        ((Map<?, ?>) peek("engine")).clear();
        for (int i = 0; i < 300; i++) { call(bad, 1d); pass(15); frame(); }
        view = watch.view(clock);
        require(share(view, "other") > 0.9 && Math.abs(share(view, "other") + share(view, "mod") - 1) < 1e-9 && rows(view, "phases").getFirst().get("what").equals("other"), "the engine's share is never dropped: " + rows(view, "phases"));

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
        // 一連壞 199 眼又好，不停；一連 200 眼就停。好的一眼看三次時鐘、壞的看一次，數得準
        MdcProfilerWatch.poll("on");
        MdcProfiler.frame();
        AtomicInteger looks = new AtomicInteger();
        current().clock = () -> {
            int n = looks.incrementAndGet();
            if (n > 404 || n % 202 != 0 && n % 202 < 200) throw new IllegalStateException("bad look " + n);
            return System.nanoTime();
        };
        await(() -> "failed".equals(MdcProfilerWatch.poll("on").get("code")), "two hundred bad looks in a row");
        require(looks.get() == 604 && MdcProfilerWatch.poll("on").get("error").toString().contains("bad look 604"), "exactly two hundred in a row: " + looks + " " + MdcProfilerWatch.poll("on"));
        // 旁觀的執行緒被別人打斷：也要說停了，不能悄悄不見
        MdcProfiler.onLuaReset();
        MdcProfilerWatch.poll("on");
        await(() -> threads() == 1, "only the new watcher is left");
        Thread.getAllStackTraces().keySet().stream().filter(each -> each.getName().equals("MdcProfiler-watch")).forEach(Thread::interrupt);
        await(() -> "failed".equals(MdcProfilerWatch.poll("on").get("code")), "an interrupted watcher says so");
        MdcProfiler.onLuaReset();

        MdcProfilerWatch.poll("on");
        MdcProfiler.frame();
        MdcProfilerWatch broken = current();
        KahluaThread unreadable = new KahluaThread(System.out, J2SEPlatform.getInstance(), lua.env);
        unreadable.currentCoroutine = new Coroutine();
        field(Coroutine.class, "callFrameStack").set(unreadable.currentCoroutine, null);
        // 錄到一半，每一眼都壞：旁觀自己停，遊戲照樣一幀一幀走，錄製一筆不少
        LuaClosure probe = lua.compile("/mods/Probe/42/media/lua/client/ok.lua", "return 1");
        start(300, "");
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
        for (Object each : ((Map<?, ?>) field(MdcProfilerWatch.class, "lines").get(real)).keySet()) spots.add((MdcProfilerWatch.Spot) each);
        require(spots.stream().map(MdcProfilerWatch.Spot::mod).distinct().count() >= 20, "saw many different functions: " + spots.size());
        for (var spot : spots) {
            require(spot.mod().startsWith("Many"), "only the test mods ran: " + spot);
            int first = Integer.parseInt(spot.mod().substring(4)) * 50 + 1;
            require(spot.line() >= first && spot.line() <= first + 2, "a line of that very file: " + spot);
        }
    }

    /** 兩個 MOD 輪流卡住遊戲，六次：一次一筆，不重複不漏，指名的都要指對；看到不到一半的只准說無法判定。 */
    private static void realStalls() throws Exception {
        LuaClosure[] who = { real("StallA", 1), real("StallB", 1) };
        MdcProfilerWatch.poll("on");
        field(MdcProfilerWatch.class, "warm").set(current(), 1_000);
        MdcProfiler.frame();
        List<Long> began = new ArrayList<>();
        List<Boolean> clean = new ArrayList<>(); // 電腦太忙，接下來那一秒裡自己又停了一下：會和這一次合在一起，不算在六次裡
        long giveUp = System.nanoTime() + 120_000 * MS;
        for (int i = 0; clean.stream().filter(each -> each).count() < 6; i++) {
            began.add(System.currentTimeMillis());
            for (long end = System.nanoTime() + 120 * MS; System.nanoTime() < end; ) call(who[i % 2]);
            MdcProfiler.frame();
            boolean smooth = true;
            for (long since = System.nanoTime(), last = since; last - since < 1_100 * MS; ) {
                call(quiet); Thread.sleep(4); MdcProfiler.frame();
                long now = System.nanoTime();
                if (now - last > 40 * MS) { smooth = false; since = now; }
                last = now;
                require(now < giveUp, "this computer is too busy to test with");
            }
            clean.add(smooth);
        }
        MdcProfilerWatch.poll("view");
        await(() -> MdcProfilerWatch.poll("view").containsKey("stalls"), "a view");
        List<Map<String, Object>> found = list(MdcProfilerWatch.poll("view"));
        Map<String, Integer> verdicts = match(found, began, clean);
        require(verdicts.getOrDefault("mod", 0) > 0, "at least one of six was named: " + found);
        // 核對本身也要驗：同一筆列兩次、多一筆、兩幀記成一次、指錯、沒看夠卻指名，都要認得出來
        Map<String, Object> good = null;
        for (int i = 0; i < began.size(); i++)
            for (var each : found) if (clean.get(i) && each.get("kind").equals("mod") && Math.abs(number(each, "at") - began.get(i)) <= 60) good = each;
        for (var wrong : List.<Map<String, Object>>of(Map.of(), Map.of("at", began.getFirst() - 5_000), Map.of("count", 2), Map.of("mod", "WrongMod"), Map.of("seenMs", 40d))) {
            require(!fits(instead(found, wrong.isEmpty() || wrong.containsKey("at") ? null : good, like(good, wrong)), began, clean), "the comparison itself misses " + wrong);
        }
        List<Long> later = new ArrayList<>(began);
        List<Boolean> disturbed = new ArrayList<>(clean);
        later.add(began.getLast() + 60_000);
        disturbed.add(false);
        String running = began.size() % 2 == 0 ? "StallA" : "StallB";
        // 剛好看到一半、那一半都是 MOD：說不出是誰才對。看到四分之三就該說得出來、MOD 不可能比看到的還久、也不能帶任何一個指名的欄位；受干擾的那一段也一樣
        Map<String, Object> half = like(good, Map.of("kind", "unknown", "ms", 120d, "seenMs", 60d, "modMs", 60d));
        half.keySet().removeAll(NAMES);
        for (var change : List.<Map<String, Object>>of(Map.of(),
                Map.of("seenMs", 90d), Map.of("modMs", 61d), Map.of("seenMs", 40d, "modMs", 80d), Map.of("seenMs", 59d),
                Map.of("mod", running), Map.of("file", "a.lua"), Map.of("line", 1), Map.of("name", "f"), Map.of("spotMs", 60d), Map.of("who", List.of()))) {
            Map<String, Object> each = like(half, change);
            require(fits(instead(found, good, each), began, clean) == change.isEmpty(), "the comparison itself: " + each);
            require(fits(instead(found, null, like(each, Map.of("at", later.getLast()))), later, disturbed) == change.isEmpty(), "the comparison itself, while the computer was disturbed: " + each);
        }
        // 受干擾的那一段：幾筆都可以，提到沒在跑的不行
        for (String name : new String[] { running, "QuietMod", "WrongMod" }) for (boolean several : new boolean[] { false, true }) {
            List<Map<String, Object>> changed = new ArrayList<>(found);
            for (int i = 0; i < 2; i++) {
                Map<String, Object> each = like(good, Map.of("at", later.getLast() + 300 * i, "mod", name));
                if (several) {
                    each.keySet().removeAll(NAMES);
                    each.putAll(Map.of("kind", "several", "who", List.of(Map.of("mod", running, "ms", 50d), Map.of("mod", name, "ms", 40d))));
                }
                changed.add(each);
            }
            require(fits(changed, later, disturbed) == !name.equals("WrongMod"), "named while the computer was disturbed: " + changed);
        }
        MdcProfiler.onLuaReset();
        await(() -> threads() == 0, "watcher thread exit");
    }

    /** 指名的時候才會有的欄位；無法判定的一個都不能有。 */
    private static final List<String> NAMES = List.of("mod", "file", "line", "name", "spotMs", "who");
    /** 這一筆提到的每一個 MOD。 */
    private static List<Object> named(Map<String, Object> stall) {
        List<Object> names = new ArrayList<>();
        if (stall.containsKey("mod")) names.add(stall.get("mod"));
        if (stall.containsKey("who")) for (var each : rows(stall, "who")) names.add(each.get("mod"));
        return names;
    }
    private static Map<String, Object> like(Map<String, Object> stall, Map<String, Object> changes) {
        Map<String, Object> copy = new java.util.HashMap<>(stall);
        copy.putAll(changes);
        return copy;
    }
    private static List<Map<String, Object>> instead(List<Map<String, Object>> found, Map<String, Object> gone, Map<String, Object> added) {
        List<Map<String, Object>> changed = new ArrayList<>(found);
        changed.remove(gone);
        changed.add(added);
        return changed;
    }
    /** 看到一半以上。 */
    private static boolean seen(Map<String, Object> stall) { return decimal(stall, "seenMs") * 2 > decimal(stall, "ms"); }
    private static boolean fits(List<Map<String, Object>> found, List<Long> began, List<Boolean> clean) {
        try { match(found, began, clean); return true; } catch (AssertionError e) { return false; }
    }

    /** 一次一筆，逐筆劃掉，最後不能剩；回各種判斷各幾次。受干擾的那幾次說不準有幾筆，但提到的只能是那時真的在跑的。 */
    private static Map<String, Integer> match(List<Map<String, Object>> found, List<Long> began, List<Boolean> clean) {
        List<Map<String, Object>> rest = new ArrayList<>(found);
        Map<String, Integer> verdicts = new java.util.TreeMap<>();
        for (var each : found)
            require(!each.get("kind").equals("unknown") || java.util.Collections.disjoint(each.keySet(), NAMES)
                    && decimal(each, "modMs") <= decimal(each, "seenMs") && (!seen(each) || decimal(each, "modMs") * 2 < decimal(each, "ms")), "could not tell, yet names somebody or saw enough to: " + each);
        for (int i = 0; i < began.size(); i++) {
            long at = began.get(i), next = i + 1 < began.size() ? began.get(i + 1) : Long.MAX_VALUE;
            String who = i % 2 == 0 ? "StallA" : "StallB";
            if (!clean.get(i)) {
                var during = rest.stream().filter(each -> number(each, "at") >= at - 60 && number(each, "at") < next - 60).toList();
                for (var each : during) require(List.of(who, "QuietMod").containsAll(named(each)), "somebody who was not running: " + each);
                rest.removeAll(during);
                continue;
            }
            var mine = rest.stream().filter(each -> Math.abs(number(each, "at") - at) <= 60).toList();
            require(mine.size() == 1, "stall " + i + " is listed once: " + mine + " of " + found);
            Map<String, Object> stall = mine.getFirst();
            rest.remove(stall);
            require(number(stall, "count") == 1, "one frame, counted once: " + stall);
            String kind = (String) stall.get("kind");
            verdicts.merge(kind, 1, Integer::sum);
            if (seen(stall) && kind.equals("mod")) expect(stall, "mod", who);
            else require(kind.equals("unknown"), "not seen well enough to name anyone: " + stall);
        }
        require(rest.isEmpty(), "nothing else was listed: " + rest);
        return verdicts;
    }

    /** 一次重載：整個 Lua 環境換新，舊的只留弱參照。旁觀有認識到那支程式才回 true（電腦太忙時可能一眼都沒排到）。 */
    private static boolean reload(int i, List<WeakReference<?>> old) throws Exception {
        lua = context();
        MdcProfilerWatch.poll("on");
        MdcProfiler.frame();
        LuaClosure reloaded = real("Reload" + i, 1);
        for (long end = System.nanoTime() + 40 * MS; System.nanoTime() < end; ) call(reloaded);
        MdcProfiler.frame();
        MdcProfilerWatch watched = current();
        MdcProfiler.onLuaReset();
        await(() -> threads() == 0, "watcher thread exit after reload");
        for (Object each : List.of(reloaded.prototype, reloaded, lua.env, lua.thread)) old.add(new WeakReference<>(each));
        return ((Map<?, ?>) field(MdcProfilerWatch.class, "labels").get(watched)).containsKey(reloaded.prototype);
    }
    /** 重載二十次：每一次的舊程式旁觀都認識過，丟掉之後一支都不留。 */
    private static void unloadedLuaIsCollected() throws Exception {
        List<WeakReference<?>> old = new ArrayList<>();
        int known = 0, tries = 0;
        for (; known < 20 && tries < 60; tries++) if (reload(tries, old)) known++;
        require(known == 20, "the watcher knew the programs before they went away: " + known + " of " + tries);
        state(null);
        lua = null; bad = other = quiet = vanilla = null; watch = null; // 測試自己手上的也放掉
        LuaManager.thread = null; LuaManager.env = null; LuaManager.caller = null;
        await(() -> { System.gc(); return old.stream().allMatch(each -> each.get() == null); }, "old Lua programs to be collected");
    }
}
