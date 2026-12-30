package zombie.mdc;

import java.io.BufferedWriter;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import jdk.jfr.Configuration;
import jdk.jfr.Event;
import jdk.jfr.EventType;
import jdk.jfr.FlightRecorder;
import jdk.jfr.Recording;
import jdk.jfr.RecordingState;
import org.json.JSONObject;
import se.krka.kahlua.vm.KahluaThread;
import se.krka.kahlua.vm.LuaClosure;
import se.krka.kahlua.vm.Prototype;
import zombie.GameWindow;
import zombie.Lua.LuaEventManager;
import zombie.ZomboidFileSystem;
import zombie.core.Core;
import zombie.network.GameClient;
import zombie.network.GameServer;

/**
 * 有界的 Java→Lua 入口採樣；每個 capture 獨立擁有統計，不共用舊時間桶。
 * 關閉時不查時鐘、不配樣本。開啟時 Frame 在各執行緒重用，統計寫入在短鎖內；
 * 這不是零成本 profiler，實際負擔須量測。只保留 Prototype，不保留 closure/env/args。
 */
public final class MdcProfiler {
    public static final int API_VERSION = 1;
    public static final int MAX_ROWS = 100;
    // 具名區段也算在內。正式服模擬（71 個 MOD）客戶端 405 個、伺服器 293 個；DevProfiler 的 View.lua 有同一個數，要一起改
    static final int MAX_SOURCES = 2048;
    static final int MAX_DEPTH = 64;
    static final int MAX_THREADS = 32;
    private static final int MAX_SKIPPED = 2048;
    private static final int MAX_NAMED = 128;
    // 只限制「Add → 事件名」的提示索引；超出的照舊顯示 Add，不佔來源名額
    static final int MAX_EVENT_CALLBACKS = 4096;
    static final int MAX_STALLS = 5;
    // 引擎頁與離線工具（compare_profiles.py 的 JFR_EVENTS）用到的五種，其他都不開：背景工作少、檔案小、不帶環境變數與行程清單
    static final Set<String> ENGINE_EVENTS = Set.of("jdk.ExecutionSample", "jdk.GarbageCollection", "jdk.GCPhasePause",
            "jdk.RetransformClasses", "jdk.SafepointBegin");
    private static final long MAX_TOKEN = (1L << 53) - 1;
    private static final Object LIFECYCLE = new Object();
    private static final AtomicLong TOKENS = new AtomicLong();
    private static final ThreadLocal<ThreadState> LOCAL = ThreadLocal.withInitial(ThreadState::new);
    private static volatile Capture active;
    private static volatile Capture last;
    private static volatile boolean hookObserved, frameHookObserved;
    private static long sequence;
    private static ScheduledThreadPoolExecutor worker;

    private MdcProfiler() {}

    public static boolean isHookObserved() { return hookObserved; }
    public static boolean isRecording() { return active != null; }

    public static Map<String, Object> start(double seconds, String filter) {
        if (!Double.isFinite(seconds) || seconds < 1 || seconds > 300) {
            return failure("invalid-duration", "Recording duration must be between 1 and 300 seconds.");
        }
        String selected = filter == null ? "" : filter.trim();
        if (selected.length() > 64 || selected.indexOf('\n') >= 0 || selected.indexOf('\r') >= 0) {
            return failure("invalid-filter", "Source filter must be a single line of at most 64 characters.");
        }
        synchronized (LIFECYCLE) {
            if (active != null) return failure("already-recording", "A capture is already recording.");
            if (last != null && "saving".equals(last.state)) return failure("saving", "The previous capture is still being saved.");
            Recording recording = null;
            Path output = null;
            try {
                Path root = Path.of(ZomboidFileSystem.instance.getCacheDir(), "Lua", "MinidoracatDevProfiler", "captures");
                String side = GameServer.server ? "server" : GameClient.client ? "client" : "single";
                String pzVersion = String.valueOf(Core.getInstance().getVersion());
                String id = Instant.now().toString().replace(':', '-') + "-" + UUID.randomUUID();
                Files.createDirectories(root);
                output = Files.createDirectory(root.resolve(id));
                Map<Prototype, List<String>> events = eventCallbacks();
                recording = engineRecording();
                recording.setName("MinidoracatDevProfiler-" + id);
                recording.setMaxSize(64L * 1024 * 1024);
                recording.setMaxAge(java.time.Duration.ofSeconds(310));
                recording.start();
                // JFR 的首次初始化不算成 Lua 錄製時長。
                long now = System.nanoTime();
                Capture capture = new Capture(++sequence, id, selected, seconds, now, output, side, pzVersion, recording, events);
                ensureWorker();
                capture.expiry = worker.schedule(() -> finish(capture, "timeout", null, capture.starter),
                        (long) (seconds * 1_000_000_000d), TimeUnit.NANOSECONDS);
                // 期限任務排定後才發布：start 失敗時不留下永遠回報 recording 的假 capture。
                last = capture;
                active = capture;
                Map<String, Object> result = head(capture);
                result.put("ok", true);
                result.put("code", "started");
                result.put("requestedSeconds", seconds);
                result.put("filter", selected);
                result.put("jfr", true);
                return result;
            } catch (Exception e) {
                if (recording != null) recording.close();
                // 開錄失敗時資料夾還沒寫進任何東西：刪掉，免得服主的 captures/ 多出空資料夾；刪不掉不影響回覆
                if (output != null) try { Files.deleteIfExists(output); } catch (IOException ignored) {}
                return failure("start-failed", brief(e));
            }
        }
    }

    public static Map<String, Object> stop() {
        Capture capture = active;
        if (capture != null) finish(capture, "stop", null, LOCAL.get());
        Capture resultCapture = capture == null ? last : capture;
        Map<String, Object> result = head(resultCapture);
        result.put("ok", true);
        result.put("code", capture == null ? "already-stopped" : "stopped");
        result.put("outputDir", resultCapture == null ? "" : resultCapture.output.toString());
        result.put("error", resultCapture == null || resultCapture.error == null ? "" : resultCapture.error);
        return result;
    }

    public static Map<String, Object> snapshot(int limit) {
        Capture current = active;
        Capture capture = current == null ? last : current;
        Map<String, Object> result = head(capture);
        result.put("ok", true);
        result.put("sourceLimit", MAX_SOURCES);
        if (capture == null) {
            result.put("rows", List.of());
            result.put("elapsedSeconds", 0d);
            result.put("remainingSeconds", 0d);
            result.put("dropped", 0L);
            result.put("internal", 0L);
            result.put("error", "");
            result.put("outputDir", "");
            return result;
        }
        int wanted = Math.max(1, Math.min(MAX_ROWS, limit));
        List<Row> rows;
        int total;
        synchronized (capture.lock) {
            if (capture.finalRows == null && wanted == 1) {
                // 錄製中的輪詢只要第一名與總數：一次走訪，不排序、不替每個來源配 Row（同分取先出現的，和穩定排序相同）
                Source top = null;
                total = 0;
                for (Source source : capture.sources) {
                    if (source.calls == 0) continue;
                    total++;
                    if (top == null || source.inclusiveNs > top.inclusiveNs) top = source;
                }
                rows = top == null ? List.of() : List.of(new Row(top));
            } else {
                rows = capture.finalRows == null ? rowsLocked(capture) : capture.finalRows;
                total = rows.size();
            }
            long end = capture.closed ? capture.endNs : System.nanoTime();
            result.put("elapsedSeconds", (end - capture.startNs) / 1_000_000_000d);
            result.put("remainingSeconds", capture.closed ? 0d : Math.max(0, capture.deadlineNs - end) / 1_000_000_000d);
            result.put("state", capture.state);
            result.put("filter", capture.filter);
            result.put("dropped", capture.dropped);
            result.put("unfinished", capture.unfinished);
            result.put("unattributed", capture.unattributed);
            result.put("internal", capture.internal);
            result.put("threads", capture.threadIds.size());
            result.put("error", capture.error == null ? "" : capture.error);
            result.put("outputDir", capture.output.toString());
        }
        // engine 在 state 離開 saving 之前寫好；先看上面讀到的 state，匯出途中的快照就不會提早宣稱有引擎結果
        if (!"recording".equals(result.get("state")) && !"saving".equals(result.get("state"))) {
            result.putAll(capture.engine.summary);
            if (wanted > 1 && !capture.engine.rows.isEmpty()) {
                result.put("engineRows", capture.engine.rows.stream().map(MdcProfilerJfr.Method::values).toList());
            }
            if (wanted > 1) result.putAll(capture.frameSummary);
        }
        int count = Math.min(wanted, rows.size());
        List<Map<String, Object>> values = new ArrayList<>(count);
        for (int i = 0; i < count; i++) values.add(rows.get(i).values());
        result.put("rows", values);
        result.put("rowsTotal", total);
        return result;
    }

    /** 別的 MOD 登記的事件也要關掉：開著的話，開錄時會為了改寫它們的類別再停一次整個程式。 */
    private static Recording engineRecording() throws Exception {
        Recording recording = new Recording(Configuration.getConfiguration("default"));
        for (EventType type : FlightRecorder.getFlightRecorder().getEventTypes()) {
            if (!ENGINE_EVENTS.contains(type.getName())) recording.disable(type.getName());
        }
        recording.enable(SourceEvent.class).withoutStackTrace();
        return recording;
    }

    /**
     * Java 內建錄製器第一次啟動、自訂事件第一次登記，各要停住整個程式改寫一次類別：玩家端載入時先在背景做掉，按錄製就不會頓。
     * 做不成時遊戲照常，只是第一次按錄製還會頓。整個程式只叫一次，由 MdcPatchRuntime 決定；伺服器不做。
     * 只錄在記憶體：JFR 開不了暫存檔會直接結束整個程式（Repository.newChunk 的 JVM.abort），不能讓沒按過錄製的人碰到。
     * 已經有別份在錄時不再開一份：那會逼它換暫存檔，走到同一個地方；JFR 既然啟動過了，也不必再啟動。
     */
    static Thread warmUp() {
        Thread thread = new Thread(() -> {
            long begin = System.nanoTime();
            try (Recording recording = engineRecording()) {
                recording.setToDisk(false);
                boolean alone = FlightRecorder.getFlightRecorder().getRecordings().stream().noneMatch(r -> r.getState() == RecordingState.RUNNING);
                if (alone) recording.start();
                // 第一次建立就會登記。不叫 FlightRecorder.register：它先拿 JFR 的鎖才初始化這個類別，和第一次匯出的順序相反，兩邊會互等
                new SourceEvent();
                if (alone) recording.stop();
                System.out.println("[MinidoracatDevProfiler] engine recorder ready in " + (System.nanoTime() - begin) / 1_000_000 + " ms");
            } catch (Exception | LinkageError e) {
                System.err.println("[MinidoracatDevProfiler] engine recorder not ready, the first capture may stutter: " + brief(e));
            }
        }, "MdcProfiler-warmup");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static boolean overdue(Capture capture) { return System.nanoTime() >= capture.deadlineNs; }

    /** 常走的路（認得的來源與執行緒）只讀一次時鐘：開始時間就是期限檢查。會新增統計的少數情況各自先看期限，過期的不留下任何痕跡。 */
    static Frame enter(Object function) {
        if (!hookObserved) hookObserved = true;
        Capture capture = active;
        if (capture == null) return null;
        try {
            Prototype prototype = function instanceof LuaClosure closure ? closure.prototype : null;
            Frame frame = null;
            synchronized (capture.lock) {
                if (capture.closed) return null;
                // 排除的子入口仍有輕量 Frame，才能從其父入口扣除已觀測子時間。
                if (prototype != null) frame = pushLocked(capture, sourceLocked(capture, prototype), false);
                else if (!overdue(capture)) capture.unattributed++;
            }
            // 鎖外收尾（finish 先拿 LIFECYCLE）；期限任務排不上時靠這裡
            if (frame == null && overdue(capture)) finish(capture, "timeout", null, capture.starter);
            return frame;
        } catch (RuntimeException e) {
            finish(capture, "sampler-error", brief(e));
            return null;
        }
    }

    static void exit(Frame frame, boolean thrown) {
        if (frame == null) return;
        Capture capture = frame.capture;
        if (capture == null) return;
        // 回傳點先取時鐘：統計鎖的等待時間不能算成 Lua 的執行時間。
        long end = System.nanoTime();
        try {
            close(frame, capture, end, thrown);
        } catch (RuntimeException e) {
            // 這裡執行在遊戲 callback 的 finally 內；採樣失敗只能記錄，不得取代原回傳值或原例外。
            if (capture.error == null) capture.error = "sampler-error: " + brief(e);
        }
    }

    /**
     * 遊戲主迴圈每幀開頭一次（GameWindow.frameStep，只有客戶端掛）；相鄰兩次的間隔算一幀，含限幀與等待。
     * 這裡跑在主迴圈上：自己出錯只作廢這一輪的幀摘要，不影響遊戲與 Lua 統計。
     */
    static void frame() {
        MdcProfilerWatch.frame();
        if (!frameHookObserved) frameHookObserved = true;
        Capture capture = active;
        if (capture == null) return;
        // 和 exit 一樣先取時鐘：等統計鎖的時間不能挪到下一幀。
        long now = System.nanoTime();
        synchronized (capture.lock) {
            if (capture.closed || now >= capture.deadlineNs) return;
            FrameLog log = capture.frameLog;
            try {
                ThreadState state = LOCAL.get();
                // 開錄的可能是載入執行緒，所以認遊戲主執行緒；中途換了人就放棄，不把兩條執行緒接成一幀
                if (Thread.currentThread() != GameWindow.gameThread || state.threadId != capture.engineThread) log.valid = false;
                if (log.valid) log.mark(now, openHere(state, capture));
            } catch (RuntimeException e) {
                log.valid = false;
            }
        }
    }

    /** 自己這條執行緒上有沒有屬於這個 capture、還沒返回的框（含被略過的來源）；別的 capture 晚返回的不算。 */
    private static boolean openHere(ThreadState state, Capture capture) {
        for (int i = 0; i < state.depth; i++) if (state.frames[i].capture == capture) return true;
        return false;
    }

    private static final String UNPAIRED = "A named region was not paired before its Lua callback returned.";

    private static void close(Frame frame, Capture capture, long end, boolean thrown) {
        if (frame.owner.threadId != Thread.currentThread().threadId()) {
            finish(capture, "wrong-thread", "A profiler frame was closed from another thread.");
            return;
        }
        ThreadState state = frame.owner;
        if (state.depth - 1 > frame.slot) {
            // 這支是上一輪進來的，沒配對的具名區段開在現在這一輪：出錯的是現在這一輪。先替它收尾再回收，區段才會照還開著算
            Frame top = state.frames[state.depth - 1];
            if (top.named && top.capture != capture) finish(top.capture, "named-unbalanced", UNPAIRED);
        }
        boolean unbalanced = false;
        synchronized (capture.lock) {
            if (!frame.live) return;
            if (state.depth - 1 != frame.slot) {
                // 只回收尚未配對的具名 Frame；不碰 Kahlua 自己的 stack。
                while (state.depth - 1 > frame.slot && state.frames[state.depth - 1].named) {
                    Frame abandoned = state.frames[--state.depth];
                    if (abandoned.capture == capture && abandoned.source != null) {
                        if (!capture.closed) {
                            capture.openSelected--;
                            capture.dropped++;
                        }
                    }
                    abandoned.clear();
                    unbalanced = true;
                }
                if (state.depth - 1 != frame.slot) {
                    capture.error = "profiler-stack-mismatch";
                    return;
                }
                // 錯誤在這把鎖裡就寫下：放開鎖到下面收尾之間有人按停止的話，這一輪會寫成沒有錯
                if (!capture.closed && capture.error == null) capture.error = UNPAIRED;
            }
            long inclusive = Math.max(0, end - frame.startNs);
            long exclusive = Math.max(0, inclusive - frame.childNs);
            // Kahlua 把多數錯誤變成回傳值，不往外丟：看引擎的錯誤計數有沒有增加，扣掉子入口的。一次錯誤可能加好幾次，所以只記有沒有。
            // 計數是整個程式共用的：這一輪有第二條執行緒跑過 Lua 就分不出是誰的，之後只看有沒有往外丟，寧可少記也不算到別人頭上
            int errors = capture.threadIds.size() == 1 ? KahluaThread.errorCount - frame.errors : 0;
            state.depth--;
            if (state.depth > 0) {
                Frame parent = state.frames[state.depth - 1];
                if (parent.capture == capture) {
                    parent.childNs += inclusive;
                    parent.childErrors += errors;
                }
            }
            if (frame.source != null) {
                if (!capture.closed) {
                    capture.openSelected--;
                    Source source = frame.source;
                    source.calls++;
                    source.inclusiveNs += inclusive;
                    source.exclusiveNs += exclusive;
                    source.maxNs = Math.max(source.maxNs, inclusive);
                    if (thrown || errors > frame.childErrors) source.thrown++;
                    if (state.threadId == capture.engineThread) capture.frameLog.add(source, inclusive, exclusive);
                }
            }
            frame.clear();
        }
        if (unbalanced) finish(capture, "named-unbalanced", UNPAIRED);
    }

    public static long beginNamed(String label) {
        Capture capture = active;
        if (capture == null || overdue(capture)) return 0;
        if (label == null || label.isBlank() || label.length() > 128) {
            finish(capture, "invalid-label", "Named regions require a nonempty label of at most 128 characters.");
            return 0;
        }
        try {
            Frame frame;
            synchronized (capture.lock) {
                if (capture.closed) return 0;
                Source source = capture.named.get(label);
                if (source == null) {
                    if (!capture.filter.isEmpty() && !contains(label, capture.filter)) return 0;
                    if (capture.named.size() >= MAX_NAMED || capture.sources.size() >= MAX_SOURCES) {
                        capture.dropped++;
                        return 0;
                    }
                    source = new Source("named", "<named>", 0, clean(label, 128));
                    capture.named.put(label, source);
                    capture.sources.add(source);
                }
                frame = pushLocked(capture, source, true);
            }
            return frame == null ? 0 : frame.token;
        } catch (RuntimeException e) {
            finish(capture, "sampler-error", brief(e));
            return 0;
        }
    }

    public static void endNamed(long token) {
        if (token == 0) return;
        ThreadState state = LOCAL.get();
        Frame top = state.depth == 0 ? null : state.frames[state.depth - 1];
        if (top != null && top.named && top.token == token) {
            exit(top, false);
            return;
        }
        Capture capture = active;
        if (capture != null && token > capture.tokenFloor && token <= capture.lastToken) {
            finish(capture, "named-mismatch", "Named token does not belong to the current thread's top region.");
        }
        // 舊 capture 的 token 不可關掉下一輪的 Frame。
    }

    public static void onLuaReset() {
        MdcProfilerWatch.drop();
        Capture capture = active;
        if (capture != null) finish(capture, "lua-reset", "Lua environment was reset during capture.");
    }

    /** 呼叫端持有 capture.lock，而且 capture 還開著。回 null＝這次不量。 */
    private static Frame pushLocked(Capture capture, Source source, boolean named) {
        ThreadState state = LOCAL.get();
        while (state.depth > 0) {
            Frame top = state.frames[state.depth - 1];
            if (!top.named || !top.capture.closed) break;
            top.clear();
            state.depth--;
        }
        if (state.registeredCapture != capture.sequence) {
            if (overdue(capture)) return null;
            if (capture.threadIds.size() >= MAX_THREADS && !capture.threadIds.contains(state.threadId)) {
                capture.dropped++;
                return null;
            }
            capture.threadIds.add(state.threadId);
            state.registeredCapture = capture.sequence;
        }
        if (state.depth >= MAX_DEPTH) {
            if (!overdue(capture)) capture.dropped++;
            return null;
        }
        Frame frame = state.frames[state.depth];
        long token = named ? TOKENS.incrementAndGet() : 0;
        if (token > MAX_TOKEN) {
            capture.error = "named-token-space-exhausted";
            capture.dropped++;
            return null;
        }
        frame.capture = capture;
        frame.source = source;
        frame.named = named;
        frame.token = token;
        frame.childNs = 0;
        frame.childErrors = 0;
        frame.errors = KahluaThread.errorCount;
        frame.startNs = System.nanoTime();
        if (frame.startNs >= capture.deadlineNs) {
            frame.clear();
            return null;
        }
        frame.live = true;
        state.depth++;
        if (source != null) capture.openSelected++;
        if (named) capture.lastToken = token;
        return frame;
    }

    /**
     * 開錄前（遊戲執行緒上）建一次的索引：寫成 Events.X.Add(function … end) 的 callback，編譯出來的名稱都叫 Add，這裡記它註冊在哪些事件。
     * 只是註冊提示，不是觸發紀錄：共用同一個函式的事件分不出是哪一個呼叫的。開錄後才註冊的、讀不到清單時，名稱照舊是 Add。
     * 不留 Event、closure 與 environment；capture 收尾（含 Lua reset）就清空。
     */
    private static Map<Prototype, List<String>> eventCallbacks() {
        Map<Prototype, List<String>> index = new IdentityHashMap<>();
        try {
            ArrayList<zombie.Lua.Event> events = new ArrayList<>();
            LuaEventManager.getEvents(events, new HashMap<>());
            for (zombie.Lua.Event event : events) {
                String label = "Events." + event.name;
                for (LuaClosure callback : event.callbacks) {
                    if (!"Add".equals(callback.prototype.name)) continue;
                    List<String> labels = index.get(callback.prototype);
                    if (labels == null) {
                        if (index.size() >= MAX_EVENT_CALLBACKS) continue;
                        labels = new ArrayList<>(1);
                        index.put(callback.prototype, labels);
                    }
                    // 同一個事件的 callback 連著走訪：只要和最後一個不同就是新的事件
                    if (labels.isEmpty() || !labels.getLast().equals(label)) labels.add(label);
                }
            }
        } catch (RuntimeException e) {
            System.err.println("[MinidoracatDevProfiler] event names incomplete: " + brief(e));
        }
        return index;
    }

    private static Source sourceLocked(Capture capture, Prototype prototype) {
        Source known = capture.byPrototype.get(prototype);
        if (known != null) return known;
        if (capture.skipped.containsKey(prototype) || overdue(capture)) return null;
        String file = fileOf(prototype);
        String name = prototype.name == null ? "" : prototype.name;
        boolean internal = contains(file, "MinidoracatDevProfiler");
        boolean skipInternal = internal && !contains(capture.filter, "DevProfiler");
        List<String> events = capture.events.get(prototype);
        boolean matches = capture.filter.isEmpty() || contains(file, capture.filter) || contains(name, capture.filter)
                || events != null && events.stream().anyMatch(event -> contains(event, capture.filter));
        if (skipInternal || !matches) {
            if (capture.skipped.size() < MAX_SKIPPED) {
                capture.skipped.put(prototype, Boolean.TRUE);
                if (skipInternal) capture.internal++;
            }
            return null;
        }
        if (capture.sources.size() >= MAX_SOURCES) {
            capture.dropped++;
            return null;
        }
        String[] place = place(file);
        if (events != null) name = events.getFirst() + (events.size() == 1 ? "" : " +" + (events.size() - 1));
        int line = prototype.lines != null && prototype.lines.length > 0 ? Math.max(0, prototype.lines[0]) : 0;
        Source source = new Source(place[0], place[1], line, clean(name, 120));
        capture.byPrototype.put(prototype, source);
        capture.sources.add(source);
        return source;
    }

    static String fileOf(Prototype prototype) {
        se.krka.kahlua.vm.ChunkOrigin origin = prototype.origin;
        return origin != null && origin.filename() != null ? origin.filename()
                : origin != null && origin.file() != null ? origin.file() : "<unknown>";
    }

    /**
     * mods/名字/版本或 common/media/lua：引擎只載這兩種資料夾（ZomboidFileSystem.loadMod、getGameVersionIntFromName）。
     * 只認最外面那個：玩家的安裝與存檔資料夾、MOD 自己的子資料夾都可能也叫 mods 或 media。
     */
    private static final Pattern MOD_ROOT = Pattern.compile("(?i)/mods/([^/]+)/(?:common|\\d+(?:\\.[^/]*)?)/media/lua/");

    /** {MOD 資料夾名, 它底下的路徑}；不在 mods 資料夾裡的是 vanilla 和原本的路徑。 */
    static String[] place(String file) {
        String path = file.replace('\\', '/');
        Matcher root = MOD_ROOT.matcher(path);
        return root.find() ? new String[] { clean(root.group(1), 120), clean(path.substring(root.end(1) + 1), 512) }
                : new String[] { "vanilla", clean(path, 512) };
    }

    private static void ensureWorker() {
        if (worker != null) return;
        worker = new ScheduledThreadPoolExecutor(1, action -> {
            Thread thread = new Thread(action, "MdcProfiler-control");
            thread.setDaemon(true);
            return thread;
        });
        worker.setRemoveOnCancelPolicy(true);
        // 一次只允許一份 recording 或 saving；佇列至多有該份 deadline 與匯出。
    }

    /**
     * 收尾那一刻 state 那條執行緒上還沒返回、屬於這個 capture 的入口（巢狀入口與開著的具名區段都算）；呼叫端持有 capture.lock。
     * 這些呼叫是被收尾截斷，不是資料缺口：不算 unfinished，本身也不進統計（close 看到 closed 就不記）。
     * stop 一定是從某個 Lua callback 裡呼叫的（按鈕、指令、事件），免計呼叫 stop 的那條；到期免計開錄的那條，也就是遊戲執行緒
     * （client 由 Lua bridge 開錄，伺服器指令只在 GameServer.mainThread 執行），期限隨時可能落在它的 callback 中間。
     * 別條執行緒上還沒返回的入口照算。掃整排 Frame、不讀 depth：期限任務在另一條執行緒，depth 也會在別的 capture 的鎖下變動。
     */
    private static long openOn(ThreadState state, Capture capture) {
        long open = 0;
        for (Frame frame : state.frames) {
            if (frame.live && frame.capture == capture && frame.source != null) open++;
        }
        return open;
    }

    private static void finish(Capture capture, String reason, String error) { finish(capture, reason, error, null); }

    private static void finish(Capture capture, String reason, String error, ThreadState excused) {
        synchronized (LIFECYCLE) {
            synchronized (capture.lock) {
                if (capture.closed) return;
                capture.closed = true;
                capture.endNs = System.nanoTime();
                // 由單調時鐘推：錄製中系統校時的話，兩次 Instant.now() 之間不是實際錄製長度，引擎樣本的時間窗會跟著錯
                capture.endUtc = Instant.parse(capture.startUtc).plusNanos(capture.endNs - capture.startNs).toString();
                capture.stopReason = reason;
                // 結案當下就定案：停錄後才第一次打到幀掛點，不能改變這一輪有沒有幀欄位
                capture.frameLog.hooked = frameHookObserved;
                if (error != null && capture.error == null) capture.error = error;
                capture.unfinished = capture.openSelected - (excused == null ? 0 : openOn(excused, capture));
                capture.dropped += capture.unfinished;
                capture.state = "saving";
                capture.events.clear();
                if (active == capture) active = null;
                if (capture.expiry != null) capture.expiry.cancel(false);
            }
            worker.execute(() -> export(capture));
        }
    }

    private static void export(Capture capture) {
        try {
            List<Row> rows;
            synchronized (capture.lock) {
                rows = rowsLocked(capture);
                capture.finalRows = rows;
                capture.frameSummary = capture.frameLog.summary(capture);
                capture.frameLog = null;
                capture.byPrototype.clear();
                capture.skipped.clear();
                capture.named.clear();
                capture.sources.clear();
            }
            try (BufferedWriter csv = Files.newBufferedWriter(capture.output.resolve("summary.csv"), StandardCharsets.UTF_8)) {
                csv.write("mod,file,line,name,calls,inclusive_ms,exclusive_ms,max_ms,thrown\n");
                for (Row row : rows) {
                    csv.write(quote(row.mod) + "," + quote(row.file) + "," + row.line + "," + quote(row.name)
                            + "," + row.calls + "," + milliseconds(row.inclusiveNs) + "," + milliseconds(row.exclusiveNs)
                            + "," + milliseconds(row.maxNs) + "," + row.thrown + "\n");
                    SourceEvent event = new SourceEvent();
                    event.captureId = capture.id;
                    event.mod = row.mod;
                    event.file = row.file;
                    event.line = row.line;
                    event.name = row.name;
                    event.calls = row.calls;
                    event.inclusiveNs = row.inclusiveNs;
                    event.exclusiveNs = row.exclusiveNs;
                    event.maxNs = row.maxNs;
                    event.thrown = row.thrown;
                    event.commit();
                }
            }
            long dumpNs = System.nanoTime();
            capture.recording.stop();
            capture.recording.dump(capture.output.resolve("capture.jfr"));
            capture.recording.close();
            // 先存一份沒有引擎摘要的：這條是 daemon 執行緒，解析 JFR 時遊戲剛好關掉的話，Lua 的結果還是完整的
            writeMetadata(capture, rows.size(), MdcProfilerJfr.unavailable());
            long engineNs = System.nanoTime();
            MdcProfilerJfr engine = MdcProfilerJfr.export(capture.output, capture.engineThread,
                    Instant.parse(capture.startUtc), Instant.parse(capture.endUtc));
            long doneNs = System.nanoTime();
            try {
                writeMetadata(capture, rows.size(), engine);
            } catch (IOException e) {
                engine = MdcProfilerJfr.failed("write", e); // 檔案還是上面那一份：Lua 結果完整，只少引擎摘要
            }
            capture.engine = engine;
            capture.state = capture.error == null ? "complete" : "error";
            System.out.println("[MinidoracatDevProfiler] saved " + capture.id + " rows=" + rows.size() + " dropped=" + capture.dropped
                    + " engine=" + capture.engine.summary.get("engineStatus")
                    + " dumpMs=" + (engineNs - dumpNs) / 1_000_000 + " engineMs=" + (doneNs - engineNs) / 1_000_000);
        } catch (Throwable e) {
            // Error 也要離開 saving，不然這次執行再也不能開錄；記完照常外拋
            if (capture.engine == null) capture.engine = MdcProfilerJfr.unavailable();
            synchronized (capture.lock) {
                capture.error = "export-failed: " + brief(e);
                capture.state = "error";
            }
            System.err.println("[MinidoracatDevProfiler] " + capture.error);
            if (e instanceof Error fatal) throw fatal;
        } finally {
            capture.recording.close();
        }
    }

    private static void writeMetadata(Capture capture, int rows, MdcProfilerJfr engine) throws IOException {
        JSONObject metadata = new JSONObject();
        metadata.put("schemaVersion", 1).put("captureId", capture.id).put("side", capture.side)
                .put("pzVersion", capture.pzVersion).put("jvmVersion", System.getProperty("java.runtime.version"))
                .put("startUtc", capture.startUtc).put("endUtc", capture.endUtc)
                .put("durationSeconds", (capture.endNs - capture.startNs) / 1_000_000_000d)
                .put("requestedSeconds", capture.seconds).put("filter", capture.filter)
                .put("dropped", capture.dropped).put("unfinished", capture.unfinished)
                .put("error", capture.error == null ? JSONObject.NULL : capture.error)
                .put("complete", capture.dropped == 0 && capture.error == null)
                .put("rowsWritten", rows).put("threads", capture.threadIds.size())
                .put("unattributed", capture.unattributed).put("internalRowsSuppressed", capture.internal)
                .put("patchVersion", MdcPatchBuildInfo.VERSION).put("patchBuilt", MdcPatchBuildInfo.BUILT)
                .put("jarSha256", MdcPatchBuildInfo.JAR_SHA256).put("stopReason", capture.stopReason).put("jfr", true)
                .put("sourceLimit", MAX_SOURCES).put("engineThreadId", capture.engineThread);
        engine.summary.forEach(metadata::put);
        engine.fileSummary.forEach(metadata::put);
        capture.frameSummary.forEach(metadata::put);
        replace(capture.output.resolve("metadata.json"), metadata.toString(2));
    }

    /** 先寫 .tmp 再換名：寫到一半失敗時，不會留下看起來像成品的半截檔。要用 ATOMIC_MOVE：REPLACE_EXISTING 是先刪舊檔再搬，搬失敗時連舊的那份都沒了。 */
    static void replace(Path target, String text) throws IOException {
        Path partial = target.resolveSibling(target.getFileName() + ".tmp");
        try {
            Files.writeString(partial, text, StandardCharsets.UTF_8);
            Files.move(partial, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | RuntimeException e) {
            try { Files.deleteIfExists(partial); } catch (IOException ignored) { /* 留下 .tmp 不會被當成成品 */ }
            throw e;
        }
    }

    private static List<Row> rowsLocked(Capture capture) {
        List<Source> ranked = new ArrayList<>();
        for (Source source : capture.sources) {
            if (source.calls > 0) ranked.add(source);
        }
        ranked.sort(Comparator.comparingLong((Source source) -> source.inclusiveNs).reversed());
        List<Row> rows = new ArrayList<>(ranked.size());
        for (Source source : ranked) {
            rows.add(new Row(source));
            source.row = rows.size();
        }
        return List.copyOf(rows);
    }

    private static Map<String, Object> head(Capture capture) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("apiVersion", API_VERSION);
        result.put("observed", hookObserved);
        result.put("captureId", capture == null ? "" : capture.id);
        result.put("state", capture == null ? "idle" : capture.state);
        return result;
    }

    private static Map<String, Object> failure(String code, String error) {
        Map<String, Object> result = head(active == null ? last : active);
        result.put("ok", false);
        result.put("code", code);
        result.put("error", error);
        return result;
    }

    private static boolean contains(String value, String needle) {
        for (int i = 0; i <= value.length() - needle.length(); i++) {
            if (value.regionMatches(true, i, needle, 0, needle.length())) return true;
        }
        return false;
    }

    static String clean(String value, int limit) {
        String result = value.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ');
        if (result.length() <= limit) return result;
        // 不切開代理對：剩半個字元的字串寫不成 UTF-8，整份 summary.csv 會跟著失敗
        return result.substring(0, Character.isHighSurrogate(result.charAt(limit - 1)) ? limit - 1 : limit);
    }
    static String quote(String value) { return "\"" + value.replace("\"", "\"\"") + "\""; }
    private static String milliseconds(long value) { return BigDecimal.valueOf(value, 6).toPlainString(); }
    static String brief(Throwable error) { return clean(error.getClass().getSimpleName() + ": " + error.getMessage(), 240); }

    static final class Frame {
        final ThreadState owner;
        final int slot;
        Capture capture;
        Source source;
        long startNs, childNs, token;
        int errors, childErrors;
        boolean named, live;
        Frame(ThreadState owner, int slot) { this.owner = owner; this.slot = slot; }
        void clear() { capture = null; source = null; named = false; live = false; token = 0; }
    }

    private static final class ThreadState {
        final long threadId = Thread.currentThread().threadId();
        final Frame[] frames = new Frame[MAX_DEPTH];
        long registeredCapture;
        int depth;
        ThreadState() { for (int i = 0; i < frames.length; i++) frames[i] = new Frame(this, i); }
    }

    private static final class Source {
        final String mod, file, name;
        final int line;
        long calls, inclusiveNs, exclusiveNs, maxNs, thrown;
        // 只屬於第 frameMark 幀的小計，由 FrameLog 歸零
        long frameMark, frameSelfNs, frameCalls;
        // 最後一次排行的列序號，1 起算；匯出時就是 summary.csv 的資料列
        int row;
        Source(String mod, String file, int line, String name) { this.mod = mod; this.file = file; this.line = line; this.name = name; }
    }

    /**
     * 幀間隔與最長的五幀。只由遊戲主執行緒寫，都在 capture.lock 內；固定五格、不配置物件。
     * 開錄後第一次 mark 之前、最後一次 mark 之後的不是完整的一幀，不算。
     */
    private static final class FrameLog {
        final Stall[] longest = new Stall[MAX_STALLS];
        boolean valid = true, attributed = true, hooked;
        long marks, startNs, totalNs, luaNs, topCallNs;
        Source topSelf, topCall;
        FrameLog() { for (int i = 0; i < longest.length; i++) longest[i] = new Stall(); }

        void mark(long now, boolean open) {
            // 有框跨過幀界：它的時間分不出該算哪一幀，這一輪只留幀長
            if (open) attributed = false;
            if (marks > 0) {
                long gap = now - startNs;
                if (gap <= 0) { valid = false; return; }
                totalNs += gap;
                int at = (int) Math.min(marks - 1, MAX_STALLS);
                if (at < MAX_STALLS || gap > longest[at - 1].gapNs) keep(Math.min(at, MAX_STALLS - 1), gap);
            }
            marks++;
            startNs = now;
            luaNs = 0;
            topSelf = topCall = null;
        }

        /** 從 at 這格往前插到定位；同長的留先發生的在前。 */
        private void keep(int at, long gap) {
            Stall stall = longest[at];
            for (; at > 0 && longest[at - 1].gapNs < gap; at--) longest[at] = longest[at - 1];
            longest[at] = stall;
            stall.startNs = startNs; stall.gapNs = gap; stall.luaNs = luaNs;
            stall.self = topSelf; stall.call = topCall; stall.callNs = topCallNs;
            if (topSelf != null) { stall.selfNs = topSelf.frameSelfNs; stall.calls = topSelf.frameCalls; }
        }

        void add(Source source, long inclusive, long exclusive) {
            if (marks == 0 || !attributed) return;
            luaNs += exclusive;
            if (source.frameMark != marks) { source.frameMark = marks; source.frameSelfNs = source.frameCalls = 0; }
            source.frameSelfNs += exclusive;
            source.frameCalls++;
            if (topSelf == null || source.frameSelfNs > topSelf.frameSelfNs) topSelf = source;
            if (topCall == null || inclusive > topCallNs) { topCall = source; topCallNs = inclusive; }
        }

        /** 在 rowsLocked 排好最後的列之後呼叫。沒掛到幀掛點（伺服器）或幀長不可信時回空的：三個欄位整組不出現。 */
        Map<String, Object> summary(Capture capture) {
            if (!valid || !hooked) return Map.of();
            long frames = Math.max(0, marks - 1);
            boolean lua = attributed && capture.filter.isEmpty() && capture.dropped == 0;
            List<Map<String, Object>> stalls = new ArrayList<>(MAX_STALLS);
            for (int i = 0; i < Math.min(frames, MAX_STALLS); i++) {
                Stall stall = longest[i];
                Map<String, Object> value = new LinkedHashMap<>();
                value.put("atSeconds", (stall.startNs - capture.startNs) / 1_000_000_000d);
                value.put("ms", stall.gapNs / 1_000_000d);
                if (lua) {
                    value.put("luaMs", stall.luaNs / 1_000_000d);
                    if (stall.self != null) {
                        value.put("sourceRow", stall.self.row); value.put("selfMs", stall.selfNs / 1_000_000d); value.put("calls", stall.calls);
                        value.put("maxRow", stall.call.row); value.put("maxMs", stall.callNs / 1_000_000d);
                    }
                }
                stalls.add(Collections.unmodifiableMap(value));
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("frames", frames);
            result.put("frameSeconds", totalNs / 1_000_000_000d);
            // 每次 snapshot 都交出同一份，呼叫者不能改到它
            result.put("stalls", Collections.unmodifiableList(stalls));
            return result;
        }
    }

    private static final class Stall {
        long startNs, gapNs, luaNs, selfNs, calls, callNs;
        Source self, call;
    }

    private static final class Row {
        final String mod, file, name;
        final int line;
        final long calls, inclusiveNs, exclusiveNs, maxNs, thrown;
        Row(Source source) {
            mod = source.mod; file = source.file; line = source.line; name = source.name;
            calls = source.calls; inclusiveNs = source.inclusiveNs; exclusiveNs = source.exclusiveNs;
            maxNs = source.maxNs; thrown = source.thrown;
        }
        Map<String, Object> values() {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("mod", mod); row.put("file", file); row.put("line", line); row.put("name", name);
            row.put("calls", calls); row.put("inclusiveMs", inclusiveNs / 1_000_000d);
            row.put("exclusiveMs", exclusiveNs / 1_000_000d); row.put("maxMs", maxNs / 1_000_000d); row.put("thrown", thrown);
            return row;
        }
    }

    private static final class Capture {
        final Object lock = new Object();
        final long sequence, startNs, deadlineNs, tokenFloor;
        final String id, filter, startUtc, side, pzVersion;
        // 開錄的那條執行緒（建構在 start 裡）：到期時它還開著的入口免計（openOn）
        final ThreadState starter = LOCAL.get();
        // 引擎摘要與幀摘要只看遊戲主執行緒：客戶端載入期間 Lua 事件跑在載入執行緒，那時開錄不能拿開錄的那條；伺服器指令只在主執行緒執行
        final long engineThread = GameServer.server || GameWindow.gameThread == null
                ? starter.threadId : GameWindow.gameThread.threadId();
        final double seconds;
        final Path output;
        final Recording recording;
        final IdentityHashMap<Prototype, Source> byPrototype = new IdentityHashMap<>();
        final IdentityHashMap<Prototype, Boolean> skipped = new IdentityHashMap<>();
        final Map<Prototype, List<String>> events;
        final Map<String, Source> named = new HashMap<>();
        final List<Source> sources = new ArrayList<>();
        final Set<Long> threadIds = new HashSet<>();
        volatile String state = "recording", error;
        volatile boolean closed;
        volatile long lastToken;
        long endNs, dropped, unfinished, unattributed, internal, openSelected;
        String endUtc, stopReason;
        List<Row> finalRows;
        FrameLog frameLog = new FrameLog();
        Map<String, Object> frameSummary = Map.of();
        MdcProfilerJfr engine;
        ScheduledFuture<?> expiry;
        Capture(long sequence, String id, String filter, double seconds, long start, Path output,
                String side, String pzVersion, Recording recording, Map<Prototype, List<String>> events) {
            this.events = events;
            this.sequence = sequence; this.id = id; this.filter = filter; this.seconds = seconds;
            this.startNs = start; this.deadlineNs = start + (long) (seconds * 1_000_000_000d);
            this.output = output; this.side = side; this.pzVersion = pzVersion; this.recording = recording;
            this.startUtc = Instant.now().toString(); this.tokenFloor = TOKENS.get();
        }
    }

    /** 只在匯出時每個來源一顆事件；原始 ns 不經 UI 的 ms 反轉換。 */
    @jdk.jfr.Name("Minidoracat.LuaSourceAggregate")
    @jdk.jfr.Label("Minidoracat Lua Source Aggregate")
    @jdk.jfr.Category({"Minidoracat", "Dev Profiler"})
    @jdk.jfr.StackTrace(false)
    public static final class SourceEvent extends Event {
        public String captureId, mod, file, name;
        public int line;
        public long calls, thrown;
        @jdk.jfr.Timespan(jdk.jfr.Timespan.NANOSECONDS) public long inclusiveNs;
        @jdk.jfr.Timespan(jdk.jfr.Timespan.NANOSECONDS) public long exclusiveNs;
        @jdk.jfr.Timespan(jdk.jfr.Timespan.NANOSECONDS) public long maxNs;
    }
}
