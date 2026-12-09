import java.io.BufferedReader;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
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
import java.util.TreeSet;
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

        Fail(int code, String message) {
            super(message);
            this.code = code;
        }
    }

    private final PrintStream out;
    private final BufferedReader in;
    private boolean zh;
    private boolean interactive = true;
    private int ramGb;
    private Integer memoryMb;
    private Platform platform;
    private Path root;
    private Path pkgDir;
    private Map<String, Object> manifest;

    private PatchInstaller(InputStream in, PrintStream out) {
        this.in = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        this.out = out;
    }

    public static void main(String[] args) {
        PrintStream o = new PrintStream(new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8);
        System.exit(run(args, System.in, o));
    }

    static int run(String[] args, InputStream in, PrintStream out) {
        PatchInstaller m = new PatchInstaller(in, out);
        try {
            m.main0(args);
            return OK;
        } catch (Fail f) {
            out.println();
            m.bad(f.getMessage());
            out.println(m.L("結束代碼：", "Exit code: ") + f.code);
            return f.code;
        } catch (Exception e) {
            out.println();
            m.bad(e.toString());
            e.printStackTrace(out);
            out.println(m.L("結束代碼：", "Exit code: ") + INTERNAL);
            return INTERNAL;
        }
    }

    // ------------------------------------------------------------------ 輸出
    String L(String zhText, String en) {
        return zh ? zhText : en;
    }

    private void info(String m) {
        out.println(m);
    }

    private void head(String m) {
        out.println();
        out.println("== " + m);
    }

    private void good(String m) {
        out.println(m);
    }

    private void warn(String m) {
        out.println(L("[警告] ", "[Warning] ") + m);
    }

    private void bad(String m) {
        out.println(L("[錯誤] ", "[Error] ") + m);
    }

    private static String zhJoin(String a, String b) {
        boolean aAscii = !a.isEmpty() && a.charAt(a.length() - 1) < 128;
        boolean bAscii = !b.isEmpty() && b.charAt(0) < 128;
        return aAscii != bAscii ? a + " " + b : a + b;
    }

    private Platform.Nouns n() {
        return platform.nouns();
    }
    private String ask(String prompt) {
        out.print(prompt + ": ");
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
        String action = "menu", appArg = null, gameDirArg = null, pkgArg = null, lang = "auto";
        List<String> requested = new ArrayList<>(), memoryArgs = new ArrayList<>();
        boolean all = false;
        for (int k = 0; k < args.length; k++) {
            String a = args[k];
            switch (a) {
                case "menu", "status", "install", "uninstall", "quick" -> action = a;
                case "--all" -> all = true;
                case "--non-interactive" -> interactive = false;
                case "--app", "--game-dir", "--package-dir", "--modules", "--ram-gb", "--lang", "--memory-mb" -> {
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
                        default -> lang = v;
                    }
                }
                default -> throw new Fail(USAGE, "unknown argument: " + a
                        + "\nusage: [menu|status|install|quick|uninstall] (--app <Project Zomboid.app> | --game-dir <dir>) [--package-dir <dir>]"
                        + " [--modules id,...] [--all] [--non-interactive] [--ram-gb N] [--memory-mb N] [--lang auto|zh|en]");
            }
        }
        if (!Set.of("auto", "zh", "en").contains(lang)) throw new Fail(USAGE, "--lang must be auto, zh or en");
        zh = lang.equals("auto") ? Locale.getDefault().getLanguage().equals("zh") : lang.equals("zh");
        if (action.equals("menu") && !interactive) {
            throw new Fail(USAGE, L("--non-interactive 必須搭配 status、install 或 uninstall。", "--non-interactive requires status, install or uninstall."));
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
        platform = mac ? MacPlatform.resolve(appArg, zh) : LinuxPlatform.resolve(gameDirArg, zh);
        root = platform.gameRoot();
        pkgDir = pkgArg != null ? Path.of(pkgArg).toAbsolutePath().normalize() : defaultPackageDir();
        if (pkgDir != null && Files.isRegularFile(pkgDir.resolve("manifest.json"))) manifest = readManifest(pkgDir);
        if ((action.equals("install") || action.equals("quick")) && manifest == null) {
            throw new Fail(PACKAGE, L("找不到 manifest.json：請從解壓後的安裝包資料夾執行。", "manifest.json not found: run this from the extracted package folder."));
        }
        switch (action) {
            case "status" -> status();
            case "quick" -> install(quickTargets(), false);
            case "install" -> {
                List<String> req = requested;
                if (!all && req.isEmpty() && interactive) {
                    req = selectInstall();
                    if (req.isEmpty()) {
                        info(L("已取消。", "Cancelled."));
                        return;
                    }
                }
                install(req, all);
            }
            case "uninstall" -> {
                List<String> req = requested;
                if (!all && req.isEmpty()) {
                    if (!interactive) throw new Fail(USAGE, L("沒有指定要移除的模組（--modules id,... 或 --all）。", "No modules given (--modules id,... or --all)."));
                    List<String> ids = moduleIds(readState());
                    if (ids.isEmpty()) {
                        all = true;
                    } else {
                        req = selectUninstall(ids);
                        if (req.isEmpty()) {
                            info(L("已取消。", "Cancelled."));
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
            throw new Fail(PACKAGE, L("安裝包的 manifest.json 有問題：", "The package's manifest.json is broken: ") + e.getMessage());
        }
        return m;
    }

    private Path packageAgent() throws IOException {
        Path a = pkgDir.resolve(AGENT_NAME);
        String want = Json.str(Json.obj(manifest.get("agent"), "agent"), "sha256");
        if (!Files.isRegularFile(a) || !sha256(a).equals(want)) {
            throw new Fail(PACKAGE, L("安裝包裡的 " + AGENT_NAME + " 缺少或內容不符（請重新下載並整包解壓）。",
                    AGENT_NAME + " in the package is missing or does not match (download again and extract the whole zip)."));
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

    String label(String id) {
        return switch (id) {
            case "core" -> L("核心元件", "Core components");
            case "profiler" -> L("開發者工具 DevProfiler", "DevProfiler developer tool");
            case "client-fixes-standard" -> L("客戶端修復（標準版）", "Client fixes (standard)");
            case "client-fixes-lowmem" -> L("客戶端修復（省記憶體版）", "Client fixes (low-memory)");
            case COMPAT -> L("客戶端修復（相容版）", "Client fixes (compatible)");
            default -> id;
        };
    }

    private String labels(List<String> ids) {
        List<String> r = new ArrayList<>();
        for (String id : ids) r.add(label(id));
        return String.join(L("、", ", "), r);
    }

    // ------------------------------------------------------------------ 安裝紀錄
    private Map<String, Object> readState() throws IOException {
        Path p = root.resolve(STATE_REL);
        if (Files.isSymbolicLink(root.resolve(DIR_REL)) || Files.isSymbolicLink(p)) {
            throw new Fail(CONFLICT, L(DIR_REL + " 或 state.json 是符號連結，不會處理。", DIR_REL + " or state.json is a symbolic link; it will not be touched."));
        }
        if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) return null;
        Map<String, Object> s;
        try {
            s = Json.obj(Json.parse(Files.readString(p)), "state.json");
            if (!Long.valueOf(2).equals(s.get("schemaVersion"))) throw new IllegalArgumentException("schemaVersion is not 2");
            if (!AGENT_REL.equals(Json.str(Json.obj(s.get("agent"), "agent"), "path"))) {
                throw new Fail(CONFLICT, L(STATE_REL + " 記的修補檔位置不是 " + AGENT_REL + "，不會處理。", STATE_REL + " records a patch file location other than " + AGENT_REL + "; it will not be touched."));
            }
            for (Object o : Json.arr(s.get("modules"), "modules")) {
                if (!MODULE_IDS.contains(Json.str(Json.obj(o, "module"), "id"))) throw new IllegalArgumentException("unknown module");
            }
        } catch (IllegalArgumentException e) {
            throw new Fail(INTERNAL, L(STATE_REL + " 這個安裝器不認得（" + e.getMessage() + "），請用對應版本的安裝包處理。",
                    STATE_REL + " is not understood by this installer (" + e.getMessage() + "); use the matching package version."));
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
                throw new Fail(USAGE, L("未知的模組 id：", "Unknown module id: ") + r + " (" + String.join(", ", ids) + ")");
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
                throw new Fail(USAGE, L("同一組只能選一個變體：", "Only one variant of a group can be chosen: ") + String.join(", ", req));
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
        if (state.equals("files")) {
            return L("遊戲資料夾裡還有 Chad Optimizer 的檔案（chadboot/ChadBoot.jar），但啟動設定裡沒有它的啟動參數，所以它現在不會載入（常見原因：Steam 更新或驗證遊戲檔案把啟動設定換回原版，或它移除後檔案沒清乾淨）。它和本包不能一起用，相容版也一樣：之後若重新啟用它（重跑它的安裝，或經 ZombieBuddy 裝回去），本包多數修補就不會生效。只打算用其中一個再繼續。",
                    "The game folder still has Chad Optimizer's files (chadboot/ChadBoot.jar), but the launch settings do not have its launch option, so it does not load now (usually because a Steam update or file verification put the original launch settings back, or its files were left after it was removed). It and this package cannot be used together, not even the compatible version: if you turn it on again (by running its installer again, or through ZombieBuddy), most of this package's fixes stop taking effect. Continue only if you plan to use just one of them.");
        }
        String arg = state.substring("active:".length());
        return L("偵測到 Chad Optimizer（啟動設定裡有 " + arg + "）。它和本包不能一起用，相容版也一樣：它會先改掉本包要修補的遊戲 class，本包看到 class 已被改過就不套用，誰排前面都一樣。結果是多數修補不生效（例如開車瞬移、車掉到地板下、搬屍體），主選單也不會出現本包的狀態框，看不出來沒生效（console 會有 [mdc-agent] NOT APPLIED）。請二選一：要用本包，先用 Chad Optimizer 自己的方式移除它（遊戲內 Chad Optimizer 選單裡的移除（UNINSTALL），或取消訂閱後開一次遊戲到主選單再關閉），再執行本安裝器；要用 Chad Optimizer 就不要裝本包，已經裝了的話，執行「全部移除」。不要手動刪 chadboot 資料夾：啟動設定還指著它時，遊戲會開不起來；已經開不起來時，用 Steam 的「驗證遊戲檔案的完整性」把啟動設定換回原版，再執行本安裝器。"
                        + (install ? "這次沒有安裝，也沒有變更任何檔案。" : ""),
                "Chad Optimizer was found (the launch settings have " + arg + "). It and this package cannot be used together, not even the compatible version: it changes the game classes this package patches first, and this package skips a class that was already changed, whichever loads first. Most fixes then do not take effect (for example vehicle teleports, vehicles under the floor, carrying corpses), and the main menu does not show this package's status box, so you cannot tell (the console shows [mdc-agent] NOT APPLIED). Pick one: to use this package, first remove Chad Optimizer its own way (Uninstall in the in-game Chad Optimizer menu, or unsubscribe and start the game once to the main menu, then close it), then run this installer again; to use Chad Optimizer, do not install this package, and if it is already installed, run \"Remove everything\". Do not delete the chadboot folder by hand: while the launch settings still point to it, the game does not start; if it already does not start, use Steam's Verify integrity of game files to put the original launch settings back, then run this installer again."
                        + (install ? " This time nothing was installed and no file was changed." : ""));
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
            String cfg = n().configName();
            throw new Fail(CONFLICT, L(zhJoin(cfg, "是符號連結，不會修改。"), cfg + " is a symbolic link; it will not be changed."));
        }
        return platform.parseConfig(Files.readAllBytes(cp));
    }

    private String restoreHint() {
        return L("請用 Steam 驗證遊戲檔案的完整性（Project Zomboid → 內容 → 已安裝的檔案 → 驗證遊戲檔案的完整性）後再執行一次。",
                "Verify the game files with Steam (Project Zomboid > Properties > Installed Files > Verify integrity of game files), then run this again.");
    }

    /** 安裝前提：啟動設定可以只改自家那行，加上平台自己的檢查。 */
    private void configGate(LaunchConfig c) throws IOException {
        if (c.problem != null) {
            String cfg = n().configName();
            throw new Fail(CONFLICT, L(zhJoin(cfg, "的格式和遊戲原本的不同（" + c.problem + "），不知道怎麼安全地加上啟動參數。"),
                    cfg + " does not look like the game's own file (" + c.problem + "), so the launch option cannot be added safely. ") + restoreHint());
        }
        platform.checkInstallGate(c, zh, restoreHint());
        oursElsewhereGate(c);
    }

    /** 會生效但這個安裝器不改的區段（json 的巢狀 vmArgs）裡也有自家那一條時，改了頂層或刪掉 jar 都會讓遊戲帶著錯的參數啟動。 */
    private void oursElsewhereGate(LaunchConfig c) {
        List<String> ours = c.elsewhere.stream().filter(PatchInstaller::isOurArg).toList();
        if (ours.isEmpty()) return;
        String cfg = n().configName();
        throw new Fail(CONFLICT, L(zhJoin(cfg, "的其他區段也有本包的啟動參數（" + String.join(" ", ours) + "），這個安裝器只改頂層的 ") + n().optionsName() + "，不會動那裡。請手動刪掉那一條後再執行一次。",
                cfg + " has this package's launch option in another section too (" + String.join(" ", ours) + "); this installer only edits the top-level " + n().optionsName() + " and will not touch it there. Delete that entry by hand, then run this again."));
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

    /** jar 裡有的頂層 package 目錄底下的 .class（遊戲根相對、正斜線）。Mac 沒出過 loose class 版，全部都是外來的。 */
    private List<String> looseClasses(Set<String> packages) throws IOException {
        Set<String> tops = new TreeSet<>();
        for (String p : packages) tops.add(p.split("/")[0]);
        List<String> found = new ArrayList<>();
        for (String t : tops) {
            Path d = root.resolve(t);
            if (!Files.isDirectory(d, LinkOption.NOFOLLOW_LINKS)) continue;
            try (Stream<Path> s = Files.walk(d)) {
                s.filter(f -> f.toString().endsWith(".class") && Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS))
                        .forEach(f -> found.add(root.relativize(f).toString().replace('\\', '/')));
            }
        }
        found.sort(null);
        return found;
    }

    /** PZ_Optimization（42.22 起是 Java agent）換掉的 class：agent jar 在場時 pzopt/overrides/ 底下的 .class（遊戲根相對、正斜線）；agent jar 不在就當沒有。 */
    private List<String> pzoptOverrides() throws IOException {
        Path d = root.resolve(PZOPT_OVERRIDES);
        if (!Files.isRegularFile(root.resolve("pzopt/agent/pzopt-agent.jar"), LinkOption.NOFOLLOW_LINKS) || !Files.isDirectory(d, LinkOption.NOFOLLOW_LINKS)) return List.of();
        List<String> found = new ArrayList<>();
        try (Stream<Path> s = Files.walk(d)) {
            s.filter(f -> f.toString().endsWith(".class") && Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS))
                    .forEach(f -> found.add(root.relativize(f).toString().replace('\\', '/')));
        }
        found.sort(null);
        return found;
    }

    static final String PZOPT_OVERRIDES = "pzopt/overrides/";

    /** 蓋到這些模組要換的 class（X.class、X$*.class，大小寫不分）或落在 zombie/mdc/ 的外來 class，加上 PZ_Optimization 也換的這類 class。 */
    private List<String> conflicts(List<String> loose, List<String> targetIds) throws IOException {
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
        for (String f : pzoptOverrides()) {
            String lower = f.substring(PZOPT_OVERRIDES.length()).toLowerCase(Locale.ROOT);
            if (patched.contains(lower.substring(0, lower.length() - ".class".length()).split("\\$")[0])) r.add(f);
        }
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
            throw new Fail(RUNNING, L("無法列舉系統行程，無法確認遊戲已關閉：", "Cannot list processes, so cannot confirm the game is closed: ") + e.getMessage());
        }
        if (!hits.isEmpty()) {
            throw new Fail(RUNNING, L("Project Zomboid（或另一個修補管理器）還在執行，請先完全關閉：", "Project Zomboid (or another copy of this manager) is still running; close it completely first: ") + String.join(", ", hits));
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
            throw new Fail(RUNNING, L("另一個修補管理器正在處理這個遊戲。", "Another copy of this manager is working on this game."));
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
        return platform.writeFail(e, zh);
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
            info(L("  遊戲裡已有其他 MOD 替換的遊戲 class，改裝相容版（只含車輛、地圖標記與搬屍體的修補）。", "  Another mod already replaces game classes; installing the compatible version (vehicle, map marker and corpse-carrying fixes only)."));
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
        String cfg = n().configName();
        for (String o : options) {
            boolean initial = o.startsWith("-Xms") || o.startsWith("-XX:InitialHeapSize") || o.startsWith("-XX:MinHeapSize");
            if (initial && !(o.matches("-Xms" + HEAP_SIZE) && xmxMb(o) <= mb)) {
                return L(zhJoin(cfg, "的 ") + o + " 大於 " + mb + " MB 或認不得，改成這個上限遊戲會開不起來。",
                        cfg + " has " + o + ", which is larger than " + mb + " MB or not understood; the game would not start with that limit.");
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
                throw new Fail(CONFLICT, L(zhJoin(cfg, "找不到可以調整的記憶體上限（要剛好一條 -Xmx，格式像 -Xmx" + vanillaMb + "m），沒辦法用 --memory-mb。"),
                        cfg + " has no memory limit this installer can change (exactly one -Xmx, like -Xmx" + vanillaMb + "m), so --memory-mb cannot be used."));
            }
            String why = memoryBlocker(config.allOptions(), memoryMb); // 調低到初始堆積以下 JVM 會拒絕啟動
            if (why != null) throw new Fail(CONFLICT, why);
            return memoryMb == xmxMb(config.options.get(xi)) ? null : memoryMb;
        }
        if (!interactive || xi < 0) return null;
        int cur = xmxMb(config.options.get(xi)), rec = recommendedMb(ramGb);
        if (rec <= cur || memoryBlocker(config.allOptions(), rec) != null) return null; // 初始堆積比建議值大時調了也開不起來，不問
        head(L("遊戲記憶體上限", "Game memory limit"));
        info(L("  遊戲目前最多只用 " + cur + " MB 記憶體（" + zhJoin(cfg, "的 ") + config.options.get(xi) + "）。" + n().memoryLowReasonZh(),
                "  The game can use at most " + cur + " MB of memory now (" + config.options.get(xi) + " in " + cfg + "). " + n().memoryLowReasonEn()));
        info(L("  " + n().thisMachineZh() + "約有 " + ramGb + " GB 記憶體，建議調到 " + rec + " MB。這是遊戲本身的設定：移除修補時不會改回；Steam 更新或驗證遊戲檔案後會回到 " + vanillaMb + " MB，到時再執行一次安裝會再問。",
                "  This " + n().machineEn() + " has about " + ramGb + " GB RAM; " + rec + " MB is recommended. It is the game's own setting: removing the patches does not change it back; a Steam update or file verification resets it to " + vanillaMb + " MB, and installing again asks again."));
        String a = choice(L("要調高嗎？直接按 " + n().enterKey() + " 或輸入 Y＝調高，輸入 N＝不調", "Raise it? Press " + n().enterKey() + " or type Y to raise it, N to keep it"), List.of("Y", "N"), "Y");
        return a.equals("Y") ? rec : null;
    }

    // ------------------------------------------------------------------ install
    private void install(List<String> requested, boolean all) throws IOException {
        if (!all && requested.isEmpty()) throw new Fail(USAGE, L("沒有指定要安裝的模組（--modules id,... 或 --all）。", "No modules given (--modules id,... or --all)."));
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
                throw new Fail(JAR, L("遊戲版本不符：這個安裝包只適用 ", "Game version mismatch: this package only works with ")
                        + Json.str(manifest, "gameVersion", "?") + "\n  " + L("期望 jar SHA256：", "Expected jar SHA256: ") + want
                        + "\n  " + L("實際 jar SHA256：", "Actual jar SHA256:   ") + jarSha);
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
                throw new Fail(CONFLICT, L(DIR_REL + " 是符號連結，不會處理。", DIR_REL + " is a symbolic link; it will not be touched."));
            }
            byte[] curAgent = readOrNull(agentPath);
            String curAgentSha = curAgent == null ? null : sha256(curAgent);
            String cfg = n().configName();
            if (curAgentSha != null && !curAgentSha.equals(newAgentSha) && !curAgentSha.equals(stateAgentSha(state))) {
                throw new Fail(TAMPERED, L(AGENT_REL + " 的內容和安裝紀錄、這個安裝包都不同，不會覆蓋。請手動確認並刪除，之後馬上再執行一次安裝或「全部移除」（" + zhJoin(cfg, "還指著它時，刪掉後遊戲會開不起來）。"),
                        AGENT_REL + " matches neither the install record nor this package, so it will not be overwritten. Check it and delete it by hand, then run install or \"Remove everything\" again right away (while " + cfg + " still points to it, the game will not start once it is deleted)."));
            }

            Set<String> packages = jarPackages(jar);
            List<String> loose = looseClasses(packages);
            List<String> conflicts = conflicts(loose, target);

            head(L("安裝計畫", "Install plan"));
            info(L("  遊戲：", "  Game: ") + platform.gamePath());
            info(L("  安裝包版本：", "  Package version: ") + Json.str(manifest, "packageVersion", "?") + L("（遊戲 ", " (game ") + Json.str(manifest, "gameVersion", "?") + L("）", ")"));
            info(L("  安裝後的模組：", "  Modules after install: ") + labels(target));
            if (!replaced.isEmpty()) info(L("  取代變體：", "  Replacing: ") + labels(replaced));
            info(L("  啟動參數（" + zhJoin(zhJoin(cfg, "的 "), n().optionsName()) + " 第一條）：", "  Launch option (first entry of " + n().optionsName() + " in " + cfg + "): ") + agentArg(target));
            List<String> warnings = new ArrayList<>(loose);
            warnings.removeAll(conflicts);
            if (!warnings.isEmpty()) foreignWarning(warnings);
            otherAgentsNote(otherAgents(config.allOptions()));
            if (chad != null) warn(chadText(chad, false));
            if (!conflicts.isEmpty()) {
                head(L("偵測到衝突，已中止（沒有任何檔案被更動）", "Conflict found; stopped (no files were changed)"));
                for (String c : conflicts) bad(c.startsWith(PZOPT_OVERRIDES)
                        ? L("PZ_Optimization 也換本包要修補的 class，而且它先換，本包換不上：", "PZ_Optimization also replaces a class this package patches, and it does so first, so the patch cannot be applied: ") + c
                        : L("外來的 class 檔會蓋掉本包要修補的 class：", "A class file from elsewhere would replace a class this package patches: ") + c);
                String why = L(n().rootLabelZh() + " 裡有不是本安裝器裝的 class 檔（直接放在 " + n().rootLabelZh() + "，或在 PZ_Optimization 的 pzopt/overrides 裡），通常來自另一個替換遊戲 class 的 MOD。不要只刪除上面列出的檔案：那個 MOD 的其他檔案還需要它們。",
                        n().rootLabelStartEn() + " has class files this installer did not install (directly in " + n().rootLabelInEn() + ", or in PZ_Optimization's pzopt/overrides), usually from another mod that replaces game classes. Do not delete just the files listed above: that mod's other files still need them. ");
                if (compatFits(installed, req, loose)) {
                    throw new Fail(CONFLICT, why + L("要和它一起用，請改裝相容版（只含車輛、地圖標記與搬屍體的修補）：在安裝選單選相容版，或用 --modules " + COMPAT + "。要完整版，請先用那個 MOD 自己的方式把它完整移除。",
                            "To use both, install the compatible version instead (vehicle, map marker and corpse-carrying fixes only): choose it in the install menu, or use --modules " + COMPAT + ". For the full version, remove that mod completely first."));
                }
                throw new Fail(CONFLICT, why + L("請先把那個 MOD 完整移除後再安裝，或保留它、不裝本包。", "Remove that mod completely, then install again; or keep it and do not install this package."));
            }
            Integer newMb = memoryChoice(config);
            if (newMb != null) info(L("  遊戲記憶體上限：", "  Game memory limit: ") + xmxMb(config.options.get(xmxIndex(config))) + " → " + newMb + " MB");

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
                good(L("目前狀態已經是目標狀態，不需要任何變更。", "Already up to date; nothing to change."));
                return;
            }
            if (!confirm(L("確定要安裝嗎？輸入 Y 按 " + n().enterKey() + " 開始（輸入 N 取消）", "Install now? Type Y and press " + n().enterKey() + " to start (N to cancel)"))) {
                info(L("已取消。", "Cancelled."));
                return;
            }
            writeProbe();
            try {
                clearLeftovers();
                Files.createDirectories(root.resolve(DIR_REL));
                if (!agentSame) publish(agentPath, Files.readAllBytes(pkgAgent), "jar");
                if (!stateSame) publish(root.resolve(STATE_REL), newState, "state");
                if (newConfig != null) publish(platform.configPath(), newConfig, "config");
            } catch (IOException e) {
                throw new Fail(WRITE, L("寫入中斷（" + e.getMessage() + "）。已完成的步驟不會讓遊戲開不起來；請再執行一次安裝或移除。",
                        "Writing was interrupted (" + e.getMessage() + "). The steps already done do not stop the game from starting; run install or remove again."));
            }
            good(L("完成：已安裝 " + target.size() + " 個模組。照平常從 Steam 開遊戲即可。",
                    "Done: " + target.size() + " module(s) installed. Start the game from Steam as usual."));
        } finally {
            unlock(lock);
        }
    }

    private boolean compatFits(List<String> installed, List<String> requested, List<String> loose) throws IOException {
        if (manifestModule(COMPAT) == null) return false;
        if (requested.stream().noneMatch(r -> r.startsWith("client-fixes-") && !r.equals(COMPAT))) return false;
        List<String> swapped = new ArrayList<>();
        for (String r : requested) swapped.add(r.startsWith("client-fixes-") ? COMPAT : r);
        List<String> ids = resolveInstall(installed, swapped, new ArrayList<>());
        return conflicts(loose, ids).isEmpty();
    }

    private void foreignWarning(List<String> paths) {
        warn(L(n().rootLabelZh() + " 裡有 " + paths.size() + " 個不是本包的 class 檔（例如 " + paths.get(0) + "）。42.22 起遊戲 jar 有簽章，這類檔案本身就會讓遊戲丟 SecurityException，和本包無關。",
                n().rootLabelStartEn() + " has " + paths.size() + " class file(s) that are not from this package (for example " + paths.get(0) + "). Since 42.22 the game jar is signed and such files make the game throw a SecurityException on their own, with or without this package."));
    }

    private void otherAgentsNote(List<String> agents) {
        if (agents.isEmpty()) return;
        String cfg = n().configName();
        warn(L(zhJoin(cfg, "還有其他 Java agent（照樣保留；不支援和它們修改同一個 class）："), cfg + " also has other Java agents (kept as they are; changing the same class as them is not supported): ") + String.join("  ", agents));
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
                if (!installed.contains(r)) throw new Fail(USAGE, L("沒有安裝這個模組：", "This module is not installed: ") + r);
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
            for (String r : requested) if (kept.contains(r)) info(L("  " + label(r) + " 仍被其他模組需要，保留。", "  " + label(r) + " is still needed by another module; kept."));
            if (config.problem != null) {
                String cfg = n().configName();
                throw new Fail(CONFLICT, L(zhJoin(cfg, "的格式和遊戲原本的不同（" + config.problem + "），無法改啟動參數。"), cfg + " does not look like the game's own file (" + config.problem + "), so the launch option cannot be changed. ") + restoreHint());
            }
            boolean active = config.options.stream().anyMatch(PatchInstaller::isOurArg);
            // Steam 換回原版設定檔時（沒有自家參數）維持沒啟用，不替玩家加回去
            byte[] newConfig = active ? config.edit(PatchInstaller::isOurArg, agentArg(kept)) : null;
            byte[] newState = stateBytes(Json.str(state, "jarSha256"), Json.str(state, "packageVersion", ""), stateAgentSha(state), entries);
            head(L("移除計畫", "Removal plan"));
            info(L("  移除：", "  Removing: ") + labels(requested.stream().filter(r -> !kept.contains(r)).toList()));
            info(L("  保留：", "  Keeping: ") + labels(kept));
            if (!confirm(L("確定要移除嗎？輸入 Y 按 " + n().enterKey() + " 開始（輸入 N 取消）", "Remove now? Type Y and press " + n().enterKey() + " to start (N to cancel)"))) {
                info(L("已取消。", "Cancelled."));
                return;
            }
            writeProbe();
            try {
                clearLeftovers();
                if (newConfig != null) publish(platform.configPath(), newConfig, "config");
                publish(root.resolve(STATE_REL), newState, "state");
            } catch (IOException e) {
                throw new Fail(WRITE, L("寫入中斷（" + e.getMessage() + "）。請再執行一次移除。", "Writing was interrupted (" + e.getMessage() + "). Run remove again."));
            }
            good(L("完成：已移除，剩下 " + labels(kept) + "。", "Done: removed; remaining: " + labels(kept) + "."));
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
                throw new Fail(TAMPERED, L(AGENT_REL + " 的內容和安裝紀錄、這個安裝包都不同，不會自動刪除。請手動確認並刪除，之後再執行一次「全部移除」拿掉 " + zhJoin(cfg, "的啟動參數。"),
                        AGENT_REL + " matches neither the install record nor this package, so it will not be deleted automatically. Check it and delete it by hand, then run \"Remove everything\" again to take the launch option out of " + cfg + "."));
            }
        }
        byte[] newConfig = null;
        if (config.problem == null) {
            newConfig = config.edit(PatchInstaller::isOurArg, null);
        } else if (config.mayMention(AGENT_NAME)) {
            throw new Fail(CONFLICT, L(zhJoin(cfg, "的格式和遊戲原本的不同（" + config.problem + "），裡面可能還有本包的啟動參數，沒辦法安全地拿掉。"),
                    cfg + " does not look like the game's own file (" + config.problem + ") and may still have this package's launch option, which cannot be removed safely. ") + restoreHint());
        }
        Path dir = root.resolve(DIR_REL);
        boolean any = newConfig != null || state != null || cur != null || Files.exists(dir, LinkOption.NOFOLLOW_LINKS);
        if (!any) {
            good(L("沒有安裝任何修補，不需要移除。", "Nothing is installed; nothing to remove."));
            return;
        }
        head(L("全部移除", "Remove everything"));
        info(L("  拿掉 " + zhJoin(cfg, "裡本包的啟動參數，刪除 ") + n().patchDirLabelZh() + "。", "  Removes this package's launch option from " + cfg + " and deletes " + n().patchDirLabelEn() + "."));
        if (!confirm(L("確定要全部移除嗎？輸入 Y 按 " + n().enterKey() + " 開始（輸入 N 取消）", "Remove everything now? Type Y and press " + n().enterKey() + " to start (N to cancel)"))) {
            info(L("已取消。", "Cancelled."));
            return;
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
                    else warn(L(DIR_REL + " 裡還有不是本包的檔案，資料夾保留：", DIR_REL + " still has files that are not from this package; the folder is kept: ") + dir);
                }
            }
        } catch (IOException e) {
            throw new Fail(WRITE, L("寫入中斷（" + e.getMessage() + "）。請再執行一次移除。", "Writing was interrupted (" + e.getMessage() + "). Run remove again."));
        }
        good(L("完成：已全部移除，遊戲會照原版啟動。", "Done: everything was removed; the game starts unpatched."));
        int xi = config.problem == null ? xmxIndex(config) : -1;
        int vanillaMb = platform.vanillaMemoryMb();
        if (xi >= 0 && xmxMb(config.options.get(xi)) != vanillaMb) {
            info(L("  遊戲記憶體上限維持 " + xmxMb(config.options.get(xi)) + " MB：這是遊戲本身的設定，移除修補不會改它。要回到原本的 " + vanillaMb + " MB，用 Steam 驗證遊戲檔案的完整性。",
                    "  The game memory limit stays at " + xmxMb(config.options.get(xi)) + " MB: it is the game's own setting, and removing the patches does not change it. To go back to " + vanillaMb + " MB, verify the game files with Steam."));
        }
    }

    // ------------------------------------------------------------------ status
    private void status() throws IOException {
        head(L("Minidoracat client patch 狀態", "Minidoracat client patch status"));
        info(L("  遊戲：", "  Game: ") + platform.gamePath());
        LaunchConfig config = readConfig();
        String cfg = n().configName();
        if (config.problem != null) warn(L(zhJoin(cfg, "格式和遊戲原本的不同："), cfg + " does not look like the game's own file: ") + config.problem);
        Path jar = root.resolve("projectzomboid.jar");
        String jarSha = sha256(jar);
        info(L("  遊戲 jar SHA256：", "  Game jar SHA256: ") + jarSha);
        int xi = config.problem == null ? xmxIndex(config) : -1;
        info(L("  遊戲記憶體上限：", "  Game memory limit: ") + (xi >= 0 ? xmxMb(config.options.get(xi)) + " MB" : L("無法判斷", "unknown")));
        Map<String, Object> state = readState();
        List<String> ids = moduleIds(state);
        List<String> ours = config.problem == null ? config.options.stream().filter(PatchInstaller::isOurArg).toList() : List.of();
        List<String> oursElsewhere = config.elsewhere.stream().filter(PatchInstaller::isOurArg).toList();
        if (!oursElsewhere.isEmpty()) warn(L(zhJoin(cfg, "的其他區段也有本包的啟動參數，這個安裝器不會動那裡；請手動刪掉："), cfg + " has this package's launch option in another section, which this installer does not edit; delete it by hand: ") + String.join(" ", oursElsewhere));
        if (ids.isEmpty()) {
            info(L("  安裝狀態：未安裝任何模組", "  Install status: no modules installed"));
            if (!ours.isEmpty()) warn(L(zhJoin(cfg, "有本包的啟動參數，但沒有安裝紀錄：遊戲可能開不起來，請執行「全部移除」。"), cfg + " has this package's launch option but there is no install record: the game may not start; run \"Remove everything\". ") + String.join(" ", ours));
        } else {
            info(L("  安裝包版本：", "  Package version: ") + Json.str(state, "packageVersion", "?"));
            Path agent = root.resolve(AGENT_REL);
            boolean fileOk = Files.isRegularFile(agent, LinkOption.NOFOLLOW_LINKS) && sha256(agent).equals(stateAgentSha(state));
            boolean jarOk = jarSha.equals(Json.str(state, "jarSha256", ""));
            String expected = agentArg(ids);
            boolean argOk = ours.size() == 1 && ours.get(0).equals(expected);
            String mark = !fileOk ? L("異常（修補檔缺少或被改過）", "PROBLEM (patch file missing or modified)")
                    : config.problem != null ? L("無法判斷是否啟用（" + zhJoin(cfg, "讀不懂）"), "cannot tell whether active (" + cfg + " not readable)")
                    : jarOk && argOk ? L("正常", "OK") : L("沒有啟用", "not active");
            for (String id : ids) info("    [" + L("已安裝", "Installed") + "] " + label(id) + " (" + id + ") — " + mark);
            if (!fileOk) warn(L(AGENT_REL + " 缺少或和安裝紀錄不符。" + zhJoin(cfg, "還指著它時遊戲會開不起來；請重新安裝，或全部移除。"), AGENT_REL + " is missing or does not match the install record. While " + cfg + " still points to it the game will not start; install again, or remove everything."));
            if (!jarOk) warn(L("遊戲已經更新（projectzomboid.jar 與安裝時不同）：修補會自己停用、遊戲照原版跑。請安裝對應新版的修補包。", "The game has been updated (projectzomboid.jar differs from install time): the patches switch themselves off and the game runs unpatched. Install the package for the new version."));
            if (ours.isEmpty() && config.problem == null) {
                warn(L("已安裝但沒有啟用：" + zhJoin(cfg, "裡沒有本包的啟動參數（通常是 Steam 更新或驗證遊戲檔案時換回了原版）。版本沒變的話，重新安裝一次就會補回去。"), "Installed but not active: " + cfg + " does not have this package's launch option (usually because a Steam update or file verification put the original back). If the game version did not change, installing again puts it back."));
            } else if (!argOk && config.problem == null) {
                warn(L("啟動參數和安裝紀錄不符，請重新安裝一次。目前：", "The launch option does not match the install record; install again. Now: ") + String.join(" ", ours));
            } else if (argOk && fileOk && jarOk) {
                info(L("  啟用狀態：已啟用（", "  Active: yes (") + expected + L("）", ")"));
            }
        }
        List<String> loose = looseClasses(jarPackages(jar));
        if (!loose.isEmpty()) foreignWarning(loose);
        otherAgentsNote(otherAgents(config.allOptions()));
        String chad = chadState(config);
        if (chad != null) warn(chadText(chad, false));
        if (manifest != null) {
            List<String> known = ids.stream().filter(id -> manifestModule(id) != null).toList();
            List<String> pzopt = conflicts(List.of(), known);
            if (!pzopt.isEmpty()) {
                boolean hasFullFix = known.stream().anyMatch(id -> id.startsWith("client-fixes-") && !id.equals(COMPAT));
                boolean compatOk = false;
                if (hasFullFix && manifestModule(COMPAT) != null) {
                    List<String> swapped = known.stream().map(id -> id.startsWith("client-fixes-") ? COMPAT : id).toList();
                    compatOk = conflicts(List.of(), swapped).isEmpty();
                }
                if (compatOk) {
                    warn(L("PZ_Optimization 也換已安裝的修補要換的 class（例如 " + pzopt.get(0) + "）：兩個一起用時本包會整包不啟用或部分換不上。請重新執行安裝器，改裝相容版（只含車輛、地圖標記與搬屍體的修補，可以和它一起用）。",
                            "PZ_Optimization also replaces classes the installed patches replace (for example " + pzopt.get(0) + "): with both, this package stays off or is only partly applied. Run the installer again and install the compatible version instead (vehicle, map marker and corpse-carrying fixes only; it works with PZ_Optimization)."));
                } else {
                    warn(L("PZ_Optimization 也換已安裝的修補要換的 class（例如 " + pzopt.get(0) + "）：兩個一起用時本包會整包不啟用或部分換不上。請先移除 PZ_Optimization，或移除衝突的本包模組。",
                            "PZ_Optimization also replaces classes the installed patches replace (for example " + pzopt.get(0) + "): with both, this package stays off or is only partly applied. Remove PZ_Optimization first, or remove the conflicting module(s) from this package."));
                }
            }
            info(L("  安裝包可提供：", "  This package offers: ") + Json.str(manifest, "packageVersion", "?") + L("（遊戲 ", " (game ") + Json.str(manifest, "gameVersion", "?") + L("）", ")"));
            for (Map<String, Object> m : manifestModules()) {
                String id = (String) m.get("id");
                info("    [" + (ids.contains(id) ? L("已安裝", "Installed") : L("可安裝", "Available")) + "] " + label(id) + " (" + id + ") " + Json.str(m, "version", ""));
            }
            if (!jarSha.equals(Json.str(manifest, "jarSha256"))) warn(L("目前遊戲版本與這個安裝包不符，無法安裝（請取得對應版本的安裝包）。", "The current game version does not match this package, so it cannot be installed (get the package for your game version)."));
        }
    }

    // ------------------------------------------------------------------ 互動選單
    private String choice(String prompt, List<String> valid, String dflt) {
        while (true) {
            String a = ask(prompt);
            if (a == null) return "0";
            if (a.isEmpty() && dflt != null) return dflt;
            for (String v : valid) if (v.equalsIgnoreCase(a)) return v;
            bad(L("請輸入：", "Please enter: ") + String.join(" / ", valid));
        }
    }

    private List<String> selectInstall() throws IOException {
        chadPreflight();
        List<String> variants = new ArrayList<>();
        boolean hasProfiler = false;
        for (Map<String, Object> m : manifestModules()) {
            String id = (String) m.get("id");
            if (id.startsWith("client-fixes-")) variants.add(id);
            if (id.equals("profiler")) hasProfiler = true;
        }
        head(L("要安裝什麼？", "What do you want to install?"));
        List<String> opts = new ArrayList<>(List.of("0"));
        if (!variants.isEmpty()) {
            info(L("  [1] 客戶端修復：隱形、自建房斷線、開車瞬移等（一般玩家選這個）", "  [1] Client fixes: invisible entities, player-built room disconnects, vehicle teleports and more (choose this)"));
            opts.add("1");
        }
        if (hasProfiler) {
            info(L("  [2] 開發者工具 DevProfiler（一般玩家不用裝）", "  [2] DevProfiler developer tool (not needed for players)"));
            opts.add("2");
        }
        if (hasProfiler && !variants.isEmpty()) {
            info(L("  [3] 兩個都裝（開發者用）", "  [3] Both (developers)"));
            opts.add("3");
        }
        info(L("  [0] 返回", "  [0] Back"));
        String c = choice(L("請輸入數字後按 " + n().enterKey(), "Type a number and press " + n().enterKey()), opts, null);
        List<String> picked = new ArrayList<>();
        if (c.equals("0")) return picked;
        if (c.equals("2") || c.equals("3")) picked.add("profiler");
        if (c.equals("1") || c.equals("3")) {
            head(L("要用哪個版本？", "Which version?"));
            List<String> vopts = new ArrayList<>();
            String recommend = null, compatPick = null;
            for (int k = 0; k < variants.size(); k++) {
                String v = variants.get(k), num = String.valueOf(k + 1);
                String text = switch (v) {
                    case "client-fixes-standard" -> L("標準版（電腦記憶體 32GB 以上）", "Standard (32 GB RAM or more)");
                    case "client-fixes-lowmem" -> L("省記憶體版（電腦記憶體 32GB 以下）", "Low-memory (less than 32 GB RAM)");
                    case COMPAT -> L("相容版：只含車輛、地圖標記與搬屍體的修補（遊戲裡已有其他 MOD 替換的遊戲 class 時選這個）", "Compatible: vehicle, map marker and corpse-carrying fixes only (choose this if another mod already replaces game classes)");
                    default -> label(v);
                };
                info("  [" + num + "] " + text);
                vopts.add(num);
                if (v.equals(COMPAT)) compatPick = num;
                if ((ramGb >= 32 && v.equals("client-fixes-standard")) || (ramGb > 0 && ramGb < 32 && v.equals("client-fixes-lowmem"))) recommend = num;
            }
            List<String> blocked = List.of();
            if (compatPick != null) {
                String full = recommend != null ? variants.get(Integer.parseInt(recommend) - 1) : "client-fixes-lowmem";
                List<String> req = new ArrayList<>(picked);
                req.add(full);
                blocked = compatAdvice(req);
            }
            if (!blocked.isEmpty()) {
                recommend = compatPick;
                info(L("  遊戲裡已有其他 MOD 替換的遊戲 class（" + blocked.size() + " 個，例如 " + blocked.get(0) + "），完整版裝不上；建議選 [" + recommend + "] 相容版，直接按 " + n().enterKey() + " 就會選它。",
                        "  Another mod already replaces " + blocked.size() + " game class file(s) the full version needs (for example " + blocked.get(0) + "); option [" + recommend + "], the compatible version, is recommended - just press " + n().enterKey() + "."));
            } else if (recommend != null) {
                info(L("  你的電腦記憶體約 " + ramGb + " GB，建議選 [" + recommend + "]，直接按 " + n().enterKey() + " 就會選它。", "  Your " + n().machineEn() + " has about " + ramGb + " GB RAM; option [" + recommend + "] is recommended - just press " + n().enterKey() + "."));
            } else {
                info(L("  不知道記憶體多大就選省記憶體版。", "  If unsure about your RAM, choose low-memory."));
            }
            String vc = choice(L("請輸入數字後按 " + n().enterKey(), "Type a number and press " + n().enterKey()), vopts, recommend);
            if (vc.equals("0")) return new ArrayList<>();
            picked.add(variants.get(Integer.parseInt(vc) - 1));
        }
        return picked;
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
        head(L("要移除哪些修補？", "Which patches do you want to remove?"));
        for (int k = 0; k < installed.size(); k++) info("  [" + (k + 1) + "] " + label(installed.get(k)));
        info(L("  [A] 全部移除", "  [A] Remove everything"));
        info(L("  [0] 返回", "  [0] Back"));
        while (true) {
            String a = ask(L("請輸入 A 或編號後按 " + n().enterKey(), "Type A or a number and press " + n().enterKey()));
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
            bad(L("輸入格式不對，請重新輸入。", "Invalid input, please try again."));
        }
    }

    private void menu() throws IOException {
        while (true) {
            head(L("Minidoracat Project Zomboid 客戶端修補管理（" + n().title() + "）", "Minidoracat Project Zomboid client patch manager (" + n().title() + ")"));
            info(L("  遊戲：", "  Game: ") + platform.gamePath());
            info(L("  [1] 安裝或更新修補", "  [1] Install or update patches"));
            info(L("  [2] 移除部分修補", "  [2] Remove some patches"));
            info(L("  [3] 全部移除", "  [3] Remove everything"));
            info(L("  [4] 查看目前安裝狀態", "  [4] Show installation status"));
            String memLabel = memoryLabel();
            info(L("  [5] 調整遊戲記憶體上限（" + memLabel + "）", "  [5] Change the game memory limit (" + memLabel + ")"));
            info(L("  [L] English", "  [L] 中文"));
            info(L("  [0] 離開", "  [0] Exit"));
            String c = choice(L("請輸入數字後按 " + n().enterKey(), "Type a number and press " + n().enterKey()), List.of("0", "1", "2", "3", "4", "5", "L"), null);
            if (c.equals("L")) {
                zh = !zh;
                continue;
            }
            if (c.equals("0")) return;
            try {
                switch (c) {
                    case "1" -> {
                        if (manifest == null) {
                            bad(L("找不到 manifest.json：安裝必須從解壓後的安裝包資料夾執行。", "manifest.json not found: run this from the extracted package folder to install."));
                        } else {
                            List<String> picked = selectInstall();
                            if (!picked.isEmpty()) install(picked, false);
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
                info(L("（代碼 " + f.code + "）", "(code " + f.code + ")"));
            }
            info("");
            if (ask(L("按 " + n().enterKey() + " 回到主選單", "Press " + n().enterKey() + " to return to the main menu")) == null) return;
        }
    }

    // ------------------------------------------------------------------ 主選單 [5]：調整遊戲記憶體上限
    /** 主選單那行括號裡的字；讀不到或認不得只說無法判斷（主選單不因此失敗）。 */
    private String memoryLabel() {
        int cur = -1;
        try {
            LaunchConfig p = readConfig();
            int xi = p.problem == null ? xmxIndex(p) : -1;
            if (xi >= 0) cur = xmxMb(p.options.get(xi));
        } catch (Fail | IOException e) {
            // 照樣顯示主選單
        }
        if (cur < 0) return L("目前：無法判斷", "now: unknown");
        int rec = recommendedMb(ramGb);
        return rec > 0 ? L("目前 " + cur + " MB，建議 " + rec + " MB", "now " + cur + " MB, recommended " + rec + " MB")
                : L("目前 " + cur + " MB", "now " + cur + " MB");
    }

    /** 只改 -Xmx：沒裝修補也能改；不走 configGate（那些是 agent 的前提）；單檔原子替換，不碰安裝紀錄。 */
    private void memory() throws IOException {
        FileLock lock = lock();
        try {
            assertNotRunning();
            LaunchConfig config = readConfig();
            String cfg = n().configName();
            if (config.problem != null) {
                throw new Fail(CONFLICT, L(zhJoin(cfg, "的格式和遊戲原本的不同（" + config.problem + "），不知道怎麼安全地修改。"),
                        cfg + " does not look like the game's own file (" + config.problem + "), so it cannot be changed safely. ") + restoreHint());
            }
            int xi = xmxIndex(config);
            int vanillaMb = platform.vanillaMemoryMb();
            if (xi < 0) {
                String detail = platform.noXmxDetail(config, zh);
                if (detail != null) throw new Fail(CONFLICT, detail);
                throw new Fail(CONFLICT, L(zhJoin(cfg, "找不到可以調整的記憶體上限（要剛好一條 -Xmx，格式像 -Xmx" + vanillaMb + "m）。要回到原版的 " + vanillaMb + " MB，用 Steam 驗證遊戲檔案的完整性。"),
                        cfg + " has no memory limit this installer can change (exactly one -Xmx, like -Xmx" + vanillaMb + "m). To go back to the game's " + vanillaMb + " MB, verify the game files with Steam."));
            }
            int cur = xmxMb(config.options.get(xi)), rec = recommendedMb(ramGb);
            head(L("調整遊戲記憶體上限", "Change the game memory limit"));
            for (String w : platform.memoryWarnings(config, zh)) warn(w);
            info(L("  目前最多用 " + cur + " MB（" + zhJoin(cfg, "的 ") + config.options.get(xi) + "）。", "  The game can use at most " + cur + " MB now (" + config.options.get(xi) + " in " + cfg + ")."));
            if (rec > 0) info(L("  " + n().thisMachineZh() + "約有 " + ramGb + " GB 記憶體，建議 " + rec + " MB。", "  This " + n().machineEn() + " has about " + ramGb + " GB RAM; " + rec + " MB is recommended."));
            else if (ramGb > 0) info(L("  " + n().thisMachineZh() + "約有 " + ramGb + " GB 記憶體，沒有建議調高的值。", "  This " + n().machineEn() + " has about " + ramGb + " GB RAM; raising the limit is not recommended."));
            info(L("  這是遊戲本身的設定：移除修補不會改回；Steam 更新或驗證遊戲檔案後會回到 " + vanillaMb + " MB。",
                    "  It is the game's own setting: removing the patches does not change it back; a Steam update or file verification resets it to " + vanillaMb + " MB."));
            List<String> opts = new ArrayList<>(List.of("0"));
            if (rec > 0) {
                info(L("  [1] 改成建議值 " + rec + " MB", "  [1] Use the recommended " + rec + " MB"));
                opts.add("1");
            }
            info(L("  [2] 自訂", "  [2] Enter a custom value"));
            info(L("  [3] 恢復預設 " + vanillaMb + " MB", "  [3] Restore the default " + vanillaMb + " MB"));
            info(L("  [0] 返回", "  [0] Back"));
            opts.add("2");
            opts.add("3");
            String c = choice(L("請輸入數字後按 " + n().enterKey(), "Type a number and press " + n().enterKey()), opts, null);
            if (c.equals("0")) return;
            int mb = c.equals("1") ? rec : vanillaMb;
            if (c.equals("2")) {
                info(L("  輸入 MB 數：" + vanillaMb + " 以上的整數，例如 8192（8 GB）。直接按 " + n().enterKey() + " 取消。",
                        "  Enter a whole number of MB, at least " + vanillaMb + ", for example 8192 (8 GB). Press " + n().enterKey() + " alone to cancel."));
                while (true) {
                    String a = ask("MB");
                    if (a == null || a.isEmpty()) {
                        info(L("已取消。", "Cancelled."));
                        return;
                    }
                    int num = a.matches("\\d{1,7}") ? Integer.parseInt(a) : -1;
                    String why = num < vanillaMb ? L("請輸入 " + vanillaMb + " 以上的整數（單位是 MB，不要加 g 或 m）。", "Enter a whole number of MB, at least " + vanillaMb + " (no g or m).")
                            : ramGb > 0 && num > ramGb * 1024 ? L(n().thisMachineZh() + "只有約 " + ramGb + " GB 記憶體（" + ramGb * 1024 + " MB），上限不能比它大。", "This " + n().machineEn() + " has only about " + ramGb + " GB of RAM (" + ramGb * 1024 + " MB); the limit cannot be larger than that.")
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
                good(L("目前已經是 " + cur + " MB，不需要變更。", "It is already " + cur + " MB; nothing to change."));
                return;
            }
            info(L("  遊戲記憶體上限：", "  Game memory limit: ") + cur + " → " + mb + " MB");
            // shortcut: 「過半」是經驗值（建議值表最高是 RAM 的 37.5%），沒實測；有玩家回報再調
            if (c.equals("2") && ramGb > 0 && mb > ramGb * 512) {
                warn(L(mb + " MB 超過" + n().thisMachineZh() + "記憶體（約 " + ramGb + " GB）的一半。遊戲的貼圖和其他程式也要用記憶體，設太高" + n().wholeMachineZh() + "會變慢。",
                        mb + " MB is more than half of this " + n().machineEn() + "'s RAM (about " + ramGb + " GB). The game's textures and other programs need memory too; setting it too high slows the whole " + n().machineEn() + " down."));
            }
            if (!confirm(L("確定要修改嗎？輸入 Y 按 " + n().enterKey() + " 開始（輸入 N 取消）", "Change it now? Type Y and press " + n().enterKey() + " to start (N to cancel)"))) {
                info(L("已取消。", "Cancelled."));
                return;
            }
            byte[] newConfig = config.replace(xi, "-Xmx" + mb + "m");
            writeProbe();
            try {
                clearLeftovers();
                publish(platform.configPath(), newConfig, "config");
            } catch (IOException e) {
                throw new Fail(WRITE, L("寫不進 " + cfg + "，沒有變更任何檔案：", "Could not write " + cfg + "; nothing was changed: ") + e.getMessage());
            }
            good(L("完成：遊戲記憶體上限已改成 " + mb + " MB，下次啟動遊戲生效。", "Done: the game memory limit is now " + mb + " MB. It takes effect the next time the game starts."));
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
