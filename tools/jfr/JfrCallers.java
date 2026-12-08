import jdk.jfr.consumer.*;
import java.nio.file.*;
import java.util.*;

// MainThread 樣本裡，頂端（self）方法含關鍵字者，彙整往上第一個非 java.*/jdk.* 呼叫者起的 depth 層呼叫鏈。
// 用法：java JfrCallers.java <jfr> <depth> <關鍵字1,關鍵字2,...>
public class JfrCallers {
    static boolean LINES = System.getProperty("lines") != null;
    public static void main(String[] a) throws Exception {
        int depth = Integer.parseInt(a[1]);
        String[] keys = a[2].split(",");
        long n = 0;
        Map<String, Map<String, Long>> by = new LinkedHashMap<>();
        Map<String, Long> hits = new LinkedHashMap<>();
        for (String k : keys) { by.put(k, new HashMap<>()); hits.put(k, 0L); }
        try (RecordingFile rf = new RecordingFile(Path.of(a[0]))) {
            while (rf.hasMoreEvents()) {
                RecordedEvent e = rf.readEvent();
                if (!e.getEventType().getName().equals("jdk.ExecutionSample")) continue;
                RecordedThread t = e.getThread("sampledThread");
                if (t == null || !"MainThread".equals(t.getJavaName()) || e.getStackTrace() == null) continue;
                List<RecordedFrame> fr = e.getStackTrace().getFrames();
                if (fr.isEmpty()) continue;
                n++;
                String top = name(fr.get(0));
                for (String k : keys) {
                    if (!top.contains(k)) continue;
                    hits.merge(k, 1L, Long::sum);
                    int i = 1;
                    while (i < fr.size() && (name(fr.get(i)).startsWith("java.") || name(fr.get(i)).startsWith("jdk."))) i++;
                    StringBuilder sb = new StringBuilder();
                    for (int j = i; j < Math.min(fr.size(), i + depth); j++) sb.append(j == i ? "" : " <- ").append(name(fr.get(j)));
                    by.get(k).merge(sb.toString(), 1L, Long::sum);
                    break;
                }
            }
        }
        System.out.printf("MainThread samples=%d%n", n);
        for (String k : keys) {
            System.out.printf("== %s  %.1f%% of MainThread%n", k, 100.0 * hits.get(k) / n);
            final long total = n;
            by.get(k).entrySet().stream().sorted((x, y) -> Long.compare(y.getValue(), x.getValue())).limit(8)
                .forEach(en -> System.out.printf("  %5.2f%%  %s%n", 100.0 * en.getValue() / total, en.getKey()));
        }
    }

    static String name(RecordedFrame f) {
        RecordedMethod m = f.getMethod();
        return m == null ? "?" : m.getType().getName() + "." + m.getName() + (LINES ? ":" + f.getLineNumber() + (f.getType().equals("Inlined") ? "i" : "") : "");
    }
}
