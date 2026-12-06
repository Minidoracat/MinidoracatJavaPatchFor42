package zombie.mdc;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.zip.ZipFile;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import zombie.iso.objects.IsoHutch;
import zombie.network.GameServer;

/**
 * W118-2 ZoneNetMemo 行為驗證與微基準。
 * 用法：{@code ZoneNetMemoTest <jar> <distJava> on|observe|off}（{@code observe}/{@code off} 須帶
 * {@code -Dmdc.zoneNetMemo=observe|0}）。
 */
public final class ZoneNetMemoTest {

    private static final String DZA = "zombie/iso/areas/DesignationZoneAnimal";
    private static final String HELPER = "zombie/mdc/ZoneNetMemo";
    private static final String ALL_DESC =
            "(Ljava/util/ArrayList;Lzombie/iso/areas/DesignationZoneAnimal;Lzombie/iso/areas/DesignationZoneAnimal;)Ljava/util/ArrayList;";

    private static int failed;
    private static long patchedTopCalls;
    private static long vanillaTopCalls;
    private static long mutantTopCalls;

    public static void countPatchedTop(Object from) {
        if (from == null) {
            patchedTopCalls++;
        }
    }

    public static void countVanillaTop(Object from) {
        if (from == null) {
            vanillaTopCalls++;
        }
    }

    public static void countMutantTop(Object from) {
        if (from == null) {
            mutantTopCalls++;
        }
    }

    public static void main(String[] args) throws Exception {
        Path jar = Path.of(args[0]);
        Path dist = Path.of(args[1]);
        String mode = args[2];
        int wantMode = switch (mode) {
            case "on" -> ZoneNetMemo.MODE_ON;
            case "observe" -> ZoneNetMemo.MODE_OBSERVE;
            case "off" -> ZoneNetMemo.MODE_OFF;
            default -> throw new IllegalArgumentException(mode);
        };
        expect("模式與 argv 相符（" + mode + "）", ZoneNetMemo.MODE == wantMode);
        expect("parseMode：null/1/on/bogus→1、2/observe→2、0/off→0",
                ZoneNetMemo.parseMode(null) == 1
                        && ZoneNetMemo.parseMode("1") == 1
                        && ZoneNetMemo.parseMode("on") == 1
                        && ZoneNetMemo.parseMode("bogus") == 1
                        && ZoneNetMemo.parseMode("2") == 2
                        && ZoneNetMemo.parseMode("observe") == 2
                        && ZoneNetMemo.parseMode("0") == 0
                        && ZoneNetMemo.parseMode("off") == 0);

        byte[] vanillaDza;
        try (ZipFile zf = new ZipFile(jar.toFile())) {
            vanillaDza = zf.getInputStream(zf.getEntry(DZA + ".class")).readAllBytes();
        }
        byte[] patchedDza = Files.readAllBytes(dist.resolve(DZA + ".class"));
        byte[] helperBytes = Files.readAllBytes(dist.resolve(HELPER + ".class"));

        Realm vanilla = new Realm(isolated(Map.of(
                DZA, instrumentAllDZones(vanillaDza, "countVanillaTop"))));
        Realm patched = new Realm(isolated(Map.of(
                DZA, instrumentAllDZones(patchedDza, "countPatchedTop"),
                HELPER, helperBytes)));
        Realm mutant = new Realm(isolated(Map.of(
                DZA, instrumentAllDZones(patchedDza, "countMutantTop"),
                HELPER, mutateStripFingerprint(helperBytes))));
        Realm idMutant = new Realm(isolated(Map.of(
                DZA, instrumentAllDZones(patchedDza, "countMutantTop"),
                HELPER, mutateStripIdentityCheck(helperBytes))));

        Field modeField = patched.helper.getDeclaredField("MODE");
        modeField.setAccessible(true);
        expect("隔離 helper 讀到同一個 MODE",
                modeField.getInt(null) == wantMode);

        GameServer.mainThread = Thread.currentThread();

        // 1. 隨機畜牧區佈局（相鄰、重疊、不同層）內：getFullZoneSize 與 getHutchsConnected 與 jar 原版逐元素相同
        testRandomLayouts(vanilla, patched, mode);

        // 2. 範圍之間變動（新增、移除、改 w/h、改 x/y、調換順序）＋ mutant 必須被差分抓到
        testBetweenScopeMutations(vanilla, patched, mutant, idMutant, wantMode);

        // 3. 連續 1000 次：on＝5 次原版（1 miss＋4 抽樣），observe/off＝1000 次原版
        test1000Calls(patched, wantMode);

        // 4. 非主執行緒、mainThread == null、範圍外：走原版
        testBypassConditions(vanilla, patched, wantMode);

        // 5. 巢狀與例外後 depth 歸零
        testNestingAndException(patched, wantMode);

        // 6. 範圍內改清單：離開時停用（exitMismatch）並之後走原版
        if (wantMode != ZoneNetMemo.MODE_OFF) {
            testInScopeMutationDisables(vanilla, patched, wantMode);
        }

        // 7. 用測試鉤子弄壞一筆記憶：on 抽樣抓到（mismatch）並停用、當次回原版
        if (wantMode == ZoneNetMemo.MODE_ON) {
            testCorruptCacheSampleDisables(vanilla, patched);
        }

        // 8. 微基準：666 塊比一次指紋的耗時
        runFingerprintBenchmark(patched, mode);

        if (failed > 0) {
            System.exit(1);
        }
        System.out.println("ZoneNetMemoTest 全數通過（" + mode + "）");
    }

    private static void testRandomLayouts(Realm vanilla, Realm patched, String mode) throws Exception {
        Random rng = new Random(1182L);
        int queries = 0;
        for (int round = 0; round < 30; round++) {
            int count = 6 + rng.nextInt(14);
            List<Spec> specs = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                int x = 100 + rng.nextInt(4) * 5;
                int y = 100 + rng.nextInt(4) * 5;
                int w = 4 + rng.nextInt(4);
                int h = 4 + rng.nextInt(4);
                int z = rng.nextInt(3);
                List<IsoHutch> hutches = new ArrayList<>();
                int hn = rng.nextInt(3);
                for (int k = 0; k < hn; k++) {
                    hutches.add(alloc(IsoHutch.class));
                }
                specs.add(new Spec(x, y, z, w, h, hutches));
            }
            List<Object> vZones = vanilla.setLayout(specs);
            List<Object> pZones = patched.setLayout(specs);
            boolean opened = patched.begin();
            try {
                for (int q = 0; q < 40; q++) {
                    int idx = rng.nextInt(count);
                    int vSize = vanilla.fullZoneSize(vZones.get(idx));
                    int pSize = patched.fullZoneSize(pZones.get(idx));
                    List<?> vH = vanilla.hutchsConnected(vZones.get(idx));
                    List<?> pH = patched.hutchsConnected(pZones.get(idx));
                    if (vSize != pSize || !sameIdentityList(vH, pH)) {
                        expect("隨機佈局輪 " + round + " 查詢 " + q + " 與原版相同", false);
                        return;
                    }
                    queries++;
                }
            } finally {
                patched.end(opened);
            }
        }
        expect("隨機佈局 30 輪共 " + queries + " 次查詢（" + mode + "）與原版逐元素相同", true);
    }

    private static void testBetweenScopeMutations(Realm vanilla, Realm patched, Realm mutant, Realm idMutant, int wantMode)
            throws Exception {
        patched.resetHelper();
        mutant.resetHelper();
        List<Spec> base = new ArrayList<>();
        IsoHutch h0 = alloc(IsoHutch.class);
        IsoHutch h1 = alloc(IsoHutch.class);
        IsoHutch h2 = alloc(IsoHutch.class);
        base.add(new Spec(200, 200, 0, 10, 10, List.of(h0)));
        base.add(new Spec(210, 200, 0, 10, 10, List.of(h1)));
        base.add(new Spec(230, 200, 0, 10, 10, List.of(h2)));
        List<Object> vZones = vanilla.setLayout(base);
        List<Object> pZones = patched.setLayout(base);
        List<Object> mZones = mutant.setLayout(base);
        queryBoth(vanilla, vZones.get(0));
        queryBoth(patched, pZones.get(0));
        queryBoth(mutant, mZones.get(0));
        queryBoth(vanilla, vZones.get(2));
        queryBoth(patched, pZones.get(2));
        queryBoth(mutant, mZones.get(2));

        // 變動 1：新增相連區塊（原本不連的 200 與 230 透過 220 連起來）
        Spec bridge = new Spec(220, 200, 0, 10, 10, List.of());
        Object vb = vanilla.addZone(bridge);
        Object pb = patched.addZone(bridge);
        Object mb = mutant.addZone(bridge);
        expect("範圍間新增橋接區：patched 與原版相同",
                matchesBoth(vanilla, vZones.get(0), patched, pZones.get(0)));
        if (wantMode == ZoneNetMemo.MODE_ON) {
            expect("範圍間新增橋接區：拿掉指紋比對的 mutant 與原版不同（差分抓到）",
                    !matchesBoth(vanilla, vZones.get(0), mutant, mZones.get(0)));
        }

        // 變動 2：原地改 w（讓 bridge 縮小不碰到 230）
        vanilla.resize(vb, 5, 10);
        patched.resize(pb, 5, 10);
        mutant.resize(mb, 5, 10);
        expect("範圍間原地改 w/h：patched 與原版相同",
                matchesBoth(vanilla, vZones.get(0), patched, pZones.get(0)));
        if (wantMode == ZoneNetMemo.MODE_ON) {
            expect("範圍間原地改 w/h：mutant 與原版不同",
                    !matchesBoth(vanilla, vZones.get(0), mutant, mZones.get(0)));
        }

        // 變動 3：原地改 x/y（把 bridge 移到 225 使它連上 230、離開 210）
        vanilla.move(vb, 225, 200);
        patched.move(pb, 225, 200);
        mutant.move(mb, 225, 200);
        expect("範圍間原地改 x/y：patched 與原版相同",
                matchesBoth(vanilla, vZones.get(0), patched, pZones.get(0))
                        && matchesBoth(vanilla, vZones.get(2), patched, pZones.get(2)));
        if (wantMode == ZoneNetMemo.MODE_ON) {
            expect("範圍間原地改 x/y：mutant 在 230 上與原版不同",
                    !matchesBoth(vanilla, vZones.get(2), mutant, mZones.get(2)));
        }

        // 變動 4（F6）：只調換順序（兩塊匹配同一格、各有不同雞舍的區，以第三塊為起點，完全不動幾何）
        IsoHutch hA = alloc(IsoHutch.class);
        IsoHutch hB = alloc(IsoHutch.class);
        IsoHutch hC = alloc(IsoHutch.class);
        List<Spec> orderSpecs = List.of(
                new Spec(800, 800, 0, 10, 10, List.of(hA)),
                new Spec(800, 800, 0, 10, 10, List.of(hB)),
                new Spec(810, 800, 0, 10, 10, List.of(hC)));
        patched.resetHelper();
        idMutant.resetHelper();
        List<Object> vOrder = vanilla.setLayout(orderSpecs);
        List<Object> pOrder = patched.setLayout(orderSpecs);
        List<Object> mOrder = idMutant.setLayout(orderSpecs);
        expect("F6 調換前：patched 與 idMutant 初始以第三塊為起點均與原版相同",
                matchesBoth(vanilla, vOrder.get(2), patched, pOrder.get(2))
                        && matchesBoth(vanilla, vOrder.get(2), idMutant, mOrder.get(2)));
        long invBeforeSwap = patched.counter("invalidationsForTest");
        vanilla.swap(0, 1);
        patched.swap(0, 1);
        idMutant.swap(0, 1);
        expect("F6 只調換順序不動幾何：patched 與原版相同",
                matchesBoth(vanilla, vOrder.get(2), patched, pOrder.get(2)));
        if (wantMode != ZoneNetMemo.MODE_OFF) {
            long invAfterSwap = patched.counter("invalidationsForTest");
            expect("F6 只調換順序不動幾何：invalidations 剛好加 1（實際 +" + (invAfterSwap - invBeforeSwap) + "）",
                    invAfterSwap == invBeforeSwap + 1L);
        }
        if (wantMode == ZoneNetMemo.MODE_ON) {
            expect("F6 只調換順序不動幾何：拿掉逐位置身分比對的 mutant 失敗（差分抓到）",
                    !matchesBoth(vanilla, vOrder.get(2), idMutant, mOrder.get(2)));
        }

        // 變動 5：移除區塊
        vanilla.removeLast();
        patched.removeLast();
        expect("範圍間移除區塊：patched 與原版相同",
                matchesBoth(vanilla, vOrder.get(0), patched, pOrder.get(0)));
        if (wantMode != ZoneNetMemo.MODE_OFF) {
            expect("範圍間變動後 invalidations 增加（實際 " + patched.counter("invalidationsForTest") + "）",
                    patched.counter("invalidationsForTest") >= 2L);
        }
    }

    private static void test1000Calls(Realm patched, int wantMode) throws Exception {
        patched.resetHelper();
        List<Object> zones = patched.setLayout(List.of(
                new Spec(300, 300, 0, 8, 8, List.of()),
                new Spec(308, 300, 0, 8, 8, List.of())));
        patchedTopCalls = 0L;
        boolean opened = patched.begin();
        try {
            for (int i = 0; i < 1000; i++) {
                int s = patched.fullZoneSize(zones.get(0));
                if (s != 128) {
                    expect("1000 次查詢回傳正確面積 128", false);
                    return;
                }
            }
        } finally {
            patched.end(opened);
        }
        long expectedVanilla = wantMode == ZoneNetMemo.MODE_ON ? 5L : 1000L;
        expect("同一範圍連續 1000 次：原版 getAllDZones 呼叫 " + patchedTopCalls + " 次（預期 " + expectedVanilla + "）",
                patchedTopCalls == expectedVanilla);
    }

    private static void testBypassConditions(Realm vanilla, Realm patched, int wantMode) throws Exception {
        patched.resetHelper();
        List<Spec> specs = List.of(
                new Spec(400, 400, 0, 6, 6, List.of()),
                new Spec(406, 400, 0, 6, 6, List.of()));
        List<Object> vZones = vanilla.setLayout(specs);
        List<Object> pZones = patched.setLayout(specs);

        // 範圍外（主執行緒，depth == 0）
        long topBefore = patchedTopCalls;
        int pOut = patched.fullZoneSize(pZones.get(0));
        int vOut = vanilla.fullZoneSize(vZones.get(0));
        expect("範圍外（depth == 0）：回原版結果且呼叫原版", pOut == vOut && patchedTopCalls == topBefore + 1L);
        if (wantMode != ZoneNetMemo.MODE_OFF) {
            expect("範圍外（主執行緒）：outside == 1", patched.counter("outsideForTest") == 1L);
        }

        // 非主執行緒
        int[] bgSize = new int[1];
        boolean[] bgBegin = new boolean[1];
        long topBeforeBg = patchedTopCalls;
        Thread t = new Thread(() -> {
            try {
                bgBegin[0] = patched.begin();
                bgSize[0] = patched.fullZoneSize(pZones.get(0));
            } catch (Exception e) {
                bgSize[0] = -1;
            }
        }, "ZoneMemo-BgTest");
        t.start();
        t.join(2000L);
        expect("非主執行緒：begin 回 false、查詢走原版且不計入主執行緒 outside",
                !bgBegin[0] && bgSize[0] == vOut && patchedTopCalls == topBeforeBg + 1L
                        && (wantMode == ZoneNetMemo.MODE_OFF || patched.counter("outsideForTest") == 1L));

        // mainThread == null
        GameServer.mainThread = null;
        try {
            long topBeforeNull = patchedTopCalls;
            boolean openedNull = patched.begin();
            int nullSize = patched.fullZoneSize(pZones.get(0));
            expect("mainThread == null：begin 回 false、查詢走原版",
                    !openedNull && nullSize == vOut && patchedTopCalls == topBeforeNull + 1L);
        } finally {
            GameServer.mainThread = Thread.currentThread();
        }
    }

    private static void testNestingAndException(Realm patched, int wantMode) throws Exception {
        patched.resetHelper();
        List<Object> zones = patched.setLayout(List.of(new Spec(500, 500, 0, 5, 5, List.of())));
        boolean outer = patched.begin();
        boolean inner = patched.begin();
        expect("巢狀 begin：depth == " + (wantMode == ZoneNetMemo.MODE_OFF ? 0 : 2),
                patched.intCounter("depthForTest") == (wantMode == ZoneNetMemo.MODE_OFF ? 0 : 2));
        boolean caught = false;
        try {
            patched.fullZoneSize(zones.get(0));
            throw new IllegalStateException("boom");
        } catch (IllegalStateException expected) {
            caught = true;
        } finally {
            patched.end(inner);
        }
        expect("內層拋例外 finally end 後 depth == " + (wantMode == ZoneNetMemo.MODE_OFF ? 0 : 1),
                caught && patched.intCounter("depthForTest") == (wantMode == ZoneNetMemo.MODE_OFF ? 0 : 1));
        patched.end(outer);
        expect("外層 end 後 depth 歸零", patched.intCounter("depthForTest") == 0);
    }

    private static void testInScopeMutationDisables(Realm vanilla, Realm patched, int wantMode) throws Exception {
        // F4：範圍內新增區域後，在 end 之前再查同一個起點，當次結果就和原版相同（O(1) 長度檢查觸發失效）
        patched.resetHelper();
        IsoHutch h0 = alloc(IsoHutch.class);
        IsoHutch h1 = alloc(IsoHutch.class);
        List<Spec> specs = List.of(new Spec(600, 600, 0, 5, 5, List.of(h0)));
        List<Object> vZones = vanilla.setLayout(specs);
        List<Object> pZones = patched.setLayout(specs);
        boolean openedAdd = patched.begin();
        try {
            int firstSize = patched.fullZoneSize(pZones.get(0));
            expect("F4 範圍內新增前首次查詢 == 25（實際 " + firstSize + "）", firstSize == 25);
            long invBeforeAdd = patched.counter("invalidationsForTest");
            Spec addedSpec = new Spec(605, 600, 0, 5, 5, List.of(h1));
            vanilla.addZone(addedSpec);
            patched.addZone(addedSpec);
            int pInScopeSize = patched.fullZoneSize(pZones.get(0));
            List<?> pInScopeHutches = patched.hutchsConnected(pZones.get(0));
            int vInScopeSize = vanilla.fullZoneSize(vZones.get(0));
            List<?> vInScopeHutches = vanilla.hutchsConnected(vZones.get(0));
            expect("F4 範圍內新增後在 end 之前再查同起點：當次結果與原版相同（面積 " + pInScopeSize + " == " + vInScopeSize + "）",
                    pInScopeSize == vInScopeSize && sameIdentityList(pInScopeHutches, vInScopeHutches));
            expect("F4 範圍內新增觸發失效且 invalidations == +1",
                    patched.counter("invalidationsForTest") == invBeforeAdd + 1L);
        } finally {
            patched.end(openedAdd);
        }
        expect("F4 範圍內新增後離開 end：未觸發 exitMismatch、未停用",
                patched.counter("exitMismatchForTest") == 0L && !patched.boolCounter("disabledForTest"));

        // 範圍內不變長度（只改相連區座標）後離開：離開時記 exitMismatch 並停用，之後走原版
        patched.resetHelper();
        List<Spec> mutSpecs = List.of(
                new Spec(620, 620, 0, 5, 5, List.of()),
                new Spec(640, 620, 0, 5, 5, List.of()));
        List<Object> vMut = vanilla.setLayout(mutSpecs);
        List<Object> pMut = patched.setLayout(mutSpecs);
        boolean opened = patched.begin();
        try {
            patched.fullZoneSize(pMut.get(0));
            patched.move(pMut.get(1), 625, 620);
        } finally {
            patched.end(opened);
        }
        expect("範圍內改清單（同長度）離開時記 exitMismatch 並停用",
                patched.counter("exitMismatchForTest") == 1L && patched.boolCounter("disabledForTest"));
        vanilla.move(vMut.get(1), 625, 620);
        long topBefore = patchedTopCalls;
        boolean after = patched.begin();
        int pSize = patched.fullZoneSize(pMut.get(0));
        patched.end(after);
        int vSize = vanilla.fullZoneSize(vMut.get(0));
        expect("停用後（" + wantMode + "）：begin 回 false、之後走原版（" + pSize + " == " + vSize + "）",
                !after && pSize == vSize && patchedTopCalls == topBefore + 1L);
    }

    private static void testCorruptCacheSampleDisables(Realm vanilla, Realm patched) throws Exception {
        patched.resetHelper();
        List<Spec> specs = List.of(new Spec(700, 700, 0, 7, 7, List.of()));
        List<Object> vZones = vanilla.setLayout(specs);
        List<Object> pZones = patched.setLayout(specs);
        boolean opened = patched.begin();
        try {
            // 第 1 次是 miss（存入快取）
            int s0 = patched.fullZoneSize(pZones.get(0));
            expect("弄壞記憶前首次查詢正常（" + s0 + "）", s0 == 49);
            // 弄壞這一筆記憶成空清單
            patched.corruptCache(pZones.get(0), new ArrayList<>());
            // 第 2 次查詢是 hits==1，(1 & 255) == 1 觸發抽樣比對，抓到不一致並停用，當次回傳正確原版值
            int s1 = patched.fullZoneSize(pZones.get(0));
            int v1 = vanilla.fullZoneSize(vZones.get(0));
            expect("抽樣抓到弄壞的記憶：mismatch==1、disabled==true、當次回原版值 " + v1,
                    s1 == v1 && patched.counter("mismatchForTest") == 1L && patched.boolCounter("disabledForTest"));
        } finally {
            patched.end(opened);
        }
    }

    private static void runFingerprintBenchmark(Realm patched, String mode) throws Exception {
        patched.resetHelper();
        List<Spec> specs = new ArrayList<>(666);
        for (int i = 0; i < 666; i++) {
            specs.add(new Spec((i % 40) * 20, (i / 40) * 20, i % 3, 12, 12, List.of()));
        }
        List<Object> zones = patched.setLayout(specs);
        boolean opened = patched.begin();
        try {
            patched.fullZoneSize(zones.get(0));
        } finally {
            patched.end(opened);
        }
        Method match = patched.helper.getDeclaredMethod("matchesFingerprintForTest");
        match.setAccessible(true);
        if (mode.equals("off")) {
            // off 模式下沒有拍照，強制觸發一次拍照測指紋本身成本無妨，但直接量呼應實際模式即可
            Method resnap = patched.helper.getDeclaredMethod("resnapshot");
            resnap.setAccessible(true);
            resnap.invoke(null);
        }
        for (int i = 0; i < 20_000; i++) {
            if (!((Boolean) match.invoke(null))) {
                throw new AssertionError("warmup fingerprint mismatch");
            }
        }
        int iters = 200_000;
        long t0 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            if (!((Boolean) match.invoke(null))) {
                throw new AssertionError("bench fingerprint mismatch");
            }
        }
        long elapsed = System.nanoTime() - t0;
        double usPerCall = (double) elapsed / iters / 1000.0;
        System.out.printf(Locale.ROOT, "ZoneNetMemoTest bench (666 zones, %s): %.3f us/fingerprint (%d iters, %d ms)%n",
                mode, usPerCall, iters, elapsed / 1_000_000L);
    }

    private static boolean matchesBoth(Realm vanilla, Object vz, Realm patched, Object pz) throws Exception {
        int vs = vanilla.fullZoneSize(vz);
        List<?> vh = vanilla.hutchsConnected(vz);
        boolean opened = patched.begin();
        int ps;
        List<?> ph;
        try {
            ps = patched.fullZoneSize(pz);
            ph = patched.hutchsConnected(pz);
        } finally {
            patched.end(opened);
        }
        return vs == ps && sameIdentityList(vh, ph);
    }

    private static void queryBoth(Realm r, Object z) throws Exception {
        boolean opened = r.begin();
        try {
            r.fullZoneSize(z);
            r.hutchsConnected(z);
        } finally {
            r.end(opened);
        }
    }

    private static boolean sameIdentityList(List<?> a, List<?> b) {
        if (a.size() != b.size()) {
            return false;
        }
        for (int i = 0; i < a.size(); i++) {
            if (a.get(i) != b.get(i)) {
                return false;
            }
        }
        return true;
    }

    private record Spec(int x, int y, int z, int w, int h, List<IsoHutch> hutches) {}

    private static final class Realm {
        final Class<?> dza;
        final Class<?> helper;
        final Field listField, xf, yf, zf, wf, hf, hutchsField;
        final Method fullZoneSizeM, hutchsConnectedM;

        Realm(ClassLoader cl) throws Exception {
            this.dza = cl.loadClass(DZA.replace('/', '.'));
            Class<?> h = null;
            try {
                h = cl.loadClass(HELPER.replace('/', '.'));
                if (h.getClassLoader() != cl) {
                    h = null;
                }
            } catch (ClassNotFoundException ignored) {
            }
            this.helper = h;
            this.listField = dza.getField("designationAnimalZoneList");
            this.xf = dza.getField("x");
            this.yf = dza.getField("y");
            this.zf = dza.getField("z");
            this.wf = dza.getField("w");
            this.hf = dza.getField("h");
            this.hutchsField = dza.getField("hutchs");
            this.hutchsField.setAccessible(true);
            this.fullZoneSizeM = dza.getMethod("getFullZoneSize");
            this.hutchsConnectedM = dza.getMethod("getHutchsConnected");
        }

        @SuppressWarnings("unchecked")
        ArrayList<Object> list() throws Exception {
            return (ArrayList<Object>) listField.get(null);
        }

        List<Object> setLayout(List<Spec> specs) throws Exception {
            ArrayList<Object> l = list();
            l.clear();
            List<Object> out = new ArrayList<>(specs.size());
            for (Spec s : specs) {
                Object z = newZone(s);
                l.add(z);
                out.add(z);
            }
            return out;
        }

        Object addZone(Spec s) throws Exception {
            Object z = newZone(s);
            list().add(z);
            return z;
        }

        Object newZone(Spec s) throws Exception {
            Object z = alloc(dza);
            xf.setInt(z, s.x);
            yf.setInt(z, s.y);
            zf.setInt(z, s.z);
            wf.setInt(z, s.w);
            hf.setInt(z, s.h);
            hutchsField.set(z, new ArrayList<>(s.hutches));
            return z;
        }

        void resize(Object z, int w, int h) throws Exception {
            wf.setInt(z, w);
            hf.setInt(z, h);
        }

        void move(Object z, int x, int y) throws Exception {
            xf.setInt(z, x);
            yf.setInt(z, y);
        }

        void swap(int i, int j) throws Exception {
            ArrayList<Object> l = list();
            Object tmp = l.get(i);
            l.set(i, l.get(j));
            l.set(j, tmp);
        }

        void removeLast() throws Exception {
            ArrayList<Object> l = list();
            l.remove(l.size() - 1);
        }

        int fullZoneSize(Object z) throws Exception {
            return (Integer) fullZoneSizeM.invoke(z);
        }

        List<?> hutchsConnected(Object z) throws Exception {
            return (List<?>) hutchsConnectedM.invoke(z);
        }

        boolean begin() throws Exception {
            if (helper == null) {
                return false;
            }
            return (Boolean) helper.getMethod("begin").invoke(null);
        }

        void end(boolean opened) throws Exception {
            if (helper != null) {
                helper.getMethod("end", boolean.class).invoke(null, opened);
            }
        }

        void resetHelper() throws Exception {
            if (helper != null) {
                Method m = helper.getDeclaredMethod("resetForTest");
                m.setAccessible(true);
                m.invoke(null);
            }
        }

        void corruptCache(Object key, ArrayList<?> bad) throws Exception {
            Method m = helper.getDeclaredMethod("corruptCacheForTest", dza, ArrayList.class);
            m.setAccessible(true);
            m.invoke(null, key, bad);
        }

        long counter(String name) throws Exception {
            Method m = helper.getDeclaredMethod(name);
            m.setAccessible(true);
            return (Long) m.invoke(null);
        }

        int intCounter(String name) throws Exception {
            Method m = helper.getDeclaredMethod(name);
            m.setAccessible(true);
            return (Integer) m.invoke(null);
        }

        boolean boolCounter(String name) throws Exception {
            Method m = helper.getDeclaredMethod(name);
            m.setAccessible(true);
            return (Boolean) m.invoke(null);
        }
    }

    private static byte[] instrumentAllDZones(byte[] clsBytes, String counterMethod) {
        ClassReader cr = new ClassReader(clsBytes);
        ClassWriter cw = new ClassWriter(0);
        cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                MethodVisitor mv = super.visitMethod(access, name, desc, sig, ex);
                if ("getAllDZones".equals(name) && ALL_DESC.equals(desc)) {
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitCode() {
                            super.visitCode();
                            super.visitVarInsn(Opcodes.ALOAD, 2);
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, "zombie/mdc/ZoneNetMemoTest",
                                    counterMethod, "(Ljava/lang/Object;)V", false);
                        }
                    };
                }
                return mv;
            }
        }, 0);
        return cw.toByteArray();
    }

    /** 拿掉指紋比對的 mutant：hasSnap 為真時 matchesFingerprint 與 sameListLength 直接回 true。 */
    private static byte[] mutateStripFingerprint(byte[] helperBytes) {
        ClassReader cr = new ClassReader(helperBytes);
        ClassWriter cw = new ClassWriter(0);
        cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                MethodVisitor mv = super.visitMethod(access, name, desc, sig, ex);
                if (("matchesFingerprint".equals(name) || "sameListLength".equals(name)) && "()Z".equals(desc)) {
                    MethodVisitor out = new MethodVisitor(Opcodes.ASM9, null) {};
                    mv.visitCode();
                    mv.visitFieldInsn(Opcodes.GETSTATIC, HELPER, "hasSnap", "Z");
                    mv.visitInsn(Opcodes.IRETURN);
                    mv.visitMaxs(1, 0);
                    mv.visitEnd();
                    return out;
                }
                return mv;
            }
        }, 0);
        return cw.toByteArray();
    }

    /** F6 mutant：保留 matchesFingerprint 的長度與座標比對，只拿掉逐位置身分比對（z != zones[i]）。 */
    private static byte[] mutateStripIdentityCheck(byte[] helperBytes) {
        ClassReader cr = new ClassReader(helperBytes);
        ClassWriter cw = new ClassWriter(0);
        int[] stripped = {0};
        cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                MethodVisitor mv = super.visitMethod(access, name, desc, sig, ex);
                if ("matchesFingerprint".equals(name) && "()Z".equals(desc)) {
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitJumpInsn(int opcode, org.objectweb.asm.Label label) {
                            if (opcode == Opcodes.IF_ACMPNE) {
                                stripped[0]++;
                                super.visitInsn(Opcodes.POP2);
                            } else {
                                super.visitJumpInsn(opcode, label);
                            }
                        }
                    };
                }
                return mv;
            }
        }, 0);
        if (stripped[0] != 1) {
            throw new AssertionError("預期 matchesFingerprint 恰 1 個 IF_ACMPNE，實際 " + stripped[0]);
        }
        return cw.toByteArray();
    }

    private static ClassLoader isolated(Map<String, byte[]> own) {
        return new ClassLoader(ZoneNetMemoTest.class.getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                synchronized (getClassLoadingLock(name)) {
                    byte[] b = own.get(name.replace('.', '/'));
                    if (b == null) {
                        return super.loadClass(name, resolve);
                    }
                    Class<?> c = findLoadedClass(name);
                    return c != null ? c : defineClass(name, b, 0, b.length);
                }
            }
        };
    }

    @SuppressWarnings("unchecked")
    private static <T> T alloc(Class<T> type) throws Exception {
        Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        return (T) ((sun.misc.Unsafe) f.get(null)).allocateInstance(type);
    }

    private static void expect(String what, boolean ok) {
        System.out.println((ok ? "znm pass  " : "znm FAIL  ") + what);
        if (!ok) {
            failed++;
        }
    }

    private ZoneNetMemoTest() {
    }
}
