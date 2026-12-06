import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * macOS 平台實作（Project Zomboid.app）。
 */
final class MacPlatform implements Platform {
    static final String WORKDIR = "$APP_ROOT/Contents/Java";
    /** 遊戲原版 Info.plist 的 -Xmx3072m（patcher/tests-installer-java/Info.plist.42.22.2）；--memory-mb 不得低於它。 */
    static final int VANILLA_MEMORY_MB = 3072;

    private static final Nouns NOUNS = new Nouns(
            "macOS",
            "Info.plist",
            "JVMOptions",
            "Return",
            "這台 Mac",
            "整台 Mac",
            "Mac",
            "Contents/Java",
            "Contents/Java",
            "Contents/Java",
            "Contents/Java/" + PatchInstaller.DIR_REL,
            "Contents/Java/" + PatchInstaller.DIR_REL,
            "MOD 多的伺服器不夠用，連線幾分鐘後會閃退（console 出現 OutOfMemoryError）。",
            "On a server with many mods that is not enough, and the game closes a few minutes after joining (OutOfMemoryError in the console).");

    private final Path app, contents, root, plistPath;

    MacPlatform(Path app) {
        this.app = app;
        this.contents = app.resolve("Contents");
        this.root = contents.resolve("Java");
        this.plistPath = contents.resolve("Info.plist");
    }

    /** 接受 .app 本身，或放著 Project Zomboid.app 的遊戲資料夾。 */
    static MacPlatform resolve(String arg, boolean zh) {
        Path p = Path.of(arg).toAbsolutePath().normalize();
        if (!p.getFileName().toString().endsWith(".app") && Files.isDirectory(p.resolve("Project Zomboid.app"))) {
            p = p.resolve("Project Zomboid.app");
        }
        Path c = p.resolve("Contents");
        if (!Files.isRegularFile(c.resolve("Java/projectzomboid.jar")) || !Files.isRegularFile(c.resolve("Info.plist"))
                || !Files.isRegularFile(c.resolve("MacOS/JavaAppLauncher"))) {
            throw new PatchInstaller.Fail(PatchInstaller.GAMEDIR, zh
                    ? "不是 Project Zomboid 的遊戲 app（找不到 Contents/Java/projectzomboid.jar、Contents/Info.plist 或 Contents/MacOS/JavaAppLauncher）：" + p
                    : "Not a Project Zomboid game app (Contents/Java/projectzomboid.jar, Contents/Info.plist or Contents/MacOS/JavaAppLauncher is missing): " + p);
        }
        return new MacPlatform(p);
    }

    @Override
    public Path gamePath() {
        return app;
    }

    @Override
    public Path gameRoot() {
        return root;
    }

    @Override
    public Path configPath() {
        return plistPath;
    }

    @Override
    public List<Path> writeProbeDirs() {
        return List.of(contents, root);
    }

    @Override
    public LaunchConfig parseConfig(byte[] bytes) {
        return InfoPlist.parse(bytes);
    }

    @Override
    public void checkInstallGate(LaunchConfig config, boolean zh, String restoreHint) throws IOException {
        InfoPlist p = (InfoPlist) config;
        if (!WORKDIR.equals(p.workingDirectory)) {
            throw new PatchInstaller.Fail(PatchInstaller.CONFLICT, (zh
                    ? "Info.plist 的 WorkingDirectory 不是 " + WORKDIR + "（目前：" + p.workingDirectory + "），修補的相對路徑會找不到。"
                    : "WorkingDirectory in Info.plist is not " + WORKDIR + " (now: " + p.workingDirectory + "), so the patch's relative path would not resolve. ")
                    + restoreHint);
        }
        List<String> jars = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(root, "*.jar")) {
            for (Path j : ds) if (!j.getFileName().toString().equals("projectzomboid.jar")) jars.add(j.getFileName().toString());
        }
        if (p.hasClassPath || !jars.isEmpty()) {
            throw new PatchInstaller.Fail(PatchInstaller.CONFLICT, (zh
                    ? "遊戲的 classpath 不是原本的形狀（Info.plist 有 JVMClassPath，或 Contents/Java 裡多了 jar：" + String.join(", ", jars) + "），別的 jar 裡的 class 可能先被載入，修補無法確認遊戲版本。"
                    : "The game's classpath is not the original (Info.plist has JVMClassPath, or Contents/Java has extra jars: " + String.join(", ", jars) + "); classes from another jar may load first, so the patches cannot check the game version. ")
                    + restoreHint);
        }
    }

    @Override
    public boolean isGameProcess(long pid, ProcessHandle.Info info) {
        return isGameProcess(info.command().orElse(""), info.commandLine().orElse(""), app);
    }

    /** 遊戲（或用遊戲 JRE 跑的另一個管理器）：執行檔在這個 app 的 MacOS／PlugIns 底下，或是別份 PZ 的啟動器，或命令列帶遊戲主類別。 */
    static boolean isGameProcess(String exe, String cmdline, Path app) {
        if (!exe.isEmpty()) {
            String e = exe.replace('\\', '/');
            String a = app.toString().replace('\\', '/');
            if (e.startsWith(a + "/Contents/MacOS/") || e.startsWith(a + "/Contents/PlugIns/")) return true;
            Path p = Path.of(exe);
            if (p.getFileName() != null && p.getFileName().toString().equals("JavaAppLauncher") && p.getParent() != null
                    && Files.isRegularFile(p.getParent().resolveSibling("Java").resolve("projectzomboid.jar"))) {
                return true;
            }
        }
        return cmdline.contains("zombie.gameStates.MainScreenState") || cmdline.contains("zombie.network.GameServer");
    }

    @Override
    public PatchInstaller.Fail writeFail(IOException e, boolean zh) {
        return new PatchInstaller.Fail(PatchInstaller.WRITE, zh
                ? "寫不進遊戲 app（" + e + "）。macOS 可能擋下了終端機修改其他 app：請到「系統設定 → 隱私權與安全性 → App 管理」允許「終端機」後再試。"
                : "Cannot write into the game app (" + e + "). macOS may block Terminal from changing other apps: allow Terminal under System Settings > Privacy & Security > App Management, then try again.");
    }

    @Override
    public int vanillaMemoryMb() {
        return VANILLA_MEMORY_MB;
    }

    @Override
    public Nouns nouns() {
        return NOUNS;
    }
}
