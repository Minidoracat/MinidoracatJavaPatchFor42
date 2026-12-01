import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * Linux 版的 ProjectZomboid64.json：只改頂層 {@code vmArgs} 裡自家那一條，以及玩家同意時的 {@code -Xmx}。
 *
 * <p>以 token 級 splice 保留原檔格式（BOM、縮排、換行、單行 compact、sed 同行插入、尾端無換行）；
 * 文字定位與 {@link Json#parse} 的結果必須完全一致，否則判為不可編輯（{@code problem} 非 null）。
 * 巢狀物件裡的 {@code vmArgs} 收進 {@code elsewhere}（只讀不改），供 {@code -Xmx}／{@code -Xms}／其他 agent 檢查使用。
 */
final class LauncherJson extends LaunchConfig {
    /** 頂層 vmArgs 每個字串元素的 [起, 迄)（含雙引號）。 */
    final List<int[]> tok = new ArrayList<>();
    int open = -1, close = -1;
    /** 頂層 classpath 字串陣列；缺少或不是字串陣列時為 null。 */
    List<String> classpath;
    /** Json.parse 的結果；解析失敗時為 null。不可編輯時用它看解碼後的字串（原文可能用 \\u 跳脫）。 */
    private Object tree;

    private LauncherJson(byte[] bytes) {
        super(bytes);
    }

    static LauncherJson parse(byte[] bytes) {
        LauncherJson p = new LauncherJson(bytes);
        if (p.text == null) {
            p.problem = "not valid UTF-8 text";
            return p;
        }
        try {
            Map<String, Object> top = Json.obj(p.tree = Json.parse(p.text), "top");
            p.locate();
            if (p.problem == null && !p.options.equals(top.get("vmArgs"))) {
                p.problem = "vmArgs text and parser do not agree";
            }
            if (p.problem == null) {
                p.classpath = stringListOrNull(top.get("classpath"));
                for (Map.Entry<String, Object> e : top.entrySet()) {
                    if (!"vmArgs".equals(e.getKey())) p.collectElsewhere(e.getValue());
                }
            }
        } catch (RuntimeException e) {
            p.problem = "cannot read: " + e.getMessage();
        }
        return p;
    }

    @Override
    boolean mayMention(String name) {
        return super.mayMention(name) || mentions(tree, name);
    }

    private static boolean mentions(Object v, String name) {
        if (v instanceof String s) return s.contains(name);
        if (v instanceof Map<?, ?> m) {
            for (Map.Entry<?, ?> e : m.entrySet()) if (mentions(e.getKey(), name) || mentions(e.getValue(), name)) return true;
        } else if (v instanceof List<?> l) {
            for (Object item : l) if (mentions(item, name)) return true;
        }
        return false;
    }

    private static List<String> stringListOrNull(Object v) {
        if (!(v instanceof List<?> l)) return null;
        List<String> r = new ArrayList<>(l.size());
        for (Object item : l) {
            if (!(item instanceof String s)) return null;
            r.add(s);
        }
        return r;
    }

    private void collectElsewhere(Object v) {
        if (v instanceof Map<?, ?> m) {
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if ("vmArgs".equals(e.getKey()) && e.getValue() instanceof List<?> l) {
                    for (Object item : l) if (item instanceof String s) elsewhere.add(s);
                } else {
                    collectElsewhere(e.getValue());
                }
            }
        } else if (v instanceof List<?> l) {
            for (Object item : l) collectElsewhere(item);
        }
    }

    private int ws(int i) {
        while (i < text.length() && " \t\r\n\uFEFF".indexOf(text.charAt(i)) >= 0) i++;
        return i;
    }

    /** i 在開頭雙引號；回傳結尾雙引號之後的索引。 */
    private int str(int i) {
        for (i++; text.charAt(i) != '"'; i++) if (text.charAt(i) == '\\') i++;
        return i + 1;
    }

    private void locate() {
        int depth = 0;
        for (int i = 0; i < text.length();) {
            char c = text.charAt(i);
            if (c == '"') {
                int e = str(i), j = ws(e);
                if (depth == 1 && j < text.length() && text.charAt(j) == ':' && text.substring(i, e).equals("\"vmArgs\"")) {
                    j = ws(j + 1);
                    if (text.charAt(j) != '[') {
                        problem = "vmArgs is not an array";
                        return;
                    }
                    if (open >= 0) {
                        problem = "vmArgs appears more than once";
                        return;
                    }
                    open = j;
                    int k = ws(j + 1);
                    while (text.charAt(k) != ']') {
                        if (text.charAt(k) != '"') {
                            problem = "vmArgs has an element that is not a string";
                            return;
                        }
                        int ke = str(k);
                        tok.add(new int[] { k, ke });
                        options.add((String) Json.parse(text.substring(k, ke)));
                        k = ws(ke);
                        if (text.charAt(k) == ',') k = ws(k + 1);
                    }
                    close = k;
                    i = k + 1;
                    continue;
                }
                i = e;
                continue;
            }
            if (c == '{' || c == '[') depth++;
            else if (c == '}' || c == ']') depth--;
            i++;
        }
        if (open < 0) problem = "no top-level vmArgs";
    }

    /** 陣列內部（[ 與 ] 之間）拿掉 ours 並選擇性在最前面插入 first（已加引號）後的文字。 */
    private String inner(Predicate<String> ours, String first) {
        int n = tok.size();
        String pre = n == 0 ? "" : text.substring(open + 1, tok.get(0)[0]);
        String post = n == 0 ? text.substring(open + 1, close) : text.substring(tok.get(n - 1)[1], close);
        StringBuilder b = new StringBuilder(pre);
        int last = -1;
        for (int k = 0; k < n; k++) {
            if (ours.test(options.get(k))) continue;
            if (last >= 0) b.append(text, tok.get(last)[1], tok.get(last + 1)[0]);
            else if (first != null) b.append(first).append(',').append(pre);
            b.append(text, tok.get(k)[0], tok.get(k)[1]);
            last = k;
        }
        if (last < 0 && first != null) b.append(first);
        return b.append(post).toString();
    }

    String strip(Predicate<String> ours) {
        return text.substring(0, open + 1) + inner(ours, null) + text.substring(close);
    }

    @Override
    byte[] edit(Predicate<String> ours, String newArg) {
        if (problem != null) throw new IllegalStateException("ProjectZomboid64.json is not editable: " + problem);
        List<String> expected = new ArrayList<>();
        if (newArg != null) expected.add(newArg);
        for (String o : options) if (!ours.test(o)) expected.add(o);
        if (expected.equals(options)) return null;
        String result = text.substring(0, open + 1) + inner(ours, newArg == null ? null : quote(newArg)) + text.substring(close);
        byte[] out = encode(result);
        LauncherJson check = parse(out);
        if (check.problem != null || !check.options.equals(expected) || !check.strip(ours).equals(strip(ours))
                || !Objects.equals(check.classpath, classpath) || !check.elsewhere.equals(elsewhere)) {
            throw new IllegalStateException("rewritten ProjectZomboid64.json did not pass the check");
        }
        return out;
    }

    @Override
    byte[] replace(int k, String value) {
        if (problem != null) throw new IllegalStateException("ProjectZomboid64.json is not editable: " + problem);
        String result = text.substring(0, tok.get(k)[0]) + quote(value) + text.substring(tok.get(k)[1]);
        List<String> expected = new ArrayList<>(options);
        expected.set(k, value);
        byte[] out = encode(result);
        LauncherJson check = parse(out);
        if (check.problem != null || !check.options.equals(expected)
                || !Objects.equals(check.classpath, classpath) || !check.elsewhere.equals(elsewhere)) {
            throw new IllegalStateException("rewritten ProjectZomboid64.json did not pass the check");
        }
        return out;
    }

    private static String quote(String s) {
        StringBuilder b = new StringBuilder();
        Json.quote(b, s);
        return b.toString();
    }
}
