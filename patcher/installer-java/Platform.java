import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/**
 * 平台抽象（由命令列參數決定，不看 os.name）；這裡只放不用翻譯的名稱，句子各平台用自己的 nix.mac.／nix.linux. 鍵。
 */
interface Platform {
    record Nouns(String configName, String optionsName, String enterKey, String patchDirLabel) {}

    Path gamePath();

    Path gameRoot();

    Path configPath();

    List<Path> writeProbeDirs();

    LaunchConfig parseConfig(byte[] bytes);

    void checkInstallGate(LaunchConfig config, Msg msg, String restoreHint) throws IOException;

    boolean isGameProcess(long pid, ProcessHandle.Info info);

    PatchInstaller.Fail writeFail(IOException e, Msg msg);

    int vanillaMemoryMb();

    Nouns nouns();

    default String noXmxDetail(LaunchConfig config, Msg msg) {
        return null;
    }

    default List<String> memoryWarnings(LaunchConfig config, Msg msg) {
        return List.of();
    }
}
