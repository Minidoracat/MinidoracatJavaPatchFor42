package zombie.mdc;

import java.nio.ByteBuffer;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import zombie.debug.DebugLog;
import zombie.inventory.InventoryItem;

/**
 * W120 屍體物品暫存緩衝擴大至 64 KB 客戶端版（2026-12-07；docs/patches.md 2ec）。
 *
 * <p>原版 {@code InventoryItem.<clinit>} 配置靜態 {@code tempBuffer = ByteBuffer.allocate(20000)}。
 * 當屍體容器內塞滿帶 ModData 的物品時，{@code IsoDeadBody.getItem()} 呼叫 {@code storeInByteData(IsoObject)}
 * 超過 20,000 bytes 便拋出 {@code BufferOverflowException}：
 * <ul>
 *   <li>連線：客戶端有該屍體完整內容時，{@code ISGrabCorpseAction:new} 在客戶端溢位、例外在 Lua 邊界被吞掉、
 *       {@code self.corpse} 為 nil；動作照常送出且屍體照常抬起，但 {@code start}／{@code update}／{@code stop}／{@code perform}
 *       各在第一次用到它的地方丟 Lua 錯誤、後面的步驟沒做。擴大後整個動作照抬一般屍體的流程跑完（動作動畫、抬屍音效、
 *       接著做佇列裡的下一個動作等），連線時跟著送出的也和抬一般屍體相同。屍體內容不會送給伺服器：抬屍請求照建構子的
 *       參數表送值，{@code corpseBody}（IsoDeadBody）由 {@code PZNetKahluaTableImpl} 以型別 16 只寫物件 ID，暫存的
 *       {@code corpse} 物品不在參數表裡；放進容器由伺服器執行。</li>
 *   <li>單機：抬起同上；放進容器在本機執行 {@code IsoGameCharacter.becomeCorpseItem}，擴大至 65,536 bytes 後不再於 20 KB 溢位。</li>
 * </ul>
 *
 * <p><b>注意</b>：{@link #tempBuffer(ByteBuffer)} 在 {@code InventoryItem.<clinit>} 執行，因此本類別的靜態初始化
 * 只能讀取 {@code System.getProperty}，絕不可觸及 {@code DebugLog} 或任何遊戲類別，避免類別初始化死鎖或失敗。
 *
 * <p>{@code -Dmdc.corpseItemBuffer}：{@code 1|on}（預設）、{@code 0|off}（回原版 20,000 bytes，需重啟）。
 */
public final class CorpseItemBuffer {

    static final int VANILLA_BYTES = 20_000;
    /** 64 KB：配合 ServerPlayerDB（1,048,576 bytes，溢位留 null 寫成 NULL）、UdpConnection.bb（1,000,000 bytes）與 VehiclesDB2（2 MiB）三個下游整包上限；屍體重 20，需 15 具接近上限才近 1 MB。 */
    static final int PATCHED_BYTES = 65_536;
    /** 20,000 bytes 減去原版略過的前 2 bytes 再加上 WVER(4) + version(4) = 20,006。 */
    static final int VANILLA_LIMIT = 20_006;

    static final boolean ENABLED = parseEnabled(System.getProperty("mdc.corpseItemBuffer"));

    private static final String TAG = "[MinidoracatJavaPatch][CorpseItemBuffer] ";
    private static final AtomicLong over20k = new AtomicLong();
    private static final AtomicInteger maxBytes = new AtomicInteger();
    private static final AtomicLong logErrors = new AtomicLong();

    private CorpseItemBuffer() {
    }

    static boolean parseEnabled(String raw) {
        if (raw == null) {
            return true;
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        return !"0".equals(norm) && !"off".equals(norm);
    }

    /** {@code InventoryItem.<clinit>} 寫入 {@code tempBuffer} 前的包裝；僅讀 JVM 旗標，不碰任何遊戲類別。 */
    public static ByteBuffer tempBuffer(ByteBuffer vanilla) {
        return ENABLED ? ByteBuffer.allocate(PATCHED_BYTES) : vanilla;
    }

    /** {@code InventoryItem.storeInByteData} 尾端觀測：超過原版上限（20,006 bytes）時記帳並印一行（不印玩家）。 */
    public static void afterStore(InventoryItem item) {
        if (!ENABLED || item == null) {
            return;
        }
        ByteBuffer bd = item.byteData;
        if (bd == null) {
            return;
        }
        int bytes = bd.limit();
        if (bytes <= VANILLA_LIMIT) {
            return;
        }
        long count = over20k.incrementAndGet();
        int max = maxBytes.accumulateAndGet(bytes, Math::max);
        try {
            String type = item.getFullType();
            if (type == null) {
                type = item.getType();
            }
            DebugLog.log(TAG + "bytes=" + bytes + " type=" + type + " over20k=" + count + " maxBytes=" + max);
        } catch (RuntimeException | LinkageError e) {
            logErrors.incrementAndGet();
        }
    }

    // ---- 測試用 ----

    static boolean enabledForTest() {
        return ENABLED;
    }

    static long over20kForTest() {
        return over20k.get();
    }

    static int maxBytesForTest() {
        return maxBytes.get();
    }

    static long logErrorsForTest() {
        return logErrors.get();
    }
}
