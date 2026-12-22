package zombie.mdc;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.OutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;

import zombie.ZomboidFileSystem;
import zombie.characters.Role;
import zombie.characters.Roles;
import zombie.commands.CommandBase;
import zombie.core.raknet.UdpConnection;
import zombie.debug.DebugLog;
import zombie.debug.DebugType;
import zombie.debug.LogSeverity;
import zombie.network.CoopSlave;
import zombie.network.GameServer;

import static zombie.mdc.ProfilerTestSupport.*;

/**
 * 伺服器分析器測試變體的 mdcprofile 指令：走手術後的真 GameServer.handleServerCommand。
 * variant＝變體 class 在 classpath 前面；vanilla＝只有 jar 原版（負對照：同一句指令是 Unknown command）；
 * lowdisk＝可用空間門檻調到最大，start 被拒、不開錄；logthrow＝DebugLog 一寫就丟例外，回覆仍是實際結果，
 * 指令出錯轉成回覆，OutOfMemoryError 照常外拋。
 */
public final class MdcProfileCommandTest {
    private static Method handle;

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        handle = GameServer.class.getDeclaredMethod("handleServerCommand", String.class, UdpConnection.class);
        handle.setAccessible(true);
        Field admin = Roles.class.getDeclaredField("defaultForAdmin");
        admin.setAccessible(true);
        admin.set(null, new Role("admin"));
        GameServer.server = true;
        GameServer.mainThread = Thread.currentThread();
        if (mode.equals("vanilla")) {
            // classpath 沒有變體 class：不碰採樣器
            require(call("mdcprofile status", null).equals("Unknown command mdcprofile status"),
                    "vanilla should not know mdcprofile");
            System.out.println("PASS mdcprofile vanilla: jar 原版回 Unknown command（負對照）");
            return;
        }
        Path cache = cache();
        try {
            switch (mode) {
                case "lowdisk" -> {
                    String reply = call("mdcprofile start 5", null);
                    require(reply.contains("ok=false code=\"low-disk\"") && !MdcProfiler.isRecording(), "low disk start: " + reply);
                    System.out.println("PASS mdcprofile lowdisk: " + reply);
                }
                case "variant" -> variant();
                case "logthrow" -> logThrow();
                default -> throw new IllegalArgumentException(mode);
            }
        } finally {
            closeLogFile();   // DebugLog 開到 All 時在暫存快取目錄開了 log 檔：Windows 要先關才刪得掉
            clean(cache);
        }
    }

    private static void closeLogFile() throws Exception {
        Field fileLogger = DebugLog.class.getDeclaredField("logFileLogger");
        fileLogger.setAccessible(true);
        if (fileLogger.get(DebugLog.getInstance()) instanceof zombie.core.logger.ZLogger opened) opened.close();
    }

    private static void variant() throws Exception {
        // build 以 -Dmdc.profileCommand.minFreeBytes=1 跑 variant：旗標不能把門檻降到 1 GiB 以下
        require(MdcProfileCommand.MIN_FREE_BYTES == 1L << 30, "free-space floor: " + MdcProfileCommand.MIN_FREE_BYTES);
        // handleServerCommand 以 getConstructors()[0] 建構
        require(MdcProfileCommand.class.getConstructors().length == 1, "exactly one public constructor");
        // 改道只認 mdcprofile 整個字；其他指令照原版查表
        require(MdcProfileCommand.findCommandCls("MDCPROFILE status") == MdcProfileCommand.class, "case-insensitive name");
        require(MdcProfileCommand.findCommandCls("mdcprofilex") == null && CommandBase.findCommandCls("mdcprofilex") == null,
                "mdcprofilex must not match");
        Class<?> players = CommandBase.findCommandCls("players");
        require(players != null && MdcProfileCommand.findCommandCls("players") == players, "other commands use vanilla table");
        require(call("mdcprofilex", null).equals("Unknown command mdcprofilex"), "prefix collision");

        // 遊戲內（含 coop host 身分）：和原版逐字相同的 Unknown command，不開錄
        UdpConnection player = allocate(UdpConnection.class);
        player.setUserName("Tester-A");
        player.isCoopHost = true;
        String reply = call("mdcprofile start 5", player);
        require(reply.equals("Unknown command mdcprofile start 5") && !MdcProfiler.isRecording(), "in-game: " + reply);
        player.isCoopHost = false;
        Field role = UdpConnection.class.getDeclaredField("role");
        role.setAccessible(true);
        role.set(player, new Role("admin"));
        reply = call("mdcprofile status", player);
        require(reply.equals("Unknown command mdcprofile status"), "in-game admin: " + reply);

        // connection 為 null 但不在主執行緒（Discord 指令頻道走 GameServer.rcon）
        AtomicReference<Object> off = new AtomicReference<>();
        Thread discord = new Thread(() -> {
            try { off.set(GameServer.rcon("mdcprofile start 5")); } catch (Throwable t) { off.set(t); }
        }, "DiscordProbe");
        discord.start();
        discord.join();
        require("Unknown command mdcprofile start 5".equals(off.get()) && !MdcProfiler.isRecording(), "off-thread: " + off.get());

        // coop 子行程（CoopSlave 在）：主控台輸入可以來自 host 的 Lua，同樣拒絕
        CoopSlave.instance = allocate(CoopSlave.class);
        reply = call("mdcprofile start 5", null);
        CoopSlave.instance = null;
        require(reply.equals("Unknown command mdcprofile start 5") && !MdcProfiler.isRecording(), "coop: " + reply);

        // 主控台／RCON（主執行緒、connection null）
        for (String bad : new String[]{"mdcprofile", "mdcprofile bogus", "mdcprofile start", "mdcprofile start soon",
                "mdcprofile start 5 a b", "mdcprofile stop now", "mdcprofile status x"}) {
            reply = call(bad, null);
            require(reply.startsWith("Usage: mdcprofile start") && !MdcProfiler.isRecording(), bad + ": " + reply);
        }
        reply = call("mdcprofile start 0", null);
        require(reply.contains("ok=false code=\"invalid-duration\"") && !MdcProfiler.isRecording(), "zero seconds: " + reply);
        reply = call("mdcprofile status", null);
        require(reply.contains("state=\"idle\"") && reply.contains("rejected=4") && !reply.contains("rows"), "idle status: " + reply);

        LuaContext lua = context();
        var closure = lua.compile("/mods/Probe Mod/42/media/lua/server/leakcheck_probe.lua", "return true");
        reply = call("mdcprofile start 30 \"Probe Mod\"", null);
        require(reply.contains("ok=true code=\"started\"") && reply.contains("filter=\"Probe Mod\"") && reply.contains("startMs=")
                && MdcProfiler.isRecording(), "start: " + reply);
        lua.call(closure);
        reply = call("mdcprofile start 30", null);
        require(reply.contains("code=\"already-recording\""), "second start: " + reply);
        reply = call("MDCPROFILE status", null);
        // 有樣本時回覆也只有狀態：來源只進本機錄製檔
        require(reply.contains("state=\"recording\"") && reply.contains("remainingSeconds=") && !reply.contains("leakcheck_probe"),
                "recording status: " + reply);
        reply = call("mdcprofile stop", null);
        require(reply.contains("code=\"stopped\"") && reply.contains("outputDir=") && !MdcProfiler.isRecording()
                && !reply.contains("leakcheck_probe"), "stop: " + reply);
        Path output = output();
        await(() -> !"saving".equals(snapshot().get("state")), "capture export");
        var meta = metadata(output);
        require(meta.getString("side").equals("server") && meta.getInt("schemaVersion") == 1 && meta.getBoolean("complete"),
                "server capture metadata: " + meta);
        // 伺服器沒有幀掛點：三個欄位整組不出現，不能是零幀
        require(!meta.has("frames") && !meta.has("frameSeconds") && !meta.has("stalls") && !snapshot().containsKey("frames"),
                "a server capture reported frames: " + meta);
        require(Files.readString(output.resolve("summary.csv")).contains("leakcheck_probe"), "capture lost the sampled source");
        reply = call("mdcprofile stop", null);
        require(reply.contains("code=\"already-stopped\""), "idle stop: " + reply);

        // 不是專服（GameServer.server=false）也拒絕；拒絕記錄每次開服只寫前 20 筆，之後只計數
        DebugType.General.setLogSeverity(LogSeverity.All);
        ByteArrayOutputStream log = new ByteArrayOutputStream();
        DebugLog.getInstance().setStdOut(log);
        GameServer.server = false;
        reply = call("mdcprofile start 5", null);
        GameServer.server = true;
        require(reply.equals("Unknown command mdcprofile start 5") && !MdcProfiler.isRecording(), "not a server: " + reply);
        for (int i = 6; i <= 22; i++) call("mdcprofile status", player);
        String logged = log.toString(java.nio.charset.StandardCharsets.UTF_8);
        require(logged.contains("rejected #5 thread=") && logged.contains("rejected #20 player=")
                && logged.contains("further rejections are only counted") && !logged.contains("rejected #21"), "reject log limit: " + logged);
        reply = call("mdcprofile status", null);
        require(reply.contains("rejected=22"), "rejected total: " + reply);
        System.out.println("PASS mdcprofile variant: 主控台／RCON 開錄、狀態、停止；遊戲內、coop host、非主執行緒、coop 子行程、非專服回原版 Unknown command 且不開錄；用法錯誤不開錄；拒絕記錄只寫前 20 筆");
    }

    private static void logThrow() throws Exception {
        DebugType.General.setLogSeverity(LogSeverity.All);
        DebugLog.getInstance().setStdOut(new OutputStream() {
            @Override
            public void write(int b) { throw new IllegalStateException("mdcprofile logthrow"); }

            @Override
            public void write(byte[] b, int off, int len) { throw new IllegalStateException("mdcprofile logthrow"); }
        });
        Throwable self = null;
        try {
            DebugLog.log("[MdcProfileCommandTest] self-check");
        } catch (Throwable t) {
            self = t;
        }
        require(self instanceof IllegalStateException, "logthrow self-check: " + self);
        String reply = call("mdcprofile start 30", null);
        require(reply.contains("ok=true code=\"started\"") && MdcProfiler.isRecording(), "start with failing log: " + reply);
        reply = call("mdcprofile stop", null);
        require(reply.contains("code=\"stopped\"") && !MdcProfiler.isRecording(), "stop with failing log: " + reply);
        await(() -> !"saving".equals(snapshot().get("state")), "capture export");
        UdpConnection player = allocate(UdpConnection.class);
        player.setUserName("Tester-A");
        player.isCoopHost = true;   // 原版以預設管理員身分建構指令（allocate 出來的連線沒有 role）
        reply = call("mdcprofile start 5", player);
        require(reply.equals("Unknown command mdcprofile start 5") && !MdcProfiler.isRecording(), "reject with failing log: " + reply);

        // 指令本身出錯：一般例外轉成回覆，VirtualMachineError 照常外拋（快取目錄的 getPath 是 run() 裡第一個碰到的原版呼叫）
        Field cacheDir = ZomboidFileSystem.class.getDeclaredField("cacheDir");
        cacheDir.setAccessible(true);
        Object realDir = cacheDir.get(ZomboidFileSystem.instance);
        try {
            cacheDir.set(ZomboidFileSystem.instance, new File("probe") {
                @Override
                public String getPath() { throw new IllegalStateException("probe failure"); }
            });
            reply = call("mdcprofile start 5", null);
            require(reply.equals("mdcprofile failed: IllegalStateException: probe failure") && !MdcProfiler.isRecording(),
                    "command failure becomes a reply: " + reply);
            cacheDir.set(ZomboidFileSystem.instance, new File("probe") {
                @Override
                public String getPath() { throw new OutOfMemoryError("probe oom"); }
            });
            require(callThrows("mdcprofile start 5", null) instanceof OutOfMemoryError, "OutOfMemoryError in the command must propagate");
        } finally {
            cacheDir.set(ZomboidFileSystem.instance, realDir);
        }

        // log 拋 OutOfMemoryError：記錄的 catch 不能吞掉，成功回覆與拒絕兩條路都照常外拋
        DebugLog.getInstance().setStdOut(new OutputStream() {
            @Override
            public void write(int b) { throw new OutOfMemoryError("mdcprofile logthrow"); }

            @Override
            public void write(byte[] b, int off, int len) { throw new OutOfMemoryError("mdcprofile logthrow"); }
        });
        self = null;
        try {
            DebugLog.log("[MdcProfileCommandTest] self-check oom");
        } catch (Throwable t) {
            self = t;
        }
        require(self instanceof OutOfMemoryError, "logthrow OOM self-check: " + self);
        require(callThrows("mdcprofile status", null) instanceof OutOfMemoryError, "OutOfMemoryError from the reply log must propagate");
        require(callThrows("mdcprofile status", player) instanceof OutOfMemoryError, "OutOfMemoryError from the reject log must propagate");
        System.out.println("PASS mdcprofile logthrow: log 寫不出去時 start／stop 照樣生效並回實際結果，被拒仍回原版那句；指令出錯轉成回覆；OutOfMemoryError 從指令、回覆記錄與拒絕記錄都照常外拋");
    }

    private static Throwable callThrows(String input, UdpConnection connection) throws Exception {
        try {
            return new AssertionError("no throw: " + call(input, connection));
        } catch (InvocationTargetException e) {
            return e.getCause();
        }
    }

    private static String call(String input, UdpConnection connection) throws Exception {
        return (String) handle.invoke(null, input, connection);
    }

    @SuppressWarnings("unchecked")
    private static <T> T allocate(Class<T> type) throws Exception {
        Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        return (T) ((sun.misc.Unsafe) f.get(null)).allocateInstance(type);
    }
}
