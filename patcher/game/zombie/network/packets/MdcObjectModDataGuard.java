package zombie.network.packets;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;

import se.krka.kahlua.vm.KahluaTable;
import se.krka.kahlua.vm.KahluaTableIterator;
import zombie.Lua.LuaEventManager;
import zombie.characters.Capability;
import zombie.characters.IsoPlayer;
import zombie.characters.Role;
import zombie.characters.animals.IsoAnimal;
import zombie.core.MdcTimedActionProbe;
import zombie.core.raknet.UdpConnection;
import zombie.debug.DebugLog;
import zombie.inventory.ItemContainer;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoMovingObject;
import zombie.iso.IsoObject;
import zombie.network.GameClient;
import zombie.network.IConnection;
import zombie.network.PacketTypes;
import zombie.network.ServerMap;
import zombie.network.packets.service.ReceiveContainerModDataPacket;
import zombie.network.packets.service.ReceiveModDataPacket;

/**
 * W113 物件資料同步的伺服器端驗證（docs/patches.md 2du）。
 *
 * <p>物件、格子與容器所屬物件的 modData 裡，有些鍵只該由伺服器寫（{@link #DEFAULT_KEYS} 加 {@code -Dmdc.objectModDataExtraKeys}）。
 * 三個封包的 {@code parse} 頭部 {@link #begin} 記下封包與連線，方法內的 {@code KahluaTable.load}／{@code wipe} 改道到
 * {@link #load}／{@link #wipe}：先記下伺服器那張表現在的內容，照原版套用，再把保留鍵改回伺服器原本的值（封包多出來的拿掉）。
 * 其他鍵照原版；之後原版的轉發重新序列化伺服器那張表，送出去的也是伺服器的值。目標是別人的玩家時整包不套用，
 * {@code processServer} 的轉發與事件也跳過（{@link #relayNear}、{@link #relayAll}、{@link #event}、{@link #relevant}）。
 * 有管理選單權限（{@code UseDebugContextMenu}）的連線照原版。
 *
 * <p>開關：{@code -Dmdc.objectModDataGuard=observe|enforce|off}（{@code 0} 也是 off），預設 observe（只記一行、照原版套用）。都要重啟。
 */
public final class MdcObjectModDataGuard {
    private static final String TAG = "[MinidoracatJavaPatch][ObjectModDataGuard]";

    /** 規則：全名、{@code 前綴*}、{@code 父鍵.全名}、{@code 父鍵.前綴*}（父鍵只認全名、只一層）。只比字串鍵。 */
    static final String DEFAULT_KEYS = "builder*,movableData.builder*,modData.builder*,ConnectedToStairs*,CustomLock,KnoxPass*,"
            + "MinidoracatQuestHorde,MinidoracatQuestMark,MDD,MDDh,MDDtx,SDVCOwner,SDVCAllowedEnter,MinidoracatVehicleManagerTags";

    private static final int OFF = 0;
    private static final int OBSERVE = 1;
    private static final int ENFORCE = 2;
    static final int MODE = mode();

    static final Rules TOP = new Rules();
    static final HashMap<String, Rules> NESTED = new HashMap<>();
    private static int ignoredSpecs;

    static {
        parse(DEFAULT_KEYS);
        parse(System.getProperty("mdc.objectModDataExtraKeys", ""));
    }

    private static final String ADD = "add";
    private static final String SET = "set";
    private static final String DEL = "del";
    /** 內容沒變（或深到不比）的表：不計數、不記錄，enforce 只把伺服器原本那個表物件放回去。 */
    private static final String KEEP = "keep";

    private static final int SAME = 0;
    private static final int DIFFERENT = 1;
    private static final int TOO_DEEP = 2;
    private static final int MAX_DEPTH = 16;

    private static final long WINDOW_NS = 10_000_000_000L;
    private static final int GENERAL = 0;
    /** 只有「封包少帶保留鍵」的包另算：合法客戶端的副本缺鍵是常態，不讓它擠掉新增與改值的行。 */
    private static final int DEL_ONLY = 1;
    /** 別人的玩家、判斷／比對失敗的行另算（observe 的 logged 也算這桶）：不讓一串改值的包把它擠掉。 */
    private static final int REFUSAL = 2;
    private static final int[] WINDOW_CAP = {20, 3, 5};
    private static final long[] windowStartNs = new long[3];
    private static final int[] windowCount = new int[3];
    private static final int MAX_OPS_SHOWN = 6;

    // 封包解析與處理都在主迴圈單執行緒（GameServer.mainLoopDealWithNetData）：begin 綁定，load／wipe 取用後清掉。
    private static INetworkPacket packet;
    private static IConnection sender;
    private static Object target;
    /** enforce 沒套用的那一包；下一次 begin 清掉。 */
    private static INetworkPacket refused;

    private static boolean announced;
    private static long adds;
    private static long sets;
    private static long dels;
    private static long foreign;
    private static long exempt;
    private static long suppressed;
    private static long anomalies;

    /** 累計摘要一行的間隔（同 W111 心跳）：封包到達時檢查，不掛 shutdown hook，關服前最後不到 5 分鐘的量不印。 */
    private static final long STATS_NS = 300_000_000_000L;
    private static final String[] KIND_NAMES = {"ReceiveModData", "ObjectModData", "ContainerModData", "other"};
    /** 依封包種類（{@link #kind}）：進 parse、判過（進 guarded／補判）、豁免、要記一行（含被額度吃掉的）。 */
    private static final long[] seenBy = new long[4];
    private static final long[] judgedBy = new long[4];
    private static final long[] exemptBy = new long[4];
    private static final long[] reportedBy = new long[4];
    private static long statsAtNs;

    private MdcObjectModDataGuard() {
    }

    static final class Rules {
        final HashSet<String> exact = new HashSet<>();
        final ArrayList<String> prefixes = new ArrayList<>();

        void add(String spec) {
            if (!spec.endsWith("*")) {
                exact.add(spec);
            } else if (!prefixes.contains(spec.substring(0, spec.length() - 1))) {
                prefixes.add(spec.substring(0, spec.length() - 1));
            }
        }

        boolean matches(Object key) {
            if (!(key instanceof String s)) {
                return false;
            }
            if (exact.contains(s)) {
                return true;
            }
            for (int i = 0; i < prefixes.size(); i++) {
                if (s.startsWith(prefixes.get(i))) {
                    return true;
                }
            }
            return false;
        }
    }

    // ---- 手術點：parse ----

    private static boolean idle() {
        return MODE == OFF || GameClient.client;
    }

    /** 三個封包 {@code parse} 的頭部：記下這一包是誰送的。 */
    public static void begin(INetworkPacket p, IConnection connection) {
        if (idle()) {
            return;
        }
        stats();
        seenBy[kind(p)]++;
        packet = p;
        sender = connection;
        target = null;
        refused = null;
    }

    private static int kind(INetworkPacket p) {
        return p instanceof ReceiveModDataPacket ? 0 : p instanceof ObjectModDataPacket ? 1 : p instanceof ReceiveContainerModDataPacket ? 2 : 3;
    }

    /** {@code ReceiveModDataPacket.parse} 伺服器分支的 {@code ServerMap.getGridSquare}：照原樣查，順手記下目標格子。 */
    public static IsoGridSquare square(ServerMap map, int x, int y, int z) {
        IsoGridSquare sq = map.getGridSquare(x, y, z);
        if (!idle()) {
            target = sq;
        }
        return sq;
    }

    /** {@code ReceiveContainerModDataPacket.parse} 的 {@code ItemContainer.getParent}：照原樣取，順手記下目標物件。 */
    public static IsoObject parent(ItemContainer container) {
        IsoObject parent = container.getParent();
        if (!idle()) {
            target = parent;
        }
        return parent;
    }

    /** 三個封包 {@code parse} 裡的 {@code KahluaTable.load(ByteBuffer, int)}。 */
    public static void load(KahluaTable table, ByteBuffer input, int worldVersion) throws IOException {
        if (idle()) {
            table.load(input, worldVersion);
            return;
        }
        guarded(table, input, worldVersion);
    }

    /**
     * {@code ObjectModDataPacket.parse} 裡的 {@code KahluaTable.wipe()}（封包說「沒有 modData」）。
     * {@code throws IOException} 只是沿用 {@link #guarded} 的宣告：input 是 null 時只呼叫 wipe()，不會丟。
     */
    public static void wipe(KahluaTable table) throws IOException {
        if (idle()) {
            table.wipe();
            return;
        }
        guarded(table, null, 0);
    }

    // ---- 手術點：processServer（沒套用的包不轉發、不發事件）----

    /** {@code ObjectModDataPacket.processServer} 的 {@code sendToRelativeClients}。 */
    public static void relayNear(ObjectModDataPacket p, PacketTypes.PacketType type, UdpConnection excluded, float x, float y) {
        if (p == refused) {
            refused = null;
            return;
        }
        // parse 沒走到 load／wipe（封包說沒有 modData、伺服器那張表也是空的）就沒判過目標：這裡補判，別人的玩家一樣不轉發
        if (p == packet && unjudgedForeign(p)) {
            return;
        }
        p.sendToRelativeClients(type, excluded, x, y);
    }

    /** {@code ReceiveContainerModDataPacket.processServer} 的 {@code sendToClients}。 */
    public static void relayAll(ReceiveContainerModDataPacket p, PacketTypes.PacketType type, UdpConnection excluded) {
        if (p == refused) {
            refused = null;
            return;
        }
        p.sendToClients(type, excluded);
    }

    /** {@code ReceiveModDataPacket.processServer} 的 {@code LuaEventManager.triggerEvent}。 */
    public static void event(String name, Object square) {
        if (!(refused instanceof ReceiveModDataPacket)) {
            LuaEventManager.triggerEvent(name, square);
        }
    }

    /** {@code ReceiveModDataPacket.processServer} 逐連線轉發前的 {@code UdpConnection.isRelevantTo}。 */
    public static boolean relevant(UdpConnection connection, float x, float y) {
        return !(refused instanceof ReceiveModDataPacket) && connection.isRelevantTo(x, y);
    }

    // ---- 內部 ----

    private static void vanilla(KahluaTable table, ByteBuffer input, int worldVersion) throws IOException {
        if (input == null) {
            table.wipe();
        } else {
            table.load(input, worldVersion);
        }
    }

    /** IsoAnimal 繼承 IsoPlayer：動物不算玩家，走一般的鍵守門。 */
    private static boolean foreignPlayer(Object tg, IConnection c) {
        return tg instanceof IsoPlayer player && !(tg instanceof IsoAnimal) && (c == null || !c.hasPlayer(player));
    }

    /** parse 沒寫表的物件封包：目標是別人的玩家（或判不出來）就記一行，enforce 回 true＝不轉發。 */
    private static boolean unjudgedForeign(ObjectModDataPacket p) {
        announce();
        judgedBy[1]++;
        IConnection c = sender;
        packet = null;
        sender = null;
        target = null;
        boolean enforce = MODE == ENFORCE;
        if (isExempt(c)) {
            exempt++;
            exemptBy[1]++;
            return false;
        }
        Object tg = null;
        boolean isForeign;
        try {
            tg = p.movingObject.getObject();
            isForeign = foreignPlayer(tg, c);
        } catch (RuntimeException | LinkageError e) {
            anomalies++;
            report(p, c, tg, null, "reason=" + e.getClass().getSimpleName(), enforce ? "dropped" : "logged", REFUSAL);
            return enforce;
        }
        if (!isForeign) {
            return false;
        }
        foreign++;
        report(p, c, tg, null, "foreign", enforce ? "refused" : "logged", REFUSAL);
        return enforce;
    }

    private static void guarded(KahluaTable table, ByteBuffer input, int worldVersion) throws IOException {
        announce();
        INetworkPacket p = packet;
        judgedBy[kind(p)]++;
        IConnection c = sender;
        Object tg = target;
        packet = null;
        sender = null;
        target = null;
        boolean enforce = MODE == ENFORCE;

        if (isExempt(c)) {
            exempt++;
            exemptBy[kind(p)]++;
            vanilla(table, input, worldVersion);
            return;
        }
        // 判斷與快照自己一個 try，原版呼叫不在裡面：這裡的 catch 不會接走原版丟的例外
        HashMap<Object, Object> snap = null;
        boolean foreignPlayer = false;
        String failure = null;
        try {
            if (tg == null && p instanceof ObjectModDataPacket o) {
                tg = o.movingObject.getObject();
            }
            foreignPlayer = foreignPlayer(tg, c);
            if (!foreignPlayer) {
                snap = snapshot(table);
            }
        } catch (RuntimeException | LinkageError e) {
            failure = e.getClass().getSimpleName();
        }
        if (foreignPlayer || failure != null) {
            if (failure != null) {
                anomalies++;
            } else {
                foreign++;
            }
            if (enforce) {
                refused = p;   // 整包不套用也不清；load／wipe 是封包最後一個欄位，不讀不會錯位
            }
            report(p, c, tg, null, failure != null ? "reason=" + failure : "foreign",
                    !enforce ? "logged" : failure != null ? "dropped" : "refused", REFUSAL);
            if (!enforce) {
                vanilla(table, input, worldVersion);
            }
            return;
        }
        try {
            vanilla(table, input, worldVersion);
        } catch (RuntimeException e) {
            // 原版先清空才讀：資料壞掉時保留鍵也要補回，再把原版的例外原樣丟出去
            try {
                settle(table, snap, p, c, tg, enforce);
            } catch (RuntimeException | LinkageError x) {
                anomalies++;
            }
            throw e;
        }
        settle(table, snap, p, c, tg, enforce);
    }

    /** 表自己的頂層內容（不含 metatable 帶來的）。值只留參照：原版的 load 先 wipe 頂層，巢狀的舊表物件不受影響。 */
    private static HashMap<Object, Object> snapshot(KahluaTable table) {
        HashMap<Object, Object> out = new HashMap<>();
        KahluaTableIterator it = table.iterator();
        while (it.advance()) {
            out.put(it.getKey(), it.getValue());
        }
        return out;
    }

    /** 比對並（enforce）改回保留鍵。比對失敗時 enforce 把整張表還原成套用前的樣子（等於這包沒收）。 */
    private static void settle(KahluaTable table, HashMap<Object, Object> snap, INetworkPacket p, IConnection c, Object tg,
            boolean enforce) {
        ArrayList<Object[]> ops;
        try {
            ops = collect(snap, table);
        } catch (RuntimeException | LinkageError e) {
            anomalies++;
            if (enforce) {
                refused = p;
                try {
                    table.wipe();
                    for (Map.Entry<Object, Object> old : snap.entrySet()) {
                        table.rawset(old.getKey(), old.getValue());
                    }
                } catch (RuntimeException | LinkageError x) {
                    // 還原也失敗：表可能只還原一半，不能當成一般的 dropped；記一行後把例外丟出去，這一包的處理到此為止。
                    // 原版主迴圈只接 Exception：LinkageError 原樣丟出去伺服器主執行緒會結束，包成 RuntimeException 再丟
                    anomalies++;
                    report(p, c, tg, null, "reason=" + x.getClass().getSimpleName(), "restore-failed", REFUSAL);
                    throw x instanceof RuntimeException r ? r : new IllegalStateException(x);
                }
            }
            report(p, c, tg, null, "reason=" + e.getClass().getSimpleName(), enforce ? "dropped" : "logged", REFUSAL);
            return;
        }
        // 先全部寫回，記錄放最後：組記錄字串失敗不能讓後面的鍵沒補到
        boolean counted = false;
        boolean onlyDel = true;
        for (int i = 0; i < ops.size(); i++) {
            Object[] op = ops.get(i);
            Object kind = op[0];
            if (kind == ADD) {
                adds++;
                onlyDel = false;
                counted = true;
            } else if (kind == SET) {
                sets++;
                onlyDel = false;
                counted = true;
            } else if (kind == DEL) {
                dels++;
                counted = true;
            }
            if (enforce) {
                ((KahluaTable) op[1]).rawset(op[2], op[3]);   // add 的舊值是 null＝拿掉
            }
        }
        if (counted) {
            report(p, c, tg, ops, null, enforce ? "restored" : "logged", onlyDel ? DEL_ONLY : GENERAL);
        }
    }

    /**
     * 回傳每筆 {kind, 要寫回的表, 鍵, 伺服器舊值, 路徑, 封包值}；純讀，不改表。只看表自己的鍵：{@code rawget} 會退到
     * metatable，別的物件共用的表不能當成這一包帶來的。成本與兩張表的大小成正比。
     */
    private static ArrayList<Object[]> collect(HashMap<Object, Object> snap, KahluaTable now) {
        ArrayList<Object[]> ops = new ArrayList<>();
        HashSet<Object> seen = new HashSet<>();
        HashMap<Object, Object> parents = null;
        KahluaTableIterator it = now.iterator();
        while (it.advance()) {
            Object key = it.getKey();
            if (TOP.matches(key)) {
                seen.add(key);
                if (snap.containsKey(key)) {
                    compare(ops, now, key, snap.get(key), it.getValue(), (String) key);
                } else {
                    ops.add(new Object[] {ADD, now, key, null, key, it.getValue()});
                }
            } else if (NESTED.containsKey(key)) {
                if (parents == null) {
                    parents = new HashMap<>();
                }
                parents.put(key, it.getValue());
            }
        }
        for (Map.Entry<Object, Object> old : snap.entrySet()) {
            if (TOP.matches(old.getKey()) && !seen.contains(old.getKey())) {
                ops.add(new Object[] {DEL, now, old.getKey(), old.getValue(), old.getKey(), null});
            }
        }
        for (Map.Entry<String, Rules> nested : NESTED.entrySet()) {
            String parent = nested.getKey();
            Rules rules = nested.getValue();
            if (TOP.matches(parent)) {
                continue;   // 整個父鍵已經保留
            }
            KahluaTable was = snap.get(parent) instanceof KahluaTable t ? t : null;
            Object got = parents == null ? null : parents.get(parent);
            if (got == was) {
                continue;
            }
            if (got instanceof KahluaTable sent) {
                HashMap<Object, Object> fresh = own(sent, rules);
                if (was != null) {
                    KahluaTableIterator old = was.iterator();
                    while (old.advance()) {
                        Object key = old.getKey();
                        if (!rules.matches(key)) {
                            continue;
                        }
                        if (fresh.containsKey(key)) {
                            compare(ops, sent, key, old.getValue(), fresh.remove(key), parent + "." + key);
                        } else {
                            ops.add(new Object[] {DEL, sent, key, old.getValue(), parent + "." + key, null});
                        }
                    }
                }
                for (Map.Entry<Object, Object> added : fresh.entrySet()) {
                    ops.add(new Object[] {ADD, sent, added.getKey(), null, parent + "." + added.getKey(), added.getValue()});
                }
            } else if (was != null && hasOwn(was, rules)) {
                // 父表不見或被換成不是表的值：整個舊父表放回（連同裡面清單外的鍵）
                ops.add(new Object[] {got == null ? DEL : SET, now, parent, was, parent + ".*", got});
            }
        }
        return ops;
    }

    private static void compare(ArrayList<Object[]> ops, KahluaTable owner, Object key, Object old, Object got, String path) {
        if (old == got) {
            return;
        }
        if (differs(old, got, 0) == DIFFERENT) {
            ops.add(new Object[] {SET, owner, key, old, path, got});
        } else if (old instanceof KahluaTable) {
            ops.add(new Object[] {KEEP, owner, key, old, path, got});
        }
    }

    /** 兩份 Lua 值的內容比較（表逐鍵遞迴）；超過 {@link #MAX_DEPTH} 層不比，回 {@link #TOO_DEEP}。 */
    private static int differs(Object a, Object b, int depth) {
        if (a == b) {
            return SAME;
        }
        if (a == null || b == null) {
            return DIFFERENT;
        }
        if (!(a instanceof KahluaTable x) || !(b instanceof KahluaTable y)) {
            return a.equals(b) ? SAME : DIFFERENT;
        }
        if (depth >= MAX_DEPTH) {
            return TOO_DEEP;
        }
        if (x.size() != y.size()) {
            return DIFFERENT;
        }
        int result = SAME;
        KahluaTableIterator it = x.iterator();
        while (it.advance()) {
            int inner = differs(it.getValue(), y.rawget(it.getKey()), depth + 1);
            if (inner == DIFFERENT) {
                return DIFFERENT;
            }
            if (inner == TOO_DEEP) {
                result = TOO_DEEP;
            }
        }
        return result;
    }

    /** 表自己的鍵裡命中規則的那些。 */
    private static HashMap<Object, Object> own(KahluaTable table, Rules rules) {
        HashMap<Object, Object> out = new HashMap<>();
        KahluaTableIterator it = table.iterator();
        while (it.advance()) {
            if (rules.matches(it.getKey())) {
                out.put(it.getKey(), it.getValue());
            }
        }
        return out;
    }

    private static boolean hasOwn(KahluaTable table, Rules rules) {
        KahluaTableIterator it = table.iterator();
        while (it.advance()) {
            if (rules.matches(it.getKey())) {
                return true;
            }
        }
        return false;
    }

    private static boolean isExempt(IConnection c) {
        try {
            Role role = c != null ? c.getRole() : null;
            return role != null && role.hasCapability(Capability.UseDebugContextMenu);
        } catch (RuntimeException | LinkageError e) {
            anomalies++;
            return false;
        }
    }

    private static void announce() {
        if (announced) {
            return;
        }
        announced = true;
        try {
            DebugLog.log(TAG + " 首次生效 mode=" + (MODE == ENFORCE ? "enforce" : "observe") + " keys=" + DEFAULT_KEYS
                    + " extra=" + System.getProperty("mdc.objectModDataExtraKeys", "") + " ignoredSpecs=" + ignoredSpecs + ".");
        } catch (RuntimeException | LinkageError e) {
            anomalies++;
        }
    }

    /** 一包一行。{@code ops} 不是 null 時印 {@code ops=…}，否則印 {@code what}（{@code foreign} 或 {@code reason=…}）。 */
    private static void report(INetworkPacket p, IConnection c, Object tg, ArrayList<Object[]> ops, String what, String action,
            int bucket) {
        reportedBy[kind(p)]++;
        try {
            if (!allowLine(bucket)) {
                return;
            }
            String name = p == null ? "?" : p.getClass().getSimpleName();
            UdpConnection udp = c instanceof UdpConnection u ? u : null;
            float[] at = position(tg);
            DebugLog.log(TAG + " pkt=" + name + " target=" + where(tg, at) + " " + (ops != null ? shown(ops) : what)
                    + " dist=" + distance(udp, at) + " connectionPlayers=" + MdcTimedActionProbe.connectionPlayers(udp)
                    + " action=" + action + " add=" + adds + " set=" + sets + " del=" + dels + " foreign=" + foreign
                    + " exempt=" + exempt + " suppressed=" + suppressed + " anomalies=" + anomalies + ".");
        } catch (RuntimeException | LinkageError e) {
            anomalies++;
        }
    }

    /** 每 5 分鐘一行累計摘要；第一次只記起點。{@code seen} 減 {@code judged}＝進了 parse 卻沒走到判斷的包（目標不存在或解析提前中止）。 */
    private static void stats() {
        try {
            long now = System.nanoTime();
            if (statsAtNs == 0L) {
                statsAtNs = now;
                return;
            }
            if (now - statsAtNs < STATS_NS) {
                return;
            }
            statsAtNs = now;   // 先推進：記錄失敗也不會每包重試
            StringBuilder line = new StringBuilder(TAG).append(" stats mode=").append(MODE == ENFORCE ? "enforce" : "observe");
            for (int k = 0; k < 4; k++) {
                if (k == 3 && seenBy[3] + judgedBy[3] + exemptBy[3] + reportedBy[3] == 0) {
                    continue;
                }
                line.append(k == 0 ? " " : "; ").append(KIND_NAMES[k]).append(" seen=").append(seenBy[k]).append(" judged=")
                        .append(judgedBy[k]).append(" exempt=").append(exemptBy[k]).append(" reported=").append(reportedBy[k]);
            }
            DebugLog.log(line.append("; add=").append(adds).append(" set=").append(sets).append(" del=").append(dels)
                    .append(" foreign=").append(foreign).append(" suppressed=").append(suppressed).append(" anomalies=").append(anomalies)
                    .append('.').toString());
        } catch (RuntimeException | LinkageError e) {
            anomalies++;
        }
    }

    private static String shown(ArrayList<Object[]> ops) {
        StringBuilder out = new StringBuilder("ops=");
        int n = 0;
        for (int i = 0; i < ops.size(); i++) {
            Object[] op = ops.get(i);
            if (op[0] == KEEP) {
                continue;
            }
            if (n < MAX_OPS_SHOWN) {
                if (n > 0) {
                    out.append(',');
                }
                out.append(op[0]).append(':').append(clean(String.valueOf(op[4]), 48));
                if (op[0] == SET) {
                    out.append('(').append(brief(op[3])).append('>').append(brief(op[5])).append(')');
                }
            }
            n++;
        }
        if (n > MAX_OPS_SHOWN) {
            out.append(",+").append(n - MAX_OPS_SHOWN);
        }
        return out.toString();
    }

    /** 只印字串、數字、布林的內容；其他值只印種類（不呼叫來路不明的 toString）。 */
    private static String brief(Object value) {
        if (value == null) {
            return "nil";
        }
        if (value instanceof KahluaTable) {
            return "table";
        }
        if (value instanceof String || value instanceof Double || value instanceof Boolean) {
            return clean(value.toString(), 24);
        }
        return value.getClass().getSimpleName();
    }

    /** 鍵與值是客戶端給的：把這一行用來分隔欄位的字元換掉，免得一行裡被塞進假的項目。 */
    private static String clean(String raw, int max) {
        return MdcTimedActionProbe.safeName(raw, max).replace(',', '_').replace(':', '_').replace('(', '_').replace(')', '_')
                .replace('>', '_').replace('=', '_');
    }

    /** 目標的 x、y、z；算不出來（沒有格子的物件）是 null。 */
    private static float[] position(Object tg) {
        if (tg instanceof IsoGridSquare sq) {
            return new float[] {sq.getX(), sq.getY(), sq.getZ()};
        }
        if (tg instanceof IsoObject o && (o instanceof IsoMovingObject || o.getSquare() != null)) {
            return new float[] {o.getX(), o.getY(), o.getZ()};
        }
        return null;
    }

    private static String where(Object tg, float[] at) {
        String name = tg == null ? "?" : tg.getClass().getSimpleName();
        return at == null ? name + "@?" : name + "@" + (int) at[0] + "," + (int) at[1] + "," + (int) at[2];
    }

    /** 連線上最近的玩家到目標的水平格數（兩軸取大）；算不出來是 {@code ?}。 */
    private static String distance(UdpConnection udp, float[] at) {
        if (udp == null || udp.players == null || at == null) {
            return "?";
        }
        float best = Float.MAX_VALUE;
        for (IsoPlayer player : udp.players) {
            if (player != null) {
                best = Math.min(best, Math.max(Math.abs(player.getX() - at[0]), Math.abs(player.getY() - at[1])));
            }
        }
        return best == Float.MAX_VALUE ? "?" : String.valueOf((int) best);
    }

    private static boolean allowLine(int bucket) {
        long now = System.nanoTime();
        if (windowStartNs[bucket] == 0L || now - windowStartNs[bucket] >= WINDOW_NS) {
            windowStartNs[bucket] = now;
            windowCount[bucket] = 0;
        }
        if (windowCount[bucket] >= WINDOW_CAP[bucket]) {
            suppressed++;
            return false;
        }
        windowCount[bucket]++;
        return true;
    }

    private static int mode() {
        String raw = System.getProperty("mdc.objectModDataGuard", "observe").trim();
        if ("0".equals(raw) || "off".equalsIgnoreCase(raw)) {
            return OFF;
        }
        return "enforce".equalsIgnoreCase(raw) ? ENFORCE : OBSERVE;
    }

    /**
     * 寫錯的條目（只有 {@code *}、點在頭尾、兩層以上）略過並計數：頂層的 {@code *} 會把所有鍵都當成保留鍵。
     * {@code 父鍵.*} 有效：只保留那張父表裡的字串鍵。
     */
    private static void parse(String list) {
        for (String raw : list.split(",")) {
            String spec = raw.trim();
            if (spec.isEmpty()) {
                continue;
            }
            int dot = spec.indexOf('.');
            String rule = dot < 0 ? spec : spec.substring(dot + 1);
            if (dot == 0 || rule.isEmpty() || (dot < 0 && rule.equals("*")) || rule.indexOf('.') >= 0) {
                ignoredSpecs++;
                continue;
            }
            if (dot < 0) {
                TOP.add(spec);
            } else {
                Rules rules = NESTED.get(spec.substring(0, dot));
                if (rules == null) {
                    rules = new Rules();
                    NESTED.put(spec.substring(0, dot), rules);
                }
                rules.add(rule);
            }
        }
    }

    // ---- 測試存取器 ----

    /** {add, set, del, foreign, exempt, suppressed, anomalies}。 */
    static long[] countsForTest() {
        return new long[] {adds, sets, dels, foreign, exempt, suppressed, anomalies};
    }

    /** 測試用：把記錄額度的視窗歸零。 */
    static void resetLogWindowsForTest() {
        java.util.Arrays.fill(windowStartNs, 0L);
        java.util.Arrays.fill(windowCount, 0);
    }

    /** {seenBy, judgedBy, exemptBy, reportedBy}（各一份拷貝），索引同 {@link #KIND_NAMES}。 */
    static long[][] packetStatsForTest() {
        return new long[][] {seenBy.clone(), judgedBy.clone(), exemptBy.clone(), reportedBy.clone()};
    }

    /** 測試用：把摘要時鐘倒回滿 5 分鐘，下一包到達就印一行。 */
    static void rewindStatsClockForTest() {
        statsAtNs = System.nanoTime() - STATS_NS;
    }
}
