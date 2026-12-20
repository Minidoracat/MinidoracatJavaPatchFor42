package zombie.mdc;

import java.io.File;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import zombie.ZomboidFileSystem;
import zombie.characters.Role;
import zombie.commands.CommandBase;
import zombie.core.raknet.UdpConnection;
import zombie.debug.DebugLog;
import zombie.network.CoopSlave;
import zombie.network.GameServer;

/**
 * 伺服器分析器測試變體（build-server-profiler.ps1）的主控台／RCON 指令 {@code mdcprofile start <秒> [filter] | stop | status}。
 * GameServer.handleServerCommand 唯一的 CommandBase.findCommandCls 呼叫改道到 {@link #findCommandCls}；不進 HelpCommand 的清單。
 * 只有主控台與 RCON（connection 為 null、在主執行緒、不是 coop 子行程）可以執行；其他來源（遊戲內含 coop host、Discord 執行緒）
 * 拿到和原版逐字相同的 "Unknown command " + 輸入，伺服器 log 記一行。
 */
public final class MdcProfileCommand extends CommandBase {
    private static final Pattern NAME = Pattern.compile("^mdcprofile\\b", Pattern.CASE_INSENSITIVE);
    private static final String TAG = "[MinidoracatJavaPatch][Profiler] ";
    private static final String USAGE = "mdcprofile start <seconds 1-300> [filter] | stop | status";
    private static final int REJECT_LOG_LIMIT = 20;
    // 錄製檔每份最多 64 MB；磁碟快滿時不開錄。旗標只能調高門檻（給行為測試走拒絕路徑），不能低於 1 GiB
    static final long MIN_FREE_BYTES = Math.max(1L << 30, Long.getLong("mdc.profileCommand.minFreeBytes", 0L));
    private static final AtomicInteger REJECTED = new AtomicInteger();

    /** handleServerCommand 的改道目標：mdcprofile 開頭回本類，其餘照原版查表。 */
    public static Class<?> findCommandCls(String command) {
        if (command != null && NAME.matcher(command).find()) return MdcProfileCommand.class;
        return CommandBase.findCommandCls(command);
    }

    // handleServerCommand 以 getConstructors()[0] 建構：只能有這一個 public 建構子
    public MdcProfileCommand(String username, Role userRole, String command, UdpConnection connection) {
        super(username, userRole, command, connection);
    }

    @Override
    public String Execute() {
        if (!fromConsoleOrRcon()) return reject();
        String reply;
        try {
            reply = run();
        } catch (Throwable t) {
            // 主控台路徑只接 Exception；VirtualMachineError 以外的失敗（含其他 Error）都轉成回覆，VirtualMachineError 照常外拋
            if (t instanceof VirtualMachineError fatal) throw fatal;
            reply = "mdcprofile failed: " + clean(t.getClass().getSimpleName() + ": " + t.getMessage(), 200);
        }
        // 開錄或停止已經生效：log 寫不出去也要回實際結果
        try {
            DebugLog.log(TAG + reply);
        } catch (RuntimeException | LinkageError ignored) {
            // 只是記錄
        }
        return reply;
    }

    @Override
    protected String Command() {
        return null;
    }

    private boolean fromConsoleOrRcon() {
        return connection == null && GameServer.server && CoopSlave.instance == null
                && Thread.currentThread() == GameServer.mainThread;
    }

    private String reject() {
        String input = getCommand();
        int count = REJECTED.incrementAndGet();
        if (count <= REJECT_LOG_LIMIT) {
            // log 失敗也要回原版那句：被拒的來源不能從回覆看出指令存在
            try {
                String source = connection != null ? "player=" + clean(String.valueOf(connection.getUserName()), 64)
                        : "thread=" + clean(Thread.currentThread().getName(), 64);
                DebugLog.log(TAG + "rejected #" + count + " " + source + " input=" + clean(input, 80)
                        + (count == REJECT_LOG_LIMIT ? " (further rejections are only counted; see mdcprofile status)" : ""));
            } catch (RuntimeException | LinkageError ignored) {
                // 只是記錄
            }
        }
        return "Unknown command " + input;
    }

    private String run() {
        int argc = getCommandArgsCount();
        String sub = argc == 0 ? "" : getCommandArg(0).toLowerCase(java.util.Locale.ROOT);
        switch (sub) {
            case "start" -> {
                if (argc < 2 || argc > 3) return "Usage: " + USAGE;
                double seconds;
                try {
                    seconds = Double.parseDouble(getCommandArg(1));
                } catch (NumberFormatException e) {
                    return "Usage: " + USAGE;
                }
                long free = new File(ZomboidFileSystem.instance.getCacheDir()).getUsableSpace();
                if (free < MIN_FREE_BYTES) {
                    return "mdcprofile ok=false code=\"low-disk\" freeBytes=" + free + " minBytes=" + MIN_FREE_BYTES;
                }
                long begin = System.nanoTime();
                Map<String, Object> result = MdcProfiler.start(seconds, argc == 3 ? getCommandArg(2) : "");
                double startMs = (System.nanoTime() - begin) / 1_000_000d;
                return format(result, "ok", "code", "state", "captureId", "requestedSeconds", "filter", "error")
                        + " startMs=" + String.format(java.util.Locale.ROOT, "%.3f", startMs);
            }
            case "stop" -> {
                if (argc != 1) return "Usage: " + USAGE;
                return format(MdcProfiler.stop(), "ok", "code", "state", "captureId", "outputDir", "error");
            }
            case "status" -> {
                if (argc != 1) return "Usage: " + USAGE;
                // 只回狀態欄位：RCON 回覆會過網路，逐來源資料列只寫進伺服器本機的錄製檔
                return format(MdcProfiler.snapshot(1), "state", "observed", "captureId", "elapsedSeconds",
                        "remainingSeconds", "dropped", "error", "outputDir") + " rejected=" + REJECTED.get();
            }
            default -> {
                return "Usage: " + USAGE;
            }
        }
    }

    private static String format(Map<String, Object> result, String... keys) {
        StringBuilder text = new StringBuilder("mdcprofile");
        for (String key : keys) {
            if (!result.containsKey(key)) continue;
            Object value = result.get(key);
            text.append(' ').append(key).append('=');
            if (value instanceof String s) text.append('"').append(clean(s, 300)).append('"');
            else text.append(value);
        }
        return text.toString();
    }

    private static String clean(String value, int limit) {
        String result = value.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ').replace('"', '\'');
        return result.length() <= limit ? result : result.substring(0, limit);
    }
}
