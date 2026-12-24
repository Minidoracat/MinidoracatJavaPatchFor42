package zombie.mdc;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Locale;
import java.util.Set;

import zombie.core.logger.ZLogger;
import zombie.debug.DebugLog;
import zombie.debug.DebugType;

/**
 * W131 聊天、使用者、管理員與其他引擎紀錄檔：一筆固定一行、過長截短（docs/patches.md 2en）。
 *
 * <p><b>手術</b>：{@code ZLogger.write(String,String,boolean)} 唯一的 {@code writeUnsafe} 改道 {@link #write}，三個字串多載都走到這裡。
 * {@link #LINES} 列的檔都是引擎自己寫的、原版一筆就是一行，所以整段文字一起處理：控制字元、斷行與雙向文字控制符換成看得見的字（一字換一字），
 * 超過 {@link #MAX} 字留頭尾並標明拿掉幾字。規則與 W128 共用 {@link CommandLogGuard#field(String, int, int, int)}。其他檔（MOD 的 {@code writeLog}、
 * {@code cmd}…）原樣放行：那些檔用 Tab 分欄或一次寫多行都是正常內容，寫到這裡已經分不出哪一段是帳號名。
 *
 * <p>伺服器主紀錄不走 {@code write}。分割畫面角色的名字由 {@code ConnectCoopPacket.parse} 的四行印在那裡，另外改道 {@link #println}。
 * 本 repo 自己的診斷行印帳號名用 {@link #name}。
 *
 * <p>只動寫進紀錄的字：玩家看到的聊天、登入、資料庫用的都是呼叫端自己的字串。{@link #write} 會從多個執行緒進來，沒有共用狀態；{@code writeUnsafe} 的例外照原版由外層接住。
 * kill switch {@code -Dmdc.logLineGuard=on|off}，預設 on；off 全部照原版。
 */
public final class LogLineGuard {
    static final boolean ON = parse(System.getProperty("mdc.logLineGuard"));
    /** 引擎寫、一筆一行的檔。 */
    static final Set<String> LINES = Set.of("chat", "user", "admin", "connections", "item", "map", "pvp");
    /** 一筆最多幾字（UTF-16 單位）。正式服 14 天 303,237 筆最長 776 字。 */
    static final int MAX = 4096;
    private static final int HEAD = 3000;
    private static final int TAIL = 1000;
    private static final VarHandle NAME;

    private static boolean announced;

    static {
        try {
            NAME = MethodHandles.privateLookupIn(ZLogger.class, MethodHandles.lookup()).findVarHandle(ZLogger.class, "name", String.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private LogLineGuard() {}

    static boolean parse(String raw) {
        String s = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        return !s.equals("off") && !s.equals("0");
    }

    /** 取代 {@code ZLogger.write(String,String,boolean)} 裡的 {@code this.writeUnsafe(logs, level, append)}。 */
    public static void write(ZLogger log, String text, String level, boolean append) throws Exception {
        // MOD 的 writeLog(nil, …) 會開出名稱是 null 的檔
        log.writeUnsafe(ON && NAME.get(log) instanceof String name && LINES.contains(name) ? line(text) : text, level, append);
    }

    /** 主紀錄裡的帳號名；off 時原樣。 */
    public static String name(String name) {
        return ON ? CommandLogGuard.field(name) : name;
    }

    static String line(String text) {
        if (text == null || text.isEmpty()) {
            return text;   // 原版自己會記一筆例外
        }
        int body = text.length() - 1;
        return text.charAt(body) == '\n' ? clean(text.substring(0, body)) + '\n' : clean(text);   // 原版會丟掉句尾的一個換行
    }

    private static String clean(String text) {
        return CommandLogGuard.field(text, MAX, HEAD, TAIL);
    }

    /** 取代 {@code ConnectCoopPacket.parse} 的四個 {@code DebugType.println(String, Object...)}：第二個參數都是名字，陣列是呼叫端當場建的。 */
    public static void println(DebugType type, String format, Object[] args) {
        args[1] = name((String) args[1]);
        type.println(format, args);
    }

    /** 主迴圈每幀呼叫（在看門狗自己的開關之前）：印一次目前的設定。 */
    static void tick() {
        if (!announced) {
            announced = true;
            try {
                DebugLog.log("[MinidoracatJavaPatch][LogLineGuard] mode=" + (ON ? "on" : "off") + "（-Dmdc.logLineGuard=on|off）");
            } catch (RuntimeException | LinkageError e) {
                // 印不出訊息不影響紀錄檔
            }
        }
    }
}
