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
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;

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
    private static final int WARM_FRAMES = 120, KEEP = 50, MAX_SPOTS = 256, MAX_LABELS = 4096, MAX_BAD = 200, MAX_HOPS = 8, SECONDS = 60;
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
    private boolean debugged;                    // 這一幀停在 Lua 除錯器裡過
    private long frameStart, lastLook, lastEngine, cleared = clearAt;
    private long gcFrame, gcLast = -1;           // 清記憶體停住的累計：這一幀開始前那一眼的、上一眼的
    private List<GarbageCollectorMXBean> collectors;
    private int engineLooks, random = 724, kept;
    private Spot lastSpot;                       // 最裡面的 MOD 函式；一支都沒有就是最裡面的原版函式；沒在跑 Lua 是 null
    private Spot entry;                          // 被遊戲叫到的那支是誰的，和它自己最裡面的一行
    private final Spot[] chain = new Spot[16];   // 這一眼：每個來源最裡面的一行，由裡到外

    // 最近一分鐘：一格一秒，六十格輪流用
    private final long[] seen = new long[SECONDS];
    private final Map<String, long[]> owners = new HashMap<>();
    private final Map<String, int[]> engine = new HashMap<>();
    private Map<Spot, Long> lines = new HashMap<>(), linesBefore = Map.of(); // 這一分鐘與上一分鐘，各行多久
    private int second = -1;
    private long lastDoing;

    /** 一支 Lua 函式跑到的那一行。原版檔案只留檔名：它的路徑是玩家電腦上的資料夾。 */
    record Spot(String mod, String file, int line, String name) {}
    private record Published(long at, Map<String, Object> view) {}

    /** 一段時間裡看到的：哪一行跑了多久、不在跑 Lua 時引擎在做什麼（看到幾次）、多久沒看到。 */
    static final class Seen {
        final Map<String, Long> mods = new HashMap<>(); // 每個 MOD 合計
        final Map<Spot, Long> lines = new HashMap<>();
        final Map<String, Integer> engine = new HashMap<>();
        long hole;

        void add(Spot spot, long ns) {
            mods.merge(spot.mod, ns, Long::sum);
            line(spot, ns);
        }
        /** 行數太多就不再記新的行，合計照樣對；每個 MOD 至少留一行，才說得出在哪裡。 */
        private void line(Spot spot, long ns) {
            if (lines.size() < MAX_SPOTS || lines.containsKey(spot) || lines.keySet().stream().noneMatch(each -> each.mod.equals(spot.mod))) lines.merge(spot, ns, Long::sum);
        }
        void addAll(Seen other) {
            other.mods.forEach((mod, ns) -> mods.merge(mod, ns, Long::sum));
            other.lines.forEach(this::line);
            other.engine.forEach((what, n) -> { if (engine.size() < MAX_SPOTS || engine.containsKey(what)) engine.merge(what, n, Integer::sum); });
            hole += other.hole;
        }
        void clear() { mods.clear(); lines.clear(); engine.clear(); hole = 0; }
    }

    /** 相隔不到一秒的卡頓合成一次。 */
    private static final class Stall {
        long at, first, end, worst, total, gcMs;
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
                thread.start();
            } catch (Throwable e) { watch.fail(e); }
        }
        if (watch.failure != null) return Map.of("ok", false, "code", "failed", "error", watch.failure);
        long now = System.nanoTime();
        if ("clear".equals(want)) watch.clearAt = now;
        if (!"view".equals(want)) return LOOKING;
        watch.viewedAt = now;
        Published latest = watch.published;
        return latest == null || latest.at < watch.clearAt || now - latest.at > VIEWING ? LOOKING : latest.view;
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
                look(System.nanoTime());
                bad = 0;
            } catch (RuntimeException e) { // 看的當下遊戲正在換函式：這一眼不算
                if (++bad >= MAX_BAD) fail(e);
            } catch (Throwable e) { fail(e); }
            try {
                random = random * 1103515245 + 12345; // 間隔不固定，才不會每次都剛好看到一幀裡的同一段
                Thread.sleep(3 + (random >>> 16) % 3);
            } catch (InterruptedException e) { return; }
        }
    }

    private void fail(Throwable error) {
        failure = MdcProfiler.brief(error);
        System.err.println("[MinidoracatDevProfiler] watch stopped: " + failure);
    }

    /**
     * 看一眼。從上一眼（或這一幀開頭）到現在的時間，算在這一眼看到的那支頭上；隔太久沒看到的不猜。
     * 看到一半換了一幀、或讀到一半出錯，這一眼就當沒看：時間留給下一眼。
     */
    void look(long now) {
        long start = frameAt, clear = clearAt; // 先讀 frameAt 再看卡頓紀錄：上一幀要是卡了，這時一定寫好了
        if (clear != cleared) {
            cleared = clear;
            stalls.clear();
            published = null;
        }
        long gc = gcTotal(), gcBefore = gcLast < 0 ? gc : gcLast;
        gcLast = gc;
        for (long[] one = stuck.poll(); one != null; one = stuck.poll()) {
            if (one[0] + one[1] > clear) keep(one[0], one[1], now, gc - (one[0] == frameStart ? gcFrame : gcBefore)); // 按下清空以前的不要，之後才卡的留著
            frame.clear();
            frameStart = 0;
            gcBefore = gc;
        }
        if (start == 0) return;
        now = Math.max(now, start);
        if (start != frameStart) {
            frame.clear();
            frameStart = start;
            engineLooks = 0;
            debugged = false;
            gcFrame = gcBefore;
        }
        if (LuaManager.debugthread != null && UIManager.defaultthread == LuaManager.debugthread) { // 停在 Lua 除錯器裡：開發者自己停的，這一幀不算
            debugged = true;
            lastLook = now;
            return;
        }
        if (!running(start)) return;
        Spot spot = lastSpot;
        long since = now - lastLook, gap = Math.min(since, now - start);
        lastLook = now;
        boolean due = now - lastDoing >= DOING, doing = due && spot == null; // 時間到剛好在跑 Lua 就跳過這次，不順延：順延會偏向排在 Lua 後面的那段
        if (due) lastDoing = now;
        boolean slow = spot == null && engineLooks < 10 && now - lastEngine >= 8 * MS && now - start > Math.max(ENGINE_FROM, typical * 3 / 2);
        StackTraceElement[] stack = doing || slow ? GameWindow.gameThread.getStackTrace() : null; // 要停住主執行緒一下，所以少拿
        if (since > HOLE) frame.hole += gap; // 看兩眼的間隔，不是這一幀裡的那一段：跨兩幀的空窗，兩邊都算沒看到（另一半在 keep）
        else if (spot != null) frame.add(spot, gap);
        if (since <= HOLE) count(now, since, doing ? phaseAt(stack) : null); // 不在每幀開頭切斷：不然排在一幀最前面的那幾支會被少算
        if (slow && frameAt == start) {
            engineLooks++;
            lastEngine = now;
            frame.engine.merge(engineAt(stack), 1, Integer::sum);
        }
        Published latest = published;
        if (now - viewedAt < VIEWING && (latest == null || now - latest.at >= 900 * MS)) published = new Published(now, view(now));
    }

    /**
     * 最近一分鐘的帳：從上一眼到這一眼的時間，算給被遊戲叫到的那支（和錄製的「自身」同一種算法），不是最裡面那支：
     * 不然常被別的 MOD 呼叫的共用模組會被放大。這一分鐘跑過的行也記下來，說得出每個 MOD 最常停在哪。
     */
    private void count(long now, long gap, String phase) {
        int at = (int) ((now - begunAt) / SECOND);
        if (at != second) { // 換一秒：這一格和中間跳過的都清空
            for (int s = Math.max(second + 1, at - SECONDS + 1); s <= at; s++) {
                int slot = s % SECONDS;
                seen[slot] = 0;
                for (long[] each : owners.values()) each[slot] = 0;
                for (int[] each : engine.values()) each[slot] = 0;
            }
            if (at / SECONDS != second / SECONDS) { linesBefore = lines; lines = new HashMap<>(); }
            if (at % 10 == 0) owners.values().removeIf(each -> Arrays.stream(each).allMatch(ns -> ns == 0));
            second = at;
        }
        int slot = at % SECONDS;
        seen[slot] += gap;
        if (phase != null) engine.computeIfAbsent(phase, x -> new int[SECONDS])[slot]++;
        if (entry == null) return;
        // 總覽頁開著的時候，介面庫主要是在畫這一頁：算分析器自己的
        String who = entry.mod.equals(UI_LIBRARY) && now - viewedAt < VIEWING ? SELF : entry.mod;
        owners.computeIfAbsent(who, x -> new long[SECONDS])[slot] += gap;
        if (!who.equals(SELF) && (lines.size() < MAX_LABELS || lines.containsKey(entry))) lines.merge(entry, gap, Long::sum);
    }

    /**
     * 現在跑到哪一行，寫進 lastSpot 與 entry；看的當下換了一幀就什麼都不寫，回 false。
     * 主執行緒不會停下來等，所以讀完一層再核對一次還是不是同一支；不是就當沒看到那一層。
     */
    private boolean running(long start) {
        Spot mod = null, vanilla = null, called = null;
        KahluaThread lua = LuaManager.thread;
        boolean elsewhere = lua == null || lua.debugOwnerThread != null && lua.debugOwnerThread != GameWindow.gameThread; // 別條執行緒在跑 Lua：主執行緒沒在跑
        int sources = 0;
        Coroutine routine = elsewhere ? null : lua.currentCoroutine;
        for (int hop = 0; routine != null && hop < MAX_HOPS && (mod == null || called == null); hop++, routine = routine.getParent()) { // 協程裡找不到就往叫它的那一層找
            LuaCallFrame[] stack = routine.getCallframeStack();
            for (int i = Math.min(routine.getCallframeTop(), stack.length) - 1; i >= 0 && (mod == null || called == null); i--) {
                LuaCallFrame at = stack[i];
                LuaClosure closure = at == null ? null : at.closure;
                Prototype prototype = closure == null ? null : closure.prototype;
                if (prototype == null) continue;
                int pc = at.pc;
                VarHandle.loadLoadFence(); // 沒有這道，編譯後會拿剛才讀過的值來比，等於沒核對
                if (at.closure != closure || routine.getCallframeTop() <= i) continue;
                int[] numbers = prototype.lines;
                int line = numbers == null || numbers.length == 0 ? 0 : pc < 1 ? numbers[0] : pc <= numbers.length ? numbers[pc - 1] : -1;
                if (line < 0) continue; // 行號超出這支函式：讀到一半換了人
                String[] label = label(prototype);
                Spot spot = null;
                for (int k = 0; k < sources && spot == null; k++) if (chain[k].mod.equals(label[0])) spot = chain[k];
                if (spot == null) {
                    spot = new Spot(label[0], label[1], line, label[2]);
                    if (sources < chain.length) chain[sources++] = spot;
                    if (spot.mod.equals(VANILLA)) vanilla = spot;
                    else if (mod == null) mod = spot;
                }
                if (called == null && calledByGame(routine, stack, i)) called = spot;
            }
        }
        if (frameAt != start) return false;
        lastSpot = mod != null ? mod : vanilla;
        entry = called;
        return true;
    }

    /** 底下是 Java 就是被遊戲叫到的那支（Lua 自己的 pcall 之類不算）；協程最底下那支要往叫它的那一層找。 */
    private static boolean calledByGame(Coroutine routine, LuaCallFrame[] stack, int i) {
        if (i == 0) return routine.getParent() == null;
        LuaCallFrame below = stack[i - 1];
        if (below == null || below.closure != null) return false;
        JavaFunction by = below.javaFunction;
        return by != null && !by.getClass().getName().startsWith("se.krka.kahlua.stdlib.");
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

    /** 不在跑 Lua 時引擎在做什麼：map＝載入地圖（已經載入的區塊每幀也會更新，那不算），gpu＝等顯示卡或等畫面輸出，其他是最上面那個引擎方法。 */
    static String engineAt(StackTraceElement[] stack) {
        String top = "";
        for (StackTraceElement at : stack) {
            String type = at.getClassName(), method = at.getMethodName();
            if (method.startsWith("waitForReady")) return "gpu";
            if (type.contains("WorldStreamer") || type.contains("LotHeader") || type.contains("IsoChunk") && method.toLowerCase(Locale.ROOT).contains("load")) return "map";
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
    private void keep(long start, long gap, long now, long gcMs) {
        if (start != frameStart) { frame.clear(); frame.hole = gap; } // 這一幀一眼都沒看到
        else if (debugged) return;
        else {
            long tail = start + gap - Math.max(start, lastLook);
            if (now - lastLook > HOLE) frame.hole += tail;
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
        stall.at = System.currentTimeMillis() - (now - start) / MS;
        stall.end = start + gap;
        stall.count++;
        stall.total += gap;
        stall.worst = Math.max(stall.worst, gap);
        stall.gcMs += Math.max(0, gcMs);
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
        long total = Arrays.stream(seen).sum(), all = 0, vanilla = 0, self = 0;
        Map<String, Spot> where = new HashMap<>();
        Map<String, Long> longest = new HashMap<>();
        for (Map<Spot, Long> minute : List.of(lines, linesBefore)) for (var each : minute.entrySet()) {
            if (each.getValue() <= longest.getOrDefault(each.getKey().mod, 0L)) continue;
            longest.put(each.getKey().mod, each.getValue());
            where.put(each.getKey().mod, each.getKey());
        }
        List<Map<String, Object>> mods = new ArrayList<>(owners.size());
        for (var each : owners.entrySet()) {
            long ns = Arrays.stream(each.getValue()).sum();
            if (each.getKey().equals(SELF)) self = ns;
            else if (each.getKey().equals(VANILLA)) vanilla = ns;
            else if (ns > 0) {
                all += ns;
                Spot spot = where.get(each.getKey());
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
        double base = Math.max(1, total - self);
        if (all > 0) phases.add(Map.of("what", "mod", "share", all / base));
        if (vanilla > 0) phases.add(Map.of("what", "vanilla", "share", vanilla / base));
        long looks = 0;
        for (int[] each : engine.values()) looks += Arrays.stream(each).sum();
        for (var each : engine.entrySet()) {
            int n = Arrays.stream(each.getValue()).sum();
            if (n > 0) phases.add(Map.of("what", each.getKey(), "share", (base - all - vanilla) / base * n / looks));
        }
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
        long lua = 0, topNs = 0, nextNs = 0, hole = stall.seen.hole;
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
        if (stall.gcMs >= 10) result.put("gcMs", stall.gcMs);
        result.put("kind", kind);
        if (kind.equals("mod") || kind.equals("vanilla")) {
            Spot spot = null;
            long most = 0;
            for (var each : stall.seen.lines.entrySet()) if (each.getKey().mod.equals(top) && each.getValue() >= most) { most = each.getValue(); spot = each.getKey(); }
            result.put("mod", top);
            result.put("spotMs", most / (double) MS); // modMs 是整個 MOD，這個只算下面那一行
            result.put("file", spot.file);
            result.put("line", spot.line);
            result.put("name", spot.name);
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
