package zombie.mdc;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import jdk.jfr.consumer.RecordedClass;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordedMethod;
import jdk.jfr.consumer.RecordedStackTrace;
import jdk.jfr.consumer.RecordedThread;
import jdk.jfr.consumer.RecordingFile;

/**
 * 引擎熱點摘要：匯出時在背景讀剛寫好的 capture.jfr，統計遊戲主執行緒的 jdk.ExecutionSample，寫成 engine.csv。
 * 這是取樣到的方法占比，不是計時，也不分 MOD。分母只有 samples；逐方法的 total 會互相重疊，不能相加。
 * 讀取、解析、寫入失敗只讓 engineStatus 變成 error，不動 Lua 結果；VirtualMachineError 照常外拋。
 */
final class MdcProfilerJfr {
    static final int FILE_ROWS = 100;
    static final int SNAPSHOT_ROWS = 50;
    // 隱藏類別（lambda、LambdaForm）名稱尾端是記憶體位址，每次啟動都不同：不去掉的話兩份錄製對不起來
    private static final Pattern HIDDEN_ADDRESS = Pattern.compile("[./+]0x[0-9a-f]+$");

    record Method(String name, long self, long total) {
        Map<String, Object> values() {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("method", name); row.put("selfSamples", self); row.put("totalSamples", total);
            return row;
        }
    }

    /** snapshot 與 metadata 共用的欄位；ok 與 no_samples 才有計數，error 只有短碼。 */
    final Map<String, Object> summary = new LinkedHashMap<>();
    /** 只寫進 metadata 的欄位。 */
    final Map<String, Object> fileSummary = new LinkedHashMap<>();
    /** 詳細快照的列；只有 ok 才不是空的。 */
    final List<Method> rows;

    private MdcProfilerJfr(String error) {
        summary.put("engineStatus", "error");
        summary.put("engineError", error);
        rows = List.of();
    }

    private MdcProfilerJfr(Tally tally, int written) {
        summary.put("engineStatus", tally.samples > 0 ? "ok" : "no_samples");
        summary.put("engineSamples", tally.samples);
        summary.put("engineMissingStacks", tally.missing);
        summary.put("engineTruncatedStacks", tally.truncated);
        fileSummary.put("engineMethodsTotal", tally.methods.size());
        fileSummary.put("engineRowsWritten", written);
        rows = tally.ranked(SNAPSHOT_ROWS);
    }

    /** Lua 匯出先失敗、輪不到引擎摘要時用。 */
    static MdcProfilerJfr unavailable() { return new MdcProfilerJfr("unavailable"); }

    /** 讀 directory/capture.jfr、寫 directory/engine.csv；只收 thread 在 [from, to) 的樣本。 */
    static MdcProfilerJfr export(Path directory, long thread, Instant from, Instant to) {
        Tally tally = new Tally(thread, from, to);
        try (RecordingFile file = new RecordingFile(directory.resolve("capture.jfr"))) {
            while (file.hasMoreEvents()) {
                RecordedEvent event = file.readEvent();
                if (!"jdk.ExecutionSample".equals(event.getEventType().getName())) continue;
                RecordedThread sampled = event.getThread("sampledThread");
                if (sampled == null || !tally.wants(sampled.getJavaThreadId(), event.getStartTime())) continue;
                RecordedStackTrace stack = event.getStackTrace();
                tally.add(stack == null ? List.of() : names(stack.getFrames()), stack != null && stack.isTruncated());
            }
        } catch (IOException e) {
            return failed("read", e);
        } catch (RuntimeException e) {
            return failed("parse", e);
        }
        try {
            List<Method> written = tally.ranked(FILE_ROWS);
            StringBuilder csv = new StringBuilder("method,self_samples,total_samples\n");
            for (Method row : written) csv.append(MdcProfiler.quote(row.name)).append(',').append(row.self).append(',').append(row.total).append('\n');
            MdcProfiler.replace(directory.resolve("engine.csv"), csv.toString());
            return new MdcProfilerJfr(tally, written.size());
        } catch (IOException | RuntimeException e) {
            return failed("write", e);
        }
    }

    static MdcProfilerJfr failed(String code, Exception e) {
        System.err.println("[MinidoracatDevProfiler] engine summary failed (" + code + "): " + MdcProfiler.brief(e));
        return new MdcProfilerJfr(code);
    }

    private static List<String> names(List<RecordedFrame> frames) {
        List<String> names = new ArrayList<>(frames.size());
        for (RecordedFrame frame : frames) {
            // JFR API 允許沒有方法或類別（非 Java frame）：一個讀不出名稱的 frame 不該讓整份摘要作廢
            RecordedMethod method = frame.getMethod();
            RecordedClass type = method == null ? null : method.getType();
            names.add(type == null ? "<unknown>" : methodName(type.getName(), method.getName()));
        }
        return names;
    }

    static String methodName(String type, String method) {
        return (type.contains("0x") ? HIDDEN_ADDRESS.matcher(type).replaceFirst("") : type) + "." + method;
    }

    static final class Tally {
        private final long thread;
        private final Instant from, to;
        final Map<String, long[]> methods = new HashMap<>();
        long samples, missing, truncated;

        Tally(long thread, Instant from, Instant to) { this.thread = thread; this.from = from; this.to = to; }

        /** 只認執行緒 ID：同一個 JVM 可以有好幾條同名執行緒。JFR 比錄製早開、晚關，窗外的樣本是啟停成本。 */
        boolean wants(long sampled, Instant time) {
            return sampled == thread && !time.isBefore(from) && time.isBefore(to);
        }

        /** stack 由葉節點往上；同一方法在同一堆疊只算一次 total（遞迴不重複），葉節點另記一次 self。 */
        void add(List<String> stack, boolean cut) {
            if (stack.isEmpty()) {
                missing++;
                return;
            }
            samples++;
            if (cut) truncated++;
            Set<String> seen = new HashSet<>();
            for (int i = 0; i < stack.size(); i++) {
                String name = stack.get(i);
                if (!seen.add(name)) continue;
                long[] counts = methods.computeIfAbsent(name, key -> new long[2]);
                if (i == 0) counts[0]++;
                counts[1]++;
            }
        }

        /** 自身前一半與含子呼叫前一半的聯集，再依自身排名補滿：只看自身的話，主導整條路徑的上層方法會消失。 */
        List<Method> ranked(int limit) {
            List<Method> bySelf = new ArrayList<>(methods.size());
            methods.forEach((name, counts) -> bySelf.add(new Method(name, counts[0], counts[1])));
            List<Method> byTotal = new ArrayList<>(bySelf);
            Comparator<Method> self = Comparator.comparingLong(Method::self).reversed();
            Comparator<Method> total = Comparator.comparingLong(Method::total).reversed();
            bySelf.sort(self.thenComparing(total).thenComparing(Method::name));
            byTotal.sort(total.thenComparing(self).thenComparing(Method::name));
            Set<Method> kept = new LinkedHashSet<>();
            for (int i = 0; i < Math.min(limit / 2, bySelf.size()); i++) {
                kept.add(bySelf.get(i));
                kept.add(byTotal.get(i));
            }
            for (Method method : bySelf) {
                if (kept.size() >= limit) break;
                kept.add(method);
            }
            return bySelf.stream().filter(kept::contains).toList();
        }
    }
}
