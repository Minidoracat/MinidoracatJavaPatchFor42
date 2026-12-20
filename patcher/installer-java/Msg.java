import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 安裝器文字：jar 資源 /i18n/{common,nix}/<CODE>.json，先載 EN 再疊所選語言；缺鍵顯示 [key]。 */
final class Msg {
    static final List<String> CODES = List.of("CH", "CN", "EN", "JP", "KO", "RU", "ES", "PTBR", "TR", "FR", "PL", "DE");
    final String code;
    private final Map<String, String> text = new HashMap<>();

    Msg(String code) {
        this.code = code;
        load("EN");
        if (!code.equals("EN")) load(code);
    }

    /** 12 個代碼（不分大小寫），外加舊參數 zh→CH、en→EN；其他回 null。 */
    static String code(String s) {
        if (s == null) return null;
        String u = s.trim().toUpperCase(java.util.Locale.ROOT);
        if (u.equals("ZH")) return "CH";
        return CODES.contains(u) ? u : null;
    }

    private void load(String c) {
        for (String part : new String[] {"common", "nix"}) {
            try (InputStream in = Msg.class.getResourceAsStream("/i18n/" + part + "/" + c + ".json")) {
                if (in == null) continue;
                Object o = Json.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
                if (o instanceof Map<?, ?> m) m.forEach((k, v) -> { if (v instanceof String sv) text.put((String) k, sv); });
            } catch (IOException | IllegalArgumentException e) {
                // 目錄壞了就當缺鍵（顯示 [key]），不讓安裝器因文字而停
            }
        }
    }

    /** kv 依序是佔位符名稱與值；只掃原文一次，值裡的大括號不會再被替換。 */
    String t(String key, Object... kv) {
        String s = text.get(key);
        if (s == null) return "[" + key + "]";
        if (kv.length == 0 || s.indexOf('{') < 0) return s;
        StringBuilder b = new StringBuilder(s.length() + 32);
        int i = 0;
        while (i < s.length()) {
            char ch = s.charAt(i);
            int end = ch == '{' ? s.indexOf('}', i) : -1;
            if (end > i) {
                String name = s.substring(i + 1, end);
                Object v = null;
                boolean found = false;
                for (int k = 0; k + 1 < kv.length; k += 2) if (name.equals(kv[k])) { v = kv[k + 1]; found = true; break; }
                if (found) { b.append(v); i = end + 1; continue; }
            }
            b.append(ch);
            i++;
        }
        return b.toString();
    }
}
