import java.io.BufferedReader;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * client 修補管理器（由平台啟動腳本以遊戲自帶的 JRE 執行）。
 *
 * <p>只碰三個位置：{@code .mdc-patches/MinidoracatClientPatches.jar}、{@code .mdc-patches/state.json}（schemaVersion 2，
 * 和 Windows／MdcPatchRuntime 同一份格式），以及啟動設定檔裡自家那一行
 * {@code -javaagent:.mdc-patches/MinidoracatClientPatches.jar=modules=…}。
 * 唯一例外：玩家同意時改 -Xmx 的值，移除時不改回；主選單 [5] 只改這個值，沒裝修補也能改，不碰安裝紀錄。
 *
 * <p>沒有 journal：所有新內容先寫成同資料夾的暫存檔並驗 SHA，再連續原子改名。啟用順序 jar → state → 設定檔、
 * 停用順序 設定檔 → state → jar，任何中斷點都不會留下「設定檔指著不存在的 jar」；中斷後重跑安裝或移除即可收斂。
 * 退出碼 0–8 與 Windows 的 Manage-Patches.ps1 相同；12＝寫不進遊戲目錄。
 */
public final class PatchInstaller {
    static final int OK = 0, INTERNAL = 1, USAGE = 2, GAMEDIR = 3, RUNNING = 4, JAR = 5, PACKAGE = 6, CONFLICT = 7,
            TAMPERED = 8, WRITE = 12;
    static final String AGENT_NAME = "MinidoracatClientPatches.jar";
    static final String DIR_REL = ".mdc-patches";
    static final String AGENT_REL = DIR_REL + "/" + AGENT_NAME;
    static final String STATE_REL = DIR_REL + "/state.json";
    static final Set<String> MODULE_IDS = Set.of("core", "profiler", "client-fixes-standard", "client-fixes-lowmem",
            "client-fixes-compat");
    static final String COMPAT = "client-fixes-compat";

    static final class Fail extends RuntimeException {
        final int code;
        /** 代碼 4 的原因（game／locked／unknown），給選單的 [R] 畫面；其他為 null。 */
        final String reason;

        Fail(int code, String message) {
            this(code, message, null);
        }

        Fail(int code, String message, String reason) {
            super(message);
            this.code = code;
            this.reason = reason;
        }
    }

    private final PrintStream out;
    private final BufferedReader in;
    private Msg msg = new Msg("EN");
    /** 只在 main() 判斷（真的終端、沒設 NO_COLOR、TERM 不是 dumb）；run() 預設無色，測試擷取的輸出不混跳脫碼。 */
    private final boolean color;
    /** 啟動腳本偵測到的系統語言；Java 自己不偵測。 */
    private String sysLang;
    /** 記住的語言檔（[L] 寫、[A] 刪）；null＝不記。 */
    private Path langFile;
    private boolean langExplicit;
    /** 這一輪按過 [A]：記住檔刪不掉時也當沒記（和 Windows 的 LangForgotten、伺服器的 LANG_SKIP_SAVED 同一規則）。 */
    private boolean langForgotten;
    private String jarShaCache;
    private boolean interactive = true;
    private int ramGb;
    private Integer memoryMb;
    private Platform platform;
    private Path root;
    private Path pkgDir;
    private Map<String, Object> manifest;

    private PatchInstaller(InputStream in, PrintStream out, boolean color) {
        this.in = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        this.out = out;
        this.color = color;
    }

    public static void main(String[] args) {
        PrintStream o = new PrintStream(new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8);
        String noColor = System.getenv("NO_COLOR");
        boolean color = System.console() != null && (noColor == null || noColor.isEmpty()) && !"dumb".equals(System.getenv("TERM"));
        System.exit(run(args, System.in, o, color));
    }

    static int run(String[] args, InputStream in, PrintStream out) {
        return run(args, in, out, false);
    }

    static int run(String[] args, InputStream in, PrintStream out, boolean color) {
        PatchInstaller m = new PatchInstaller(in, out, color);
        try {
            m.main0(args);
            return OK;
        } catch (Fail f) {
            out.println();
            m.bad(f.getMessage());
            out.println(m.T("nix.exit-code", "code", f.code));
            return f.code;
        } catch (Exception e) {
            out.println();
            m.bad(e.toString());
            e.printStackTrace(out);
            out.println(m.T("nix.exit-code", "code", INTERNAL));
            return INTERNAL;
        }
    }

    // ------------------------------------------------------------------ 輸出
    String T(String key, Object... kv) {
        return msg.t(key, kv);
    }

    private void info(String m) {
        out.println(wrapped(m, ""));
    }

    private void head(String m) {
        out.println();
        out.println(paint(C_TITLE, "== " + wrapped(m, "== ")));
    }

    private void good(String m) {
        out.println(wrapped(m, ""));
    }

    // 警告與錯誤用和新畫面同一套標記（程式常數，不翻）
    private void warn(String m) {
        mark("[!]", m);
    }

    private void bad(String m) {
        mark("[X]", m);
    }

    /** 翻譯文字用 \n 預先斷行（目錄每行 ≤ 72 欄）；續行補空白，對齊第一行文字開頭（開頭縮排與前綴之後）。 */
    private static String wrapped(String m, String prefix) {
        if (m.indexOf('\n') < 0) return m;
        int w = m.length() - m.replaceFirst("^ +", "").length();
        // 前綴只有 ASCII 標記與縮排；U+1100 以上算 2 欄是保險
        for (char c : prefix.toCharArray()) w += c >= 0x1100 ? 2 : 1;
        return m.replace("\n", System.lineSeparator() + " ".repeat(w));
    }

    // 三個平台同一張顏色表（Windows 的 $UI_COLOR）。一般亮度不用亮色：亮黃、亮青在白底終端機幾乎看不見
    static final String C_TITLE = "36", C_KEY = "36", C_NEXT = "32", C_OK = "32", C_WARN = "33", C_BAD = "31", C_DETAIL = "90";
    private static final Map<String, String> MARK_COLOR = Map.of("[OK]", C_OK, "[!]", C_WARN, "[X]", C_BAD, "[i]", "36");
    private static final Pattern KEY = Pattern.compile("\\[[0-9A-Z]{1,2}\\]");

    private String paint(String code, String s) {
        return color ? "\u001b[" + code + "m" + s + "\u001b[0m" : s;
    }

    /** 標記（程式常數，不翻）：[OK] 完成、[!] 注意、[X] 沒做到、[i] 說明；只有標記上色。 */
    private void mark(String prefix, String mark, String text) {
        out.println(prefix + paint(MARK_COLOR.get(mark), mark) + " " + wrapped(text, prefix + mark + " "));
    }

    /** 選項：[1]、[Y] 這類按鍵（1–2 個英數字，12 語都寫在字串裡）上青色；next 那個按鍵上綠色。 */
    private void option(String m, String next) {
        String s = wrapped(m, "");
        out.println(color ? KEY.matcher(s).replaceAll(k -> Matcher.quoteReplacement(paint(k.group().equals("[" + next + "]") ? C_NEXT : C_KEY, k.group()))) : s);
    }

    private void option(String m) {
        option(m, "");
    }

    private void styled(String m, String... spans) {
        String s = wrapped(m, "");
        out.println(color ? styledText(s, spans) : s);
    }

    /**
     * 片段上色：片段, 色碼, …，照片段在行內的先後給。從行尾往前找（名稱在前、代號與結果在後，名稱裡剛好有同樣的字也不會被標到）；
     * 找不到、空的片段或沒給色碼的略過，其餘照印。
     */
    static String styledText(String s, String... spans) {
        StringBuilder b = new StringBuilder();
        int end = s.length();
        for (int k = spans.length - 2; k >= 0; k -= 2) {
            String p = spans[k];
            int i = p == null || p.isEmpty() || spans[k + 1] == null ? -1 : s.lastIndexOf(p, end - p.length());
            if (i < 0) continue;
            b.insert(0, "\u001b[" + spans[k + 1] + "m" + p + "\u001b[0m" + s.substring(i + p.length(), end));
            end = i;
        }
        return b.insert(0, s.substring(0, end)).toString();
    }

    private void mark(String mark, String text) {
        mark("", mark, text);
    }

    /** 翻譯文字裡的 \n：第一行接 first，續行補 rest。 */
    private void lines(String first, String text, String rest) {
        String[] ls = text.split("\n", -1);
        for (int k = 0; k < ls.length; k++) out.println((k == 0 ? first : rest) + ls[k]);
    }

    /** 「狀態：」這類標籤接文字：中文全形冒號後不加空白，其他語言加一個。 */
    private static String labelPrefix(String label) {
        return label.isEmpty() || label.charAt(label.length() - 1) > 0x7f ? label : label + " ";
    }

    private boolean mac() {
        return platform instanceof MacPlatform;
    }

    private Platform.Nouns n() {
        return platform.nouns();
    }
    private String ask(String prompt) {
        // 新畫面的提示本身以冒號結尾（common 鍵），舊提示由這裡補 ": "
        char last = prompt.isEmpty() ? ' ' : prompt.charAt(prompt.length() - 1);
        out.print(last == ':' ? prompt + " " : last == '：' ? prompt : prompt + ": ");
        out.flush();
        try {
            String line = in.readLine();
            return line == null ? null : line.trim();
        } catch (IOException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ 參數
    private void main0(String[] args) throws Exception {
        String action = "menu", appArg = null, gameDirArg = null, pkgArg = null, lang = null;
        List<String> requested = new ArrayList<>(), memoryArgs = new ArrayList<>();
        boolean all = false;
        for (int k = 0; k < args.length; k++) {
            String a = args[k];
            switch (a) {
                case "menu", "status", "install", "uninstall", "quick" -> action = a;
                case "--all" -> all = true;
                case "--non-interactive" -> interactive = false;
                case "--app", "--game-dir", "--package-dir", "--modules", "--ram-gb", "--lang", "--memory-mb", "--sys-lang", "--lang-file" -> {
                    if (k + 1 >= args.length) throw new Fail(USAGE, "missing value for " + a);
                    String v = args[++k];
                    switch (a) {
                        case "--app" -> appArg = v;
                        case "--game-dir" -> gameDirArg = v;
                        case "--package-dir" -> pkgArg = v;
                        case "--modules" -> {
                            for (String p : v.split(",")) if (!p.isBlank()) requested.add(p.trim());
                        }
                        case "--ram-gb" -> {
                            try {
                                ramGb = Integer.parseInt(v);
                            } catch (NumberFormatException e) {
                                throw new Fail(USAGE, "--ram-gb must be a number");
                            }
                        }
                        case "--memory-mb" -> memoryArgs.add(v);
                        case "--sys-lang" -> sysLang = v;
                        case "--lang-file" -> langFile = v.isEmpty() ? null : Path.of(v).toAbsolutePath();
                        default -> lang = v;
                    }
                }
                default -> throw new Fail(USAGE, "unknown argument: " + a
                        + "\nusage: [menu|status|install|quick|uninstall] (--app <Project Zomboid.app> | --game-dir <dir>) [--package-dir <dir>]"
                        + " [--modules id,...] [--all] [--non-interactive] [--ram-gb N] [--memory-mb N] [--lang auto|CODE] [--sys-lang CODE] [--lang-file <path>]");
            }
        }
        // 優先序：--lang ＞ 記住的語言 ＞ 啟動腳本給的系統語言 ＞ EN（契約 §3）
        if (lang != null && !lang.equalsIgnoreCase("auto") && Msg.code(lang) == null) {
            throw new Fail(USAGE, "--lang must be auto or one of " + String.join(" ", Msg.CODES) + " (zh and en also work)");
        }
        String explicit = lang == null ? null : Msg.code(lang);
        langExplicit = explicit != null;
        msg = new Msg(explicit != null ? explicit : autoLang());
        if (action.equals("menu") && !interactive) {
            throw new Fail(USAGE, T("nix.usage.menu-non-interactive"));
        }
        // 平台只看用了哪個旗標（給了空字串也算給了）；--memory-mb 的下限是該平台的原版值，碰遊戲檔之前每一個都檢查
        if (appArg != null && gameDirArg != null) throw new Fail(USAGE, "--app and --game-dir cannot be used together");
        boolean mac = appArg != null;
        String dirArg = mac ? appArg : gameDirArg;
        if (dirArg == null || dirArg.isBlank()) throw new Fail(USAGE, "--app or --game-dir is required");
        int minMb = mac ? MacPlatform.VANILLA_MEMORY_MB : LinuxPlatform.VANILLA_MEMORY_MB;
        for (String v : memoryArgs) {
            if (!v.matches("\\d{1,7}") || Integer.parseInt(v) < minMb) throw new Fail(USAGE, "--memory-mb must be a number of MB, at least " + minMb);
        }
        if (!memoryArgs.isEmpty()) memoryMb = Integer.parseInt(memoryArgs.get(memoryArgs.size() - 1));
        platform = mac ? MacPlatform.resolve(appArg, msg) : LinuxPlatform.resolve(gameDirArg, msg);
        root = platform.gameRoot();
        pkgDir = pkgArg != null ? Path.of(pkgArg).toAbsolutePath().normalize() : defaultPackageDir();
        if (pkgDir != null && Files.isRegularFile(pkgDir.resolve("manifest.json"))) manifest = readManifest(pkgDir);
        if ((action.equals("install") || action.equals("quick")) && manifest == null) {
            throw new Fail(PACKAGE, T("nix.manifest-missing"));
        }
        switch (action) {
            case "status" -> status();
            case "quick" -> install(quickTargets(), false);
            case "install" -> {
                List<String> req = requested;
                if (!all && req.isEmpty() && interactive) {
                    // 和主選單 [1] 同一張計畫卡
                    planCard(false);
                    return;
                }
                install(req, all);
            }
            case "uninstall" -> {
                List<String> req = requested;
                if (!all && req.isEmpty()) {
                    if (!interactive) throw new Fail(USAGE, T("nix.usage.no-modules"));
                    List<String> ids = moduleIds(readState());
                    if (ids.isEmpty()) {
                        all = true;
                    } else {
                        req = selectUninstall(ids);
                        if (req.isEmpty()) {
                            info(T("nix.cancelled"));
                            return;
                        }
                    }
                }
                uninstall(req, all);
            }
            default -> menu();
        }
    }

    private static Path defaultPackageDir() {
        try {
            Path p = Path.of(PatchInstaller.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            return Files.isDirectory(p) ? p : p.getParent();
        } catch (Exception e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ 安裝包
    private Map<String, Object> readManifest(Path dir) {
        Map<String, Object> m;
        try {
            m = Json.obj(Json.parse(Files.readString(dir.resolve("manifest.json"))), "manifest.json");
            if (!Long.valueOf(2).equals(m.get("schemaVersion"))) throw new IllegalArgumentException("schemaVersion is not 2");
            if (!Json.str(m, "jarSha256").matches("[0-9a-f]{64}")) throw new IllegalArgumentException("bad jarSha256");
            Map<String, Object> agent = Json.obj(m.get("agent"), "agent");
            if (!AGENT_NAME.equals(Json.str(agent, "source")) || !Json.str(agent, "sha256").matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("bad agent entry");
            }
            List<Object> mods = Json.arr(m.get("modules"), "modules");
            if (mods.isEmpty()) throw new IllegalArgumentException("no modules");
            for (Object o : mods) {
                Map<String, Object> mod = Json.obj(o, "module");
                if (!MODULE_IDS.contains(Json.str(mod, "id"))) throw new IllegalArgumentException("unknown module " + mod.get("id"));
                Json.str(mod, "name");
                Json.str(mod, "version");
                for (Object r : Json.arr(mod.get("requires"), "requires")) {
                    if (!(r instanceof String)) throw new IllegalArgumentException("bad requires");
                }
                for (Object c : Json.arr(mod.get("patchedClasses"), "patchedClasses")) {
                    if (!(c instanceof String)) throw new IllegalArgumentException("bad patchedClasses");
                }
            }
        } catch (IOException | IllegalArgumentException e) {
            throw new Fail(PACKAGE, T("nix.manifest-broken", "detail", e.getMessage()));
        }
        return m;
    }

    private Path packageAgent() throws IOException {
        Path a = pkgDir.resolve(AGENT_NAME);
        String want = Json.str(Json.obj(manifest.get("agent"), "agent"), "sha256");
        if (!Files.isRegularFile(a) || !sha256(a).equals(want)) {
            throw new Fail(PACKAGE, T("nix.package-agent-bad", "file", AGENT_NAME));
        }
        return a;
    }

    private List<Map<String, Object>> manifestModules() {
        List<Map<String, Object>> r = new ArrayList<>();
        if (manifest != null) for (Object o : Json.arr(manifest.get("modules"), "modules")) r.add(Json.obj(o, "module"));
        return r;
    }

    private Map<String, Object> manifestModule(String id) {
        for (Map<String, Object> m : manifestModules()) if (id.equals(m.get("id"))) return m;
        return null;
    }

    /** 已知模組用目錄裡的名稱（唯一允許拼接的鍵）；不認得的 id 才退回安裝包的名稱。 */
    String label(String id) {
        if (MODULE_IDS.contains(id)) return T("module.name." + id);
        Map<String, Object> m = manifestModule(id);
        return m == null ? id : Json.str(m, msg.code.equals("CH") || msg.code.equals("CN") ? "name" : "nameEn", id);
    }

    private String labels(List<String> ids) {
        List<String> r = new ArrayList<>();
        for (String id : ids) r.add(label(id));
        return String.join(T("nix.list-sep"), r);
    }

    // ------------------------------------------------------------------ 安裝紀錄
    private Map<String, Object> readState() throws IOException {
        Path p = root.resolve(STATE_REL);
        if (Files.isSymbolicLink(root.resolve(DIR_REL)) || Files.isSymbolicLink(p)) {
            throw new Fail(CONFLICT, T("nix.state.symlink", "dir", DIR_REL));
        }
        if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) return null;
        Map<String, Object> s;
        try {
            s = Json.obj(Json.parse(Files.readString(p)), "state.json");
            if (!Long.valueOf(2).equals(s.get("schemaVersion"))) throw new IllegalArgumentException("schemaVersion is not 2");
            if (!AGENT_REL.equals(Json.str(Json.obj(s.get("agent"), "agent"), "path"))) {
                throw new Fail(CONFLICT, T("nix.state.agent-path", "state", STATE_REL, "agent", AGENT_REL));
            }
            for (Object o : Json.arr(s.get("modules"), "modules")) {
                if (!MODULE_IDS.contains(Json.str(Json.obj(o, "module"), "id"))) throw new IllegalArgumentException("unknown module");
            }
        } catch (IllegalArgumentException e) {
            throw new Fail(INTERNAL, T("nix.state.unknown", "state", STATE_REL, "reason", e.getMessage()));
        }
        return s;
    }

    static List<String> moduleIds(Map<String, Object> state) {
        List<String> r = new ArrayList<>();
        if (state != null) for (Object o : Json.arr(state.get("modules"), "modules")) r.add(Json.str(Json.obj(o, "module"), "id"));
        return r;
    }

    private static String stateAgentSha(Map<String, Object> state) {
        return state == null ? null : Json.str(Json.obj(state.get("agent"), "agent"), "sha256", null);
    }

    // ------------------------------------------------------------------ 模組選擇
    private List<String> resolveInstall(List<String> installed, List<String> requested, List<String> replaced) {
        for (String r : requested) {
            if (manifestModule(r) == null) {
                List<String> ids = new ArrayList<>();
                for (Map<String, Object> m : manifestModules()) ids.add((String) m.get("id"));
                throw new Fail(USAGE, T("nix.usage.unknown-module", "detail", r + " (" + String.join(", ", ids) + ")"));
            }
        }
        // 新安裝包不再提供的已裝模組（例如日後拿掉某個變體）一併換掉
        for (String id : installed) if (manifestModule(id) == null) replaced.add(id);
        Set<String> target = new LinkedHashSet<>(installed);
        target.removeAll(replaced);
        target.addAll(requested);
        Map<String, List<String>> groups = new LinkedHashMap<>();
        for (Map<String, Object> m : manifestModules()) {
            String g = Json.str(m, "exclusiveGroup", null);
            if (g != null) groups.computeIfAbsent(g, x -> new ArrayList<>()).add((String) m.get("id"));
        }
        for (Map.Entry<String, List<String>> g : groups.entrySet()) {
            List<String> req = new ArrayList<>();
            for (String r : new LinkedHashSet<>(requested)) if (g.getValue().contains(r)) req.add(r);
            if (req.size() > 1) {
                throw new Fail(USAGE, T("nix.usage.one-variant", "detail", String.join(", ", req)));
            }
            if (req.size() == 1) {
                for (String other : g.getValue()) if (!other.equals(req.get(0)) && target.remove(other)) replaced.add(other);
            }
        }
        boolean changed = true;
        while (changed) {
            changed = false;
            for (String id : List.copyOf(target)) {
                for (Object r : Json.arr(manifestModule(id).get("requires"), "requires")) changed |= target.add((String) r);
            }
        }
        List<String> ordered = new ArrayList<>();
        for (Map<String, Object> m : manifestModules()) if (target.contains(m.get("id"))) ordered.add((String) m.get("id"));
        return ordered;
    }

    /** --all：沒有變體的模組全裝；互斥組沿用已裝的變體，沒裝過才取 manifest 裡的第一個。 */
    private List<String> allTargets(List<String> installed) {
        List<String> r = new ArrayList<>();
        Map<String, String> chosen = new LinkedHashMap<>();
        for (Map<String, Object> m : manifestModules()) {
            String g = Json.str(m, "exclusiveGroup", null);
            if (g != null && installed.contains(m.get("id"))) chosen.putIfAbsent(g, (String) m.get("id"));
        }
        for (Map<String, Object> m : manifestModules()) {
            String g = Json.str(m, "exclusiveGroup", null);
            if (g == null) r.add((String) m.get("id"));
            else chosen.putIfAbsent(g, (String) m.get("id"));
        }
        r.addAll(chosen.values());
        return r;
    }

    static String agentArg(List<String> ids) {
        return "-javaagent:" + AGENT_REL + "=modules=" + String.join(",", ids);
    }

    /** 自家那一條：-javaagent: 指向（結尾是）.mdc-patches/MinidoracatClientPatches.jar，相對或絕對路徑都算。 */
    static boolean isOurArg(String a) {
        if (!a.regionMatches(true, 0, "-javaagent:", 0, 11)) return false;
        String path = a.substring(11);
        int eq = path.indexOf('=');
        if (eq >= 0) path = path.substring(0, eq);
        path = path.replace("\"", "").replace('\\', '/').toLowerCase(Locale.ROOT);
        String rel = AGENT_REL.toLowerCase(Locale.ROOT);
        return path.equals(rel) || path.endsWith("/" + rel);
    }

    static List<String> otherAgents(List<String> options) {
        List<String> r = new ArrayList<>();
        for (String o : options) if (o.matches("(?i)^-(javaagent|agentlib|agentpath):.*") && !isOurArg(o)) r.add(o);
        return r;
    }

    // Chad Optimizer（Workshop 3850632691）是 Java agent，三個平台同一條 -javaagent:chadboot/ChadBoot.jar。它有大量 retransformation
    // incapable 的 transformer，先改掉本包要修補的 class，本包看到就不套，誰排前面都一樣（相容版 8 個 class 只套上 5 個；沒套上的含 Core）。
    // 啟動設定有它＝active（擋）；只剩 chadboot/ChadBoot.jar＝files（現在不載入，警告後照裝）。規則和 Manage-Patches.ps1 的 Get-ChadState 相同，比 Chad 自己只認相對路徑的規則寬。
    private static final java.util.regex.Pattern CHAD_ARG = java.util.regex.Pattern.compile("(?i)^-javaagent:(.*[/\\\\\"])?chadboot\\.jar");

    static boolean isChadArg(String o) {
        return CHAD_ARG.matcher(o).find();
    }

    /** "active:&lt;那條參數&gt;"、"files" 或 null。 */
    private String chadState(LaunchConfig c) {
        for (String o : c.allOptions()) if (isChadArg(o)) return "active:" + o;
        return Files.isRegularFile(root.resolve("chadboot/ChadBoot.jar"), LinkOption.NOFOLLOW_LINKS) ? "files" : null;
    }

    private String chadText(String state, boolean install) {
        if (state.equals("files")) return T("nix.chad.files");
        String arg = state.substring("active:".length());
        return install ? T("nix.chad.active-install", "option", arg) : T("nix.chad.active", "option", arg);
    }

    /** 選單與 quick 的預檢：啟動設定有 Chad Optimizer 就先擋（權威檢查在 install() 的鎖內；這裡讀不到就交給它）。 */
    private void chadPreflight() {
        String chad;
        try {
            chad = chadState(readConfig());
        } catch (Fail | IOException e) {
            return;
        }
        if (chad != null && chad.startsWith("active:")) throw new Fail(CONFLICT, chadText(chad, true));
    }

    // ------------------------------------------------------------------ 遊戲資料夾檢查
    private LaunchConfig readConfig() throws IOException {
        Path cp = platform.configPath();
        if (Files.isSymbolicLink(cp)) {
            throw new Fail(CONFLICT, T("nix.config.symlink", "config", n().configName()));
        }
        return platform.parseConfig(Files.readAllBytes(cp));
    }

    private String restoreHint() {
        return T("nix.restore-hint");
    }

    /** 安裝前提：啟動設定可以只改自家那行，加上平台自己的檢查。 */
    private void configGate(LaunchConfig c) throws IOException {
        if (c.problem != null) {
            throw new Fail(CONFLICT, T("nix.config.unknown-format", "config", n().configName(), "reason", c.problem, "hint", restoreHint()));
        }
        platform.checkInstallGate(c, msg, restoreHint());
        oursElsewhereGate(c);
    }

    /** 會生效但這個安裝器不改的區段（json 的巢狀 vmArgs）裡也有自家那一條時，改了頂層或刪掉 jar 都會讓遊戲帶著錯的參數啟動。 */
    private void oursElsewhereGate(LaunchConfig c) {
        List<String> ours = c.elsewhere.stream().filter(PatchInstaller::isOurArg).toList();
        if (ours.isEmpty()) return;
        throw new Fail(CONFLICT, T("nix.config.ours-elsewhere", "config", n().configName(), "options", n().optionsName(), "option", String.join(" ", ours)));
    }

    private static Set<String> jarPackages(Path jar) {
        Set<String> set = new TreeSet<>();
        try (ZipFile z = new ZipFile(jar.toFile())) {
            for (Enumeration<? extends ZipEntry> e = z.entries(); e.hasMoreElements();) {
                String n = e.nextElement().getName();
                int s = n.lastIndexOf('/');
                if (s > 0 && n.endsWith(".class") && !n.startsWith("META-INF/")) set.add(n.substring(0, s));
            }
        } catch (IOException e) {
            throw new Fail(JAR, "cannot read projectzomboid.jar: " + e.getMessage());
        }
        if (set.isEmpty()) throw new Fail(JAR, "projectzomboid.jar has no classes");
        return set;
    }

    private static final Pattern GAME_CLASS = Pattern.compile("(?i)(.*/)?(zombie|se/krka)/.*\\.class/?"); // JVM 也認結尾多一條斜線的項目

    /**
     * classpath 上可能排在遊戲 jar 前面的別的 jar 會不會蓋掉遊戲的 class：讀得開、裡面沒有遊戲 package 的 class（含多版本 jar 的
     * META-INF/versions/）、也沒有用 Class-Path 再帶進別的 jar，才確定不會（PZO 的 PZOptimEngine.jar 就是這種）。
     * 資料夾、不存在、讀不到的一律當會。有兩種寫法不看內容就當會：檔名和遊戲 jar 一樣（agent 把 classpath 上第一個叫這個名字的
     * 當遊戲 jar，不管它在哪個資料夾）、有冒號（classpath 的分隔字元，JVM 會把這一項拆成兩個檔案）。
     */
    static boolean harmlessJar(Path root, String entry) {
        try {
            Path jar = root.resolve(entry);
            if (entry.indexOf(':') >= 0 || jar.getFileName().toString().equalsIgnoreCase("projectzomboid.jar")) return false;
            try (JarFile z = new JarFile(jar.toFile(), false)) {
                Manifest m = z.getManifest();
                return (m == null || m.getMainAttributes().getValue(Attributes.Name.CLASS_PATH) == null)
                        && z.stream().noneMatch(e -> GAME_CLASS.matcher(e.getName()).matches());
            }
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** d 底下的 .class（副檔名大小寫不分、不跟連結走）。有地方讀不到就以代碼 7 停止：不能證明沒有衝突。 */
    private List<Path> classFiles(Path d) {
        if (!Files.isDirectory(d, LinkOption.NOFOLLOW_LINKS)) return List.of();
        try (Stream<Path> s = Files.walk(d)) {
            return s.filter(f -> f.toString().toLowerCase(Locale.ROOT).endsWith(".class") && Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)).toList();
        } catch (IOException e) {
            throw new Fail(CONFLICT, T("nix.conflict.unreadable", "path", e.getMessage()));
        } catch (UncheckedIOException e) {
            throw new Fail(CONFLICT, T("nix.conflict.unreadable", "path", e.getCause().getMessage()));
        }
    }

    /** jar 裡有的頂層 package 目錄底下的 .class（遊戲根相對、正斜線）。Mac 沒出過 loose class 版，全部都是外來的。 */
    private List<String> looseClasses(Set<String> packages) {
        Set<String> tops = new TreeSet<>();
        for (String p : packages) tops.add(p.split("/")[0]);
        List<String> found = new ArrayList<>();
        for (String t : tops) {
            for (Path f : classFiles(root.resolve(t))) found.add(root.relativize(f).toString().replace('\\', '/'));
        }
        found.sort(null);
        return found;
    }

    /**
     * PZ_Optimization（42.22 起是 Java agent）會換的 class：agent jar 在場時 pzopt/overrides/（整個換掉）與 pzopt/branches/（把改寫併進原版 class；
     * 它的 branches 設定預設開、玩家可以關，有檔案就當它會換）底下的 .class。鍵是小寫的 class 檔相對路徑，值是遊戲根相對路徑；
     * 兩個資料夾都有的只列一次；agent jar 不在（卸載殘留）就當沒有。這兩個資料夾和裡面的連結不跟；
     * pzopt 本身或 agent jar 是連結時照算：JVM 會順著連結載入它，衝突是真的。
     */
    private Map<String, String> pzoptClasses() {
        Map<String, String> found = new TreeMap<>();
        // 不用 isRegularFile：沒有權限或磁碟出錯時它也回 false，會把看不到 agent 當成沒有 agent
        try {
            if (!Files.readAttributes(root.resolve("pzopt/agent/pzopt-agent.jar"), BasicFileAttributes.class).isRegularFile()) return found;
        } catch (NoSuchFileException e) {
            return found;
        } catch (IOException e) {
            throw new Fail(CONFLICT, T("nix.conflict.unreadable", "path", e.getMessage()));
        }
        for (String sub : List.of("overrides", "branches")) {
            Path d = root.resolve(PZOPT + sub);
            for (Path f : classFiles(d)) {
                found.putIfAbsent(d.relativize(f).toString().replace('\\', '/').toLowerCase(Locale.ROOT), root.relativize(f).toString().replace('\\', '/'));
            }
        }
        return found;
    }

    static final String PZOPT = "pzopt/";

    /** 蓋到這些模組要換的 class（X.class、X$*.class，大小寫不分）或落在 zombie/mdc/ 的外來 class，加上 PZ_Optimization 也換的這類 class。 */
    private List<String> conflicts(List<String> loose, List<String> targetIds) {
        Set<String> patched = new TreeSet<>();
        for (String id : targetIds) {
            for (Object c : Json.arr(manifestModule(id).get("patchedClasses"), "patchedClasses")) {
                patched.add(((String) c).split("\\$")[0].toLowerCase(Locale.ROOT));
            }
        }
        List<String> r = new ArrayList<>();
        for (String f : loose) {
            String lower = f.toLowerCase(Locale.ROOT);
            String outer = lower.substring(0, lower.length() - ".class".length()).split("\\$")[0];
            if (lower.startsWith("zombie/mdc/") || patched.contains(outer)) r.add(f);
        }
        pzoptClasses().forEach((lower, f) -> {
            if (patched.contains(lower.substring(0, lower.length() - ".class".length()).split("\\$")[0])) r.add(f);
        });
        return r;
    }

    /** 測試用開關（不從命令列或系統屬性讀，出貨時改不到）：建置機上別的 session 開著的 PZ 不該讓測試失敗。 */
    static boolean checkProcesses = true;
    /** 測試用：jar|state|config，在那一步換檔前中斷。 */
    static String failAt;

    private void assertNotRunning() {
        if (!checkProcesses) return;
        List<String> hits = new ArrayList<>();
        Set<Long> skip = new LinkedHashSet<>();
        for (ProcessHandle h = ProcessHandle.current(); h != null; h = h.parent().orElse(null)) skip.add(h.pid());
        try (Stream<ProcessHandle> all = ProcessHandle.allProcesses()) {
            for (ProcessHandle h : (Iterable<ProcessHandle>) all::iterator) {
                if (skip.contains(h.pid())) continue;
                ProcessHandle.Info i = h.info();
                // 哪些行程算遊戲由平台決定；執行檔讀不到時顯示命令列
                if (platform.isGameProcess(h.pid(), i)) hits.add(i.command().or(i::commandLine).orElse("?") + " (PID " + h.pid() + ")");
            }
        } catch (RuntimeException e) {
            throw new Fail(RUNNING, T("nix.running.cannot-list", "detail", e.getMessage()), "unknown");
        }
        if (!hits.isEmpty()) {
            throw new Fail(RUNNING, T("nix.running.game", "detail", String.join(", ", hits)), "game");
        }
    }

    private FileLock lock() throws IOException {
        Path lock = root.resolve(".mdc-patches.lock");
        FileChannel ch;
        try {
            ch = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        } catch (IOException e) {
            throw writeFail(e);
        }
        FileLock l;
        try {
            l = ch.tryLock();
        } catch (java.nio.channels.OverlappingFileLockException e) {
            l = null;
        }
        if (l == null) {
            ch.close();
            throw new Fail(RUNNING, T("nix.running.locked"), "locked");
        }
        return l;
    }

    private void unlock(FileLock l) {
        try {
            Path p = root.resolve(".mdc-patches.lock");
            l.release();
            l.channel().close();
            Files.deleteIfExists(p);
        } catch (IOException ignored) {
            // 鎖檔留著無害：下次 tryLock 照樣拿得到
        }
    }

    private Fail writeFail(IOException e) {
        return platform.writeFail(e, msg);
    }

    private void writeProbe() {
        for (Path d : platform.writeProbeDirs()) {
            try {
                Files.delete(Files.createTempFile(d, ".mdc-probe", null));
            } catch (IOException e) {
                throw writeFail(e);
            }
        }
    }

    // ------------------------------------------------------------------ 寫檔
    private static final String NEW = ".mdc-new";

    /** 暫存檔（同資料夾）寫入並驗 SHA，再原子改名；權限照原檔。 */
    private void publish(Path target, byte[] data, String step) throws IOException {
        Path tmp = target.resolveSibling(target.getFileName() + NEW);
        Files.deleteIfExists(tmp);
        try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            ByteBuffer b = ByteBuffer.wrap(data);
            while (b.hasRemaining()) ch.write(b);
            ch.force(true);
        }
        if (Files.exists(target) && Files.getFileAttributeView(target, PosixFileAttributeView.class) != null) {
            Set<PosixFilePermission> perms = Files.getPosixFilePermissions(target);
            Files.setPosixFilePermissions(tmp, perms);
        }
        if (!sha256(tmp).equals(sha256(data))) throw new IOException("verification failed for " + tmp);
        injectFailure(step);
        Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    private void remove(Path target, String step) throws IOException {
        injectFailure(step);
        Files.deleteIfExists(target);
    }

    private static void injectFailure(String step) throws IOException {
        if (step.equals(failAt)) throw new IOException("injected failure at " + step);
    }

    private void clearLeftovers() throws IOException {
        Path cp = platform.configPath();
        Files.deleteIfExists(cp.resolveSibling(cp.getFileName() + NEW));
        Files.deleteIfExists(root.resolve(AGENT_REL + NEW));
        Files.deleteIfExists(root.resolve(STATE_REL + NEW));
    }

    private byte[] stateBytes(String jarSha, String packageVersion, String agentSha, List<Map<String, Object>> modules) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("schemaVersion", 2L);
        s.put("jarSha256", jarSha);
        s.put("packageVersion", packageVersion);
        Map<String, Object> agent = new LinkedHashMap<>();
        agent.put("path", AGENT_REL);
        agent.put("sha256", agentSha);
        s.put("agent", agent);
        s.put("modules", modules);
        return Json.write(s).getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] readOrNull(Path p) throws IOException {
        return Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) ? Files.readAllBytes(p) : null;
    }

    private boolean confirm(String prompt) {
        if (!interactive) return true;
        String a = ask(prompt);
        return a != null && (a.equals("Y") || a.equals("y"));
    }

    // ------------------------------------------------------------------ quick 與記憶體
    /** quick 動作（明確帶 quick 時才用；一行指令預設開選單）：沿用已裝的模組（更新到這個包）；沒有任何客戶端修復變體就補建議的那個；完整版裝不上時改相容版。 */
    private List<String> quickTargets() throws IOException {
        chadPreflight();
        List<String> req = new ArrayList<>(moduleIds(readState()));
        req.removeIf(id -> manifestModule(id) == null);
        if (req.stream().noneMatch(id -> id.startsWith("client-fixes-"))) req.add(ramGb >= 32 ? "client-fixes-standard" : "client-fixes-lowmem");
        if (!compatAdvice(req).isEmpty()) {
            req.replaceAll(id -> id.startsWith("client-fixes-") ? COMPAT : id);
            info("  " + T("nix.quick.compat"));
        }
        return req;
    }

    private static final String HEAP_SIZE = "(\\d{1,7}[mM]|\\d{1,5}[gG])";

    /** 恰好一條 -Xmx、格式是 -Xmx&lt;數字&gt;m 或 g、而且沒有 -XX:MaxHeapSize，且別處也不含 -Xmx／-XX:MaxHeapSize 時回傳它的位置，否則 -1（不認得就不碰）。 */
    static int xmxIndex(LaunchConfig c) {
        for (String o : c.elsewhere) {
            if (o.startsWith("-Xmx") || o.startsWith("-XX:MaxHeapSize")) return -1;
        }
        return xmxIndex(c.options);
    }

    /** 恰好一條 -Xmx、格式是 -Xmx&lt;數字&gt;m 或 g、而且沒有 -XX:MaxHeapSize 時回傳它的位置，否則 -1（不認得就不碰）。 */
    static int xmxIndex(List<String> options) {
        int found = -1;
        for (int k = 0; k < options.size(); k++) {
            if (options.get(k).startsWith("-XX:MaxHeapSize")) return -1;
            if (!options.get(k).startsWith("-Xmx")) continue;
            if (found >= 0) return -1;
            found = k;
        }
        return found >= 0 && options.get(found).matches("-Xmx" + HEAP_SIZE) ? found : -1;
    }

    /** -Xmx 或 -Xms 的值換成 MB（呼叫端先確認格式符合 HEAP_SIZE）。 */
    static int xmxMb(String option) {
        int n = Integer.parseInt(option.substring(4, option.length() - 1));
        return Character.toLowerCase(option.charAt(option.length() - 1)) == 'g' ? n * 1024 : n;
    }

    /** 依實體記憶體給的建議上限；只有 8192 在 32 GB 的 Mac 連正式服實測過，6144／4096 是推測。0＝不建議調整。 */
    static int recommendedMb(int ramGb) {
        return ramGb >= 32 ? 8192 : ramGb >= 16 ? 6144 : ramGb >= 12 ? 4096 : 0;
    }

    /** 改成 mb 會讓 JVM 起不來（初始堆積大於上限，或認不得）時回原因，否則 null。 */
    private String memoryBlocker(List<String> options, int mb) {
        for (String o : options) {
            boolean initial = o.startsWith("-Xms") || o.startsWith("-XX:InitialHeapSize") || o.startsWith("-XX:MinHeapSize");
            if (initial && !(o.matches("-Xms" + HEAP_SIZE) && xmxMb(o) <= mb)) {
                return T("nix.memory.blocker", "config", n().configName(), "option", o, "mb", mb);
            }
        }
        return null;
    }

    /** 要把 -Xmx 改成多少 MB；null＝不動。--memory-mb 照做；互動時目前值低於建議值才問，Enter/Return 或 Y＝調高。 */
    private Integer memoryChoice(LaunchConfig config) {
        int xi = xmxIndex(config);
        String cfg = n().configName();
        int vanillaMb = platform.vanillaMemoryMb();
        if (memoryMb != null) {
            if (xi < 0) {
                throw new Fail(CONFLICT, T("nix.memory.no-xmx-flag", "config", cfg, "vanilla", vanillaMb));
            }
            String why = memoryBlocker(config.allOptions(), memoryMb); // 調低到初始堆積以下 JVM 會拒絕啟動
            if (why != null) throw new Fail(CONFLICT, why);
            return memoryMb == xmxMb(config.options.get(xi)) ? null : memoryMb;
        }
        if (!interactive || xi < 0) return null;
        int cur = xmxMb(config.options.get(xi)), rec = recommendedMb(ramGb);
        if (rec <= cur || memoryBlocker(config.allOptions(), rec) != null) return null; // 初始堆積比建議值大時調了也開不起來，不問
        head(T("nix.memory.title"));
        info("  " + T("nix.memory.now", "cur", cur, "config", cfg, "option", config.options.get(xi),
                "reason", mac() ? T("nix.mac.memory-low-reason") : T("nix.linux.memory-low-reason")));
        info("  " + (mac() ? T("nix.mac.memory-ram", "ram", ramGb, "rec", rec, "vanilla", vanillaMb)
                : T("nix.linux.memory-ram", "ram", ramGb, "rec", rec, "vanilla", vanillaMb)));
        String a = choice(T("nix.memory.raise-prompt", "key", n().enterKey()), List.of("Y", "N"), "Y");
        return a.equals("Y") ? rec : null;
    }

    // ------------------------------------------------------------------ install
    private void install(List<String> requested, boolean all) throws IOException {
        install(requested, all, null);
    }

    /** chosenMb：計畫卡已確認的記憶體（0＝不改）；非 null 時不再問、不再印計畫，改印進度與完成說明。 */
    private void install(List<String> requested, boolean all, Integer chosenMb) throws IOException {
        if (!all && requested.isEmpty()) throw new Fail(USAGE, T("nix.usage.no-modules-install"));
        FileLock lock = lock();
        try {
            assertNotRunning();
            LaunchConfig config = readConfig();
            configGate(config);
            String chad = chadState(config);
            if (chad != null && chad.startsWith("active:")) throw new Fail(CONFLICT, chadText(chad, true));
            Path jar = root.resolve("projectzomboid.jar");
            String jarSha = sha256(jar);
            String want = Json.str(manifest, "jarSha256");
            if (!jarSha.equals(want)) {
                throw new Fail(JAR, T("nix.jar.mismatch", "game", Json.str(manifest, "gameVersion", "?"))
                        + "\n  " + T("nix.jar.expected", "sha", want) + "\n  " + T("nix.jar.actual", "sha", jarSha));
            }
            Path pkgAgent = packageAgent();
            String newAgentSha = Json.str(Json.obj(manifest.get("agent"), "agent"), "sha256");
            Map<String, Object> state = readState();
            List<String> installed = moduleIds(state);
            List<String> req = all ? allTargets(installed) : requested;
            List<String> replaced = new ArrayList<>();
            List<String> target = resolveInstall(installed, req, replaced);

            Path agentPath = root.resolve(AGENT_REL);
            if (Files.isSymbolicLink(root.resolve(DIR_REL)) || Files.isSymbolicLink(agentPath)) {
                throw new Fail(CONFLICT, T("nix.dir.symlink", "dir", DIR_REL));
            }
            byte[] curAgent = readOrNull(agentPath);
            String curAgentSha = curAgent == null ? null : sha256(curAgent);
            String cfg = n().configName();
            if (curAgentSha != null && !curAgentSha.equals(newAgentSha) && !curAgentSha.equals(stateAgentSha(state))) {
                throw new Fail(TAMPERED, T("nix.agent.tampered", "agent", AGENT_REL, "config", cfg));
            }

            Set<String> packages = jarPackages(jar);
            List<String> loose = looseClasses(packages);
            List<String> conflicts = conflicts(loose, target);

            if (chosenMb == null) {
                head(T("nix.plan.title"));
                info("  " + T("nix.plan.game", "path", platform.gamePath()));
                info("  " + T("nix.plan.package", "version", Json.str(manifest, "packageVersion", "?"), "game", Json.str(manifest, "gameVersion", "?")));
                info("  " + T("nix.plan.modules", "modules", labels(target)));
                if (!replaced.isEmpty()) info("  " + T("nix.plan.replacing", "modules", labels(replaced)));
                info("  " + T("nix.plan.option", "config", cfg, "options", n().optionsName(), "option", agentArg(target)));
            }
            List<String> warnings = new ArrayList<>(loose);
            warnings.removeAll(conflicts);
            if (!warnings.isEmpty()) foreignWarning(warnings);
            otherAgentsNote(otherAgents(config.allOptions()));
            if (chad != null) warn(chadText(chad, false));
            if (!conflicts.isEmpty()) {
                head(T("nix.conflict.title"));
                for (String c : conflicts) bad(c.startsWith(PZOPT) ? T("nix.conflict.pzopt", "path", c) : T("nix.conflict.foreign", "path", c));
                String why = mac() ? T("nix.mac.conflict-why") : T("nix.linux.conflict-why");
                if (compatFits(installed, req, loose)) {
                    throw new Fail(CONFLICT, T("nix.conflict.compat", "why", why, "module", COMPAT));
                }
                throw new Fail(CONFLICT, T("nix.conflict.remove", "why", why));
            }
            Integer newMb;
            if (chosenMb == null || memoryMb != null) {
                // --memory-mb 照做（計畫卡上已顯示這個目標）：沒有 -Xmx 或改了會開不起來就代碼 7
                newMb = memoryChoice(config);
                if (chosenMb == null && newMb != null) info("  " + T("nix.plan.memory", "from", xmxMb(config.options.get(xmxIndex(config))), "to", newMb));
            } else {
                // 計畫卡只會「調高」；讀設定到現在之間檔案可能變了：認不得、已經不低於這個值或改了會開不起來就不改
                int xi = xmxIndex(config);
                newMb = chosenMb > 0 && xi >= 0 && chosenMb > xmxMb(config.options.get(xi)) && memoryBlocker(config.allOptions(), chosenMb) == null ? chosenMb : null;
            }

            List<Map<String, Object>> entries = new ArrayList<>();
            for (String id : target) {
                Map<String, Object> mod = manifestModule(id);
                Map<String, Object> e = new LinkedHashMap<>();
                e.put("id", id);
                e.put("name", Json.str(mod, "name"));
                e.put("version", Json.str(mod, "version"));
                e.put("requires", new ArrayList<>(Json.arr(mod.get("requires"), "requires")));
                entries.add(e);
            }
            byte[] newState = stateBytes(jarSha, Json.str(manifest, "packageVersion", ""), newAgentSha, entries);
            byte[] newConfig = config.edit(PatchInstaller::isOurArg, agentArg(target));
            if (newMb != null) {
                LaunchConfig base = newConfig == null ? config : platform.parseConfig(newConfig);
                newConfig = base.replace(xmxIndex(base), "-Xmx" + newMb + "m");
            }
            byte[] curState = readOrNull(root.resolve(STATE_REL));
            boolean agentSame = newAgentSha.equals(curAgentSha);
            boolean stateSame = curState != null && java.util.Arrays.equals(curState, newState);
            if (agentSame && stateSame && newConfig == null) {
                good(T("nix.up-to-date"));
                return;
            }
            if (chosenMb == null && !confirm(T("nix.install.confirm", "key", n().enterKey()))) {
                info(T("nix.cancelled"));
                return;
            }
            writeProbe();
            if (chosenMb != null) {
                info("");
                mark("[1/3] ", "[OK]", T("progress.check"));
            }
            try {
                clearLeftovers();
                Files.createDirectories(root.resolve(DIR_REL));
                if (!agentSame) publish(agentPath, Files.readAllBytes(pkgAgent), "jar");
                if (!stateSame) publish(root.resolve(STATE_REL), newState, "state");
                if (newConfig != null) publish(platform.configPath(), newConfig, "config");
            } catch (IOException e) {
                throw new Fail(WRITE, T("nix.install.write-failed", "reason", e.getMessage()));
            }
            if (chosenMb == null) {
                good(T("nix.install.done", "count", target.size()));
                return;
            }
            // 修補檔、安裝紀錄、啟動設定都換好才一起報告
            mark("[2/3] ", "[OK]", T("progress.write"));
            mark("[3/3] ", "[OK]", T("progress.record"));
            info("");
            List<String> names = new ArrayList<>();
            for (String id : target) {
                if (!id.equals("core")) names.add(id.startsWith("client-fixes-") ? T("nix.done.fixes", "variant", variantLabel(id)) : variantLabel(id));
            }
            mark("[OK]", T("done.installed", "modules", String.join(T("nix.list-sep"), names)));
            if (newMb != null) mark("[OK]", T("done.memory", "mb", newMb));
            info("");
            info(T("done.next-steam"));
            lines("", T("done.note-update"), "  ");
        } finally {
            unlock(lock);
        }
    }

    private boolean compatFits(List<String> installed, List<String> requested, List<String> loose) {
        if (manifestModule(COMPAT) == null) return false;
        if (requested.stream().noneMatch(r -> r.startsWith("client-fixes-") && !r.equals(COMPAT))) return false;
        List<String> swapped = new ArrayList<>();
        for (String r : requested) swapped.add(r.startsWith("client-fixes-") ? COMPAT : r);
        List<String> ids = resolveInstall(installed, swapped, new ArrayList<>());
        return conflicts(loose, ids).isEmpty();
    }

    private void foreignWarning(List<String> paths) {
        warn(mac() ? T("nix.mac.foreign", "count", paths.size(), "file", paths.get(0)) : T("nix.linux.foreign", "count", paths.size(), "file", paths.get(0)));
    }

    private void otherAgentsNote(List<String> agents) {
        if (agents.isEmpty()) return;
        warn(T("nix.other-agents", "config", n().configName(), "detail", String.join("  ", agents)));
    }

    // ------------------------------------------------------------------ uninstall
    private void uninstall(List<String> requested, boolean all) throws IOException {
        FileLock lock = lock();
        try {
            assertNotRunning();
            LaunchConfig config = readConfig();
            oursElsewhereGate(config);
            Map<String, Object> state = readState();
            List<String> installed = moduleIds(state);
            for (String r : requested) {
                if (!installed.contains(r)) throw new Fail(USAGE, T("nix.uninstall.not-installed", "detail", r));
            }
            List<String> keep = new ArrayList<>(installed);
            keep.removeAll(requested);
            if (all || keep.isEmpty()) {
                removeAll(config, state);
                return;
            }
            // 仍被保留模組依賴的（例如 core）自動保留
            List<Map<String, Object>> entries = new ArrayList<>();
            Set<String> need = new LinkedHashSet<>(keep);
            boolean changed = true;
            while (changed) {
                changed = false;
                for (Object o : Json.arr(state.get("modules"), "modules")) {
                    Map<String, Object> m = Json.obj(o, "module");
                    if (need.contains(m.get("id"))) for (Object r : Json.arr(m.get("requires"), "requires")) changed |= need.add((String) r);
                }
            }
            List<String> kept = new ArrayList<>();
            for (Object o : Json.arr(state.get("modules"), "modules")) {
                Map<String, Object> m = Json.obj(o, "module");
                if (need.contains(m.get("id"))) {
                    entries.add(m);
                    kept.add((String) m.get("id"));
                }
            }
            for (String r : requested) if (kept.contains(r)) info("  " + T("nix.uninstall.still-needed", "module", label(r)));
            if (config.problem != null) {
                throw new Fail(CONFLICT, T("nix.uninstall.unknown-format", "config", n().configName(), "reason", config.problem, "hint", restoreHint()));
            }
            boolean active = config.options.stream().anyMatch(PatchInstaller::isOurArg);
            // Steam 換回原版設定檔時（沒有自家參數）維持沒啟用，不替玩家加回去
            byte[] newConfig = active ? config.edit(PatchInstaller::isOurArg, agentArg(kept)) : null;
            byte[] newState = stateBytes(Json.str(state, "jarSha256"), Json.str(state, "packageVersion", ""), stateAgentSha(state), entries);
            head(T("nix.uninstall.title"));
            info("  " + T("nix.uninstall.removing", "modules", labels(requested.stream().filter(r -> !kept.contains(r)).toList())));
            info("  " + T("nix.uninstall.keeping", "modules", labels(kept)));
            if (!confirm(T("nix.uninstall.confirm", "key", n().enterKey()))) {
                info(T("nix.cancelled"));
                return;
            }
            writeProbe();
            try {
                clearLeftovers();
                if (newConfig != null) publish(platform.configPath(), newConfig, "config");
                publish(root.resolve(STATE_REL), newState, "state");
            } catch (IOException e) {
                throw new Fail(WRITE, T("nix.remove.write-failed", "reason", e.getMessage()));
            }
            good(T("nix.uninstall.done", "modules", labels(kept)));
        } finally {
            unlock(lock);
        }
    }

    private void removeAll(LaunchConfig config, Map<String, Object> state) throws IOException {
        Path agentPath = root.resolve(AGENT_REL);
        byte[] cur = readOrNull(agentPath);
        String cfg = n().configName();
        if (cur != null) {
            String sha = sha256(cur);
            String pkgSha = manifest == null ? null : Json.str(Json.obj(manifest.get("agent"), "agent"), "sha256");
            if (!sha.equals(stateAgentSha(state)) && !sha.equals(pkgSha)) {
                throw new Fail(TAMPERED, T("nix.removeall.tampered", "agent", AGENT_REL, "config", cfg));
            }
        }
        byte[] newConfig = null;
        if (config.problem == null) {
            newConfig = config.edit(PatchInstaller::isOurArg, null);
        } else if (config.mayMention(AGENT_NAME)) {
            throw new Fail(CONFLICT, T("nix.removeall.unknown-format", "config", cfg, "reason", config.problem, "hint", restoreHint()));
        }
        Path dir = root.resolve(DIR_REL);
        boolean any = newConfig != null || state != null || cur != null || Files.exists(dir, LinkOption.NOFOLLOW_LINKS);
        if (!any) {
            good(T("nix.removeall.nothing"));
            return;
        }
        if (interactive) {
            head(T("removeall.title"));
            info(T("removeall.will"));
            if (state != null || cur != null || Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) info("  " + T("removeall.will-folder"));
            if (newConfig != null) info("  " + T("removeall.will-option", "launcher", cfg));
            info(T("removeall.keep"));
            info("  " + T("removeall.keep-game"));
            int xi = config.problem == null ? xmxIndex(config) : -1;
            if (xi >= 0) info("  " + T("removeall.keep-memory", "mb", xmxMb(config.options.get(xi))));
            info("");
            option(T("removeall.key-y") + "    " + T("removeall.key-n"));
            if (!confirm(T("removeall.prompt", "key", n().enterKey()))) {
                info(T("nix.cancelled"));
                return;
            }
        } else {
            head(T("nix.removeall.title"));
            info("  " + T("nix.removeall.removes", "config", cfg, "dir", n().patchDirLabel()));
        }
        writeProbe();
        try {
            clearLeftovers();
            if (newConfig != null) publish(platform.configPath(), newConfig, "config");
            remove(root.resolve(STATE_REL), "state");
            remove(agentPath, "jar");
            if (Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
                try (Stream<Path> s = Files.list(dir)) {
                    if (s.findAny().isEmpty()) Files.delete(dir);
                    else warn(T("nix.removeall.dir-kept", "dir", DIR_REL, "path", dir));
                }
            }
        } catch (IOException e) {
            throw new Fail(WRITE, T("nix.remove.write-failed", "reason", e.getMessage()));
        }
        good(T("nix.removeall.done"));
        int xi = config.problem == null ? xmxIndex(config) : -1;
        int vanillaMb = platform.vanillaMemoryMb();
        if (xi >= 0 && xmxMb(config.options.get(xi)) != vanillaMb) {
            info("  " + T("nix.removeall.memory-stays", "mb", xmxMb(config.options.get(xi)), "vanilla", vanillaMb));
        }
    }

    // ------------------------------------------------------------------ status
    private void status() throws IOException {
        head(T("nix.status.title"));
        info("  " + T("nix.plan.game", "path", platform.gamePath()));
        LaunchConfig config = readConfig();
        String cfg = n().configName();
        if (config.problem != null) warn(T("nix.status.config-format", "config", cfg, "detail", config.problem));
        Path jar = root.resolve("projectzomboid.jar");
        String jarSha = sha256(jar);
        styled("  " + T("nix.status.jar-sha", "sha", jarSha), jarSha, C_DETAIL);
        int xi = config.problem == null ? xmxIndex(config) : -1;
        info("  " + (xi >= 0 ? T("nix.status.memory", "mb", xmxMb(config.options.get(xi))) : T("nix.status.memory-unknown")));
        Map<String, Object> state = readState();
        List<String> ids = moduleIds(state);
        List<String> ours = config.problem == null ? config.options.stream().filter(PatchInstaller::isOurArg).toList() : List.of();
        List<String> oursElsewhere = config.elsewhere.stream().filter(PatchInstaller::isOurArg).toList();
        if (!oursElsewhere.isEmpty()) warn(T("nix.status.ours-elsewhere", "config", cfg, "detail", String.join(" ", oursElsewhere)));
        if (ids.isEmpty()) {
            info("  " + T("nix.status.none"));
            if (!ours.isEmpty()) warn(T("nix.status.orphan-option", "config", cfg, "detail", String.join(" ", ours)));
        } else {
            info("  " + T("nix.status.package", "version", Json.str(state, "packageVersion", "?")));
            Path agent = root.resolve(AGENT_REL);
            boolean fileOk = Files.isRegularFile(agent, LinkOption.NOFOLLOW_LINKS) && sha256(agent).equals(stateAgentSha(state));
            boolean jarOk = jarSha.equals(Json.str(state, "jarSha256", ""));
            String expected = agentArg(ids);
            boolean argOk = ours.size() == 1 && ours.get(0).equals(expected);
            String mark = !fileOk ? T("nix.status.mark-broken")
                    : config.problem != null ? T("nix.status.mark-unknown", "config", cfg)
                    : jarOk && argOk ? T("nix.status.mark-ok") : T("nix.status.mark-off");
            String markColor = !fileOk ? C_BAD : config.problem == null && jarOk && argOk ? C_OK : C_WARN;
            String tag = "[" + T("nix.status.installed") + "]";
            for (String id : ids) styled("    " + tag + " " + label(id) + " (" + id + ") — " + mark, tag, C_OK, "(" + id + ")", C_DETAIL, mark, markColor);
            if (!fileOk) warn(T("nix.status.agent-bad", "agent", AGENT_REL, "config", cfg));
            if (!jarOk) warn(T("nix.status.game-updated"));
            if (ours.isEmpty() && config.problem == null) {
                warn(T("nix.status.not-active", "config", cfg));
            } else if (!argOk && config.problem == null) {
                warn(T("nix.status.option-mismatch", "detail", String.join(" ", ours)));
            } else if (argOk && fileOk && jarOk) {
                styled("  " + T("nix.status.active", "option", expected), expected, C_DETAIL);
            }
        }
        Set<String> packages = jarPackages(jar);
        List<String> loose = null; // null＝讀不到：狀態照印，只是不能說相容版沒有衝突
        try {
            loose = looseClasses(packages);
            if (!loose.isEmpty()) foreignWarning(loose);
        } catch (Fail e) {
            warn(e.getMessage());
        }
        otherAgentsNote(otherAgents(config.allOptions()));
        String chad = chadState(config);
        if (chad != null) warn(chadText(chad, false));
        if (manifest != null) {
            List<String> known = ids.stream().filter(id -> manifestModule(id) != null).toList();
            try {
                List<String> pzopt = conflicts(List.of(), known);
                if (!pzopt.isEmpty()) {
                    boolean compatOk = loose != null && compatFits(List.of(), known, loose);
                    warn(T(compatOk ? "nix.status.pzopt-compat" : "nix.status.pzopt-remove", "file", pzopt.get(0)));
                }
            } catch (Fail e) {
                warn(e.getMessage());
            }
            info("  " + T("nix.status.offers", "version", Json.str(manifest, "packageVersion", "?"), "game", Json.str(manifest, "gameVersion", "?")));
            for (Map<String, Object> m : manifestModules()) {
                String id = (String) m.get("id");
                String tag = "[" + (ids.contains(id) ? T("nix.status.installed") : T("nix.status.available")) + "]";
                styled("    " + tag + " " + label(id) + " (" + id + ") " + Json.str(m, "version", ""), tag, ids.contains(id) ? C_OK : null, "(" + id + ")", C_DETAIL);
            }
            if (!jarSha.equals(Json.str(manifest, "jarSha256"))) warn(T("nix.status.jar-mismatch"));
        }
    }

    // ------------------------------------------------------------------ 互動選單
    private String choice(String prompt, List<String> valid, String dflt) {
        while (true) {
            String a = ask(prompt);
            if (a == null) return "0";
            if (a.isEmpty() && dflt != null) return dflt;
            for (String v : valid) if (v.equalsIgnoreCase(a)) return v;
            bad(T("nix.please-enter", "detail", String.join(" / ", valid)));
        }
    }

    /** 唯讀試算：請求會撞到外來 class、換成相容版就裝得上時回傳衝突清單；算不出來就當沒事。 */
    private List<String> compatAdvice(List<String> requested) {
        try {
            List<String> installed = moduleIds(readState());
            List<String> loose = looseClasses(jarPackages(root.resolve("projectzomboid.jar")));
            List<String> c = conflicts(loose, resolveInstall(installed, requested, new ArrayList<>()));
            if (!c.isEmpty() && compatFits(installed, requested, loose)) return c;
        } catch (IOException | RuntimeException ignored) {
            // 試算失敗不擋選單；真正安裝時會再檢查一次
        }
        return List.of();
    }

    private List<String> selectUninstall(List<String> installed) {
        head(T("nix.uninstall.select-title"));
        for (int k = 0; k < installed.size(); k++) option("  [" + (k + 1) + "] " + label(installed.get(k)));
        option("  " + T("nix.uninstall.select-all"));
        option("  " + T("nix.back"));
        while (true) {
            String a = ask(T("nix.uninstall.select-prompt", "key", n().enterKey()));
            if (a == null || a.equals("0")) return new ArrayList<>();
            if (a.equalsIgnoreCase("A")) return new ArrayList<>(installed);
            Set<String> picked = new LinkedHashSet<>();
            boolean ok = true;
            for (String t : a.split(",")) {
                t = t.trim();
                if (!t.matches("\\d+") || Integer.parseInt(t) < 1 || Integer.parseInt(t) > installed.size()) {
                    ok = false;
                    break;
                }
                picked.add(installed.get(Integer.parseInt(t) - 1));
            }
            if (ok && !picked.isEmpty()) return new ArrayList<>(picked);
            bad(T("nix.invalid-input"));
        }
    }

    private void menu() throws IOException {
        while (true) {
            head(T("menu.title", "version", manifest == null ? "" : Json.str(manifest, "packageVersion", "")).strip());
            info(T("menu.game", "path", platform.gamePath()));
            // 光是開選單不動任何檔案：摘要只讀
            Summary s = summary();
            mark(labelPrefix(T("menu.label-status")), s.mark(), s.sum());
            if (s.why() != null) lines(labelPrefix(T("menu.label-why")), s.why(), "  ");
            info(labelPrefix(T("menu.label-next")) + s.next());
            info("");
            String next = nextKey(s.next());
            option(T("menu.item-1"), next);
            option(T("menu.item-2"), next);
            option(T("menu.item-3"), next);
            option(T("menu.item-4"), next);
            option(memoryLine(), next);
            option(T("menu.item-l", "name", langName(msg.code)), next);
            option(T("menu.item-0"), next);
            String c = choice(T("menu.prompt", "key", n().enterKey()), List.of("0", "1", "2", "3", "4", "5", "L"), null);
            if (c.equals("L")) {
                // 選完語言直接重畫選單，不必再按 Enter
                languageMenu();
                continue;
            }
            if (c.equals("0")) return;
            boolean back = false;
            try {
                switch (c) {
                    case "1" -> {
                        if (manifest == null) {
                            bad(T("nix.menu.no-manifest"));
                        } else {
                            back = planCard(true);
                        }
                    }
                    case "2" -> {
                        List<String> ids = moduleIds(readState());
                        if (ids.isEmpty()) uninstall(List.of(), true);
                        else {
                            List<String> picked = selectUninstall(ids);
                            if (!picked.isEmpty()) uninstall(picked, false);
                        }
                    }
                    case "3" -> uninstall(List.of(), true);
                    case "5" -> memory();
                    default -> status();
                }
            } catch (Fail f) {
                // 選單模式下單一動作失敗不關掉視窗，讓玩家看訊息並改選
                bad(f.getMessage());
                info(T("nix.menu.code", "code", f.code));
            }
            if (back) continue;
            info("");
            if (ask(T("common.enter-back", "key", n().enterKey())) == null) return;
        }
    }

    // ------------------------------------------------------------------ 主選單摘要（契約 §6）
    record Summary(String mark, String sum, String next, String why) {}

    /** 「建議」那一行對應的主選單按鍵（上綠色）；直接啟動遊戲、取得新安裝器、等新版這類沒有按鍵的回空字串。 */
    private String nextKey(String next) {
        for (String k : List.of("status.next-install", "status.next-update", "status.next-reapply", "status.next-reinstall", "status.next-repair")) {
            if (next.equals(T(k))) return "1";
        }
        return next.equals(T("status.next-details")) ? "4" : "";
    }

    /** 和 status() 同一套判斷（修補檔、遊戲 jar、啟動參數）；只讀：不拿鎖、不建 .mdc-patches。Mac/Linux 沒有交易紀錄，沒有 pending。 */
    private Summary summary() {
        try {
            Map<String, Object> state = readState();
            List<String> ids = moduleIds(state);
            LaunchConfig config = readConfig();
            if (config.problem != null) return new Summary("[!]", T("nix.summary.unreadable"), T("status.next-details"), null);
            // 不改的區段（json 巢狀 vmArgs）也有自家參數：安裝、移除都會被 oursElsewhereGate 擋，不建議按 1
            if (config.elsewhere.stream().anyMatch(PatchInstaller::isOurArg)) return new Summary("[X]", T("status.sum-elsewhere"), T("status.next-details"), null);
            List<String> ours = config.options.stream().filter(PatchInstaller::isOurArg).toList();
            Summary broken = new Summary("[X]", T("status.sum-broken"), T("status.next-repair"), T("status.why-broken"));
            // 沒有紀錄卻有自家參數：遊戲會去載不存在的修補檔
            if (ids.isEmpty()) return ours.isEmpty() ? new Summary("[i]", T("status.sum-none"), T("status.next-install"), null) : broken;
            Path agent = root.resolve(AGENT_REL);
            if (!Files.isRegularFile(agent, LinkOption.NOFOLLOW_LINKS) || !sha256(agent).equals(stateAgentSha(state))) return broken;
            String jarSha = jarSha();
            String pkgJar = manifest == null ? "" : Json.str(manifest, "jarSha256");
            if (!jarSha.equals(Json.str(state, "jarSha256", ""))) {
                // 只有安裝包正好對應現在的遊戲才建議按 1；否則等新修補
                return new Summary("[!]", T("status.sum-game-changed"), pkgJar.equals(jarSha) ? T("status.next-reinstall")
                        : T("status.next-wait", "game", manifest == null ? "?" : Json.str(manifest, "gameVersion", "?")), T("status.why-game-changed"));
            }
            if (!(ours.size() == 1 && ours.get(0).equals(agentArg(ids)))) {
                return new Summary("[!]", T("status.sum-off"), T("status.next-reapply"), T("status.why-off"));
            }
            String old = Json.str(state, "packageVersion", "");
            String variant = ids.stream().filter(id -> id.startsWith("client-fixes-")).findFirst()
                    .orElse(ids.stream().filter(id -> !id.equals("core")).findFirst().orElse("core"));
            String active = T("status.sum-active", "variant", variantLabel(variant), "version", old);
            if (manifest != null) {
                String nw = Json.str(manifest, "packageVersion", "");
                Integer cmp = compareVersions(nw, old);
                if (!pkgJar.equals(jarSha)) {
                    // 修補仍然有效，只是這個安裝包是給別的遊戲版本的：不建議按 1；安裝包比已裝的舊就請玩家取得最新的安裝器
                    return new Summary("[OK]", active, T("status.next-play"), cmp != null && cmp < 0 ? T("status.why-older-installer", "new", nw)
                            : T("status.why-other-game", "version", nw, "game", Json.str(manifest, "gameVersion", "?")));
                }
                if (cmp != null && cmp > 0) return new Summary("[!]", T("status.sum-outdated", "new", nw, "old", old), T("status.next-update"), null);
                if (cmp != null && cmp < 0) return new Summary("[i]", T("status.sum-newer", "old", old, "new", nw), T("status.next-newer"), null);
            }
            return new Summary("[OK]", active, T("status.next-play"), null);
        } catch (IOException | RuntimeException e) {
            // 安裝紀錄或啟動設定讀不懂：主選單照樣能用，細節看 [4]
            return new Summary("[!]", T("nix.summary.unreadable"), T("status.next-details"), null);
        }
    }

    /** 遊戲 jar 的雜湊（約 65 MB）同一次執行只算一次；安裝器不會改它。 */
    private String jarSha() throws IOException {
        if (jarShaCache == null) jarShaCache = sha256(root.resolve("projectzomboid.jar"));
        return jarShaCache;
    }

    /** 去掉開頭的 v、以 . 分段逐段比數字；任一邊解析不了回 null（不說誰新）。 */
    static Integer compareVersions(String a, String b) {
        int[] x = versionParts(a), y = versionParts(b);
        if (x == null || y == null) return null;
        for (int k = 0; k < Math.max(x.length, y.length); k++) {
            int d = Integer.compare(k < x.length ? x[k] : 0, k < y.length ? y[k] : 0);
            if (d != 0) return d;
        }
        return 0;
    }

    private static int[] versionParts(String v) {
        String s = v.startsWith("v") || v.startsWith("V") ? v.substring(1) : v;
        if (!s.matches("\\d{1,9}(\\.\\d{1,9})*")) return null;
        return java.util.Arrays.stream(s.split("\\.")).mapToInt(Integer::parseInt).toArray();
    }

    private String variantLabel(String id) {
        return switch (id) {
            case "client-fixes-standard" -> T("variant.standard");
            case "client-fixes-lowmem" -> T("variant.lowmem");
            case COMPAT -> T("variant.compat");
            case "profiler" -> "DevProfiler";
            default -> label(id);
        };
    }

    // ------------------------------------------------------------------ 主選單 [L]：語言
    private String langName(String code) {
        return switch (code) {
            case "CH" -> T("lang.name.ch");
            case "CN" -> T("lang.name.cn");
            case "JP" -> T("lang.name.jp");
            case "KO" -> T("lang.name.ko");
            case "RU" -> T("lang.name.ru");
            case "ES" -> T("lang.name.es");
            case "PTBR" -> T("lang.name.ptbr");
            case "TR" -> T("lang.name.tr");
            case "FR" -> T("lang.name.fr");
            case "PL" -> T("lang.name.pl");
            case "DE" -> T("lang.name.de");
            default -> T("lang.name.en");
        };
    }

    /** 沒有明確 --lang 時：記住的語言 ＞ 系統語言 ＞ EN。 */
    private String autoLang() {
        String saved = savedLang();
        if (saved != null) return saved;
        String sys = Msg.code(sysLang);
        return sys != null ? sys : "EN";
    }

    /** 記住檔只有一行代碼；不存在、讀不到或內容無效都當沒記。 */
    private String savedLang() {
        if (langFile == null) return null;
        try {
            return Msg.code(Files.readString(langFile));
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** 12 語清單：輸入編號或代碼就記住並切換；[A] 刪掉記住的語言、回到跟隨系統；[0] 不變。 */
    private void languageMenu() {
        while (true) {
            head(T("lang.title"));
            String name = langName(msg.code);
            info(langExplicit || !langForgotten && savedLang() != null ? T("lang.current", "name", name) : T("lang.current-auto", "name", name));
            info("");
            // 只對齊 ASCII 的編號與代碼欄，母語名稱放最後
            for (int k = 0; k < Msg.CODES.size(); k++) option(String.format("%4s %-6s", "[" + (k + 1) + "]", Msg.CODES.get(k)) + langName(Msg.CODES.get(k)));
            option(" " + T("lang.auto"));
            option(" " + T("lang.back"));
            String a = ask(T("lang.prompt"));
            if (a == null || a.equals("0")) return;
            if (a.equalsIgnoreCase("A")) {
                if (langFile != null) {
                    try {
                        Files.deleteIfExists(langFile);
                    } catch (IOException e) {
                        // 刪不掉也照樣在這次跟隨系統
                    }
                }
                langExplicit = false;
                langForgotten = true;
                String sys = Msg.code(sysLang);
                msg = new Msg(sys != null ? sys : "EN");
                return;
            }
            String code = a.matches("\\d{1,2}") && Integer.parseInt(a) >= 1 && Integer.parseInt(a) <= Msg.CODES.size()
                    ? Msg.CODES.get(Integer.parseInt(a) - 1) : Msg.code(a);
            if (code != null) {
                if (langFile != null) {
                    try {
                        Files.createDirectories(langFile.getParent());
                        Files.writeString(langFile, code + "\n");
                    } catch (IOException | RuntimeException e) {
                        // 寫不進去就只在這次有效
                    }
                }
                langExplicit = true;
                langForgotten = false;
                msg = new Msg(code);
                return;
            }
            mark("[X]", T("common.invalid-choice", "input", a));
        }
    }

    // ------------------------------------------------------------------ 主選單 [1]：計畫卡
    /**
     * 版本與記憶體先依這台電腦選好：已裝的版本 ＞ 記憶體 32 GB 以上標準版、其餘（含查不到）省記憶體版；完整版撞到別的 MOD
     * 而相容版裝得上就相容版；記憶體上限低於建議值就預選調高。[V] [M] [D] 改選擇，[Y] 才動檔案。
     * 回傳 true＝玩家自己回主選單（[N]、代碼 4 畫面按 [0]），不再要求按 Enter。
     */
    private boolean planCard(boolean inMenu) throws IOException {
        chadPreflight();
        List<String> variants = new ArrayList<>();
        boolean hasProfiler = false;
        for (Map<String, Object> m : manifestModules()) {
            String id = (String) m.get("id");
            if (id.startsWith("client-fixes-")) variants.add(id);
            if (id.equals("profiler")) hasProfiler = true;
        }
        List<String> installed = List.of();
        String installedVersion = null;
        try {
            Map<String, Object> state = readState();
            installed = moduleIds(state);
            if (!installed.isEmpty()) installedVersion = Json.str(state, "packageVersion", "");
        } catch (Fail e) {
            // 讀不懂的紀錄交給安裝時的檢查說明
        }
        String variant = installed.stream().filter(variants::contains).findFirst().orElse(null);
        String why = null;
        if (variant == null && !variants.isEmpty()) {
            variant = ramGb >= 32 ? "client-fixes-standard" : "client-fixes-lowmem";
            if (!variants.contains(variant)) variant = variants.get(0);
            why = ramGb > 0 ? T("plan.variant-why-ram", "gb", ramGb) : T("plan.variant-why-unknown");
        }
        if (variant != null && !variant.equals(COMPAT) && variants.contains(COMPAT)) {
            List<String> clash = compatAdvice(List.of(variant));
            if (!clash.isEmpty()) {
                variant = COMPAT;
                why = T("plan.variant-why-clash", "mod", clash.get(0).startsWith(PZOPT) ? "PZ_Optimization" : clash.get(0));
            }
        }
        // 已裝的 DevProfiler 安裝時一律保留（安裝是「加裝」），[D] 只給還沒裝的時候；包裡只有它就直接裝它
        boolean profilerKept = installed.contains("profiler");
        boolean addProfiler = hasProfiler && variant == null && !profilerKept;
        int cur = 0;
        boolean knownXmx = false; // 讀到 -Xmx0m 也算辨識出現值（cur 是 0），和 install() 寫入的條件一致
        boolean canRaise = false;
        int rec = recommendedMb(ramGb);
        boolean showCard = false;
        try {
            LaunchConfig config = readConfig();
            int xi = config.problem == null ? xmxIndex(config) : -1;
            knownXmx = xi >= 0;
            if (knownXmx) cur = xmxMb(config.options.get(xi));
            // 帶 --memory-mb 時照它做、不給 [M]；沒有 -Xmx 或開不起來交給 install()（代碼 7）
            canRaise = memoryMb == null && cur > 0 && rec > cur && memoryBlocker(config.allOptions(), rec) == null; // 初始堆積比建議值大時調了也開不起來
            // 遊戲版本不符就不出計畫卡：直接交給 install() 說明（代碼 5）
            showCard = jarSha().equals(Json.str(manifest, "jarSha256"));
        } catch (Fail | IOException e) {
            // 讀不到就交給 install() 的檢查說明
        }
        int mb = canRaise ? rec : 0;
        if (!showCard) {
            // 不出計畫卡（例如遊戲版本不符）就走舊流程：印計畫、要玩家確認，版本不符在那裡報代碼 5
            install(planRequest(variant, addProfiler, profilerKept), false);
            return false;
        }

        while (true) {
            head(T("plan.title"));
            String pkgVersion = Json.str(manifest, "packageVersion", "");
            info(T("plan.versions-match", "game", Json.str(manifest, "gameVersion", "?"), "version", pkgVersion));
            // 跑舊的離線包會降版：只提醒，不改流程、不多問一次
            Integer down = installedVersion == null ? null : compareVersions(pkgVersion, installedVersion);
            if (down != null && down < 0) mark("[!]", T("plan.downgrade", "old", installedVersion, "new", pkgVersion));
            info("");
            if (variant != null) {
                info(T("plan.variant", "variant", variantLabel(variant)));
                if (why != null) lines("  ", why, "  ");
            }
            if (memoryMb != null && knownXmx) {
                // --memory-mb：顯示的就是 install() 會寫的值（調低也用這行）
                if (memoryMb != cur) {
                    info(T("plan.memory-raise", "from", cur, "to", memoryMb));
                    lines("  ", T("plan.memory-raise-note"), "  ");
                } else {
                    info(T("plan.memory-keep", "current", cur));
                }
            } else if (canRaise && mb > 0) {
                info(T("plan.memory-raise", "from", cur, "to", mb));
                lines("  ", T("plan.memory-raise-note"), "  ");
            } else if (canRaise) {
                info(T("plan.memory-keep", "current", cur));
            }
            if (addProfiler || profilerKept) info(T("plan.devprof"));
            lines("", T("plan.changes", "launcher", n().configName()), "  ");
            info(T("plan.untouched"));
            info("");
            option(T("plan.key-y") + (variants.size() > 1 ? "    " + T("plan.key-v") : ""), "Y");
            if (canRaise) option(mb > 0 ? T("plan.key-m-keep", "current", cur) : T("plan.key-m-raise", "to", rec));
            if (hasProfiler && variant != null && !profilerKept) option(addProfiler ? T("plan.key-d-drop") : T("plan.key-d-add"));
            option(T("plan.key-n"));
            String r = ask(T("plan.prompt", "key", n().enterKey()));
            if (r == null) return true;
            String a = r.toUpperCase(Locale.ROOT);
            if (a.equals("Y")) {
                try {
                    install(planRequest(variant, addProfiler, profilerKept), false, mb);
                    return false;
                } catch (Fail f) {
                    // 單獨的 install 動作沒有主選單可回：和 Windows 一樣直接以代碼 4 結束
                    if (f.code != RUNNING || !inMenu) throw f;
                    // 通過重新檢查就回到計畫卡，選擇照舊、不直接寫檔
                    if (!waitClosed(f)) return true;
                }
            } else if (a.equals("V") && variants.size() > 1) {
                head(T("variant.title"));
                String suggested = null;
                List<String> nums = new ArrayList<>();
                for (int k = 0; k < variants.size(); k++) {
                    String num = String.valueOf(k + 1);
                    nums.add(num);
                    boolean cur0 = variants.get(k).equals(variant);
                    if (cur0) suggested = num;
                    option("  [" + num + "] " + T("module.name." + variants.get(k)) + (cur0 ? " " + T("variant.suggested") : ""));
                }
                String pick = choice(T("variant.prompt", "key", n().enterKey()), nums, suggested);
                if (pick.equals("0")) return true; // EOF
                if (!variants.get(Integer.parseInt(pick) - 1).equals(variant)) {
                    variant = variants.get(Integer.parseInt(pick) - 1);
                    why = null;
                }
            } else if (a.equals("M") && canRaise) {
                mb = mb > 0 ? 0 : rec;
            } else if (a.equals("D") && hasProfiler && variant != null && !profilerKept) {
                addProfiler = !addProfiler;
            } else if (a.equals("N")) {
                info(T("nix.cancelled"));
                return true;
            } else {
                mark("[X]", T("common.invalid-choice", "input", a));
            }
        }
    }

    /** 計畫卡要裝的模組；包裡沒有修補、DevProfiler 已裝時仍帶 profiler（install() 會回「已是最新」，不是代碼 2）。 */
    private static List<String> planRequest(String variant, boolean addProfiler, boolean profilerKept) {
        List<String> req = new ArrayList<>();
        if (variant != null) req.add(variant);
        if (addProfiler || variant == null && profilerKept) req.add("profiler");
        return req;
    }

    /** 代碼 4 的畫面：[R] 用和安裝同一套檢查（目錄鎖＋行程）重查，通過回 true；[0] 回 false。 */
    private boolean waitClosed(Fail f) throws IOException {
        while (true) {
            String what, next;
            switch (f.reason == null ? "unknown" : f.reason) {
                case "game" -> {
                    what = T("err.running.game");
                    next = T("err.running.game-next");
                }
                case "locked" -> {
                    what = T("err.running.locked");
                    next = T("err.running.locked-next");
                }
                default -> {
                    what = T("err.running.unknown");
                    next = T("err.running.unknown-next", "detail", f.getMessage());
                }
            }
            info("");
            mark("[X]", T("nix.plan.not-installed", "reason", what));
            info("    " + T("err.nothing-changed"));
            info("");
            lines("", next, "");
            info("");
            option(T("err.key-retry") + "      " + T("err.key-back"));
            info(T("err.code", "code", RUNNING));
            while (true) {
                String a = ask(T("err.prompt-retry", "key", n().enterKey()));
                if (a == null || a.equals("0")) return false;
                if (a.equalsIgnoreCase("R")) break;
                mark("[X]", T("common.invalid-choice", "input", a));
            }
            try {
                FileLock l = lock();
                try {
                    assertNotRunning();
                } finally {
                    unlock(l);
                }
                return true;
            } catch (Fail again) {
                if (again.code != RUNNING) throw again;
                f = again;
            }
        }
    }

    // ------------------------------------------------------------------ 主選單 [5]：調整遊戲記憶體上限
    /** 主選單那一行；讀不到或認不得只說無法判斷（主選單不因此失敗）。 */
    private String memoryLine() {
        int cur = -1;
        try {
            LaunchConfig p = readConfig();
            int xi = p.problem == null ? xmxIndex(p) : -1;
            if (xi >= 0) cur = xmxMb(p.options.get(xi));
        } catch (Fail | IOException e) {
            // 照樣顯示主選單
        }
        if (cur < 0) return T("menu.item-5-unknown");
        int rec = recommendedMb(ramGb);
        return rec > 0 ? T("menu.item-5", "current", cur, "suggested", rec) : T("menu.item-5-nosuggest", "current", cur);
    }

    /** 只改 -Xmx：沒裝修補也能改；不走 configGate（那些是 agent 的前提）；單檔原子替換，不碰安裝紀錄。 */
    private void memory() throws IOException {
        FileLock lock = lock();
        try {
            assertNotRunning();
            LaunchConfig config = readConfig();
            String cfg = n().configName();
            if (config.problem != null) {
                throw new Fail(CONFLICT, T("nix.memory.unknown-format", "config", cfg, "reason", config.problem, "hint", restoreHint()));
            }
            int xi = xmxIndex(config);
            int vanillaMb = platform.vanillaMemoryMb();
            if (xi < 0) {
                String detail = platform.noXmxDetail(config, msg);
                if (detail != null) throw new Fail(CONFLICT, detail);
                throw new Fail(CONFLICT, T("nix.memory.no-xmx", "config", cfg, "vanilla", vanillaMb));
            }
            int cur = xmxMb(config.options.get(xi)), rec = recommendedMb(ramGb);
            head(T("nix.memory.change-title"));
            for (String w : platform.memoryWarnings(config, msg)) warn(w);
            info("  " + T("nix.memory.current", "cur", cur, "config", cfg, "option", config.options.get(xi)));
            if (rec > 0) info("  " + (mac() ? T("nix.mac.memory-rec", "ram", ramGb, "rec", rec) : T("nix.linux.memory-rec", "ram", ramGb, "rec", rec)));
            else if (ramGb > 0) info("  " + (mac() ? T("nix.mac.memory-no-rec", "ram", ramGb) : T("nix.linux.memory-no-rec", "ram", ramGb)));
            info("  " + T("nix.memory.own-setting", "vanilla", vanillaMb));
            List<String> opts = new ArrayList<>(List.of("0"));
            if (rec > 0) {
                option("  " + T("nix.memory.opt-rec", "rec", rec));
                opts.add("1");
            }
            option("  " + T("nix.memory.opt-custom"));
            option("  " + T("nix.memory.opt-default", "vanilla", vanillaMb));
            option("  " + T("nix.back"));
            opts.add("2");
            opts.add("3");
            String c = choice(T("nix.type-number", "key", n().enterKey()), opts, null);
            if (c.equals("0")) return;
            int mb = c.equals("1") ? rec : vanillaMb;
            if (c.equals("2")) {
                info("  " + T("nix.memory.custom-help", "vanilla", vanillaMb, "key", n().enterKey()));
                while (true) {
                    String a = ask("MB");
                    if (a == null || a.isEmpty()) {
                        info(T("nix.cancelled"));
                        return;
                    }
                    int num = a.matches("\\d{1,7}") ? Integer.parseInt(a) : -1;
                    String why = num < vanillaMb ? T("nix.memory.custom-too-low", "vanilla", vanillaMb)
                            : ramGb > 0 && num > ramGb * 1024 ? (mac() ? T("nix.mac.memory-too-high", "ram", ramGb, "mb", ramGb * 1024)
                                    : T("nix.linux.memory-too-high", "ram", ramGb, "mb", ramGb * 1024))
                            : memoryBlocker(config.allOptions(), num);
                    if (why == null) {
                        mb = num;
                        break;
                    }
                    bad(why);
                }
            } else {
                String why = memoryBlocker(config.allOptions(), mb);
                if (why != null) throw new Fail(CONFLICT, why);
            }
            if (mb == cur) {
                good(T("nix.memory.same", "cur", cur));
                return;
            }
            info("  " + T("nix.plan.memory", "from", cur, "to", mb));
            // shortcut: 「過半」是經驗值（建議值表最高是 RAM 的 37.5%），沒實測；有玩家回報再調
            if (c.equals("2") && ramGb > 0 && mb > ramGb * 512) {
                warn(mac() ? T("nix.mac.memory-over-half", "mb", mb, "ram", ramGb) : T("nix.linux.memory-over-half", "mb", mb, "ram", ramGb));
            }
            if (!confirm(T("nix.memory.confirm", "key", n().enterKey()))) {
                info(T("nix.cancelled"));
                return;
            }
            byte[] newConfig = config.replace(xi, "-Xmx" + mb + "m");
            writeProbe();
            try {
                clearLeftovers();
                publish(platform.configPath(), newConfig, "config");
            } catch (IOException e) {
                throw new Fail(WRITE, T("nix.memory.write-failed", "config", cfg, "detail", e.getMessage()));
            }
            good(T("nix.memory.done", "mb", mb));
        } finally {
            unlock(lock);
        }
    }

    // ------------------------------------------------------------------ SHA
    static String sha256(Path p) throws IOException {
        MessageDigest d = digest();
        try (InputStream s = Files.newInputStream(p)) {
            byte[] buf = new byte[65536];
            for (int n; (n = s.read(buf)) > 0;) d.update(buf, 0, n);
        }
        return HexFormat.of().formatHex(d.digest());
    }

    static String sha256(byte[] b) {
        return HexFormat.of().formatHex(digest().digest(b));
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
