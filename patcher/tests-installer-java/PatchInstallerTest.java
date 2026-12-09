import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 客戶端安裝器在假的遊戲樹上跑（路徑含空白、括號、中文）：安裝、切換、部分與全部移除（設定檔逐位元組回原樣）、
 * 版本不符、外來 class 衝突與相容版建議、變造、中斷後重跑收斂、Steam 換回原版設定檔、重複與其他 agent、
 * 各種不可編輯的設定檔、互動選單與記憶體推薦。用法：java -cp <installer classes>:<test classes> PatchInstallerTest <work dir>
 */
public final class PatchInstallerTest {
    interface Layout {
        String name();

        String argFlag();

        String vanilla();

        String unreadable();

        String line(String opt);

        String configFileName();

        String optionsName();

        String machineEn();

        int vanillaMemoryMb();

        LaunchConfig parse(byte[] bytes);

        LayoutPaths setup(Path work) throws IOException;
    }

    record LayoutPaths(Path target, Path parent, Path root, Path config) {}

    static final String VANILLA_PLIST = """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
            <plist version="1.0">
            <dict>
            \t<key>CFBundleExecutable</key>
            \t<string>JavaAppLauncher</string>
            \t<key>NSHumanReadableCopyright</key>
            \t<string></string>
            \t<key>WorkingDirectory</key>
            \t<string>$APP_ROOT/Contents/Java</string>
            \t<key>JVMRuntime</key>
            \t<string>jre-$JRE_ARCH</string>
            \t<key>JVMMainClassName</key>
            \t<string>zombie.gameStates.MainScreenState</string>
            \t<key>JVMOptions</key>
            \t<array>
            \t\t<string>-Djava.awt.headless=true</string>
            \t\t<string>--enable-native-access=ALL-UNNAMED</string>
            \t\t<string>-XstartOnFirstThread</string>
            \t\t<string>-Xmx3072m</string>
            \t\t<string>-XX:+UseZGC</string>
            \t</array>
            \t<key>JVMArguments</key>
            \t<array/>
            </dict>
            </plist>
            """;
    // 42.22.2 Linux depot 108603（manifest 7642676132386718371）的 projectzomboid/ProjectZomboid64.json 原樣：CRLF、tab 縮排、
    // 結尾有換行（和 ProjectZomboid64.json.42.22.2-linux 逐位元組相同）
    static final String LINUX_JSON = """
            {
            \t"mainClass": "zombie/gameStates/MainScreenState",
            \t"classpath": [
            \t\t".",
            \t\t"projectzomboid.jar"
            \t],
            \t"vmArgs": [
            \t\t"-Djava.awt.headless=true",
            \t\t"--enable-native-access=ALL-UNNAMED",
            \t\t"--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED",
            \t\t"-Xmx3072m",
            \t\t"-Dzomboid.steam=1",
            \t\t"-Dzomboid.znetlog=1",
            \t\t"-Djava.library.path=natives/",
            \t\t"-Djava.security.egd=file:/dev/./urandom",
            \t\t"-XX:+UseZGC",
            \t\t"-XX:-OmitStackTraceInFastThrow"
            \t]
            }
            """.replace("\n", "\r\n");
    // 同一份的 LF 版：要改寫內容的 Linux 案例以它為底
    static final String VANILLA_JSON = LINUX_JSON.replace("\r\n", "\n");
    // synthetic：真 Linux 檔沒有平台區段，這份照 Windows 版加一個 windows 區段，測巢狀 vmArgs（-XX:+UseZGC 只在巢狀區段）
    static final String NESTED_JSON = """
            {
            \t"mainClass": "zombie/gameStates/MainScreenState",
            \t"classpath": [
            \t\t".",
            \t\t"projectzomboid.jar"
            \t],
            \t"vmArgs": [
            \t\t"-Djava.awt.headless=true",
            \t\t"--enable-native-access=ALL-UNNAMED",
            \t\t"--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED",
            \t\t"-Xmx3072m",
            \t\t"-Dzomboid.steam=1",
            \t\t"-Dzomboid.znetlog=1",
            \t\t"-Djava.library.path=linux64/:.",
            \t\t"-XX:-CreateCoredumpOnCrash",
            \t\t"-XX:-OmitStackTraceInFastThrow"
            \t],
            \t"windows": {
            \t\t"6.1": {
            \t\t\t"vmArgs": [
            \t\t\t\t"-XX:+UseG1GC"
            \t\t\t]
            \t\t},
            \t\t"10.0.17134": {
            \t\t\t"vmArgs": [
            \t\t\t\t"-XX:+UseZGC"
            \t\t\t]
            \t\t}
            \t}
            }
            """;
    static final String STD = "client-fixes-standard", LOW = "client-fixes-lowmem", COMPAT = "client-fixes-compat";

    static Layout layout;
    static Path work, target, parent, root, config, pkg;
    static String out;
    static int checks;

    static Layout macLayout() {
        return new Layout() {
            @Override public String name() { return "macOS"; }
            @Override public String argFlag() { return "--app"; }
            @Override public String vanilla() { return VANILLA_PLIST; }
            @Override public String unreadable() { return VANILLA_PLIST.replace("<dict>", "<dict>\n<!-- c -->"); }
            @Override public String line(String opt) { return "\t\t<string>" + opt + "</string>\n"; }
            @Override public String configFileName() { return "Info.plist"; }
            @Override public String optionsName() { return "JVMOptions"; }
            @Override public String machineEn() { return "Mac"; }
            @Override public int vanillaMemoryMb() { return MacPlatform.VANILLA_MEMORY_MB; }
            @Override public LaunchConfig parse(byte[] bytes) { return InfoPlist.parse(bytes); }

            @Override
            public LayoutPaths setup(Path w) throws IOException {
                Path game = w.resolve("Steam 遊戲 (test)/ProjectZomboid");
                Path app = game.resolve("Project Zomboid.app");
                Path contents = app.resolve("Contents");
                Path r = contents.resolve("Java");
                Path cfg = contents.resolve("Info.plist");
                Files.createDirectories(r);
                Files.createDirectories(contents.resolve("MacOS"));
                Files.write(contents.resolve("MacOS/JavaAppLauncher"), new byte[] {1});
                Files.writeString(cfg, VANILLA_PLIST);
                return new LayoutPaths(app, game, r, cfg);
            }
        };
    }

    static Layout linuxLayout() {
        return new Layout() {
            @Override public String name() { return "Linux"; }
            @Override public String argFlag() { return "--game-dir"; }
            @Override public String vanilla() { return LINUX_JSON; }
            @Override public String unreadable() { return "{bad"; }
            @Override public String line(String opt) { return "\t\t\"" + opt + "\",\r\n"; }
            @Override public String configFileName() { return "ProjectZomboid64.json"; }
            @Override public String optionsName() { return "vmArgs"; }
            @Override public String machineEn() { return "computer"; }
            @Override public int vanillaMemoryMb() { return LinuxPlatform.VANILLA_MEMORY_MB; }
            @Override public LaunchConfig parse(byte[] bytes) { return LauncherJson.parse(bytes); }

            @Override
            public LayoutPaths setup(Path w) throws IOException {
                Path game = w.resolve("Steam 遊戲 (test)/ProjectZomboid");
                Path r = game.resolve("projectzomboid");
                Path cfg = r.resolve("ProjectZomboid64.json");
                Files.createDirectories(r);
                Files.write(r.resolve("ProjectZomboid64"), new byte[] {1});
                Files.writeString(cfg, LINUX_JSON);
                return new LayoutPaths(r, game, r, cfg);
            }
        };
    }

    interface Group {
        void run() throws Exception;
    }

    static int runGroup(String name, Group g) throws Exception {
        int before = checks;
        g.run();
        int delta = checks - before;
        System.out.println("  " + name + ": " + delta + " checks");
        return delta;
    }

    public static void main(String[] args) throws Exception {
        work = Path.of(args[0]).toAbsolutePath();
        eq(PatchInstaller.checkProcesses, true, "process check on by default");
        PatchInstaller.checkProcesses = false;
        jsonUnit();
        // 解析 plist 不得連網（DOCTYPE 指向 apple.com）
        ProxySelector.setDefault(new ProxySelector() {
            @Override public List<Proxy> select(URI uri) { throw new AssertionError("network access: " + uri); }
            @Override public void connectFailed(URI uri, SocketAddress sa, IOException e) {}
        });

        Layout mac = macLayout();
        common(mac);
        macOnly(mac);
        Layout linux = linuxLayout();
        runGroup("launcherJsonRoundTrip", PatchInstallerTest::launcherJsonRoundTrip);
        runGroup("common(linux)", () -> common(linux));
        runGroup("linuxProcessRule", PatchInstallerTest::linuxProcessRule);
        runGroup("linuxResolve", () -> linuxResolve(linux, mac));
        runGroup("linuxGate", () -> linuxGate(linux));
        runGroup("linuxElsewhere", () -> linuxElsewhere(linux));
        runGroup("manualInstallTakeover", () -> manualInstallTakeover(linux));
        System.out.println("PatchInstallerTest OK (" + checks + " checks)");
    }

    static void common(Layout l) throws Exception {
        layout = l;

        fresh();
        expect(0, "status");
        has("no modules installed");
        expect(2, "install", "--bogus");
        expect(2, "install", "--non-interactive");
        expect(2, "menu", "--non-interactive");
        expect(2, "uninstall", "--non-interactive");

        // 裝 profiler 自動帶 core
        expect(0, "install", "--non-interactive", "--modules", "profiler");
        Map<String, Object> st = state();
        eq(List.of("core", "profiler"), PatchInstaller.moduleIds(st), "state modules");
        eq(PatchInstaller.AGENT_REL, ((Map<?, ?>) st.get("agent")).get("path"), "agent path");
        eq(first(), PatchInstaller.agentArg(List.of("core", "profiler")), "first " + l.optionsName());
        eq(Files.readAllBytes(root.resolve(PatchInstaller.AGENT_REL)).length, Files.readAllBytes(pkg.resolve(PatchInstaller.AGENT_NAME)).length, "agent copied");
        expect(0, "install", "--non-interactive", "--modules", "profiler");
        has("Already up to date");
        expect(0, "status");
        has("Active: yes");

        // 加裝標準版、換省記憶體版；--all 沿用已裝的變體
        expect(0, "install", "--non-interactive", "--modules", STD);
        eq(List.of("core", "profiler", STD), PatchInstaller.moduleIds(state()), "add standard");
        expect(0, "install", "--non-interactive", "--modules", LOW);
        eq(List.of("core", "profiler", LOW), PatchInstaller.moduleIds(state()), "switch to lowmem");
        has("Replacing");
        expect(2, "install", "--non-interactive", "--modules", STD + "," + LOW);
        expect(0, "install", "--non-interactive", "--all");
        eq(List.of("core", "profiler", LOW), PatchInstaller.moduleIds(state()), "--all keeps lowmem");
        eq(first(), PatchInstaller.agentArg(List.of("core", "profiler", LOW)), l.configFileName() + " after --all");

        // 部分移除；core 仍被需要就保留
        expect(0, "uninstall", "--non-interactive", "--modules", "profiler");
        eq(List.of("core", LOW), PatchInstaller.moduleIds(state()), "remove profiler");
        eq(first(), PatchInstaller.agentArg(List.of("core", LOW)), l.configFileName() + " after partial");
        expect(0, "uninstall", "--non-interactive", "--modules", "core");
        has("still needed");
        eq(List.of("core", LOW), PatchInstaller.moduleIds(state()), "core kept");
        expect(2, "uninstall", "--non-interactive", "--modules", "profiler");

        // 全部移除：設定檔逐位元組回原樣、.mdc-patches 不在
        expect(0, "uninstall", "--non-interactive", "--all");
        vanilla();
        expect(0, "uninstall", "--non-interactive", "--all");
        has("Nothing is installed");

        // 遊戲版本不符：不寫任何東西
        fresh();
        writeJar(root.resolve("projectzomboid.jar"), "zombie/iso/IsoChunk.class", "zombie/Other.class");
        expect(5, "install", "--non-interactive", "--modules", STD);
        vanilla();

        // 安裝包壞掉
        fresh();
        Files.write(pkg.resolve(PatchInstaller.AGENT_NAME), new byte[] {9});
        expect(6, "install", "--non-interactive", "--modules", STD);
        fresh();
        Files.writeString(pkg.resolve("manifest.json"), "{\"schemaVersion\": 1}");
        expect(6, "install", "--non-interactive", "--modules", STD);
        Files.writeString(pkg.resolve("manifest.json"), "{oops");
        expect(6, "status");
        vanilla();

        // 外來 class 蓋到要修補的（含巢狀、大小寫不同）→ 7 並指向相容版；相容版裝得上，其他外來 class 只警告
        fresh();
        Files.createDirectories(root.resolve("zombie/iso"));
        Files.write(root.resolve("zombie/iso/isochunk$Inner.class"), new byte[] {1});
        expect(7, "install", "--non-interactive", "--modules", STD);
        has("--modules " + COMPAT);
        vanilla();
        expect(0, "install", "--non-interactive", "--modules", COMPAT);
        has("not from this package");
        // 互動選單：有衝突時預設推薦相容版
        expect(0, "uninstall", "--non-interactive", "--all");
        expectIn(0, "1\n1\n\nN\nY\n\n0\n", "menu", "--ram-gb", "32");
        eq(List.of("core", COMPAT), PatchInstaller.moduleIds(state()), "menu recommends compat on conflict");
        expect(0, "uninstall", "--non-interactive", "--all");
        // zombie/mdc 底下的外來 class 連相容版都擋
        Files.createDirectories(root.resolve("zombie/mdc"));
        Files.write(root.resolve("zombie/mdc/PatchInfo.class"), new byte[] {1});
        expect(7, "install", "--non-interactive", "--modules", COMPAT);
        vanilla();

        // PZ_Optimization 的 agent 形態（pzopt/agent/pzopt-agent.jar＋pzopt/overrides/；Mac 上它的 -javaagent 在 JAVA_TOOL_OPTIONS，只能看檔案）
        fresh();
        pzopt("zombie/iso/IsoChunk");
        expect(7, "install", "--non-interactive", "--modules", STD);
        has("pzopt/overrides/zombie/iso/IsoChunk.class");
        has("--modules " + COMPAT);
        vanilla();
        expect(0, "install", "--non-interactive", "--modules", COMPAT);
        eq(List.of("core", COMPAT), PatchInstaller.moduleIds(state()), "pzopt: compat installs");
        eq(first(), PatchInstaller.agentArg(List.of("core", COMPAT)), "pzopt: ours first");
        eq(Files.readAllBytes(root.resolve("pzopt/overrides/zombie/iso/IsoChunk.class")).length, 1, "pzopt file untouched");
        fresh();
        pzopt("zombie/iso/IsoChunk");
        expectIn(0, "N\nY\n", "quick", "--ram-gb", "32");
        eq(List.of("core", COMPAT), PatchInstaller.moduleIds(state()), "pzopt: quick falls back to compat");
        fresh();
        pzopt("zombie/iso/IsoChunk");
        expectIn(0, "1\n1\n\nN\nY\n\n0\n", "menu", "--ram-gb", "32");
        eq(List.of("core", COMPAT), PatchInstaller.moduleIds(state()), "pzopt: menu recommends compat");
        // 只有 overrides、沒有 agent jar（卸載殘留）不算衝突
        fresh();
        pzopt("zombie/iso/IsoChunk");
        Files.delete(root.resolve("pzopt/agent/pzopt-agent.jar"));
        expect(0, "install", "--non-interactive", "--modules", STD);
        eq(List.of("core", STD), PatchInstaller.moduleIds(state()), "pzopt leftovers do not block");
        // 先裝完整版、之後才裝 pzopt：status 警告
        fresh();
        expect(0, "install", "--non-interactive", "--modules", STD);
        pzopt("zombie/iso/IsoChunk");
        expect(0, "status");
        has("PZ_Optimization also replaces classes the installed patches replace");
        has("install the compatible version instead");
        // 只裝 profiler、或同時裝 profiler 與完整版且撞到 LuaCaller：換成相容版也沒用，不建議改裝相容版
        fresh();
        expect(0, "install", "--non-interactive", "--modules", "profiler");
        pzopt("se/krka/kahlua/integration/LuaCaller");
        expect(0, "status");
        has("PZ_Optimization also replaces classes the installed patches replace");
        has("Remove PZ_Optimization first");
        eq(out.contains("install the compatible version instead"), false, "pzopt profiler conflict must not recommend compat (en)");
        expect(0, "status", "--lang", "zh");
        has("PZ_Optimization 也換已安裝的修補要換的 class");
        has("請先移除 PZ_Optimization");
        eq(out.contains("改裝相容版"), false, "pzopt profiler conflict must not recommend compat (zh)");
        fresh();
        expect(0, "install", "--non-interactive", "--modules", "profiler," + STD);
        pzopt("se/krka/kahlua/integration/LuaCaller");
        expect(0, "status");
        has("Remove PZ_Optimization first");
        eq(out.contains("install the compatible version instead"), false, "pzopt profiler+std conflict must not recommend compat");
        // profiler 的 LuaCaller 也算
        fresh();
        pzopt("se/krka/kahlua/integration/LuaCaller");
        expect(7, "install", "--non-interactive", "--modules", "profiler");
        has("pzopt/overrides/se/krka/kahlua/integration/LuaCaller.class");
        vanilla();

        // Chad Optimizer：啟動設定有 -javaagent:chadboot/ChadBoot.jar 就擋（相容版也擋、quick／互動安裝／選單先擋）；只剩 chadboot/ChadBoot.jar 警告後照裝
        String chadArg = "-javaagent:chadboot/ChadBoot.jar";
        String chadConfig = l.vanilla().replace(l.line("-Xmx3072m"), l.line("-Xmx3072m") + l.line(chadArg));
        fresh();
        Files.writeString(config, chadConfig);
        Files.createDirectories(root.resolve("chadboot"));
        Files.write(root.resolve("chadboot/ChadBoot.jar"), new byte[] {7});
        expect(7, "install", "--non-interactive", "--modules", COMPAT);
        has("Chad Optimizer");
        has("cannot be used together");
        has("Do not delete the chadboot folder");
        has("no file was changed");
        expectIn(7, "Y\n", "quick");
        has("cannot be used together");
        eq(out.contains("Install plan"), false, "chad: quick stops before the plan");
        expectIn(7, "1\n\nY\n", "install");
        eq(out.contains("What do you want to install?"), false, "chad: interactive install stops before asking");
        expectIn(0, "1\n\n0\n", "menu");
        has("(code 7)");
        eq(out.contains("What do you want to install?"), false, "chad: menu [1] stops before asking");
        expect(7, "install", "--non-interactive", "--modules", STD, "--lang", "zh");
        has("不能一起用");
        eq(Files.readString(config), chadConfig, "chad: config untouched");
        eq(Files.exists(root.resolve(".mdc-patches")), false, "chad: nothing installed");
        eq(Files.readAllBytes(root.resolve("chadboot/ChadBoot.jar")).length, 1, "chad: its jar untouched");
        // 只剩 jar（Steam 換回原版設定、或它沒移除乾淨）：警告後照裝
        fresh();
        Files.createDirectories(root.resolve("chadboot"));
        Files.write(root.resolve("chadboot/ChadBoot.jar"), new byte[] {7});
        expect(0, "install", "--non-interactive", "--modules", STD);
        eq(List.of("core", STD), PatchInstaller.moduleIds(state()), "chad files only: installs");
        has("still has Chad Optimizer's files");
        expect(0, "status");
        has("still has Chad Optimizer's files");
        // 先裝本包、之後才裝它：status 警告；全部移除只拿掉自家那條
        fresh();
        expect(0, "install", "--non-interactive", "--modules", STD);
        Files.writeString(config, Files.readString(config).replace(l.line("-Xmx3072m"), l.line("-Xmx3072m") + l.line(chadArg)));
        expect(0, "status");
        has("cannot be used together");
        has("status box");
        expect(0, "status", "--lang", "zh");
        has("不能一起用");
        expect(0, "uninstall", "--non-interactive", "--all");
        eq(Files.readString(config), chadConfig, "chad: remove everything keeps its line");
        expect(0, "status");
        has("cannot be used together");
        for (String yes : List.of(chadArg, "-javaagent:CHADBOOT/chadboot.JAR", "-javaagent:C:\\Games\\PZ\\chadboot\\ChadBoot.jar", "-javaagent:\"chadboot/ChadBoot.jar\"", "-javaagent:/opt/pz/chadboot/ChadBoot.jar=x")) {
            eq(PatchInstaller.isChadArg(yes), true, "isChadArg " + yes);
        }
        for (String no : List.of("-javaagent:x/NotChadBoot.jar", "-javaagent:x/ChadBoot2.jar", "-agentpath:chadboot/ChadBoot.jar", "-javaagent:pzopt/agent/pzopt-agent.jar")) {
            eq(PatchInstaller.isChadArg(no), false, "isChadArg " + no);
        }
        if (l.name().equals("Linux")) {
            fresh();
            String nested = NESTED_JSON.replace("\"-XX:+UseZGC\"", "\"-XX:+UseZGC\",\n\t\t\t\t\"" + chadArg + "\"");
            Files.writeString(config, nested);
            expect(7, "install", "--non-interactive", "--modules", COMPAT);
            has("cannot be used together");
            eq(Files.readString(config), nested, "chad nested: config untouched");
        }

        // 互動選單：記憶體推薦、[L] 切換語言
        fresh();
        expectIn(0, "1\n1\n\nN\nY\n\n0\n", "menu", "--ram-gb", "32", "--lang", "en");
        eq(List.of("core", STD), PatchInstaller.moduleIds(state()), "32 GB -> standard");
        expectIn(0, "1\n1\n\nN\nY\n\n0\n", "menu", "--ram-gb", "16", "--lang", "en");
        eq(List.of("core", LOW), PatchInstaller.moduleIds(state()), "16 GB -> lowmem");
        expectIn(0, "L\n4\n\n0\n", "menu", "--lang", "en");
        has("安裝狀態");
        expectIn(0, "3\nY\n\n0\n", "menu", "--lang", "zh");
        has("已全部移除");
        vanilla();
        expectIn(0, "1\n0\n0\n", "menu", "--lang", "en");
        vanilla();

        // quick：沒裝 → core＋建議變體；記憶體題按 Enter/Return＝調高；全部移除只留下調過的記憶體
        fresh();
        eq(PatchInstaller.xmxMb(xmx()), l.vanillaMemoryMb(), "fixture -Xmx is the vanilla value");
        expectIn(0, "\nY\n", "quick", "--ram-gb", "32");
        eq(List.of("core", STD), PatchInstaller.moduleIds(state()), "quick 32 GB -> standard");
        has("3072 → 8192 MB");
        eq(first(), PatchInstaller.agentArg(List.of("core", STD)), "quick " + l.configFileName());
        eq(xmx(), "-Xmx8192m", "memory raised");
        expect(0, "status");
        has("Game memory limit: 8192 MB");
        expect(0, "uninstall", "--non-interactive", "--all");
        has("stays at 8192 MB");
        eq(Files.readString(config), l.vanilla().replace("-Xmx3072m", "-Xmx8192m"), "removal keeps only the memory change");
        // 16 GB 答 N：省記憶體版、記憶體不動
        fresh();
        expectIn(0, "N\nY\n", "quick", "--ram-gb", "16");
        has("6144 MB is recommended");
        eq(List.of("core", LOW), PatchInstaller.moduleIds(state()), "quick 16 GB -> lowmem");
        eq(xmx(), "-Xmx3072m", "memory kept on N");
        expect(0, "uninstall", "--non-interactive", "--all");
        vanilla();
        // 在記憶體題就讀到 EOF：什麼都不寫
        fresh();
        expectIn(0, "", "quick", "--ram-gb", "32");
        has("Cancelled");
        vanilla();
        // 已裝省記憶體版＋profiler：32 GB 也沿用，不換成標準版；部分移除只剩 core 時補上變體
        fresh();
        expect(0, "install", "--non-interactive", "--modules", "profiler," + LOW);
        expectIn(0, "N\nY\n", "quick", "--ram-gb", "32");
        eq(List.of("core", "profiler", LOW), PatchInstaller.moduleIds(state()), "quick keeps the installed variant");
        expect(0, "uninstall", "--non-interactive", "--modules", "profiler," + LOW);
        eq(List.of("core"), PatchInstaller.moduleIds(state()), "only core left");
        expectIn(0, "N\nY\n", "quick", "--ram-gb", "32");
        eq(List.of("core", STD), PatchInstaller.moduleIds(state()), "quick adds a variant when only core is left");
        // 已是最新、這次才同意調高：只改記憶體；答 yes 這類字會再問一次
        expectIn(0, "yes\n\nY\n", "quick", "--ram-gb", "32");
        has("Please enter: Y / N");
        eq(List.of("core", STD), PatchInstaller.moduleIds(state()), "modules unchanged when only memory changes");
        eq(xmx(), "-Xmx8192m", "memory raised on an up-to-date install");
        // 外來 class 擋住完整版：quick 改裝相容版
        fresh();
        Files.createDirectories(root.resolve("zombie/iso"));
        Files.write(root.resolve("zombie/iso/IsoChunk.class"), new byte[] {1});
        expectIn(0, "N\nY\n", "quick", "--ram-gb", "32");
        eq(List.of("core", COMPAT), PatchInstaller.moduleIds(state()), "quick falls back to compat");
        // 已經比建議值高：不問、不降；8 GB 與不知道記憶體：不問
        fresh();
        Files.writeString(config, l.vanilla().replace("-Xmx3072m", "-Xmx12288m"));
        expectIn(0, "Y\n", "quick", "--ram-gb", "32");
        eq(out.contains("Raise it?"), false, "no question above the recommendation");
        eq(xmx(), "-Xmx12288m", "never lowered");
        for (String ram : List.of("8", "0")) {
            fresh();
            expectIn(0, "Y\n", "quick", "--ram-gb", ram);
            eq(out.contains("Raise it?"), false, "no question with " + ram + " GB");
            eq(xmx(), "-Xmx3072m", "kept with " + ram + " GB");
        }
        // 認不得的 -Xmx（沒有、兩條、單位不對、g 太大會溢位、另有 -XX:MaxHeapSize）：照常安裝、不問；--memory-mb 則 7
        for (String odd : List.of(l.vanilla().replace(l.line("-Xmx3072m"), ""),
                l.vanilla().replace(l.line("-Xmx3072m"), l.line("-Xmx3072m") + l.line("-Xmx4g")),
                l.vanilla().replace("-Xmx3072m", "-Xmx3145728k"),
                l.vanilla().replace("-Xmx3072m", "-Xmx3000000g"),
                l.vanilla().replace(l.line("-Xmx3072m"), l.line("-Xmx3072m") + l.line("-XX:MaxHeapSize=4g")))) {
            fresh();
            Files.writeString(config, odd);
            expectIn(0, "Y\n", "quick", "--ram-gb", "32");
            eq(out.contains("Raise it?"), false, "no question for an unknown -Xmx");
            eq(first(), PatchInstaller.agentArg(List.of("core", STD)), "installed despite an unknown -Xmx");
            expect(7, "install", "--non-interactive", "--modules", STD, "--memory-mb", "8192");
        }
        // -Xmx3g 當成 3072 MB
        fresh();
        Files.writeString(config, l.vanilla().replace("-Xmx3072m", "-Xmx3g"));
        expectIn(0, "\nY\n", "quick", "--ram-gb", "32");
        has("3072 → 8192 MB");
        eq(xmx(), "-Xmx8192m", "3g raised");
        // --memory-mb：非互動照做；太小或不是數字 → 2
        fresh();
        expect(0, "install", "--non-interactive", "--modules", STD, "--memory-mb", "6144");
        eq(xmx(), "-Xmx6144m", "--memory-mb applied");
        eq(first(), PatchInstaller.agentArg(List.of("core", STD)), "--memory-mb with the launch option");
        expect(2, "install", "--non-interactive", "--modules", STD, "--memory-mb", "100");
        expect(2, "install", "--non-interactive", "--modules", STD, "--memory-mb", "abc");
        // --memory-mb 低於既有 -Xms（或認不得的初始堆積）：JVM 會拒絕啟動 → 7，設定檔不動
        fresh();
        String withXms = l.vanilla().replace(l.line("-Xmx3072m"), l.line("-Xms4096m") + l.line("-Xmx8192m"));
        Files.writeString(config, withXms);
        expect(7, "install", "--non-interactive", "--modules", STD, "--memory-mb", "3072");
        eq(Files.readString(config), withXms, l.configFileName() + " untouched when -Xms is larger");
        expect(0, "install", "--non-interactive", "--modules", STD, "--memory-mb", "4096");
        eq(xmx(), "-Xmx4096m", "--memory-mb equal to -Xms is fine");
        fresh();
        Files.writeString(config, l.vanilla().replace(l.line("-Xmx3072m"), l.line("-XX:InitialHeapSize=1g") + l.line("-Xmx3072m")));
        expect(7, "install", "--non-interactive", "--modules", STD, "--memory-mb", "8192");
        // Steam 換回原版設定檔後再跑 quick：補回參數，記憶體再問一次
        fresh();
        expectIn(0, "\nY\n", "quick", "--ram-gb", "32");
        Files.writeString(config, l.vanilla());
        expectIn(0, "\nY\n", "quick", "--ram-gb", "32");
        has("3072 → 8192 MB");
        eq(first(), PatchInstaller.agentArg(List.of("core", STD)), "quick restores the launch option");
        // 寫設定檔時中斷：記憶體也沒改，設定檔不指向不存在的 jar
        fresh();
        PatchInstaller.failAt = "config";
        expect(12, "install", "--non-interactive", "--modules", STD, "--memory-mb", "8192");
        PatchInstaller.failAt = null;
        noDanglingArg("install with memory interrupted at config");
        eq(xmx(), "-Xmx3072m", "memory untouched when the config write fails");

        // 主選單 [5] 調整記憶體上限：選單吞掉動作的錯誤、行程仍 0，錯誤看輸出的 (code N)
        fresh();
        expectIn(0, "0\n", "menu", "--ram-gb", "32");
        has("[5] Change the game memory limit (now 3072 MB, recommended 8192 MB)");
        expectIn(0, "0\n", "menu", "--ram-gb", "8");
        has("(now 3072 MB)");
        expectIn(0, "0\n", "menu", "--ram-gb", "32", "--lang", "zh");
        has("[5] 調整遊戲記憶體上限（目前 3072 MB，建議 8192 MB）");
        // 沒裝修補選 [1]：只改 -Xmx、不建 .mdc-patches；[3] 恢復後逐位元組回原版
        expectIn(0, "5\n1\nY\n\n0\n", "menu", "--ram-gb", "32");
        has("3072 → 8192 MB");
        eq(Files.readString(config), l.vanilla().replace("-Xmx3072m", "-Xmx8192m"), "menu [5] raised only -Xmx");
        eq(Files.exists(root.resolve(".mdc-patches")), false, "no .mdc-patches from the memory menu");
        expectIn(0, "5\n1\n\n0\n", "menu", "--ram-gb", "32");
        has("It is already 8192 MB");
        expectIn(0, "5\n3\nN\n\n0\n", "menu", "--ram-gb", "32");
        has("Cancelled");
        expectIn(0, "5\n3\nY\n\n0\n", "menu", "--ram-gb", "32");
        vanilla();
        noLeftovers();
        // 8 GB 沒有 [1]；在子選單或自訂處讀到 EOF：不寫
        expectIn(0, "5\n1\n0\n\n0\n", "menu", "--ram-gb", "8");
        has("Please enter: 0 / 2 / 3");
        expectIn(0, "5\n2\n", "menu", "--ram-gb", "32");
        vanilla();
        // 已裝修補：自己那行原位，state 不變；全部移除只留下 -Xmx
        expect(0, "install", "--non-interactive", "--modules", STD);
        byte[] stateBefore = Files.readAllBytes(root.resolve(PatchInstaller.STATE_REL));
        expectIn(0, "5\n1\nY\n\n0\n", "menu", "--ram-gb", "32");
        eq(first(), PatchInstaller.agentArg(List.of("core", STD)), "launch option kept by the memory menu");
        eq(xmx(), "-Xmx8192m", "memory menu with patches installed");
        eq(Arrays.equals(stateBefore, Files.readAllBytes(root.resolve(PatchInstaller.STATE_REL))), true, "state untouched by the memory menu");
        expect(0, "status");
        has("Active: yes");
        expect(0, "uninstall", "--non-interactive", "--all");
        eq(Files.readString(config), l.vanilla().replace("-Xmx3072m", "-Xmx8192m"), "removal keeps the menu's memory change");
        // [2] 自訂：格式、下限、RAM 上限重問；過半警告；偵測不到 RAM 不設上限；空行取消
        fresh();
        expectIn(0, "5\n2\nabc\n100\n8g\n40000\n10240\nY\n\n0\n", "menu", "--ram-gb", "32");
        has("cannot be larger than that");
        eq(out.contains("more than half"), false, "no warning below half");
        eq(xmx(), "-Xmx10240m", "custom value applied");
        expectIn(0, "5\n2\n12288\nY\n\n0\n", "menu", "--ram-gb", "16");
        has("more than half of this " + l.machineEn() + "'s RAM");
        eq(xmx(), "-Xmx12288m", "custom value above half applied");
        expectIn(0, "5\n2\n65536\nY\n\n0\n", "menu");
        eq(xmx(), "-Xmx65536m", "no upper bound without RAM size");
        expectIn(0, "5\n2\n\n\n0\n", "menu", "--ram-gb", "32");
        has("Cancelled");
        eq(xmx(), "-Xmx65536m", "empty custom value cancels");
        // -Xms：恢復預設被擋（7、設定檔不動）；自訂低於 -Xms 重問
        fresh();
        Files.writeString(config, withXms);
        expectIn(0, "5\n3\n\n0\n", "menu", "--ram-gb", "32");
        has("(code 7)");
        has("-Xms4096m");
        eq(Files.readString(config), withXms, "restore default blocked by -Xms");
        expectIn(0, "5\n2\n3500\n4096\nY\n\n0\n", "menu", "--ram-gb", "32");
        has("larger than 3500 MB");
        eq(xmx(), "-Xmx4096m", "custom value equal to -Xms");
        // 讀不懂的設定檔與認不得的 -Xmx：無法判斷、選 [5] 得 7
        fresh();
        Files.writeString(config, l.unreadable());
        expectIn(0, "5\n\n0\n", "menu", "--ram-gb", "32");
        has("now: unknown");
        has("(code 7)");
        Files.writeString(config, l.vanilla().replace("-Xmx3072m", "-Xmx3145728k"));
        expectIn(0, "5\n\n0\n", "menu", "--ram-gb", "32");
        has("(code 7)");
        // 寫入中斷 → 12、設定檔不動；持鎖 → 4
        fresh();
        PatchInstaller.failAt = "config";
        expectIn(0, "5\n1\nY\n\n0\n", "menu", "--ram-gb", "32");
        PatchInstaller.failAt = null;
        has("(code 12)");
        eq(Files.readString(config), l.vanilla(), l.configFileName() + " untouched when the memory write fails");
        try (FileChannel ch = FileChannel.open(root.resolve(".mdc-patches.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                FileLock lock = ch.lock()) {
            expectIn(0, "5\n\n0\n", "menu", "--ram-gb", "32");
            has("(code 4)");
        }
        expectIn(0, "5\n1\nY\n\n0\n", "menu", "--ram-gb", "32");
        eq(xmx(), "-Xmx8192m", "memory menu works after the failed write");
        noLeftovers();

        // 修補檔被變造：不刪；換回包內那份就能刪
        fresh();
        expect(0, "install", "--non-interactive", "--modules", STD);
        Path agent = root.resolve(PatchInstaller.AGENT_REL);
        Files.write(agent, new byte[] {7, 7});
        expect(8, "uninstall", "--non-interactive", "--all");
        expect(8, "install", "--non-interactive", "--modules", STD);
        expect(0, "status");
        has("PROBLEM");
        Files.copy(pkg.resolve(PatchInstaller.AGENT_NAME), agent, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        expect(0, "uninstall", "--non-interactive", "--all");
        vanilla();

        // 中斷在各步驟：重跑收斂，暫存檔被清
        for (String step : List.of("jar", "state", "config")) {
            fresh();
            PatchInstaller.failAt = step;
            expect(12, "install", "--non-interactive", "--modules", STD);
            noDanglingArg("install interrupted at " + step);
            PatchInstaller.failAt = null;
            if (!step.equals("jar")) {
                expect(0, "status");
                if (step.equals("config")) has("Installed but not active");
            }
            expect(0, "install", "--non-interactive", "--modules", STD);
            eq(first(), PatchInstaller.agentArg(List.of("core", STD)), "converged after " + step);
            noLeftovers();
            PatchInstaller.failAt = step;
            expect(12, "uninstall", "--non-interactive", "--all");
            noDanglingArg("uninstall interrupted at " + step);
            PatchInstaller.failAt = null;
            expect(0, "uninstall", "--non-interactive", "--all");
            vanilla();
            noLeftovers();
        }

        // Steam 換回原版設定檔：status 說沒啟用；部分移除不替玩家加回；重裝補回；全部移除不碰設定檔
        fresh();
        expect(0, "install", "--non-interactive", "--modules", "profiler," + STD);
        Files.writeString(config, l.vanilla());
        expect(0, "status");
        has("Installed but not active");
        expect(0, "uninstall", "--non-interactive", "--modules", "profiler");
        eq(Files.readString(config), l.vanilla(), "partial uninstall keeps vanilla " + l.configFileName());
        expect(0, "install", "--non-interactive", "--modules", STD);
        eq(first(), PatchInstaller.agentArg(List.of("core", STD)), "reinstall restores option");
        Files.writeString(config, l.vanilla());
        expect(0, "uninstall", "--non-interactive", "--all");
        vanilla();

        // 沒有紀錄但設定檔有自家參數：status 提醒、全部移除拿掉
        fresh();
        Files.writeString(config, l.vanilla().replace(l.line("-Xmx3072m"),
                l.line("-javaagent:.mdc-patches/MinidoracatClientPatches.jar=modules=core") + l.line("-Xmx3072m")));
        expect(0, "status");
        has("no install record");
        expect(0, "uninstall", "--non-interactive", "--all");
        vanilla();

        // 自家參數兩條（含絕對路徑）＋別人的 agent：裝完自家剩一條在最前，別人的保留並列出；全部移除回到玩家的版本
        fresh();
        String user = l.vanilla().replace(l.line("-Xmx3072m"),
                l.line("-javaagent:/x/y/.mdc-patches/MinidoracatClientPatches.jar=modules=core")
                        + l.line("-javaagent:/opt/other.jar")
                        + l.line("-javaagent:.mdc-patches/MinidoracatClientPatches.jar=modules=core,profiler")
                        + l.line("-Xmx3072m"));
        Files.writeString(config, user);
        expect(0, "install", "--non-interactive", "--modules", STD);
        has("other Java agents");
        List<String> opts = l.parse(Files.readAllBytes(config)).options;
        eq(opts.get(0), PatchInstaller.agentArg(List.of("core", STD)), "ours first");
        eq(opts.stream().filter(PatchInstaller::isOurArg).count(), 1L, "duplicates collapsed");
        eq(opts.contains("-javaagent:/opt/other.jar"), true, "other agent kept");
        expect(0, "uninstall", "--non-interactive", "--all");
        eq(Files.readString(config), l.vanilla().replace(l.line("-Xmx3072m"), l.line("-javaagent:/opt/other.jar") + l.line("-Xmx3072m")),
                "uninstall keeps the other agent and drops ours");

        // CRLF、LF、空白縮排、BOM：往返逐位元組
        for (String variant : List.of("crlf", "lf", "spaces", "bom")) {
            fresh();
            byte[] orig = switch (variant) {
                case "crlf" -> l.vanilla().replace("\r\n", "\n").replace("\n", "\r\n").getBytes(StandardCharsets.UTF_8);
                case "lf" -> l.vanilla().replace("\r\n", "\n").getBytes(StandardCharsets.UTF_8);
                case "spaces" -> l.vanilla().replace("\t", "    ").getBytes(StandardCharsets.UTF_8);
                default -> concat(new byte[] {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF}, l.vanilla().getBytes(StandardCharsets.UTF_8));
            };
            Files.write(config, orig);
            expect(0, "install", "--non-interactive", "--modules", STD);
            eq(first(), PatchInstaller.agentArg(List.of("core", STD)), variant + " install");
            if (variant.equals("crlf")) eq(new String(Files.readAllBytes(config), StandardCharsets.UTF_8).replace("\r\n", "").contains("\n"), false, "crlf kept");
            expect(0, "uninstall", "--non-interactive", "--all");
            eq(Arrays.equals(Files.readAllBytes(config), orig), true, variant + " round trip");
            // 加上記憶體調整：移除後只差那個數字
            expect(0, "install", "--non-interactive", "--modules", STD, "--memory-mb", "8192");
            expect(0, "uninstall", "--non-interactive", "--all");
            eq(Arrays.equals(Files.readAllBytes(config), new String(orig, StandardCharsets.UTF_8).replace("-Xmx3072m", "-Xmx8192m").getBytes(StandardCharsets.UTF_8)), true,
                    variant + " round trip with memory");
        }

        // state 記的修補檔位置不對 → 7，不寫任何東西
        fresh();
        expect(0, "install", "--non-interactive", "--modules", STD);
        Path statePath = root.resolve(PatchInstaller.STATE_REL);
        Files.writeString(statePath, Files.readString(statePath).replace(PatchInstaller.AGENT_REL, ".mdc-patches/other.jar"));
        byte[] configBefore = Files.readAllBytes(config);
        expect(7, "install", "--non-interactive", "--modules", LOW);
        eq(Arrays.equals(configBefore, Files.readAllBytes(config)), true, l.configFileName() + " untouched on bad state path");

        // 另一個管理器持鎖 → 4
        fresh();
        expect(0, "install", "--non-interactive", "--modules", STD);
        try (FileChannel ch = FileChannel.open(root.resolve(".mdc-patches.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                FileLock lock = ch.lock()) {
            expect(4, "uninstall", "--non-interactive", "--all");
        }
        expect(0, "uninstall", "--non-interactive", "--all");
        vanilla();

        // .mdc-patches 是符號連結 → 7（建不了就略過）
        fresh();
        Path elsewhere = Files.createDirectories(work.resolve("elsewhere"));
        try {
            Files.createSymbolicLink(root.resolve(".mdc-patches"), elsewhere);
            expect(7, "install", "--non-interactive", "--modules", STD);
            Files.delete(root.resolve(".mdc-patches"));
        } catch (UnsupportedOperationException | IOException e) {
            System.out.println("SKIP symlink case (" + l.name() + "): " + e);
        }

        // 設定檔的 POSIX 權限保留（只在 POSIX 檔案系統）
        if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            fresh();
            Files.setPosixFilePermissions(config, PosixFilePermissions.fromString("rwxr-xr-x"));
            expect(0, "install", "--non-interactive", "--modules", STD);
            eq(PosixFilePermissions.toString(Files.getPosixFilePermissions(config)), "rwxr-xr-x", l.configFileName() + " mode kept");
            expect(0, "uninstall", "--non-interactive", "--all");
            eq(PosixFilePermissions.toString(Files.getPosixFilePermissions(config)), "rwxr-xr-x", l.configFileName() + " mode kept after uninstall");
        } else {
            System.out.println("SKIP posix permission case (" + l.name() + ")");
        }

        // 上層資料夾也接受；不是遊戲 → 3
        fresh();
        expect(0, "status", "--parent-dir-mode");
        eq(run(new String[] {"status", l.argFlag(), work.resolve("nothing").toString(), "--package-dir", pkg.toString()}, ""), 3, "not a game");
    }

    static void macOnly(Layout mac) throws Exception {
        layout = mac;
        macProcessRule();

        // 啟動器前提不符（WorkingDirectory）時主選單 [5] 仍可改
        fresh();
        String otherWd = VANILLA_PLIST.replace("$APP_ROOT/Contents/Java</string>", "$APP_ROOT/Contents</string>");
        Files.writeString(config, otherWd);
        expectIn(0, "5\n1\nY\n\n0\n", "menu", "--ram-gb", "32");
        eq(Files.readString(config), otherWd.replace("-Xmx3072m", "-Xmx8192m"), "memory menu skips the agent preconditions");

        // 不可編輯的 plist：安裝 7；全部移除時文字裡有自家參數 → 7，沒有就照常刪檔
        for (String bad : List.of(
                VANILLA_PLIST.replace("<dict>", "<dict>\n<!-- c -->"),
                VANILLA_PLIST.replace("\t<array>\n\t\t<string>-Djava", "\t<array><string>-Djava"),
                VANILLA_PLIST.replace("\t\t<string>-Xmx3072m</string>\n", "\t\t<integer>1</integer>\n"),
                VANILLA_PLIST.replace("<key>JVMOptions</key>", "<key>JVMOptions</key><key>JVMOptions</key>"),
                VANILLA_PLIST.replaceAll("(?s)\t<key>JVMOptions</key>.*?</array>\n", "\t<key>JVMOptions</key>\n\t<array/>\n"),
                "bplist00\u0000\u00ff")) {
            fresh();
            Files.write(config, bad.getBytes(bad.startsWith("bplist") ? StandardCharsets.ISO_8859_1 : StandardCharsets.UTF_8));
            byte[] before = Files.readAllBytes(config);
            expect(7, "install", "--non-interactive", "--modules", STD);
            eq(Arrays.equals(before, Files.readAllBytes(config)), true, "not touched");
        }
        fresh();
        String commented = VANILLA_PLIST.replace("<dict>", "<dict>\n<!-- c -->");
        Files.writeString(config, commented);
        Files.createDirectories(root.resolve(".mdc-patches"));
        Files.writeString(root.resolve(".mdc-patches/x.txt"), "x");
        expect(0, "uninstall", "--non-interactive", "--all");
        has("still has files");
        Files.writeString(config, commented.replace("\t\t<string>-Xmx3072m</string>\n", "\t\t<string>-javaagent:.mdc-patches/MinidoracatClientPatches.jar=modules=core</string>\n\t\t<string>-Xmx3072m</string>\n"));
        expect(7, "uninstall", "--non-interactive", "--all");
        // binary plist 讀不出文字：全部移除不得刪 jar 而留下啟動參數
        fresh();
        expect(0, "install", "--non-interactive", "--modules", STD);
        Files.write(config, "bplist00\u0000\u00ff".getBytes(StandardCharsets.ISO_8859_1));
        expect(7, "uninstall", "--non-interactive", "--all");
        eq(Files.isRegularFile(root.resolve(PatchInstaller.AGENT_REL)), true, "jar kept when plist unreadable");
        expect(0, "status");
        has("cannot tell whether active");

        // 啟動器前提不符
        fresh();
        Files.writeString(config, VANILLA_PLIST.replace("$APP_ROOT/Contents/Java</string>", "$APP_ROOT/Contents</string>"));
        expect(7, "install", "--non-interactive", "--modules", STD);
        Files.writeString(config, VANILLA_PLIST.replace("<key>JVMArguments</key>", "<key>JVMClassPath</key>\n\t<string>x</string>\n\t<key>JVMArguments</key>"));
        expect(7, "install", "--non-interactive", "--modules", STD);
        Files.writeString(config, VANILLA_PLIST);
        Files.write(root.resolve("aaa.jar"), new byte[] {1});
        expect(7, "install", "--non-interactive", "--modules", STD);
        Files.delete(root.resolve("aaa.jar"));
        expect(0, "install", "--non-interactive", "--modules", STD);
    }

    // ------------------------------------------------------------------ fixtures
    static void fresh() throws IOException {
        if (Files.exists(work)) {
            try (Stream<Path> s = Files.walk(work)) {
                for (Path p : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
            }
        }
        LayoutPaths lp = layout.setup(work);
        target = lp.target();
        parent = lp.parent();
        root = lp.root();
        config = lp.config();
        writeJar(root.resolve("projectzomboid.jar"), "zombie/iso/IsoChunk.class", "zombie/vehicles/BaseVehicle.class", "zombie/core/Core.class");
        pkg = work.resolve("pkg dir");
        Files.createDirectories(pkg);
        byte[] agent = "fake agent jar".getBytes(StandardCharsets.UTF_8);
        Files.write(pkg.resolve(PatchInstaller.AGENT_NAME), agent);
        String jarSha = PatchInstaller.sha256(root.resolve("projectzomboid.jar"));
        Files.writeString(pkg.resolve("manifest.json"), """
                {"schemaVersion": 2, "gameVersion": "42.22.2", "packageVersion": "9.9.9", "jarSha256": "%s",
                 "agent": {"source": "MinidoracatClientPatches.jar", "sha256": "%s"},
                 "modules": [
                  {"id": "core", "name": "核心", "nameEn": "Core", "version": "c1", "requires": [], "patchedClasses": ["zombie/core/Core"]},
                  {"id": "profiler", "name": "P", "nameEn": "P", "version": "p1", "requires": ["core"], "patchedClasses": ["se/krka/kahlua/integration/LuaCaller"]},
                  {"id": "client-fixes-standard", "name": "S", "nameEn": "S", "version": "s1", "requires": ["core"], "exclusiveGroup": "client-fixes",
                   "patchedClasses": ["zombie/iso/IsoChunk", "zombie/vehicles/BaseVehicle"]},
                  {"id": "client-fixes-lowmem", "name": "L", "nameEn": "L", "version": "l1", "requires": ["core"], "exclusiveGroup": "client-fixes",
                   "patchedClasses": ["zombie/iso/IsoChunk", "zombie/vehicles/BaseVehicle"]},
                  {"id": "client-fixes-compat", "name": "C", "nameEn": "C", "version": "x1", "requires": ["core"], "exclusiveGroup": "client-fixes",
                   "patchedClasses": ["zombie/vehicles/BaseVehicle"]}
                 ]}
                """.formatted(jarSha, PatchInstaller.sha256(agent)));
    }

    /** 放 PZ_Optimization agent 形態的檔案：agent jar＋pzopt/overrides/ 底下的 cls.class（內容 1 byte）。 */
    static void pzopt(String cls) throws IOException {
        Path agent = root.resolve("pzopt/agent/pzopt-agent.jar"), over = root.resolve("pzopt/overrides/" + cls + ".class");
        Files.createDirectories(agent.getParent());
        Files.createDirectories(over.getParent());
        Files.write(agent, new byte[] {1});
        Files.write(over, new byte[] {1});
    }

    static void writeJar(Path jar, String... entries) throws IOException {
        try (ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(jar))) {
            for (String e : entries) {
                z.putNextEntry(new ZipEntry(e));
                z.write(e.getBytes(StandardCharsets.UTF_8));
                z.closeEntry();
            }
        }
    }

    static int run(String[] args, String input) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int code = PatchInstaller.run(args, new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)), new PrintStream(b, true, StandardCharsets.UTF_8));
        out = b.toString(StandardCharsets.UTF_8);
        return code;
    }

    static void expectIn(int code, String input, String... args) {
        String[] full = Arrays.copyOf(args, args.length + 4);
        boolean parentDir = Arrays.asList(args).contains("--parent-dir-mode");
        if (parentDir) full = Arrays.stream(args).filter(a -> !a.equals("--parent-dir-mode")).toArray(n -> new String[n + 4]);
        int n = parentDir ? args.length - 1 : args.length;
        full[n] = layout.argFlag();
        full[n + 1] = (parentDir ? parent : target).toString();
        full[n + 2] = "--package-dir";
        full[n + 3] = pkg.toString();
        if (!Arrays.asList(full).contains("--lang")) {
            full = Arrays.copyOf(full, full.length + 2);
            full[full.length - 2] = "--lang";
            full[full.length - 1] = "en";
        }
        int got = run(full, input);
        if (got != code) throw new AssertionError("exit " + got + " != " + code + " for " + Arrays.toString(args) + "\n" + out);
        checks++;
    }

    static void expect(int code, String... args) {
        expectIn(code, "", args);
    }

    static void has(String text) {
        if (!out.contains(text)) throw new AssertionError("output lacks \"" + text + "\":\n" + out);
        checks++;
    }

    static void eq(Object a, Object b, String what) {
        if (!a.equals(b)) throw new AssertionError(what + ": " + a + " != " + b + "\n" + out);
        checks++;
    }

    static Map<String, Object> state() throws IOException {
        return Json.obj(Json.parse(Files.readString(root.resolve(PatchInstaller.STATE_REL))), "state");
    }

    static String first() throws IOException {
        LaunchConfig p = layout.parse(Files.readAllBytes(config));
        if (p.problem != null) throw new AssertionError(layout.configFileName() + " problem: " + p.problem);
        return p.options.get(0);
    }

    static String xmx() throws IOException {
        List<String> o = layout.parse(Files.readAllBytes(config)).options;
        return o.get(PatchInstaller.xmxIndex(o));
    }

    static void vanilla() throws IOException {
        eq(Files.readString(config), layout.vanilla(), layout.configFileName() + " back to vanilla bytes");
        eq(Files.exists(root.resolve(".mdc-patches")), false, ".mdc-patches removed");
        eq(Files.exists(root.resolve(".mdc-patches.lock")), false, "lock file removed");
    }

    /** 不做 journal 的安全論證：任何中斷點上，設定檔有本包參數時 jar 一定在。 */
    static void noDanglingArg(String where) throws IOException {
        if (new String(Files.readAllBytes(config), StandardCharsets.UTF_8).contains(PatchInstaller.AGENT_NAME)) {
            eq(Files.isRegularFile(root.resolve(PatchInstaller.AGENT_REL)), true, layout.configFileName() + " points at an existing jar (" + where + ")");
        }
    }

    static void noLeftovers() {
        for (Path p : List.of(config.resolveSibling(config.getFileName() + ".mdc-new"), root.resolve(PatchInstaller.AGENT_REL + ".mdc-new"), root.resolve(PatchInstaller.STATE_REL + ".mdc-new"))) {
            eq(Files.exists(p), false, "leftover " + p.getFileName());
        }
    }

    static byte[] concat(byte[] a, byte[] b) {
        byte[] r = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }

    // ------------------------------------------------------------------ units
    static void jsonUnit() {
        String text = "{\"a\": [1, 2.5, true, null, \"x\\\"\\u00e9\\n\"], \"b\": {}}";
        Object v = Json.parse(text);
        eq(Json.parse(Json.write(v)), v, "json round trip");
        eq(((List<?>) Json.obj(v, "v").get("a")).get(4), "x\"é\n", "json escapes");
        for (String bad : List.of("{", "{\"a\":1,}", "[1 2]", "{\"a\":1}x", "{\"a\":1,\"a\":2}", "\"\\q\"", "[".repeat(100) + "]".repeat(100))) {
            try {
                Json.parse(bad);
                throw new AssertionError("accepted bad JSON " + bad);
            } catch (IllegalArgumentException expected) {
                checks++;
            }
        }
    }

    static void macProcessRule() {
        Path a = Path.of("/Users/x/Steam/ProjectZomboid/Project Zomboid.app");
        eq(MacPlatform.isGameProcess(a + "/Contents/MacOS/JavaAppLauncher", "", a), true, "launcher");
        eq(MacPlatform.isGameProcess(a + "/Contents/PlugIns/jre-aarch64/Contents/Home/bin/java", "", a), true, "game JRE");
        eq(MacPlatform.isGameProcess("/usr/bin/java", "java -cp x zombie.network.GameServer", a), true, "server cmdline");
        eq(MacPlatform.isGameProcess("/usr/bin/java", "java zombie.gameStates.MainScreenState", a), true, "client cmdline");
        eq(MacPlatform.isGameProcess("/Applications/Safari.app/Contents/MacOS/Safari", "Safari", a), false, "other app");
        eq(MacPlatform.isGameProcess("", "", a), false, "unknown");
    }

    static void launcherJsonRoundTrip() {
        String arg = PatchInstaller.agentArg(List.of("core", STD));
        String crlf = VANILLA_JSON.replace("\n", "\r\n");
        String noTrailing = VANILLA_JSON.stripTrailing();
        List<Map.Entry<String, String>> shapes = List.of(
                Map.entry("crlf", crlf),
                Map.entry("lf", VANILLA_JSON),
                Map.entry("bom", "\uFEFF" + crlf),
                Map.entry("spaces", VANILLA_JSON.replace("\t", "    ")),
                Map.entry("sed", VANILLA_JSON.replace("\"vmArgs\": [", "\"vmArgs\": [\"-javaagent:pzopt/agent/pzopt-agent.jar\",")),
                Map.entry("python-dump", noTrailing),
                Map.entry("compact", "{\"mainClass\":\"x\",\"classpath\":[\".\",\"projectzomboid.jar\"],\"vmArgs\":[\"-Xmx3072m\",\"-XX:+UseZGC\"]}"),
                Map.entry("empty", "{\"classpath\":[\".\"],\"vmArgs\":[]}"),
                Map.entry("empty-ws", "{\n\t\"vmArgs\": [\n\t],\n\t\"classpath\": []\n}\n"),
                Map.entry("escapes", VANILLA_JSON.replace("\"-Xmx3072m\",", "\"-Dx=\\\"a b\\\"\",\n\t\t\"-Dp=C:\\\\x\\u00e9\",\n\t\t\"-D名=值\",\n\t\t\"-Xmx3072m\",")),
                Map.entry("duplicates-and-last", VANILLA_JSON
                        .replace("\t\t\"-Xmx3072m\",\n", "\t\t\"-javaagent:/x/.mdc-patches/MinidoracatClientPatches.jar=modules=core\",\n\t\t\"-javaagent:/opt/other.jar\",\n\t\t\"-Xmx3072m\",\n")
                        .replace("\t\t\"-XX:-OmitStackTraceInFastThrow\"\n", "\t\t\"-XX:-OmitStackTraceInFastThrow\",\n\t\t\"-javaagent:.mdc-patches/MinidoracatClientPatches.jar=modules=core,profiler\"\n")),
                Map.entry("only-ours", "{\"vmArgs\": [\n\t\"-javaagent:.mdc-patches/MinidoracatClientPatches.jar=modules=core\"\n]}")
        );
        for (Map.Entry<String, String> e : shapes) {
            String name = e.getKey(), orig = e.getValue();
            byte[] origBytes = orig.getBytes(StandardCharsets.UTF_8);
            LauncherJson p = LauncherJson.parse(origBytes);
            eq(String.valueOf(p.problem), "null", name + " parse");
            byte[] installed = p.edit(PatchInstaller::isOurArg, arg);
            LauncherJson q = LauncherJson.parse(installed);
            eq(String.valueOf(q.problem), "null", name + " reparse");
            eq(q.options.get(0), arg, name + " ours first");
            eq(q.options.subList(1, q.options.size()), p.options.stream().filter(a -> !PatchInstaller.isOurArg(a)).toList(), name + " others kept");
            byte[] removed = q.edit(PatchInstaller::isOurArg, null);
            byte[] expectedRemoved = p.options.stream().anyMatch(PatchInstaller::isOurArg)
                    ? p.encode(p.strip(PatchInstaller::isOurArg))
                    : origBytes;
            eq(Arrays.equals(removed, expectedRemoved), true, name + " byte round trip");
            eq(String.valueOf(LauncherJson.parse(installed).edit(PatchInstaller::isOurArg, arg)), "null", name + " idempotent");
            int xi = q.options.indexOf("-Xmx3072m");
            if (xi >= 0) {
                byte[] mem = q.replace(xi, "-Xmx8192m");
                byte[] removedMem = LauncherJson.parse(mem).edit(PatchInstaller::isOurArg, null);
                byte[] expectedRemovedMem = new String(expectedRemoved, StandardCharsets.UTF_8)
                        .replace("-Xmx3072m", "-Xmx8192m").getBytes(StandardCharsets.UTF_8);
                eq(Arrays.equals(removedMem, expectedRemovedMem), true, name + " removal keeps only -Xmx");
                eq(Arrays.equals(LauncherJson.parse(mem).replace(xi, "-Xmx3072m"), installed), true, name + " restore default");
            }
        }
        String dup = shapes.get(10).getValue();
        eq(LauncherJson.parse(dup.getBytes(StandardCharsets.UTF_8)).strip(PatchInstaller::isOurArg),
                VANILLA_JSON.replace("\t\t\"-Xmx3072m\",\n", "\t\t\"-javaagent:/opt/other.jar\",\n\t\t\"-Xmx3072m\",\n"),
                "strip leaves the player's file without ours");
        for (String bad : List.of("{\"vmArgs\": [1]}", "{\"vmArgs\": \"x\"}", "{\"a\": {\"vmArgs\": [\"x\"]}}", "{\"vmArgs\": [\"a\"]", "[]", "{\"\\u0076mArgs\": [\"a\"]}")) {
            LauncherJson p = LauncherJson.parse(bad.getBytes(StandardCharsets.UTF_8));
            eq(p.problem != null, true, "rejects " + bad);
        }
        eq(LauncherJson.parse(new byte[] {(byte) 0xFF, (byte) 0xFE}).problem != null, true, "rejects invalid UTF-8");
    }

    /** otherInstall：null＝不該被問（被問就失敗），否則回傳它。 */
    static boolean linuxRule(String exe, String cmdline, Path r, Path real, Boolean other) {
        return LinuxPlatform.isGameProcess(exe, cmdline, r, real, () -> {
            if (other == null) throw new AssertionError("otherInstall asked: " + exe + " | " + cmdline);
            return other;
        });
    }

    static void linuxProcessRule() throws IOException {
        Path r = Path.of("/home/player/.local/share/Steam/steamapps/common/ProjectZomboid/projectzomboid");
        String serverCmd = "java -cp x zombie.network.GameServer";
        String otherLauncher = "/other/Steam/ProjectZomboid/projectzomboid/ProjectZomboid64";
        eq(linuxRule(r + "/ProjectZomboid64", "", r, r, null), true, "native launcher");
        eq(linuxRule(r + "/jre64/bin/java", "", r, r, null), true, "game JRE");
        eq(linuxRule(r + "/jre64/bin/java", "jre64/bin/java -cp projectzomboid.jar zombie/network/GameServer", r, r, null), true, "bundled start-server.sh");
        eq(linuxRule("/real/pz/jre64/bin/java", "", r, Path.of("/real/pz"), null), true, "game JRE under the real path");
        eq(linuxRule(otherLauncher, "", r, r, true), false, "launcher of another install");
        eq(linuxRule(otherLauncher, "", r, r, false), true, "PZ launcher whose install is unknown");
        eq(linuxRule("/usr/bin/java", serverCmd, r, r, true), false, "server cmdline from another install");
        eq(linuxRule("/usr/bin/java", serverCmd, r, r, false), true, "server cmdline");
        eq(linuxRule("/usr/bin/java", "java zombie.gameStates.MainScreenState", r, r, false), true, "client cmdline");
        eq(linuxRule("", "bash zombie.network.GameServer", r, r, false), true, "cmdline without a readable executable");
        eq(linuxRule("/usr/bin/java", "java -version", r, r, null), false, "system java");
        eq(linuxRule(r + "2/jre64/bin/java", "", r, r, null), false, "sibling dir prefix");
        eq(linuxRule("/other/pz/jre64/bin/java", "java zombie/network/GameServer", r, r, null), false, "slash main class outside the game folder");
        eq(linuxRule("", "", r, r, null), false, "unknown");

        eq(LinuxPlatform.otherUser(Optional.of("root"), Optional.of("player")), true, "process of another user");
        eq(LinuxPlatform.otherUser(Optional.of("player"), Optional.of("player")), false, "own process");
        eq(LinuxPlatform.otherUser(Optional.empty(), Optional.of("player")), false, "owner unknown");
        eq(LinuxPlatform.otherUser(Optional.of("root"), Optional.empty()), false, "own user unknown");

        // 工作目錄是另一份安裝（客戶端，或專用伺服器的 java/）才算別份；這份遊戲那顆（含 hardlink）、沒有 jar、讀不到都不算
        Path base = work.resolve("other-install");
        Path ours = Files.createDirectories(base.resolve("ours"));
        Path ourJar = ours.resolve("projectzomboid.jar");
        Files.write(ourJar, new byte[] {1});
        Path client = Files.createDirectories(base.resolve("client"));
        Files.write(client.resolve("projectzomboid.jar"), new byte[] {1});
        Path server = base.resolve("server");
        Files.createDirectories(server.resolve("java"));
        Files.write(server.resolve("java/projectzomboid.jar"), new byte[] {1});
        Path empty = Files.createDirectories(base.resolve("empty"));
        eq(LinuxPlatform.otherInstall(client, ourJar), true, "another client install");
        eq(LinuxPlatform.otherInstall(server, ourJar), true, "another dedicated server");
        eq(LinuxPlatform.otherInstall(ours, ourJar), false, "this install");
        eq(LinuxPlatform.otherInstall(empty, ourJar), false, "folder without a jar");
        eq(LinuxPlatform.otherInstall(base.resolve("missing"), ourJar), false, "folder that cannot be read");
        eq(LinuxPlatform.otherInstall(client, base.resolve("missing.jar")), false, "own jar missing");
        Path hardlink = Files.createDirectories(base.resolve("hardlink"));
        try {
            Files.deleteIfExists(hardlink.resolve("projectzomboid.jar"));
            Files.createLink(hardlink.resolve("projectzomboid.jar"), ourJar);
            eq(LinuxPlatform.otherInstall(hardlink, ourJar), false, "hard link of this install's jar");
        } catch (UnsupportedOperationException | IOException e) {
            System.out.println("SKIP hard link case (linux process rule): " + e);
        }
    }

    static void linuxResolve(Layout linux, Layout mac) throws Exception {
        layout = linux;
        fresh();
        expect(0, "status");
        expect(0, "status", "--parent-dir-mode");

        // Proton/Windows 版面（只有 ProjectZomboid64.exe）→ 3，含 Proton 與操作提示
        fresh();
        Files.delete(root.resolve("ProjectZomboid64"));
        Files.write(root.resolve("ProjectZomboid64.exe"), new byte[] {1});
        expect(3, "status");
        has("Proton");
        has("Compatibility");
        expect(3, "status", "--lang", "zh");
        has("Proton");
        has("相容性");
        // 若同時有原生檔（ProjectZomboid64），原生優先
        Files.write(root.resolve("ProjectZomboid64"), new byte[] {1});
        expect(0, "status");

        // 缺 ProjectZomboid64.json 或缺 ProjectZomboid64 → 3
        fresh();
        Files.delete(config);
        expect(3, "status");
        fresh();
        Files.delete(root.resolve("ProjectZomboid64"));
        expect(3, "status");

        // --app 與 --game-dir 互斥，缺兩者 → 2
        fresh();
        LayoutPaths macPaths = mac.setup(work.resolve("mac-side"));
        eq(run(new String[] {"status", "--app", macPaths.target().toString(), "--game-dir", target.toString(), "--package-dir", pkg.toString()}, ""),
                2, "--app and --game-dir together");
        eq(run(new String[] {"status", "--package-dir", pkg.toString()}, ""), 2, "neither --app nor --game-dir");
        eq(run(new String[] {"status", "--app", "", "--game-dir", target.toString(), "--package-dir", pkg.toString()}, ""), 2, "empty --app still counts as given");
        eq(run(new String[] {"status", "--game-dir", " ", "--package-dir", pkg.toString()}, ""), 2, "blank --game-dir");
        // 每個 --memory-mb 都檢查，而且在找遊戲資料夾之前
        expect(2, "install", "--non-interactive", "--modules", STD, "--memory-mb", "abc", "--memory-mb", "6144");
        eq(run(new String[] {"status", "--game-dir", work.resolve("no-such-game").toString(), "--memory-mb", "abc"}, ""), 2, "bad --memory-mb before the game folder is checked");

        // 記憶體詢問使用 Windows 的「可能不夠用」文案，不用 Mac 實證句
        fresh();
        expectIn(0, "N\nY\n", "quick", "--ram-gb", "32", "--lang", "en");
        has("may not be enough");
        eq(out.contains("a few minutes after joining"), false, "no Mac OOM wording in EN");
        fresh();
        expectIn(0, "N\nY\n", "quick", "--ram-gb", "32", "--lang", "zh");
        has("可能不夠用");
        eq(out.contains("連線幾分鐘後會閃退"), false, "no Mac OOM wording in ZH");
    }

    static void linuxGate(Layout linux) throws Exception {
        layout = linux;

        // classpath 有 pzopt/aot/pzopt.jar → 7 含 AOT 訊息；主選單 [5] 照常可用並警告 PZ_Optimization
        fresh();
        String aot = VANILLA_JSON.replace("\t\t\".\",\n\t\t\"projectzomboid.jar\"", "\t\t\"pzopt/aot/pzopt.jar\"");
        Files.writeString(config, aot);
        expect(7, "install", "--non-interactive", "--modules", STD);
        has("pzopt/aot/pzopt.jar");
        has("Warm-start cache");
        expect(7, "install", "--non-interactive", "--modules", STD, "--lang", "zh");
        has("AOT");
        expectIn(0, "5\n1\nY\n\n0\n", "menu", "--ram-gb", "32");
        has("PZ_Optimization was detected");
        eq(Files.readString(config), aot.replace("-Xmx3072m", "-Xmx8192m"), "menu [5] works even when AOT blocks install");

        // 頂層有 -Dpzopt.* → 主選單 [5] 也警告 PZ_Optimization
        fresh();
        Files.writeString(config, VANILLA_JSON.replace("\"-Xmx3072m\",", "\"-Dpzopt.gcHeap=auto\",\n\t\t\"-Xmx3072m\","));
        expectIn(0, "5\n0\n0\n", "menu", "--ram-gb", "32");
        has("PZ_Optimization was detected");

        // agent 形態的 pzopt（-javaagent 含 pzopt-agent.jar，或遊戲資料夾有 pzopt/agent/pzopt-agent.jar）→ 主選單 [5] 也警告 PZ_Optimization
        fresh();
        Files.writeString(config, VANILLA_JSON.replace("\"-Xmx3072m\",", "\"-javaagent:pzopt/agent/pzopt-agent.jar\",\n\t\t\"-Xmx3072m\","));
        expectIn(0, "5\n0\n0\n", "menu", "--ram-gb", "32");
        has("PZ_Optimization was detected");
        fresh();
        Path pzAgent = root.resolve("pzopt/agent/pzopt-agent.jar");
        Files.createDirectories(pzAgent.getParent());
        Files.write(pzAgent, new byte[] {1});
        expectIn(0, "5\n0\n0\n", "menu", "--ram-gb", "32");
        has("PZ_Optimization was detected");
        expectIn(0, "5\n0\n0\n", "menu", "--ram-gb", "32", "--lang", "zh");
        has("偵測到 PZ_Optimization");

        // projectzomboid.jar 前有別的 jar、缺少 projectzomboid.jar、缺少 classpath → 7
        fresh();
        Files.writeString(config, VANILLA_JSON.replace("\t\t\".\",\n", "\t\t\"other.jar\",\n"));
        expect(7, "install", "--non-interactive", "--modules", STD);
        Files.writeString(config, VANILLA_JSON.replace("\t\t\".\",\n\t\t\"projectzomboid.jar\"", "\t\t\".\""));
        expect(7, "install", "--non-interactive", "--modules", STD);
        Files.writeString(config, VANILLA_JSON.replace("\t\"classpath\": [\n\t\t\".\",\n\t\t\"projectzomboid.jar\"\n\t],\n", ""));
        expect(7, "install", "--non-interactive", "--modules", STD);

        // root 裡有 pzexe.jar 不擋安裝
        fresh();
        Files.write(root.resolve("pzexe.jar"), new byte[] {1});
        expect(0, "install", "--non-interactive", "--modules", STD);

        // projectzomboid.jar 是符號連結 → 7（遊戲裡的修補只認真正的檔案）；Steam 根是符號連結時行程偵測也認得實體路徑（建不了就略過）
        fresh();
        Path jarLink = root.resolve("projectzomboid.jar");
        Path realJar = work.resolve("real-projectzomboid.jar");
        Files.move(jarLink, realJar);
        try {
            Files.createSymbolicLink(jarLink, realJar);
            expect(7, "install", "--non-interactive", "--modules", STD);
            has("symbolic link");
            Files.delete(jarLink);
            Files.move(realJar, jarLink);
            Path rootLink = work.resolve("steam-link");
            Files.createSymbolicLink(rootLink, root);
            LinuxPlatform viaLink = LinuxPlatform.resolve(rootLink.toString(), false);
            eq(linuxRule(root.toRealPath().resolve("jre64/bin/java").toString(), "java -jar other.jar", viaLink.gameRoot(), viaLink.realRoot, null), true, "process under the real path of a linked game folder");
            Files.delete(rootLink);
        } catch (UnsupportedOperationException | IOException e) {
            System.out.println("SKIP symlink case (linux jar/root): " + e);
            if (!Files.exists(jarLink, java.nio.file.LinkOption.NOFOLLOW_LINKS)) Files.move(realJar, jarLink);
        }

        // 全部移除遇到不可編輯的 json：文字含自家 jar 名 → 7；不含 → 照常清檔
        fresh();
        Files.writeString(config, "{bad");
        Files.createDirectories(root.resolve(".mdc-patches"));
        Files.writeString(root.resolve(".mdc-patches/x.txt"), "x");
        expect(0, "uninstall", "--non-interactive", "--all");
        has("still has files");
        Files.writeString(config, "{bad MinidoracatClientPatches.jar");
        expect(7, "uninstall", "--non-interactive", "--all");

        fresh();
        expect(0, "install", "--non-interactive", "--modules", STD);
        Files.write(config, new byte[] {(byte) 0xFF, (byte) 0xFE});
        expect(7, "uninstall", "--non-interactive", "--all");
        eq(Files.isRegularFile(root.resolve(PatchInstaller.AGENT_REL)), true, "jar kept when json invalid UTF-8");
        expect(0, "status");
        has("cannot tell whether active");

        // 尾端無換行的檔案（python json.dump 形態）：安裝再全部移除逐位元組回到原檔
        fresh();
        byte[] noTrail = VANILLA_JSON.stripTrailing().getBytes(StandardCharsets.UTF_8);
        Files.write(config, noTrail);
        expect(0, "install", "--non-interactive", "--modules", STD);
        expect(0, "uninstall", "--non-interactive", "--all");
        eq(Arrays.equals(Files.readAllBytes(config), noTrail), true, "no trailing newline round trip");
    }

    static void linuxElsewhere(Layout linux) throws Exception {
        layout = linux;

        // 巢狀區段有 -Xmx → 安裝不問、--memory-mb 回 7、主選單 [5] 說明原因
        fresh();
        String nestedXmx = NESTED_JSON.replace("\"-XX:+UseZGC\"", "\"-Xmx4096m\"");
        Files.writeString(config, nestedXmx);
        expectIn(0, "Y\n", "quick", "--ram-gb", "32");
        eq(out.contains("Raise it?"), false, "no memory question when nested -Xmx exists");
        eq(first(), PatchInstaller.agentArg(List.of("core", STD)), "installed with nested -Xmx");
        eq(xmx(), "-Xmx3072m", "top-level -Xmx kept");
        expect(7, "install", "--non-interactive", "--modules", STD, "--memory-mb", "8192");
        expectIn(0, "5\n\n0\n", "menu", "--ram-gb", "32");
        has("now: unknown");
        has("(code 7)");
        has("Another section of ProjectZomboid64.json");
        expectIn(0, "5\n\n0\n", "menu", "--ram-gb", "32", "--lang", "zh");
        has("其他區段");

        // 巢狀區段有 -javaagent → install 與 status 都提示其他 Java agent
        fresh();
        Files.writeString(config, NESTED_JSON.replace("\"-XX:+UseZGC\"", "\"-javaagent:/opt/nested.jar\""));
        expect(0, "install", "--non-interactive", "--modules", STD);
        has("other Java agents");
        has("/opt/nested.jar");
        expect(0, "status");
        has("other Java agents");
        has("/opt/nested.jar");

        // 巢狀區段有 -Xms → 擋調低於它，並允許等於它
        fresh();
        String nestedXms = NESTED_JSON.replace("\"-Xmx3072m\"", "\"-Xmx8192m\"").replace("\"-XX:+UseZGC\"", "\"-Xms4096m\"");
        Files.writeString(config, nestedXms);
        expect(7, "install", "--non-interactive", "--modules", STD, "--memory-mb", "3072");
        has("-Xms4096m");
        eq(Files.readString(config), nestedXms, "json untouched when nested -Xms is larger");
        expectIn(0, "5\n3\n\n0\n", "menu", "--ram-gb", "32");
        has("(code 7)");
        has("-Xms4096m");
        eq(Files.readString(config), nestedXms, "restore default blocked by nested -Xms");
        expect(0, "install", "--non-interactive", "--modules", STD, "--memory-mb", "4096");
        eq(xmx(), "-Xmx4096m", "--memory-mb equal to nested -Xms allowed");

        // 巢狀區段有 -Xms 大於建議值 → 安裝時不問（調了也開不起來）
        fresh();
        Files.writeString(config, NESTED_JSON.replace("\"-XX:+UseZGC\"", "\"-Xms8g\""));
        expectIn(0, "Y\n", "quick", "--ram-gb", "16");
        eq(out.contains("Raise it?"), false, "no memory question when nested -Xms is larger than the recommendation");
        eq(xmx(), "-Xmx3072m", "top-level -Xmx kept with nested -Xms8g");

        // 巢狀區段有自家那一條 → 安裝、移除都 7，jar／json 不動；status 提示
        fresh();
        Files.writeString(config, NESTED_JSON);
        expect(0, "install", "--non-interactive", "--modules", STD);
        String nestedOurs = Files.readString(config).replace("\"-XX:+UseZGC\"", "\"" + PatchInstaller.agentArg(List.of("core", STD)) + "\"");
        Files.writeString(config, nestedOurs);
        expect(7, "uninstall", "--non-interactive", "--all");
        has("another section");
        eq(Files.isRegularFile(root.resolve(PatchInstaller.AGENT_REL)), true, "jar kept when a nested section has our option");
        eq(Files.readString(config), nestedOurs, "json untouched when a nested section has our option");
        expect(7, "uninstall", "--non-interactive", "--modules", STD);
        expect(7, "install", "--non-interactive", "--modules", STD);
        expect(0, "status");
        has("another section");
        fresh();
        Files.writeString(config, NESTED_JSON.replace("\"-XX:+UseZGC\"", "\"" + PatchInstaller.agentArg(List.of("core", STD)) + "\""));
        expect(7, "install", "--non-interactive", "--modules", STD);

        // 不可編輯的 json 把 key 與 jar 名寫成 \\u 跳脫：原文找不到 jar 名，解碼後仍是自家參數 → 全部移除 7、jar 保留
        fresh();
        expect(0, "install", "--non-interactive", "--modules", STD);
        Files.writeString(config, Files.readString(config).replace("\"vmArgs\"", "\"\\u0076mArgs\"").replace(PatchInstaller.AGENT_NAME, "\\u004d" + PatchInstaller.AGENT_NAME.substring(1)));
        expect(7, "uninstall", "--non-interactive", "--all");
        eq(Files.isRegularFile(root.resolve(PatchInstaller.AGENT_REL)), true, "jar kept when the unreadable json has an escaped launch option");
    }

    static void manualInstallTakeover(Layout linux) throws Exception {
        layout = linux;

        // 照 docs/client.md#linux 手動 jq 步驟做出來的產物：status 正常、可直接全部移除回原版，也可由安裝器接管升級／換變體
        fresh();
        Path dir = Files.createDirectories(root.resolve(PatchInstaller.DIR_REL));
        Files.copy(pkg.resolve(PatchInstaller.AGENT_NAME), root.resolve(PatchInstaller.AGENT_REL));
        String jarSha = PatchInstaller.sha256(root.resolve("projectzomboid.jar"));
        String agentSha = PatchInstaller.sha256(pkg.resolve(PatchInstaller.AGENT_NAME));
        String manualState = """
                {
                  "schemaVersion": 2,
                  "packageVersion": "9.9.9",
                  "jarSha256": "%s",
                  "agent": {
                    "path": ".mdc-patches/MinidoracatClientPatches.jar",
                    "sha256": "%s"
                  },
                  "modules": [
                    {
                      "id": "core",
                      "name": "核心",
                      "version": "c1",
                      "requires": []
                    },
                    {
                      "id": "client-fixes-standard",
                      "name": "S",
                      "version": "s1",
                      "requires": ["core"]
                    }
                  ]
                }
                """.formatted(jarSha, agentSha);
        Files.writeString(dir.resolve("state.json"), manualState);
        // 照 docs/client.md#linux：在頂層 vmArgs 最前面另起一行（真檔是 CRLF，手動加的那行跟著用 CRLF）
        String manualJson = LINUX_JSON.replace("\r\n\t\"vmArgs\": [\r\n", "\r\n\t\"vmArgs\": [\r\n\t\t\"-javaagent:.mdc-patches/MinidoracatClientPatches.jar=modules=core,client-fixes-standard\",\r\n");
        Files.writeString(config, manualJson);

        expect(0, "status");
        has("Active: yes");
        has("— OK");
        expect(0, "uninstall", "--non-interactive", "--all");
        vanilla();

        // 再建一次手動安裝，由安裝器接管切換成 lowmem 後再全部移除
        Files.createDirectories(dir);
        Files.copy(pkg.resolve(PatchInstaller.AGENT_NAME), root.resolve(PatchInstaller.AGENT_REL));
        Files.writeString(dir.resolve("state.json"), manualState);
        Files.writeString(config, manualJson);
        expect(0, "install", "--non-interactive", "--modules", LOW);
        eq(List.of("core", LOW), PatchInstaller.moduleIds(state()), "installer takes over manual install");
        eq(first(), PatchInstaller.agentArg(List.of("core", LOW)), "manual install option replaced");
        expect(0, "uninstall", "--non-interactive", "--all");
        vanilla();
    }
}
