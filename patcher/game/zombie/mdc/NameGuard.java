package zombie.mdc;

import java.util.Locale;

import zombie.debug.DebugLog;

/**
 * W132 帳號名與分割畫面角色名的檢查（docs/patches.md 2eo）。
 *
 * <p>掛點都在名字寫進連線或資料庫之前：{@code MdcAccountGate.authClient}（{@code LoginPacket}、{@code GoogleAuthKeyPacket}）、
 * {@code MdcAccountGate.googleAuthClient}（{@code GoogleAuthPacket}）、{@code MdcCoopNameGuard.readName}（{@code ConnectCoopPacket}）。
 * 拒絕走原版既有的流程：前兩個回 {@code InvalidUsername}，最後一個回空字串。{@code GoogleAuthKeyPacket} 的 {@code setUserName} 另外改道
 * {@code MdcAccountGate.setUserName}，要拒絕的名字不放上連線。
 *
 * <p>只看 {@link #hidden} 列的字。零寬字、方向控制字、各種空白都放行：表情組合、波斯文、阿拉伯文與複製貼上的名字會用到。
 *
 * <p>只在主執行緒（封包處理）呼叫，不加鎖。檢查自己出錯時放行。開關 {@code -Dmdc.nameGuard=enforce|observe|off}，預設 enforce。
 */
public final class NameGuard {
    static final String MODE = parse(System.getProperty("mdc.nameGuard"));
    /** 逐筆 log 每 10 秒最多幾行：客戶端可以連發封包。 */
    static final int WINDOW_CAP = 20;
    private static final long WINDOW_NS = 10_000_000_000L;
    private static final String TAG = "[MinidoracatJavaPatch][NameGuard] ";

    static long hits;
    static long anomalies;
    static int windowCount;
    static long windowStartNs = System.nanoTime();
    private static boolean announced;

    private NameGuard() {}

    static String parse(String raw) {
        return switch (raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT)) {
            case "0", "off" -> "off";
            case "2", "observe" -> "observe";
            default -> "enforce";
        };
    }

    /** 控制字元（含換行、Tab、NUL、U+0085）與 Unicode 的行、段落分隔。 */
    public static boolean hidden(char c) {
        return c < 0x20 || c >= 0x7F && c <= 0x9F || c == 0x2028 || c == 0x2029;
    }

    /** enforce 時這個名字會不會被拒絕；不計數、不寫 log。 */
    public static boolean blocks(String name) {
        return MODE.equals("enforce") && flagged(name, "blocks");
    }

    /** 這個名字要不要拒絕；{@code entry} 只供 log。 */
    public static boolean refuse(String name, String entry) {
        if (MODE.equals("off")) {
            return false;
        }
        if (!announced) {
            announced = true;
            say("首次生效 mode=" + MODE + "（-Dmdc.nameGuard=enforce|observe|off）", null);
        }
        if (!flagged(name, entry)) {
            return false;
        }
        hits++;
        boolean enforce = MODE.equals("enforce");
        long now = System.nanoTime();
        if (now - windowStartNs >= WINDOW_NS) {
            windowStartNs = now;
            windowCount = 0;
        }
        if (windowCount++ < WINDOW_CAP) {
            say((enforce ? "refused" : "would-refuse") + " entry=" + entry + " total=" + hits + " name=", name);
        }
        return enforce;
    }

    private static boolean flagged(String name, String entry) {
        try {
            for (int i = 0; i < name.length(); i++) {
                if (hidden(name.charAt(i))) {
                    return true;
                }
            }
        } catch (RuntimeException | LinkageError e) {
            if (anomalies++ == 0) {
                say("anomaly entry=" + entry + " reason=" + e.getClass().getSimpleName() + "（放行，之後不再印）", null);
            }
        }
        return false;
    }

    /** {@code name} 是要換字的名字（null＝沒有）；換字不看 W131 的開關，這一行才不會被名字斷開。印不出來不改變判斷。 */
    private static void say(String text, String name) {
        try {
            DebugLog.log(TAG + text + (name == null ? "" : '"' + CommandLogGuard.field(name) + '"'));
        } catch (RuntimeException | LinkageError e) {
            // 只是 log
        }
    }
}
