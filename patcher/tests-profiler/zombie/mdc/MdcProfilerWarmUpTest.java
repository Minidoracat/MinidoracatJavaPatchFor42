package zombie.mdc;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import jdk.jfr.FlightRecorder;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordingFile;
import se.krka.kahlua.vm.LuaClosure;
import static zombie.mdc.ProfilerTestSupport.*;

/**
 * 第一次開錄、第一次停錄都不能再停住整個程式去改寫類別。改寫只發生在每個 JVM 的第一次，所以每種情況各開一個新的 JVM，
 * 從 JVM 自己的安全點紀錄數次數；沒先暖的那個是對照，證明這個數法真的看得到改寫。
 */
public final class MdcProfilerWarmUpTest {
    public static void main(String[] args) throws Exception {
        if (args.length == 2) {
            child(args[0], Path.of(args[1]));
            return;
        }
        // 數字＝叫了暖機之後隔幾毫秒就按下錄製；暖到一半開錄也要正常
        for (String mode : List.of("cold", "warm", "0", "20", "60", "120", "nodisk", "beside")) run(mode);
        System.out.println("PASS profiler warm-up: no class is rewritten by the first capture afterwards, the same check sees the rewrite without it, captures started 0/20/60/120 ms into the warm-up stay complete, an unusable temporary folder does not end the process, and another recording keeps its file");
    }

    private static void run(String mode) throws Exception {
        Path log = Files.createTempFile("mdc-warmup-", ".log");
        try {
            List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "--enable-native-access=ALL-UNNAMED", "-Xlog:safepoint=info:file=" + log.getFileName(),
                    "-cp", System.getProperty("java.class.path"), MdcProfilerWarmUpTest.class.getName(), mode, log.toString()));
            Process process = new ProcessBuilder(command).directory(log.getParent().toFile()).inheritIO().start();
            if (!process.waitFor(180, TimeUnit.SECONDS)) {
                process.destroyForcibly().waitFor();
                throw new AssertionError("warm-up case " + mode + " hung");
            }
            require(process.exitValue() == 0, "warm-up case " + mode + " failed");
        } finally { Files.deleteIfExists(log); }
    }

    /** 暫存資料夾開不了檔時，寫檔的錄製會讓 JFR 直接結束整個程式：暖機不能寫檔。 */
    private static void unusableRepository() throws Exception {
        Path folder = Files.createTempDirectory("mdc-warmup-");
        System.setProperty("java.io.tmpdir", folder.toString());
        FlightRecorder.getFlightRecorder(); // JFR 這時試過，資料夾還能用
        Files.delete(folder);
        Files.createFile(folder);
        try { MdcProfiler.warmUp().join(); } finally { Files.delete(folder); }
    }

    /** 別份錄製正寫著磁碟：暖機不能逼它換暫存檔，換不成一樣會結束整個程式。 */
    private static void besideAnotherRecording() throws Exception {
        Path folder = Files.createTempDirectory("mdc-warmup-");
        System.setProperty("java.io.tmpdir", folder.toString());
        try (Recording other = new Recording()) {
            other.start();
            List<Path> before = chunks(folder);
            MdcProfiler.warmUp().join();
            require(before.size() == 1 && chunks(folder).equals(before), "the warm-up made another recording switch files: " + before + " -> " + chunks(folder));
        } finally { clean(folder); }
    }

    private static List<Path> chunks(Path folder) throws Exception {
        try (var files = Files.walk(folder)) { return files.filter(f -> f.toString().endsWith(".jfr")).sorted().toList(); }
    }

    private static void child(String mode, Path log) throws Exception {
        if (mode.equals("nodisk")) {
            unusableRepository();
            return;
        }
        if (mode.equals("beside")) {
            besideAnotherRecording();
            return;
        }
        Path cache = cache();
        try {
            LuaContext lua = context();
            LuaClosure probe = lua.compile("/mods/Probe/42/media/lua/client/probe.lua", "return 1");
            Thread warming = mode.equals("cold") ? null : MdcProfiler.warmUp();
            if (mode.equals("warm")) warming.join();
            else if (warming != null) Thread.sleep(Long.parseLong(mode));
            long before = rewrites(log);
            capture(lua, probe);
            long first = rewrites(log) - before;
            if (warming != null) warming.join();
            long after = rewrites(log);
            capture(lua, probe);
            require(rewrites(log) == after, mode + ": a later capture rewrote classes again");
            if (mode.equals("cold")) require(first > 0, "the control saw no rewrite: this test cannot fail");
            if (mode.equals("warm")) require(before > 0 && first == 0, "the first capture rewrote classes " + first + " time(s) after a warm-up with " + before);
            // 便宜的時鐘要登記過事件才拿得到：暖好的有，沒暖的退回 nanoTime，兩種都要記得準（前面的 capture 都錄完整了）
            boolean cheap = field(Class.forName("zombie.mdc.MdcProfiler$Clock"), "TICKS").get(null) != null;
            if (mode.equals("cold") || mode.equals("warm")) require(cheap == mode.equals("warm"), mode + ": the cheap clock is " + (cheap ? "" : "not ") + "in use");
        } finally { clean(cache); }
    }

    private static void capture(LuaContext lua, LuaClosure probe) throws Exception {
        start(30, "Probe");
        lua.call(probe);
        Path directory = output();
        stop();
        var meta = metadata(directory);
        require(meta.getBoolean("complete") && number(row("probe.lua"), "calls") == 1
                && !"error".equals(meta.getString("engineStatus")), "the capture is not complete: " + meta);
        long totals = RecordingFile.readAllEvents(directory.resolve("capture.jfr")).stream()
                .filter(e -> e.getEventType().getName().equals("Minidoracat.LuaSourceAggregate")
                        && e.getString("captureId").equals(meta.getString("captureId")) && e.getLong("calls") == 1).count();
        require(totals == 1, "capture.jfr holds " + totals + " Lua totals for this capture");
    }

    private static long rewrites(Path log) throws Exception {
        try (var lines = Files.lines(log)) {
            return lines.filter(line -> line.contains("\"RedefineClasses\"") || line.contains("\"RetransformClasses\"")).count();
        }
    }
}
