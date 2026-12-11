import jdk.jfr.consumer.*;
import java.nio.file.*;
import java.util.*;

// 彙整 JFR ExecutionSample。用法：java JfrAgg.java <jfr> [執行緒名] [樹門檻%] [inclusive 關鍵字,...]
public class JfrAgg {
    static final class Node {
        final String name; long total, self; final Map<String, Node> kids = new HashMap<>();
        Node(String n) { name = n; }
    }

    public static void main(String[] a) throws Exception {
        Path p = Path.of(a[0]);
        String want = a.length > 1 ? a[1] : null;
        double minPct = a.length > 2 ? Double.parseDouble(a[2]) : 1.0;
        String[] keys = a.length > 3 ? a[3].split(",") : new String[0];
        Map<String, Long> threads = new TreeMap<>(), nativeThreads = new TreeMap<>();
        Map<String, Long> self = new HashMap<>(), incl = new HashMap<>(), nativeTop = new HashMap<>();
        long[] keyHits = new long[keys.length];
        Node root = new Node("ROOT");
        long n = 0, truncated = 0, nNative = 0;
        try (RecordingFile rf = new RecordingFile(p)) {
            while (rf.hasMoreEvents()) {
                RecordedEvent e = rf.readEvent();
                String type = e.getEventType().getName();
                boolean exec = type.equals("jdk.ExecutionSample");
                if (!exec && !type.equals("jdk.NativeMethodSample")) continue;
                RecordedThread t = e.getThread("sampledThread");
                String tn = t == null ? "?" : t.getJavaName();
                (exec ? threads : nativeThreads).merge(tn, 1L, Long::sum);
                if (want == null || !want.equals(tn)) continue;
                RecordedStackTrace st = e.getStackTrace();
                if (st == null) continue;
                List<RecordedFrame> fr = st.getFrames();
                if (!exec) {
                    nNative++;
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < Math.min(4, fr.size()); i++) sb.append(i == 0 ? "" : " <- ").append(name(fr.get(i)));
                    nativeTop.merge(sb.toString(), 1L, Long::sum);
                    continue;
                }
                n++;
                if (st.isTruncated()) truncated++;
                self.merge(fr.isEmpty() ? "?" : name(fr.get(0)), 1L, Long::sum);
                Set<String> seen = new HashSet<>();
                for (RecordedFrame f : fr) if (seen.add(name(f))) incl.merge(name(f), 1L, Long::sum);
                for (int k = 0; k < keys.length; k++) {
                    for (String m : seen) if (m.contains(keys[k])) { keyHits[k]++; break; }
                }
                Node cur = root; root.total++;
                if (st.isTruncated()) { cur = cur.kids.computeIfAbsent("[truncated]", Node::new); cur.total++; }
                for (int i = fr.size() - 1; i >= 0; i--) {
                    cur = cur.kids.computeIfAbsent(name(fr.get(i)), Node::new);
                    cur.total++;
                }
                cur.self++;
            }
        }
        System.out.println("== ExecutionSample per thread (top 25)");
        threads.entrySet().stream().sorted((x, y) -> Long.compare(y.getValue(), x.getValue())).limit(25)
            .forEach(en -> System.out.printf("%8d  %s%n", en.getValue(), en.getKey()));
        System.out.println("== NativeMethodSample per thread (top 15)");
        nativeThreads.entrySet().stream().sorted((x, y) -> Long.compare(y.getValue(), x.getValue())).limit(15)
            .forEach(en -> System.out.printf("%8d  %s%n", en.getValue(), en.getKey()));
        if (want == null) return;
        System.out.printf("== thread=%s samples=%d truncated=%d (%.1f%%) native=%d%n", want, n, truncated, 100.0 * truncated / Math.max(1, n), nNative);
        System.out.println("== key inclusive %");
        for (int k = 0; k < keys.length; k++) System.out.printf("%6.1f%%  %s%n", 100.0 * keyHits[k] / Math.max(1, n), keys[k]);
        System.out.println("== self top 40");
        top(self, n, 40);
        System.out.println("== inclusive top 80");
        top(incl, n, 80);
        System.out.println("== native top 15 (count, top 4 frames)");
        nativeTop.entrySet().stream().sorted((x, y) -> Long.compare(y.getValue(), x.getValue())).limit(15)
            .forEach(en -> System.out.printf("%6d  %s%n", en.getValue(), en.getKey()));
        System.out.println("== top-down tree (>= " + minPct + "%)");
        print(root, n, minPct, 0, new int[]{0});
    }

    static void top(Map<String, Long> m, long n, int lim) {
        m.entrySet().stream().sorted((x, y) -> Long.compare(y.getValue(), x.getValue())).limit(lim)
            .forEach(en -> System.out.printf("%6.1f%%  %s%n", 100.0 * en.getValue() / Math.max(1, n), en.getKey()));
    }

    static void print(Node node, long n, double minPct, int depth, int[] lines) {
        List<Node> kids = new ArrayList<>(node.kids.values());
        kids.sort((x, y) -> Long.compare(y.total, x.total));
        for (Node k : kids) {
            double pct = 100.0 * k.total / Math.max(1, n);
            if (pct < minPct || lines[0] >= 700) continue;
            lines[0]++;
            System.out.printf("%s%5.1f%% %s%s%n", "  ".repeat(Math.min(depth, 60)), pct, k.name,
                k.self > 0 ? String.format("  (self %.1f%%)", 100.0 * k.self / n) : "");
            print(k, n, minPct, depth + 1, lines);
        }
    }

    static String name(RecordedFrame f) {
        RecordedMethod m = f.getMethod();
        return m.getType().getName() + "." + m.getName();
    }
}
