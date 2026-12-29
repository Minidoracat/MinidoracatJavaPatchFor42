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

    private static final Nouns NOUNS = new Nouns("Info.plist", "JVMOptions", "Return", "Contents/Java/" + PatchInstaller.DIR_REL);

    private final Path app, contents, root, plistPath;

    MacPlatform(Path app) {
        this.app = app;
        this.contents = app.resolve("Contents");
        this.root = contents.resolve("Java");
        this.plistPath = contents.resolve("Info.plist");
    }

    /** 接受 .app 本身，或放著 Project Zomboid.app 的遊戲資料夾。 */
    static MacPlatform resolve(String arg, Msg msg) {
        Path p = Path.of(arg).toAbsolutePath().normalize();
        if (!p.getFileName().toString().endsWith(".app") && Files.isDirectory(p.resolve("Project Zomboid.app"))) {
            p = p.resolve("Project Zomboid.app");
        }
        Path c = p.resolve("Contents");
        if (!Files.isRegularFile(c.resolve("Java/projectzomboid.jar")) || !Files.isRegularFile(c.resolve("Info.plist"))
                || !Files.isRegularFile(c.resolve("MacOS/JavaAppLauncher"))) {
            throw new PatchInstaller.Fail(PatchInstaller.GAMEDIR, msg.t("nix.mac.not-app", "path", p));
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
    public void checkInstallGate(LaunchConfig config, Msg msg, String restoreHint) throws IOException {
        InfoPlist p = (InfoPlist) config;
        if (!WORKDIR.equals(p.workingDirectory)) {
            throw new PatchInstaller.Fail(PatchInstaller.CONFLICT,
                    msg.t("nix.mac.workdir", "expected", WORKDIR, "now", p.workingDirectory, "hint", restoreHint));
        }
        // 啟動器把這個資料夾裡的 jar 都放上 classpath，順序不固定：確定沒有遊戲 class 的才不擋
        List<String> jars = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(root, "*.jar")) {
            for (Path j : ds) {
                String name = j.getFileName().toString();
                if (!name.equals("projectzomboid.jar") && !PatchInstaller.harmlessJar(root, name)) jars.add(name);
            }
        }
        if (p.hasClassPath || !jars.isEmpty()) {
            throw new PatchInstaller.Fail(PatchInstaller.CONFLICT,
                    msg.t("nix.mac.classpath", "jars", String.join(", ", jars), "hint", restoreHint));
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
    public PatchInstaller.Fail writeFail(IOException e, Msg msg) {
        return new PatchInstaller.Fail(PatchInstaller.WRITE, msg.t("nix.mac.write-failed", "error", e));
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
