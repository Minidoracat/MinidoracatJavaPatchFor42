package zombie.core;

import java.lang.reflect.Field;

import se.krka.kahlua.integration.LuaCaller;
import se.krka.kahlua.integration.LuaReturn;
import se.krka.kahlua.vm.KahluaTable;
import se.krka.kahlua.vm.KahluaThread;
import zombie.Lua.LuaManager;
import zombie.characters.Capability;
import zombie.characters.IsoPlayer;
import zombie.characters.Role;
import zombie.debug.DebugLog;
import zombie.entity.components.spriteconfig.SpriteConfigManager;
import zombie.network.GameServer;

/**
 * W76 建造類別白名單＋W77 建造距離（docs/patches.md 2cl）：伺服器端建造請求驗證。
 *
 * <p>掛在 {@code BuildAction.parse} 內唯一的 {@code LuaCaller.protectedCall}（建造物件的建構子呼叫）之前：
 * <ul>
 *   <li><b>W76</b>：{@code arguments[0]}（請求指名的全域類別表）必須是全域 {@code ISBuildingObject} 的子類
 *       （沿 metatable 鏈找，不寫死名單），否則不呼叫建構子。</li>
 *   <li><b>W77</b>：owner 與請求座標（建造原點）水平每軸差 ≤ {@link #MAX_RANGE}、樓層差 ≤ {@link #MAX_DZ}（引擎查格、建新格可能動到的兩層都要在內，見 {@link #inRange}）；
 *       原點不過時，原版 {@code ISBuildIsoEntity} 的多格物件改看伺服器會建的 face：owner 每軸 {@link #MAX_RANGE} 格內
 *       有任一占用格就放行（原版 {@code walkTo} 走到任一占用格旁邊；占用格照引擎實際建的格，原點先取整）。
 *       role 有 {@code UseBuildCheat} 的管理員豁免（作弊建造可遠距建造）。</li>
 * </ul>
 * 不通過時回 {@code getFirst()==null} 的 LuaReturn：原版 parse 設 {@code item = null}，{@code processServer} 照原版回 Reject，
 * 客戶端不會卡住。x／y／z 是 {@code BuildAction} 的 private 欄位，class init 時反射快取，找不到即外逃（fail-fast）。
 *
 * <p>開關：{@code -Dmdc.buildTypeCheck=0|off}（W76）、{@code -Dmdc.buildRangeCheck=0|off}（W77），預設都開，需重啟。
 * 檢查本身拋 {@code RuntimeException} 時計 anomalies、照原版呼叫建構子（不因 helper 自身問題擋掉正常建造）；
 * 只有占用格那段相反：拋例外就沒有這個放行理由（只量原點），挑一個會炸的 ObjectInfo 不能繞過距離。
 */
public final class MdcBuildActionGuard {
    private static final String TAG = "[MinidoracatJavaPatch][BuildActionGuard]";

    static final boolean TYPE_CHECK = flag("mdc.buildTypeCheck");
    static final boolean RANGE_CHECK = flag("mdc.buildRangeCheck");

    /**
     * 玩家到原點或最近占用格的每軸上限：原版單格／舊式建造最遠約 5.1 格（4 格寬雙門的原點），挨著占用格約 2.1 格，
     * 加伺服器端位置落後的餘量。原點與占用格共用一個值：門檻的意思是「建造的最近一格離玩家每軸 ≤ 8」。
     */
    static final float MAX_RANGE = 8.0F;
    /** 游標 z 就是玩家自己的樓層；爬梯時玩家 z 是小數，留到 1.5。 */
    static final float MAX_DZ = 1.5F;
    /** metatable 鏈上限（防循環）；原版最深兩層 derive。 */
    private static final int MAX_DEPTH = 16;

    /** 拒絕＝原版 {@code result.getFirst() == null} 分支（LuaSuccess 帶一個 nil 回傳值）。 */
    private static final LuaReturn REFUSED = LuaReturn.createReturn(new Object[]{Boolean.TRUE, null});

    private static final Field X = field("x");
    private static final Field Y = field("y");
    private static final Field Z = field("z");
    /** 客戶端給的 Type 字串（原版 parse 先存進這個欄位），只用於 log。 */
    private static final Field OBJECT_TYPE = field("objectType");
    /** 客戶端給的 sprite 名（wire 上的 UTF），只用於 log。 */
    private static final Field SPRITE_NAME = field("spriteName");
    /** object／sprite 欄位上限：原版 entity 名最長 37 字，32 會把帶與不帶 _II 的截成一樣。 */
    private static final int NAME_MAX = 64;

    private static final ThreadLocal<BuildAction> PARSING = new ThreadLocal<>();

    private static final long WINDOW_NS = 10_000_000_000L;
    private static final int WINDOW_CAP = 20;

    // 封包處理在主迴圈單執行緒；計數與時間窗容忍罕見交錯。
    private static long typeRefused;
    private static long rangeRefused;
    private static long cheatExempt;
    private static long suppressed;
    private static long footprintOk;
    private static long anomalies;
    private static long windowStartNs;
    private static int windowCount;
    private static boolean bannerShown;

    private MdcBuildActionGuard() {
    }

    /** {@code BuildAction.parse} 頭部：綁定本次 parse 的封包（連線的封包物件會重用）。 */
    public static void beginParse(BuildAction action) {
        PARSING.set(action);
    }

    /** {@code BuildAction.parse} 內唯一 {@code LuaCaller.protectedCall}（{@code <Type>.new}）的改道；上下文取用即清。 */
    public static LuaReturn protectedCall(LuaCaller caller, KahluaThread thread, Object fn, Object[] args) {
        BuildAction action = PARSING.get();
        PARSING.remove();
        if (action == null || !GameServer.server) {
            return caller.protectedCall(thread, fn, args);
        }
        if (!bannerShown) {
            showBanner();
        }
        String reason = null;
        try {
            reason = refuseReason(action, args);
        } catch (RuntimeException e) {
            anomalies++;
        }
        if (reason != null) {
            report(action, args, reason);
            return REFUSED;
        }
        return caller.protectedCall(thread, fn, args);
    }

    private static String refuseReason(BuildAction action, Object[] args) {
        if (TYPE_CHECK && !isBuildingClass(args == null || args.length == 0 ? null : args[0])) {
            typeRefused++;
            return "type";
        }
        if (RANGE_CHECK && !inRange(action, args)) {
            rangeRefused++;
            return "range";
        }
        return null;
    }

    /** 全域表的 metatable 鏈（不含自己）經過全域 {@code ISBuildingObject}；{@code ISBuildingObject} 本身不算。 */
    static boolean isBuildingClass(Object cls) {
        if (!(cls instanceof KahluaTable table) || LuaManager.env == null
                || !(LuaManager.env.rawget("ISBuildingObject") instanceof KahluaTable base)) {
            return false;
        }
        KahluaTable t = table.getMetatable();
        for (int depth = 0; t != null && depth < MAX_DEPTH; depth++) {
            if (t == base) {
                return true;
            }
            t = t.getMetatable();
        }
        return false;
    }

    private static boolean inRange(BuildAction action, Object[] args) {
        IsoPlayer owner = action.player.getPlayer();
        if (owner == null) {
            return false;
        }
        if (canBuildCheat(owner)) {
            cheatExempt++;
            return true;
        }
        float px = owner.getX();
        float py = owner.getY();
        float x;
        float y;
        try {
            // NaN／Infinity 的比較一律為 false，所以寫成「≤ 才放行」。樓層只比原點：游標 z 就是玩家樓層，原版沒有多層 face。
            // 引擎動到哪一層看格子在不在：查格 getGridSquare(double) 取整（-1.4 → -2），那格不存在時 createNewGridSquare(int)
            // 經 Kahlua intValue 向零截斷（-1.4 → -1）建新格，兩層都要在內。原版游標送的 z 本來就是整數（IsoCell fastfloor），兩層相同。
            float z = Z.getFloat(action);
            float pz = owner.getZ();
            if (!(Math.abs(pz - Math.floor(z)) <= MAX_DZ && Math.abs(pz - (z < 0 ? Math.ceil(z) : Math.floor(z))) <= MAX_DZ)) {
                return false;
            }
            x = X.getFloat(action);
            y = Y.getFloat(action);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
        if (Math.abs(px - x) <= MAX_RANGE && Math.abs(py - y) <= MAX_RANGE) {
            return true;
        }
        // 占用格量引擎實際建的格：create 經 getGridSquare 把原點取整（原點那條照舊用封包值，不多擋）
        if (footprintInRange(args, px - (float) Math.floor(x), py - (float) Math.floor(y))) {
            footprintOk++;
            return true;
        }
        return false;
    }

    /**
     * 原點不過時的第二個放行理由：owner 每軸 {@link #MAX_RANGE} 格內有伺服器會建的 face 的任一占用格。
     * 只看水平多格的 face：單格物件照舊只量原點（取整後的格可能比封包原點近，不放寬單格）。
     * 算不出來就沒有這個理由（只看原點），不能落到 {@link #protectedCall} 的 fail-open：挑一個會炸的 ObjectInfo 不能繞過距離。
     */
    private static boolean footprintInRange(Object[] args, float dx, float dy) {
        try {
            SpriteConfigManager.FaceInfo face = faceOf(args);
            return face != null && (face.getWidth() > 1 || face.getHeight() > 1) && occupied(face, dx, dy);
        } catch (RuntimeException e) {
            anomalies++;
            return false;
        }
    }

    /**
     * face 有任一占用格（原版 {@code ISBuildIsoEntity:getOccupiedTiles} 的判準：有 sprite 或 blocking）離 owner 每軸 ≤ {@link #MAX_RANGE}；
     * dx／dy 是 owner 減取整後的原點，格的位置是原點＋格位。NaN 一律不成立，拒絕行用它走完整個 face。
     */
    private static boolean occupied(SpriteConfigManager.FaceInfo face, float dx, float dy) {
        for (int zz = 0; zz < face.getzLayers(); zz++) {
            for (int xx = 0; xx < face.getWidth(); xx++) {
                for (int yy = 0; yy < face.getHeight(); yy++) {
                    SpriteConfigManager.TileInfo tile = face.getTileInfo(xx, yy, zz);
                    if (tile != null && (tile.getSpriteName() != null || tile.isBlocking())
                            && Math.abs(dx - xx) <= MAX_RANGE && Math.abs(dy - yy) <= MAX_RANGE) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * 伺服器會建的 face。只認原版 {@code ISBuildIsoEntity} 本體：它的建構子是 {@code new(character, objectInfo, nSprite, …)}，
     * 收到的就是這個 args 陣列（子類有自己的 new，參數順序不可知，回 null 只量原點）。照原版 {@code getFace}：nSprite（WNES，1 起算）
     * 轉成 face 索引（NWSE，0 起算），那個方向沒有 face 就換下一個方向、最多 4 次。nSprite 不是恰為 1–4 的 Double 時不推測，回 null
     * （原版游標送出前 getFace 已把它正規化成 1–4）。判定用固定位置；{@link #objectName} 用 instanceof 掃只給 log 用。
     */
    private static SpriteConfigManager.FaceInfo faceOf(Object[] args) {
        if (args == null || args.length < 4 || LuaManager.env == null) {
            return null;
        }
        Object entityClass = LuaManager.env.rawget("ISBuildIsoEntity");
        if (entityClass == null || args[0] != entityClass
                || !(args[2] instanceof SpriteConfigManager.ObjectInfo info) || !(args[3] instanceof Double nSprite)) {
            return null;
        }
        double n = nSprite;
        if (n != 1.0 && n != 2.0 && n != 3.0 && n != 4.0) {
            return null;
        }
        for (int i = 0, s = (int) n; i < 4; i++, s = s == 4 ? 1 : s + 1) {
            SpriteConfigManager.FaceInfo face = info.getFace(s == 2 ? 0 : s == 4 ? 2 : s);
            if (face != null) {
                return face;
            }
        }
        return null;
    }

    /** 伺服器端 role 的能力（管理面板的建造作弊鈕只改客戶端旗標，{@code isBuildCheat()} 在伺服器上不可靠）。 */
    private static boolean canBuildCheat(IsoPlayer owner) {
        Role role = owner.getRole();
        return role != null && role.hasCapability(Capability.UseBuildCheat);
    }

    private static void showBanner() {
        bannerShown = true;
        try {
            DebugLog.log(TAG + " 首次生效 typeCheck=" + onOff(TYPE_CHECK) + " rangeCheck=" + onOff(RANGE_CHECK)
                    + " maxRange=" + MAX_RANGE + " maxDz=" + MAX_DZ
                    + "（-Dmdc.buildTypeCheck=0|off、-Dmdc.buildRangeCheck=0|off 關閉）.");
        } catch (RuntimeException e) {
            anomalies++;
        }
    }

    private static void report(BuildAction action, Object[] args, String reason) {
        try {
            if (!allowLine()) {
                return;
            }
            IsoPlayer owner = action.player.getPlayer();
            DebugLog.log(TAG + " refused reason=" + reason
                    + " type=" + MdcTimedActionProbe.safeName((String) OBJECT_TYPE.get(action))
                    + " object=" + MdcTimedActionProbe.safeName(objectName(args), NAME_MAX)
                    + " sprite=" + MdcTimedActionProbe.safeName((String) SPRITE_NAME.get(action), NAME_MAX)
                    + " owner=" + (owner == null ? "?" : owner.getOnlineID() + ":" + MdcTimedActionProbe.safeName(owner.getUsername()))
                    + " at=" + (owner == null ? "?" : owner.getX() + "," + owner.getY() + "," + owner.getZ())
                    + " target=" + X.getFloat(action) + "," + Y.getFloat(action) + "," + Z.getFloat(action)
                    + " footprint=" + footprintName(args)
                    + " typeRefused=" + typeRefused + " rangeRefused=" + rangeRefused + " footprintOk=" + footprintOk
                    + " suppressed=" + suppressed + " anomalies=" + anomalies + ".");
        } catch (RuntimeException | LinkageError | IllegalAccessException e) {
            anomalies++;
        }
    }

    /**
     * log 用：伺服器會建的 face 與大小（{@code n:11x1x1}）；不看占用格（舊式建造、子類、建造物查不到、nSprite 不是 1–4、沒有 face）印 -，
     * 取 face 或逐格時出例外印 error（判定時同樣的例外會讓它只量原點）。
     */
    private static String footprintName(Object[] args) {
        try {
            SpriteConfigManager.FaceInfo face = faceOf(args);
            if (face == null) {
                return "-";
            }
            occupied(face, Float.NaN, Float.NaN);
            return face.getFaceName() + ":" + face.getWidth() + "x" + face.getHeight() + "x" + face.getzLayers();
        } catch (RuntimeException e) {
            return "error";
        }
    }

    /** 建構參數裡第一個 ObjectInfo（伺服器以 wire 上的名字查腳本表還原）；舊式建造沒有，回 null。 */
    private static String objectName(Object[] args) {
        for (int i = 1; args != null && i < args.length; i++) {
            if (args[i] instanceof SpriteConfigManager.ObjectInfo info) {
                return info.getName();
            }
        }
        return null;
    }

    private static boolean allowLine() {
        long now = System.nanoTime();
        if (windowStartNs == 0L || now - windowStartNs >= WINDOW_NS) {
            windowStartNs = now;
            windowCount = 0;
        }
        if (windowCount >= WINDOW_CAP) {
            suppressed++;
            return false;
        }
        windowCount++;
        return true;
    }

    private static String onOff(boolean on) {
        return on ? "on" : "off";
    }

    private static boolean flag(String name) {
        String raw = System.getProperty(name);
        if (raw == null) {
            return true;
        }
        String v = raw.trim();
        return !("0".equals(v) || "off".equalsIgnoreCase(v));
    }

    private static Field field(String name) {
        try {
            Field f = BuildAction.class.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (NoSuchFieldException | RuntimeException e) {
            throw new IllegalStateException(TAG + " BuildAction." + name + " 欄位不存在，jar 不相容", e);
        }
    }

    // ---- 測試存取器 ----

    static long typeRefusedForTest() {
        return typeRefused;
    }

    static long rangeRefusedForTest() {
        return rangeRefused;
    }

    static long cheatExemptForTest() {
        return cheatExempt;
    }

    static long footprintOkForTest() {
        return footprintOk;
    }

    static long anomaliesForTest() {
        return anomalies;
    }

    static boolean parseBoundForTest() {
        return PARSING.get() != null;
    }
}
