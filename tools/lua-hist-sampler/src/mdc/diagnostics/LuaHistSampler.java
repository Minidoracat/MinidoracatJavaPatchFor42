package mdc.diagnostics;

import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.LockSupport;

/**
 * 唯讀 Lua 取樣器（直方圖版，2026-09-28）：以 0.2 ms 週期讀主 Lua 協程的呼叫框架，
 * 依「最外層框架（事件 callback 本身）」與「最內層框架（正在執行的函式）」的 Prototype 累計樣本數。
 * 只讀欄位、不呼叫任何遊戲方法、不寫任何遊戲狀態；結束時寫一份 TSV 後執行緒結束。
 * 參數：{@code output|seconds}，output 必須是不存在的絕對路徑；秒數 1..900；
 * {@code <output>.stop} 出現即提前停止。
 */
public final class LuaHistSampler {
    private static final long PERIOD_NS = 200_000L;

    public static void agentmain(String args, Instrumentation inst) throws Exception {
        String[] parts = args.split("\\|");
        Path out = Path.of(parts[0]);
        long seconds = Long.parseLong(parts[1]);
        if (!out.isAbsolute() || Files.exists(out)) {
            throw new IllegalArgumentException("output must be new and absolute");
        }
        if (seconds < 1 || seconds > 900) {
            throw new IllegalArgumentException("duration 1..900s");
        }
        Class<?> luaManager = find(inst, "zombie.Lua.LuaManager");
        Class<?> eventManager = find(inst, "zombie.Lua.LuaEventManager");
        Class<?> coroutine = find(inst, "se.krka.kahlua.vm.Coroutine");
        Class<?> callFrame = find(inst, "se.krka.kahlua.vm.LuaCallFrame");
        Class<?> closure = find(inst, "se.krka.kahlua.vm.LuaClosure");
        Class<?> prototype = find(inst, "se.krka.kahlua.vm.Prototype");
        Field threadF = luaManager.getField("thread");
        Object thread = threadF.get(null);
        Field coF = thread.getClass().getField("currentCoroutine");
        Field stackF = coroutine.getDeclaredField("callFrameStack");
        Field topF = coroutine.getDeclaredField("callFrameTop");
        stackF.setAccessible(true);
        topF.setAccessible(true);
        Field closureF = callFrame.getField("closure");
        Field protoF = closure.getField("prototype");
        Field fileF = prototype.getField("filename");
        Field nameF = prototype.getField("name");
        Field linesF = prototype.getField("lines");
        Field mapF = eventManager.getDeclaredField("EventMap");
        mapF.setAccessible(true);
        // 事件 callback 對照：prototype → "Event#slot,..."（附著當下的快照；之後才註冊的只以檔名呈現）。
        Map<Object, String> slots = new IdentityHashMap<>();
        for (Map.Entry<?, ?> e : new ArrayList<>(((Map<?, ?>) mapF.get(null)).entrySet())) {
            Object event = e.getValue();
            List<?> cbs = new ArrayList<>((List<?>) event.getClass().getField("callbacks").get(event));
            for (int i = 0; i < cbs.size(); i++) {
                Object proto = protoF.get(cbs.get(i));
                slots.merge(proto, e.getKey() + "#" + (i + 1), (a, b) -> a + "," + b);
            }
        }
        Thread t = new Thread(() -> {
            try {
                run(out, seconds, thread, coF, stackF, topF, closureF, protoF, fileF, nameF, linesF, slots);
            } catch (Throwable th) {
                System.err.println("[MdcLuaHistSampler] failed: " + th);
            }
        }, "MdcLuaHistSampler");
        t.setDaemon(true);
        t.start();
        System.err.println("[MdcLuaHistSampler] started seconds=" + seconds + " out=" + out);
    }

    private static void run(Path out, long seconds, Object thread, Field coF, Field stackF, Field topF,
            Field closureF, Field protoF, Field fileF, Field nameF, Field linesF, Map<Object, String> slots)
            throws Exception {
        Map<Object, long[]> root = new IdentityHashMap<>();
        Map<Object, long[]> leaf = new IdentityHashMap<>();
        long samples = 0;
        long noLua = 0;
        long javaRoot = 0;
        long torn = 0;
        Path stop = out.resolveSibling(out.getFileName() + ".stop");
        Instant started = Instant.now();
        long deadline = System.nanoTime() + seconds * 1_000_000_000L;
        long nextStopCheck = 0L;
        boolean stopped = false;
        while (System.nanoTime() < deadline) {
            LockSupport.parkNanos(PERIOD_NS);
            samples++;
            long now = System.nanoTime();
            if (now >= nextStopCheck) {
                nextStopCheck = now + 500_000_000L;
                if (Files.exists(stop)) {
                    stopped = true;
                    break;
                }
            }
            try {
                Object co = coF.get(thread);
                if (co == null) {
                    noLua++;
                    continue;
                }
                int top = topF.getInt(co);
                Object[] stack = (Object[]) stackF.get(co);
                if (top <= 0 || stack == null || top > stack.length) {
                    noLua++;
                    continue;
                }
                Object f0 = stack[0];
                Object fTop = stack[top - 1];
                Object c0 = f0 == null ? null : closureF.get(f0);
                if (c0 == null) {
                    javaRoot++;
                    continue;
                }
                count(root, protoF.get(c0));
                Object cTop = fTop == null ? null : closureF.get(fTop);
                if (cTop != null) {
                    count(leaf, protoF.get(cTop));
                }
            } catch (RuntimeException e) {
                torn++;
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append("SAMPLER\t").append(started).append('\t').append(Instant.now())
                .append("\tperiodNs=").append(PERIOD_NS).append("\tsamples=").append(samples)
                .append("\tnoLua=").append(noLua).append("\tjavaRoot=").append(javaRoot)
                .append("\ttorn=").append(torn).append("\tstopped=").append(stopped ? "stop-file" : "deadline")
                .append('\n');
        dump(sb, "ROOT", root, fileF, nameF, linesF, slots);
        dump(sb, "LEAF", leaf, fileF, nameF, linesF, slots);
        sb.append("END\n");
        Files.writeString(out, sb, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
    }

    private static void count(Map<Object, long[]> map, Object proto) {
        long[] c = map.get(proto);
        if (c == null) {
            map.put(proto, c = new long[1]);
        }
        c[0]++;
    }

    private static void dump(StringBuilder sb, String kind, Map<Object, long[]> map, Field fileF, Field nameF,
            Field linesF, Map<Object, String> slots) {
        List<Map.Entry<Object, long[]>> rows = new ArrayList<>(map.entrySet());
        rows.sort((a, b) -> Long.compare(b.getValue()[0], a.getValue()[0]));
        Map<String, Integer> seen = new HashMap<>();
        for (Map.Entry<Object, long[]> e : rows) {
            Object p = e.getKey();
            String file;
            String name;
            int line;
            try {
                file = String.valueOf(fileF.get(p));
                name = String.valueOf(nameF.get(p));
                int[] lines = (int[]) linesF.get(p);
                line = lines != null && lines.length > 0 ? lines[0] : -1;
            } catch (ReflectiveOperationException | RuntimeException ex) {
                file = "?";
                name = "?";
                line = -1;
            }
            String key = kind + file + line + name;
            if (seen.merge(key, 1, Integer::sum) > 1) {
                name = name + "~" + seen.get(key);
            }
            sb.append(kind).append('\t').append(e.getValue()[0]).append('\t').append(file).append('\t')
                    .append(line).append('\t').append(name).append('\t')
                    .append(slots.getOrDefault(p, "-")).append('\n');
        }
    }

    private static Class<?> find(Instrumentation inst, String name) {
        for (Class<?> c : inst.getAllLoadedClasses()) {
            if (c.getName().equals(name)) {
                return c;
            }
        }
        throw new IllegalStateException("class not loaded: " + name);
    }

    private LuaHistSampler() {}
}
