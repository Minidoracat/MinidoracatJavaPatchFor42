import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.BooleanSupplier;

/**
 * Linux 原生 Steam 客戶端實作（…/ProjectZomboid/projectzomboid）。
 */
final class LinuxPlatform implements Platform {
    /** 遊戲原版 ProjectZomboid64.json 的 -Xmx3072m（patcher/tests-installer-java/ProjectZomboid64.json.42.22.2-linux）；--memory-mb 不得低於它。 */
    static final int VANILLA_MEMORY_MB = 3072;

    private static final Nouns NOUNS = new Nouns(
            "Linux",
            "ProjectZomboid64.json",
            "vmArgs",
            "Enter",
            "這台電腦",
            "整台電腦",
            "computer",
            "遊戲資料夾",
            "The game folder",
            "the game folder",
            PatchInstaller.DIR_REL,
            PatchInstaller.DIR_REL,
            "MOD 多的伺服器可能不夠用：不夠時遊戲會變卡，嚴重時閃退（console 出現 OutOfMemoryError）。",
            "On a server with many mods that may not be enough: the game gets laggy, and in bad cases closes (OutOfMemoryError in the console).");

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
    static LinuxPlatform resolve(String arg, boolean zh) {
        Path p = Path.of(arg).toAbsolutePath().normalize();
        if (isNativeRoot(p)) return new LinuxPlatform(p);
        Path sub = p.resolve("projectzomboid");
        if (isNativeRoot(sub)) return new LinuxPlatform(sub);
        if (Files.isRegularFile(p.resolve("ProjectZomboid64.exe")) || Files.isRegularFile(sub.resolve("ProjectZomboid64.exe"))) {
            throw new PatchInstaller.Fail(PatchInstaller.GAMEDIR, zh
                    ? "找到的是 Windows（Proton）版 Project Zomboid，不是 Linux 原生版（" + p + "）。請在 Steam → Project Zomboid → 內容 → 相容性 → 取消勾選「強制使用特定 Steam Play 相容性工具」（Proton），等 Steam 下載 Linux 原生版後再執行一次。"
                    : "Found the Windows (Proton) build of Project Zomboid instead of the native Linux build (" + p + "). In Steam, open Project Zomboid > Properties > Compatibility, uncheck \"Force the use of a specific Steam Play compatibility tool\" (Proton), wait for Steam to download the native Linux build, and run this again.");
        }
        throw new PatchInstaller.Fail(PatchInstaller.GAMEDIR, zh
                ? "不是 Linux 原生 Project Zomboid 的遊戲資料夾（找不到 projectzomboid.jar、ProjectZomboid64.json 或 ProjectZomboid64）：" + p
                : "Not a native Linux Project Zomboid game folder (projectzomboid.jar, ProjectZomboid64.json or ProjectZomboid64 is missing): " + p);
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
    public void checkInstallGate(LaunchConfig config, boolean zh, String restoreHint) throws IOException {
        LauncherJson j = (LauncherJson) config;
        if (Files.isSymbolicLink(root.resolve("projectzomboid.jar"))) {
            throw new PatchInstaller.Fail(PatchInstaller.CONFLICT, (zh
                    ? "projectzomboid.jar 是符號連結：修補在遊戲裡只認真正的檔案，裝了也不會啟用。"
                    : "projectzomboid.jar is a symbolic link: in the game the patches only accept the real file, so they would not switch on. ")
                    + restoreHint);
        }
        if (j.classpath == null) {
            throw new PatchInstaller.Fail(PatchInstaller.CONFLICT, (zh
                    ? "ProjectZomboid64.json 的格式和原本的不同（找不到 classpath 字串陣列），不知道怎麼安全地確認遊戲版本。"
                    : "ProjectZomboid64.json does not look like the game's own file (no classpath string array), so the game version cannot be checked safely. ")
                    + restoreHint);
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
            if (!".".equals(j.classpath.get(k))) {
                badBefore = true;
                break;
            }
        }
        if (jarAt < 0 || badBefore) {
            if (hasPzoptClasspath(j)) {
                throw new PatchInstaller.Fail(PatchInstaller.CONFLICT, zh
                        ? "PZ_Optimization 的 AOT 快取（Warm-start cache）開著：遊戲先從 pzopt/aot/pzopt.jar 載入 class，本包要換的 class 若在裡面就換不到。請開遊戲，在選項的 PZ Optimization 分頁關掉「Warm-start cache (Java AOT)」後關閉遊戲；再開一次遊戲，等到主選單後關閉（這個選項下次啟動才把啟動設定改回來），然後再執行本安裝器。也可以在遊戲資料夾的 pzopt.properties 加一行 aotCache=false，開遊戲到主選單後關閉，再執行本安裝器。"
                        : "PZ_Optimization's AOT cache (warm-start cache) is on: the game loads classes from pzopt/aot/pzopt.jar first, so classes this package patches cannot be replaced if they are in there. Start the game, turn off \"Warm-start cache (Java AOT)\" in the PZ Optimization options and close the game. Then start the game once more, wait for the main menu and close it (the option changes the launch settings at the next start), then run this installer again. Or add the line aotCache=false to pzopt.properties in the game folder, start the game to the main menu, close it, and run this installer again.");
            }
            String now = compactJsonArray(j.classpath);
            throw new PatchInstaller.Fail(PatchInstaller.CONFLICT, (zh
                    ? "ProjectZomboid64.json 的 classpath 不是遊戲原本的形狀（目前：" + now + "；原版是 [\".\",\"projectzomboid.jar\"]），修補無法確認遊戲版本。"
                    : "The classpath in ProjectZomboid64.json is not the game's own (now: " + now + "; the game's is [\".\",\"projectzomboid.jar\"]), so the patches cannot check the game version. ")
                    + restoreHint);
        }
    }

    private static boolean hasPzoptClasspath(LauncherJson j) {
        if (j.classpath == null) return false;
        for (String c : j.classpath) {
            if (c.toLowerCase(Locale.ROOT).contains("pzopt")) return true;
        }
        return false;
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
    public PatchInstaller.Fail writeFail(IOException e, boolean zh) {
        return new PatchInstaller.Fail(PatchInstaller.WRITE, zh
                ? "寫不進遊戲資料夾（" + e + "）。請確認對這個資料夾有寫入權限（不要用 sudo 執行安裝器）。"
                : "Cannot write into the game folder (" + e + "). Check that you have write permission for this folder (do not run the installer with sudo).");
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
    public String noXmxDetail(LaunchConfig config, boolean zh) {
        for (String o : config.elsewhere) {
            if (o.startsWith("-Xmx") || o.startsWith("-XX:MaxHeapSize")) {
                return zh
                        ? "ProjectZomboid64.json 的其他區段也設了記憶體上限（" + o + "），會蓋過頂層 vmArgs，這個安裝器不修改它。要回到原版的 " + VANILLA_MEMORY_MB + " MB，用 Steam 驗證遊戲檔案的完整性。"
                        : "Another section of ProjectZomboid64.json also sets a memory limit (" + o + "), overriding top-level vmArgs, so this installer will not change it. To go back to the game's " + VANILLA_MEMORY_MB + " MB, verify the game files with Steam.";
            }
        }
        return null;
    }

    @Override
    public List<String> memoryWarnings(LaunchConfig config, boolean zh) {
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
            return List.of(zh
                    ? "偵測到 PZ_Optimization：它會在遊戲啟動時自己調整這個值，這裡改的可能被它改回去；請改用它自己的記憶體設定。"
                    : "PZ_Optimization was detected: it adjusts this value itself when the game starts, so a change made here may be undone; use its own memory setting instead.");
        }
        return List.of();
    }
}
