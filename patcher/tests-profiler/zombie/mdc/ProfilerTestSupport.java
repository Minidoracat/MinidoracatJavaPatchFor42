package zombie.mdc;

import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

import org.json.JSONObject;
import se.krka.kahlua.converter.KahluaConverterManager;
import se.krka.kahlua.integration.LuaCaller;
import se.krka.kahlua.j2se.J2SEPlatform;
import se.krka.kahlua.luaj.compiler.LuaCompiler;
import se.krka.kahlua.stdlib.BaseLib;
import se.krka.kahlua.stdlib.TableLib;
import se.krka.kahlua.vm.KahluaTable;
import se.krka.kahlua.vm.KahluaThread;
import se.krka.kahlua.vm.LuaClosure;
import zombie.Lua.KahluaNumberConverter;
import zombie.Lua.LuaManager;
import zombie.ZomboidFileSystem;

/** 使用真時鐘、真 JFR、真 Kahlua；不為測試改寫生產環境探測或 writer。 */
final class ProfilerTestSupport {
    private ProfilerTestSupport() {}

    static Path cache() throws Exception {
        Path root = Files.createTempDirectory("mdc-profiler-test-");
        ZomboidFileSystem.instance.setCacheDir(root.toString());
        return root;
    }

    static final class LuaContext {
        final KahluaTable env;
        final KahluaThread thread;
        final LuaCaller caller;
        LuaContext() {
            var platform = J2SEPlatform.getInstance();
            env = platform.newTable();
            env.rawset("_G", env);
            BaseLib.register(env);
            TableLib.register(platform, env);
            KahluaTable tables = (KahluaTable) env.rawget("table");
            env.rawset("ipairs", tables.rawget("ipairs"));
            env.rawset("pairs", tables.rawget("pairs"));
            var converters = new KahluaConverterManager();
            KahluaNumberConverter.install(converters);
            caller = new LuaCaller(converters);
            thread = new KahluaThread(System.out, platform, env);
            thread.debugOwnerThread = Thread.currentThread();
        }
        LuaClosure compile(String file, String text) throws Exception {
            return LuaCompiler.loadis(new StringReader(text), file, env, new se.krka.kahlua.vm.ChunkOrigin(file, file, null));
        }
        Object[] call(LuaClosure closure) { return caller.pcall(thread, closure, new Object[0]); }
    }

    static LuaContext context() {
        LuaContext result = new LuaContext();
        LuaManager.thread = result.thread;
        LuaManager.env = result.env;
        LuaManager.caller = result.caller;
        return result;
    }

    static void start(double seconds, String filter) {
        Map<String, Object> reply = MdcProfiler.start(seconds, filter);
        require(Boolean.TRUE.equals(reply.get("ok")), "capture start failed: " + reply);
    }
    static Map<String, Object> snapshot() { return MdcProfiler.snapshot(100); }
    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> rows() { return (List<Map<String, Object>>) snapshot().get("rows"); }
    static Map<String, Object> row(String suffix) {
        return rows().stream().filter(row -> row.get("file").toString().endsWith(suffix)).findFirst()
                .orElseThrow(() -> new AssertionError("missing source " + suffix + ": " + rows()));
    }
    static long number(Map<String, Object> row, String key) { return ((Number) row.get(key)).longValue(); }
    static double decimal(Map<String, Object> row, String key) { return ((Number) row.get(key)).doubleValue(); }
    /** 幾個毫秒數加減起來該相等時的容許差：每個都各自捨入到奈秒，一格不是整數奈秒的電腦上最多各差半奈秒。 */
    static double rounding(int numbers) { return numbers * 5e-7 + 1e-9; }
    /**
     * 和玩家端一樣，用暖好的時鐘。Java 讀得到處理器自己的計數器時，一格多半不是整數奈秒；建置腳本加旗標換成那種再跑一次。
     * 回 false＝這台電腦換不過去：印出來就好，不擋建置（換算本身 MdcProfilerBehaviorTest 每次都驗）。
     */
    static boolean warmClock() throws Exception {
        MdcProfiler.warmUp().join();
        double ns = field(Class.forName("zombie.mdc.MdcProfiler$Clock"), "NS").getDouble(null);
        if (!Boolean.getBoolean("mdc.fineTicks") || ns != Math.rint(ns)) return true;
        System.out.println("SKIP a clock with fractional ticks is NOT covered on this PC: one tick is " + ns + " ns");
        return false;
    }
    static Path output() { return Path.of(snapshot().get("outputDir").toString()); }
    static java.lang.reflect.Field field(Class<?> owner, String name) throws Exception {
        java.lang.reflect.Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }
    static void stop() throws Exception {
        MdcProfiler.stop();
        await(() -> !"saving".equals(snapshot().get("state")), "capture writer completion");
    }
    static JSONObject metadata(Path directory) throws Exception { return new JSONObject(Files.readString(directory.resolve("metadata.json"))); }
    // 期限只用來擋卡死，不是效能斷言：機器很忙時匯出超過 10 秒（建置機 CPU 100% 時實際發生過兩次）
    static void await(BooleanSupplier predicate, String what) throws Exception {
        long end = System.nanoTime() + 120_000_000_000L;
        while (!predicate.getAsBoolean() && System.nanoTime() < end) Thread.sleep(20);
        require(predicate.getAsBoolean(), "timeout waiting for " + what);
    }
    static void require(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
    static void clean(Path root) throws Exception {
        if (MdcProfiler.isRecording()) stop();
        await(() -> !"saving".equals(snapshot().get("state")), "final export");
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }
}
