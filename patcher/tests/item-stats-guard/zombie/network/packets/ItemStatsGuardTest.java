package zombie.network.packets;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.function.Consumer;

import se.krka.kahlua.j2se.KahluaTableImpl;
import se.krka.kahlua.vm.KahluaTable;
import zombie.characters.Capability;
import zombie.characters.IsoPlayer;
import zombie.characters.Role;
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
import zombie.inventory.types.DrainableComboItem;
import zombie.inventory.types.Food;
import zombie.iso.IsoGridSquare;
import zombie.network.GameServer;
import zombie.network.fields.ContainerID;
import zombie.network.fields.character.ConnectionPlayer;

/**
 * W112 物品數值同步驗證（MdcItemStatsGuard）行為驗證。封包欄位直接設好，走 classpath 上的真 {@code processServer}（dist 內手術後的，
 * 或 vanilla 模式的 jar 原版）；轉發內容看封包欄位（原版轉發的 {@code write} 序列化的就是它們）。{@code fluidLoad} 直接呼叫，
 * 位元組由真 {@code FluidContainer.save} 產生，和原版 {@code load} 比結果與讀完的位置。物品是只蓋掉無關欄位的替身。
 * argv：{@code on}（出貨組態）／{@code observe}／{@code off}（kill switch，W102 照擋）／{@code w102off}（W102 關、W112 照擋）／
 * {@code vanilla}（classpath 不含 dist，原版負對照）／{@code logthrow}（日誌串流一寫就拋例外：保護照做、Error 照常外拋），自驗。
 */
public final class ItemStatsGuardTest {

    private static final String TAG = "[MinidoracatJavaPatch][ItemStatsGuard]";
    private static final String GUARD = "zombie.network.packets.MdcItemStatsGuard";
    private static final String ECON = "MinidoracatEconomy";
    private static final java.io.PrintStream OUT = System.out;

    private static int failed;
    private static UdpConnection conn;
    private static UdpConnection admin;
    private static boolean oom;
    private static int nextId = 100;
    private static boolean noParse;

    public static void main(String[] args) throws Exception {
        String mode = args.length > 0 ? args[0] : "on";
        boolean on = "on".equals(mode) || "w102off".equals(mode) || "logthrow".equals(mode);
        boolean observe = "observe".equals(mode);
        String packetFrom = ItemStatsPacket.class.getProtectionDomain().getCodeSource().getLocation().getPath();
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
            int want = on ? 2 : observe ? 1 : 0;
            expect("自驗：argv=" + mode + " 與 helper 模式 " + staticInt("MODE") + " 相符、封包類別來自 dist（" + packetFrom + "）",
                    staticInt("MODE") == want && !packetFrom.endsWith(".jar"));
        }
        GameServer.server = true;
        UdpEngine engine = alloc(UdpEngine.class);
        setField(UdpEngine.class, engine, "connections", new ArrayList<UdpConnection>());
        GameServer.udpEngine = engine;
        conn = conn(player((short) 7, "tester"), null);
        Role editor = new Role("editor");
        editor.addCapability(Capability.EditItem);
        admin = conn(player((short) 8, "admin"), editor);
        if ("logthrow".equals(mode)) {
            logThrow();
            return;
        }
        ByteArrayOutputStream log = captureLog();
        // W102 開著時保留鍵留伺服器的值（vanilla 沒有 W102；w102off 關掉它）
        boolean w102 = !"vanilla".equals(mode) && !"w102off".equals(mode);
        ContainerID.ContainerType own = ContainerID.ContainerType.PlayerInventory;
        ContainerID.ContainerType world = ContainerID.ContainerType.IsoObject;
        int refused = 0;
        int quiet = 0;

        // ---- ItemStats ----
        Stub h = stub(1, 10, 3);
        ItemStatsPacket p = stats(h, own, conn, x -> x.condition = 10);
        expect("ItemStats 自己身上耐久 10＞1：伺服器 " + h.cond + "、轉發 " + p.condition, h.cond == (on ? 1 : 10) && p.condition == h.cond);
        refused++;

        h = stub(5, 10, 0);
        stats(h, own, conn, x -> x.condition = 0);
        expect("ItemStats 自己身上耐久 0＜5（變差）：各模式都採用", h.cond == 0);

        h = stub(1, 10, 0);
        stats(h, own, conn, x -> x.condition = 2);
        expect("ItemStats 自己身上耐久 2＞1（差 1）：on 照擋", h.cond == (on ? 1 : 2));
        refused++;
        quiet++;

        DrainableComboItem b = battery(14);
        p = stats(b, own, conn, x -> x.usedDelta = 142 * 0.007F);
        expect("電池 14/142、客戶端送 usedDelta 0.994：伺服器 " + b.getCurrentUses() + "、轉發換算 " + (int) (142 * p.usedDelta),
                b.getCurrentUses() == (on ? 14 : 141) && (int) (142 * p.usedDelta) == b.getCurrentUses());
        refused++;

        b = battery(14);
        stats(b, own, conn, x -> x.usedDelta = 10 * 0.007F);
        expect("電池 14、客戶端送較低的 10：on 照客戶端的 10，原版換算少一格成 9（" + b.getCurrentUses() + "）", b.getCurrentUses() == (on ? 10 : 9));

        b = battery(14);
        stats(b, own, conn, x -> { });
        expect("電池 14、客戶端送同樣的 14：on 留 14，原版換算少一格成 13（" + b.getCurrentUses() + "）", b.getCurrentUses() == (on ? 14 : 13));

        b = battery(14);
        stats(b, own, conn, x -> x.usedDelta = Float.NaN);
        expect("電池 14、客戶端送非數值：on 留 14，原版換算成 0（" + b.getCurrentUses() + "）", b.getCurrentUses() == (on ? 14 : 0));
        refused++;

        b = battery(14);
        stats(b, own, conn, x -> x.usedDelta = -0.003F);
        expect("電池 14、客戶端送不到半格的負數：on 留 14，不當成用完（" + b.getCurrentUses() + "）", b.getCurrentUses() == (on ? 14 : 0));
        refused++;

        b = battery(14);
        stats(b, own, conn, x -> x.usedDelta = 0.0F);
        expect("電池 14、客戶端送 0（真的用完）：各模式都採用", b.getCurrentUses() == 0);

        Stub w = fluidStub(1.0F, Fluid.Water, 0.1F);
        p = stats(w, own, conn, x -> fill(x.fluidContainer, 50.0F, Fluid.Water, 40.1F));
        FluidContainer sfc = w.getFluidContainer();
        expect("ItemStats 水瓶容量 50、水 40.1：伺服器 " + sfc.getCapacity() + "/" + sfc.getAmount() + "，轉發帶液體段=" + p.isFluidContainer,
                on ? sfc.getCapacity() == 1.0F && near(sfc.getAmount(), 0.1F) && !p.isFluidContainer
                        : sfc.getCapacity() == 50.0F && near(sfc.getAmount(), 40.1F));
        refused++;

        w = fluidStub(1.0F, Fluid.Water, 0.8F);
        stats(w, own, conn, x -> fill(x.fluidContainer, 1.0F, Fluid.Water, 0.3F));
        expect("ItemStats 水量 0.8→0.3（變少）：各模式採用、仍是水", near(w.getFluidContainer().getAmount(), 0.3F)
                && w.getFluidContainer().getPrimaryFluid() == Fluid.Water);

        w = fluidStub(1.0F, Fluid.Water, 0.5F);
        stats(w, own, conn, x -> fill(x.fluidContainer, 1.0F, Fluid.Petrol, 0.5F));
        expect("ItemStats 同量換成汽油：on 仍是水", w.getFluidContainer().getPrimaryFluid() == (on ? Fluid.Water : Fluid.Petrol));
        refused++;

        w = fluidStub(1.0F, Fluid.Water, 0.5F);
        stats(w, world, conn, x -> x.fluidContainer.setInputLocked(true));
        expect("ItemStats 別人的容器、封包容器標成鎖定、量與成分相同：各模式仍是水 0.5（" + w.getFluidContainer().getAmount() + "）",
                near(w.getFluidContainer().getAmount(), 0.5F) && w.getFluidContainer().getPrimaryFluid() == Fluid.Water);
        w = fluidStub(1.0F, Fluid.Water, 0.8F);
        stats(w, own, conn, x -> {
            fill(x.fluidContainer, 1.0F, Fluid.Water, 0.3F);
            x.fluidContainer.setInputLocked(true);
        });
        expect("ItemStats 自己身上變少、封包容器標成鎖定：各模式是水 0.3（" + w.getFluidContainer().getAmount() + "）",
                near(w.getFluidContainer().getAmount(), 0.3F) && w.getFluidContainer().getPrimaryFluid() == Fluid.Water);

        w = fluidStub(1.0F, Fluid.Water, 0.5F);
        w.getFluidContainer().setInputLocked(true);
        stats(w, own, conn, x -> { });
        expect("ItemStats 伺服器容器不能加液、量相同：on 量不變（" + w.getFluidContainer().getAmount() + "）",
                on ? near(w.getFluidContainer().getAmount(), 0.5F) : w.getFluidContainer().getAmount() < 0.5F);

        Food a = apple(95.0F);
        p = stats(a, own, conn, x -> {
            x.isFood = true;
            x.calories = 3000.0F;
            x.name = "Apple";
        });
        expect("蘋果熱量 3000：伺服器 " + a.getCalories() + "、轉發 isFood=" + p.isFood,
                on ? a.getCalories() == 95.0F && !p.isFood : a.getCalories() == 3000.0F && p.isFood);
        refused++;

        a = apple(95.0F);
        a.setName("W112 Apple (新鮮)");
        stats(a, own, conn, x -> {
            x.isFood = true;
            x.calories = 95.0F;
            x.isCustomName = true;
            x.name = "W112 Apple";
        });
        expect("食物改名：各模式伺服器名稱是封包帶的乾淨名稱（" + a.getDisplayName() + "）", "W112 Apple".equals(a.getDisplayName()) && a.isCustomName());
        refused++;
        quiet++;

        // 外語客戶端標最愛、標「不可用於配方」：封包帶它那個語言的名稱、沒有自訂旗標
        for (ContainerID.ContainerType where : new ContainerID.ContainerType[]{own, ContainerID.ContainerType.InventoryContainer, world}) {
            a = apple(95.0F);
            stats(a, where, conn, x -> foodName(x, "Pomme", false));
            expect("外語名稱、沒有自訂旗標（" + where + "）：伺服器 " + a.getDisplayName() + "、旗標 " + a.isCustomName(),
                    (on ? "Apple" : "Pomme").equals(a.getDisplayName()) && !a.isCustomName());
            refused++;
            quiet++;
        }
        a = apple(95.0F);
        a.setName("Mom's Pie");
        a.setCustomName(true);
        stats(a, own, conn, x -> foodName(x, "Tarte", false));
        expect("伺服器那份有自訂名稱、封包沒帶旗標：伺服器 " + a.getDisplayName() + "、旗標 " + a.isCustomName(),
                on ? "Mom's Pie".equals(a.getDisplayName()) && a.isCustomName() : "Tarte".equals(a.getDisplayName()) && !a.isCustomName());
        refused++;
        quiet++;
        a = apple(95.0F);
        p = stats(a, own, admin, x -> {
            foodName(x, "Pomme", false);
            x.calories = 3000.0F;
        });
        expect("EditItem 連線送外語名稱與熱量 3000：伺服器 " + a.getDisplayName() + "/" + a.getCalories() + "、轉發 isFood=" + p.isFood,
                on ? "Apple".equals(a.getDisplayName()) && a.getCalories() == 95.0F && !p.isFood
                        : "Pomme".equals(a.getDisplayName()) && a.getCalories() == 3000.0F && p.isFood);
        refused++;
        a = apple(95.0F);
        p = stats(a, own, admin, x -> {
            foodName(x, "Admin Apple", true);
            x.calories = 3000.0F;
        });
        expect("EditItem 連線改名（帶旗標）、同包熱量 3000：各模式名稱照收 " + a.getDisplayName() + "、熱量 " + a.getCalories() + "、轉發 isFood=" + p.isFood,
                "Admin Apple".equals(a.getDisplayName()) && a.isCustomName()
                        && (on ? a.getCalories() == 95.0F && !p.isFood : a.getCalories() == 3000.0F && p.isFood));
        refused++;

        // 不新鮮的食物：客戶端送的無聊、不開心已加過懲罰（+10），標最愛、取消各送一次
        for (UdpConnection who : new UdpConnection[]{conn, admin}) {
            Food stale = apple(95.0F);
            for (int i = 0; i < 2; i++) {
                stats(stale, own, who, x -> {
                    foodName(x, "Apple", false);
                    x.unhappyChange = stale.getUnhappyChangeUnmodified() + 10.0F;
                    x.boredomChange = stale.getBoredomChangeUnmodified() + 10.0F;
                });
                refused++;
                quiet++;
            }
            expect((who == admin ? "EditItem 連線：" : "") + "不新鮮的食物同步兩次：不開心 " + stale.getUnhappyChangeUnmodified() + "、無聊 "
                    + stale.getBoredomChangeUnmodified(), stale.getUnhappyChangeUnmodified() == (on ? 0.0F : 20.0F)
                    && stale.getBoredomChangeUnmodified() == (on ? 0.0F : 20.0F));
        }

        // 伺服器送出（真 setData）：不新鮮、煮過的食物，底值不開心 5、無聊 8、壓力 13、口渴 -0.4；原版送的是算過的 15、18、10、-0.2
        a = apple(95.0F);
        a.setUnhappyChange(5.0F);
        a.setBoredomChange(8.0F);
        a.setStressChange(13.0F);
        a.setThirstChange(-0.4F);
        setField(InventoryItem.class, a, "type", "Icecream");   // getUnhappyChange 就不查標籤（替身沒有 script）
        setField(InventoryItem.class, a, "cooked", true);
        a.setAge(3.0F);
        a.setOffAge(2);
        a.setOffAgeMax(5);
        ItemContainer inv = container(a);
        setField(ItemContainer.class, inv, "type", "inventorymale");
        setField(ItemContainer.class, inv, "parent", conn.players[0]);
        p = new ItemStatsPacket();
        p.setData(inv, a);
        expect("伺服器送不新鮮、煮過的食物：不開心 " + p.unhappyChange + "、無聊 " + p.boredomChange + "、壓力 " + p.stressChange + "、口渴 "
                + p.thirstChange, p.isFood && p.unhappyChange == (on ? 5.0F : 15.0F) && p.boredomChange == (on ? 8.0F : 18.0F)
                && near(p.stressChange, on ? 13.0F : 10.0F) && near(p.thirstChange, on ? -0.4F : -0.2F));

        h = stub(1, 10, 0);
        stats(h, world, conn, x -> x.condition = 10);
        expect("ItemStats 別人的容器耐久 10＞1：on 不採用", h.cond == (on ? 1 : 10));
        refused++;
        h = stub(5, 10, 0);
        stats(h, world, conn, x -> x.condition = 0);
        expect("ItemStats 別人的容器耐久 0＜5（變差）：on 也不採用", h.cond == (on ? 5 : 0));
        refused++;

        h = stub(1, 10, 0);
        stats(h, own, admin, x -> x.condition = 10);
        expect("EditItem 連線：耐久各模式都採用", h.cond == 10);

        h = stub(5, 10, 0);
        stats(h, ContainerID.ContainerType.InventoryContainer, conn, x -> x.condition = 0);
        expect("背包裡袋子（InventoryContainer）耐久 0＜5（變差）：各模式採用", h.cond == 0);

        h = stub(5, 10, 0);
        p = stats(h, own, conn, x -> x.condition = -3);
        expect("自己身上耐久 -3：伺服器歸零、轉發 " + p.condition, h.cond == 0 && p.condition == (on ? 0 : -3));

        h = stub(3, 10, 0);
        float heat0 = h.getItemHeat();
        p = stats(h, own, conn, x -> {
            x.heat = heat0 + 1.0F;
            x.isWet = true;
        });
        expect("溫度 +1、潮濕：伺服器溫度 " + h.getItemHeat() + "、轉發溫度 " + p.heat + " 潮濕 " + p.isWet,
                on ? h.getItemHeat() == heat0 && p.heat == heat0 && !p.isWet : h.getItemHeat() == heat0 + 1.0F);
        refused++;
        quiet++;

        h = stub(1, 10, 0);
        Stub boom = h;
        stats(h, own, conn, x -> {
            x.condition = 10;
            boom.boom = true;
        });
        h.boom = false;
        expect("helper 中途出例外（讀溫度拋）：on 退回伺服器的耐久 1、原版照跑（" + h.cond + "）", h.cond == (on ? 1 : 10));

        Stub noFc = stub(3, 10, 0);
        Throwable t = null;
        try {
            stats(noFc, own, conn, x -> {
                x.isFluidContainer = true;
                fill(x.fluidContainer, 1.0F, Fluid.Water, 1.0F);
            });
        } catch (Throwable e) {
            t = e;
        }
        expect("封包說有液體容器、伺服器物品沒有：on 不套用液體段、不外拋（" + t + "）",
                on ? t == null : t instanceof RuntimeException);
        refused++;

        // ---- SyncItemFields ----
        h = stub(1, 10, 3);
        h.hasHead = true;
        h.head = 2;
        SyncItemFieldsPacket f = fields(h, own, conn, x -> {
            x.condition = 10;
            x.headCondition = 5;
            x.haveBeenRepaired = 0;
        });
        expect("SyncItemFields 耐久 10＞1、頭部 5＞2、修理 0＜3：伺服器 " + h.cond + "/" + h.head + "/" + h.rep,
                on ? h.cond == 1 && h.head == 2 && h.rep == 3 && f.condition == 1 : h.cond == 10 && h.head == 5 && h.rep == 0);
        refused++;

        h = stub(1, 10, 0);
        f = fieldsWithModData(h, own, conn, x -> x.condition = 10);
        expect("同一包帶 W102 保留鍵：保留鍵 " + h.getModData().rawget(ECON) + "（W102 " + (w102 ? "開" : "關") + "）、耐久 " + h.cond,
                (w102 ? "server".equals(h.getModData().rawget(ECON)) : "client".equals(h.getModData().rawget(ECON))) && h.cond == (on ? 1 : 10));
        refused++;

        h = stub(5, 10, 0);
        fields(h, own, conn, x -> x.condition = 0);
        expect("SyncItemFields 耐久 0＜5（變差）：各模式採用", h.cond == 0);

        h = stub(1, 10, 0);
        fields(h, world, conn, x -> x.condition = 10);
        expect("SyncItemFields 別人的容器耐久 10：on 不採用", h.cond == (on ? 1 : 10));
        refused++;

        Stub u = stub(1, 1, 0);
        u.setCurrentUses(14);
        f = fields(u, own, conn, x -> x.uses = 142);
        expect("SyncItemFields 轉發的 uses：on 是伺服器的 14（原版不套用、轉發客戶端的 142）", f.uses == (on ? 14 : 142) && u.getCurrentUses() == 14);
        refused++;
        quiet++;

        h = stub(1, 10, 3);
        fields(h, own, conn, x -> x.haveBeenRepaired = 40000);
        expect("SyncItemFields 自己身上修理次數變高：on 留 3", h.rep == (on ? 3 : 40000));
        refused++;

        // ---- fluidLoad（parse 改道）：直接呼叫，結果與讀完的位置對原版 load ----
        if (!"vanilla".equals(mode)) {
            field(Class.forName(GUARD), "windowCount").setInt(null, 0);   // 前面已印約 15 行，免得後面碰到每 10 秒 20 行的上限
            boolean loads = !on;   // observe／off 照原版整份載入
            FluidContainer got = fluidLoad(own, conn, 1.0F, Fluid.Water, 0.1F, 50.0F, Fluid.Water, 40.1F);
            expect("parse 液體 自己身上變多：伺服器 " + got.getCapacity() + "/" + got.getAmount(),
                    loads ? got.getCapacity() == 50.0F && near(got.getAmount(), 40.1F) : got.getCapacity() == 1.0F && near(got.getAmount(), 0.1F));
            refused++;
            got = fluidLoad(own, conn, 2.0F, Fluid.Water, 0.8F, 2.0F, Fluid.Petrol, 0.3F);
            expect("parse 液體 自己身上變少（客戶端成分不同）：伺服器 " + got.getAmount() + "、" + got.getPrimaryFluid(),
                    near(got.getAmount(), 0.3F) && got.getPrimaryFluid() == (loads ? Fluid.Petrol : Fluid.Water));
            refused++;   // 成分不同照記
            got = fluidLoad(world, conn, 1.0F, Fluid.Water, 0.8F, 1.0F, Fluid.Water, 0.3F);
            expect("parse 液體 別人的容器變少：on 不動", near(got.getAmount(), loads ? 0.3F : 0.8F));
            refused++;
            got = fluidLoad(own, admin, 1.0F, Fluid.Water, 0.1F, 50.0F, Fluid.Water, 40.1F);
            expect("parse 液體 EditItem：照原版載入", got.getCapacity() == 50.0F && near(got.getAmount(), 40.1F));
            noParse = true;
            got = fluidLoad(own, conn, 1.0F, Fluid.Water, 0.8F, 1.0F, Fluid.Water, 0.3F);
            noParse = false;
            expect("parse 液體 沒經過 parseBegin：on 當成別人的容器不動", near(got.getAmount(), loads ? 0.3F : 0.8F));
            refused++;
        }

        // ---- SyncItemActivated ----
        Stub torch = stub(1, 1, 0);
        torch.activatable = true;
        torch.setCurrentUses(14);
        activated(torch, conn, 142);
        expect("手電筒 uses 142＞14：伺服器 " + torch.getCurrentUses(), torch.getCurrentUses() == (on ? 14 : 142));
        refused++;
        torch.setCurrentUses(14);
        activated(torch, conn, 10);
        expect("手電筒 uses 10＜14：各模式採用", torch.getCurrentUses() == 10);
        torch.setCurrentUses(14);
        activated(torch, conn, -5);
        expect("手電筒 uses -5：on 留伺服器的", torch.getCurrentUses() == (on ? 14 : -5));
        refused++;

        // ---- keepDelta：回寫給原版換算後恰好是伺服器的值 ----
        if (!"vanilla".equals(mode)) {
            Method kd = Class.forName(GUARD).getDeclaredMethod("keepDelta", int.class, int.class);
            kd.setAccessible(true);
            int bad = 0;
            int[] maxes = {1, 2, 3, 7, 10, 20, 100, 142, 166, 1000, 10000, 99999, 100000};
            for (int max : maxes) {
                for (int have = 0; have <= max; have++) {
                    if ((int) (max * (float) kd.invoke(null, have, max)) != have) {
                        bad++;
                    }
                }
            }
            expect("keepDelta：maxUses " + Arrays.toString(maxes) + " 的每一格換算回原值（錯 " + bad + " 格）", bad == 0);
            // maxUses 到 2^23 以上 float 表示不了每一格：只要求不多給
            int[][] big = {{8388608, 8388607}, {16777216, 8388607}, {16777216, 8388608}, {16777216, 8388609}, {16777216, 16777215}, {100000000, 99999999}};
            StringBuilder over = new StringBuilder();
            for (int[] mh : big) {
                int got = (int) (mh[0] * (float) kd.invoke(null, mh[1], mh[0]));
                if (got > mh[1]) {
                    over.append(' ').append(mh[0]).append('/').append(mh[1]).append("→").append(got);
                }
            }
            expect("keepDelta：maxUses 2^23、2^24 以上不多給一格（多給的：" + over + "）", over.length() == 0);
        }

        List<String> rows = rows(log, " kept via=", " logged via=");
        if (on || observe) {
            int loud = refused - quiet;
            expect("refused 恰 " + refused + "（實際 " + accessor("refusedForTest") + "）、quiet 恰 " + quiet + "、每個 loud 一行（實際 " + rows.size() + "）",
                    (long) accessor("refusedForTest") == refused && (long) accessor("quietForTest") == quiet && rows.size() == loud);
            String verb = on ? " kept " : " logged ";
            expect("log 動詞是" + verb.trim() + "、帶歸屬、物品、欄位、連線玩家、計數",
                    rows.stream().allMatch(x -> x.contains(TAG + verb))
                    && rows.get(0).contains(" via=stats where=own item=Base.Stub#") && rows.get(0).contains(" condition=10>1 connectionPlayers=7:tester refused=1 quiet=0 suppressed=0 anomalies=0."));
            String first = TAG + " 首次生效 mode=" + (on ? "on" : "observe") + " reflect=ok.";
            expect("首次生效行恰 1 行", rows(log, first).size() == 1);
            long anomalies = on ? 3 : 2;   // 讀溫度拋例外（on 退回時再拋一次）＋沒經過 parseBegin
            expect("anomalies 恰 " + anomalies + "（實際 " + accessor("anomaliesForTest") + "）", (long) accessor("anomaliesForTest") == anomalies);
        } else {
            expect(mode + "：零 kept／logged 行", rows.isEmpty());
            if ("off".equals(mode)) {
                expect("off：零計數、首次生效行寫 mode=off",
                        (long) accessor("refusedForTest") == 0 && rows(log, TAG + " 首次生效 mode=off reflect=ok.").size() == 1);
            }
        }

        if (failed > 0) {
            OUT.println("item-stats-guard FAIL " + failed + " 項");
            System.exit(1);
        }
        OUT.println("item-stats-guard OK mode=" + mode);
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
            DebugLog.log("[ItemStatsGuardTest] self-check");
        } catch (Throwable e) {
            t = e;
        }
        expect("自驗：DebugLog.log 真的拋例外（" + t + "）", t instanceof IllegalStateException);
        t = null;
        Stub h = stub(1, 10, 0);
        try {
            stats(h, ContainerID.ContainerType.PlayerInventory, conn, x -> x.condition = 10);
        } catch (Throwable e) {
            t = e;
        }
        expect("首次生效與 kept 記錄拋例外：processServer 照常跑完、不外拋、耐久仍是 1、anomalies 2（" + t + "）",
                t == null && h.cond == 1 && (long) accessor("anomaliesForTest") == 2);
        oom = true;
        t = null;
        try {
            stats(stub(1, 10, 0), ContainerID.ContainerType.PlayerInventory, conn, x -> x.condition = 10);
        } catch (Throwable e) {
            t = e;
        }
        expect("Error 照常外拋：日誌鏈拋 OutOfMemoryError 時不被吞，從 processServer 拋出（" + t + "）", t instanceof OutOfMemoryError);
        OUT.println(failed == 0 ? "item-stats-guard OK mode=logthrow" : "item-stats-guard FAIL " + failed + " 項");
        System.exit(failed == 0 ? 0 : 1);
    }

    private static void explode() {
        if (oom) {
            throw new OutOfMemoryError("<test> logger oom");
        }
        throw new IllegalStateException("<test> logger exploded");
    }

    // ---- 跑真 processServer ----

    private static ItemStatsPacket stats(InventoryItem item, ContainerID.ContainerType type, UdpConnection c, Consumer<ItemStatsPacket> fill)
            throws Exception {
        ItemStatsPacket p = new ItemStatsPacket();
        point(p.containerId, item, type);
        p.id = item.id;
        p.condition = item.getCondition();
        p.usedDelta = item instanceof DrainableComboItem ? item.getCurrentUses() * item.getUseDelta() : 0.0F;   // 原版客戶端的編碼
        p.heat = item.getItemHeat();
        p.isWet = item.isWet();
        p.wetCooldown = item.getWetCooldown();
        FluidContainer fc = item.getFluidContainer();
        if (fc != null) {   // 原版客戶端：有液體元件就帶整份容器
            p.isFluidContainer = true;
            p.fluidContainer.setCapacity(fc.getCapacity());
            p.fluidContainer.copyFluidsFrom(fc);
        }
        fill.accept(p);
        p.processServer(null, c);
        return p;
    }

    private static SyncItemFieldsPacket fields(InventoryItem item, ContainerID.ContainerType type, UdpConnection c,
            Consumer<SyncItemFieldsPacket> fill) throws Exception {
        SyncItemFieldsPacket p = new SyncItemFieldsPacket();
        point((ContainerID) field(SyncItemFieldsPacket.class, "containerId").get(p), item, type);
        p.itemId = item.id;
        p.condition = item.getCondition();
        p.headCondition = item.getHeadCondition();
        p.haveBeenRepaired = item.getHaveBeenRepaired();
        p.uses = item.getCurrentUses();
        fill.accept(p);
        p.processServer(null, c);
        return p;
    }

    /** 伺服器那件先有保留鍵 server，封包帶 client。 */
    private static SyncItemFieldsPacket fieldsWithModData(Stub item, ContainerID.ContainerType type, UdpConnection c,
            Consumer<SyncItemFieldsPacket> fill) throws Exception {
        item.getModData().rawset(ECON, "server");
        return fields(item, type, c, x -> {
            fill.accept(x);
            x.moddata = table(ECON, "client");
        });
    }

    private static void activated(InventoryItem item, UdpConnection c, int uses) throws Exception {
        SyncItemActivatedPacket p = new SyncItemActivatedPacket();
        IsoPlayer pl = c.players[0];
        ItemContainer inv = container(item);
        pl.setInventory(inv);
        ((ConnectionPlayer) field(SyncItemActivatedPacket.class, "player").get(p)).setPlayer(pl);
        p.itemId = item.id;
        p.activated = true;
        p.uses = uses;
        p.processServer(null, c);
    }

    /** 伺服器那份液體（cap/fluid/amt），客戶端送 (ccap/cfluid/camt) 的位元組，經 parseBegin＋fluidLoad；讀完的位置要等於原版 load。 */
    private static FluidContainer fluidLoad(ContainerID.ContainerType type, UdpConnection c, float cap, Fluid fluid, float amt,
            float ccap, Fluid cfluid, float camt) throws Exception {
        FluidContainer client = newFc();
        fill(client, ccap, cfluid, camt);
        ByteBuffer bb = ByteBuffer.allocate(4096);
        client.save(bb);
        bb.putInt(0x5A5A5A5A);   // 後面還有別的欄位
        bb.flip();
        ByteBuffer vb = bb.duplicate();
        newFc().load(vb, 251);
        int end = vb.position();
        Stub item = fluidStub(cap, fluid, amt);
        SyncItemFieldsPacket p = new SyncItemFieldsPacket();
        point((ContainerID) field(SyncItemFieldsPacket.class, "containerId").get(p), item, type);
        Class<?> g = Class.forName(GUARD);
        if (!noParse) {
            g.getMethod("parseBegin", SyncItemFieldsPacket.class, zombie.network.IConnection.class).invoke(null, p, c);
        }
        g.getMethod("fluidLoad", FluidContainer.class, ByteBuffer.class, int.class).invoke(null, item.getFluidContainer(), bb, 251);
        expect("fluidLoad 讀完的位置等於原版 load（" + bb.position() + " vs " + end + "）、下一個欄位讀得到",
                bb.position() == end && bb.getInt() == 0x5A5A5A5A);
        return item.getFluidContainer();
    }

    // ---- 替身 ----

    /** processServer 會動到的無關欄位全部蓋掉（Unsafe 配置的物品沒有 script）；耐久、頭部、修理次數放替身欄位。 */
    public static class Stub extends InventoryItem {
        int cond;
        int max;
        int rep;
        int head;
        boolean hasHead;
        boolean activatable;
        boolean boom;

        public Stub() {
            super(null, null, null, (String) null);
        }

        @Override public void setCondition(int c) { cond = Math.max(0, Math.min(max, c)); }
        @Override public int getCondition() { return cond; }
        @Override public int getConditionMax() { return max; }
        @Override public boolean hasHeadCondition() { return hasHead; }
        @Override public int getHeadCondition() { return head; }
        @Override public void setHeadCondition(int v) { head = v; }
        @Override public int getHaveBeenRepaired() { return rep; }
        @Override public void setHaveBeenRepaired(int n) { rep = n; }
        @Override public void setRemoteControlID(int id) { }
        @Override public int getCurrentAmmoCount() { return 0; }
        @Override public void setCustomName(boolean b) { }
        @Override public void setFavorite(boolean b) { }
        @Override public void setAttachedSlot(int slot) { }
        @Override public void setAttachedSlotType(String type) { }
        @Override public void setAttachedToModel(String model) { }
        @Override public boolean canBeActivated() { return activatable; }
        @Override public float getItemHeat() {
            if (boom) {
                throw new IllegalStateException("<test> boom");
            }
            return super.getItemHeat();
        }
        @Override public boolean canEmitLight() { return false; }
        @Override public String getFullType() { return "Base.Stub"; }
    }

    /** DrainableComboItem、Food 是 final：用 Unsafe 配置的真物品，耐久 10/10（setCondition 同值不觸發壞掉）、modData 表先放好。 */
    private static <T extends InventoryItem> T real(Class<T> type) throws Exception {
        T it = alloc(type);
        it.id = nextId++;
        field(InventoryItem.class, "conditionMax").setInt(it, 10);
        it.setConditionWhileLoading(10);
        field(InventoryItem.class, "table").set(it, new KahluaTableImpl(new LinkedHashMap<>()));
        return it;
    }

    private static Stub stub(int cond, int max, int rep) throws Exception {
        Stub s = alloc(Stub.class);
        s.id = nextId++;
        s.max = max;
        s.cond = cond;
        s.rep = rep;
        field(InventoryItem.class, "table").set(s, new KahluaTableImpl(new LinkedHashMap<>()));
        return s;
    }

    private static DrainableComboItem battery(int uses) throws Exception {
        DrainableComboItem b = real(DrainableComboItem.class);
        b.setUseDelta(0.007F);
        b.setCurrentUses(uses);
        return b;
    }

    private static Food apple(float calories) throws Exception {
        Food a = real(Food.class);
        a.setCalories(calories);
        a.setName("Apple");
        return a;
    }

    private static void foodName(ItemStatsPacket p, String name, boolean custom) {
        p.isFood = true;
        p.calories = 95.0F;
        p.name = name;
        p.isCustomName = custom;
    }

    private static Stub fluidStub(float cap, Fluid fluid, float amt) throws Exception {
        Stub s = stub(1, 1, 0);
        FluidContainer fc = newFc();
        fill(fc, cap, fluid, amt);
        Method add = GameEntity.class.getDeclaredMethod("addComponent", Component.class);
        add.setAccessible(true);
        add.invoke(s, fc);
        return s;
    }

    private static FluidContainer newFc() throws Exception {
        Constructor<FluidContainer> ctor = FluidContainer.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        return ctor.newInstance();
    }

    private static void fill(FluidContainer fc, float cap, Fluid fluid, float amt) {
        fc.Empty();
        fc.setCapacity(cap);
        fc.addFluid(fluid, amt);
    }

    private static ItemContainer container(InventoryItem item) throws Exception {
        ItemContainer c = alloc(ItemContainer.class);
        ArrayList<InventoryItem> list = new ArrayList<>();
        list.add(item);
        setField(ItemContainer.class, c, "items", list);
        return c;
    }

    private static void point(ContainerID cid, InventoryItem item, ContainerID.ContainerType type) throws Exception {
        setField(ContainerID.class, cid, "container", container(item));
        setField(ContainerID.class, cid, "containerType", type);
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
        IsoGridSquare sq = alloc(IsoGridSquare.class);
        p.square = sq;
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

    private static boolean near(float a, float b) {
        return Math.abs(a - b) < 0.001F;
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
        OUT.println((ok ? "isg pass  " : "isg FAIL  ") + what);
        if (!ok) {
            failed++;
        }
    }

    private ItemStatsGuardTest() {}
}
