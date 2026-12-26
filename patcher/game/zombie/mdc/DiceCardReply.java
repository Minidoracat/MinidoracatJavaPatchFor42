package zombie.mdc;

import zombie.core.random.Rand;
import zombie.debug.DebugLog;
import zombie.network.ServerOptions;

/**
 * W134 骰子與抽牌指令的回覆範圍（docs/patches.md 2eq）：不是骰子或抽牌結果的回覆只給打指令的人；真正的結果，看得到的人和原版一樣。
 * W139 骰子指令的點數（2ev）：{@code /roll N} 骰出 1～N，原版是 0～N-1。兩刀共用 {@link #roll}，開關各自獨立。
 *
 * <p><b>手術</b>：{@code GameServer.handleClientCommand} 產生結果的 {@code Rand.Next(int)}、{@code ServerOptions.getRandomCard()}
 * 改道 {@link #roll}、{@link #card}，記下這一次有結果；{@code receiveReceiveCommand} 決定回給誰的兩個 {@code String.startsWith}
 * 改道 {@link #startsWith}，沒有結果就回 false，原版走只回本人的那一條。指令的解析、牌面與文字都是原版的，點數只在 W139 開著時加一。
 *
 * <p>伺服器只在主執行緒收指令包，產生結果到決定回給誰之間沒有別的呼叫，所以記號是普通的 static（SmokeCheck 鎖兩個方法的本體與呼叫來源）。
 *
 * <p>kill switch（需重啟）：{@code -Dmdc.diceCardReply=0|off} 回給誰照原版；{@code -Dmdc.diceRange=0|off} 點數照原版。
 */
public final class DiceCardReply {
    static final boolean ON = parse(System.getProperty("mdc.diceCardReply"));
    static final boolean FROM_ONE = parse(System.getProperty("mdc.diceRange"));

    /** 剛產生、還沒決定回給誰的結果："roll"、"card"，沒有是 null。 */
    private static String result;
    private static boolean announced;

    private DiceCardReply() {
    }

    static boolean parse(String raw) {
        return raw == null || !("0".equals(raw.trim()) || "off".equalsIgnoreCase(raw.trim()));
    }

    /** {@code handleClientCommand} 內 {@code Rand.Next(int)} 的改道目標。面數 0 或負數原版固定回 0，不加。 */
    public static int roll(int max) {
        int n = Rand.Next(max);
        result = "roll";
        if (FROM_ONE && max > 0) {
            n++;
        }
        return n;
    }

    /** {@code handleClientCommand} 內 {@code ServerOptions.getRandomCard()} 的改道目標。 */
    public static String card() {
        String card = ServerOptions.getRandomCard();
        result = "card";
        return card;
    }

    /** {@code receiveReceiveCommand} 內兩個 {@code startsWith} 的改道目標。記號清掉之後才比對與記 log：比對不符或 log 拋 Error 時，不會留到下一個指令。 */
    public static boolean startsWith(String input, String prefix) {
        boolean made = prefix.equals(result);
        if (made) {
            result = null;
        }
        if (!announced && result == null) {
            announce();
        }
        return (made || !ON) && input.startsWith(prefix);
    }

    private static void announce() {
        announced = true;
        try {
            DebugLog.log("[MinidoracatJavaPatch][DiceCardReply] 首次生效 mode=" + (ON ? "on" : "off") + "（-Dmdc.diceCardReply=on|off） diceRange="
                    + (FROM_ONE ? "on" : "off") + "（-Dmdc.diceRange=on|off）");
        } catch (RuntimeException | LinkageError ignored) {
            // log 失敗不影響回給誰
        }
    }
}
