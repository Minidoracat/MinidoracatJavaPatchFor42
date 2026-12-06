import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/**
 * 平台抽象（由命令列參數決定，不看 os.name）；中英文名詞用顯式欄位，不用字串替換表。
 */
interface Platform {
    record Nouns(
            String title,
            String configName,
            String optionsName,
            String enterKey,
            String thisMachineZh,
            String wholeMachineZh,
            String machineEn,
            String rootLabelZh,
            String rootLabelStartEn,
            String rootLabelInEn,
            String patchDirLabelZh,
            String patchDirLabelEn,
            String memoryLowReasonZh,
            String memoryLowReasonEn) {}

    Path gamePath();

    Path gameRoot();

    Path configPath();

    List<Path> writeProbeDirs();

    LaunchConfig parseConfig(byte[] bytes);

    void checkInstallGate(LaunchConfig config, boolean zh, String restoreHint) throws IOException;

    boolean isGameProcess(long pid, ProcessHandle.Info info);

    PatchInstaller.Fail writeFail(IOException e, boolean zh);

    int vanillaMemoryMb();

    Nouns nouns();

    default String noXmxDetail(LaunchConfig config, boolean zh) {
        return null;
    }

    default List<String> memoryWarnings(LaunchConfig config, boolean zh) {
        return List.of();
    }
}
