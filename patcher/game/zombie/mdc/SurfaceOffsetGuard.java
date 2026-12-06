package zombie.mdc;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

import zombie.debug.DebugLog;
import zombie.iso.IsoGridSquare;

/**
 * W116 同一格超過 8 種檯面高度時 {@code IsoGridSquare.fixPlacedItemRenderOffsets} 越界（docs/patches.md 2dx）。
 *
 * <p><b>原版缺陷</b>：這個方法把格子上每個物件的檯面高度（{@code getSurfaceOffsetNoTable} 四捨五入）去重後寫進
 * {@code private static final int[] SURFACE_OFFSETS = new int[8]}，再把地上物品的 {@code zoff} 吸附到這些高度。
 * 第 9 種高度就丟 {@code ArrayIndexOutOfBoundsException}；呼叫它的 {@code AddSpecialObject}／{@code AddTileObject}／
 * {@code RemoveTileObject} 後段（LOS、燈光、碰撞、尋路、IsoRegions 更新，移除時的 {@code OnTileRemoved}）跟著沒跑，
 * 地上物品的高度也沒修正。原版搬家具把矮箱疊到第 9 層就會遇到。
 *
 * <p><b>手術</b>：方法內唯一的 {@code objects.size()} 改道到 {@link #size}（備好長度至少是物件數的本執行緒緩衝），
 * 7 個 {@code getstatic SURFACE_OFFSETS} 之後接 {@link #offsets} 換成這份緩衝，唯一的 {@code RETURN} 前 {@link #after}
 * 只做觀測。不同高度最多和物件數一樣多，所以不會越界；演算法照原版，8 種以內結果和原版相同。
 * 緩衝每條執行緒一份，原版共用 static 陣列時兩條執行緒同時跑會互相蓋掉的情況也一起沒了。
 *
 * <p>kill switch {@code -Dmdc.surfaceOffsetGuard=0|off}（原陣列、原版行為）。需重啟。
 */
public final class SurfaceOffsetGuard {

    static final String RAW_MODE = System.getProperty("mdc.surfaceOffsetGuard");
    static final boolean ENABLED = !isOff(RAW_MODE);
    /** 原版陣列長度；SmokeCheck 鎖它等於 {@code <clinit>} 的 {@code bipush 8}。 */
    static final int VANILLA_LENGTH = 8;
    private static final int LOG_LIMIT = 20;
    private static final ThreadLocal<int[]> OFFSETS = ThreadLocal.withInitial(() -> new int[VANILLA_LENGTH]);
    /** 超過 8 種高度（原版這次會丟例外）的次數。 */
    static final AtomicInteger overflowed = new AtomicInteger();

    private SurfaceOffsetGuard() {}

    static boolean isOff(String raw) {
        if (raw == null) {
            return false;
        }
        String mode = raw.trim().toLowerCase(Locale.ROOT);
        return mode.equals("off") || mode.equals("0");
    }

    /** 取代 {@code this.objects.size()}（fixPlacedItemRenderOffsets 開頭，方法內唯一）。 */
    public static int size(List<?> objects) {
        int n = objects.size();
        if (ENABLED) {
            int[] own = OFFSETS.get();
            if (own.length < n) {
                // 原版每次都先寫再讀，舊內容不必複製。
                OFFSETS.set(new int[Math.max(n, own.length * 2)]);
            } else if (own.length > VANILLA_LENGTH) {
                own[VANILLA_LENGTH] = 0;   // after 看這格判斷這次有沒有第 9 種高度
            }
        }
        return n;
    }

    /** 接在 7 個 {@code getstatic SURFACE_OFFSETS} 之後。 */
    public static int[] offsets(int[] shared) {
        return ENABLED ? OFFSETS.get() : shared;
    }

    /** RETURN 前。第 9 格只會被第一圈寫入正的高度，不是 0 就是這次有第 9 種。 */
    public static void after(IsoGridSquare square) {
        if (!ENABLED) {
            return;
        }
        int[] own = OFFSETS.get();
        if (own.length <= VANILLA_LENGTH || own[VANILLA_LENGTH] == 0) {
            return;
        }
        int total = overflowed.incrementAndGet();
        if (total > LOG_LIMIT && total % 100 != 0) {
            return;
        }
        try {
            DebugLog.log("[MinidoracatJavaPatch][SurfaceOffsets] W116 square=" + square.getX() + "," + square.getY() + ","
                    + square.getZ() + " objects=" + square.getObjects().size()
                    + ": more than 8 surface heights, vanilla throws ArrayIndexOutOfBounds here (total=" + total + ")");
        } catch (RuntimeException | LinkageError ignored) {
            // 診斷行寫不出來也照常運作。
        }
    }
}
