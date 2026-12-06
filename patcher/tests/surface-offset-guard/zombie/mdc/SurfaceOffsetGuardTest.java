package zombie.mdc;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.zip.CRC32;

import zombie.core.math.PZMath;
import zombie.debug.DebugLog;
import zombie.debug.DebugType;
import zombie.debug.LogSeverity;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoObject;
import zombie.iso.objects.IsoWorldInventoryObject;
import zombie.util.list.PZArrayUtil;

/**
 * W116 SurfaceOffsetGuard 行為驗證（argv：{@code on}／{@code off}／{@code vanilla}／{@code logthrow}）。伺服器 build.ps1 與 client
 * build-client.ps1 共用這一份：兩邊的 helper 同名、同欄位。直接呼叫 public 的 {@code fixPlacedItemRenderOffsets()}，
 * 格子、物件用 Unsafe 配置（不跑建構子）：沒有 sprite 的 IsoObject 檯面高度就是 {@code renderYOffset}。
 * <ul>
 *   <li>on：9 種以上不丟例外、結果等於陣列無上限的參考實作、越界次數照實計；8 種以內與原版逐位相同；緩衝長大後不誤報；
 *       兩條執行緒交錯時各用各的緩衝；console 的 W116 行內容正確，前 20 次逐筆、之後每 100 次一行。</li>
 *   <li>off（kill switch 實跑）與 vanilla（只有 jar 原版，負對照）：第 9 種丟 {@code Index 8 out of bounds for length 8}、
 *       物品高度沒動；兩條執行緒交錯時共用陣列被另一格蓋掉；不記 W116 行。</li>
 *   <li>logthrow（helper on）：日誌串流丟 RuntimeException 時照常跑完、結果照舊；丟 OutOfMemoryError 時照常外拋。</li>
 * </ul>
 * 8 種以內的隨機格子印 {@code surface-digest=}，建置腳本比對各模式相同。
 */
public final class SurfaceOffsetGuardTest {

    /** DebugLog 換了 stdOut 也不影響測試自己的輸出（建置腳本讀這裡的 OK／FAIL 與 surface-digest）。 */
    private static final PrintStream OUT = System.out;
    private static final ByteArrayOutputStream LOG = new ByteArrayOutputStream();
    private static int failed;
    private static String mode;
    private static boolean oom;

    record Ref(float[] zoff, int kinds) {}

    public static void main(String[] args) throws Exception {
        mode = args.length == 0 ? "on" : args[0];
        // 沒有 RandStandard 時 DebugLog.log 丟 ExceptionInInitializerError（helper 吞掉），就驗不到 log 行
        zombie.core.random.RandStandard.INSTANCE.init();
        DebugType.General.setLogSeverity(LogSeverity.All);
        if (mode.equals("logthrow")) {
            logThrow();
        } else {
            DebugLog.getInstance().setStdOut(LOG);
            behavior();
        }
        if (failed > 0) {
            OUT.println("SurfaceOffsetGuardTest " + mode + "：" + failed + " 項失敗");
            System.exit(1);
        }
        OUT.println("SurfaceOffsetGuardTest " + mode + " 全數通過");
    }

    static void behavior() throws Exception {
        boolean on = mode.equals("on");
        if (mode.equals("vanilla")) {
            boolean absent;
            try {
                Class.forName("zombie.mdc.SurfaceOffsetGuard");
                absent = false;
            } catch (ClassNotFoundException e) {
                absent = true;
            }
            expect("vanilla：classpath 上沒有 helper（跑的是 jar 原版）", absent);
        } else {
            expect("開關與 argv 相符", guardEnabled() == on);
        }

        // 1 種、8 種：三種模式都一樣
        expect("1 種高度：地上物品都吸附到 7", ints(run(heights(7), items(0, 30))).equals("7 7"));
        float[] step8 = steps(8);
        Fixture eight = square(step8, items(0, 30, 60, 90), null);
        Ref eightRef = reference(eight.objects);
        expect("8 種高度：地上物品 0／30／60／90 → 7 28 56 56，與參考實作逐位相同",
                ints(run(eight)).equals("7 28 56 56") && same(eight, eightRef));
        expect("0 個物件：不丟例外", runQuiet(square(new float[0], new float[0], null)) == null);
        Fixture onlyItems = square(new float[0], items(48), null);
        expect("只有地上物品：吸附到 0", runQuiet(onlyItems) == null && onlyItems.items.get(0).zoff == 0f);
        Fixture extended = square(heights(7, 14), items(30, 30), new boolean[]{true, false});
        run(extended);
        expect("extendedPlacement 的物品不動、其他照吸附",
                extended.items.get(0).zoff == 30 / 96f && extended.items.get(1).zoff == 14 / 96f);
        Fixture unordered = square(heights(21, 7, 14), items(0, 10, 15, 30), null);
        Ref unorderedRef = reference(unordered.objects);
        run(unordered);
        expect("高度不是由低到高（原版就怪的順序）：與參考實作逐位相同", same(unordered, unorderedRef));

        // 9 種、13 種
        int before = overflowedCount();
        Fixture nine = square(steps(9), items(0, 30, 60, 90), null);
        Throwable nineThrown = runQuiet(nine);
        Fixture thirteen = square(steps(13), items(0, 30, 60, 95), null);
        Throwable thirteenThrown = runQuiet(thirteen);
        if (on) {
            expect("on：9 種不丟例外、7 28 56 63", nineThrown == null && ints(nine).equals("7 28 56 63"));
            expect("on：13 種不丟例外、7 28 56 91", thirteenThrown == null && ints(thirteen).equals("7 28 56 91"));
            expect("on：越界次數各加 1", overflowedCount() == before + 2);
            List<String> rows = w116Rows();
            expect("on：9 種、13 種各記一行（座標、物件數、累計）",
                    rows.size() == 2
                    && rows.get(0).contains("W116 square=0,0,0 objects=13: more than 8 surface heights, vanilla throws")
                    && rows.get(0).contains("(total=" + (before + 1) + ")")
                    && rows.get(1).contains("W116 square=0,0,0 objects=17:") && rows.get(1).contains("(total=" + (before + 2) + ")"));
            Fixture again = run(square(step8, items(0, 30, 60, 90), null));
            expect("on：緩衝長大後再跑 8 種，結果照舊 7 28 56 56、不算越界、不記",
                    ints(again).equals("7 28 56 56") && overflowedCount() == before + 2 && w116Rows().size() == 2);
        } else {
            expect(mode + "：9 種丟原版的越界例外、物品高度沒動", vanillaThrow(nineThrown) && ints(nine).equals("0 30 60 90"));
            expect(mode + "：13 種丟原版的越界例外", vanillaThrow(thirteenThrown));
            if (!mode.equals("vanilla")) {
                expect(mode + "：越界次數不動", overflowedCount() == before);
            }
        }

        // 連續 25 次（超過逐筆 log 的 20 次，走限頻分支）
        int thrown = 0;
        before = overflowedCount();
        for (int i = 0; i < 25; i++) {
            if (runQuiet(square(steps(9), items(90), null)) != null) {
                thrown++;
            }
        }
        expect("連續 25 次 9 種：" + (on ? "都不丟、越界次數加 25" : "每次都丟"),
                on ? thrown == 0 && overflowedCount() == before + 25 : thrown == 25);
        if (on) {
            List<String> rows = w116Rows();
            expect("on：累計 " + overflowedCount() + " 次只記前 20 行（實得 " + rows.size() + " 行）",
                    rows.size() == 20 && rows.get(19).contains("(total=20)"));
        }

        randomDiff(on);
        threads(on);

        int total = overflowedCount();
        int want = on ? Math.min(total, 20) + total / 100 : 0;
        expect("console 的 W116 行數 " + w116Rows().size() + "："
                + (on ? "前 20 次逐筆、之後每 100 次一行（累計 " + total + "，要 " + want + "）" : mode + " 不記"),
                w116Rows().size() == want);
    }

    /** 日誌串流一寫就丟 RuntimeException：照常跑完、結果照舊；改丟 OutOfMemoryError 時照常外拋。 */
    static void logThrow() throws Exception {
        DebugLog.getInstance().setStdOut(new OutputStream() {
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
            DebugLog.log("[SurfaceOffsetGuardTest] self-check");
        } catch (Throwable e) {
            t = e;
        }
        expect("自驗：DebugLog.log 真的丟例外（" + t + "）", t instanceof IllegalStateException);
        expect("自驗：helper 是 on", guardEnabled());
        Fixture nine = square(steps(9), items(0, 30, 60, 90), null);
        Throwable thrown = runQuiet(nine);
        expect("日誌丟 RuntimeException：不外拋、7 28 56 63、越界次數 1（" + thrown + "）",
                thrown == null && ints(nine).equals("7 28 56 63") && overflowedCount() == 1);
        oom = true;
        Fixture again = square(steps(9), items(0, 30, 60, 90), null);
        t = null;
        try {
            again.square.fixPlacedItemRenderOffsets();
        } catch (Throwable e) {
            t = e;
        }
        expect("日誌丟 OutOfMemoryError：照常外拋（" + t + "）", t instanceof OutOfMemoryError);
    }

    static void explode() {
        if (oom) {
            throw new OutOfMemoryError("<test> logger oom");
        }
        throw new IllegalStateException("<test> logger exploded");
    }

    static List<String> w116Rows() {
        List<String> rows = new ArrayList<>();
        for (String line : LOG.toString(StandardCharsets.UTF_8).split("\\R")) {
            if (line.contains("[MinidoracatJavaPatch][SurfaceOffsets] W116 ")) {
                rows.add(line);
            }
        }
        return rows;
    }

    /** 2000 格隨機格子（物件 0–40 個，高度含負數、小數、重複）：每格與參考實作逐位比對。 */
    static void randomDiff(boolean on) throws Exception {
        Random rnd = new Random(116);
        CRC32 digest = new CRC32();
        int within = 0;
        int over = 0;
        int mismatches = 0;
        int before = overflowedCount();
        for (int s = 0; s < 2000; s++) {
            int n = rnd.nextInt(41);
            float[] palette = new float[1 + rnd.nextInt(14)];
            for (int i = 0; i < palette.length; i++) {
                palette[i] = rnd.nextInt(111) - 10 + (rnd.nextInt(4) == 0 ? rnd.nextInt(10) / 10f : 0f);
            }
            List<IsoObject> objects = new ArrayList<>();
            List<IsoWorldInventoryObject> items = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                if (rnd.nextInt(10) < 7) {
                    objects.add(object(palette[rnd.nextInt(palette.length)]));
                } else {
                    IsoWorldInventoryObject item = item(rnd.nextFloat() * 1.2f - 0.1f, rnd.nextInt(7) == 0);
                    objects.add(item);
                    items.add(item);
                }
            }
            Fixture f = fixture(objects, items);
            float[] original = zoffs(f);
            Ref ref = reference(objects);
            boolean fits = ref.kinds <= 8;
            Throwable t = runQuiet(f);
            boolean ok;
            if (on || fits) {
                ok = t == null && same(f, ref);
            } else {
                ok = vanillaThrow(t) && java.util.Arrays.equals(zoffs(f), original);
            }
            if (!ok) {
                mismatches++;
            }
            if (fits) {
                within++;
                for (float z : zoffs(f)) {
                    int bits = Float.floatToIntBits(z);
                    digest.update(new byte[]{(byte) bits, (byte) (bits >> 8), (byte) (bits >> 16), (byte) (bits >> 24)});
                }
                digest.update(n);
            } else {
                over++;
            }
        }
        // 種子 116 實得 1799／201；門檻只防分布改壞到某一邊幾乎沒有樣本。
        expect("隨機 2000 格：8 種以內 " + within + " 格、超過 " + over + " 格都夠多", within >= 150 && over >= 150);
        expect("隨機 2000 格：" + (on ? "全部" : "8 種以內") + "與參考實作逐位相同、超過的" + (on ? "不丟" : "丟原版例外且不動") + "（不符 " + mismatches + "）",
                mismatches == 0);
        if (!mode.equals("vanilla")) {
            expect("隨機 2000 格：越界次數" + (on ? "等於超過 8 種的格數" : "不動"),
                    overflowedCount() - before == (on ? over : 0));
        }
        OUT.println("surface-digest=" + Long.toHexString(digest.getValue()) + " squares=" + within);
    }

    /**
     * 確定性交錯：A（高度 7）在第二圈第一次 get 時停住，主執行緒跑完 B（高度 50），再放行 A。
     * 原版共用陣列：A 讀到 B 寫的 50。on：各用各的緩衝。
     */
    static void threads(boolean on) throws Exception {
        CountDownLatch reached = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        IsoWorldInventoryObject itemA = item(0f, false);
        List<IsoObject> pausing = new ArrayList<>() {
            int gets;

            @Override
            public IsoObject get(int index) {
                if (++gets == 3) {   // 2 個物件：第一圈 2 次，第 3 次是第二圈開頭
                    reached.countDown();
                    try {
                        release.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return super.get(index);
            }
        };
        pausing.add(object(7f));
        pausing.add(itemA);
        IsoGridSquare a = squareOf(pausing);
        Throwable[] aThrown = new Throwable[1];
        Thread worker = new Thread(() -> {
            try {
                a.fixPlacedItemRenderOffsets();
            } catch (Throwable t) {
                aThrown[0] = t;
            }
        }, "surface-offset-A");
        worker.start();
        boolean paused = reached.await(10, TimeUnit.SECONDS);
        Fixture b = square(heights(50), items(0), null);
        run(b);
        release.countDown();
        worker.join(10_000);
        int gotA = Math.round(itemA.zoff * 96f);
        expect("兩條執行緒交錯：B=50；A=" + gotA + (on ? "（on 要 7，各用各的緩衝）" : "（原版共用陣列被 B 蓋掉，要 50）"),
                paused && !worker.isAlive() && aThrown[0] == null && ints(b).equals("50") && gotA == (on ? 7 : 50));
    }

    // ---- 參考實作：照原版，陣列長度是物件數＋1 ----

    static Ref reference(List<IsoObject> objects) {
        int n = objects.size();
        int[] offsets = new int[n + 1];
        int kinds = 0;
        for (IsoObject obj : objects) {
            int surface = PZMath.roundToInt(obj.getSurfaceOffsetNoTable());
            if (surface > 0 && !PZArrayUtil.contains(offsets, kinds, surface)) {
                offsets[kinds++] = surface;
            }
        }
        int distinct = kinds;
        if (kinds == 0) {
            offsets[kinds++] = 0;
        }
        List<Float> out = new ArrayList<>();
        for (IsoObject obj : objects) {
            if (obj instanceof IsoWorldInventoryObject w) {
                if (w.isExtendedPlacement()) {
                    out.add(w.zoff);
                    continue;
                }
                int render = PZMath.roundToInt(w.zoff * 96.0F);
                int value = 0;
                for (int j = 0; j < kinds; j++) {
                    if (render <= offsets[j]) {
                        value = offsets[j];
                        break;
                    }
                    value = offsets[j];
                    if (j < kinds - 1 && render < offsets[j + 1]) {
                        break;
                    }
                }
                out.add(value / 96.0F);
            }
        }
        float[] z = new float[out.size()];
        for (int i = 0; i < z.length; i++) {
            z[i] = out.get(i);
        }
        return new Ref(z, distinct);
    }

    // ---- 格子與物件 ----

    record Fixture(IsoGridSquare square, List<IsoObject> objects, List<IsoWorldInventoryObject> items) {}

    static Fixture square(float[] heights, float[] itemZoff, boolean[] extended) throws Exception {
        List<IsoObject> objects = new ArrayList<>();
        List<IsoWorldInventoryObject> items = new ArrayList<>();
        for (float h : heights) {
            objects.add(object(h));
        }
        for (int i = 0; i < itemZoff.length; i++) {
            IsoWorldInventoryObject item = item(itemZoff[i], extended != null && extended[i]);
            objects.add(item);
            items.add(item);
        }
        return fixture(objects, items);
    }

    static Fixture fixture(List<IsoObject> objects, List<IsoWorldInventoryObject> items) throws Exception {
        return new Fixture(squareOf(objects), objects, items);
    }

    static IsoGridSquare squareOf(List<IsoObject> objects) throws Exception {
        IsoGridSquare sq = alloc(IsoGridSquare.class);
        Field f = IsoGridSquare.class.getDeclaredField("objects");
        f.setAccessible(true);
        f.set(sq, objects);
        return sq;
    }

    static IsoObject object(float height) throws Exception {
        IsoObject obj = alloc(IsoObject.class);
        obj.setRenderYOffset(height);   // 沒有 sprite：getSurfaceOffsetNoTable() 就是 renderYOffset
        return obj;
    }

    static IsoWorldInventoryObject item(float zoff, boolean extended) throws Exception {
        IsoWorldInventoryObject item = alloc(IsoWorldInventoryObject.class);
        item.zoff = zoff;
        item.setExtendedPlacement(extended);
        return item;
    }

    @SuppressWarnings("unchecked")
    static <T> T alloc(Class<T> type) throws Exception {
        Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        return (T) ((sun.misc.Unsafe) f.get(null)).allocateInstance(type);
    }

    /** 檯面高度 7、14、…、7k。 */
    static float[] steps(int k) {
        float[] h = new float[k];
        for (int i = 0; i < k; i++) {
            h[i] = 7 * (i + 1);
        }
        return h;
    }

    static float[] heights(float... h) {
        return h;
    }

    /** 地上物品的高度，以 1/96 為單位。 */
    static float[] items(int... units) {
        float[] z = new float[units.length];
        for (int i = 0; i < units.length; i++) {
            z[i] = units[i] / 96f;
        }
        return z;
    }

    static Fixture run(float[] heights, float[] itemZoff) throws Exception {
        return run(square(heights, itemZoff, null));
    }

    static Fixture run(Fixture f) {
        f.square.fixPlacedItemRenderOffsets();
        return f;
    }

    static Throwable runQuiet(Fixture f) {
        try {
            f.square.fixPlacedItemRenderOffsets();
            return null;
        } catch (RuntimeException e) {
            return e;
        }
    }

    static boolean vanillaThrow(Throwable t) {
        return t instanceof ArrayIndexOutOfBoundsException && "Index 8 out of bounds for length 8".equals(t.getMessage());
    }

    static float[] zoffs(Fixture f) {
        float[] z = new float[f.items.size()];
        for (int i = 0; i < z.length; i++) {
            z[i] = f.items.get(i).zoff;
        }
        return z;
    }

    static boolean same(Fixture f, Ref ref) {
        float[] got = zoffs(f);
        if (got.length != ref.zoff.length) {
            return false;
        }
        for (int i = 0; i < got.length; i++) {
            if (Float.floatToIntBits(got[i]) != Float.floatToIntBits(ref.zoff[i])) {
                return false;
            }
        }
        return true;
    }

    static String ints(Fixture f) {
        StringBuilder sb = new StringBuilder();
        for (float z : zoffs(f)) {
            sb.append(sb.length() == 0 ? "" : " ").append(Math.round(z * 96f));
        }
        return sb.toString();
    }

    // vanilla 模式 classpath 上沒有 helper：只在 on／off 呼叫。
    static boolean guardEnabled() {
        return SurfaceOffsetGuard.ENABLED;
    }

    static int overflowedCount() {
        return mode.equals("vanilla") ? 0 : SurfaceOffsetGuard.overflowed.get();
    }

    static void expect(String what, boolean ok) {
        OUT.println((ok ? "  OK   " : "  FAIL ") + what);
        if (!ok) {
            failed++;
        }
    }
}
