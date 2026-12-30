package zombie.mdc;

import java.lang.invoke.VarHandle;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.LongSupplier;
import java.util.function.ToLongFunction;
import java.util.regex.Pattern;

import se.krka.kahlua.vm.Coroutine;
import se.krka.kahlua.vm.JavaFunction;
import se.krka.kahlua.vm.KahluaThread;
import se.krka.kahlua.vm.LuaCallFrame;
import se.krka.kahlua.vm.LuaClosure;
import se.krka.kahlua.vm.Prototype;
import zombie.GameWindow;
import zombie.Lua.LuaManager;
import zombie.core.PerformanceSettings;
import zombie.gameStates.IngameState;
import zombie.gameStates.MainScreenState;
import zombie.network.GameServer;
import zombie.ui.UIManager;

/**
 * 平常就在看，不用先按錄製：另一條執行緒每 3～5 毫秒看一眼遊戲主執行緒正在跑哪支 Lua，答「剛才卡的那一下是誰」「最近一分鐘誰最吃」。
 * 不掛在 Lua 呼叫上，遊戲主執行緒也永遠不等它：主執行緒只寫每幀的時間，這條只讀。看到的是抽樣，不是計時。
 * 一局一份：回主選單、Lua 重載就整份丟掉，才不會留住舊存檔的 Lua 程式。會長大的東西都有上限。
 */
final class MdcProfilerWatch implements Runnable {
    private static final long MS = 1_000_000L;
    private static final long STALL = 50 * MS, HOLE = 20 * MS, LONG = 5_000 * MS, WAVE = 1_000 * MS, ENGINE_FROM = 35 * MS;
    private static final long SECOND = 1_000 * MS, VIEWING = 1_500 * MS, DOING = 250 * MS;
    private static final int WARM_FRAMES = 120, KEEP = 50, MAX_SPOTS = 256, MAX_LINES = 2048, MAX_LABELS = 4096, MAX_BAD = 200, MAX_HOPS = 8, SECONDS = 60;
    private static final String VANILLA = "vanilla", SELF = "MinidoracatDevProfilerFor42", UI_LIBRARY = "MinidoracatUIFor42"; // MOD 的資料夾名
    private static final Map<String, Object> LOOKING = Map.of("ok", true, "code", "looking");

    /** 只由遊戲主執行緒換。 */
    private static volatile MdcProfilerWatch on;

    // ===== 遊戲主執行緒寫，旁觀執行緒讀 =====
    private volatile long frameAt;               // 這一幀從什麼時候開始；0＝不在遊戲畫面
    private volatile long typical = 16 * MS;     // 平常一幀多長
    private final ConcurrentLinkedQueue<long[]> stuck = new ConcurrentLinkedQueue<>(); // 卡住的幀 {從什麼時候開始, 多長}；每一眼都拿空
    private volatile long viewedAt = Long.MIN_VALUE / 2, clearAt = Long.MIN_VALUE / 2, begunAt;
    private int warm;
    private boolean entered;                     // 進過遊戲了

    // ===== 旁觀執行緒寫 =====
    private volatile Published published;
    private volatile String failure;
    private final Map<Prototype, String[]> labels = new IdentityHashMap<>();
    private final ArrayDeque<Stall> stalls = new ArrayDeque<>();
    private final Seen frame = new Seen();       // 目前這一幀看到的
    private final Set<Long> debugged = new HashSet<>(); // 停在 Lua 除錯器裡過的幀（幾點開始的）；收過就清掉
    private long frameStart, lastLook, lastBegan, lastEngine, cleared = clearAt; // lastLook＝上一眼讀完，lastBegan＝上一眼開始讀
    LongSupplier clock = System::nanoTime;       // 測試換成自己撥的
    private long gcFrame, gcLast = -1, gcAt;     // 清記憶體停住遊戲：確定在這一幀裡的、上一眼看到的累計（毫秒）與那時幾點
    private List<GarbageCollectorMXBean> collectors;
    private int engineLooks, random = 724, kept;
    private Spot lastSpot;                       // 上一眼：最裡面的 MOD 函式；一支都沒有就是最裡面的原版函式；沒在跑 Lua 是 null
    private Spot entry;                          // 上一眼：被遊戲叫到的那支是誰的，和它自己最裡面的一行
    private Spot nowSpot, nowEntry;              // 正在看的這一眼；整眼都算數才換上去
    private final Spot[] chain = new Spot[16];   // 這一眼：每個來源最裡面的一行，由裡到外
    private int sources;                         // 這一眼看到幾個來源
    private Layer[] layers = {};                 // 這一眼抄下來的呼叫堆疊，由裡到外

    // 最近一分鐘：看到多久、每個 MOD 多久、各行多久、引擎在做什麼（幾次）
    private final Minute seen = new Minute();
    private final Map<String, Minute> owners = new HashMap<>(), engine = new HashMap<>();
    private final Map<Spot, Minute> lines = new HashMap<>();
    private final Map<String, Minute> lost = new HashMap<>(); // 每個 MOD 被擠掉的那些行，合計
    private int second = -1;
    private long lastDoing;

    /** 一支 Lua 函式跑到的那一行。原版檔案只留檔名：它的路徑是玩家電腦上的資料夾。 */
    record Spot(String mod, String file, int line, String name) {}
    /** 抄下來的一層：哪支函式、跑到哪、是不是被遊戲叫到的。 */
    private static final class Layer {
        private LuaClosure closure;
        private JavaFunction by;
        private Prototype prototype;
        private int pc;
        private boolean entered;

        /** 抄完才判斷：被遊戲叫到的（Lua 自己的 pcall 之類不算）。函式不留著：它抓著的東西會跟著放不掉。 */
        void settle() {
            prototype = closure.prototype;
            entered = by != null && !by.getClass().getName().startsWith("se.krka.kahlua.stdlib.");
            closure = null;
            by = null;
        }
    }
    private static final JavaFunction GAME = (frame, n) -> 0; // 最底下那支：就是遊戲叫的
    /** clear＝整理時認的是哪一次清空：和現在的不同就不能交出去。 */
    private record Published(long at, long clear, Map<String, Object> view) {}

    /** 最近一分鐘的一筆：一格一秒，六十格輪流用。 */
    private static final class Minute {
        private final long[] each = new long[SECONDS];
        long sum;
        void add(int slot, long n) { each[slot] += n; sum += n; }
        void addAll(Minute other) { for (int slot = 0; slot < SECONDS; slot++) add(slot, other.each[slot]); }
        /** 這一格過期了；回 true＝整分鐘都沒有了。 */
        boolean drop(int slot) { sum -= each[slot]; each[slot] = 0; return sum == 0; }
    }

    /** 行數有上限：滿了就讓最少的那行出去，回被擠掉的那一筆（沒有就是 null）。 */
    private static <V> Map.Entry<Spot, V> room(Map<Spot, V> lines, Spot spot, int most, ToLongFunction<V> size) {
        if (lines.size() < most || lines.containsKey(spot)) return null;
        Map.Entry<Spot, V> least = Collections.min(lines.entrySet(), Comparator.comparingLong(each -> size.applyAsLong(each.getValue())));
        lines.remove(least.getKey());
        return least;
    }

    /** 這個 MOD 最常停在哪一行。被擠掉的（lost）全算給第二名就會翻盤時回 null：說不出是哪一行。 */
    static <V> Spot busiest(Map<Spot, V> lines, String mod, long lost, ToLongFunction<V> size) {
        Spot top = null;
        long most = 0, next = 0;
        for (var each : lines.entrySet()) {
            if (!each.getKey().mod.equals(mod)) continue;
            long ns = size.applyAsLong(each.getValue());
            if (ns > most) { next = most; most = ns; top = each.getKey(); }
            else next = Math.max(next, ns);
        }
        return lost > 0 && lost + next > most ? null : top;
    }

    /** 一段時間裡看到的：哪一行跑了多久、不在跑 Lua 時引擎在做什麼（看到幾次）、多久沒看到。 */
    static final class Seen {
        final Map<String, Long> mods = new HashMap<>(); // 每個 MOD 合計
        final Map<Spot, Long> lines = new HashMap<>();
        final Map<String, Long> lost = new HashMap<>(); // 每個 MOD 被擠掉的那些行，合計
        final Map<String, Integer> engine = new HashMap<>();
        long hole;

        void add(Spot spot, long ns) {
            mods.merge(spot.mod, ns, Long::sum);
            line(spot, ns);
        }
        private void line(Spot spot, long ns) {
            Map.Entry<Spot, Long> out = room(lines, spot, MAX_SPOTS, Long::longValue);
            if (out != null) lost.merge(out.getKey().mod, out.getValue(), Long::sum);
            lines.merge(spot, ns, Long::sum);
        }
        void addAll(Seen other) {
            other.mods.forEach((mod, ns) -> mods.merge(mod, ns, Long::sum));
            other.lines.forEach(this::line);
            other.lost.forEach((mod, ns) -> lost.merge(mod, ns, Long::sum));
            other.engine.forEach((what, n) -> { if (engine.size() < MAX_SPOTS || engine.containsKey(what)) engine.merge(what, n, Integer::sum); });
            hole += other.hole;
        }
        void clear() { mods.clear(); lines.clear(); lost.clear(); engine.clear(); hole = 0; }
    }

    /** 相隔不到一秒的卡頓合成一次。 */
    private static final class Stall {
        long at, first, end, worst, total, gc;
        int id, count;
        final Seen seen = new Seen();
    }

    // ===== 遊戲主執行緒叫的 =====

    /**
     * 給 Lua 的。第一次叫就開始看（"on"）；"view"＝總覽頁開著，要拿看到的東西（每秒來一次）；"clear"＝前面的卡頓不要了。
     * 整理快照是旁觀執行緒的事，這裡只拿現成的；剛打開或剛清空時還沒有，下一眼就會整理，隔幾十毫秒再問就有。
     */
    static Map<String, Object> poll(String want) {
        if (GameServer.server) return Map.of("ok", false, "code", "client-only", "error", "The background watch only runs on the client.");
        MdcProfilerWatch watch = on;
        if (watch == null) {
            on = watch = new MdcProfilerWatch();
            try {
                Thread thread = new Thread(watch, "MdcProfiler-watch");
                thread.setDaemon(true);
                thread.setPriority(Thread.MAX_PRIORITY); // 核心被占滿時也要準時醒：晚醒的話，醒來多半是主執行緒閒下來的時候，忙的那段就會少算
                thread.start();
            } catch (Throwable e) { watch.fail(e); }
        }
        if (watch.failure != null) return Map.of("ok", false, "code", "failed", "error", watch.failure);
        long now = System.nanoTime();
        if ("clear".equals(want)) watch.clearAt = now;
        if (!"view".equals(want)) return LOOKING;
        watch.viewedAt = now;
        Published latest = watch.published;
        return latest == null || latest.clear != watch.clearAt || now - latest.at > VIEWING ? LOOKING : latest.view;
    }

    /** 每幀開頭一次。自己出錯只停旁觀，不影響遊戲和錄製；停了就這一局都不再看，下一局重新開始。 */
    static void frame() {
        MdcProfilerWatch watch = on;
        if (watch == null) return;
        try {
            if (GameWindow.states.current instanceof IngameState) {
                watch.entered = true;
                if (watch.failure == null) watch.mark(System.nanoTime());
            } else if (watch.entered) { // 還沒進去（讀檔中）就等著
                if (GameWindow.states.current instanceof MainScreenState) on = null; // 離開遊戲了
                else watch.frameAt = 0; // 遊戲裡開了除錯工具：這段不看，回來接著看
            }
        } catch (Throwable e) { watch.fail(e); }
    }

    /** Lua 重載：舊的程式都不要了。 */
    static void drop() { on = null; }

    /**
     * 上一幀從 frameAt 到 now。50 毫秒以上、而且明顯比平常久才算卡：鎖 20 幀、電腦本來就慢的不會每一幀都算。
     * 剛開始的 120 幀只用來認識平常有多久。
     */
    void mark(long now) {
        long start = frameAt, gap = now - start, usual = typical;
        if (start == 0) {
            if (begunAt == 0) begunAt = now;
        } else {
            if (warm < WARM_FRAMES) warm++;
            else if (gap >= STALL && gap >= usual * 5 / 2 && gap >= capped()) stuck.add(new long[] { start, gap });
            typical = usual + (gap > usual ? usual >> 5 : -(usual >> 5)); // 每幀往中位數靠 3%，一次大卡頓拉不動它
        }
        frameAt = now;
    }

    /** 玩家設了幀數上限時，一幀本來就該那麼久：超過 1.5 倍才算。只有可疑的那幾幀才會走到這裡。 */
    private static long capped() {
        return PerformanceSettings.instance.isFramerateUncapped() ? 0 : 1_500 * MS / Math.max(1, PerformanceSettings.getLockFPS());
    }

    // ===== 旁觀執行緒 =====

    @Override public void run() {
        int bad = 0;
        while (on == this && failure == null) {
            try {
                look();
                bad = 0;
            } catch (RuntimeException e) { // 看的當下遊戲正在換函式：這一眼不算
                if (++bad >= MAX_BAD) fail(e);
            } catch (Throwable e) { fail(e); }
            try {
                random = random * 1103515245 + 12345; // 間隔不固定，才不會每次都剛好看到一幀裡的同一段
                Thread.sleep(3 + (random >>> 16) % 3);
            } catch (InterruptedException e) { fail(e); } // 沒人看了就要說，不然卡住的幀會一直排著等
        }
    }

    private void fail(Throwable error) {
        failure = MdcProfiler.brief(error);
        System.err.println("[MinidoracatDevProfiler] watch stopped: " + failure);
    }

    /**
     * 看一眼。從上一眼（或這一幀開頭）到現在的時間，算在這一眼看到的那支頭上；隔太久沒看到的不猜。
     * 讀到一半被系統換下去時，看到的是換下去之前的事：隔多久從上一眼「開始讀」算到這一眼「讀完」，那段就會變成沒看到，不會算到別人頭上。
     * 看到一半換了一幀或換了協程、讀到一半出錯，這一眼就當沒看，什麼都不改：時間、結束的幀都留給下一眼。
     */
    void look() {
        long start = frameAt; // 先讀它再看清空和卡頓紀錄：上一幀要是卡了，這時一定寫好了
        if (start == 0) return; // 開著除錯工具：結束的幀等回到遊戲再收，那時才分得出是清空之前還是之後的
        boolean paused = paused(start);
        long clear = clearAt, gcBefore = clock.getAsLong(), gc = gcTotal(), began = clock.getAsLong();
        StackTraceElement[] stack = null;
        long now = began;
        boolean due = false, doing = false, slow = false;
        if (!paused) try {
            if (!running()) return;
            now = clock.getAsLong();
            due = now - lastDoing >= DOING;
            doing = due && nowSpot == null; // 時間到剛好在跑 Lua 就跳過這次，不順延：順延會偏向排在 Lua 後面的那段
            slow = nowSpot == null && (start != frameStart || engineLooks < 10) && now - lastEngine >= 8 * MS && now - start > Math.max(ENGINE_FROM, typical * 3 / 2);
            if (doing || slow) stack = GameWindow.gameThread.getStackTrace(); // 要停住主執行緒一下，所以少拿
        } finally { paused = paused(start); } // 看到一半才停進去的；這一眼作廢也要記得
        if (frameAt != start) return;
        // 從這裡起這一眼算數。先收結束的幀：它們最後那一段和這一眼用同一個時間判斷隔了多久
        if (clear != cleared) {
            cleared = clear;
            stalls.clear();
        }
        long from = gcAt, cleaning = gcLast < 0 ? 0 : (gc - gcLast) * MS; // from 到 began 清記憶體停了多久
        gcAt = gcBefore;
        gcLast = gc;
        for (long[] one = stuck.peek(); one != null && one[0] < start; one = stuck.peek()) {
            stuck.poll();
            if (one[0] >= clear) keep(one[0], one[1], now, surely(cleaning, one[0], one[0] + one[1], from, began)); // 按下清空那一幀和它以前的都不要
            frame.clear();
            frameStart = 0;
        }
        if (start != frameStart) {
            frame.clear();
            frameStart = start;
            engineLooks = 0;
            debugged.removeIf(each -> each < start);
            gcFrame = 0;
        }
        gcFrame += surely(cleaning, start, began, from, began);
        if (paused) { // 停住的時間誰都不算
            lastLook = lastBegan = now;
            return;
        }
        long since = now - lastLook, gap = Math.min(since, now - start);
        boolean blind = now - lastBegan > HOLE; // 看兩眼的間隔，不是這一幀裡的那一段：跨兩幀的空窗，兩邊都算沒看到（另一半在 keep）
        lastLook = now;
        lastBegan = began;
        lastSpot = nowSpot;
        entry = nowEntry;
        if (due) lastDoing = now;
        if (blind) frame.hole += gap;
        else if (lastSpot != null) frame.add(lastSpot, gap);
        if (slow) {
            engineLooks++;
            lastEngine = now;
            frame.engine.merge(engineAt(stack), 1, Integer::sum);
        }
        turn(now);
        // 不在每幀開頭切斷：不然排在一幀最前面的那幾支會被少算。看得到 Lua、認不出是誰叫的，也算沒看到：不能當成引擎的時間
        if (!blind && (lastSpot == null || entry != null)) count(since, doing ? phaseAt(stack) : null);
        Published latest = published;
        if (now - viewedAt < VIEWING && (latest == null || latest.clear != clear || now - latest.at >= 900 * MS)) published = new Published(now, clear, view(now));
    }

    /** 現在停在 Lua 除錯器裡（開發者自己停的）。讀完還是同一幀才算，不然停住的可能是下一幀；確定了就先記下這一幀，這一眼後來作廢也不會忘。 */
    private boolean paused(long start) {
        boolean paused = LuaManager.debugthread != null && UIManager.defaultthread == LuaManager.debugthread;
        VarHandle.loadLoadFence();
        if (!paused || frameAt != start) return false;
        debugged.add(start);
        return true;
    }

    /** from 到 to 之間停了 paused，確定落在 start～end 裡的有多少（end 不會晚於 to）：這一段以外放得下的都先當成是別幀的。 */
    private static long surely(long paused, long start, long end, long from, long to) {
        return Math.max(0, paused - (to - from) + Math.max(0, end - Math.max(start, from)));
    }

    /** 最近一分鐘換到現在這一秒，過期的清掉。沒看到東西時也要換：不然一分鐘以前的會一直當成最近。 */
    private void turn(long now) {
        int at = (int) ((now - begunAt) / SECOND);
        for (int s = Math.max(second + 1, at - SECONDS + 1); s <= at; s++) {
            int slot = s % SECONDS;
            seen.drop(slot);
            owners.values().removeIf(each -> each.drop(slot));
            engine.values().removeIf(each -> each.drop(slot));
            lines.values().removeIf(each -> each.drop(slot));
            lost.values().removeIf(each -> each.drop(slot));
        }
        second = at;
    }

    /**
     * 最近一分鐘的帳：從上一眼到這一眼的時間，算給被遊戲叫到的那支（和錄製的「自身」同一種算法），不是最裡面那支：
     * 不然常被別的 MOD 呼叫的共用模組會被放大。那支停在哪一行也記下來，說得出每個 MOD 最常停在哪。
     */
    private void count(long gap, String phase) {
        int slot = second % SECONDS;
        seen.add(slot, gap);
        if (phase != null) engine.computeIfAbsent(phase, x -> new Minute()).add(slot, 1);
        if (entry == null) return;
        // 總覽頁開著的時候，介面庫主要是在畫這一頁：算分析器自己的
        String who = entry.mod.equals(UI_LIBRARY) && lastLook - viewedAt < VIEWING ? SELF : entry.mod;
        owners.computeIfAbsent(who, x -> new Minute()).add(slot, gap);
        if (who.equals(SELF)) return;
        Map.Entry<Spot, Minute> out = room(lines, entry, MAX_LINES, each -> each.sum);
        if (out != null) lost.computeIfAbsent(out.getKey().mod, x -> new Minute()).addAll(out.getValue());
        lines.computeIfAbsent(entry, x -> new Minute()).add(slot, gap);
    }

    /**
     * 現在跑到哪一行，寫進 nowSpot 與 nowEntry；看的當下換了協程就回 false。有沒有換一幀由 look 核對。
     * 「現在」是讀到最底下那一格的那一刻：在跑哪支（或沒在跑 Lua）只看那一次。很多 MOD 函式只跑幾微秒，全部讀完才認的話，短的那時已經跑完，會被當成沒在跑。
     * 接著由上往下把整疊抄下來，抄完才判斷、才查名字（都慢得多）。主執行緒不會停下來等，所以每一層抄完再核對一次：那一層換了人就跳過；最底下那支跑完了就不再抄，再抄可能是下一支的。
     * Lua 的尾呼叫（return f()）會用 f 蓋掉原本那支的框，這時看得到的只有 f：時間算 f 的，和錄製算在原本那支不同。
     */
    private boolean running() {
        nowSpot = nowEntry = null;
        KahluaThread lua = LuaManager.thread;
        if (lua == null || lua.debugOwnerThread != null && lua.debugOwnerThread != GameWindow.gameThread) return true; // 別條執行緒在跑 Lua：主執行緒沒在跑
        Coroutine first = lua.currentCoroutine, routine = first;
        LuaCallFrame bottom = first == null ? null : first.getCallframeStack()[0];
        LuaClosure root = bottom == null ? null : bottom.closure; // 跑完就清成 null
        int rootPc = 0, depth = 0;
        boolean byGame = false; // 最底下就是被遊戲叫到的；不是的話（協程、Java 函式）照一般的抄
        if (root != null) {
            rootPc = bottom.pc;
            byGame = !bottom.canYield;
            VarHandle.loadLoadFence();
            if (bottom.closure != root) return false; // 讀這幾樣的當下剛好換人：行號可能是下一支的
        } else if (first == null || first.getParent() == null && (bottom == null || bottom.javaFunction == null)) routine = null; // 沒在跑 Lua：不用往上讀，後來才開始的不算
        copying:
        for (int hop = 0; routine != null && hop < MAX_HOPS; hop++, routine = routine.getParent()) { // 協程抄完接著抄叫它的那一層
            LuaCallFrame[] stack = routine.getCallframeStack();
            for (int i = Math.min(routine.getCallframeTop(), stack.length) - 1; i >= (byGame ? 1 : 0); i--) {
                LuaCallFrame at = stack[i], below = i == 0 ? null : stack[i - 1];
                LuaClosure closure = at == null ? null : at.closure;
                if (closure == null) continue;
                int pc = at.pc;
                // 底下是 Java 就是它叫的；協程最底下那支（可以讓出的）要往叫它的那一層找，它正在讓出、和那一層斷開時就找不到
                JavaFunction by = i == 0 ? at.canYield ? null : GAME : below == null ? null : below.javaFunction;
                VarHandle.loadLoadFence(); // 沒有這道，編譯後會拿剛才讀過的值來比，等於沒核對
                if (byGame && bottom.closure != root) break copying;
                if (at.closure == closure && routine.getCallframeTop() > i) copy(depth++, closure, pc, by);
            }
        }
        if (byGame) copy(depth++, root, line(root.prototype, rootPc) < 0 ? 0 : rootPc, GAME); // 行號超出這支函式＝剛進去，還是上一支的
        for (int k = 0; k < depth; k++) layers[k].settle();
        Spot mod = null, vanilla = null, called = null;
        sources = 0;
        for (int k = 0; k < depth && (mod == null || called == null); k++) {
            Layer at = layers[k];
            int line = line(at.prototype, at.pc);
            if (line < 0) continue; // 行號超出這支函式：抄到一半換了人
            Spot spot = spot(at.prototype, line);
            if (spot.mod.equals(VANILLA)) { if (vanilla == null) vanilla = spot; }
            else if (mod == null) mod = spot;
            if (called == null && at.entered) called = spot;
        }
        VarHandle.loadLoadFence(); // 上面都讀完了才核對
        if (lua.currentCoroutine != first) return false;
        nowSpot = mod != null ? mod : vanilla;
        nowEntry = called;
        return true;
    }

    private void copy(int k, LuaClosure closure, int pc, JavaFunction by) {
        if (k == layers.length) {
            layers = Arrays.copyOf(layers, k + 32);
            for (int i = k; i < layers.length; i++) layers[i] = new Layer();
        }
        Layer at = layers[k];
        at.closure = closure;
        at.pc = pc;
        at.by = by;
    }

    /** 這一眼裡同一個來源只留一筆：最裡面的那一行。 */
    private Spot spot(Prototype prototype, int line) {
        String[] label = label(prototype);
        for (int k = 0; k < sources; k++) if (chain[k].mod.equals(label[0])) return chain[k];
        Spot spot = new Spot(label[0], label[1], line, label[2]);
        if (sources < chain.length) chain[sources++] = spot;
        return spot;
    }

    /** 跑到第幾行；超出這支函式回 -1。 */
    private static int line(Prototype prototype, int pc) {
        int[] numbers = prototype.lines;
        return numbers == null || numbers.length == 0 ? 0 : pc < 1 ? numbers[0] : pc <= numbers.length ? numbers[pc - 1] : -1;
    }

    /** {MOD 資料夾名或 vanilla, 檔案, 函式}。 */
    private String[] label(Prototype prototype) {
        String[] label = labels.get(prototype);
        if (label == null) {
            if (labels.size() >= MAX_LABELS) labels.clear();
            String[] place = MdcProfiler.place(MdcProfiler.fileOf(prototype));
            boolean own = place[0].equals(VANILLA);
            label = new String[] { place[0], own ? place[1].substring(place[1].lastIndexOf('/') + 1) : place[1],
                    MdcProfiler.clean(prototype.name == null ? "" : prototype.name, 120) };
            labels.put(prototype, label);
        }
        return label;
    }

    private static final Pattern LOADS = Pattern.compile("(?i)(?<!un)load(?!ed)");

    /** 不在跑 Lua 時引擎在做什麼：map＝載入地圖（已經載入的區塊每幀也會更新，那不算），gpu＝等顯示卡或等畫面輸出，其他是最上面那個引擎方法。 */
    static String engineAt(StackTraceElement[] stack) {
        String top = "";
        for (StackTraceElement at : stack) {
            String type = at.getClassName(), method = at.getMethodName();
            if (method.startsWith("waitForReady")) return "gpu";
            if (type.contains("WorldStreamer") || type.contains("LotHeader") || type.contains("IsoChunk") && LOADS.matcher(method).find()) return "map";
            if (top.isEmpty() && !type.startsWith("java.") && !type.startsWith("jdk.") && !type.startsWith("sun.") && !type.startsWith("zombie.mdc.")) {
                top = type.substring(type.lastIndexOf('.') + 1) + "." + method;
            }
        }
        return top;
    }

    /**
     * 沒在跑 Lua 時主執行緒在做哪一類事：gpu＝等畫面輸出，world＝畫世界，ui＝畫介面，logic＝遊戲運算，idle＝等下一幀。
     * 這些方法名是原版的，改版後認不得就落到 other，不會算錯人。
     */
    static String phaseAt(StackTraceElement[] stack) {
        for (StackTraceElement at : stack) {
            String type = at.getClassName(), method = at.getMethodName();
            if (method.startsWith("waitForReady")) return "gpu";
            if (type.equals("zombie.ui.UIManager") && method.startsWith("render") || method.startsWith("renderFrameUI")) return "ui";
            if (type.equals("zombie.GameWindow")) {
                if (method.startsWith("render")) return "world";
                if (method.equals("logic") || method.equals("frameStep")) return "logic";
                if (method.equals("mainThreadStep")) return "idle";
            }
            if (type.equals("zombie.MainThread")) return method.equals("mainLoop") ? "idle" : "other";
        }
        return "other";
    }

    /** 一幀卡住了：把這一幀看到的收下來。 */
    private void keep(long start, long gap, long now, long gc) {
        if (debugged.contains(start)) return;
        if (start != frameStart) { frame.clear(); frame.hole = gap; } // 這一幀一眼都沒看到
        else {
            gc += gcFrame;
            long tail = Math.max(0, start + gap - Math.max(start, lastLook));
            if (now - lastBegan > HOLE) frame.hole += tail;
            else if (lastSpot != null) frame.add(lastSpot, tail);
        }
        if (gap > LONG && frame.hole * 2 > gap) return; // 停很久又幾乎沒看到：電腦睡著了、視窗被系統停住，不是遊戲卡
        Stall stall = stalls.peekLast();
        if (stall == null || start - stall.end >= WAVE) {
            stalls.addLast(stall = new Stall());
            stall.id = ++kept;
            stall.first = start;
            if (stalls.size() > KEEP) stalls.removeFirst();
        }
        stall.at = System.currentTimeMillis() - (clock.getAsLong() - start) / MS;
        stall.end = start + gap;
        stall.count++;
        stall.total += gap;
        stall.worst = Math.max(stall.worst, gap);
        stall.gc += gc;
        stall.seen.addAll(frame);
    }

    /** 清記憶體時整個遊戲停住的時間，累計。ZGC 的 Cycles 是和遊戲同時跑的，不算。 */
    private long gcTotal() {
        if (collectors == null) {
            collectors = new ArrayList<>(ManagementFactory.getGarbageCollectorMXBeans());
            collectors.removeIf(each -> each.getName().contains("Cycles"));
        }
        long total = 0;
        for (GarbageCollectorMXBean each : collectors) total += Math.max(0, each.getCollectionTime());
        return total;
    }

    /** 交出去就不再改的一份；新的卡頓在前。 */
    Map<String, Object> view(long now) {
        List<Map<String, Object>> list = new ArrayList<>(stalls.size());
        for (var each = stalls.descendingIterator(); each.hasNext(); ) list.add(describe(each.next()));
        Map<String, Object> result = new LinkedHashMap<>(LOOKING);
        result.put("minutes", (now - begunAt) / 60_000d / MS);
        result.put("stalls", Collections.unmodifiableList(list));
        lastMinute(result);
        return Collections.unmodifiableMap(result);
    }

    /**
     * mods＝每個 MOD 每秒大約用幾毫秒、最常停在哪一行，多的在前；phases＝主執行緒的時間各占多少，加起來是 1。
     * 分析器自己用的不列，也不進分母。
     */
    private void lastMinute(Map<String, Object> result) {
        long total = seen.sum, all = 0, vanilla = 0, self = 0;
        List<Map<String, Object>> mods = new ArrayList<>(owners.size());
        Map<String, Map<Spot, Minute>> own = new HashMap<>(); // 先分好：MOD 多的時候一個一個從頭找，要好幾毫秒
        lines.forEach((spot, each) -> own.computeIfAbsent(spot.mod, x -> new HashMap<>()).put(spot, each));
        for (var each : owners.entrySet()) {
            long ns = each.getValue().sum;
            if (each.getKey().equals(SELF)) self = ns;
            else if (each.getKey().equals(VANILLA)) vanilla = ns;
            else {
                all += ns;
                Minute gone = lost.get(each.getKey());
                Spot spot = busiest(own.getOrDefault(each.getKey(), Map.of()), each.getKey(), gone == null ? 0 : gone.sum, line -> line.sum);
                Map<String, Object> mod = new LinkedHashMap<>();
                mod.put("mod", each.getKey());
                mod.put("ms", ns * 1000d / total);
                mod.put("file", spot == null ? "" : spot.file);
                mod.put("line", spot == null ? 0 : spot.line);
                mods.add(Collections.unmodifiableMap(mod));
            }
        }
        mods.sort(most("ms"));
        List<Map<String, Object>> phases = new ArrayList<>();
        double base = total - self, rest = base - all - vanilla, looks = engine.values().stream().mapToLong(each -> each.sum).sum();
        if (all > 0) phases.add(Map.of("what", "mod", "share", all / base));
        if (vanilla > 0) phases.add(Map.of("what", "vanilla", "share", vanilla / base));
        if (rest > 0 && looks == 0) phases.add(Map.of("what", "other", "share", rest / base)); // 還沒看過引擎在做什麼
        else if (rest > 0) engine.forEach((what, each) -> phases.add(Map.of("what", what, "share", rest / base * each.sum / looks)));
        phases.sort(most("share"));
        result.put("seconds", total / (double) SECOND);
        result.put("mods", Collections.unmodifiableList(mods));
        result.put("phases", Collections.unmodifiableList(phases));
    }

    private static Comparator<Map<String, Object>> most(String key) {
        return Comparator.comparingDouble((Map<String, Object> each) -> (Double) each.get(key)).reversed();
    }

    /**
     * 整次一起判：一半以上沒看到＝無法判定；一個 MOD 占一半以上、第二名不超過它的一半才指名；
     * Lua 占一半以上但分不出是誰＝好幾個一起；沒看到的全算 Lua 也不到一半＝遊戲本身，附引擎那時在做什麼；不然也是無法判定。
     */
    private static Map<String, Object> describe(Stall stall) {
        long lua = 0, topNs = 0, nextNs = 0, hole = Math.min(stall.seen.hole, stall.total);
        String top = null;
        Map<String, Long> mods = stall.seen.mods;
        for (var each : mods.entrySet()) {
            lua += each.getValue();
            if (each.getValue() > topNs) { nextNs = topNs; topNs = each.getValue(); top = each.getKey(); }
            else nextNs = Math.max(nextNs, each.getValue());
        }
        boolean one = topNs * 2 >= stall.total && nextNs * 2 <= topNs;
        String kind = hole * 2 >= stall.total ? "unknown" : one ? top.equals(VANILLA) ? "vanilla" : "mod"
                : lua * 2 >= stall.total ? "several" : (lua + hole) * 2 < stall.total ? "game" : "unknown";
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", stall.id);
        result.put("at", stall.at);
        result.put("count", stall.count);
        result.put("ms", stall.total / (double) MS);
        result.put("worstMs", stall.worst / (double) MS);
        result.put("spanMs", (stall.end - stall.first) / (double) MS);
        result.put("seenMs", (stall.total - hole) / (double) MS);
        result.put("luaMs", lua / (double) MS);
        result.put("modMs", (one ? topNs : lua - mods.getOrDefault(VANILLA, 0L)) / (double) MS); // 說不出是誰時＝所有 MOD 合計
        if (stall.gc >= 10 * MS) result.put("gcMs", stall.gc / MS);
        result.put("kind", kind);
        if (kind.equals("mod") || kind.equals("vanilla")) {
            Spot spot = busiest(stall.seen.lines, top, stall.seen.lost.getOrDefault(top, 0L), Long::longValue);
            result.put("mod", top);
            if (spot != null) { // 跑過太多行、擠掉的可能翻盤時，說不出在哪
                result.put("spotMs", stall.seen.lines.get(spot) / (double) MS); // modMs 是整個 MOD，這個只算下面那一行
                result.put("file", spot.file);
                result.put("line", spot.line);
                result.put("name", spot.name);
            }
        } else if (kind.equals("several")) {
            List<Map<String, Object>> who = new ArrayList<>(3);
            mods.entrySet().stream().sorted(Map.Entry.<String, Long>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey())).limit(3)
                    .forEach(each -> who.add(Map.of("mod", each.getKey(), "ms", each.getValue() / (double) MS)));
            result.put("who", Collections.unmodifiableList(who));
        } else if (kind.equals("game")) {
            result.put("engine", stall.seen.engine.entrySet().stream().max(Map.Entry.<String, Integer>comparingByValue().thenComparing(Map.Entry.comparingByKey())).map(Map.Entry::getKey).orElse(""));
        }
        return Collections.unmodifiableMap(result);
    }
}
