package zombie.network.packets;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import se.krka.kahlua.j2se.KahluaTableImpl;
import zombie.characters.Capability;
import zombie.characters.IsoPlayer;
import zombie.characters.Role;
import zombie.core.network.ByteBufferReader;
import zombie.core.network.ByteBufferWriter;
import zombie.core.raknet.UdpConnection;
import zombie.core.raknet.UdpEngine;
import zombie.debug.DebugLog;
import zombie.debug.DebugType;
import zombie.debug.LogSeverity;
import zombie.entity.Component;
import zombie.entity.GameEntity;
import zombie.entity.components.fluids.Fluid;
import zombie.entity.components.fluids.FluidContainer;
import zombie.inventory.InventoryItem;
import zombie.inventory.ItemContainer;
import zombie.inventory.types.Food;
import zombie.inventory.types.InventoryContainer;
import zombie.inventory.types.MapItem;
import zombie.iso.IsoCell;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoMovingObject;
import zombie.iso.IsoObject;
import zombie.iso.IsoWorld;
import zombie.iso.objects.IsoDeadBody;
import zombie.iso.objects.IsoWorldInventoryObject;
import zombie.network.GameServer;
import zombie.network.PacketTypes;
import zombie.network.ServerMap;
import zombie.network.fields.ContainerID;
import zombie.network.fields.character.ConnectionPlayer;
import zombie.vehicles.BaseVehicle;
import zombie.vehicles.VehicleManager;
import zombie.vehicles.VehiclePart;
import zombie.vehicles.VehicleParts;
import zombie.worldMap.symbols.WorldMapSymbols;
import zombie.worldMap.symbols.WorldMapTextSymbol;

/**
 * W127 物品同步封包的伺服器端驗證（MdcItemRangeGuard）。封包由真 {@code write} 寫成位元組，走真
 * {@code PacketType.onServerPacket}（授權、parse、一致性檢查、processServer、轉發），封包物件和正式流程一樣每條連線每種只有一個、重複使用。
 * 伺服器端的物品放在替身格子、櫃子、屍體、地上、車廂與車上的袋子裡，由真 {@code ContainerID.findObject} 解析。
 * argv：{@code observe}（不帶旗標＝出貨組態）／{@code on}／{@code off}／{@code w112off}（on，另把 W112 關掉）／{@code vanilla}
 * （classpath 不含 dist，原版負對照）／{@code logthrow}（on，日誌串流一寫就拋例外），自驗。
 */
public final class ItemRangeGuardTest {

    private static final String TAG = "[MinidoracatJavaPatch][ItemFieldRange]";
    private static final String GUARD = "zombie.network.packets.MdcItemRangeGuard";
    private static final java.io.PrintStream OUT = System.out;
    private static final String SENT = "W127-client-text";
    private static final float HX = 100.5F;
    private static final float HY = 100.5F;

    private static int failed;
    private static int nextId = 100;
    private static short nextVehicle = 1;
    private static boolean oom;
    private static boolean on;
    private static final Map<String, IsoGridSquare> SQUARES = new HashMap<>();
    private static IsoPlayer me;
    private static Conn conn;
    private static Conn other;
    private static PacketTypes.PacketType fieldsType;
    private static PacketTypes.PacketType statsType;

    public static void main(String[] args) throws Exception {
        String mode = args.length > 0 ? args[0] : "observe";
        on = "on".equals(mode) || "logthrow".equals(mode) || "w112off".equals(mode);
        boolean judged = on || "observe".equals(mode);
        boolean w112 = !"vanilla".equals(mode) && !"w112off".equals(mode);
        String from = SyncItemFieldsPacket.class.getProtectionDomain().getCodeSource().getLocation().getPath();
        if ("vanilla".equals(mode)) {
            boolean absent;
            try {
                Class.forName(GUARD);
                absent = false;
            } catch (ClassNotFoundException e) {
                absent = true;
            }
            expect("自驗：vanilla＝封包類別來自 jar（" + from + "）、classpath 沒有 helper", absent && from.endsWith(".jar"));
        } else {
            int want = on ? 2 : "observe".equals(mode) ? 1 : 0;
            Field m = field(Class.forName(GUARD), "MODE");
            expect("自驗：argv=" + mode + " 與 helper 模式 " + m.getInt(null) + " 相符、封包類別來自 dist（" + from + "）",
                    m.getInt(null) == want && !from.endsWith(".jar"));
            if ("observe".equals(mode)) {
                expect("自驗：observe 不帶旗標（出貨組態）", System.getProperty("mdc.itemFieldRange") == null);
            }
            expect("自驗：W112 " + (w112 ? "開（預設）" : "關"),
                    field(Class.forName("zombie.network.packets.MdcItemStatsGuard"), "MODE").getInt(null) == (w112 ? 2 : 0));
        }
        world();
        if ("logthrow".equals(mode)) {
            logThrow();
            return;
        }
        ByteArrayOutputStream log = captureLog();
        long over = 0;

        // ---- 每種容器：2 格內與 25 格外，SyncItemFields 與 ItemStats 各一次 ----
        for (Kind kind : Kind.values()) {
            int forwards = kind == Kind.FLOOR || kind == Kind.GROUND ? 1 : 0;   // 原版只轉發沒有 parent、有來源格子的容器
            at(me, HX + 2.0F, HY, 0.0F);
            Stub it = stub();
            int before = other.sent;
            sendFields(conn, target(kind, it, 100, 100, 0), it);
            expect(kind + " 2 格內 SyncItemFields：各模式都收、轉發 " + forwards + " 份（" + (other.sent - before) + "）",
                    SENT.equals(it.label) && other.sent == before + forwards);
            Food food = food();
            before = other.sent;
            sendStats(conn, target(kind, food, 100, 100, 0), food);
            expect(kind + " 2 格內 ItemStats：各模式都收並轉發 1 份", SENT.equals(food.getDisplayName()) && other.sent == before + 1);

            at(me, HX + 25.0F, HY, 0.0F);
            it = stub();
            before = other.sent;
            sendFields(conn, target(kind, it, 100, 100, 0), it);
            expect(kind + " 25 格外 SyncItemFields：" + (on ? "不收、不轉發" : "照原版收、轉發 " + forwards + " 份") + "（" + it.label + "）",
                    on ? "server".equals(it.label) && other.sent == before : SENT.equals(it.label) && other.sent == before + forwards);
            food = food();
            before = other.sent;
            sendStats(conn, target(kind, food, 100, 100, 0), food);
            expect(kind + " 25 格外 ItemStats：" + (on ? "不收、不轉發" : "照原版收並轉發"),
                    on ? "Server Apple".equals(food.getDisplayName()) && other.sent == before
                            : SENT.equals(food.getDisplayName()) && other.sent == before + 1);
            over += 2;
        }

        // ---- 封包物件重複使用：不收的一包之後，下一包近的照收；上一包的內容不會補套到這一包指的物品 ----
        at(me, HX + 1.0F, HY, 0.0F);
        Stub near = stub();
        sendFields(conn, target(Kind.CRATE, near, 100, 100, 0), near, SENT + "-1");
        at(me, HX + 25.0F, HY, 0.0F);
        Stub far = stub();
        SyncItemFieldsPacket pooled = (SyncItemFieldsPacket) conn.pooled.get(fieldsType);
        pooled.moddata = new KahluaTableImpl(new LinkedHashMap<>());   // 上一包留下的
        sendFields(conn, target(Kind.CRATE, far, 100, 100, 0), far, SENT + "-2");
        over++;
        expect("遠的那包處理完，封包物件" + (on ? "不留名稱、筆記、上一包的 modData（原版組「not consistent」字串時會用到）" : "照原版留著名稱與筆記"),
                on ? pooled.customName == null && pooled.customPages == null && pooled.moddata == null
                        : (SENT + "-2").equals(pooled.customName) && Map.of(1, SENT + "-2").equals(pooled.customPages));
        at(me, HX + 1.0F, HY, 0.0F);
        Stub again = stub();
        sendFields(conn, target(Kind.CRATE, again, 100, 100, 0), again, SENT + "-3");
        expect("近→遠→近：第一包收、第二包" + (on ? "不收" : "照原版收") + "、第三包收，各是自己的內容",
                (SENT + "-1").equals(near.label) && (on ? "server" : SENT + "-2").equals(far.label) && (SENT + "-3").equals(again.label));

        // ---- 不收的 ItemStats 之後，原版轉發自己袋子裡的東西會沿用上一包的座標：不能被改掉 ----
        at(me, HX, HY, 2.0F);
        Food upstairs = food();
        sendStats(conn, target(Kind.CRATE, upstairs, 100, 100, 0), upstairs);
        over++;
        at(me, HX, HY, 0.0F);
        Food packed = food();
        int seen = other.sent;
        sendStats(conn, ownBag(packed), packed);
        expect("高低差 2 的 ItemStats（" + (on ? "不收" : "照原版收") + "）之後，自己袋子裡的食物照收、旁人照收到 1 份",
                "Server Apple".equals(upstairs.getDisplayName()) == on && SENT.equals(packed.getDisplayName()) && other.sent == seen + 1);

        // ---- parse 當下就寫進伺服器物品的地圖註記 ----
        at(me, HX + 25.0F, HY, 0.0F);
        MapStub map = map();
        sendFields(conn, target(Kind.CRATE, map, 100, 100, 0), map);
        over++;
        expect("25 格外的地圖（伺服器 1 筆註記、封包 0 筆）：" + (on ? "註記還在" : "照原版清掉") + "（" + map.getSymbols().getSymbolCount() + "）",
                map.getSymbols().getSymbolCount() == (on ? 1 : 0));
        at(me, HX, HY, 0.0F);
        map = map();
        sendFields(conn, target(Kind.CRATE, map, 100, 100, 0), map);
        expect("腳下的地圖：各模式都照封包清掉", map.getSymbols().getSymbolCount() == 0);

        // ---- parse 當下就寫進伺服器物品的液體：伺服器 0.8、封包 0.3；W112 開著時別人的容器本來就留伺服器的 ----
        Stub bottle = fluidStub(0.8F);
        sendFields(conn, target(Kind.CRATE, bottle, 100, 100, 0), bottle);
        float amount = bottle.getFluidContainer().getAmount();
        expect("腳下的水瓶：" + (w112 ? "W112 留伺服器的量" : "照封包載入") + "、名稱照收（" + amount + "）",
                Math.abs(amount - (w112 ? 0.8F : 0.3F)) < 0.001F && SENT.equals(bottle.label));
        at(me, HX + 25.0F, HY, 0.0F);
        bottle = fluidStub(0.8F);
        sendFields(conn, target(Kind.CRATE, bottle, 100, 100, 0), bottle);
        over++;
        amount = bottle.getFluidContainer().getAmount();
        expect("25 格外的水瓶：" + (w112 || on ? "留伺服器的量" : "照封包載入") + "、名稱" + (on ? "不收" : "照原版收") + "（" + amount + "）",
                Math.abs(amount - (w112 || on ? 0.8F : 0.3F)) < 0.001F && SENT.equals(bottle.label) == !on);

        // ---- 門檻：水平直線 8 格、高低差 1.5 ----
        expect("水平 8.0 格：收", moved(HX + 8.0F, HY, 0.0F));
        expect("水平 8.01 格：" + (on ? "不收" : "照原版收"), moved(HX + 8.01F, HY, 0.0F) == !on);
        over++;
        expect("兩軸各 6 格（直線 8.49）：" + (on ? "不收" : "照原版收"), moved(HX + 6.0F, HY - 6.0F, 0.0F) == !on);
        over++;
        expect("高低差 1（樓上樓下）：收", moved(HX, HY, 1.0F));
        expect("高低差 1.5：收", moved(HX, HY, 1.5F));
        expect("高低差 2：" + (on ? "不收" : "照原版收"), moved(HX, HY, 2.0F) == !on);
        over++;

        // ---- 位置看伺服器解析出的實物，不看封包座標 ----
        at(me, HX, HY, 0.0F);
        Stub it = stub();
        Target t = target(Kind.CAR, it, 130, 100, 0);
        square(100, 100, 0);
        t.x = 100;
        t.y = 100;
        sendFields(conn, t, it);
        expect("車廂：封包座標寫在腳下、車在 30 格外：" + (on ? "不收" : "照原版收"), SENT.equals(it.label) == !on);
        over++;
        Food fake = food();
        t = target(Kind.CAR, fake, 130, 100, 0);
        square(100, 100, 0);
        t.x = 100;
        t.y = 100;
        sendStats(conn, t, fake);
        expect("同上，ItemStats：" + (on ? "不收" : "照原版收"), SENT.equals(fake.getDisplayName()) == !on);
        over++;
        it = stub();
        t = target(Kind.FLOOR, it, 130, 100, 0);
        square(100, 100, 0);
        t.x = 100;
        t.y = 100;
        sendFields(conn, t, it);
        expect("地板：封包座標寫在腳下、列出的格子在 30 格外：" + (on ? "不收" : "照原版收"), SENT.equals(it.label) == !on);
        over++;

        // ---- 坐在車裡 ----
        at(me, HX + 25.0F, HY, 0.0F);
        for (Kind kind : new Kind[] {Kind.CAR, Kind.CAR_BAG}) {
            it = stub();
            t = target(kind, it, 100, 100, 0);
            me.setVehicle(t.car);
            sendFields(conn, t, it);
            Food food = food();
            t = target(kind, food, 100, 100, 0);
            me.setVehicle(t.car);
            sendStats(conn, t, food);
            expect(kind + "：坐在同一輛車裡（人的座標還在 25 格外）：各模式都收", SENT.equals(it.label) && SENT.equals(food.getDisplayName()));
        }
        it = stub();
        me.setVehicle(target(Kind.CAR, stub(), 125, 100, 0).car);
        t = target(Kind.CAR, it, 100, 100, 0);
        sendFields(conn, t, it);
        expect("坐在別輛車裡、25 格外的車廂：" + (on ? "不收" : "照原版收"), SENT.equals(it.label) == !on);
        over++;
        me.setVehicle(null);

        // ---- 同一連線的分割畫面、EditItem、自己身上 ----
        IsoPlayer second = player((short) 9, "second");
        at(second, HX + 1.0F, HY, 0.0F);
        conn.players[1] = second;
        expect("分割畫面：0 號玩家 25 格外、1 號玩家在旁邊：各模式都收", moved(HX + 25.0F, HY, 0.0F));
        conn.players[1] = null;
        Role plain = conn.getRole();
        Role editor = new Role("editor");
        editor.addCapability(Capability.LoginOnServer);
        editor.addCapability(Capability.EditItem);
        conn.setRole(editor);
        expect("EditItem 連線 25 格外 SyncItemFields：各模式都收", moved(HX + 25.0F, HY, 0.0F));
        Food food = food();
        sendStats(conn, target(Kind.CRATE, food, 100, 100, 0), food);
        expect("EditItem 連線 25 格外 ItemStats：各模式都收", SENT.equals(food.getDisplayName()));
        conn.setRole(plain);
        it = stub();
        sendFields(conn, own(it), it);
        food = food();
        sendStats(conn, own(food), food);
        expect("自己背包裡的物品：各模式都收", SENT.equals(it.label) && SENT.equals(food.getDisplayName()));
        it = stub();
        sendFields(conn, ownBag(it), it);
        expect("自己背包的袋子裡的物品：各模式都收", SENT.equals(it.label));

        // ---- 量不出位置、守門自己出例外 ----
        at(me, HX, HY, 0.0F);
        it = stub();
        t = target(Kind.CAR_BAG, it, 100, 100, 0);
        t.bag.setContainer(null);
        sendFields(conn, t, it);
        expect("車上的袋子找不回車：" + (on ? "不收" : "照原版收"), SENT.equals(it.label) == !on);
        conn.players[0] = null;
        it = stub();
        sendFields(conn, target(Kind.CRATE, it, 100, 100, 0), it);
        food = food();
        sendStats(conn, target(Kind.CRATE, food, 100, 100, 0), food);
        expect("連線上沒有角色：" + (on ? "不收" : "照原版收"), SENT.equals(it.label) == !on && SENT.equals(food.getDisplayName()) == !on);
        conn.players[0] = me;
        it = stub();
        t = target(Kind.FLOOR, it, 100, 100, 0);
        it.boom = true;
        sendFields(conn, t, it);
        it.boom = false;
        expect("量距離時拋例外：" + (on ? "不收" : "照原版收") + "、不外拋", SENT.equals(it.label) == !on);

        String text = log.toString(StandardCharsets.UTF_8);
        if (judged) {
            long[] c = counts();
            expect("計數：超出 " + over + "、量不出位置 3、例外 1、EditItem 1/1、同車 2/2、自己身上 2/2、日誌失敗 0（實際 "
                            + java.util.Arrays.toString(c) + "）",
                    c[0] == over && c[1] == 3 && c[3] == 1 && c[4] == 2 && c[5] == 2 && c[6] == 1 && c[7] == 1 && c[8] == 2 && c[9] == 2
                    && c[10] == 0);
            expect("首次生效行恰 1 行、寫明模式與門檻",
                    rows(text, " 首次生效 mode=" + (on ? "on" : "observe") + " range=8.0 z=1.5 reflect=ok.").size() == 1);
            List<String> bad = rows(text, on ? " refused via=" : " would-refuse via=");
            expect("超出的行帶封包種類、容器類型、距離、高低差、物品、位置、送出者、計數（" + (bad.isEmpty() ? "沒有" : bad.get(0)) + "）",
                    !bad.isEmpty() && bad.get(0).contains(" via=fields where=ObjectContainer dist=25.0 dz=0.0 at=100,100,0 item=Base.Stub#")
                    && bad.get(0).contains(" connectionPlayers=7:tester over=1 unmeasured=0 suppressed=0 anomalies=0 unlogged=0."));
            int printed = rows(text, " via=").size();
            expect("印出的行加上被限流的行，等於超出、量不出位置與例外的包數（" + printed + "＋" + c[2] + "）", printed + c[2] == over + 4);
            rewind();
            at(me, HX + 1.0F, HY, 0.0F);
            it = stub();
            sendFields(conn, target(Kind.CRATE, it, 100, 100, 0), it);
            List<String> sum = rows(log.toString(StandardCharsets.UTF_8), " stats mode=" + (on ? "on" : "observe"));
            expect("滿 5 分鐘後下一包帶出 1 行累計（" + (sum.isEmpty() ? "沒有" : sum.get(0)) + "）", sum.size() == 1
                    && sum.get(0).contains(" fields{own=2 exempt=1 sameVehicle=2 DeadBody=<=2:1,<=25:1 ")
                    && sum.get(0).contains(" stats{own=2 exempt=1 sameVehicle=2 DeadBody=<=2:1,<=25:1 ")
                    && sum.get(0).contains("dz>1.5:1") && sum.get(0).contains("} over=" + over + " unmeasured=3 suppressed=")
                    && sum.get(0).endsWith(" anomalies=1 unlogged=0."));
            rewind();
            // 例外的逐筆行要認得出是哪一件、誰送的（限流已歸零，這行一定印）
            at(me, HX, HY, 0.0F);
            it = stub();
            t = target(Kind.FLOOR, it, 100, 100, 0);
            it.boom = true;
            sendFields(conn, t, it);
            List<String> odd = rows(log.toString(StandardCharsets.UTF_8), " anomaly via=fields where=Floor reason=IllegalStateException item=Base.Stub#"
                    + it.id + " connectionPlayers=7:tester ");
            expect("例外的行帶容器類型、原因、物品、送出者（" + odd.size() + "）", odd.size() == 1);

            // 讀不到封包的容器（反射失效）；同一個櫃子裡另一件的編號剛好小 1，不能套到它身上
            Field containerId = (Field) field(Class.forName("zombie.network.packets.MdcItemModDataGuard"), "CONTAINER_ID").get(null);
            Stub next = stub();
            it = stub();
            t = target(Kind.CRATE, it, 100, 100, 0);
            it.getContainer().getItems().add(next);
            rewind();
            containerId.setAccessible(false);
            sendFields(conn, t, it);
            containerId.setAccessible(true);
            String after = log.toString(StandardCharsets.UTF_8);
            odd = rows(after, " anomaly via=fields where=? reason=IllegalAccessException item=Base.Stub#" + it.id + " connectionPlayers=7:tester ");
            sum = rows(after, " anomalies=3 unlogged=0.");
            expect("讀不到封包的容器：" + (on ? "不收" : "照原版收") + "、編號小 1 的那件沒變、恰記 1 次例外並帶出累計行（" + sum.size() + "）",
                    SENT.equals(it.label) == !on && next.id == it.id - 1 && "server".equals(next.label) && odd.size() == 1
                    && counts()[3] == 3 && sum.stream().anyMatch(s -> s.contains(" stats mode=")));
            rewind();
            at(me, HX + 25.0F, HY, 0.0F);
            int lines = rows(log.toString(StandardCharsets.UTF_8), on ? " refused via=" : " would-refuse via=").size();
            c = counts();
            for (int i = 0; i < 25; i++) {
                it = stub();
                sendFields(conn, target(Kind.CRATE, it, 100, 100, 0), it);
            }
            int now = rows(log.toString(StandardCharsets.UTF_8), on ? " refused via=" : " would-refuse via=").size();
            expect("10 秒內 25 包超出：印 20 行、其餘計入 suppressed（" + (now - lines) + "、" + (counts()[2] - c[2]) + "）",
                    now - lines == 20 && counts()[2] - c[2] == 5);
        } else {
            expect(mode + "：沒有 would-refuse／refused／unmeasured／stats 行",
                    rows(text, " via=").isEmpty() && rows(text, " stats mode=").isEmpty());
            if ("off".equals(mode)) {
                expect("off：零計數、首次生效行寫 mode=off", counts()[0] == 0 && counts()[1] == 0 && rows(text, " 首次生效 mode=off ").size() == 1);
            }
        }
        expect("log 沒有物品名稱、封包裡的文字", !log.toString(StandardCharsets.UTF_8).contains(SENT));

        finish(mode);
    }

    /** 日誌鏈拋例外：不收的照樣不收、原版照常跑完、只計 unlogged；改拋 OutOfMemoryError 時照常外拋。 */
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
            DebugLog.log("[ItemRangeGuardTest] self-check");
        } catch (Throwable e) {
            t = e;
        }
        expect("自驗：DebugLog.log 真的拋例外（" + t + "）", t instanceof IllegalStateException);
        rewind();   // 第一包就帶出累計行
        at(me, HX + 25.0F, HY, 0.0F);
        t = null;
        Stub it = stub();
        try {
            sendFields(conn, target(Kind.CRATE, it, 100, 100, 0), it);
        } catch (Throwable e) {
            t = e;
        }
        expect("首次生效、refused、stats 三行都拋例外：不外拋、仍不收、unlogged 3、anomalies 0（" + t + "、" + counts()[10] + "）",
                t == null && "server".equals(it.label) && counts()[10] == 3 && counts()[3] == 0);
        Food food = food();
        try {
            sendStats(conn, target(Kind.CRATE, food, 100, 100, 0), food);
        } catch (Throwable e) {
            t = e;
        }
        expect("ItemStats 同樣不外拋、不收（" + t + "）", t == null && "Server Apple".equals(food.getDisplayName()) && counts()[10] == 4);
        at(me, HX, HY, 0.0F);
        it = stub();
        sendFields(conn, target(Kind.CRATE, it, 100, 100, 0), it);
        expect("日誌壞掉時近的照收", SENT.equals(it.label));
        at(me, HX + 25.0F, HY, 0.0F);
        oom = true;
        t = null;
        it = stub();
        Target far = target(Kind.CRATE, it, 100, 100, 0);
        try {
            sendFields(conn, far, it);
        } catch (Throwable e) {
            t = e;
        }
        expect("Error 照常外拋：日誌鏈拋 OutOfMemoryError 時不被吞（" + t + "）", t instanceof OutOfMemoryError);
        finish("logthrow");
    }

    private static void finish(String mode) {
        OUT.println(failed == 0 ? "item-range-guard OK mode=" + mode : "item-range-guard FAIL " + failed + " 項");
        System.exit(failed == 0 ? 0 : 1);
    }

    private static void explode() {
        if (oom) {
            throw new OutOfMemoryError("<test> logger oom");
        }
        throw new IllegalStateException("<test> logger exploded");
    }

    // ---- 送封包 ----

    /** 人站到指定位置，對 (100,100,0) 櫃子裡的物品送一包；true＝伺服器收了。 */
    private static boolean moved(float x, float y, float z) throws Exception {
        at(me, x, y, z);
        Stub it = stub();
        sendFields(conn, target(Kind.CRATE, it, 100, 100, 0), it);
        return SENT.equals(it.label);
    }

    private static void sendFields(Conn c, Target t, InventoryItem item) throws Exception {
        sendFields(c, t, item, SENT);
    }

    private static void sendFields(Conn c, Target t, InventoryItem item, String name) throws Exception {
        SyncItemFieldsPacket p = new SyncItemFieldsPacket();
        ((ConnectionPlayer) field(SyncItemFieldsPacket.class, "player").get(p)).setId((short) 0);
        t.fill((ContainerID) field(SyncItemFieldsPacket.class, "containerId").get(p));
        p.itemId = item.id;
        p.condition = 10;
        p.isCustomName = true;
        p.customName = name;
        p.customPages = SENT.equals(name) ? null : new HashMap<>(Map.of(1, name));
        if (item instanceof Stub s && s.bottle) {
            p.hasFluidContainer = true;
            p.fluidContainer = water(0.3F);
        }
        p.attachedSlotType = "";
        p.attachedToModel = "";
        p.mapItem = item instanceof MapItem ? emptyMap() : null;
        ByteBuffer bb = ByteBuffer.allocate(4096);
        p.write(new ByteBufferWriter(bb));
        bb.flip();
        fieldsType.onServerPacket(new ByteBufferReader(bb), c, 0L);
    }

    private static void sendStats(Conn c, Target t, Food item) throws Exception {
        ItemStatsPacket p = new ItemStatsPacket();
        t.fill(p.containerId);
        p.id = item.id;
        p.condition = 10;
        p.isFood = true;
        p.isCustomName = true;
        p.name = SENT;
        ByteBuffer bb = ByteBuffer.allocate(4096);
        p.write(new ByteBufferWriter(bb));
        bb.flip();
        statsType.onServerPacket(new ByteBufferReader(bb), c, 0L);
    }

    // ---- 伺服器端的世界 ----

    private enum Kind { CRATE, CORPSE, GROUND, GROUND_BAG, FLOOR, CAR, CAR_BAG }

    /** 封包要寫的容器定位欄位（照原版 {@code ContainerID.set} 的寫法）。 */
    private static final class Target {
        ContainerID.ContainerType type;
        int x;
        int y;
        int z;
        short index = -1;
        short containerIndex = -1;
        short vid = -1;
        int worldItemId = -1;
        int[] floorXY;
        BaseVehicle car;
        InventoryContainer bag;

        void fill(ContainerID cid) throws Exception {
            cid.containerType = this.type;
            cid.player.setId((short) 0);
            cid.x = this.x;
            cid.y = this.y;
            cid.z = (byte) this.z;
            field(ContainerID.class, "index").setShort(cid, this.index);
            field(ContainerID.class, "containerIndex").setShort(cid, this.containerIndex);
            field(ContainerID.class, "vid").setShort(cid, this.vid);
            cid.worldItemId = this.worldItemId;
            cid.floorXY = this.floorXY;
        }
    }

    private static Target target(Kind kind, InventoryItem item, int x, int y, int z) throws Exception {
        SQUARES.clear();
        Target t = new Target();
        t.x = x;
        t.y = y;
        t.z = z;
        IsoGridSquare sq = square(x, y, z);
        switch (kind) {
            case CRATE -> {
                IsoObject crate = alloc(IsoObject.class);
                crate.setSquare(sq);
                crate.setContainer(filled(new ItemContainer("crate", sq, crate), item));
                sq.getObjects().add(crate);
                t.type = ContainerID.ContainerType.ObjectContainer;
                t.index = 0;
                t.containerIndex = 0;
            }
            case CORPSE -> {
                IsoDeadBody body = alloc(IsoDeadBody.class);
                body.setSquare(sq);
                body.setContainer(filled(new ItemContainer("inventorymale", sq, body), item));
                sq.getStaticMovingObjects().add(body);
                t.type = ContainerID.ContainerType.DeadBody;
                t.index = 0;
            }
            case GROUND -> {
                ground(sq, item);
                t.type = ContainerID.ContainerType.WorldObject;
                t.worldItemId = item.id;
            }
            case GROUND_BAG -> {
                t.bag = bag(item);
                ground(sq, t.bag);
                t.type = ContainerID.ContainerType.WorldObject;
                t.worldItemId = t.bag.id;
            }
            case FLOOR -> {
                ground(sq, item);
                square(x + 1, y, z);
                t.type = ContainerID.ContainerType.Floor;
                t.floorXY = new int[] {x + 1, y, x, y};
            }
            case CAR, CAR_BAG -> {
                t.car = alloc(BaseVehicle.class);
                t.car.vehicleId = nextVehicle++;
                at(t.car, x + 0.5F, y + 0.5F, z);
                VehicleParts parts = new VehicleParts();
                VehiclePart part = new VehiclePart(t.car);
                ItemContainer trunk = new ItemContainer("TruckBed", sq, t.car);
                field(ItemContainer.class, "vehiclePart").set(trunk, part);
                field(VehiclePart.class, "container").set(part, trunk);
                @SuppressWarnings("unchecked")
                List<VehiclePart> list = (List<VehiclePart>) field(VehicleParts.class, "parts").get(parts);
                list.add(part);
                field(BaseVehicle.class, "parts").set(t.car, parts);
                VehicleManager.instance.registerVehicle(t.car);
                t.vid = t.car.vehicleId;
                t.index = 0;
                if (kind == Kind.CAR) {
                    filled(trunk, item);
                    t.type = ContainerID.ContainerType.Vehicle;
                } else {
                    t.bag = bag(item);
                    filled(trunk, t.bag);
                    t.type = ContainerID.ContainerType.ObjectInVehicle;
                    t.worldItemId = t.bag.id;
                }
            }
        }
        return t;
    }

    private static Target own(InventoryItem item) {
        Target t = new Target();
        me.setInventory(filled(new ItemContainer("none", null, me), item));
        t.type = ContainerID.ContainerType.PlayerInventory;
        return t;
    }

    private static Target ownBag(InventoryItem item) throws Exception {
        Target t = new Target();
        t.bag = bag(item);
        me.setInventory(filled(new ItemContainer("none", null, me), t.bag));
        t.type = ContainerID.ContainerType.InventoryContainer;
        t.worldItemId = t.bag.id;
        return t;
    }

    private static ItemContainer filled(ItemContainer c, InventoryItem item) {
        c.getItems().add(item);
        item.setContainer(c);
        return c;
    }

    private static InventoryContainer bag(InventoryItem item) throws Exception {
        InventoryContainer bag = real(InventoryContainer.class);
        ItemContainer inside = filled(new ItemContainer("Bag", null, null), item);
        inside.containingItem = bag;
        field(InventoryContainer.class, "container").set(bag, inside);
        return bag;
    }

    private static void ground(IsoGridSquare sq, InventoryItem item) throws Exception {
        IsoWorldInventoryObject wo = alloc(IsoWorldInventoryObject.class);
        wo.item = item;
        wo.setSquare(sq);
        item.setWorldItem(wo);
        sq.getWorldObjects().add(wo);
    }

    private static IsoGridSquare square(int x, int y, int z) throws Exception {
        String key = x + "," + y + "," + z;
        IsoGridSquare sq = SQUARES.get(key);
        if (sq == null) {
            sq = alloc(IsoGridSquare.class);
            sq.x = x;
            sq.y = y;
            sq.z = z;
            for (String list : new String[] {"objects", "worldObjects", "staticMovingObjects"}) {
                field(IsoGridSquare.class, list).set(sq, new ArrayList<>());
            }
            SQUARES.put(key, sq);
        }
        return sq;
    }

    /** 原版 {@code IsoCell.getGridSquare} 在伺服器查 {@code ServerMap.instance}；這裡查測試自己放的格子。 */
    public static class Cells extends ServerMap {
        @Override
        public IsoGridSquare getGridSquare(int x, int y, int z) {
            return SQUARES.get(x + "," + y + "," + z);
        }
    }

    private static void world() throws Exception {
        GameServer.server = true;
        fieldsType = PacketTypes.PacketType.SyncItemFields;
        statsType = PacketTypes.PacketType.ItemStats;
        IsoWorld.instance.currentCell = alloc(IsoCell.class);
        ServerMap.instance = alloc(Cells.class);
        VehicleManager.instance = new VehicleManager();
        me = player((short) 7, "tester");
        conn = conn(1L, me);
        other = conn(2L, player((short) 8, "other"));
        UdpEngine engine = alloc(UdpEngine.class);
        field(UdpEngine.class, "connections").set(engine, new ArrayList<>(List.of(conn, other)));
        GameServer.udpEngine = engine;
    }

    // ---- 替身 ----

    /** 名稱放替身欄位，其他沒有 script 會出錯的欄位蓋掉。 */
    public static class Stub extends InventoryItem {
        String label;
        boolean boom;
        boolean bottle;

        public Stub() {
            super(null, null, null, (String) null);
        }

        @Override public void setName(String name) { label = name; }
        @Override public void setCustomName(boolean b) { }
        @Override public void setCondition(int c) { }
        @Override public int getCondition() { return 10; }
        @Override public int getConditionMax() { return 20; }
        @Override public boolean hasHeadCondition() { return false; }
        @Override public int getHaveBeenRepaired() { return 0; }
        @Override public void setHaveBeenRepaired(int n) { }
        @Override public void setRemoteControlID(int id) { }
        @Override public int getCurrentAmmoCount() { return 0; }
        @Override public void setFavorite(boolean b) { }
        @Override public void setAttachedSlot(int slot) { }
        @Override public void setAttachedSlotType(String type) { }
        @Override public void setAttachedToModel(String model) { }
        @Override public boolean hasSharpness() { return false; }
        @Override public String getFullType() { return "Base.Stub"; }
        @Override public IsoWorldInventoryObject getWorldItem() {
            if (boom) {
                throw new IllegalStateException("<test> boom");
            }
            return super.getWorldItem();
        }
    }

    public static class MapStub extends MapItem {
        public MapStub() {
            super(null, null, null, (String) null);
        }

        @Override public void setName(String name) { }
        @Override public void setCustomName(boolean b) { }
        @Override public void setCondition(int c) { }
        @Override public int getCondition() { return 10; }
        @Override public int getConditionMax() { return 20; }
        @Override public boolean hasHeadCondition() { return false; }
        @Override public int getHaveBeenRepaired() { return 0; }
        @Override public void setHaveBeenRepaired(int n) { }
        @Override public void setRemoteControlID(int id) { }
        @Override public int getCurrentAmmoCount() { return 0; }
        @Override public void setFavorite(boolean b) { }
        @Override public boolean hasSharpness() { return false; }
        @Override public String getFullType() { return "Base.MapStub"; }
    }

    private static Stub stub() throws Exception {
        Stub s = real(Stub.class);
        s.label = "server";
        return s;
    }

    private static Stub fluidStub(float amount) throws Exception {
        Stub s = stub();
        s.bottle = true;
        Method add = GameEntity.class.getDeclaredMethod("addComponent", Component.class);
        add.setAccessible(true);
        add.invoke(s, water(amount));
        return s;
    }

    private static FluidContainer water(float amount) throws Exception {
        Constructor<FluidContainer> ctor = FluidContainer.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        FluidContainer fc = ctor.newInstance();
        fc.setCapacity(1.0F);
        fc.addFluid(Fluid.Water, amount);
        return fc;
    }

    /** 伺服器那張地圖：一筆玩家註記。 */
    private static MapStub map() throws Exception {
        MapStub m = emptyMap();
        WorldMapTextSymbol note = new WorldMapTextSymbol(m.getSymbols());
        note.setUserDefined(true);
        @SuppressWarnings("unchecked")
        List<Object> list = (List<Object>) field(WorldMapSymbols.class, "symbols").get(m.getSymbols());
        list.add(note);
        return m;
    }

    private static MapStub emptyMap() throws Exception {
        MapStub m = real(MapStub.class);
        field(MapItem.class, "symbols").set(m, new WorldMapSymbols());
        m.setMapID("");
        return m;
    }

    private static Food food() throws Exception {
        Food f = real(Food.class);
        f.setName("Server Apple");
        return f;
    }

    private static <T extends InventoryItem> T real(Class<T> type) throws Exception {
        T it = alloc(type);
        it.id = nextId++;
        field(InventoryItem.class, "conditionMax").setInt(it, 10);
        it.setConditionWhileLoading(10);
        field(InventoryItem.class, "table").set(it, new KahluaTableImpl(new LinkedHashMap<>()));
        return it;
    }

    private static IsoPlayer player(short id, String name) throws Exception {
        IsoPlayer p = alloc(IsoPlayer.class);
        p.onlineId = id;
        p.username = name;
        field(IsoPlayer.class, "ecsComponentMap").set(p, new HashMap<>());
        return p;
    }

    private static void at(IsoMovingObject o, float x, float y, float z) throws Exception {
        field(IsoMovingObject.class, "x").setFloat(o, x);
        field(IsoMovingObject.class, "y").setFloat(o, y);
        field(IsoMovingObject.class, "z").setFloat(o, z);
    }

    /** 每種封包一個重複使用的物件（同原版 PacketsCache）；轉發只數份數，不真的送。 */
    public static class Conn extends UdpConnection {
        Map<PacketTypes.PacketType, INetworkPacket> pooled;
        int sent;

        public Conn() {
            super(null, 0L, 0);
        }

        @Override public INetworkPacket getPacket(PacketTypes.PacketType type) { return pooled.get(type); }
        @Override public zombie.network.anticheats.Result validateRate(PacketTypes.PacketType type, long time) {
            return zombie.network.anticheats.Result.ACCEPT;
        }
        @Override public boolean isFullyConnected() { return true; }
        @Override public boolean isRelevantTo(float x, float y) { return Math.abs(x - HX) < 90.0F && Math.abs(y - HY) < 90.0F; }
        @Override public ByteBufferWriter startPacket() { return new ByteBufferWriter(ByteBuffer.allocate(4096)); }
        @Override public void cancelPacket() { }
        @Override public void endPacket(int priority, int reliability, byte ordering) { sent++; }
    }

    private static Conn conn(long guid, IsoPlayer p) throws Exception {
        Conn c = alloc(Conn.class);
        c.pooled = new HashMap<>();
        c.pooled.put(fieldsType, new SyncItemFieldsPacket());
        c.pooled.put(statsType, new ItemStatsPacket());
        c.players = new IsoPlayer[4];
        c.players[0] = p;
        field(UdpConnection.class, "connectedGuid").setLong(c, guid);
        field(UdpConnection.class, "userName").set(c, p.username);
        Role role = new Role("user");
        role.addCapability(Capability.LoginOnServer);
        c.setRole(role);
        return c;
    }

    // ---- 工具 ----

    private static long[] counts() throws Exception {
        Method m = Class.forName(GUARD).getDeclaredMethod("countsForTest");
        m.setAccessible(true);
        return (long[]) m.invoke(null);
    }

    private static void rewind() throws Exception {
        Method m = Class.forName(GUARD).getDeclaredMethod("rewindClocksForTest");
        m.setAccessible(true);
        m.invoke(null);
    }

    private static ByteArrayOutputStream captureLog() {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        DebugType.General.setLogSeverity(LogSeverity.All);
        DebugType.Packet.setLogSeverity(LogSeverity.All);
        DebugLog.getInstance().setStdOut(buf);
        return buf;
    }

    private static List<String> rows(String log, String has) {
        List<String> out = new ArrayList<>();
        for (String line : log.split("\\R")) {
            if (line.contains(TAG) && line.contains(has)) {
                out.add(line);
            }
        }
        return out;
    }

    private static Field field(Class<?> type, String name) throws Exception {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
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
        OUT.println((ok ? "irg pass  " : "irg FAIL  ") + what);
        if (!ok) {
            failed++;
        }
    }

    private ItemRangeGuardTest() {}
}
