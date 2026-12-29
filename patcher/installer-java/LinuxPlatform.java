import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/**
 * Linux 原生 Steam 客戶端實作（…/ProjectZomboid/projectzomboid）。
 */
final class LinuxPlatform implements Platform {
    /** 遊戲原版 ProjectZomboid64.json 的 -Xmx3072m（patcher/tests-installer-java/ProjectZomboid64.json.42.22.2-linux）；--memory-mb 不得低於它。 */
    static final int VANILLA_MEMORY_MB = 3072;

    private static final Nouns NOUNS = new Nouns("ProjectZomboid64.json", "vmArgs", "Enter", PatchInstaller.DIR_REL);

    private final Path root, jsonPath;
    final Path realRoot;
    private final Optional<String> me = ProcessHandle.current().info().user();

    LinuxPlatform(Path root) {
        this.root = root;
        this.jsonPath = root.resolve("ProjectZomboid64.json");
        Path real;
        try {
            real = root.toRealPath(); // /proc/<pid>/exe 是實體路徑；Steam 根常是符號連結（~/.steam/steam）
        } catch (IOException e) {
            real = root;
        }
        this.realRoot = real;
    }

    /** 接受 projectzomboid 資料夾本身，或上一層 ProjectZomboid 資料夾；先判原生版，只看到 .exe 時明確拒絕 Proton。 */
    static LinuxPlatform resolve(String arg, Msg msg) {
        Path p = Path.of(arg).toAbsolutePath().normalize();
        if (isNativeRoot(p)) return new LinuxPlatform(p);
        Path sub = p.resolve("projectzomboid");
        if (isNativeRoot(sub)) return new LinuxPlatform(sub);
        if (Files.isRegularFile(p.resolve("ProjectZomboid64.exe")) || Files.isRegularFile(sub.resolve("ProjectZomboid64.exe"))) {
            throw new PatchInstaller.Fail(PatchInstaller.GAMEDIR, msg.t("nix.linux.proton", "dir", p));
        }
        throw new PatchInstaller.Fail(PatchInstaller.GAMEDIR, msg.t("nix.linux.not-native", "path", p));
    }

    private static boolean isNativeRoot(Path d) {
        return Files.isRegularFile(d.resolve("projectzomboid.jar"))
                && Files.isRegularFile(d.resolve("ProjectZomboid64.json"))
                && Files.isRegularFile(d.resolve("ProjectZomboid64"));
    }

    @Override
    public Path gamePath() {
        return root;
    }

    @Override
    public Path gameRoot() {
        return root;
    }

    @Override
    public Path configPath() {
        return jsonPath;
    }

    @Override
    public List<Path> writeProbeDirs() {
        return List.of(root);
    }

    @Override
    public LaunchConfig parseConfig(byte[] bytes) {
        return LauncherJson.parse(bytes);
    }

    @Override
    public void checkInstallGate(LaunchConfig config, Msg msg, String restoreHint) throws IOException {
        LauncherJson j = (LauncherJson) config;
        if (Files.isSymbolicLink(root.resolve("projectzomboid.jar"))) {
            throw new PatchInstaller.Fail(PatchInstaller.CONFLICT, msg.t("nix.linux.jar-symlink", "hint", restoreHint));
        }
        if (j.classpath == null) {
            throw new PatchInstaller.Fail(PatchInstaller.CONFLICT, msg.t("nix.linux.no-classpath", "hint", restoreHint));
        }
        int jarAt = -1;
        for (int k = 0; k < j.classpath.size(); k++) {
            if ("projectzomboid.jar".equals(j.classpath.get(k))) {
                jarAt = k;
                break;
            }
        }
        boolean badBefore = false;
        for (int k = 0; k < jarAt; k++) {
            String entry = j.classpath.get(k);
            // PZ_Optimization 的 AOT jar 不看內容，照舊擋
            if (!".".equals(entry) && (PZOPT_CLASSPATH.matcher(entry).find() || UNSURE_CLASSPATH.matcher(entry).find()
                    || !PatchInstaller.harmlessJar(root, entry))) {
                badBefore = true;
                break;
            }
        }
        if (jarAt < 0 || badBefore) {
            if (hasPzoptClasspath(j)) {
                throw new PatchInstaller.Fail(PatchInstaller.CONFLICT, msg.t("nix.linux.pzopt-aot"));
            }
            throw new PatchInstaller.Fail(PatchInstaller.CONFLICT,
                    msg.t("nix.linux.classpath", "now", compactJsonArray(j.classpath), "hint", restoreHint));
        }
    }

    /** PZ_Optimization 放在 classpath 上的是 pzopt/aot/pzopt.jar；PZOptimEngine.jar 是另一個 MOD（PZO）的。 */
    private static final Pattern PZOPT_CLASSPATH = Pattern.compile("(?i)(^|[\\\\/])pzopt[\\\\/.]");

    /**
     * 不看內容就擋：agent 把 classpath 上第一個叫 projectzomboid.jar 的檔案當遊戲 jar，不管它在哪個資料夾；
     * 冒號是 classpath 的分隔字元，JVM 會把這一項拆成兩個檔案。
     */
    private static final Pattern UNSURE_CLASSPATH = Pattern.compile("(?i)(^|/)projectzomboid\\.jar$|:");

    private static boolean hasPzoptClasspath(LauncherJson j) {
        return j.classpath != null && j.classpath.stream().anyMatch(c -> PZOPT_CLASSPATH.matcher(c).find());
    }

    private static String compactJsonArray(List<String> items) {
        StringBuilder b = new StringBuilder("[");
        for (int k = 0; k < items.size(); k++) {
            if (k > 0) b.append(',');
            Json.quote(b, items.get(k));
        }
        return b.append(']').toString();
    }

    @Override
    public boolean isGameProcess(long pid, ProcessHandle.Info i) {
        // 遊戲以目前使用者執行（安裝器拒絕 root）；別的使用者的行程不管
        if (otherUser(i.user(), me)) return false;
        return isGameProcess(i.command().orElse(""), i.commandLine().orElse(""), root, realRoot,
                () -> otherInstall(Path.of("/proc/" + pid + "/cwd"), root.resolve("projectzomboid.jar")));
    }

    /** 兩邊都查得到而且不同才算別人的；查不到照自己的處理。 */
    static boolean otherUser(Optional<String> owner, Optional<String> me) {
        return owner.isPresent() && me.isPresent() && !owner.equals(me);
    }

    /**
     * 遊戲（或用遊戲 JRE 跑的另一個管理器）：執行檔在這份遊戲底下一律算；檔名是 ProjectZomboid64 或命令列帶遊戲主類別、
     * 執行檔在別處的，是另一份安裝才不算（otherInstall 只在這時才問）。
     */
    static boolean isGameProcess(String exe, String cmdline, Path root, Path realRoot, BooleanSupplier otherInstall) {
        String e = exe.replace('\\', '/');
        if (under(e, root) || under(e, realRoot)) return true;
        boolean looksLikePz = e.equals("ProjectZomboid64") || e.endsWith("/ProjectZomboid64")
                || cmdline.contains("zombie.gameStates.MainScreenState") || cmdline.contains("zombie.network.GameServer");
        return looksLikePz && !otherInstall.getAsBoolean();
    }

    private static boolean under(String exe, Path dir) {
        String d = dir.toString().replace('\\', '/');
        return exe.startsWith(d.endsWith("/") ? d : d + "/");
    }

    /**
     * cwd 傳 /proc/&lt;pid&gt;/cwd：核心直接走到行程實際的資料夾（別的 mount namespace 也是），比的是檔案本身、不是路徑字串。
     * 那裡有客戶端版面或專用伺服器版面（java/）的 projectzomboid.jar、而且都不是這份遊戲的那一顆，才是另一份安裝；
     * 沒有 jar、讀不到、同一顆（含 hardlink）都不是。
     */
    static boolean otherInstall(Path cwd, Path ourJar) {
        if (!Files.isRegularFile(ourJar)) return false;
        boolean found = false;
        try {
            for (String rel : List.of("projectzomboid.jar", "java/projectzomboid.jar")) {
                Path jar = cwd.resolve(rel);
                if (!Files.isRegularFile(jar)) continue;
                if (Files.isSameFile(jar, ourJar)) return false;
                found = true;
            }
        } catch (IOException e) {
            return false;
        }
        return found;
    }

    @Override
    public PatchInstaller.Fail writeFail(IOException e, Msg msg) {
        return new PatchInstaller.Fail(PatchInstaller.WRITE, msg.t("nix.linux.write-failed", "error", e));
    }

    @Override
    public int vanillaMemoryMb() {
        return VANILLA_MEMORY_MB;
    }

    @Override
    public Nouns nouns() {
        return NOUNS;
    }

    @Override
    public String noXmxDetail(LaunchConfig config, Msg msg) {
        for (String o : config.elsewhere) {
            if (o.startsWith("-Xmx") || o.startsWith("-XX:MaxHeapSize")) {
                return msg.t("nix.linux.other-xmx", "option", o, "vanilla", VANILLA_MEMORY_MB);
            }
        }
        return null;
    }

    @Override
    public List<String> memoryWarnings(LaunchConfig config, Msg msg) {
        LauncherJson j = (LauncherJson) config;
        boolean pzoptArg = false;
        for (String o : config.allOptions()) {
            if (o.startsWith("-Dpzopt.")) {
                pzoptArg = true;
                break;
            }
        }
        boolean pzoptAgent = false;
        for (String a : PatchInstaller.otherAgents(config.allOptions())) {
            if (a.toLowerCase(Locale.ROOT).contains("pzopt-agent.jar")) {
                pzoptAgent = true;
                break;
            }
        }
        if (hasPzoptClasspath(j) || pzoptArg || pzoptAgent
                || Files.isRegularFile(root.resolve("pzopt/agent/pzopt-agent.jar"), LinkOption.NOFOLLOW_LINKS)) {
            return List.of(msg.t("nix.linux.pzopt-memory"));
        }
        return List.of();
    }
}
