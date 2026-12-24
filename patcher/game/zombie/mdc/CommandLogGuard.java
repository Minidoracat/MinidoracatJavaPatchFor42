package zombie.mdc;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

import zombie.core.logger.LoggerManager;
import zombie.core.logger.ZLogger;
import zombie.debug.DebugLog;

/**
 * W128 指令紀錄檔（{@code _cmd.txt}）的格式守門（docs/patches.md 2el）。
 *
 * <p><b>手術</b>：{@code GameServer.receiveClientCommand} 組紀錄行的字串串接改道 {@link #line}，緊接的
 * {@code ZLogger.write(String)} 改道 {@link #write}。只動寫進檔案的字：module、command、參數表與後面的
 * {@code OnClientCommand} 派送都不經過這裡。
 *
 * <p>四個文字欄位各自處理：控制字元、斷行與雙向文字控制符換成看得見的字（一字換一字），超過 {@link #MAX_FIELD} 字留頭尾並標明拿掉幾字，
 * 所以一筆指令永遠是一行。每個 idStr 另有寫檔額度，用完時該行不寫，改用 {@code [mdc-skip]} 行記略過幾筆，
 * console 也印一份。
 *
 * <p>只在主執行緒（{@code mainLoopDealWithNetData}、{@link MainLoopWatchdog#tick}）被呼叫，不加鎖。記帳出錯時照常寫那一行；
 * 原版的 {@code ZLogger.write} 在 try 外呼叫。
 * 開關 {@code -Dmdc.commandLogGuard=on|nolimit|off}：預設 on；nolimit 只關額度；off 全部照原版。
 */
public final class CommandLogGuard {
    static final String MODE = parseMode(System.getProperty("mdc.commandLogGuard"));
    private static final boolean CLEAN = !"off".equals(MODE);
    private static final boolean LIMIT = "on".equals(MODE);

    /** 一個欄位最多幾字（UTF-16 單位）；超過時留前 HEAD、後 TAIL。正式服 14 天 3,332,905 筆最長的欄位是 42 字。 */
    static final int MAX_FIELD = 128;
    private static final int HEAD = 80;
    private static final int TAIL = 24;

    /**
     * 每個 idStr 的額度：256 KB、每秒補 256 bytes（每分鐘 15 KB）。正式服 14 天重播最多用掉 67 KB。
     * 額度依伺服器給的來源身分共用，不依角色名稱區分。
     */
    static final int BURST = 256 * 1024;
    static final int REFILL_PER_SEC = 256;
    /** 從 0 補滿要多久；閒置這麼久的帳號拿掉後重建，額度相同。 */
    static final long FULL_MS = BURST * 1000L / REFILL_PER_SEC;
    static final long NOTE_MS = 60_000L;
    static final long SWEEP_MS = 10_000L;
    /** ZLogger 加的 {@code [dd-MM-yy HH:mm:ss.SSS] }、句點與換行。 */
    private static final int FRAME = 25 + System.lineSeparator().length();
    private static final long START_NS = System.nanoTime();
    private static final String TAG = "[MinidoracatJavaPatch][CommandLogGuard] ";

    private static final class Bucket {
        /** 剩下的額度，單位千分之一 byte：每毫秒正好補 REFILL_PER_SEC。 */
        long left = BURST * 1000L;
        long lastMs;
        long notedMs;
        long sinceMs;
        long skipped;
        long skippedBytes;

        Bucket(long now) {
            lastMs = now;
            notedMs = now - NOTE_MS;
        }
    }

    // 只有登入後的連線會走到這裡，每 SWEEP_MS 清掉補滿的，筆數以約 17 分鐘內的上線帳號為限
    private static HashMap<String, Bucket> buckets = new HashMap<>();
    private static long nextSweepMs;
    private static boolean announced;
    private static long anomalies;

    private CommandLogGuard() {
    }

    static String parseMode(String raw) {
        String v = raw == null ? "" : raw.trim().toLowerCase(java.util.Locale.ROOT);
        return switch (v) {
            case "0", "off" -> "off";
            case "nolimit" -> v;
            default -> "on";
        };
    }

    /** 取代 {@code idStr + " \"" + username + "\" " + module + "." + command + " @ " + x + "," + y + "," + z}。 */
    public static String line(String idStr, String username, String module, String command, int x, int y, int z) {
        if (CLEAN) {
            idStr = field(idStr);
            username = field(username);
            module = field(module);
            command = field(command);
        }
        return idStr + " \"" + username + "\" " + module + "." + command + " @ " + x + "," + y + "," + z;
    }

    /** 取代 {@code LoggerManager.getLogger("cmd").write(line)}。 */
    public static void write(ZLogger logger, String line) {
        boolean skip = false;
        if (LIMIT) {
            try {
                skip = overLimit(logger, line, nowMs());
            } catch (RuntimeException | LinkageError e) {
                anomaly(e);
            }
        }
        if (!skip) {
            logger.write(line);
        }
        if (!announced) {
            announced = true;
            say("首次生效 mode=" + MODE + "（-Dmdc.commandLogGuard=on|nolimit|off）");
        }
    }

    /** {@link MainLoopWatchdog#tick} 每幀呼叫（在它自己的開關之前）：每 SWEEP_MS 補寫略過行，並拿掉已補滿的帳號。 */
    static void tick() {
        try {
            if (buckets.isEmpty()) {
                return;   // nolimit、off，或沒人下過指令
            }
            long now = nowMs();
            if (now >= nextSweepMs) {
                nextSweepMs = now + SWEEP_MS;
                sweep(LoggerManager.getLogger("cmd"), now);
            }
        } catch (RuntimeException | LinkageError e) {
            anomaly(e);
        }
    }

    static long nowMs() {
        return (System.nanoTime() - START_NS) / 1_000_000L;
    }

    private static void anomaly(Throwable e) {
        if (anomalies++ == 0) {
            say("anomaly reason=" + e.getClass().getSimpleName() + "（照常寫檔，之後不再印）");
        }
    }

    private static void say(String text) {
        try {
            DebugLog.log(TAG + text);
        } catch (RuntimeException | LinkageError e) {
            // 印不出訊息不影響紀錄檔與指令
        }
    }

    /** 一個文字欄位（帳號名、指令名）進紀錄前的處理；正常的字原樣回傳。其他 helper 印帳號名也用它。 */
    public static String field(String s) {
        return field(s, MAX_FIELD, HEAD, TAIL);
    }

    /** 超過 {@code max} 字留前 {@code keepHead}、後 {@code keepTail}；W131 用同一套規則處理整行。 */
    static String field(String s, int max, int keepHead, int keepTail) {
        if (s == null) {
            return "null";   // 和原版的字串串接相同
        }
        int n = s.length();
        if (n > max) {
            int head = Character.isHighSurrogate(s.charAt(keepHead - 1)) ? keepHead - 1 : keepHead;
            int tail = Character.isLowSurrogate(s.charAt(n - keepTail)) ? n - keepTail + 1 : n - keepTail;
            s = s.substring(0, head) + "[...cut " + (tail - head) + " chars...]" + s.substring(tail);
            n = s.length();
        }
        StringBuilder out = null;
        for (int i = 0; i < n; i++) {
            char c = s.charAt(i);
            char shown = visible(c);
            if (shown != c) {
                if (out == null) {
                    out = new StringBuilder(s);
                }
                out.setCharAt(i, shown);
            }
        }
        return out == null ? s : out.toString();
    }

    private static char visible(char c) {
        if (c >= 0x20 && c < 0x7F) {
            return c;
        }
        if (c < 0x20) {
            return (char) (0x2400 + c);   // ␀…␟
        }
        if (c == 0x7F) {
            return 0x2421;   // ␡
        }
        boolean hidden = c <= 0x9F || c == 0x2028 || c == 0x2029   // C1 控制字元（含 NEL）、行與段落分隔
                || c == 0x061C || c == 0x200E || c == 0x200F || c >= 0x202A && c <= 0x202E || c >= 0x2066 && c <= 0x2069;   // 雙向文字控制
        return hidden ? 0xFFFD : c;
    }

    /** 這一行要不要略過；略過時記帳，到期就寫略過行。 */
    static boolean overLimit(ZLogger logger, String line, long now) {
        String id = line.substring(0, line.indexOf(" \""));   // idStr 由伺服器產生（Steam 身分或 IP），不含引號
        Bucket b = buckets.get(id);
        if (b == null) {
            b = new Bucket(now);
            buckets.put(id, b);
        }
        b.left = Math.min(BURST * 1000L, b.left + (now - b.lastMs) * REFILL_PER_SEC);
        b.lastMs = now;
        int cost = utf8Length(line) + FRAME;
        if (b.left >= cost * 1000L) {
            b.left -= cost * 1000L;
            return false;
        }
        if (b.skipped == 0) {
            b.sinceMs = now;
        }
        b.skipped++;
        b.skippedBytes += cost;
        if (now - b.notedMs >= NOTE_MS) {
            note(logger, id, b, now);
        }
        return true;
    }

    /** 替停手的 idStr 補寫略過行，並拿掉已補滿的。 */
    static void sweep(ZLogger logger, long now) {
        for (Iterator<Map.Entry<String, Bucket>> it = buckets.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, Bucket> e = it.next();
            Bucket b = e.getValue();
            if (b.skipped > 0) {
                if (now - b.notedMs >= NOTE_MS) {
                    note(logger, e.getKey(), b, now);
                }
            } else if (now - b.lastMs >= FULL_MS) {
                it.remove();
            }
        }
    }

    // shortcut: 關機前最後約 70 秒的略過筆數可能沒寫到，查案真的用到那一段時再掛關機流程
    private static void note(ZLogger logger, String id, Bucket b, long now) {
        String text = id + " skipped " + b.skipped + " commands, " + b.skippedBytes + " bytes, in " + (now - b.sinceMs) / 1000L + "s";
        logger.write(text, "mdc-skip");
        say(text);   // 紀錄檔可能被原版清空或寫不進去，console 留一份
        b.notedMs = now;
        b.skipped = 0;
        b.skippedBytes = 0;
    }

    private static int utf8Length(String s) {
        int n = s.length();
        int bytes = n;
        for (int i = 0; i < n; i++) {
            char c = s.charAt(i);
            if (c >= 0x80) {
                bytes += c < 0x800 || Character.isSurrogate(c) ? 1 : 2;
            }
        }
        return bytes;
    }

    // ---- 測試存取器 ----
    static int trackedForTest() {
        return buckets.size();
    }

    static long anomaliesForTest() {
        return anomalies;
    }

    /** 清空記帳；broken＝換成 null，讓記帳出錯。 */
    static void resetForTest(boolean broken) {
        buckets = broken ? null : new HashMap<>();
        nextSweepMs = 0;
    }
}
