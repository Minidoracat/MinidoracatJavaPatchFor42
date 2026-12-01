import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * 遊戲啟動設定檔抽象基類：子類別只改 options 裡自家那一條與玩家同意時的 -Xmx，其餘位元組原樣保留。
 */
abstract class LaunchConfig {
    final byte[] bytes;
    final boolean bom;
    final String text;
    final String nl;
    /** 會編輯的那份 JVM 參數（依序）；problem 非 null 時可能不完整。 */
    final List<String> options = new ArrayList<>();
    /** 同檔別處也會生效但不編輯的參數（plist 恆空；json 是巢狀物件裡的 vmArgs）。 */
    final List<String> elsewhere = new ArrayList<>();
    String problem;

    LaunchConfig(byte[] bytes) {
        this.bytes = bytes;
        this.bom = bytes.length >= 3 && (bytes[0] & 0xff) == 0xEF && (bytes[1] & 0xff) == 0xBB && (bytes[2] & 0xff) == 0xBF;
        String t;
        try {
            t = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes, bom ? 3 : 0, bytes.length - (bom ? 3 : 0))).toString();
        } catch (CharacterCodingException e) {
            t = null;
        }
        this.text = t;
        this.nl = t != null && t.contains("\r\n") ? "\r\n" : "\n";
    }

    /** options 加上 elsewhere：給 -Xms 下限與其他 Java agent 檢查用。 */
    final List<String> allOptions() {
        if (elsewhere.isEmpty()) return options;
        List<String> all = new ArrayList<>(options.size() + elsewhere.size());
        all.addAll(options);
        all.addAll(elsewhere);
        return all;
    }

    /** 不可編輯時（problem 非 null）判斷檔內是否可能還有 name：讀不出文字或原文含 name 就算。 */
    boolean mayMention(String name) {
        return text == null || text.contains(name);
    }

    final byte[] encode(String t) {
        byte[] body = t.getBytes(StandardCharsets.UTF_8);
        if (!bom) return body;
        byte[] out = new byte[body.length + 3];
        out[0] = (byte) 0xEF;
        out[1] = (byte) 0xBB;
        out[2] = (byte) 0xBF;
        System.arraycopy(body, 0, out, 3, body.length);
        return out;
    }

    abstract byte[] edit(Predicate<String> ours, String newArg);

    abstract byte[] replace(int k, String value);
}
