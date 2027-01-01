package zombie.mdc;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.util.ArrayDeque;
import java.util.List;
import java.util.WeakHashMap;

import zombie.core.opengl.RenderThread;
import zombie.core.textures.SmartTexture;
import zombie.core.textures.Texture;
import zombie.core.textures.TextureCombiner;
import zombie.debug.DebugLog;

/**
 * W150 合成貼圖換新時歸還舊的那張（client；docs/patches.md 2fg）。
 *
 * <p>角色的衣服、身體與手上的武器用 {@code SmartTexture}，血、髒污或破洞有變時 {@code calculate()} 重新合成一張，原版直接蓋掉
 * {@code result}：舊圖還占著顯示記憶體，卻沒有人會再用它、也沒有人還。這裡寫入新圖之後把舊圖還給 {@code TextureCombiner} 的池子，
 * 之後同尺寸的合成就拿它來用。新圖已經畫完才還，池子不可能把舊圖拿去畫這一張。
 *
 * <p>{@code -Dmdc.smartTextureReturn=off}（或 {@code 0}）照原版；{@code verify} 照修補版，另外逐張核對有沒有重複還或還掉別人正在用的圖，
 * 有就記錄，本次啟動不再還。
 */
public final class SmartTextureReturn {

    static final String RAW_MODE = System.getProperty("mdc.smartTextureReturn");
    static final boolean ENABLED = !BoneReparentFastPath.isOff(RAW_MODE);
    static final boolean VERIFY = ENABLED && "verify".equalsIgnoreCase(RAW_MODE == null ? "" : RAW_MODE.trim());
    /** 還了幾張。 */
    static int returned;
    /** 不在繪圖執行緒上合成的次數：池子不是執行緒安全的，那張不還。 */
    static int offThread;
    /** 歸還時丟了例外，或 verify 查到違規：本次啟動不再還，其餘照原版。 */
    static boolean stopped;

    private SmartTextureReturn() {}

    /** 取代 {@code smart.result = fresh}（calculate offset 20）。在原版的 try 內執行，不得外拋：外拋會被當成合成失敗。 */
    public static void replace(SmartTexture smart, Texture fresh) {
        Texture old = smart.result;
        smart.result = fresh;
        if (!ENABLED || stopped) {
            return;
        }
        try {
            if (Thread.currentThread() != RenderThread.renderThread) {
                if (offThread++ == 0) {
                    log("a texture was combined outside the render thread; its old copy is left as in the base game");
                }
                return;
            }
            if (VERIFY && !Audit.mayReturn(smart, old, fresh) || old == null || old == fresh) {
                return;
            }
            TextureCombiner.instance.releaseTexture(old);
            returned++;
            if (returned == 1) {
                log("active: the old copy of a re-combined clothing, body or weapon texture goes back to the pool");
            }
            if (VERIFY && returned % 100 == 0) {
                log("verify returned=" + returned + " violations=" + Audit.violations + " offThread=" + offThread);
            }
        } catch (RuntimeException | LinkageError e) {
            stopped = true;
            log("could not return an old texture, off until restart: " + e);
        }
    }

    /** 取代 {@code smart.clear()}（destroy offset 18，前一步剛把 result 還掉）：不再指著已經還掉的圖，之後才不會再還一次。 */
    public static void clearAfterDestroy(SmartTexture smart) {
        if (ENABLED) {
            smart.result = null;
        }
        smart.clear();
    }

    static void log(String message) {
        try {
            DebugLog.log("[MinidoracatJavaPatch][SmartTextureReturn] " + message);
        } catch (RuntimeException | LinkageError ignored) {
            // 診斷行寫不出來也照常運作。
        }
    }

    /** verify 專用：每張合成圖現在是誰的、是不是已經在池子裡。 */
    static final class Audit {

        /** 每張圖最後交給誰；兩邊都是弱參照，不延長圖與角色的壽命。 */
        private static final WeakHashMap<Texture, WeakReference<SmartTexture>> OWNERS = new WeakHashMap<>();
        static int violations;

        static boolean mayReturn(SmartTexture smart, Texture old, Texture fresh) {
            WeakReference<SmartTexture> last = OWNERS.put(fresh, new WeakReference<>(smart));
            if (usedByOther(last, smart, fresh)) {
                return violation("the pool handed out a texture that another model still shows");
            }
            if (old == null || old == fresh) {
                return false;
            }
            if (old.isDestroyed()) {
                return violation("the old texture was already deleted");
            }
            if (usedByOther(OWNERS.get(old), smart, old)) {
                return violation("the old texture is still shown by another model");
            }
            return !pooled(old) || violation("the old texture is already in the pool");
        }

        private static boolean usedByOther(WeakReference<SmartTexture> owner, SmartTexture smart, Texture texture) {
            SmartTexture other = owner == null ? null : owner.get();
            return other != null && other != smart && other.result == texture;
        }

        /** 讀不到池子就丟例外，由 replace 停用並記錄：不能把沒查到當成沒問題。 */
        private static boolean pooled(Texture texture) {
            try {
                Field pools = TextureCombiner.class.getDeclaredField("fboPool");
                pools.setAccessible(true);
                for (Object pool : (List<?>) pools.get(TextureCombiner.instance)) {
                    Field textures = pool.getClass().getDeclaredField("textures");
                    textures.setAccessible(true);
                    for (Object t : (ArrayDeque<?>) textures.get(pool)) {
                        if (t == texture) {
                            return true;
                        }
                    }
                }
                return false;
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }

        /** 一有違規就停止歸還：同一張圖已經有兩個人指著時，之後誰先重畫都會把另一個人的圖還掉。 */
        private static boolean violation(String what) {
            violations++;
            stopped = true;
            log("VIOLATION " + what + ", off until restart");
            return false;
        }
    }
}
