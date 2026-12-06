package zombie.worldMap.symbols;

import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;

import org.joml.Matrix4f;

import zombie.characters.Faction;
import zombie.core.fonts.AngelCodeFont;
import zombie.core.random.RandStandard;
import zombie.core.textures.Texture;
import zombie.iso.areas.SafeHouse;
import zombie.network.GameClient;
import zombie.ui.TextManager;
import zombie.worldMap.UIWorldMap;
import zombie.worldMap.UIWorldMapV3;
import zombie.worldMap.WorldMap;
import zombie.worldMap.WorldMapRenderer;
import zombie.worldMap.network.WorldMapSymbolNetworkInfo;
import zombie.worldMap.styles.WorldMapStyle;
import zombie.worldMap.styles.WorldMapTextStyleLayer;

/**
 * W117 行為驗證（裸 JVM，全用真 class；docs/patches.md 2dy）。參數 {@code vanilla|on|verify|off}：vanilla 跑在沒有手術的
 * 測試 jar 上，其餘跑在手術後的 view 上、以 {@code -Dmdc.mapSymbolMemo} 選模式。
 *
 * <p>輸出三個摘要給 build-client.ps1 比對：
 * <ul>
 * <li>{@code mapsym-digest=}：主情境每一幀畫出的標記與版面、迴圈外的原版查詢結果與掃描次數。四種模式必須相同。情境含
 * 雙地圖交錯、幀與幀之間改安全屋與陣營、清單換順序與換物件、名字是 null、查詢丟例外、非 client、別的執行緒、hitTest。</li>
 * <li>{@code mapsym-mut=}：迴圈進行中把某人加進安全屋的那一幀。vanilla＝verify＝off，on 不同（負對照：證明記憶真的生效、
 * 測試分得出差別）。</li>
 * <li>{@code mapsym-after=}：之後一幀。四種模式相同（on 已在抽樣時發現不一致而停用）。</li>
 * </ul>
 * 測試內另驗：同作者 300 則標記的掃描次數（原版 900、on 是 2 次加抽樣）、抽樣停用、例外後不殘留在迴圈內的狀態。
 */
public final class MapSymbolMemoBehaviorTest {

    static String mode;
    static Class<?> memo;
    static sun.misc.Unsafe unsafe;
    static WorldMapStyle style;
    static WorldMapSymbols syms;
    static UIWorldMap ui;
    static UIWorldMap ui2;
    static final SymbolsRenderData rd = new SymbolsRenderData();
    static final SymbolsLayoutData dl = new SymbolsLayoutData();
    static CountingList myHouse;
    static CountingFactions factionList;
    static int lastRendered;
    static int lastShared;
    static String lastError;
    static int failed;

    public static void main(String[] args) throws Exception {
        mode = args[0];
        setUp();
        failed += check("測試 jar 與模式一致（vanilla 的 renderMain 沒有手術，其餘有）", patchedJar() == !mode.equals("vanilla"));
        if (!mode.equals("vanilla")) {
            memo = Class.forName("zombie.mdc.MapSymbolMemo");
            int expected = switch (mode) { case "off" -> 0; case "verify" -> 2; default -> 1; };
            Field f = memo.getDeclaredField("MODE");
            f.setAccessible(true);
            failed += check("-Dmdc.mapSymbolMemo 與模式一致", f.getInt(null) == expected);
        }

        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        mainScenario(digest);
        scanCount();
        timing();
        MessageDigest mut = MessageDigest.getInstance("SHA-256");
        MessageDigest after = MessageDigest.getInstance("SHA-256");
        mutation(mut, after);

        System.out.println("mapsym-digest=" + HexFormat.of().formatHex(digest.digest()));
        System.out.println("mapsym-mut=" + HexFormat.of().formatHex(mut.digest()));
        System.out.println("mapsym-after=" + HexFormat.of().formatHex(after.digest()));
        if (memo != null) {
            System.out.println("  " + mode + " counters " + call("counters"));
        }
        if (failed != 0) {
            throw new AssertionError("MapSymbolMemoBehaviorTest " + mode + "：" + failed + " 項失敗");
        }
        System.out.println("MapSymbolMemoBehaviorTest " + mode + " 全部通過");
    }

    // ---------------------------------------------------------------- 情境

    /** 主情境：每一幀的結果寫進 digest。 */
    static void mainScenario(MessageDigest d) throws Exception {
        frame(d, "base", ui);
        int sharedTotal = 0;
        for (int i = 0; i < syms.getSymbolCount(); i++) {
            sharedTotal += syms.getSymbolByIndex(i).isShared() ? 1 : 0;
        }
        failed += check("替身有效：第一幀分享標記有畫也有不畫（" + lastShared + "/" + sharedTotal + "），文字標記有畫",
                lastShared > 0 && lastShared < sharedTotal && texts() > 0);
        frame(d, "mini", ui2);
        frame(d, "base-again", ui);
        foreign(d, "foreign-1");

        rendererBoolean(ui, "RemoteSymbols", false);
        frame(d, "remote-off", ui);
        rendererBoolean(ui, "RemoteSymbols", true);

        myHouse.remove("ann");
        frame(d, "ann-left-house", ui);
        frame(d, "ann-left-house-mini", ui2);
        myHouse.add("ann");
        foreign(d, "foreign-2");

        Faction mine = factionList.get(0);
        mine.getPlayers().add("bob");
        frame(d, "bob-joined-faction", ui);
        mine.getPlayers().remove("bob");

        Collections.reverse(SafeHouse.getSafehouseList());
        frame(d, "houses-reversed", ui);
        Collections.reverse(SafeHouse.getSafehouseList());

        CountingFactions reversed = new CountingFactions();
        reversed.addAll(factionList);
        Collections.reverse(reversed);
        Faction.factions = reversed;
        frame(d, "factions-replaced", ui);
        Faction.factions = factionList;

        GameClient.username = null;
        frame(d, "username-null", ui);
        GameClient.username = "me";

        WorldMapSymbolNetworkInfo info = syms.getSymbolByIndex(firstShared("ann", 6)).getNetworkInfo();
        set(WorldMapSymbolNetworkInfo.class, info, "author", null);
        frame(d, "author-null", ui);
        info.setAuthor("ann");

        // 找不到的名字會掃到這個 owner 是 null 的陣營 → 原版 NPE；記憶不得吞掉或改變例外，例外後不得留在迴圈內
        Faction broken = new Faction("broken", "x");
        set(Faction.class, broken, "owner", null);
        factionList.add(broken);
        frame(d, "faction-npe", ui);
        failed += check("owner 是 null 的陣營讓 renderMain 照原版丟 NullPointerException",
                "java.lang.NullPointerException".equals(lastError));
        failed += check("例外飛出後不留在迴圈範圍內", !inLoop());
        factionList.remove(broken);

        GameClient.client = false;
        frame(d, "not-client", ui);
        failed += check("非 client 時照原版丟 IllegalStateException", "java.lang.IllegalStateException".equals(lastError));
        failed += check("例外飛出後不留在迴圈範圍內（非 client）", !inLoop());
        GameClient.client = true;

        frame(d, "final", ui);
        frame(d, "final-mini", ui2);

        if (memo != null) {
            boolean active = !mode.equals("off");
            failed += check("主情境後計數合理（" + call("counters") + "）",
                    active ? !disabled() && counter("mismatches") == 0 && counter("foreignThread") >= 2 && counter("renders") > 0
                            && (mode.equals("verify") ? counter("sampled") == counter("hits") : counter("hits") > 0)
                            : counter("renders") == 0 && counter("hits") == 0 && counter("scans") == 0);
        }
    }

    /** 同一位作者 300 則只分享給安全屋的標記：原版每則掃 3 次安全屋清單；on 整幀掃 2 次（自己、作者各 1）加上抽樣重查。 */
    static void scanCount() throws Exception {
        WorldMapSymbols many = new WorldMapSymbols();
        for (int i = 0; i < 300; i++) {
            share(tex(many, 9998f + (i % 20) * 0.2f, 9998f + (i / 20) * 0.2f, 1f), "ann", 4);
        }
        UIWorldMap u = newMap(many, 400f, 300f, 19f, 10000f, 10000f, false);
        long before = myHouse.calls;
        long sampledBefore = memo == null ? 0 : counter("sampled");
        rd.renderMain(u, many, dl, style);
        long scans = myHouse.calls - before;
        // on 的抽樣每次多掃一次（這一幀只查安全屋，每次都從我的安全屋掃起）
        long sampled = memo == null ? 0 : counter("sampled") - sampledBefore;
        System.out.println("  " + mode + " 300 則同作者標記：畫出 " + rendered().size() + "、掃安全屋清單 " + scans + " 次（其中抽樣 "
                + sampled + " 次）");
        failed += check("300 則同作者標記都畫出", rendered().size() == 300);
        failed += check("掃描次數：原版、off、verify 900，on 是自己與作者各 1 次加上抽樣（實際 " + scans + "）",
                mode.equals("on") ? scans == 2 + sampled && sampled <= 1 : scans == 900);
    }

    /** 正式服規模（12-06：安全屋 595、陣營 175、分享標記 644、作者 39）的 renderMain 耗時，只印不判。 */
    static void timing() throws Exception {
        Random rnd = new Random(1206);
        List<String> authors = new ArrayList<>();
        for (int i = 0; i < 39; i++) {
            authors.add("author" + i);
        }
        ArrayList<SafeHouse> houses = SafeHouse.getSafehouseList();
        List<SafeHouse> saved = new ArrayList<>(houses);
        houses.clear();
        for (int i = 0; i < 595; i++) {
            SafeHouse h = new SafeHouse(i * 10, 0, 5, 5, "houseOwner" + i);
            for (int k = 0; k < 6; k++) {
                h.getPlayers().add("resident" + rnd.nextInt(5000));
            }
            houses.add(h);
        }
        for (int i = 0; i < authors.size(); i++) {
            houses.get(rnd.nextInt(houses.size())).getPlayers().add(authors.get(i));
        }
        houses.get(400).getPlayers().add("me");
        ArrayList<Faction> savedFactions = Faction.factions;
        ArrayList<Faction> factions = new ArrayList<>();
        for (int i = 0; i < 175; i++) {
            Faction f = new Faction("faction" + i, "factionOwner" + i);
            for (int k = 0; k < 4; k++) {
                f.getPlayers().add("member" + rnd.nextInt(5000));
            }
            factions.add(f);
        }
        factions.get(100).getPlayers().add("me");
        Faction.factions = factions;
        WorldMapSymbols big = new WorldMapSymbols();
        for (int i = 0; i < 644; i++) {
            float x = 9990f + rnd.nextFloat() * 20f;
            float y = 9992f + rnd.nextFloat() * 16f;
            // 53 則給所有人；其餘 591 則（正式服每幀要查的數量）給陣營、安全屋或兩者
            int flags = i < 53 ? 1 : 2 * (1 + rnd.nextInt(3));
            share(tex(big, x, y, 1f), authors.get(rnd.nextInt(authors.size())), flags);
        }
        UIWorldMap u = newMap(big, 400f, 300f, 19f, 10000f, 10000f, false);
        for (int i = 0; i < 30; i++) {
            rd.renderMain(u, big, dl, style);
        }
        long t0 = System.nanoTime();
        int frames = 200;
        for (int i = 0; i < frames; i++) {
            rd.renderMain(u, big, dl, style);
        }
        long us = (System.nanoTime() - t0) / 1000L / frames;
        System.out.println("  mapsym-time mode=" + mode + " 安全屋 595、陣營 175、分享標記 644、作者 39：每次 renderMain " + us
                + " µs（畫出 " + rendered().size() + "）");
        houses.clear();
        houses.addAll(saved);
        Faction.factions = savedFactions;
    }

    /**
     * 迴圈進行中改安全屋成員（真遊戲不會發生，用來證明記憶生效）：第一次查 mut 時掃到最後一間安全屋的瞬間把 mut 加進我的
     * 安全屋。原版、verify、off 從第 2 則起看得到；on 整幀沿用第一次查到的 null。之後一幀 on 已停用，四種模式相同。
     */
    static void mutation(MessageDigest mutDigest, MessageDigest afterDigest) throws Exception {
        WorldMapSymbols many = new WorldMapSymbols();
        int n = 1200;
        for (int i = 0; i < n; i++) {
            share(tex(many, 9998f + (i % 40) * 0.1f, 9998f + (i / 40) * 0.13f, 1f), "mut", 4);
        }
        UIWorldMap u = newMap(many, 400f, 300f, 19f, 10000f, 10000f, false);
        ArrayList<SafeHouse> houses = SafeHouse.getSafehouseList();
        CountingList last = new CountingList("tail");
        houses.get(houses.size() - 1).setPlayers(last);

        last.trigger = () -> myHouse.add("mut");
        if (mode.equals("on")) {
            call("sampleCountdownForTest", Integer.MAX_VALUE);
        }
        frame(mutDigest, "mut-A", u);
        int renderedA = lastRendered;
        System.out.println("  " + mode + " mut-A 畫出 " + renderedA + "/" + n);
        if (mode.equals("on")) {
            failed += check("on：迴圈內沿用第一次查到的答案（0 則）且還沒停用", renderedA == 0 && !disabled());
        } else {
            failed += check(mode + "：第 2 則起照原版看得到（" + (n - 1) + " 則）", renderedA == n - 1);
        }
        if (mode.equals("verify")) {
            failed += check("verify：第一次命中就發現不一致並停用", disabled() && counter("mismatches") == 1);
        }

        myHouse.remove("mut");
        last.trigger = () -> myHouse.add("mut");
        if (mode.equals("on")) {
            call("sampleCountdownForTest", staticValue("SAMPLE_EVERY"));
        }
        frame(new Throwaway(), "mut-B", u);
        if (mode.equals("on")) {
            failed += check("on：每 SAMPLE_EVERY 次命中的抽樣發現不一致，本次啟動回原版（畫出 " + lastRendered + "）",
                    disabled() && counter("mismatches") == 1 && lastRendered > 0 && lastRendered < n - 1);
        }

        frame(afterDigest, "after", u);
        failed += check("之後一幀全部看得到", lastRendered == n);
        if (mode.equals("off")) {
            failed += check("off：從頭到尾沒有停用、沒有計數", !disabled() && counter("renders") == 0);
        }
    }

    // ---------------------------------------------------------------- 單幀

    /** 畫一幀並把結果寫進 digest：畫出的標記與版面、例外、迴圈外原版 isVisible 與 hitTest 的結果與掃描次數。 */
    static void frame(MessageDigest d, String label, UIWorldMap u) throws Exception {
        WorldMapSymbols s = u.getSymbolsDirect();
        String error = "-";
        try {
            rd.renderMain(u, s, dl, style);
        } catch (RuntimeException e) {
            error = e.getClass().getName();
        }
        lastError = error;
        put(d, "frame " + label + " error=" + error);
        List<WorldMapBaseSymbol> out = rendered();
        int shared = 0;
        for (WorldMapBaseSymbol c : out) {
            shared += c.isShared() ? 1 : 0;
            put(d, describe(c));
        }
        lastRendered = out.size();
        lastShared = shared;
        put(d, "rendered=" + out.size() + " shared=" + shared);
        long before = scans();
        StringBuilder visible = new StringBuilder();
        for (int i = 0; i < s.getSymbolCount(); i++) {
            try {
                visible.append(s.getSymbolByIndex(i).isVisible(u) ? '1' : '0');
            } catch (RuntimeException e) {
                visible.append('E');
            }
        }
        String hit;
        try {
            hit = String.valueOf(s.hitTest(u, u.width / 2f, u.height / 2f));
        } catch (RuntimeException e) {
            hit = e.getClass().getName();
        }
        put(d, "outside visible=" + visible + " hit=" + hit + " scans=" + (scans() - before));
        if (!(d instanceof Throwaway)) {
            System.out.println("  " + mode + " " + label + "：畫出 " + out.size() + "（分享 " + shared + "）error=" + error);
        }
    }

    /** 別的執行緒畫同一份標記（MinidoracatPerf 這類工具或 MOD 可能這樣做）：helper 不得記、結果照原版。 */
    static void foreign(MessageDigest d, String label) throws Exception {
        SymbolsRenderData other = new SymbolsRenderData();
        SymbolsLayoutData otherLayout = new SymbolsLayoutData();
        long before = scans();
        String[] result = new String[1];
        Thread t = new Thread(() -> {
            try {
                other.renderMain(ui, syms, otherLayout, style);
                result[0] = "rendered=" + other.symbols.size();
            } catch (RuntimeException e) {
                result[0] = e.getClass().getName();
            }
        }, "mapsym-foreign");
        t.start();
        t.join();
        put(d, "foreign " + label + " " + result[0] + " scans=" + (scans() - before));
    }

    static String describe(WorldMapBaseSymbol c) {
        SymbolLayout l = dl.symbolToLayout.get(c);
        WorldMapSymbolNetworkInfo info = c.getNetworkInfo();
        return c.getClass().getSimpleName() + " x=" + Float.floatToIntBits(c.x) + " y=" + Float.floatToIntBits(c.y)
                + " w=" + Float.floatToIntBits(c.width) + " h=" + Float.floatToIntBits(c.height)
                + " author=" + (info == null ? "<private>" : info.getAuthor())
                + (l == null ? " layout=none" : " layout=" + Float.floatToIntBits(l.x) + "," + Float.floatToIntBits(l.y) + ","
                        + l.collided + "," + l.isAuthorHidden);
    }

    static List<WorldMapBaseSymbol> rendered() {
        return new ArrayList<>(rd.symbols);
    }

    static int texts() {
        int n = 0;
        for (WorldMapBaseSymbol c : rd.symbols) {
            n += c instanceof WorldMapTextSymbol ? 1 : 0;
        }
        return n;
    }

    static long scans() {
        return myHouse.calls + ((CountingFactions) Faction.factions).scans;
    }

    static int firstShared(String author, int flags) {
        for (int i = 0; i < syms.getSymbolCount(); i++) {
            WorldMapSymbolNetworkInfo info = syms.getSymbolByIndex(i).getNetworkInfo();
            if (info != null && author.equals(info.getAuthor()) && info.isVisibleToFaction() == ((flags & 2) != 0)
                    && info.isVisibleToSafehouse() == ((flags & 4) != 0) && !info.isVisibleToEveryone()) {
                return i;
            }
        }
        throw new IllegalStateException("沒有 " + author + " flags=" + flags);
    }

    // ---------------------------------------------------------------- 替身

    static void setUp() throws Exception {
        Field uf = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        uf.setAccessible(true);
        unsafe = (sun.misc.Unsafe) uf.get(null);
        RandStandard.INSTANCE.init();
        GameClient.client = true;
        GameClient.username = "me";

        AngelCodeFont font = (AngelCodeFont) unsafe.allocateInstance(AngelCodeFont.class);
        Class<?> charDef = Class.forName("zombie.core.fonts.AngelCodeFont$CharDef");
        Object chars = java.lang.reflect.Array.newInstance(charDef, 256);
        for (int i = 32; i < 127; i++) {
            Object cd = unsafe.allocateInstance(charDef);
            set(charDef, cd, "width", (short) 8);
            set(charDef, cd, "xadvance", (short) 9);
            java.lang.reflect.Array.set(chars, i, cd);
        }
        set(AngelCodeFont.class, font, "chars", chars);
        set(AngelCodeFont.class, font, "lineHeight", 20);
        TextManager.instance.font = font;
        style = new WorldMapStyle();
        set(WorldMapTextStyleLayer.class, style.getDefaultTextLayer(), "lineHeight", 20);

        // 安全屋：我的（第一間，成員清單會計數）、bob 的、30 間不相干的
        ArrayList<SafeHouse> houses = SafeHouse.getSafehouseList();
        houses.clear();
        SafeHouse home = new SafeHouse(0, 0, 5, 5, "me");
        myHouse = new CountingList("me", "ann", "dan");
        home.setPlayers(myHouse);
        houses.add(home);
        houses.add(new SafeHouse(10, 0, 5, 5, "bob"));
        for (int i = 0; i < 30; i++) {
            SafeHouse h = new SafeHouse(20 + i * 10, 0, 5, 5, "houseOwner" + i);
            h.getPlayers().add("resident" + i);
            houses.add(h);
        }
        // 陣營：我的（me 是 owner、ann 是成員）、bob 的、20 個不相干的
        factionList = new CountingFactions();
        Faction mine = new Faction("mine", "me");
        mine.getPlayers().add("ann");
        factionList.add(mine);
        Faction bobs = new Faction("bobs", "bob");
        bobs.getPlayers().add("eve");
        factionList.add(bobs);
        for (int i = 0; i < 20; i++) {
            Faction f = new Faction("faction" + i, "factionOwner" + i);
            f.getPlayers().add("member" + i);
            factionList.add(f);
        }
        Faction.factions = factionList;

        syms = new WorldMapSymbols();
        String[] authors = {"me", "ann", "bob", "cat", "dan"};
        int[] flags = {0, 1, 2, 4, 6, 8, 16};   // 8＝名單有我，16＝名單只有別人
        int k = 0;
        for (String author : authors) {
            for (int flag : flags) {
                float x = k % 6 == 5 ? 12000f : 9994f + (k % 7) * 2f;
                float y = 9995f + (k / 7) * 2f;
                WorldMapBaseSymbol s = tex(syms, x, y, 1f);
                WorldMapSymbolNetworkInfo info = share(s, author, flag & 7);
                if ((flag & 8) != 0) {
                    info.addPlayer("me");
                }
                if ((flag & 16) != 0) {
                    info.addPlayer("zed");
                }
                k++;
            }
        }
        // 尺寸門檻擋下的、寬是 NaN 的、隱藏的、非玩家標記、私人與分享的文字、畫面外的文字
        share(tex(syms, 10001f, 10001f, 0.05f), "bob", 2);
        WorldMapTextureSymbol nan = tex(syms, 10003f, 10000f, 1f);
        set(WorldMapBaseSymbol.class, nan, "width", Float.NaN);
        share(nan, "cat", 4);
        WorldMapTextureSymbol hidden = tex(syms, 10002f, 9999f, 1f);
        hidden.setVisible(false);
        share(hidden, "ann", 1);
        tex(syms, 9999f, 10003f, 1f).setUserDefined(false);
        syms.addUntranslatedText("hello world", null, 10002f, 10002f, 1f, 1f, 1f, 1f);
        WorldMapTextSymbol sharedText = syms.addUntranslatedText("shared note", null, 9997f, 10004f, 1f, 1f, 1f, 1f);
        share(sharedText, "ann", 4);
        syms.addUntranslatedText("far away text", null, 12002f, 10002f, 1f, 1f, 1f, 1f);

        ui = newMap(syms, 400f, 300f, 19f, 10000f, 10000f, false);
        ui2 = newMap(syms, 300f, 200f, 18.5f, 10001f, 10001f, true);
    }

    static UIWorldMap newMap(WorldMapSymbols s, float w, float h, float zoom, float cx, float cy, boolean mini) throws Exception {
        WorldMapRenderer r = new WorldMapRenderer();
        UIWorldMap u = (UIWorldMap) unsafe.allocateInstance(UIWorldMap.class);
        WorldMap wm = new WorldMap();
        wm.data.add(null);
        set(UIWorldMap.class, u, "worldMap", wm);
        set(UIWorldMap.class, u, "renderer", r);
        set(UIWorldMap.class, u, "style", style);
        set(UIWorldMap.class, u, "symbolsLayoutData", new SymbolsLayoutData(u));
        set(UIWorldMap.class, u, "apiV3", new UIWorldMapV3(u));
        set(UIWorldMap.class, u, "symbols", s);
        u.width = w;
        u.height = h;
        set(WorldMapRenderer.class, r, "width", (int) w);
        set(WorldMapRenderer.class, r, "height", (int) h);
        set(WorldMapRenderer.class, r, "worldMap", wm);
        set(WorldMapRenderer.class, r, "displayZoomF", zoom);
        set(WorldMapRenderer.class, r, "zoomF", zoom);
        set(WorldMapRenderer.class, r, "centerWorldX", cx);
        set(WorldMapRenderer.class, r, "centerWorldY", cy);
        Matrix4f proj = (Matrix4f) get(WorldMapRenderer.class, r, "projection");
        Matrix4f mv = (Matrix4f) get(WorldMapRenderer.class, r, "modelView");
        Matrix4f mvp = (Matrix4f) get(WorldMapRenderer.class, r, "modelViewProjection");
        proj.setOrtho(-w / 2f, w / 2f, h / 2f, -h / 2f, -2000f, 2000f);
        mv.identity();
        proj.mul(mv, mvp);
        r.setBoolean("RemoteSymbols", true);
        r.setBoolean("MiniMapSymbols", mini);
        return u;
    }

    static void rendererBoolean(UIWorldMap u, String name, boolean value) {
        u.getAPI().getRenderer().setBoolean(name, value);
    }

    static WorldMapTextureSymbol tex(WorldMapSymbols s, float x, float y, float scale) throws Exception {
        WorldMapTextureSymbol t = new WorldMapTextureSymbol(s);
        t.width = 18f;
        t.height = 18f;
        t.texture = (Texture) unsafe.allocateInstance(Texture.class);
        t.setPosition(x, y);
        t.setRGBA(1f, 1f, 1f, 1f);
        t.setScale(scale);
        s.addSymbol(t);
        return t;
    }

    /** flags：1＝所有人、2＝陣營、4＝安全屋。 */
    static WorldMapSymbolNetworkInfo share(WorldMapBaseSymbol s, String author, int flags) {
        WorldMapSymbolNetworkInfo info = new WorldMapSymbolNetworkInfo();
        info.setAuthor(author);
        info.setVisibleToEveryone((flags & 1) != 0);
        info.setVisibleToFaction((flags & 2) != 0);
        info.setVisibleToSafehouse((flags & 4) != 0);
        s.setNetworkInfo(info);
        return info;
    }

    /** 安全屋成員清單：計 contains 次數（每次 hasSafehouse 從頭掃到這間就呼叫一次）；trigger 在下一次 contains 時執行一次。 */
    static final class CountingList extends ArrayList<String> {
        long calls;
        Runnable trigger;

        CountingList(String... names) {
            super(List.of(names));
        }

        @Override
        public boolean contains(Object o) {
            calls++;
            Runnable t = trigger;
            if (t != null) {
                trigger = null;
                t.run();
            }
            return super.contains(o);
        }
    }

    /** 陣營清單：計 get(0) 次數（每次 getPlayerFaction 從頭掃一次）。 */
    static final class CountingFactions extends ArrayList<Faction> {
        long scans;

        @Override
        public Faction get(int index) {
            if (index == 0) {
                scans++;
            }
            return super.get(index);
        }
    }

    /** 不收集的 digest（on 模式部分過期的那一幀不比對）。 */
    static final class Throwaway extends MessageDigest {
        Throwaway() {
            super("throwaway");
        }

        @Override
        protected void engineUpdate(byte input) {}

        @Override
        protected void engineUpdate(byte[] input, int offset, int len) {}

        @Override
        protected byte[] engineDigest() {
            return new byte[0];
        }

        @Override
        protected void engineReset() {}
    }

    // ---------------------------------------------------------------- 工具

    static boolean patchedJar() throws Exception {
        try (InputStream in = SymbolsRenderData.class.getResourceAsStream("SymbolsRenderData.class")) {
            return new String(in.readAllBytes(), StandardCharsets.ISO_8859_1).contains("zombie/mdc/MapSymbolMemo");
        }
    }

    static Object call(String name, Object... args) throws Exception {
        for (Method m : memo.getDeclaredMethods()) {
            if (m.getName().equals(name) && m.getParameterCount() == args.length) {
                m.setAccessible(true);
                return m.invoke(null, args);
            }
        }
        throw new NoSuchMethodException("MapSymbolMemo." + name);
    }

    static Object staticValue(String name) throws Exception {
        Field f = memo.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(null);
    }

    static long counter(String name) throws Exception {
        return (Long) staticValue(name);
    }

    static boolean disabled() throws Exception {
        return memo != null && (Boolean) call("isDisabled");
    }

    static boolean inLoop() throws Exception {
        return memo != null && (Boolean) call("isInLoop");
    }

    static void put(MessageDigest d, String line) {
        d.update(line.getBytes(StandardCharsets.UTF_8));
        d.update((byte) '\n');
    }

    static void set(Class<?> c, Object target, String name, Object value) throws Exception {
        Field f = c.getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    static Object get(Class<?> c, Object target, String name) throws Exception {
        Field f = c.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    static int check(String what, boolean ok) {
        System.out.println((ok ? "  OK   " : "  FAIL ") + what);
        return ok ? 0 : 1;
    }
}
