package zombie.mdc;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import se.krka.kahlua.vm.Coroutine;
import se.krka.kahlua.vm.KahluaThread;
import se.krka.kahlua.vm.LuaCallFrame;
import se.krka.kahlua.vm.LuaClosure;
import se.krka.kahlua.vm.Prototype;
import zombie.GameWindow;
import zombie.Lua.LuaManager;
import zombie.core.PerformanceSettings;
import zombie.gameStates.IngameState;
import zombie.network.GameServer;

/**
 * 平常就在看，不用先按錄製：另一條執行緒每 3～5 毫秒看一眼遊戲主執行緒正在跑哪支 Lua，答「剛才卡的那一下是誰」。
 * 不掛在 Lua 呼叫上，遊戲主執行緒也永遠不等它：主執行緒只寫每幀的時間，這條只讀。看到的是抽樣，不是計時。
 * 一局一份：回主選單、Lua 重載就整份丟掉，才不會留住舊存檔的 Lua 程式。會長大的東西都有上限。
 */
final class MdcProfilerWatch implements Runnable {
    private static final long MS = 1_000_000L;
    private static final long STALL = 50 * MS, HOLE = 20 * MS, LONG = 5_000 * MS, WAVE = 1_000 * MS, ENGINE_FROM = 35 * MS;
    private static final int SLOW = 64, WARM_FRAMES = 120, KEEP = 50, MAX_SPOTS = 256, MAX_LABELS = 4096, MAX_BAD = 200, MAX_HOPS = 8;
    private static final Map<String, Object> LOOKING = Map.of("ok", true, "code", "looking");

    /** 只由遊戲主執行緒換。 */
    private static volatile MdcProfilerWatch on;

    // ===== 遊戲主執行緒寫，旁觀執行緒讀 =====
    private volatile long frameAt;               // 這一幀從什麼時候開始；0＝還沒進遊戲
    private volatile long typical = 16 * MS;     // 平常一幀多長
    private final long[] slowAt = new long[SLOW], slowNs = new long[SLOW];
    private volatile int slowHead;               // 寫好上面兩格才加
    private volatile long viewedAt = Long.MIN_VALUE / 2, clearAt = Long.MIN_VALUE / 2, begunAt;
    private int warm;
    private boolean entered;                     // 進過遊戲了

    // ===== 旁觀執行緒寫 =====
    private volatile Published published;
    private volatile String failure;
    private final Map<Prototype, String[]> labels = new IdentityHashMap<>();
    private final ArrayDeque<Stall> stalls = new ArrayDeque<>();
    private final Seen frame = new Seen();       // 目前這一幀看到的
    private long frameStart, lastLook, lastEngine, gcBase = -1, gcBaseAt, cleared = clearAt;
    private int slowTail, engineLooks, random = 724, kept, changes;
    private Spot lastSpot;

    /** 一支 Lua 函式跑到的那一行。原版檔案只留檔名：它的路徑是玩家電腦上的資料夾。 */
    record Spot(String mod, String file, int line, String name) {}
    private record Published(long at, Map<String, Object> view) {}

    /** 一段時間裡看到的：哪一行跑了多久、不在跑 Lua 時引擎在做什麼（看到幾次）、多久沒看到。 */
    static final class Seen {
        final Map<Spot, Long> lua = new HashMap<>();
        final Map<String, Integer> engine = new HashMap<>();
        long hole;

        void add(Spot spot, long ns) {
            // 行數太多就只記是哪個 MOD，總時間照樣對
            lua.merge(lua.size() < MAX_SPOTS || lua.containsKey(spot) ? spot : new Spot(spot.mod, "", 0, ""), ns, Long::sum);
        }
        void addAll(Seen other) {
            other.lua.forEach(this::add);
            other.engine.forEach((what, n) -> { if (engine.size() < MAX_SPOTS || engine.containsKey(what)) engine.merge(what, n, Integer::sum); });
            hole += other.hole;
        }
        void clear() { lua.clear(); engine.clear(); hole = 0; }
    }

    /** 相隔不到一秒的卡頓合成一次。 */
    private static final class Stall {
        long at, first, end, worst, total, gcMs;
        int id, count;
        final Seen seen = new Seen();
    }

    // ===== 遊戲主執行緒叫的 =====

    /**
     * 給 Lua 的。第一次叫就開始看（"on"）；"view"＝總覽頁開著，要拿看到的東西（每半秒來一次）；"clear"＝前面的卡頓不要了。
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
        return latest == null || latest.at < watch.clearAt || now - latest.at > 1_000 * MS ? LOOKING : latest.view;
    }

    /** 每幀開頭一次。自己出錯只停旁觀，不影響遊戲和錄製；停了就這一局都不再看，下一局重新開始。 */
    static void frame() {
        MdcProfilerWatch watch = on;
        if (watch == null) return;
        try {
            if (GameWindow.states.current instanceof IngameState) {
                watch.entered = true;
                if (watch.failure == null) watch.mark(System.nanoTime());
            } else if (watch.entered) on = null; // 離開遊戲了；還沒進去（讀檔中）就等著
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
        if (start == 0) begunAt = now;
        else {
            if (warm < WARM_FRAMES) warm++;
            else if (gap >= STALL && gap >= usual * 5 / 2 && gap >= capped()) {
                int head = slowHead;
                slowAt[head & SLOW - 1] = start;
                slowNs[head & SLOW - 1] = gap;
                slowHead = head + 1;
            }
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

    /** 看一眼。從上一眼（或這一幀開頭）到現在的時間，算在這一眼看到的那支頭上；隔太久沒看到的不猜。 */
    void look(long now) {
        long start = frameAt; // 先讀這個再看卡頓紀錄：上一幀要是卡了，這時一定寫好了
        for (int head = slowHead; slowTail != head; slowTail++) {
            if (head - slowTail > SLOW) slowTail = head - SLOW;
            keep(slowAt[slowTail & SLOW - 1], slowNs[slowTail & SLOW - 1], now);
        }
        long clear = clearAt;
        if (clear != cleared) {
            cleared = clear;
            stalls.clear();
            published = null;
            changes++;
        }
        if (gcBase < 0 || now - gcBaseAt > 1_000 * MS) { gcBaseAt = now; gcBase = gcTotal(); }
        if (start == 0) return;
        now = Math.max(now, start);
        if (start != frameStart) {
            frame.clear();
            frameStart = start;
            engineLooks = 0;
        }
        long gap = now - Math.max(lastLook, start);
        lastLook = now;
        Spot spot = lastSpot = running();
        if (gap > HOLE) frame.hole += gap;
        else if (spot != null) frame.add(spot, gap);
        if (spot == null && engineLooks < 10 && now - lastEngine >= 8 * MS && now - start > Math.max(ENGINE_FROM, typical * 3 / 2)) {
            engineLooks++;
            lastEngine = now;
            frame.engine.merge(engineAt(GameWindow.gameThread.getStackTrace()), 1, Integer::sum);
        }
        Published latest = published;
        if (now - viewedAt < 1_000 * MS && (latest == null || now - latest.at >= 400 * MS)) published = new Published(now, view(now));
    }

    /**
     * 現在跑到哪一行：最裡面的 MOD 函式；一支 MOD 函式都沒有就是最裡面的原版函式；沒在跑 Lua 是 null。
     * 主執行緒不會停下來等，所以讀完再核對一次還是不是同一支；不是就當這一眼沒看到 Lua 的那一層。
     */
    private Spot running() {
        KahluaThread lua = LuaManager.thread;
        if (lua == null || lua.debugOwnerThread != null && lua.debugOwnerThread != GameWindow.gameThread) return null; // 載入中是別條執行緒在跑
        Spot vanilla = null;
        Coroutine routine = lua.currentCoroutine;
        for (int hop = 0; routine != null && hop < MAX_HOPS; hop++, routine = routine.getParent()) { // 協程裡找不到就往叫它的那一層找
            LuaCallFrame[] stack = routine.getCallframeStack();
            for (int i = Math.min(routine.getCallframeTop(), stack.length) - 1; i >= 0; i--) {
                LuaCallFrame at = stack[i];
                LuaClosure closure = at == null ? null : at.closure;
                Prototype prototype = closure == null ? null : closure.prototype;
                if (prototype == null) continue;
                int pc = at.pc;
                if (at.closure != closure || routine.getCallframeTop() <= i) continue;
                String[] label = label(prototype);
                boolean own = label[0].equals("vanilla");
                if (own && vanilla != null) continue;
                int[] lines = prototype.lines;
                int line = lines == null || lines.length == 0 ? 0 : pc < 1 ? lines[0] : pc <= lines.length ? lines[pc - 1] : -1;
                if (line < 0) continue; // 行號超出這支函式：讀到一半換了人
                Spot spot = new Spot(label[0], label[1], line, label[2]);
                if (!own) return spot;
                vanilla = spot;
            }
        }
        return vanilla;
    }

    /** {MOD 資料夾名或 vanilla, 檔案, 函式}。 */
    private String[] label(Prototype prototype) {
        String[] label = labels.get(prototype);
        if (label == null) {
            if (labels.size() >= MAX_LABELS) labels.clear();
            String[] place = MdcProfiler.place(MdcProfiler.fileOf(prototype));
            boolean own = place[0].equals("vanilla");
            label = new String[] { place[0], own ? place[1].substring(place[1].lastIndexOf('/') + 1) : place[1],
                    MdcProfiler.clean(prototype.name == null ? "" : prototype.name, 120) };
            labels.put(prototype, label);
        }
        return label;
    }

    /** 不在跑 Lua 時引擎在做什麼：map＝載入地圖，gpu＝等顯示卡或等畫面輸出，其他是最上面那個引擎方法。 */
    static String engineAt(StackTraceElement[] stack) {
        String top = "";
        for (StackTraceElement at : stack) {
            String type = at.getClassName(), method = at.getMethodName();
            if (method.startsWith("waitForReady")) return "gpu";
            if (type.contains("IsoChunk") || type.contains("WorldStreamer") || type.contains("LotHeader")) return "map";
            if (top.isEmpty() && !type.startsWith("java.") && !type.startsWith("jdk.") && !type.startsWith("sun.") && !type.startsWith("zombie.mdc.")) {
                top = type.substring(type.lastIndexOf('.') + 1) + "." + method;
            }
        }
        return top;
    }

    /** 一幀卡住了：把這一幀看到的收下來。 */
    private void keep(long start, long gap, long now) {
        if (start != frameStart) { frame.clear(); frame.hole = gap; } // 這一幀一眼都沒看到
        else {
            long tail = start + gap - lastLook;
            if (tail > HOLE) frame.hole += tail;
            else if (tail > 0 && lastSpot != null) frame.add(lastSpot, tail);
        }
        // 停很久又幾乎沒看到：電腦睡著了、視窗被系統停住，不是遊戲卡
        if (gap <= LONG || frame.hole * 2 < gap) {
            Stall stall = stalls.peekLast();
            if (stall == null || start - stall.end > WAVE) {
                stalls.addLast(stall = new Stall());
                stall.id = ++kept;
                stall.first = start;
                if (stalls.size() > KEEP) stalls.removeFirst();
            }
            long gc = gcTotal();
            stall.at = System.currentTimeMillis() - (now - start) / MS;
            stall.end = start + gap;
            stall.count++;
            stall.total += gap;
            stall.worst = Math.max(stall.worst, gap);
            stall.gcMs += Math.max(0, gc - gcBase);
            stall.seen.addAll(frame);
            changes++;
            gcBase = gc;
        }
        frame.clear();
        frameStart = 0;
    }

    /** 清記憶體時整個遊戲停住的時間，累計。ZGC 的 Cycles 是和遊戲同時跑的，不算。 */
    private static long gcTotal() {
        long total = 0;
        for (GarbageCollectorMXBean bean : ManagementFactory.getGarbageCollectorMXBeans()) {
            if (!bean.getName().contains("Cycles")) total += Math.max(0, bean.getCollectionTime());
        }
        return total;
    }

    /** 交出去就不再改的一份；新的卡頓在前。 */
    Map<String, Object> view(long now) {
        List<Map<String, Object>> list = new ArrayList<>(stalls.size());
        for (var each = stalls.descendingIterator(); each.hasNext(); ) list.add(describe(each.next()));
        Map<String, Object> result = new LinkedHashMap<>(LOOKING);
        result.put("minutes", (now - begunAt) / 60_000d / MS);
        result.put("rev", changes);
        result.put("stalls", Collections.unmodifiableList(list));
        return Collections.unmodifiableMap(result);
    }

    /**
     * 整次一起判：一半以上沒看到＝無法判定；一個 MOD 占一半以上、第二名不到它的一半才指名；
     * Lua 占一半以上但分不出是誰＝好幾個一起；其他＝遊戲本身，附引擎那時在做什麼。
     */
    private static Map<String, Object> describe(Stall stall) {
        long lua = 0, topNs = 0, nextNs = 0;
        String top = null;
        Map<String, Long> mods = new HashMap<>();
        for (var each : stall.seen.lua.entrySet()) { lua += each.getValue(); mods.merge(each.getKey().mod, each.getValue(), Long::sum); }
        for (var each : mods.entrySet()) {
            if (each.getValue() > topNs) { nextNs = topNs; topNs = each.getValue(); top = each.getKey(); }
            else nextNs = Math.max(nextNs, each.getValue());
        }
        boolean one = topNs * 2 >= stall.total && nextNs * 2 <= topNs;
        String kind = stall.seen.hole * 2 > stall.total ? "unknown" : one ? top.equals("vanilla") ? "vanilla" : "mod" : lua * 2 >= stall.total ? "several" : "game";
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", stall.id);
        result.put("at", stall.at);
        result.put("count", stall.count);
        result.put("ms", stall.total / (double) MS);
        result.put("worstMs", stall.worst / (double) MS);
        result.put("spanMs", (stall.end - stall.first) / (double) MS);
        result.put("luaMs", lua / (double) MS);
        result.put("modMs", (one ? topNs : lua - mods.getOrDefault("vanilla", 0L)) / (double) MS); // 說不出是誰時＝所有 MOD 合計
        if (stall.gcMs >= 10) result.put("gcMs", stall.gcMs);
        result.put("kind", kind);
        if (kind.equals("mod") || kind.equals("vanilla")) {
            Spot spot = null;
            long most = 0;
            for (var each : stall.seen.lua.entrySet()) if (each.getKey().mod.equals(top) && each.getValue() > most) { most = each.getValue(); spot = each.getKey(); }
            result.put("mod", top);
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
