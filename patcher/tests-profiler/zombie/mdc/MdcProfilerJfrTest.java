package zombie.mdc;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import jdk.jfr.consumer.RecordingFile;
import se.krka.kahlua.vm.JavaFunction;
import zombie.mdc.MdcProfilerJfr.Method;
import zombie.mdc.MdcProfilerJfr.Tally;
import static zombie.mdc.ProfilerTestSupport.*;

/** 引擎熱點摘要：統計定義用固定堆疊驗，讀檔與輸出用真 JFR 驗（只驗計數合法，不斷言取樣必中哪個方法）。 */
public final class MdcProfilerJfrTest {
    private static final Instant FROM = Instant.parse("2026-01-01T00:00:00Z"), TO = Instant.parse("2026-01-01T00:00:10Z");
    private static volatile long sink;

    public static void main(String[] args) throws Exception {
        Path cache = cache();
        try {
            fixedStacksCountOncePerSample();
            onlyTheStarterThreadInsideTheWindow();
            rankingKeepsUpperMethods();
            hiddenClassAddressesAreDropped();
            Path real = realCaptureIsConsistent();
            readFailuresAreShortCodes(real);
            writeFailureKeepsLuaComplete();
            failedReplaceKeepsTheOldFile();
            loadingThreadStartStillNamesTheGameThread();
            System.out.println("PASS profiler engine summary: recursion/self/total, thread and window filter, ranking union, hidden class names, real JFR counts, and read/write failures that leave the Lua result complete");
        } finally { clean(cache); }
    }

    private static Tally tally() { return new Tally(7, FROM, TO); }
    private static Method method(List<Method> rows, String name) {
        return rows.stream().filter(row -> row.name().equals(name)).findFirst().orElseThrow(() -> new AssertionError("missing " + name + ": " + rows));
    }

    private static void fixedStacksCountOncePerSample() {
        Tally tally = tally();
        tally.add(List.of("a.leaf", "a.recurse", "a.recurse", "a.root"), false);
        tally.add(List.of("a.recurse", "a.recurse", "a.root"), true);
        tally.add(List.of(), false);
        List<Method> rows = tally.ranked(100);
        require(tally.samples == 2 && tally.missing == 1 && tally.truncated == 1, "samples, missing and truncated stacks were mixed up");
        require(rows.size() == 3 && method(rows, "a.leaf").equals(new Method("a.leaf", 1, 1))
                && method(rows, "a.recurse").equals(new Method("a.recurse", 1, 2))
                && method(rows, "a.root").equals(new Method("a.root", 0, 2)), "recursion was counted twice or the leaf lost its own sample: " + rows);
    }

    private static void onlyTheStarterThreadInsideTheWindow() {
        Tally tally = tally();
        require(tally.wants(7, FROM) && tally.wants(7, TO.minusNanos(1)), "a sample inside the recording was refused");
        require(!tally.wants(7, FROM.minusNanos(1)) && !tally.wants(7, TO), "start or stop overhead entered the summary");
        require(!tally.wants(8, FROM), "another thread entered the summary");
    }

    /** 300 個只有自身樣本的葉方法，加上一個自身為 0、每個樣本都經過的上層方法。 */
    private static void rankingKeepsUpperMethods() {
        Tally tally = tally();
        for (int i = 0; i < 300; i++) {
            for (int n = 0; n <= i % 3; n++) tally.add(List.of("leaf.m" + (1000 + i), "engine.frame"), false);
        }
        List<Method> file = tally.ranked(MdcProfilerJfr.FILE_ROWS), top = tally.ranked(MdcProfilerJfr.SNAPSHOT_ROWS);
        require(file.size() == 100 && top.size() == 50 && file.containsAll(top), "the snapshot is not a subset of engine.csv");
        require(method(top, "engine.frame").equals(new Method("engine.frame", 0, 600)), "a method that dominates by total disappeared");
        require(file.getFirst().equals(new Method("leaf.m1002", 3, 3)) && file.getLast().name().equals("engine.frame"), "rows are not ordered by self samples: " + file);
        List<String> ties = file.stream().filter(row -> row.self() == 3).map(Method::name).toList();
        require(ties.size() == 99 && ties.equals(ties.stream().sorted().toList()), "equal methods are not in a stable order");
        require(tally().ranked(100).isEmpty(), "an empty summary has rows");
    }

    private static void hiddenClassAddressesAreDropped() {
        require(MdcProfilerJfr.methodName("zombie.GameWindow$$Lambda.0x000000000a2d0e88", "run").equals("zombie.GameWindow$$Lambda.run")
                && MdcProfilerJfr.methodName("java.lang.invoke.LambdaForm$MH/0x1f", "invoke").equals("java.lang.invoke.LambdaForm$MH.invoke")
                && MdcProfilerJfr.methodName("zombie.iso.IsoCell$0x", "render").equals("zombie.iso.IsoCell$0x.render"),
                "engine method names keep a per-launch address or lose a real class name");
    }

    // 遊戲執行緒與同名的另一條執行緒各跑自己的方法：只有開錄的那條可以出現
    private static long burnStarter(int depth, long until) {
        if (depth > 0) return burnStarter(depth - 1, until) + 1;
        long n = 0;
        while (System.nanoTime() < until) n += Long.numberOfTrailingZeros(n | 64);
        return n;
    }
    private static long burnOther(long until) {
        long n = 0;
        while (System.nanoTime() < until) n += Long.numberOfLeadingZeros(n | 64);
        return n;
    }

    private static Path realCaptureIsConsistent() throws Exception {
        LuaContext lua = context();
        lua.env.rawset("burn", (JavaFunction) (frame, count) -> { sink += burnStarter(5, System.nanoTime() + 2_000_000_000L); return 0; });
        var closure = lua.compile("/mods/EngineProbe/42/media/lua/client/burn.lua", "burn(); return true");
        Path directory = null;
        for (int round = 0; round < 3; round++) {
            Thread other = new Thread(() -> sink += burnOther(System.nanoTime() + 2_000_000_000L), Thread.currentThread().getName());
            start(30, "EngineProbe");
            require(!snapshot().containsKey("engineStatus") && !snapshot().containsKey("engineRows"), "a running capture claimed an engine summary");
            other.start();
            lua.call(closure);
            other.join();
            directory = output();
            stop();
            // 機器被佔滿時一輪可能一個樣本都沒有；三輪都沒有就是讀錯了。error 不重試，留給下面報出來
            if (!"no_samples".equals(snapshot().get("engineStatus"))) break;
        }
        var meta = metadata(directory);
        Map<String, Object> full = snapshot(), light = MdcProfiler.snapshot(1);
        require("ok".equals(full.get("engineStatus")) && meta.getString("engineStatus").equals("ok") && !meta.has("engineError"),
                "a busy capture has no engine summary: " + meta);
        require(meta.getLong("engineThreadId") == Thread.currentThread().threadId(), "the summary names the wrong thread");
        for (String key : List.of("engineSamples", "engineMissingStacks", "engineTruncatedStacks")) {
            require(number(full, key) == meta.getLong(key) && number(light, key) == meta.getLong(key), key + " differs between the snapshot and metadata");
        }
        require(!light.containsKey("engineRows"), "the light snapshot carries the method list");
        long samples = meta.getLong("engineSamples");
        List<String> csv = Files.readAllLines(directory.resolve("engine.csv"));
        require(csv.getFirst().equals("method,self_samples,total_samples") && csv.size() == meta.getInt("engineRowsWritten") + 1
                && csv.size() <= 101 && meta.getInt("engineMethodsTotal") >= csv.size() - 1, "engine.csv does not match metadata: " + meta);
        List<String> rows = new ArrayList<>();
        long self = 0;
        for (String line : csv.subList(1, csv.size())) {
            String[] cells = line.split(",");
            long own = Long.parseLong(cells[1]), total = Long.parseLong(cells[2]);
            require(cells.length == 3 && own >= 0 && own <= total && total > 0 && total <= samples, "illegal counts: " + line);
            require(!line.contains("burnOther"), "a thread with the same name entered the summary");
            self += own;
            rows.add(cells[0] + own + "/" + total);
        }
        require(self <= samples && (meta.getInt("engineMethodsTotal") > csv.size() - 1 || self == samples), "self samples do not add up to the denominator");
        @SuppressWarnings("unchecked")
        var shown = (List<Map<String, Object>>) full.get("engineRows");
        require(!shown.isEmpty() && shown.size() <= 50 && shown.stream().allMatch(row ->
                rows.contains("\"" + row.get("method") + "\"" + row.get("selfSamples") + "/" + row.get("totalSamples"))), "snapshot rows are missing from engine.csv: " + shown);
        // 同一個檔直接數：分母是這條執行緒、時間窗內有堆疊的樣本
        long counted = 0;
        Instant from = Instant.parse(meta.getString("startUtc")), to = Instant.parse(meta.getString("endUtc"));
        java.util.Set<String> kinds = new java.util.HashSet<>();
        for (var event : RecordingFile.readAllEvents(directory.resolve("capture.jfr"))) {
            kinds.add(event.getEventType().getName());
            if (event.getEventType().getName().equals("jdk.ExecutionSample") && event.getStackTrace() != null
                    && event.getThread("sampledThread").getJavaThreadId() == Thread.currentThread().threadId()
                    && !event.getStartTime().isBefore(from) && event.getStartTime().isBefore(to)) counted++;
        }
        require(counted == samples, "the denominator is not this thread's samples: " + samples + " vs " + counted);
        // 只有用得到的事件：別的 MOD 登記的、環境變數與行程清單都不在檔案裡
        kinds.removeAll(java.util.Set.of("jdk.ExecutionSample", "jdk.GarbageCollection", "jdk.GCPhasePause", "jdk.RetransformClasses", "jdk.SafepointBegin"));
        require(kinds.equals(java.util.Set.of("Minidoracat.LuaSourceAggregate")), "the recording holds events nobody reads: " + kinds);
        require(!Files.exists(directory.resolve("engine.csv.tmp")), "the temporary file was left behind");
        return directory;
    }

    private static void readFailuresAreShortCodes(Path real) throws Exception {
        Path broken = Files.createDirectory(real.resolveSibling("broken"));
        require("read".equals(MdcProfilerJfr.export(broken, 1, FROM, TO).summary.get("engineError")), "a missing recording was not a read error");
        Files.writeString(broken.resolve("capture.jfr"), "not a recording, only text that is long enough to hold a chunk header ....................");
        var failed = MdcProfilerJfr.export(broken, 1, FROM, TO);
        require("error".equals(failed.summary.get("engineStatus")) && "read".equals(failed.summary.get("engineError"))
                && !failed.summary.containsKey("engineSamples") && failed.fileSummary.isEmpty() && failed.rows.isEmpty()
                && !Files.exists(broken.resolve("engine.csv")), "a broken recording did not fail cleanly: " + failed.summary);
        // JDK 的 RecordingFile 建構失敗時不關檔，Windows 上要等 GC 收掉才刪得了（await 成功後會再問一次條件，所以先看檔案在不在）
        var held = broken.resolve("capture.jfr").toFile();
        await(() -> { System.gc(); return !held.exists() || held.delete(); }, "the broken recording to be released");
        // 讀得到檔、但沒有這條執行緒的樣本：不是錯誤，也不是零成本
        Files.copy(real.resolve("capture.jfr"), broken.resolve("capture.jfr"));
        var none = MdcProfilerJfr.export(broken, Long.MAX_VALUE, Instant.EPOCH, Instant.now());
        require("no_samples".equals(none.summary.get("engineStatus")) && none.summary.get("engineSamples").equals(0L)
                && none.fileSummary.get("engineRowsWritten").equals(0)
                && Files.readString(broken.resolve("engine.csv")).equals("method,self_samples,total_samples\n"), "no samples was reported as something else: " + none.summary);
    }

    /** 客戶端載入期間的 Lua 事件跑在載入執行緒；那時開錄，引擎摘要仍要看遊戲主執行緒。 */
    private static void loadingThreadStartStillNamesTheGameThread() throws Exception {
        Thread game = new Thread(() -> {}, "game");
        zombie.GameWindow.gameThread = game;
        try {
            start(30, "EngineProbe");
            Path directory = output();
            stop();
            require(metadata(directory).getLong("engineThreadId") == game.threadId(), "the summary followed the thread that started the capture");
        } finally { zombie.GameWindow.gameThread = null; }
    }

    private static void writeFailureKeepsLuaComplete() throws Exception {
        LuaContext lua = context();
        var closure = lua.compile("/mods/EngineProbe/42/media/lua/client/kept.lua", "return 1");
        start(30, "EngineProbe");
        lua.call(closure);
        Path directory = output();
        // 真實的目錄／檔案衝突：engine.csv 換不上去
        Files.createDirectories(directory.resolve("engine.csv").resolve("occupied"));
        stop();
        var meta = metadata(directory);
        require("complete".equals(snapshot().get("state")) && "".equals(snapshot().get("error")) && meta.getBoolean("complete") && meta.isNull("error")
                && meta.getInt("rowsWritten") == 1 && Files.readString(directory.resolve("summary.csv")).contains("kept.lua"),
                "an engine failure spoiled the Lua result: " + meta);
        require("error".equals(meta.getString("engineStatus")) && "write".equals(meta.getString("engineError")) && !meta.has("engineSamples")
                && !meta.has("engineRowsWritten") && "write".equals(snapshot().get("engineError")) && !snapshot().containsKey("engineRows"),
                "a failed engine.csv was not reported: " + meta);
        require(!Files.exists(directory.resolve("engine.csv.tmp")) && !Files.exists(directory.resolve("metadata.json.tmp")), "the failed write left its temporary file");
    }

    /** 換名失敗時原本那份要還在。別的程式開著 .tmp 會讓 Windows 搬不動；其他系統擋不住，就只驗換成功。 */
    private static void failedReplaceKeepsTheOldFile() throws Exception {
        Path target = Files.createTempDirectory("mdc-replace").resolve("metadata.json");
        MdcProfiler.replace(target, "old");
        String expected = "new";
        try (var held = new java.io.RandomAccessFile(target + ".tmp", "rw")) {
            MdcProfiler.replace(target, "new");
        } catch (java.io.IOException e) {
            expected = "old";
        }
        require(Files.readString(target).equals(expected), "a failed replace lost the previous file");
    }
}
