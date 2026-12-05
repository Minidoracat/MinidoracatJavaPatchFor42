package zombie.mdc;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import zombie.characters.IsoPlayer;
import zombie.core.MdcTimedActionProbe;
import zombie.core.network.ByteBufferReader;
import zombie.core.properties.PropertyContainer;
import zombie.core.raknet.UdpConnection;
import zombie.debug.DebugLog;
import zombie.iso.BentFences;
import zombie.iso.BrokenFences;
import zombie.iso.IsoCell;
import zombie.iso.IsoDirections;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoObject;
import zombie.iso.sprite.IsoSprite;
import zombie.iso.sprite.IsoSpriteInstance;
import zombie.iso.sprite.IsoSpriteManager;

/**
 * W79 {@code UpdateItemSprite} 伺服器端驗證（docs/patches.md 2cn）。
 *
 * <p>MP 下客戶端合法送這個封包的只有圍籬：殭屍翻倒或撞壞圍籬、車撞圍籬（{@code BrokenFences}／{@code BentFences}；
 * 伺服器不算，載入那一塊的每個客戶端各算一份再送）。搬運、旋轉、拆解、修理都在伺服器執行，客戶端不送。
 * MOD 的已知用法是主圖不變、附加圖變少（清掃車掃掉路面髒污）。
 *
 * <p>頭部 {@link #begin} 綁定讀取器與連線，方法內唯一的 {@code IsoCell.getGridSquare(III)} 改道 {@link #getGridSquare}：
 * <ol>
 * <li>距離：這條連線上沒有任何玩家在水平每軸 ≤ {@link #MAX_RANGE}、樓層差 ≤ {@link #MAX_DZ} 內時回 null，
 * 原版 {@code sq == null} 分支什麼都不做（不改、不轉發）。</li>
 * <li>內容：主圖只接受不變（同一張已登記的 sprite 或同名），或原版圍籬表裡同一道圍籬的轉換；id 查不到就拒絕。
 * 放行的包，伺服器物件上沒有的附加圖在讀取器裡改寫成 {@link #NO_SPRITE}，原版查不到 sprite 就跳過，等於只准附加圖變少。</li>
 * </ol>
 *
 * <p>開關：{@code -Dmdc.spriteUpdateRange=0|off} 整刀回原版；{@code -Dmdc.spriteUpdateCheck=on|observe|off} 只管內容
 * （observe 只寫 log、不擋不改寫；off 只剩距離），預設 on，都要重啟。讀不到圍籬表時內容檢查停用（首次生效行寫 {@code reflect=}），
 * 單一封包判斷出錯就拒絕那一包。
 */
public final class SpriteUpdateGuard {
    private static final String TAG = "[MinidoracatJavaPatch][SpriteUpdateGuard]";

    static final boolean ENABLED = flag("mdc.spriteUpdateRange");
    static final int CHECK_OFF = 0;
    static final int CHECK_OBSERVE = 1;
    static final int CHECK_ON = 2;
    static final int CHECK = checkMode(System.getProperty("mdc.spriteUpdateCheck"));
    /** 撞圍籬時駕駛離撞擊點數格、smashFence 再沿圍籬改幾格、長拖車與伺服器位置落後的餘量。 */
    static final float MAX_RANGE = 20.0F;
    static final float MAX_DZ = 1.5F;
    /** 附加圖剔除後寫回的 id：tile id 不為負，{@code getSprite(-1)} 回 null（剔除前再確認一次）。 */
    static final int NO_SPRITE = -1;

    // 圍籬表（class init 反射一次）：兩個 map 是單例的 final 欄位，Reset() 只 clear，參考可以快取。
    private static final Map<?, ?> BROKEN_ALL;
    private static final Field TILE_SELF;
    private static final Field TILE_LEFT;
    private static final Field TILE_RIGHT;
    private static final Map<?, ?> BENT_MAP;
    private static final Field ENTRY_STAGES;
    private static final Field ENTRY_DIR;
    private static final String REFLECT;

    static {
        Map<?, ?> brokenAll = null;
        Map<?, ?> bentMap = null;
        Field self = null;
        Field left = null;
        Field right = null;
        Field stages = null;
        Field dir = null;
        String reflect;
        try {
            brokenAll = (Map<?, ?>) declared(BrokenFences.class, "allMap", Map.class).get(BrokenFences.getInstance());
            Class<?> tile = Class.forName("zombie.iso.BrokenFences$Tile");
            self = declared(tile, "self", ArrayList.class);
            left = declared(tile, "left", ArrayList.class);
            right = declared(tile, "right", ArrayList.class);
            bentMap = (Map<?, ?>) declared(BentFences.class, "fenceMap", Map.class).get(BentFences.getInstance());
            stages = declared(BentFences.Entry.class, "stages", Map.class);
            dir = declared(BentFences.Entry.class, "dir", IsoDirections.class);
            reflect = brokenAll != null && bentMap != null ? "ok" : "missing:null-map";
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            reflect = "missing:" + e.getClass().getSimpleName() + ":" + MdcTimedActionProbe.safeName(e.getMessage(), 64);
        }
        boolean ok = "ok".equals(reflect);
        BROKEN_ALL = ok ? brokenAll : null;
        TILE_SELF = ok ? self : null;
        TILE_LEFT = ok ? left : null;
        TILE_RIGHT = ok ? right : null;
        BENT_MAP = ok ? bentMap : null;
        ENTRY_STAGES = ok ? stages : null;
        ENTRY_DIR = ok ? dir : null;
        REFLECT = reflect;
    }

    /** 一個封包的上下文；主迴圈單執行緒，每條執行緒一份重用，不逐包配置。 */
    private static final class Ctx {
        UdpConnection connection;
        ByteBufferReader reader;
        int start;
        int index;
        String oldName;
        String newName;
        int count;
        int dropped;
    }

    private static final ThreadLocal<Ctx> CTX = ThreadLocal.withInitial(Ctx::new);

    private static final long WINDOW_NS = 10_000_000_000L;
    private static final int WINDOW_CAP = 20;

    // 封包處理在主迴圈單執行緒；計數與時間窗容忍罕見交錯。
    private static long refused;
    /** refused 裡內容檢查擋下的部分（兩種拒絕行都印，距離拒絕成批時分得出有沒有內容拒絕）。 */
    private static long contentRefused;
    private static long observed;
    private static long attachedDropped;
    private static long suppressed;
    private static long anomalies;
    private static long windowStartNs;
    private static int windowCount;
    private static boolean announced;

    private SpriteUpdateGuard() {
    }

    /** {@code receiveUpdateItemSprite} 頭部：綁定送封包的連線；標頭（6 個欄位）完整時再綁讀取器並記下封包開頭位置。 */
    public static void begin(ByteBufferReader bb, UdpConnection connection) {
        Ctx c = CTX.get();
        c.connection = connection;
        c.reader = null;
        c.start = -1;
        if (bb != null) {
            ByteBuffer b = bb.bb;
            int start = bb.position();
            int left = b.limit() - start;
            // 標頭讀不完時原版在改道點之前就拋例外、不會取用上下文：不留住讀取器與它的緩衝區
            if (left >= 6 && b.getShort(start + 4) >= 0 && left >= 22 + b.getShort(start + 4)) {
                c.reader = bb;
                c.start = start;
            }
        }
    }

    /** {@code receiveUpdateItemSprite} 內唯一 {@code IsoCell.getGridSquare(III)} 的改道；上下文取用即清。 */
    public static IsoGridSquare getGridSquare(IsoCell cell, int x, int y, int z) {
        Ctx c = CTX.get();
        UdpConnection connection = c.connection;
        ByteBufferReader reader = c.reader;
        c.connection = null;
        c.reader = null;
        boolean guarded = ENABLED && connection != null;
        if (guarded) {
            announce();
            boolean near;
            try {
                near = nearAnyPlayer(connection, x, y, z);
            } catch (RuntimeException e) {
                anomalies++;
                near = true;
            }
            if (!near) {
                refused++;
                report(connection, x, y, z);
                return null;
            }
        }
        IsoGridSquare sq = cell.getGridSquare(x, y, z);
        if (guarded && sq != null && CHECK != CHECK_OFF && BROKEN_ALL != null
                && !contentAllowed(c, sq, reader, connection, x, y, z)) {
            return null;
        }
        return sq;
    }

    /** 內容檢查；false＝拒絕（observe 模式只記、一律 true）。放行時已在讀取器裡剔除伺服器沒有的附加圖（on 模式）。
     *  reader 為 null（begin 判標頭不完整，原版卻讀到了改道點）當成格式不符拒絕。 */
    private static boolean contentAllowed(Ctx c, IsoGridSquare sq, ByteBufferReader reader, UdpConnection connection,
                                          int x, int y, int z) {
        c.index = -1;
        c.oldName = null;
        c.newName = null;
        c.count = -1;
        c.dropped = 0;
        String reason;
        try {
            reason = reader == null ? "malformed" : judge(c, sq, reader.bb, reader.position());
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            anomalies++;
            reason = "error";
        }
        if (reason == null) {
            if (c.dropped > 0) {
                attachedDropped += c.dropped;
                reportDropped(c, connection, x, y, z);
            }
            return true;
        }
        if (CHECK == CHECK_OBSERVE) {
            observed++;
        } else {
            refused++;
            contentRefused++;
        }
        reportContent(c, reason, connection, x, y, z);
        return CHECK == CHECK_OBSERVE;
    }

    /**
     * 讀取器在 index 之後、附加圖數量之前（javap：getGridSquare 在 6 個欄位讀完之後、count 之前）。
     * 前段用絕對位置讀回，不移動 position；回 null＝放行。
     */
    private static String judge(Ctx c, IsoGridSquare sq, ByteBuffer bb, int countAt) throws ReflectiveOperationException {
        int start = c.start;
        int nameLen = start < 0 ? -1 : bb.getShort(start + 4);
        if (nameLen < 0 || start + 6 + nameLen + 16 != countAt) {
            return "malformed";
        }
        int index = bb.getInt(countAt - 4);
        c.index = index;
        List<IsoObject> objects = sq.getObjects();
        if (index < 0 || index >= objects.size()) {
            return null;   // 原版自己什麼都不做
        }
        IsoObject o = objects.get(index);
        if (o == null) {
            return null;
        }
        IsoSprite oldSprite = o.sprite;
        IsoSprite newSprite = IsoSpriteManager.instance.getSprite(bb.getInt(start));
        String oldName = oldSprite == null ? null : oldSprite.name;
        String newName;
        if (newSprite != null) {
            newName = newSprite.name;
        } else {
            byte[] raw = new byte[nameLen];
            bb.get(start + 6, raw);
            newName = new String(raw, StandardCharsets.UTF_8);   // 只給 log
        }
        c.oldName = oldName;
        c.newName = newName;
        if (newSprite == null) {
            return "sprite";   // 主圖要是已登記的 sprite
        }
        boolean same = newSprite == oldSprite || newName != null && !newName.isEmpty() && newName.equals(oldName);
        if (!same && !fenceStep(oldSprite, oldName, newName)) {
            return "sprite";
        }
        int count = countAt < bb.limit() ? bb.get(countAt) & 255 : -1;
        c.count = count;
        if (count < 0 || bb.limit() - countAt - 1 < count * 4) {
            return "malformed";   // 附加圖數量超過剩下的內容
        }
        c.dropped = filterAttached(o, bb, countAt + 1, count, CHECK == CHECK_ON);
        return null;
    }

    /**
     * 原版圍籬表內的轉換：BrokenFences 同一 Tile 的 self／left／right，以及同一 Tile 的損壞圖設回可彎圍籬第 0 階的完好圖
     * （smashFence）；BentFences 同一道的任一階段；splitCorner 的兩包（兩個轉角屬性都有的圖換成依 entry 方向留下的那一半，
     * 以及留下的那一半換成同一道的圖），方向照原版 {@code Entry.isNorth()}：南北向留 CornerNorthWall、東西向留 CornerWestWall。
     */
    private static boolean fenceStep(IsoSprite oldSprite, String oldName, String newName) throws ReflectiveOperationException {
        if (oldName == null || newName == null) {
            return false;
        }
        Object tile = BROKEN_ALL.get(oldName);
        if (tile != null && (has(TILE_SELF.get(tile), newName) || has(TILE_LEFT.get(tile), newName)
                || has(TILE_RIGHT.get(tile), newName)
                || BROKEN_ALL.get(newName) == tile && BENT_MAP.get(newName) instanceof List<?> to && inStage(to, 0, newName))) {
            return true;
        }
        if (BENT_MAP.get(oldName) instanceof List<?> entries) {
            if (inStage(entries, -1, newName)) {
                return true;
            }
            PropertyContainer props = oldSprite.getProperties();
            String north = props == null ? null : props.get("CornerNorthWall");
            String west = props == null ? null : props.get("CornerWestWall");
            if (north != null && west != null
                    && (newName.equals(north) && facing(entries, true) || newName.equals(west) && facing(entries, false))) {
                return true;
            }
        }
        return BENT_MAP.get(newName) instanceof List<?> to && cornerIn(to, oldName);
    }

    /** entries（BentFences 一張圖所屬的 entry）裡第 stage 階（−1＝任一階）有 name。 */
    private static boolean inStage(List<?> entries, int stage, String name) throws ReflectiveOperationException {
        for (Object entry : entries) {
            if (entry != null && ENTRY_STAGES.get(entry) instanceof Map<?, ?> stages) {
                if (stage >= 0) {
                    if (has(stages.get(stage), name)) {
                        return true;
                    }
                    continue;
                }
                for (Object tiles : stages.values()) {
                    if (has(tiles, name)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** splitCorner 留在原物件上的那一半：entries 裡某張兩個轉角屬性都有的圖，依該 entry 的方向取的那個屬性是 name。
     *  原版每張圖出現一次就把同一個 Entry 加一次（相鄰重複），重複的跳過。 */
    private static boolean cornerIn(List<?> entries, String name) throws ReflectiveOperationException {
        Object prev = null;
        for (Object entry : entries) {
            if (entry == prev) {
                continue;
            }
            prev = entry;
            if (entry != null && ENTRY_STAGES.get(entry) instanceof Map<?, ?> stages) {
                boolean north = north(entry);
                for (Object tiles : stages.values()) {
                    if (!(tiles instanceof List<?> list)) {
                        continue;
                    }
                    for (Object t : list) {
                        IsoSprite s = t instanceof String n ? IsoSpriteManager.instance.namedMap.get(n) : null;
                        PropertyContainer p = s == null ? null : s.getProperties();
                        String cn = p == null ? null : p.get("CornerNorthWall");
                        String cw = p == null ? null : p.get("CornerWestWall");
                        if (cn != null && cw != null && name.equals(north ? cn : cw)) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    /** entries 裡有方向相符的 entry。 */
    private static boolean facing(List<?> entries, boolean north) throws ReflectiveOperationException {
        for (Object entry : entries) {
            if (entry != null && north(entry) == north) {
                return true;
            }
        }
        return false;
    }

    /** 原版 {@code Entry.isNorth()}：dir 是 N 或 S。 */
    private static boolean north(Object entry) throws ReflectiveOperationException {
        Object d = ENTRY_DIR.get(entry);
        return d == IsoDirections.N || d == IsoDirections.S;
    }

    private static boolean has(Object tiles, String name) {
        return tiles instanceof List<?> list && list.contains(name);
    }

    /** 封包附加圖裡伺服器物件沒有的（多重集比對）；rewrite 時改寫成 {@link #NO_SPRITE}。回剔除數。 */
    private static int filterAttached(IsoObject o, ByteBuffer bb, int at, int count, boolean rewrite) {
        if (count == 0) {
            return 0;
        }
        ArrayList<IsoSpriteInstance> have = o.getAttachedAnimSprite();
        int n = have == null ? 0 : have.size();
        int[] ids = new int[n];
        boolean[] used = new boolean[n];
        for (int j = 0; j < n; j++) {
            IsoSpriteInstance inst = have.get(j);
            if (inst == null || inst.parentSprite == null) {
                used[j] = true;
            } else {
                ids[j] = inst.parentSprite.id;
            }
        }
        int dropped = 0;
        for (int i = 0; i < count; i++) {
            int pos = at + i * 4;
            int id = bb.getInt(pos);
            boolean matched = false;
            for (int j = 0; j < n; j++) {
                if (!used[j] && ids[j] == id) {
                    used[j] = true;
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                dropped++;
                if (rewrite) {
                    if (IsoSpriteManager.instance.getSprite(NO_SPRITE) != null) {
                        throw new IllegalStateException("sprite id " + NO_SPRITE + " exists");
                    }
                    bb.putInt(pos, NO_SPRITE);
                }
            }
        }
        return dropped;
    }

    /** 封包不帶玩家：同機多人時任一位在範圍內即放行。 */
    static boolean nearAnyPlayer(UdpConnection connection, int x, int y, int z) {
        if (connection.players == null) {
            return false;
        }
        for (IsoPlayer p : connection.players) {
            if (p != null && Math.abs(p.getX() - x) <= MAX_RANGE && Math.abs(p.getY() - y) <= MAX_RANGE
                    && Math.abs(p.getZ() - z) <= MAX_DZ) {
                return true;
            }
        }
        return false;
    }

    private static void announce() {
        if (announced) {
            return;
        }
        announced = true;
        try {
            DebugLog.log(TAG + " 首次生效 range=on maxRange=" + MAX_RANGE + " maxDz=" + MAX_DZ
                    + " check=" + (CHECK == CHECK_ON ? "on" : CHECK == CHECK_OBSERVE ? "observe" : "off")
                    + " reflect=" + REFLECT + ".");
        } catch (RuntimeException | LinkageError e) {
            anomalies++;
        }
    }

    private static void report(UdpConnection connection, int x, int y, int z) {
        try {
            if (!allowLine()) {
                return;
            }
            DebugLog.log(TAG + " refused target=" + x + "," + y + "," + z
                    + " connectionPlayers=" + MdcTimedActionProbe.connectionPlayers(connection)
                    + " at=" + positions(connection)
                    + " maxRange=" + MAX_RANGE + " refused=" + refused
                    + " suppressed=" + suppressed + " anomalies=" + anomalies + " contentRefused=" + contentRefused + ".");
        } catch (RuntimeException | LinkageError e) {
            anomalies++;
        }
    }

    private static void reportContent(Ctx c, String reason, UdpConnection connection, int x, int y, int z) {
        try {
            if (!allowLine()) {
                return;
            }
            DebugLog.log(TAG + (CHECK == CHECK_OBSERVE ? " would-refuse" : " refused") + " reason=" + reason
                    + " target=" + x + "," + y + "," + z + " index=" + c.index
                    + " old=" + MdcTimedActionProbe.safeName(c.oldName, 64)
                    + " new=" + MdcTimedActionProbe.safeName(c.newName, 64) + " attached=" + c.count
                    + " connectionPlayers=" + MdcTimedActionProbe.connectionPlayers(connection)
                    + " at=" + positions(connection) + " refused=" + refused + " observed=" + observed
                    + " suppressed=" + suppressed + " anomalies=" + anomalies + " contentRefused=" + contentRefused + ".");
        } catch (RuntimeException | LinkageError e) {
            anomalies++;
        }
    }

    private static void reportDropped(Ctx c, UdpConnection connection, int x, int y, int z) {
        try {
            if (!allowLine()) {
                return;
            }
            DebugLog.log(TAG + (CHECK == CHECK_OBSERVE ? " would-drop-attached" : " dropped-attached")
                    + " target=" + x + "," + y + "," + z + " index=" + c.index
                    + " sprite=" + MdcTimedActionProbe.safeName(c.newName, 64)
                    + " dropped=" + c.dropped + "/" + c.count
                    + " connectionPlayers=" + MdcTimedActionProbe.connectionPlayers(connection)
                    + " attachedDropped=" + attachedDropped + " suppressed=" + suppressed + ".");
        } catch (RuntimeException | LinkageError e) {
            anomalies++;
        }
    }

    private static String positions(UdpConnection connection) {
        if (connection.players == null) {
            return "?";
        }
        StringBuilder s = new StringBuilder();
        for (IsoPlayer p : connection.players) {
            if (p == null) {
                continue;
            }
            if (s.length() > 0) {
                s.append('|');
            }
            s.append(p.getX()).append(',').append(p.getY()).append(',').append(p.getZ());
        }
        return s.length() == 0 ? "?" : s.toString();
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

    private static Field declared(Class<?> owner, String name, Class<?> type) throws NoSuchFieldException {
        Field f = owner.getDeclaredField(name);
        if (!type.isAssignableFrom(f.getType())) {
            throw new NoSuchFieldException(owner.getName() + "." + name + " is " + f.getType().getName());
        }
        f.setAccessible(true);
        return f;
    }

    private static boolean flag(String name) {
        String raw = System.getProperty(name);
        if (raw == null) {
            return true;
        }
        String v = raw.trim();
        return !("0".equals(v) || "off".equalsIgnoreCase(v));
    }

    static int checkMode(String raw) {
        if (raw == null) {
            return CHECK_ON;
        }
        String v = raw.trim();
        if ("observe".equalsIgnoreCase(v)) {
            return CHECK_OBSERVE;
        }
        return "0".equals(v) || "off".equalsIgnoreCase(v) ? CHECK_OFF : CHECK_ON;
    }

    // ---- 測試存取器 ----

    static long refusedForTest() {
        return refused;
    }

    static long contentRefusedForTest() {
        return contentRefused;
    }

    static long observedForTest() {
        return observed;
    }

    static long attachedDroppedForTest() {
        return attachedDropped;
    }

    static long anomaliesForTest() {
        return anomalies;
    }

    static boolean boundForTest() {
        return CTX.get().connection != null || CTX.get().reader != null;
    }

    static boolean readerHeldForTest() {
        return CTX.get().reader != null;
    }

    static String reflectForTest() {
        return REFLECT;
    }
}
