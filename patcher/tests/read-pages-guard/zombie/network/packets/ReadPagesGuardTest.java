package zombie.network.packets;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;

import se.krka.kahlua.j2se.KahluaTableImpl;
import se.krka.kahlua.vm.KahluaTable;
import zombie.characters.Capability;
import zombie.characters.IsoGameCharacter;
import zombie.characters.IsoPlayer;
import zombie.characters.Role;
import zombie.core.raknet.UdpConnection;
import zombie.core.raknet.UdpEngine;
import zombie.debug.DebugLog;
import zombie.debug.DebugType;
import zombie.debug.LogSeverity;
import zombie.inventory.InventoryItem;
import zombie.inventory.ItemContainer;
import zombie.inventory.types.Literature;
import zombie.iso.IsoGridSquare;
import zombie.network.GameServer;
import zombie.network.fields.ContainerID;

/**
 * W114 書本已讀頁數同步驗證（MdcReadPagesGuard）行為驗證。封包欄位直接設好，走 classpath 上的真 {@code processServer}（dist 內手術後的，
 * 或 vanilla 模式的 jar 原版），它再呼叫真 {@code setAlreadyReadPagesForCharacter}（手術後改道 charPages）。書是 Unsafe 配置的真
 * {@code Literature}，角色是 Unsafe 配置的真 {@code IsoPlayer}（已讀紀錄是真的 readBooks）。
 * argv：{@code on}（出貨組態）／{@code observe}／{@code off}（kill switch）／{@code w112off}、{@code w102off}（另外兩刀關掉時這刀照擋）／
 * {@code vanilla}（classpath 不含 dist，原版負對照）／{@code logthrow}（日誌串流一寫就拋例外：保護照做、Error 照常外拋），自驗。
 */
public final class ReadPagesGuardTest {

    private static final String TAG = "[MinidoracatJavaPatch][ReadPagesGuard]";
    private static final String GUARD = "zombie.network.packets.MdcReadPagesGuard";
    private static final String ECON = "MinidoracatEconomy";
    private static final java.io.PrintStream OUT = System.out;
    private static final ContainerID.ContainerType INV = ContainerID.ContainerType.PlayerInventory;
    private static final ContainerID.ContainerType BAG = ContainerID.ContainerType.InventoryContainer;
    private static final ContainerID.ContainerType WORLD = ContainerID.ContainerType.IsoObject;

    private static int failed;
    private static IsoPlayer me;
    private static UdpConnection conn;
    private static UdpConnection admin;
    private static boolean oom;
    private static int nextId = 100;

    public static void main(String[] args) throws Exception {
        String mode = args.length > 0 ? args[0] : "on";
        boolean guard = "on".equals(mode) || "w112off".equals(mode) || "w102off".equals(mode) || "logthrow".equals(mode);
        boolean observe = "observe".equals(mode);
        String packetFrom = SyncItemFieldsPacket.class.getProtectionDomain().getCodeSource().getLocation().getPath();
        if ("vanilla".equals(mode)) {
            boolean absent;
            try {
                Class.forName(GUARD);
                absent = false;
            } catch (ClassNotFoundException e) {
                absent = true;
            }
            expect("自驗：vanilla＝封包類別來自 jar（" + packetFrom + "）、classpath 沒有 helper", absent && packetFrom.endsWith(".jar"));
        } else {
            int want = guard ? 2 : observe ? 1 : 0;
            expect("自驗：argv=" + mode + " 與 helper 模式 " + staticInt("MODE") + " 相符、封包類別來自 dist（" + packetFrom + "）",
                    staticInt("MODE") == want && !packetFrom.endsWith(".jar"));
            if ("w112off".equals(mode)) {
                Field f = Class.forName("zombie.network.packets.MdcItemStatsGuard").getDeclaredField("MODE");
                f.setAccessible(true);
                expect("自驗：w112off 真的關掉 W112", f.getInt(null) == 0);
            } else if ("w102off".equals(mode)) {
                Field f = Class.forName("zombie.network.packets.MdcItemModDataGuard").getDeclaredField("KEYS");
                f.setAccessible(true);
                expect("自驗：w102off 真的關掉 W102（保留鍵清單是空的）", ((String[]) f.get(null)).length == 0);
            }
        }
        GameServer.server = true;
        UdpEngine engine = alloc(UdpEngine.class);
        setField(UdpEngine.class, engine, "connections", new ArrayList<UdpConnection>());
        GameServer.udpEngine = engine;
        me = player((short) 7, "tester");
        conn = conn(me, null);
        Role editor = new Role("editor");
        editor.addCapability(Capability.EditItem);
        IsoPlayer adm = player((short) 8, "admin");
        admin = conn(adm, editor);
        if ("logthrow".equals(mode)) {
            logThrow();
            return;
        }
        ByteArrayOutputStream log = captureLog();
        IsoPlayer other = player((short) 9, "other");
        int refused = 0;
        int quiet = 0;
        int lines = 0;

        // ---- 送出者自己的主背包（容器 parent 是送出者的玩家）----
        Literature b = book("BookA", 0);
        send(b, INV, me, me, conn, 220);
        expect("自己背包 物品 0、紀錄 0、送 220：物品 " + b.getAlreadyReadPages() + "、紀錄 " + rec(me, b),
                guard ? b.getAlreadyReadPages() == 0 && rec(me, b) == 0 : b.getAlreadyReadPages() == 220 && rec(me, b) == 220);
        refused++;
        lines++;

        b = book("BookB", 50);
        setRec(me, b, 50);
        send(b, INV, me, me, conn, 10);
        expect("自己背包 變低 50→10：物品照收、紀錄 " + rec(me, b) + "（on 不收）",
                b.getAlreadyReadPages() == 10 && rec(me, b) == (guard ? 50 : 10));
        refused++;
        quiet++;   // 只有角色那邊被拒：只計數

        b = book("BookC", 30);
        setRec(me, b, 30);
        send(b, INV, me, me, conn, 30);
        expect("自己背包 相等 30：不變、不計數", b.getAlreadyReadPages() == 30 && rec(me, b) == 30);

        b = book("BookD", 5);
        setRec(me, b, 5);
        send(b, INV, me, me, conn, -3);
        expect("自己背包 負數 -3：物品 " + b.getAlreadyReadPages() + "、紀錄 " + rec(me, b),
                guard ? b.getAlreadyReadPages() == 5 && rec(me, b) == 5 : b.getAlreadyReadPages() == -3 && rec(me, b) == -3);
        refused++;
        lines++;

        b = book("BookU", 0);
        send(b, INV, me, me, conn, -1);
        expect("自己背包 0 送 -1（負數只差 1 也記行）：物品 " + b.getAlreadyReadPages() + "、紀錄 " + rec(me, b),
                guard ? b.getAlreadyReadPages() == 0 && rec(me, b) == 0 : b.getAlreadyReadPages() == -1 && rec(me, b) == -1);
        refused++;
        lines++;

        b = book("BookE", 220);   // 物品 220、我的紀錄 0，客戶端原樣回送 220
        send(b, INV, me, me, conn, 220);
        expect("物品 220、我的紀錄 0、送 220：物品 " + b.getAlreadyReadPages() + "、紀錄 " + rec(me, b),
                b.getAlreadyReadPages() == 220 && rec(me, b) == (guard ? 0 : 220));
        refused++;
        quiet++;   // 只有角色那邊被拒：只計數

        b = book("BookF", 5);
        setRec(me, b, 100);
        send(b, INV, me, me, conn, 100);
        expect("物品 5、紀錄 100、送 100：物品 " + b.getAlreadyReadPages() + "、紀錄 " + rec(me, b)
                        + "（紀錄用封包原值判，不被改回的物品值降低）",
                b.getAlreadyReadPages() == (guard ? 5 : 100) && rec(me, b) == 100);
        refused++;
        lines++;

        b = book("BookG", 0);
        int before = readBooks(me).size();
        send(b, INV, me, me, conn, 3);
        expect("沒有這本的紀錄、送 3：on 不用高值新增紀錄（筆數 " + before + "→" + readBooks(me).size() + "）",
                guard ? readBooks(me).size() == before && rec(me, b) == 0 && b.getAlreadyReadPages() == 0 : rec(me, b) == 3);
        refused++;
        lines++;

        b = book("BookH", 40);
        setRec(me, b, 40);
        send(b, INV, me, me, conn, 41);
        expect("自己背包 差 1（40→41）：on 照擋", b.getAlreadyReadPages() == (guard ? 40 : 41) && rec(me, b) == (guard ? 40 : 41));
        refused++;
        quiet++;

        b = book("BookV", 0);   // 同一本技能書的另一本、沒讀過：標最愛也會送頁數 0
        setRec(me, b, 220);
        SyncItemFieldsPacket fav = packet(b, INV, me, me);
        fav.isFavorite = true;
        fav.processServer(null, conn);
        expect("沒讀過的第二本標最愛、紀錄 220、送 0：物品 " + b.getAlreadyReadPages() + "、紀錄 " + rec(me, b) + "（原版歸零）、最愛 " + b.isFavorite(),
                b.getAlreadyReadPages() == 0 && rec(me, b) == (guard ? 220 : 0) && b.isFavorite());
        refused++;
        quiet++;   // 只有角色那邊被拒：只計數

        // ---- 背包裡的袋子（parent 是 null：原版不寫角色紀錄）----
        b = book("BookI", 0);
        setRec(me, b, 7);
        send(b, BAG, null, me, conn, 50);
        expect("袋子 變高 0→50：物品 " + b.getAlreadyReadPages() + "、紀錄不動 " + rec(me, b),
                b.getAlreadyReadPages() == (guard ? 0 : 50) && rec(me, b) == 7);
        refused++;
        lines++;

        b = book("BookJ", 50);
        send(b, BAG, null, me, conn, 10);
        expect("袋子 變低 50→10：各模式照收", b.getAlreadyReadPages() == 10);

        b = book("BookT", 0);   // 容器 parent 是送出者自己的袋子：照自己背包的規則
        send(b, BAG, me, me, conn, 220);
        expect("袋子、parent 是自己、送 220：物品 " + b.getAlreadyReadPages() + "、紀錄 " + rec(me, b),
                guard ? b.getAlreadyReadPages() == 0 && rec(me, b) == 0 : b.getAlreadyReadPages() == 220 && rec(me, b) == 220);
        refused++;
        lines++;

        // ---- 世界容器：兩個方向都留伺服器的 ----
        b = book("BookK", 0);
        send(b, WORLD, null, null, conn, 50);
        expect("世界容器 變高 0→50：物品 " + b.getAlreadyReadPages(), b.getAlreadyReadPages() == (guard ? 0 : 50));
        refused++;
        lines++;

        b = book("BookL", 50);
        send(b, WORLD, null, null, conn, 10);
        expect("世界容器 變低 50→10：物品 " + b.getAlreadyReadPages(), b.getAlreadyReadPages() == (guard ? 50 : 10));
        refused++;
        lines++;

        b = book("BookS", 50);   // 世界型的 ContainerID 帶著送出者、容器 parent 也是送出者：角色紀錄只在 own 型才寫
        setRec(me, b, 50);
        send(b, WORLD, me, me, conn, 10);
        expect("世界容器、parent 是自己、送 10：物品 " + b.getAlreadyReadPages() + "、紀錄 " + rec(me, b),
                guard ? b.getAlreadyReadPages() == 50 && rec(me, b) == 50 : b.getAlreadyReadPages() == 10 && rec(me, b) == 10);
        refused++;
        lines++;

        // ---- 容器的 parent 是別的角色 ----
        b = book("BookM", 0);
        send(b, BAG, other, me, conn, 220);
        expect("parent 是別的角色、送 220：對方紀錄 " + rec(other, b) + "、物品 " + b.getAlreadyReadPages(),
                guard ? rec(other, b) == 0 && b.getAlreadyReadPages() == 0 : rec(other, b) == 220 && b.getAlreadyReadPages() == 220);
        refused++;
        lines++;

        b = book("BookN", 100);
        setRec(other, b, 100);
        send(b, BAG, other, me, conn, 0);
        expect("parent 是別的角色、送 0：對方紀錄 " + rec(other, b) + "（on 不寫）、物品變低照收 " + b.getAlreadyReadPages(),
                b.getAlreadyReadPages() == 0 && rec(other, b) == (guard ? 100 : 0));
        refused++;
        quiet++;

        // ---- begin 判完、原版沒走到 charPages（例如 processServer 中途出例外）：下一包（EditItem）要用自己的判定 ----
        if (!"vanilla".equals(mode)) {
            Literature r1 = book("BookR", 7);
            setRec(me, r1, 7);
            SyncItemFieldsPacket rp = packet(r1, INV, me, me);
            rp.alreadyReadPages = 7;
            Class.forName(GUARD).getMethod("begin", SyncItemFieldsPacket.class, UdpConnection.class).invoke(null, rp, conn);
            Literature r2 = book("BookR", 0);
            send(r2, INV, adm, adm, admin, 220);
            expect("begin 判完（要寫 7）沒走到 charPages 後 EditItem 一包：紀錄 " + rec(adm, r2) + "（on 不寫，也不是殘留的 7）",
                    rec(adm, r2) == (guard ? 0 : 220));
            refused++;
            quiet++;
        }

        // ---- EditItem：物品頁數照原版，角色紀錄和一般玩家一樣只由伺服器改 ----
        b = book("BookO", 0);
        send(b, INV, me, me, conn, 220);
        refused++;
        lines++;
        Literature a = book("BookO", 0);
        send(a, INV, adm, adm, admin, 220);
        expect("被拒一包後 EditItem 一包：物品照原版 " + a.getAlreadyReadPages() + "、紀錄 " + rec(adm, a),
                a.getAlreadyReadPages() == 220 && rec(adm, a) == (guard ? 0 : 220));
        refused++;
        quiet++;   // 只有角色那邊被拒：只計數

        b = book("BookW", 0);
        setRec(adm, b, 220);
        fav = packet(b, INV, adm, adm);
        fav.isFavorite = true;
        fav.processServer(null, admin);
        expect("EditItem 把沒讀過的第二本標最愛、紀錄 220、送 0：紀錄 " + rec(adm, b) + "（原版歸零）、最愛 " + b.isFavorite(),
                rec(adm, b) == (guard ? 220 : 0) && b.isFavorite());
        refused++;
        quiet++;

        b = book("BookY", 0);
        send(b, WORLD, null, null, admin, 50);
        expect("EditItem 改世界容器裡的書 0→50：照原版 " + b.getAlreadyReadPages(), b.getAlreadyReadPages() == 50);

        // ---- 不是書：不碰 ----
        if (!"vanilla".equals(mode)) {
            long r0 = (long) accessor("refusedForTest");
            Plain plain = alloc(Plain.class);
            plain.id = nextId++;
            field(InventoryItem.class, "table").set(plain, new KahluaTableImpl(new LinkedHashMap<>()));
            field(InventoryItem.class, "conditionMax").setInt(plain, 10);
            plain.setConditionWhileLoading(10);   // 耐久 0 會走原版壞掉流程（要 script）
            SyncItemFieldsPacket p = packet(plain, INV, me, me);
            p.alreadyReadPages = 99;
            p.processServer(null, conn);
            expect("不是書：不計數、封包欄位不動", (long) accessor("refusedForTest") == r0 && p.alreadyReadPages == 99);
        }

        // ---- 同一包帶 W102 保留鍵、W112 耐久與頁數：三刀各自生效 ----
        boolean w102 = !"vanilla".equals(mode) && !"w102off".equals(mode);
        boolean w112 = !"vanilla".equals(mode) && !"w112off".equals(mode);   // observe、off 只帶這刀的旗標，W112 照預設 on
        b = book("BookP", 0);
        b.setConditionWhileLoading(1);
        b.getModData().rawset(ECON, "server");
        SyncItemFieldsPacket p = packet(b, INV, me, me);
        p.condition = 10;
        p.moddata = table(ECON, "client");
        p.alreadyReadPages = 220;
        p.processServer(null, conn);
        expect("同一包三刀：保留鍵 " + b.getModData().rawget(ECON) + "（W102 " + (w102 ? "開" : "關") + "）、耐久 " + b.getCondition()
                        + "（W112 " + (w112 ? "開" : "關") + "）、頁數 " + b.getAlreadyReadPages() + "／紀錄 " + rec(me, b),
                (w102 ? "server" : "client").equals(b.getModData().rawget(ECON)) && b.getCondition() == (w112 ? 1 : 10)
                && b.getAlreadyReadPages() == (guard ? 0 : 220) && rec(me, b) == (guard ? 0 : 220));
        refused++;
        lines++;

        // ---- helper 中途例外（角色的已讀紀錄表是 null）：on 角色不寫、物品留伺服器的、不外拋；其他模式照原版外拋 ----
        IsoPlayer broken = player((short) 10, "broken");
        setField(IsoGameCharacter.class, broken, "readBooks", null);
        b = book("BookQ", 5);
        Throwable t = null;
        try {
            send(b, INV, broken, broken, conn(broken, null), 220);
        } catch (Throwable e) {
            t = e;
        }
        expect("helper 例外：物品 " + b.getAlreadyReadPages() + "、外拋 " + t,
                guard ? t == null && b.getAlreadyReadPages() == 5 : t instanceof NullPointerException);

        // ---- 計數與記錄 ----
        if (guard || observe) {
            String verb = guard ? " kept " : " logged ";
            List<String> kept = rows(log, verb);
            expect("refused=" + accessor("refusedForTest") + "（預期 " + refused + "）、quiet=" + accessor("quietForTest") + "（預期 " + quiet + "）",
                    (long) accessor("refusedForTest") == refused && (long) accessor("quietForTest") == quiet);
            expect(verb.trim() + " 行 " + kept.size() + "（預期 " + lines + "）", kept.size() == lines);
            expect("anomaly 1 行、anomalies=1", rows(log, " anomaly reason=NullPointerException").size() == 1
                    && (long) accessor("anomaliesForTest") == 1);
            expect("首次生效行 mode=" + (guard ? "on" : "observe") + " reflect=ok",
                    rows(log, TAG + " 首次生效 mode=" + (guard ? "on" : "observe") + " reflect=ok.").size() == 1);
            String first = kept.isEmpty() ? "" : kept.get(0);
            expect("記錄格式：" + first, first.contains(verb + "where=own item=Base.BookA#") && first.contains(" pages=220>0 char=0 connectionPlayers=")
                    && first.contains(" refused=1 quiet=0 suppressed=0 anomalies=0."));
            List<String> world = rows(log, verb + "where=world item=Base.BookL#");
            expect("世界容器變低也記行：" + world, world.size() == 1 && world.get(0).contains(" pages=10>50 char=- "));
        } else if ("off".equals(mode)) {
            expect("off：零計數、首次生效行寫 mode=off",
                    (long) accessor("refusedForTest") == 0 && rows(log, TAG + " 首次生效 mode=off reflect=ok.").size() == 1
                    && rows(log, " kept ", " logged ").isEmpty());
        }

        if (failed > 0) {
            OUT.println("read-pages-guard FAIL " + failed + " 項");
            System.exit(1);
        }
        OUT.println("read-pages-guard OK mode=" + mode);
    }

    /** 日誌鏈拋例外：保護照做、原版照常跑完、只計 anomalies；改拋 OutOfMemoryError 時照常外拋。 */
    private static void logThrow() throws Exception {
        DebugType.General.setLogSeverity(LogSeverity.All);
        DebugLog.getInstance().setStdOut(new java.io.OutputStream() {
            @Override
            public void write(int b) {
                explode();
            }

            @Override
            public void write(byte[] b, int off, int len) {
                explode();
            }
        });
        Throwable t = null;
        try {
            DebugLog.log("[ReadPagesGuardTest] self-check");
        } catch (Throwable e) {
            t = e;
        }
        expect("自驗：DebugLog.log 真的拋例外（" + t + "）", t instanceof IllegalStateException);
        t = null;
        Literature b = book("BookX", 0);
        try {
            send(b, INV, me, me, conn, 220);
        } catch (Throwable e) {
            t = e;
        }
        expect("首次生效與 kept 記錄拋例外：processServer 照常跑完、不外拋、物品與紀錄仍是 0、anomalies 2（" + t + "）",
                t == null && b.getAlreadyReadPages() == 0 && rec(me, b) == 0 && (long) accessor("anomaliesForTest") == 2);
        oom = true;
        t = null;
        try {
            send(book("BookY", 0), INV, me, me, conn, 220);
        } catch (Throwable e) {
            t = e;
        }
        expect("Error 照常外拋：日誌鏈拋 OutOfMemoryError 時不被吞，從 processServer 拋出（" + t + "）", t instanceof OutOfMemoryError);
        OUT.println(failed == 0 ? "read-pages-guard OK mode=logthrow" : "read-pages-guard FAIL " + failed + " 項");
        System.exit(failed == 0 ? 0 : 1);
    }

    private static void explode() {
        if (oom) {
            throw new OutOfMemoryError("<test> logger oom");
        }
        throw new IllegalStateException("<test> logger exploded");
    }

    // ---- 跑真 processServer ----

    private static void send(InventoryItem item, ContainerID.ContainerType type, IsoGameCharacter parent, IsoPlayer owner, UdpConnection c,
            int pages) throws Exception {
        SyncItemFieldsPacket p = packet(item, type, parent, owner);
        p.alreadyReadPages = pages;
        p.processServer(null, c);
    }

    /** 原版客戶端的欄位都照伺服器那件填（只改要測的欄位）；容器的 parent 與 ContainerID 的玩家照情境設。 */
    private static SyncItemFieldsPacket packet(InventoryItem item, ContainerID.ContainerType type, IsoGameCharacter parent, IsoPlayer owner)
            throws Exception {
        SyncItemFieldsPacket p = new SyncItemFieldsPacket();
        ContainerID cid = (ContainerID) field(SyncItemFieldsPacket.class, "containerId").get(p);
        ItemContainer box = alloc(ItemContainer.class);
        ArrayList<InventoryItem> list = new ArrayList<>();
        list.add(item);
        setField(ItemContainer.class, box, "items", list);
        box.parent = parent;
        setField(ContainerID.class, cid, "container", box);
        setField(ContainerID.class, cid, "containerType", type);
        if (owner != null) {
            cid.player.setPlayer(owner);
        }
        p.itemId = item.id;
        p.condition = item.getCondition();
        p.headCondition = item.getHeadCondition();
        p.haveBeenRepaired = item.getHaveBeenRepaired();
        p.uses = item.getCurrentUses();
        if (item instanceof Literature lit) {
            p.alreadyReadPages = lit.getAlreadyReadPages();
        }
        return p;
    }

    // ---- 替身 ----

    /** Literature 是 final：用 Unsafe 配置的真書，220 頁、耐久 10/10、modData 表先放好。 */
    private static Literature book(String type, int pages) throws Exception {
        Literature b = alloc(Literature.class);
        b.id = nextId++;
        field(InventoryItem.class, "conditionMax").setInt(b, 10);
        b.setConditionWhileLoading(10);
        field(InventoryItem.class, "table").set(b, new KahluaTableImpl(new LinkedHashMap<>()));
        setField(InventoryItem.class, b, "module", "Base");
        setField(InventoryItem.class, b, "type", type);
        setField(InventoryItem.class, b, "fullType", "Base." + type);
        field(Literature.class, "numberOfPages").setInt(b, 220);
        b.setAlreadyReadPages(pages);
        return b;
    }

    /** 不是書的物品：processServer 會動到的無關欄位蓋掉。 */
    public static class Plain extends InventoryItem {
        public Plain() {
            super(null, null, null, (String) null);
        }

        @Override public void setCustomName(boolean b) { }
        @Override public String getFullType() { return "Base.Plain"; }
    }

    private static int rec(IsoGameCharacter who, InventoryItem book) {
        return who.getAlreadyReadPages(book.getFullType());
    }

    private static void setRec(IsoGameCharacter who, InventoryItem book, int pages) {
        who.setAlreadyReadPages(book.getFullType(), pages);
    }

    @SuppressWarnings("unchecked")
    private static List<Object> readBooks(IsoGameCharacter who) throws Exception {
        return (List<Object>) field(IsoGameCharacter.class, "readBooks").get(who);
    }

    private static KahluaTable table(Object... kv) {
        KahluaTable t = new KahluaTableImpl(new LinkedHashMap<>());
        for (int i = 0; i < kv.length; i += 2) {
            t.rawset(kv[i], kv[i + 1]);
        }
        return t;
    }

    private static IsoPlayer player(short id, String name) throws Exception {
        IsoPlayer p = alloc(IsoPlayer.class);
        p.onlineId = id;
        p.username = name;
        Field ecs = findField(p.getClass(), "ecsComponentMap");
        ecs.setAccessible(true);
        ecs.set(p, new HashMap<>());
        p.square = alloc(IsoGridSquare.class);
        setField(IsoGameCharacter.class, p, "readBooks", new ArrayList<>());
        return p;
    }

    /** isRelevantTo 一律 true（原版要連線的 chunk 範圍）；其他照 UdpConnection。 */
    public static class Conn extends UdpConnection {
        public Conn() {
            super(null, 0L, 0);
        }

        @Override
        public boolean isRelevantTo(float x, float y) {
            return true;
        }
    }

    private static UdpConnection conn(IsoPlayer p, Role role) throws Exception {
        Conn c = alloc(Conn.class);
        c.players = new IsoPlayer[4];
        c.players[0] = p;
        c.setRole(role);
        return c;
    }

    private static int staticInt(String name) throws Exception {
        Field f = Class.forName(GUARD).getDeclaredField(name);
        f.setAccessible(true);
        return f.getInt(null);
    }

    private static Object accessor(String name) throws Exception {
        Method m = Class.forName(GUARD).getDeclaredMethod(name);
        m.setAccessible(true);
        return m.invoke(null);
    }

    private static ByteArrayOutputStream captureLog() {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        DebugType.General.setLogSeverity(LogSeverity.All);
        DebugLog.getInstance().setStdOut(buf);
        return buf;
    }

    private static List<String> rows(ByteArrayOutputStream log, String... any) {
        List<String> out = new ArrayList<>();
        for (String line : log.toString(StandardCharsets.UTF_8).split("\\R")) {
            for (String s : any) {
                if (line.contains(TAG) && line.contains(s)) {
                    out.add(line);
                    break;
                }
            }
        }
        return out;
    }

    private static Field field(Class<?> type, String name) throws Exception {
        Field f = findField(type, name);
        f.setAccessible(true);
        return f;
    }

    private static void setField(Class<?> type, Object target, String name, Object value) throws Exception {
        field(type, name).set(target, value);
    }

    private static Field findField(Class<?> type, String name) throws Exception {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                return c.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                // 往上找
            }
        }
        throw new NoSuchFieldException(name);
    }

    @SuppressWarnings({"deprecation", "removal", "unchecked"})
    private static <T> T alloc(Class<T> type) throws Exception {
        Field theUnsafe = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        return (T) ((sun.misc.Unsafe) theUnsafe.get(null)).allocateInstance(type);
    }

    private static void expect(String what, boolean ok) {
        OUT.println((ok ? "rpg pass  " : "rpg FAIL  ") + what);
        if (!ok) {
            failed++;
        }
    }

    private ReadPagesGuardTest() {}
}
