package zombie.entity;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CountDownLatch;

import zombie.SandboxOptions;
import zombie.characters.IsoGameCharacter;
import zombie.characters.IsoPlayer;
import zombie.core.utils.UpdateLimit;
import zombie.entity.components.fluids.Fluid;
import zombie.entity.components.fluids.FluidContainer;
import zombie.entity.components.fluids.FluidContainerUpdateSystem;
import zombie.entity.components.fluids.FluidInstance;
import zombie.entity.util.ImmutableArray;
import zombie.inventory.InventoryItem;
import zombie.iso.IsoObject;
import zombie.network.GameServer;

/**
 * W111 沒下雨時跳過集雨容器（docs/patches.md 2ds）。用法：{@code MdcFluidDrySkipTest vanilla|on|onaudit1|onpoint|observe|off|logthrow}。
 * <ul>
 *   <li>vanilla（classpath 不含 dist\java）：fixture 可行（真 FluidContainer、真 Fluid 常數、真 FamilyBucket）＋原版前提：乾燥幀重算髒容器、
 *       蒸發汽油、乾淨非汽油容器欄位全不變、沒資格的髒容器照樣不重算；雨幀對戶外容器加水。</li>
 *   <li>on／observe：同 JVM 雙胞胎差分。A 世界用 child-first loader 從遊戲 jar 載入的原版 {@code FluidContainerUpdateSystem}，
 *       B 世界用手術後版本；鏡像操作後逐幀比每個容器的狀態、onFluidContainerUpdate 與 sync 次數。四組：
 *       高常駐隨機（含 isMeta 成員與 InventoryItem 成員、存 j 讀進 i）、低常駐隨機、同幀連鎖（sync 回呼把汽油倒進排在前／後的容器）、
 *       真 Engine（回呼內替換容器、加新 entity，bucket 事件走原版延遲處理）。</li>
 *   <li>onaudit1（配 on、auditEvery=1，E2E 的驗收組態）：高低常駐隨機雙胞胎逐幀等價、mismatches=0；退避長度與 auditEvery 脫鉤；
 *       BIG 行的格式與每次啟動只印 3 行。</li>
 *   <li>onpoint（配 on、auditEvery=4）：逐條驗 S 的進出、過半退避、降水與背景執行緒（含寫入落在選擇之後）退回原陣列、
 *       稽核抓繞過掛點的髒容器與 Petrol 後停用（先停用再記）、迴圈中停用不清 OUT、停用後照樣心跳。</li>
 *   <li>off：回原陣列、bucket 沒有 listener、S 為空、整個 JVM 沒有本 tag 的記錄。</li>
 *   <li>logthrow（配 on）：日誌鏈拋 RuntimeException 時回傳照常、停用照常、心跳仍讀得到停用原因；MISMATCH 那行拋 Error 時外拋且已停用；
 *       首次生效那行拋 OutOfMemoryError 時外拋。</li>
 * </ul>
 */
public final class MdcFluidDrySkipTest {

    static final int A_INDEX = 7;
    static final int B_INDEX = 3;
    static final String FCUS = "zombie.entity.components.fluids.FluidContainerUpdateSystem";
    static final String TAG = "[MinidoracatJavaPatch][FluidDrySkip]";
    static int failed;
    static boolean oom;
    static Object precipObj;
    static Field precipFinal;
    static Constructor<FluidContainer> fcCtor;
    static Field fAmountCache, fDirty, fColor, fFluids, fiAmount, fiPct, fEquipParent, fPrimaryHand;

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        GameServer.server = true;
        GameServer.mainThread = Thread.currentThread();
        fcCtor = FluidContainer.class.getDeclaredConstructor();
        fcCtor.setAccessible(true);
        fAmountCache = field(FluidContainer.class, "amountCache");
        fDirty = field(FluidContainer.class, "cacheInvalidated");
        fColor = field(FluidContainer.class, "color");
        fFluids = field(FluidContainer.class, "fluids");
        fiAmount = field(FluidInstance.class, "amount");
        fiPct = field(FluidInstance.class, "percentage");
        fEquipParent = field(InventoryItem.class, "equipParent");
        fPrimaryHand = field(IsoGameCharacter.class, "primaryHandItem");
        zombie.iso.weather.ClimateManager climate = zombie.iso.weather.ClimateManager.getInstance();
        Field pf = zombie.iso.weather.ClimateManager.class.getDeclaredField("precipitationIntensity");
        pf.setAccessible(true);
        precipObj = pf.get(climate);
        precipFinal = precipObj.getClass().getDeclaredField("finalValue");
        precipFinal.setAccessible(true);
        precip(0.0F);
        // SandboxOptions 建構子跑 defines.lua／Apocalypse.lua：給一個空的 base／workdir，Apocalypse.lua 不存在時原版直接用預設值。
        // defines.lua 先登記成已載入：42.23 找不到檔時改讀 <文件>/mods/<絕對路徑>（Windows 上 InvalidPathException），
        // 檔案存在時又要 LuaManager.thread（測試沒有 Lua VM）；已載入時 RunLua 直接回傳，兩條都不走。
        java.io.File media = java.nio.file.Files.createTempDirectory("mdc-w111").toFile();
        media.deleteOnExit();
        zombie.ZomboidFileSystem.instance.base.set(media);
        ((zombie.ZomboidFileSystem.PZFolder) field(zombie.ZomboidFileSystem.class, "workdir").get(zombie.ZomboidFileSystem.instance)).set(media);
        zombie.Lua.LuaManager.loaded.add(zombie.ZomboidFileSystem.instance.getMediaFile("lua/shared/defines.lua").getAbsolutePath().replace("\\", "/"));
        switch (mode) {
            case "vanilla" -> vanilla();
            case "on", "observe" -> twin(mode);
            case "onaudit1" -> auditOne();
            case "onpoint" -> onPoint();
            case "off" -> off();
            case "logthrow" -> logThrow();
            default -> check("未知模式 " + mode, false);
        }
        System.out.println(failed == 0 ? "MdcFluidDrySkipTest OK (" + mode + ")" : "MdcFluidDrySkipTest FAILED " + failed);
        System.exit(failed == 0 ? 0 : 1);
    }

    // ------------------------------------------------------------------ vanilla

    static void vanilla() throws Exception {
        String src = String.valueOf(FluidContainerUpdateSystem.class.getProtectionDomain().getCodeSource().getLocation());
        boolean noHelper;
        try {
            Class.forName("zombie.entity.MdcFluidDrySkip");
            noHelper = false;
        } catch (ClassNotFoundException expected) {
            noHelper = true;
        }
        check("vanilla：FluidContainerUpdateSystem 來自遊戲 jar（" + src + "），classpath 沒有 helper", src.endsWith(".jar") && noHelper);
        int day = SandboxOptions.getInstance().getDayLengthMinutes();
        check("vanilla：SandboxOptions 在測試 JVM 用空 media 目錄可初始化，getDayLengthMinutes()=" + day + "（整數除法 day*24/60=" + day * 24 / 60 + "）", day * 24 / 60 > 0);

        EntityBucket bucket = bucket(B_INDEX);
        FluidContainerUpdateSystem sys = new FluidContainerUpdateSystem(0);
        field(FluidContainerUpdateSystem.class, "fluidContainerEntities").set(sys, bucket);
        Obj dirty = make(bucket, 1.0F, 10.0F, Fluid.Water, 2.0F, false);
        Obj petrol = make(bucket, 1.0F, 10.0F, Fluid.Petrol, 2.0F, true);
        Obj clean = make(bucket, 1.0F, 10.0F, Fluid.Water, 2.0F, true);
        Obj empty = make(bucket, 1.0F, 10.0F, null, 0.0F, true);
        Obj noRc = make(bucket, 0.0F, 10.0F, Fluid.Water, 1.0F, false);
        clean.outside = true;
        empty.outside = true;
        check("fixture：真 FluidContainer（private 建構子）、Fluid.Water／Petrol 常數、FamilyBucket 收 5 個成員；髒／乾淨旗標照設定",
                bucket.getEntities().size() == 5 && dirty(dirty) && !dirty(petrol) && !dirty(clean) && !dirty(empty) && dirty(noRc)
                        && "Petrol".equals(fc(petrol).getPrimaryFluid().getFluidTypeString()) && fc(clean).isValid());
        String cleanBefore = state(clean);
        String emptyBefore = state(empty);
        int petrolUpdates = petrol.fluidUpdates;
        float before = fc(petrol).getAmount();
        float evap = 1.0E-4F * 1.0F / (day * 24 / 60);
        limiter(syncLimiter(sys), true);
        sys.updateSimulation();
        float after = fc(petrol).getAmount();
        check("vanilla 乾燥幀：髒容器被重算（cacheInvalidated→false、onFluidContainerUpdate 1 次）", !dirty(dirty) && dirty.fluidUpdates == 1);
        check("vanilla 乾燥幀：汽油蒸發 " + evap + "（" + before + "→" + after + "）、doSync 時 sync 1 次、重算 1 次",
                after < before && Math.abs(before - evap - after) < 1.0E-5F && petrol.syncs == 1 && petrol.fluidUpdates == petrolUpdates + 1);
        check("vanilla 乾燥幀：乾淨非汽油容器（水、空）欄位全不變、沒有回呼與 sync",
                state(clean).equals(cleanBefore) && state(empty).equals(emptyBefore));
        check("vanilla 乾燥幀：rainCatcher 0 的髒容器原版不重算（仍髒、0 次回呼）", dirty(noRc) && noRc.fluidUpdates == 0);
        precip(0.5F);
        float cleanAmount = fc(clean).getAmount();
        limiter(syncLimiter(sys), false);
        sys.updateSimulation();
        float rain = 0.005F * 0.5F * 1.0F * 1.0F * (float) EntitySimulation.getGameSecondsPerTick();
        float got = fc(clean).getAmount() - cleanAmount;
        check("vanilla 雨幀：戶外乾淨容器加水 " + rain + "（實際 " + got + "）、空容器也加水", Math.abs(got - rain) < 1.0E-5F && fc(empty).getAmount() > 0.0F);
        precip(0.0F);
    }

    // ------------------------------------------------------------------ on／observe 雙胞胎

    static final class World {
        final boolean patched;
        final Object system;
        final Method update;
        final UpdateLimit limiter;
        final EntityBucket bucket;
        final GameEntity[] objs;
        final FluidContainer[] parked;
        final IsoPlayer[] holders;

        World(Class<?> sysClass, int index, int n) throws Exception {
            patched = sysClass == FluidContainerUpdateSystem.class;
            system = sysClass.getConstructor(int.class).newInstance(0);
            Field f = sysClass.getDeclaredField("fluidContainerEntities");
            f.setAccessible(true);
            bucket = bucket(index);
            f.set(system, bucket);
            Field l = sysClass.getDeclaredField("objectSyncLimiter");
            l.setAccessible(true);
            limiter = (UpdateLimit) l.get(system);
            update = sysClass.getMethod("updateSimulation");
            objs = new GameEntity[n];
            parked = new FluidContainer[n];
            holders = new IsoPlayer[n];
        }
    }

    /**
     * 隨機雙胞胎的參數。high：操作有 1/4 加 Petrol、rainCatcher 0 佔 30%、會切 canPlayerEmpty／addedToEngine，跑久了 S 常駐很多（過半輪多）；
     * low：流體 16 種裡 1 種 Petrol、rainCatcher 0 佔 10%、每幀操作少、不切 canPlayerEmpty／addedToEngine（這兩種會讓髒容器原版永不重算、一直留在 S），
     * 接近正式服大多數容器長期乾淨的樣子。
     */
    record Profile(String name, int n, int frames, Fluid[] fluids, int rcZeroOf10, int rcZeroOpOf32, int maxOps, boolean toggles, long seed) {
    }

    static final Fluid[] HIGH_FLUIDS = {Fluid.Water, Fluid.TaintedWater, Fluid.Water, Fluid.Petrol};
    static final Fluid[] LOW_FLUIDS = {Fluid.Water, Fluid.TaintedWater, Fluid.Water, Fluid.Water, Fluid.Water, Fluid.TaintedWater, Fluid.Water, Fluid.Water,
            Fluid.Water, Fluid.TaintedWater, Fluid.Water, Fluid.Water, Fluid.Water, Fluid.TaintedWater, Fluid.Water, Fluid.Petrol};
    static final Profile HIGH = new Profile("high", 300, 4000, HIGH_FLUIDS, 3, 16, 5, true, 20261128L);
    static final Profile LOW = new Profile("low", 300, 4000, LOW_FLUIDS, 1, 1, 3, false, 20261129L);

    /** case 8：把 Petrol 讀進原本不在 S 的容器（只靠 load 掛點進 S）的次數。 */
    static int loadPetrolIns;

    static void twin(String mode) throws Exception {
        boolean on = mode.equals("on");
        check("模式與參數一致（" + MdcFluidDrySkip.modeName() + "）", MdcFluidDrySkip.MODE == (on ? MdcFluidDrySkip.ON : MdcFluidDrySkip.OBSERVE));
        java.io.ByteArrayOutputStream logBuf = captureLog();
        URL jar = ImmutableArray.class.getProtectionDomain().getCodeSource().getLocation();
        VanillaLoader loader = new VanillaLoader(jar, MdcFluidDrySkipTest.class.getClassLoader());
        Class<?> vanillaSys = loader.loadClass(FCUS);
        String path = FCUS.replace('.', '/') + ".class";
        String vBytes;
        try (java.io.InputStream in = loader.findResource(path).openStream()) {
            vBytes = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.ISO_8859_1);
        }
        String pBytes;
        try (java.io.InputStream in = MdcFluidDrySkipTest.class.getClassLoader().getResourceAsStream(path)) {
            pBytes = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.ISO_8859_1);
        }
        check("雙胞胎：A 是 jar 原版（獨立 loader、不引用 helper），B 是手術後版本（引用 MdcFluidDrySkip）",
                vanillaSys.getClassLoader() == loader && FluidContainerUpdateSystem.class.getClassLoader() != loader
                        && !vBytes.contains("MdcFluidDrySkip") && pBytes.contains("zombie/entity/MdcFluidDrySkip"));

        World b = randomTwin(mode, vanillaSys, HIGH);
        int n = HIGH.n();
        // 最後幾幀在下雨：停雨後 B 照原版跑兩幀（settle、重建；過半退避時更多），再驗入口回傳
        precip(0.0F);
        for (int i = 0; i < MdcFluidDrySkip.BACKOFF_ROUNDS + 2; i++) {
            b.update.invoke(b.system);
        }
        ImmutableArray<GameEntity> last = MdcFluidDrySkip.entities(b.bucket);
        MdcFluidDrySkip.afterLoop(null);
        check(mode + "：直接呼叫入口 " + (on ? "回精簡陣列（OUT_VIEW）或過半時回原陣列" : "回原版同一個陣列"),
                on ? last == MdcFluidDrySkip.OUT_VIEW || (last == b.bucket.getEntities() && MdcFluidDrySkip.bigRounds > 0) : last == b.bucket.getEntities());
        MdcFluidDrySkip.armBeatForTest();
        MdcFluidDrySkip.entities(b.bucket);
        MdcFluidDrySkip.afterLoop(null);
        String line = MdcFluidDrySkip.lastLine;
        String[] keys = {"mode", "rounds", "dry", "rain", "short", "bucketAvg", "activeAvg", "activeMax", "skippedAvg", "loopUsAvg", "selectUsAvg", "scanUsAvg",
                "rebuilds", "bigRounds", "audits", "mismatches", "touches", "compAdds", "bucketAdds", "loopAdds", "cuts", "relocs", "offThread", "aborted",
                "disabled", "reflect",
                "anomalies", "sDirty", "sPetrol", "sTop"};
        StringBuilder want = new StringBuilder("beat");
        for (String key : keys) {
            want.append(" ").append(key).append("=[^ ]+");
        }
        check(mode + "：心跳欄位齊全且依序、loopUsAvg 三段（短路徑／其他乾燥輪／雨）（" + line + "）", line != null && line.matches(want.toString())
                && line.startsWith("beat mode=" + mode + " ") && line.matches(".* loopUsAvg=[0-9.]+/[0-9.]+/[0-9.]+ .*")
                && line.contains(" mismatches=0 ") && line.contains(" disabled=no ") && line.contains(" reflect=ok "));
        String log = logBuf.toString(java.nio.charset.StandardCharsets.UTF_8);
        check(mode + "：首次生效記一行，沒有 MISMATCH／DISABLED", log.contains(TAG + " active mode=" + mode + " auditEvery=64 bucket=" + n)
                && !log.contains("MISMATCH") && !log.contains("DISABLED"));
        if (!on) {
            // observe：漏掛只計數不停用。高常駐雙胞胎收尾時常駐已過半（只會退避、不稽核），改用新的小 bucket
            EntityBucket vb = bucket(B_INDEX + 5);
            List<Obj> vobjs = fresh(vb, 10);
            round(vb);
            Obj victim = vobjs.get(3);
            fDirty.setBoolean(fc(victim), true);
            boolean same = true;
            for (int i = 0; i < 2 * MdcFluidDrySkip.AUDIT_EVERY; i++) {
                same &= MdcFluidDrySkip.entities(vb) == vb.getEntities();
                MdcFluidDrySkip.afterLoop(null);
            }
            log = logBuf.toString(java.nio.charset.StandardCharsets.UTF_8);
            check("observe：繞過掛點弄髒 → 稽核計 mismatches=" + MdcFluidDrySkip.mismatches + "、記一行 MISMATCH、不停用、照回原陣列",
                    MdcFluidDrySkip.mismatches == 1 && !MdcFluidDrySkip.disabled && same && log.contains(TAG + " MISMATCH mode=observe misses=1"));
        }

        randomTwin(mode, vanillaSys, LOW);
        chainTwin(mode, vanillaSys);
        engineTwin(mode, vanillaSys);
    }

    /** BIG 行（{@link MdcFluidDrySkip} 過半／重找過多時 S 的組成）。 */
    static final java.util.regex.Pattern BIG_LINE = java.util.regex.Pattern.compile(
            "BIG active=\\d+ bucket=\\d+ cause=(half|reloc) dirty=\\d+ petrol=\\d+ top=[^ :,]+:\\d+(,[^ :,]+:\\d+){0,2}");

    /** on＋auditEvery=1（E2E 的驗收組態）：高低常駐隨機雙胞胎；退避不再跟著 auditEvery 縮成 1 輪；BIG 行。 */
    static void auditOne() throws Exception {
        check("onaudit1 配 on、auditEvery=1（" + MdcFluidDrySkip.modeName() + "／" + MdcFluidDrySkip.AUDIT_EVERY + "）",
                MdcFluidDrySkip.MODE == MdcFluidDrySkip.ON && MdcFluidDrySkip.AUDIT_EVERY == 1);
        java.io.ByteArrayOutputStream logBuf = captureLog();
        URL jar = ImmutableArray.class.getProtectionDomain().getCodeSource().getLocation();
        Class<?> vanillaSys = new VanillaLoader(jar, MdcFluidDrySkipTest.class.getClassLoader()).loadClass(FCUS);
        randomTwin("on", vanillaSys, HIGH);
        long dryFrames = 0;
        for (int f = 0; f < HIGH.frames(); f++) {
            dryFrames += f % 500 >= 430 ? 0 : 1;
        }
        long reb = MdcFluidDrySkip.rebuilds;
        long big = MdcFluidDrySkip.bigRounds;
        check("onaudit1/high：退避與 auditEvery 脫鉤 → rebuilds " + reb + "、bigRounds " + big + " 都不超過乾燥輪 " + dryFrames + "/32",
                reb <= dryFrames / 32 && big <= dryFrames / 32);
        String log = logBuf.toString(java.nio.charset.StandardCharsets.UTF_8);
        List<String> bigs = new ArrayList<>();
        for (String s : log.split("\n")) {
            int at = s.indexOf(TAG + " BIG ");
            if (at >= 0) {
                bigs.add(s.substring(at + TAG.length() + 1).stripTrailing());
            }
        }
        check("onaudit1/high：bigRounds=" + big + "，BIG 行每次啟動只印 " + MdcFluidDrySkip.BIG_LOG_MAX + " 行（實際 " + bigs.size() + "）",
                big > MdcFluidDrySkip.BIG_LOG_MAX && bigs.size() == MdcFluidDrySkip.BIG_LOG_MAX);
        boolean fmt = !bigs.isEmpty();
        for (String s : bigs) {
            fmt &= BIG_LINE.matcher(s).matches();
        }
        check("onaudit1/high：BIG 行格式 active／bucket／cause／dirty／petrol／top（" + bigs + "）", fmt);
        check("onaudit1/high：沒有 MISMATCH／DISABLED、首次生效行帶 auditEvery=1",
                !log.contains("MISMATCH") && !log.contains("DISABLED") && log.contains(TAG + " active mode=on auditEvery=1 "));
        randomTwin("on", vanillaSys, LOW);
    }

    /** 隨機鏡像雙胞胎：回傳 B 世界（呼叫端接著驗入口與心跳）。 */
    static World randomTwin(String mode, Class<?> vanillaSys, Profile p) throws Exception {
        boolean on = mode.equals("on");
        MdcFluidDrySkip.resetForTest();
        loadPetrolIns = 0;
        final int n = p.n();
        final int frames = p.frames();
        World a = new World(vanillaSys, A_INDEX, n);
        World b = new World(FluidContainerUpdateSystem.class, B_INDEX, n);
        Random init = new Random(111);
        int metas = 0;
        int items = 0;
        for (int i = 0; i < n; i++) {
            float rc = init.nextInt(10) >= p.rcZeroOf10() ? 0.5F + init.nextFloat() : 0.0F;
            float cap = 2.0F + init.nextInt(20);
            int kind = init.nextInt(20);
            Fluid fl = kind == 0 && p == HIGH ? Fluid.Petrol : kind < 12 ? Fluid.Water : kind < 14 ? Fluid.TaintedWater : null;
            float amount = fl == null ? 0.0F : 0.1F + init.nextFloat() * cap;
            boolean settled = init.nextInt(10) != 0;
            boolean outside = init.nextInt(10) < 7;
            boolean canEmpty = init.nextInt(20) != 0;
            // 每 30 個有 1 個 isMeta() 為真的 IsoObject、1 個真 InventoryItem（isEntityValid 看裝備在手上）
            Class<? extends GameEntity> type = i % 30 == 0 ? Meta.class : i % 30 == 1 ? Item.class : Obj.class;
            metas += type == Meta.class ? 1 : 0;
            items += type == Item.class ? 1 : 0;
            for (World w : new World[]{a, b}) {
                GameEntity e = make(type, w.bucket, rc, cap, fl, amount, settled, true);
                setOutside(e, outside);
                fc(e).setCanPlayerEmpty(canEmpty);
                if (e instanceof Item item) {
                    w.holders[i] = alloc(IsoPlayer.class);
                    fEquipParent.set(item, w.holders[i]);
                    if ((i / 30) % 2 == 0) {
                        fPrimaryHand.set(w.holders[i], item);
                    }
                }
                w.objs[i] = e;
            }
        }
        boolean itemsOk = true;
        for (int i = 0; i < n; i++) {
            if (b.objs[i] instanceof Item item) {
                itemsOk &= item.isEntityValid() == ((i / 30) % 2 == 0);
            }
        }
        check(mode + "/" + p.name() + " fixture：" + metas + " 個 isMeta() 成員、" + items + " 個 InventoryItem 成員（裝備在手上才 isEntityValid）",
                metas > 0 && items > 0 && itemsOk && b.objs[0].isMeta());
        Random r = new Random(p.seed());
        String firstDiff = null;
        int diffFrames = 0;
        int rainFrames = 0;
        long ops = 0;
        for (int f = 0; f < frames; f++) {
            boolean raining = f % 500 >= 430;
            precip(raining ? 0.2F + (f % 7) * 0.1F : 0.0F);
            rainFrames += raining ? 1 : 0;
            int k = r.nextInt(p.maxOps());
            for (int q = 0; q < k; q++) {
                int op = r.nextInt(18);
                if (!p.toggles() && (op == 7 || op == 12)) {
                    op = 17;
                }
                int i = r.nextInt(n);
                int j = r.nextInt(n);
                float x = r.nextFloat() * 3.0F;
                Fluid fl = p.fluids()[r.nextInt(p.fluids().length)];
                boolean bit = r.nextBoolean();
                boolean rcZero = r.nextInt(32) < p.rcZeroOpOf32();
                apply(a, op, i, j, x, fl, bit, rcZero);
                apply(b, op, i, j, x, fl, bit, rcZero);
                ops++;
            }
            boolean doSync = r.nextInt(5) == 0;
            limiter(a.limiter, doSync);
            limiter(b.limiter, doSync);
            a.update.invoke(a.system);
            b.update.invoke(b.system);
            for (int i = 0; i < n; i++) {
                String sa = state(a.objs[i]);
                String sb = state(b.objs[i]);
                if (!sa.equals(sb)) {
                    diffFrames++;
                    if (firstDiff == null) {
                        firstDiff = "frame=" + f + " i=" + i + " A=" + sa + " B=" + sb;
                    }
                    break;
                }
            }
        }
        long dry = frames - rainFrames;
        long shortR = MdcFluidDrySkip.shortRounds;
        long activeAvg = avg(MdcFluidDrySkip.activeSum, shortR);
        long bucketAvg = avg(MdcFluidDrySkip.bucketSum, MdcFluidDrySkip.rounds);
        String tag = mode + "/" + p.name() + " 雙胞胎";
        System.out.println("  twin-" + p.name() + ": frames=" + frames + " rainFrames=" + rainFrames + " containers=" + n + " ops=" + ops
                + " rounds=" + MdcFluidDrySkip.rounds + " short=" + shortR + " activeSum=" + MdcFluidDrySkip.activeSum + " activeAvg=" + activeAvg
                + " activeMax=" + MdcFluidDrySkip.activeMax + " bucketAvg=" + bucketAvg + " rebuilds=" + MdcFluidDrySkip.rebuilds
                + " bigRounds=" + MdcFluidDrySkip.bigRounds + " audits=" + MdcFluidDrySkip.audits + " touches=" + MdcFluidDrySkip.touches
                + " compAdds=" + MdcFluidDrySkip.compAdds + " bucketAdds=" + MdcFluidDrySkip.bucketAdds + " loopAdds=" + MdcFluidDrySkip.loopAdds
                + " loadPetrolIns=" + loadPetrolIns);
        check(tag + "：" + frames + " 幀、" + n + " 個容器、" + ops + " 次鏡像操作，每幀每個容器的狀態、回呼與 sync 次數逐位相同"
                + (firstDiff == null ? "" : "（第一個差異 " + firstDiff + "，共 " + diffFrames + " 幀）"), diffFrames == 0);
        check(tag + "：每輪都經過 helper、稽核有跑且 mismatches=0、沒停用、背景事件 0（rounds=" + MdcFluidDrySkip.rounds + "）",
                MdcFluidDrySkip.rounds == frames && MdcFluidDrySkip.audits > 0 && MdcFluidDrySkip.mismatches == 0 && !MdcFluidDrySkip.disabled
                        && MdcFluidDrySkip.offThreadRounds == 0 && MdcFluidDrySkip.aborted == 0 && MdcFluidDrySkip.anomalies == 0);
        // 拿掉 load 掛點時，這些容器的 Petrol 不會進 S：on 少蒸發（逐幀差分紅）、observe／on 的稽核記 mismatch
        check(tag + "：存 j 讀進 i 時把 Petrol 讀進原本不在 S 的容器 " + loadPetrolIns + " 次（load 掛點真的被走到；low 只印不驗）",
                p != HIGH || loadPetrolIns > 0);
        if (p == HIGH) {
            check(tag + "：乾燥幀過半走短路徑（short " + shortR + "/" + dry + "），平均 active " + activeAvg + " 小於 bucket " + bucketAvg + " 的一半",
                    shortR * 2 > dry && activeAvg * 2 < bucketAvg);
        } else {
            check(tag + "：低常駐 → bigRounds≈0（" + MdcFluidDrySkip.bigRounds + "）、short " + shortR + "/" + dry + "、平均 active " + activeAvg
                            + " 低於 bucket " + bucketAvg + " 的 10%",
                    MdcFluidDrySkip.bigRounds <= 2 && shortR * 10 > dry * 9 && activeAvg * 10 < bucketAvg);
        }
        return b;
    }

    /** 鏡像操作：兩個世界吃同一組參數。 */
    static void apply(World w, int op, int i, int j, float x, Fluid fl, boolean bit, boolean rcZero) throws Exception {
        GameEntity o = w.objs[i];
        FluidContainer fc = o.getFluidContainer();
        switch (op) {
            case 0 -> {
                if (fc != null) {
                    fc.addFluid(fl, x);
                }
            }
            case 1 -> {
                if (fc != null) {
                    fc.removeFluid(x);
                }
            }
            case 2 -> {
                if (fc != null) {
                    fc.adjustAmount(x);
                }
            }
            case 3 -> {
                if (fc != null) {
                    fc.setCapacity(1.0F + x * 5.0F);
                }
            }
            case 4 -> {
                if (fc != null) {
                    fc.Empty();
                }
            }
            case 5 -> {
                FluidContainer dst = w.objs[j].getFluidContainer();
                if (fc != null && dst != null && i != j) {
                    FluidContainer.Transfer(fc, dst, x, bit);
                }
            }
            case 6 -> {
                if (fc != null) {
                    fc.setRainCatcher(rcZero ? 0.0F : x);
                }
            }
            case 7 -> {
                if (fc != null) {
                    fc.setCanPlayerEmpty(bit || fl != Fluid.Water);
                }
            }
            case 8 -> {
                // 存 j 讀進 i：原版 load 結尾 recalculateCaches(true)，讀完是乾淨快取；含 Petrol 時只能靠 load 掛點進 S
                FluidContainer from = w.objs[j].getFluidContainer();
                if (fc != null && from != null) {
                    boolean wasIn = w.patched && MdcFluidDrySkip.S.containsKey(o);
                    ByteBuffer bb = ByteBuffer.allocate(4096);
                    from.save(bb);
                    bb.flip();
                    fc.load(bb, zombie.iso.IsoWorld.getWorldVersion());
                    if (w.patched && !wasIn && MdcFluidDrySkip.recording && hasPetrol(fc)) {
                        loadPetrolIns++;
                    }
                }
            }
            case 9 -> {
                if (fc != null) {
                    w.parked[i] = fc;
                    o.removeComponent(fc);
                    w.bucket.updateMembership(o);
                }
            }
            case 10 -> {
                if (fc == null && w.parked[i] != null) {
                    o.addComponent(w.parked[i]);
                    w.parked[i] = null;
                    w.bucket.updateMembership(o);
                }
            }
            case 11 -> {
                // 替換容器但 bucket 事件被合併（Engine.processing 期間）：成員資格不變，listener 收不到
                if (fc != null) {
                    FluidContainer nfc = fcCtor.newInstance();
                    nfc.setCapacity(2.0F + x * 4.0F);
                    nfc.setRainCatcher(fc.getRainCatcher());
                    nfc.addFluid(fl, x);
                    o.removeComponent(fc);
                    o.addComponent(nfc);
                }
            }
            case 12 -> o.addedToEngine = !o.addedToEngine;
            case 13 -> setOutside(o, !o.isOutside());
            case 14 -> {
                if (fc != null) {
                    fc.adjustSpecificFluidAmount(fl, x);
                }
            }
            case 15 -> {
                if (w.parked[i] != null) {
                    w.parked[i].addFluid(fl, x);
                }
            }
            case 16 -> {
                // InventoryItem：裝備／卸下（原版 isEntityValid 看 equipParent 的主手）
                if (o instanceof Item item) {
                    fPrimaryHand.set(w.holders[i], fPrimaryHand.get(w.holders[i]) == item ? null : item);
                }
            }
            default -> {
                if (fc != null && bit) {
                    fc.getAmount();
                }
            }
        }
    }

    // ------------------------------------------------------------------ 同幀連鎖雙胞胎

    static final int CHAIN_N = 100;
    static final int[] CHAIN_SOURCES = {12, 37, 62, 87};

    static final class Chain {
        final World w;
        final int[] targets;
        int frame;
        long before, after;

        Chain(World w, int[] targets) {
            this.w = w;
            this.targets = targets;
        }

        /** 源頭 slot 的 sync 回呼：把一點汽油倒進本幀指定、還沒有汽油的目標（目標在 bucket 裡排在源頭前或後都有）。 */
        void pour(int slot) {
            GameEntity src = w.objs[CHAIN_SOURCES[slot]];
            GameEntity tg = w.objs[targets[((4 * frame + slot) * 7) % targets.length]];
            try {
                if (hasPetrol(fc(tg))) {
                    return;
                }
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            if (w.patched) {
                ImmutableArray<GameEntity> all = w.bucket.getEntities();
                if (all.indexOf(tg, true) < all.indexOf(src, true)) {
                    before++;
                } else {
                    after++;
                }
            }
            fc(tg).addFluid(Fluid.Petrol, 0.05F);
        }
    }

    static void chainTwin(String mode, Class<?> vanillaSys) throws Exception {
        MdcFluidDrySkip.resetForTest();
        World a = new World(vanillaSys, A_INDEX, CHAIN_N);
        World b = new World(FluidContainerUpdateSystem.class, B_INDEX, CHAIN_N);
        int[] targets = new int[CHAIN_N - CHAIN_SOURCES.length];
        Set<Integer> srcSet = new HashSet<>();
        for (int s : CHAIN_SOURCES) {
            srcSet.add(s);
        }
        for (int i = 0, t = 0; i < CHAIN_N; i++) {
            if (!srcSet.contains(i)) {
                targets[t++] = i;
            }
        }
        Chain ca = new Chain(a, targets);
        Chain cb = new Chain(b, targets);
        for (Chain c : new Chain[]{ca, cb}) {
            for (int i = 0; i < CHAIN_N; i++) {
                boolean src = srcSet.contains(i);
                Obj o = make(c.w.bucket, 1.0F, 10.0F, src ? Fluid.Petrol : Fluid.Water, src ? 5.0F : 1.0F, true);
                fc(o).setCanPlayerEmpty(true);
                c.w.objs[i] = o;
            }
            for (int s = 0; s < CHAIN_SOURCES.length; s++) {
                int slot = s;
                ((Obj) c.w.objs[CHAIN_SOURCES[s]]).onSync = () -> c.pour(slot);
            }
        }
        final int frames = 1500;
        String firstDiff = null;
        int diffFrames = 0;
        precip(0.0F);
        for (int f = 0; f < frames; f++) {
            ca.frame = cb.frame = f;
            // 每幀清掉 8 個目標（Empty 不經掛點：快取乾淨、沒有流體，下一輪選擇時 prune 掉）
            for (int k = 0; k < 8; k++) {
                int t = targets[(f * 13 + k * 12 + 5) % targets.length];
                fc(a.objs[t]).Empty();
                fc(b.objs[t]).Empty();
            }
            limiter(a.limiter, true);
            limiter(b.limiter, true);
            a.update.invoke(a.system);
            b.update.invoke(b.system);
            for (int i = 0; i < CHAIN_N; i++) {
                String sa = state(a.objs[i]);
                String sb = state(b.objs[i]);
                if (!sa.equals(sb)) {
                    diffFrames++;
                    if (firstDiff == null) {
                        firstDiff = "frame=" + f + " i=" + i + " A=" + sa + " B=" + sb;
                    }
                    break;
                }
            }
        }
        System.out.println("  chain: frames=" + frames + " pours(before=" + cb.before + " after=" + cb.after + ") short=" + MdcFluidDrySkip.shortRounds
                + " bigRounds=" + MdcFluidDrySkip.bigRounds + " activeAvg=" + avg(MdcFluidDrySkip.activeSum, MdcFluidDrySkip.shortRounds)
                + " loopAdds=" + MdcFluidDrySkip.loopAdds + " cuts=" + MdcFluidDrySkip.cuts + " relocs=" + MdcFluidDrySkip.relocs
                + " audits=" + MdcFluidDrySkip.audits);
        boolean on = mode.equals("on");
        String tag = mode + "/chain 雙胞胎";
        check(tag + "：sync 回呼把汽油倒進排在源頭前（" + cb.before + "）／後（" + cb.after + "）的容器，" + frames + " 幀逐位相同"
                + (firstDiff == null ? "" : "（第一個差異 " + firstDiff + "，共 " + diffFrames + " 幀）"),
                diffFrames == 0 && cb.before > 0 && cb.after > 0 && ca.before == 0);
        check(tag + "：迴圈中新進 S 計 loopAdds=" + MdcFluidDrySkip.loopAdds + "（" + mode + " 也計）、切後綴 cuts=" + MdcFluidDrySkip.cuts
                        + "（" + (on ? "on 要 > 0" : "observe 要 0") + "）、大多走短路徑、mismatches=0、沒停用",
                MdcFluidDrySkip.loopAdds > 0 && (on ? MdcFluidDrySkip.cuts > 0 : MdcFluidDrySkip.cuts == 0) && MdcFluidDrySkip.shortRounds * 2 > frames
                        && MdcFluidDrySkip.mismatches == 0 && !MdcFluidDrySkip.disabled && MdcFluidDrySkip.audits > 0);
        chainCases(mode, vanillaSys);
    }

    /** 兩個世界各 n 個可倒空的容器（fl[i] 為 null 時是空容器），快取都已重算。 */
    static World[] pairWorlds(Class<?> vanillaSys, Fluid[] fl, float[] amt) throws Exception {
        MdcFluidDrySkip.resetForTest();
        int n = fl.length;
        World a = new World(vanillaSys, A_INDEX, n);
        World b = new World(FluidContainerUpdateSystem.class, B_INDEX, n);
        for (World w : new World[]{a, b}) {
            for (int i = 0; i < n; i++) {
                Obj o = make(w.bucket, 1.0F, 10.0F, fl[i], amt[i], true);
                fc(o).setCanPlayerEmpty(true);
                w.objs[i] = o;
            }
        }
        return new World[]{a, b};
    }

    /** 兩個世界逐幀跑（每幀 sync、乾燥；perFrame 在迴圈前對兩邊做同樣的事），B 每幀的 cuts 記進 cutsPerFrame；回傳第一個差異（null＝逐位相同）。 */
    static String lockstep(World a, World b, int frames, java.util.function.ObjIntConsumer<World> perFrame, long[] cutsPerFrame) throws Exception {
        precip(0.0F);
        for (int f = 0; f < frames; f++) {
            for (World w : new World[]{a, b}) {
                if (perFrame != null) {
                    perFrame.accept(w, f);
                }
                limiter(w.limiter, true);
                long c0 = MdcFluidDrySkip.cuts;
                w.update.invoke(w.system);
                if (w.patched) {
                    cutsPerFrame[f] = MdcFluidDrySkip.cuts - c0;
                }
            }
            for (int i = 0; i < a.objs.length; i++) {
                String sa = state(a.objs[i]);
                String sb = state(b.objs[i]);
                if (!sa.equals(sb)) {
                    return "frame=" + f + " i=" + i + " A=" + sa + " B=" + sb;
                }
            }
        }
        return null;
    }

    static void pourPetrol(GameEntity tg) {
        try {
            if (!hasPetrol(fc(tg))) {
                fc(tg).addFluid(Fluid.Petrol, 0.05F);
            }
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static long sum(long[] xs) {
        long s = 0;
        for (long x : xs) {
            s += x;
        }
        return s;
    }

    static long max(long[] xs) {
        long m = 0;
        for (long x : xs) {
            m = Math.max(m, x);
        }
        return m;
    }

    /** 連鎖定點雙胞胎：處理順序的反例（共用目標、S 內互相影響、一次改到很多冷容器）。 */
    static void chainCases(String mode, Class<?> vanillaSys) throws Exception {
        boolean on = mode.equals("on");
        String tag = mode + "/chain 定點";
        // (1) A、C 含汽油，B 是空容器排在兩者之間：A 的 sync 把汽油倒進 B，C 的 sync 清空 B。原版 A→B→C，B 每幀都會蒸發並 sync 一次
        World[] w1 = pairWorlds(vanillaSys, new Fluid[]{Fluid.Petrol, null, Fluid.Petrol, Fluid.Water, Fluid.Water, Fluid.Water},
                new float[]{5.0F, 0.0F, 5.0F, 1.0F, 1.0F, 1.0F});
        for (World w : w1) {
            GameEntity bb = w.objs[1];
            ((Obj) w.objs[0]).onSync = () -> pourPetrol(bb);
            ((Obj) w.objs[2]).onSync = () -> fc(bb).Empty();
        }
        long[] cuts1 = new long[30];
        String d1 = lockstep(w1[0], w1[1], 30, null, cuts1);
        int syncA = ((Obj) w1[0].objs[1]).syncs;
        int syncB = ((Obj) w1[1].objs[1]).syncs;
        check(tag + "（1）A→B←C 共用目標：B 的 sync 原版 " + syncA + "／手術後 " + syncB + " 次、30 幀逐位相同" + (d1 == null ? "" : "（" + d1 + "）")
                        + "；切後綴 " + sum(cuts1) + " 次（" + (on ? "on 每幀 1 次" : "observe 0") + "）",
                d1 == null && syncA == 30 && syncB == 30 && (on ? max(cuts1) == 1 && sum(cuts1) == 30 : sum(cuts1) == 0));

        // (2) 都在 S 的兩件互相影響：X 的 sync 往 Y 加水（Y 快取變髒）。四對 X 在 Y 前、四對 Y 在 X 前；後面 24 件冷容器讓 S 不過半
        Fluid[] fl2 = new Fluid[40];
        float[] amt2 = new float[40];
        Arrays.fill(fl2, Fluid.Water);
        Arrays.fill(amt2, 1.0F);
        Arrays.fill(fl2, 0, 16, Fluid.Petrol);
        Arrays.fill(amt2, 0, 16, 5.0F);
        World[] w2 = pairWorlds(vanillaSys, fl2, amt2);
        for (World w : w2) {
            for (int k = 0; k < 8; k++) {
                int x = k < 4 ? 2 * k : 2 * k + 1;
                int y = k < 4 ? 2 * k + 1 : 2 * k;
                GameEntity ye = w.objs[y];
                ((Obj) w.objs[x]).onSync = () -> fc(ye).addFluid(Fluid.Water, 0.01F);
            }
        }
        long la0 = MdcFluidDrySkip.loopAdds;
        long[] cuts2 = new long[40];
        String d2 = lockstep(w2[0], w2[1], 40, null, cuts2);
        check(tag + "（2）兩件都在 S、互相影響（前後兩種順序各 4 對）：40 幀逐位相同" + (d2 == null ? "" : "（" + d2 + "）") + "，沒有新進 S、不切後綴",
                d2 == null && MdcFluidDrySkip.loopAdds == la0 && sum(cuts2) == 0 && MdcFluidDrySkip.shortRounds > 0);

        // (3)(4) 一個源頭一次把汽油倒進 30 個冷容器：(3) 全排在它後面、(4) 全排在它前面；偶數幀先倒空目標，奇數幀目標已在 S
        for (boolean after : new boolean[]{true, false}) {
            int n = 80;
            int src = after ? 0 : n - 1;
            Fluid[] fl = new Fluid[n];
            float[] amt = new float[n];
            Arrays.fill(fl, Fluid.Water);
            Arrays.fill(amt, 1.0F);
            fl[src] = Fluid.Petrol;
            amt[src] = 5.0F;
            World[] w3 = pairWorlds(vanillaSys, fl, amt);
            int first = after ? 1 : 0;
            for (World w : w3) {
                GameEntity[] tg = Arrays.copyOfRange(w.objs, first, first + 30);
                ((Obj) w.objs[src]).onSync = () -> {
                    for (GameEntity t : tg) {
                        pourPetrol(t);
                    }
                };
            }
            long[] cuts3 = new long[40];
            String d3 = lockstep(w3[0], w3[1], 40, (w, f) -> {
                if (f % 2 == 0) {
                    for (int i = first; i < first + 30; i++) {
                        fc(w.objs[i]).Empty();
                    }
                }
            }, cuts3);
            String which = after ? "（3）30 個冷容器全排在源頭後" : "（4）30 個冷容器全排在源頭前（查位置超過 " + MdcFluidDrySkip.LOOP_LOOKUP_CAP + " 次就直接切）";
            check(tag + which + "：40 幀逐位相同" + (d3 == null ? "" : "（" + d3 + "）") + "；切後綴 " + sum(cuts3) + " 次、單幀最多 " + max(cuts3)
                            + " 次（" + (on ? "on 倒空的 20 幀各 1 次" : "observe 0") + "）",
                    d3 == null && (on ? sum(cuts3) == 20 && max(cuts3) == 1 : sum(cuts3) == 0) && MdcFluidDrySkip.bigRounds == 0);
        }

        // (5) 跨模式的重找件數：200 件、汽油源排最後，第 0 幀一次把汽油倒進前面 65 個冷容器（位置都還不知道）。
        //     on 迴圈中查到的位置不寫回 S，下一輪與 observe 一樣要重找 65 件 → 超過上限照過半處理；兩模式的 short／bigRounds 必須相同
        int n5 = 200;
        Fluid[] fl5 = new Fluid[n5];
        float[] amt5 = new float[n5];
        Arrays.fill(fl5, Fluid.Water);
        Arrays.fill(amt5, 1.0F);
        fl5[n5 - 1] = Fluid.Petrol;
        amt5[n5 - 1] = 5.0F;
        World[] w5 = pairWorlds(vanillaSys, fl5, amt5);
        int cold = MdcFluidDrySkip.RELOC_CAP + 1;
        for (World w : w5) {
            GameEntity[] tg = Arrays.copyOfRange(w.objs, 0, cold);
            boolean[] once = {true};
            ((Obj) w.objs[n5 - 1]).onSync = () -> {
                if (once[0]) {
                    once[0] = false;
                    for (GameEntity t : tg) {
                        pourPetrol(t);
                    }
                }
            };
        }
        long[] cuts5 = new long[3];
        String d5 = lockstep(w5[0], w5[1], 3, null, cuts5);
        check(tag + "（5）一幀內 " + cold + " 個冷容器新進 S（排在源頭前）：3 幀逐位相同" + (d5 == null ? "" : "（" + d5 + "）") + "；下一輪兩模式都重找 "
                        + cold + " 件 → 照過半處理（short=" + MdcFluidDrySkip.shortRounds + " bigRounds=" + MdcFluidDrySkip.bigRounds + " loopAdds="
                        + MdcFluidDrySkip.loopAdds + " cuts=" + sum(cuts5) + "，" + (on ? "on 查 " + MdcFluidDrySkip.LOOP_LOOKUP_CAP + " 次後切 1 次" : "observe 0") + "）",
                d5 == null && MdcFluidDrySkip.shortRounds == 1 && MdcFluidDrySkip.bigRounds == 1 && MdcFluidDrySkip.loopAdds == cold
                        && sum(cuts5) == (on ? 1 : 0));
    }

    // ------------------------------------------------------------------ 真 Engine 雙胞胎

    static final class EWorld {
        final boolean patched;
        final Engine engine;
        final EntityBucket bucket;
        final UpdateLimit limiter;
        final List<Obj> objs = new ArrayList<>();
        /** 本幀觸發者：它重算時（迴圈中）的回呼換別人的容器或加新 entity。 */
        boolean inLoop;
        Obj trigger;
        int actions;
        long replBefore, replAfter, added;

        EWorld(Class<?> sysClass, boolean shiftIndex) throws Exception {
            patched = sysClass == FluidContainerUpdateSystem.class;
            engine = new Engine();
            if (shiftIndex) {
                // 兩個 Engine 的 FluidContainer bucket 預設同編號；A 先建一個別的 family bucket，讓 A 的成員不被 helper 當成 B 的成員
                ComponentType other = ComponentType.FluidContainer == ComponentType.values()[0] ? ComponentType.values()[1] : ComponentType.values()[0];
                engine.getBucket(Family.all(other).get());
            }
            EngineSystem sys = (EngineSystem) sysClass.getConstructor(int.class).newInstance(0);
            engine.addSystem(sys);
            bucket = engine.getBucket(Family.all(ComponentType.FluidContainer).get());
            Field l = sysClass.getDeclaredField("objectSyncLimiter");
            l.setAccessible(true);
            limiter = (UpdateLimit) l.get(sys);
        }

        /** 本幀觸發者重算時的回呼：輪流（a）把一個本幀開始時乾淨、沒汽油的成員換成新容器，（b）engine.addEntity 新 entity。 */
        void onUpdate(Obj me) {
            if (!inLoop || me != trigger) {
                return;
            }
            trigger = null;
            int k = actions++;
            try {
                if (k % 2 == 0) {
                    for (int probe = 0; probe < objs.size(); probe++) {
                        Obj x = objs.get((k * 7 + 3 + probe) % objs.size());
                        FluidContainer old = x.getFluidContainer();
                        if (x == me || old == null) {
                            continue;
                        }
                        if (patched) {
                            ImmutableArray<GameEntity> all = bucket.getEntities();
                            if (all.indexOf(x, true) < all.indexOf(me, true)) {
                                replBefore++;
                            } else {
                                replAfter++;
                            }
                        }
                        FluidContainer nfc = fcCtor.newInstance();
                        nfc.setCapacity(10.0F);
                        nfc.setRainCatcher(1.0F);
                        nfc.setCanPlayerEmpty(true);
                        nfc.addFluid(k % 4 == 0 ? Fluid.Petrol : Fluid.Water, 1.0F);
                        ((GameEntity) x).removeComponent(old);
                        ((GameEntity) x).addComponent(nfc);
                        break;
                    }
                } else {
                    Obj o = make(Obj.class, null, 1.0F, 10.0F, Fluid.Water, 1.0F, true, false);
                    fc(o).setCanPlayerEmpty(true);
                    o.onUpdate = () -> onUpdate(o);
                    objs.add(o);
                    engine.addEntity(o);
                    added++;
                }
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }

    static void engineTwin(String mode, Class<?> vanillaSys) throws Exception {
        MdcFluidDrySkip.resetForTest();
        EWorld a;
        EWorld b;
        try {
            a = new EWorld(vanillaSys, true);
            b = new EWorld(FluidContainerUpdateSystem.class, false);
        } catch (Throwable t) {
            check(mode + "/engine：建立真 Engine＋addSystem（" + t + "）", false);
            return;
        }
        check(mode + "/engine fixture：兩個真 Engine，FluidContainer bucket 編號不同（A=" + a.bucket.getIndex() + " B=" + b.bucket.getIndex() + "）",
                a.bucket.getIndex() != b.bucket.getIndex());
        final int n = 80;
        for (EWorld w : new EWorld[]{a, b}) {
            for (int i = 0; i < n; i++) {
                Obj o = make(Obj.class, null, 1.0F, 10.0F, i % 10 == 0 ? Fluid.Petrol : Fluid.Water, 1.0F, true, false);
                fc(o).setCanPlayerEmpty(true);
                o.onUpdate = () -> w.onUpdate(o);
                w.objs.add(o);
                w.engine.addEntity(o);
            }
        }
        check(mode + "/engine fixture：engine.addEntity 後成員都進 FluidContainer bucket（" + b.bucket.getEntities().size() + "）",
                a.bucket.getEntities().size() == n && b.bucket.getEntities().size() == n);
        final int frames = 1200;
        String firstDiff = null;
        int diffFrames = 0;
        Throwable err = null;
        precip(0.0F);
        try {
            for (int f = 0; f < frames; f++) {
                for (EWorld w : new EWorld[]{a, b}) {
                    int size = w.objs.size();
                    Obj trig = w.objs.get((f * 5) % size);
                    fc(trig).addFluid(Fluid.Water, 0.01F);
                    w.trigger = trig;
                    for (int k = 0; k < 2; k++) {
                        Obj e = w.objs.get((f * 11 + k * 17 + 1) % size);
                        fc(e).Empty();
                        fc(e).addFluid(Fluid.Water, 0.5F);
                    }
                    limiter(w.limiter, f % 3 == 0);
                    w.inLoop = true;
                    w.engine.updateSimulation();
                    w.inLoop = false;
                }
                if (a.objs.size() != b.objs.size()) {
                    diffFrames++;
                    firstDiff = firstDiff == null ? "frame=" + f + " size A=" + a.objs.size() + " B=" + b.objs.size() : firstDiff;
                    break;
                }
                for (int i = 0; i < a.objs.size(); i++) {
                    String sa = state(a.objs.get(i));
                    String sb = state(b.objs.get(i));
                    if (!sa.equals(sb)) {
                        diffFrames++;
                        if (firstDiff == null) {
                            firstDiff = "frame=" + f + " i=" + i + " A=" + sa + " B=" + sb;
                        }
                        break;
                    }
                }
            }
        } catch (Throwable t) {
            err = t;
            t.printStackTrace(System.out);
        }
        System.out.println("  engine: frames=" + frames + " entities=" + b.objs.size() + " actions=" + b.actions + " repl(before=" + b.replBefore
                + " after=" + b.replAfter + ") added=" + b.added + " short=" + MdcFluidDrySkip.shortRounds + " bigRounds=" + MdcFluidDrySkip.bigRounds
                + " compAdds=" + MdcFluidDrySkip.compAdds + " bucketAdds=" + MdcFluidDrySkip.bucketAdds + " loopAdds=" + MdcFluidDrySkip.loopAdds
                + " cuts=" + MdcFluidDrySkip.cuts + " relocs=" + MdcFluidDrySkip.relocs + " audits=" + MdcFluidDrySkip.audits);
        String tag = mode + "/engine 雙胞胎";
        check(tag + "：真 Engine.updateSimulation 跑 " + frames + " 幀" + (err == null ? "" : "（" + err + "）") + "，回呼內換容器（排在觸發者前 "
                        + b.replBefore + "／後 " + b.replAfter + "，不論本幀是否已在 S）、加新 entity " + b.added + " 個，逐幀逐位相同"
                        + (firstDiff == null ? "" : "（第一個差異 " + firstDiff + "，共 " + diffFrames + " 幀）"),
                err == null && diffFrames == 0 && b.replBefore > 0 && b.replAfter > 0 && b.added > 0 && a.actions == b.actions);
        check(tag + "：addComponent 掛點（compAdds=" + MdcFluidDrySkip.compAdds + "）與原版延遲 bucket 事件（bucketAdds=" + MdcFluidDrySkip.bucketAdds
                        + "）都有走到、mismatches=0、沒停用",
                MdcFluidDrySkip.compAdds > 0 && MdcFluidDrySkip.bucketAdds > 0 && MdcFluidDrySkip.mismatches == 0 && !MdcFluidDrySkip.disabled
                        && MdcFluidDrySkip.audits > 0 && MdcFluidDrySkip.shortRounds * 2 > frames);
    }

    // ------------------------------------------------------------------ on 定點

    static void onPoint() throws Exception {
        check("onpoint 配 on、auditEvery=4（" + MdcFluidDrySkip.modeName() + "／" + MdcFluidDrySkip.AUDIT_EVERY + "）",
                MdcFluidDrySkip.MODE == MdcFluidDrySkip.ON && MdcFluidDrySkip.AUDIT_EVERY == 4);
        List<String> lines = new ArrayList<>();
        recordLog(lines);
        EntityBucket bucket = bucket(B_INDEX);
        List<Obj> objs = fresh(bucket, 10);
        ImmutableArray<GameEntity> all = bucket.getEntities();
        ImmutableArray<GameEntity> r = round(bucket);
        check("P1 第一輪掛 listener、重建，全乾淨 → 回 OUT_VIEW 且 0 件", r == MdcFluidDrySkip.OUT_VIEW && r.size() == 0
                && MdcFluidDrySkip.rebuilds == 1 && MdcFluidDrySkip.recording && listeners(bucket) == 1);
        fc(objs.get(0)).addFluid(Fluid.Water, 0.1F);
        r = round(bucket);
        check("P2 addFluid 的掛點把成員記進 S → 下一輪 1 件", r == MdcFluidDrySkip.OUT_VIEW && r.size() == 1 && r.contains(objs.get(0), true));
        fc(objs.get(0)).getAmount();
        r = round(bucket);
        check("P2 重算乾淨後 prune 掉 → 0 件", r == MdcFluidDrySkip.OUT_VIEW && r.size() == 0);
        fc(objs.get(1)).addFluid(Fluid.Petrol, 0.5F);
        fc(objs.get(1)).getAmount();
        r = round(bucket);
        check("P3 含 Petrol 的乾淨容器留在 S", r.size() == 1 && r.contains(objs.get(1), true));
        // 先把第 4 個一般乾燥輪（稽核輪，scan 會自己寫回每件的位置）跑掉：P4 要驗的是一般輪沿用 listener 補的提示
        round(bucket);
        Obj joiner = make(null, 1.0F, 5.0F, Fluid.Water, 1.0F, false);
        int[] jpos = MdcFluidDrySkip.S.get(joiner);
        int posBefore = jpos == null ? -2 : jpos[0];
        bucket.updateMembership(joiner);
        int posAfter = jpos == null ? -2 : jpos[0];
        int lastSlot = bucket.getEntities().size() - 1;
        long relocsBefore = MdcFluidDrySkip.relocs;
        long auditsBefore = MdcFluidDrySkip.audits;
        r = round(bucket);
        check("P4 新成員經原版 listener 進 S（bucketAdds=" + MdcFluidDrySkip.bucketAdds + "）",
                r.contains(joiner, true) && MdcFluidDrySkip.bucketAdds == 1);
        check("P4 先經 addComponent 登記（位置 " + posBefore + "）的成員，listener 補上位置提示（" + posAfter + "，末格 " + lastSlot
                        + "）→ 下一個非稽核輪不重找（relocs " + relocsBefore + "→" + MdcFluidDrySkip.relocs + "，audits " + auditsBefore + "→" + MdcFluidDrySkip.audits + "）",
                posBefore == -1 && posAfter == lastSlot && MdcFluidDrySkip.relocs == relocsBefore && MdcFluidDrySkip.audits == auditsBefore && auditsBefore == 1);
        fc(joiner).getAmount();
        FluidContainer nfc = fcCtor.newInstance();
        nfc.setRainCatcher(1.0F);
        nfc.addFluid(Fluid.Water, 0.5F);
        Obj o2 = objs.get(2);
        ((GameEntity) o2).removeComponent(o2.getFluidContainer());
        ((GameEntity) o2).addComponent(nfc);
        r = round(bucket);
        // compAdds 含 P4 建 joiner 時的 addComponent（recording 中每次掛 FluidContainer 都記），所以是 2
        check("P5 成員替換容器、bucket 事件被合併（不呼叫 updateMembership）→ addComponent 掛點補進 S（in=" + r.contains(o2, true)
                        + " compAdds=" + MdcFluidDrySkip.compAdds + " bucketAdds=" + MdcFluidDrySkip.bucketAdds + "）",
                r.contains(o2, true) && MdcFluidDrySkip.compAdds == 2 && MdcFluidDrySkip.bucketAdds == 1);
        fc(o2).getAmount();
        Obj o1 = objs.get(1);
        ((GameEntity) o1).removeComponent(o1.getFluidContainer());
        bucket.updateMembership(o1);
        r = round(bucket);
        check("P6 移出 bucket 的 entity 被 prune（含 Petrol 也一樣）", !r.contains(o1, true) && !MdcFluidDrySkip.S.containsKey(o1) && r.size() == 0);

        for (int i = 3; i < 10; i++) {
            fc(objs.get(i)).adjustAmount(0.5F);
        }
        long big0 = MdcFluidDrySkip.bigRounds;
        long sel0 = MdcFluidDrySkip.selects;
        r = round(bucket);
        check("P7 過半弄髒 → 整輪回原陣列、bigRounds+1、停止記錄；選擇耗時照算（selects+1）",
                r == all && MdcFluidDrySkip.bigRounds == big0 + 1 && !MdcFluidDrySkip.recording && MdcFluidDrySkip.selects == sel0 + 1);
        for (Obj o : objs) {
            if (o.getFluidContainer() != null) {
                fc(o).getAmount();
            }
        }
        long reb0 = MdcFluidDrySkip.rebuilds;
        long scans0 = MdcFluidDrySkip.scans;
        boolean backoffAll = true;
        for (int i = 0; i < MdcFluidDrySkip.BACKOFF_ROUNDS; i++) {
            backoffAll &= round(bucket) == all;
        }
        boolean noScan = MdcFluidDrySkip.rebuilds == reb0 && MdcFluidDrySkip.scans == scans0;
        r = round(bucket);
        check("P7 過半後退避 " + MdcFluidDrySkip.BACKOFF_ROUNDS + " 輪（回原陣列、不掃描），第 " + (MdcFluidDrySkip.BACKOFF_ROUNDS + 1) + " 輪才重建 → 回 OUT_VIEW",
                backoffAll && noScan && r == MdcFluidDrySkip.OUT_VIEW && MdcFluidDrySkip.rebuilds == reb0 + 1);

        precip(0.5F);
        r = round(bucket);
        fc(objs.get(4)).addFluid(Fluid.Water, 0.2F);
        boolean rainAll = r == all && !MdcFluidDrySkip.recording && MdcFluidDrySkip.S.isEmpty();
        r = round(bucket);
        rainAll &= r == all && MdcFluidDrySkip.S.isEmpty();
        precip(0.0F);
        ImmutableArray<GameEntity> settleRound = round(bucket);
        r = round(bucket);
        check("P8 雨幀整輪回原陣列、不記錄；轉乾先 settle 一輪回原陣列，再重建抓到雨中弄髒的容器",
                rainAll && settleRound == all && r == MdcFluidDrySkip.OUT_VIEW && r.contains(objs.get(4), true));
        fc(objs.get(4)).getAmount();
        round(bucket);

        Obj bg = objs.get(5);
        Thread t = new Thread(() -> fc(bg).adjustAmount(0.25F));
        t.start();
        t.join();
        boolean flagged = MdcFluidDrySkip.offThread;
        ImmutableArray<GameEntity> r1 = round(bucket);
        ImmutableArray<GameEntity> r2 = round(bucket);
        ImmutableArray<GameEntity> r3 = round(bucket);
        check("P9 背景執行緒改成員（在選擇之前）→ 旗標、當輪回原陣列、settle 一輪、再重建（含該容器）",
                flagged && r1 == all && r2 == all && r3 == MdcFluidDrySkip.OUT_VIEW && r3.contains(bg, true) && MdcFluidDrySkip.offThreadRounds == 1);
        fc(bg).getAmount();
        round(bucket);

        // P9b 背景寫入落在主執行緒選完之後、迴圈結束之前（屏障）：當輪已交 OUT_VIEW，下一輪才退回原陣列
        Obj bg2 = objs.get(8);
        CountDownLatch picked = new CountDownLatch(1);
        Thread t2 = new Thread(() -> {
            try {
                picked.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            fc(bg2).adjustAmount(0.25F);
        });
        t2.start();
        ImmutableArray<GameEntity> r0 = MdcFluidDrySkip.entities(bucket);
        boolean pickedClean = r0 == MdcFluidDrySkip.OUT_VIEW && !r0.contains(bg2, true);
        picked.countDown();
        t2.join();
        boolean flagged2 = MdcFluidDrySkip.offThread;
        MdcFluidDrySkip.afterLoop(null);
        long off0 = MdcFluidDrySkip.offThreadRounds;
        r1 = round(bucket);
        r2 = round(bucket);
        r3 = round(bucket);
        check("P9b 背景寫入落在選擇之後（屏障）→ 當輪照交 OUT_VIEW、旗標；下一輪回原陣列、settle、再重建（含該容器）",
                pickedClean && flagged2 && r1 == all && r2 == all && r3 == MdcFluidDrySkip.OUT_VIEW && r3.contains(bg2, true)
                        && MdcFluidDrySkip.offThreadRounds == off0 + 1);
        fc(bg2).getAmount();
        round(bucket);

        MdcFluidDrySkip.entities(bucket);
        long ab0 = MdcFluidDrySkip.aborted;
        MdcFluidDrySkip.entities(bucket);
        MdcFluidDrySkip.afterLoop(null);
        check("P10 上一輪沒走到 afterLoop（原版迴圈拋例外）→ aborted 計 1", MdcFluidDrySkip.aborted == ab0 + 1);
        check("P1–P10 稽核都沒有 mismatch（audits=" + MdcFluidDrySkip.audits + "）", MdcFluidDrySkip.audits > 0 && MdcFluidDrySkip.mismatches == 0
                && !MdcFluidDrySkip.disabled);

        // P11 繞過掛點弄髒 → 稽核抓到、停用（先停用再記）、之後回原陣列
        Obj victim = objs.get(6);
        fDirty.setBoolean(fc(victim), true);
        boolean sawAll = false;
        for (int i = 0; i < MdcFluidDrySkip.AUDIT_EVERY && !MdcFluidDrySkip.disabled; i++) {
            sawAll = round(bucket) == all;
        }
        check("P11 反射設髒（繞過掛點）→ 稽核 mismatches=" + MdcFluidDrySkip.mismatches + "、停用、當輪回原陣列",
                MdcFluidDrySkip.disabled && MdcFluidDrySkip.mismatches == 1 && sawAll && "audit".equals(MdcFluidDrySkip.disabledReason));
        check("P11 記錄：MISMATCH 與 DISABLED reason=audit 兩行寫出時都已停用（" + lines + "）",
                lines.stream().anyMatch(s -> s.contains(TAG + " MISMATCH mode=on misses=1") && s.endsWith("|disabled=true"))
                        && lines.stream().anyMatch(s -> s.contains(TAG + " DISABLED reason=audit") && s.endsWith("|disabled=true")));
        fc(objs.get(7)).addFluid(Fluid.Water, 0.1F);
        boolean afterAll = round(bucket) == all & round(bucket) == all;
        check("P11 停用後：一律回原陣列、不再記錄（S 空、recording=false）", afterAll && MdcFluidDrySkip.S.isEmpty() && !MdcFluidDrySkip.recording);
        MdcFluidDrySkip.armBeatForTest();
        round(bucket);
        check("P11 停用後照樣每 5 分鐘心跳，帶停用原因（" + MdcFluidDrySkip.lastLine + "）",
                MdcFluidDrySkip.lastLine != null && MdcFluidDrySkip.lastLine.startsWith("beat ") && MdcFluidDrySkip.lastLine.contains(" disabled=audit "));

        // P12 繞過掛點塞 Petrol
        lines.clear();
        EntityBucket bucket2 = bucket(B_INDEX + 1);
        List<Obj> objs2 = fresh(bucket2, 6);
        round(bucket2);
        FluidInstance fi = Fluid.Petrol.getInstance();
        fiAmount.setFloat(fi, 0.5F);
        @SuppressWarnings("unchecked")
        ArrayList<FluidInstance> list = (ArrayList<FluidInstance>) fFluids.get(fc(objs2.get(0)));
        list.add(fi);
        for (int i = 0; i < MdcFluidDrySkip.AUDIT_EVERY && !MdcFluidDrySkip.disabled; i++) {
            round(bucket2);
        }
        check("P12 反射塞 Petrol（繞過掛點、快取仍乾淨）→ 稽核抓到並停用", MdcFluidDrySkip.disabled && MdcFluidDrySkip.mismatches == 1
                && MdcFluidDrySkip.entities(bucket2) == bucket2.getEntities());
        MdcFluidDrySkip.afterLoop(null);

        // P13 持續過半：60% 成員髒且 rainCatcher 0（原版永遠不重算，一直留在 S）
        EntityBucket bucket3 = bucket(B_INDEX + 2);
        List<Obj> objs3 = fresh(bucket3, 10);
        for (int i = 0; i < 6; i++) {
            fc(objs3.get(i)).setRainCatcher(0.0F);
            fc(objs3.get(i)).adjustAmount(0.5F);
        }
        ImmutableArray<GameEntity> all3 = bucket3.getEntities();
        boolean everyAll = true;
        for (int i = 0; i < 200; i++) {
            everyAll &= round(bucket3) == all3;
        }
        check("P13 持續過半 200 輪：每輪都回原陣列，全掃 " + MdcFluidDrySkip.scans + " 次 <= 200/" + MdcFluidDrySkip.BACKOFF_ROUNDS + "+2（bigRounds="
                        + MdcFluidDrySkip.bigRounds + "）",
                everyAll && MdcFluidDrySkip.scans <= 200 / MdcFluidDrySkip.BACKOFF_ROUNDS + 2 && MdcFluidDrySkip.bigRounds > 0 && !MdcFluidDrySkip.disabled);
        long bigLines = lines.stream().filter(s -> s.contains(TAG + " BIG ")).count();
        check("P13 BIG 行：fullRound 清 S 之前記下組成（6 件只因髒、0 件汽油、Obj:6），bigRounds=" + MdcFluidDrySkip.bigRounds + " 只印 "
                        + MdcFluidDrySkip.BIG_LOG_MAX + " 行（實際 " + bigLines + "）",
                lines.stream().anyMatch(s -> s.contains(TAG + " BIG active=6 bucket=10 cause=half dirty=6 petrol=0 top=Obj:6|"))
                        && MdcFluidDrySkip.bigRounds > MdcFluidDrySkip.BIG_LOG_MAX && bigLines == MdcFluidDrySkip.BIG_LOG_MAX);

        // P14 原版迴圈拿到 OUT_VIEW 之後、afterLoop 之前停用：OUT 不清（迴圈每圈重讀 size），停用後第一個入口才清
        EntityBucket bucket4 = bucket(B_INDEX + 3);
        List<Obj> objs4 = fresh(bucket4, 6);
        round(bucket4);
        fc(objs4.get(0)).addFluid(Fluid.Water, 0.1F);
        fc(objs4.get(1)).addFluid(Fluid.Water, 0.1F);
        ImmutableArray<GameEntity> mid = MdcFluidDrySkip.entities(bucket4);
        int sizeBefore = mid.size();
        MdcFluidDrySkip.disable("test");
        boolean kept = MdcFluidDrySkip.OUT.size == sizeBefore && mid.size() == sizeBefore;
        MdcFluidDrySkip.afterLoop(null);
        kept &= MdcFluidDrySkip.OUT.size == sizeBefore;
        ImmutableArray<GameEntity> next = round(bucket4);
        check("P14 迴圈中停用：OUT 維持 " + sizeBefore + " 件過 afterLoop，停用後第一個入口才清（OUT、S 空、放掉 bucket），回原陣列",
                mid == MdcFluidDrySkip.OUT_VIEW && sizeBefore == 2 && kept && next == bucket4.getEntities() && MdcFluidDrySkip.OUT.size == 0
                        && MdcFluidDrySkip.S.isEmpty() && MdcFluidDrySkip.hooked == null);
        MdcFluidDrySkip.S.put(objs4.get(2), new int[]{-1});
        round(bucket4);
        check("P14 停用後只清一次：之後的入口只計數、不再碰 S", MdcFluidDrySkip.S.size() == 1);
        MdcFluidDrySkip.S.clear();
        MdcFluidDrySkip.disable("again");
        check("P14 已停用時再 disable 不蓋原因（" + MdcFluidDrySkip.disabledReason + "）", "test".equals(MdcFluidDrySkip.disabledReason));

        // P15 記的位置失效：成員移出 bucket，unordered 陣列把最後一件換進空位 → 只重找那一件，仍依原陣列順序交
        EntityBucket b5 = bucket(B_INDEX + 4);
        List<Obj> o5 = fresh(b5, 10);
        round(b5);
        for (int i : new int[]{2, 5, 8, 9}) {
            fc(o5.get(i)).adjustAmount(0.5F);
        }
        r = round(b5);
        boolean firstOrder = r == MdcFluidDrySkip.OUT_VIEW && r.size() == 4 && r.get(0) == o5.get(2) && r.get(1) == o5.get(5) && r.get(2) == o5.get(8)
                && r.get(3) == o5.get(9) && MdcFluidDrySkip.relocs == 4;
        Obj gone = o5.get(1);
        ((GameEntity) gone).removeComponent(gone.getFluidContainer());
        b5.updateMembership(gone);
        boolean swapped = b5.getEntities().get(1) == o5.get(9);
        r = round(b5);
        check("P15 記的位置失效（第 10 件被換到第 2 格）→ 只重找 1 件（relocs=" + MdcFluidDrySkip.relocs + "），交出去仍依原陣列順序",
                firstOrder && swapped && r == MdcFluidDrySkip.OUT_VIEW && r.size() == 4 && r.get(0) == o5.get(9) && r.get(1) == o5.get(2)
                        && r.get(2) == o5.get(5) && r.get(3) == o5.get(8) && MdcFluidDrySkip.relocs == 5);

        // P16 單輪重找超過上限 → 照過半處理（回原陣列、退避），之後重建時位置一起拿到
        EntityBucket b6 = bucket(B_INDEX + 5);
        List<Obj> o6 = fresh(b6, 400);
        round(b6);
        for (int i = 0; i < 60; i++) {
            fc(o6.get(399 - i * 3)).adjustAmount(0.5F);
        }
        r = round(b6);
        boolean under = r == MdcFluidDrySkip.OUT_VIEW && r.size() == 60 && ascending(b6, r) && MdcFluidDrySkip.bigRounds == 0
                && MdcFluidDrySkip.relocs == 60;
        for (int i = 0; i < 70; i++) {
            fc(o6.get(i * 2)).adjustAmount(0.5F);
        }
        long rel1 = MdcFluidDrySkip.relocs;
        r = round(b6);
        boolean over = r == b6.getEntities() && MdcFluidDrySkip.bigRounds == 1 && MdcFluidDrySkip.relocs == rel1 + MdcFluidDrySkip.RELOC_CAP + 1
                && !MdcFluidDrySkip.recording && MdcFluidDrySkip.S.isEmpty();
        boolean backoff6 = true;
        for (int i = 0; i < MdcFluidDrySkip.BACKOFF_ROUNDS; i++) {
            backoff6 &= round(b6) == b6.getEntities();
        }
        long rel2 = MdcFluidDrySkip.relocs;
        r = round(b6);
        check("P16 重找 60 件照常交（依原陣列順序）；一輪 70 件位置未知 → 超過 " + MdcFluidDrySkip.RELOC_CAP + " 件就整輪回原陣列、bigRounds+1、退避 "
                        + MdcFluidDrySkip.BACKOFF_ROUNDS + " 輪，之後重建（全掃時拿到位置、重找 0 件）交 130 件；BIG 行 cause=reloc 的 active 報 S 的件數",
                under && over && backoff6 && r == MdcFluidDrySkip.OUT_VIEW && r.size() == 130 && ascending(b6, r) && MdcFluidDrySkip.relocs == rel2
                        && lines.stream().anyMatch(s -> s.contains(TAG + " BIG active=130 bucket=400 cause=reloc dirty=130 petrol=0 top=Obj:130|")));

        // P17 原版迴圈真的拋出（沒走到 afterLoop）→ 兩輪之間改容器 → 下一輪入口：aborted+1、回傳與 S 正確
        EntityBucket b7 = bucket(B_INDEX + 6);
        List<Obj> o7 = fresh(b7, 10);
        FluidContainerUpdateSystem sys7 = new FluidContainerUpdateSystem(0);
        field(FluidContainerUpdateSystem.class, "fluidContainerEntities").set(sys7, b7);
        sys7.updateSimulation();
        Obj thrower = o7.get(3);
        boolean[] armed = {true};
        thrower.onUpdate = () -> {
            if (armed[0]) {
                armed[0] = false;
                throw new IllegalStateException("<test> loop throws");
            }
        };
        fc(thrower).adjustAmount(0.5F);
        Throwable thrown = null;
        try {
            sys7.updateSimulation();
        } catch (Throwable e) {
            thrown = e;
        }
        Obj late = o7.get(7);
        fc(late).addFluid(Fluid.Water, 0.1F);
        long staleAdds = MdcFluidDrySkip.loopAdds;
        r = MdcFluidDrySkip.entities(b7);
        int expect = 0;
        for (int i = 0; i < b7.getEntities().size(); i++) {
            expect += MdcFluidDrySkip.keep(b7.getEntities().get(i)) ? 1 : 0;
        }
        boolean entryOk = r == MdcFluidDrySkip.OUT_VIEW && r.contains(late, true) && r.size() == expect && ascending(b7, r)
                && MdcFluidDrySkip.S.containsKey(late) && MdcFluidDrySkip.aborted == 1;
        MdcFluidDrySkip.afterLoop(null);
        sys7.updateSimulation();
        check("P17 迴圈拋出（" + thrown + "）→ 兩輪之間改容器（記成 loopAdds=" + staleAdds + "，這段時間不可信）→ 下一輪入口 aborted=1、交 " + expect
                        + " 件含該容器且依原陣列順序；再跑一輪照常",
                thrown != null && staleAdds == 1 && entryOk && !dirty(late) && !MdcFluidDrySkip.disabled);

        // P17b 拋錯的那件被移出 bucket，再改超過 LOOP_LOOKUP_CAP 件：第一次發現目前這件不在原陣列就不再跟（不會每件都全掃一次）
        EntityBucket b7b = bucket(B_INDEX + 8);
        List<Obj> o7b = fresh(b7b, 60);
        FluidContainerUpdateSystem sys7b = new FluidContainerUpdateSystem(0);
        field(FluidContainerUpdateSystem.class, "fluidContainerEntities").set(sys7b, b7b);
        sys7b.updateSimulation();
        Obj thrower2 = o7b.get(3);
        boolean[] armed2 = {true};
        thrower2.onUpdate = () -> {
            if (armed2[0]) {
                armed2[0] = false;
                throw new IllegalStateException("<test> loop throws");
            }
        };
        fc(thrower2).adjustAmount(0.5F);
        Throwable thrown2 = null;
        try {
            sys7b.updateSimulation();
        } catch (Throwable e) {
            thrown2 = e;
        }
        boolean stillShort = MdcFluidDrySkip.shortLoop;
        ((GameEntity) thrower2).removeComponent(thrower2.getFluidContainer());
        b7b.updateMembership(thrower2);
        long la7 = MdcFluidDrySkip.loopAdds;
        long cut7 = MdcFluidDrySkip.cuts;
        int k7 = MdcFluidDrySkip.LOOP_LOOKUP_CAP + 4;
        fc(o7b.get(20)).adjustAmount(0.5F);
        boolean dropped = !MdcFluidDrySkip.shortLoop;
        for (int i = 21; i < 20 + k7; i++) {
            fc(o7b.get(i)).adjustAmount(0.5F);
        }
        boolean counted = MdcFluidDrySkip.loopAdds == la7 + k7 && MdcFluidDrySkip.cuts == cut7 && !MdcFluidDrySkip.shortLoop;
        long ab7 = MdcFluidDrySkip.aborted;
        r = MdcFluidDrySkip.entities(b7b);
        int expect7 = 0;
        for (int i = 0; i < b7b.getEntities().size(); i++) {
            expect7 += MdcFluidDrySkip.keep(b7b.getEntities().get(i)) ? 1 : 0;
        }
        boolean entry7 = r == MdcFluidDrySkip.OUT_VIEW && r.size() == expect7 && expect7 == k7 && ascending(b7b, r) && MdcFluidDrySkip.aborted == ab7 + 1;
        MdcFluidDrySkip.afterLoop(null);
        sys7b.updateSimulation();
        check("P17b 迴圈拋出（" + thrown2 + "）後拋錯那件被移出 bucket，再改 " + k7 + " 件：第一次發現目前這件不在原陣列就停止跟（拋出時仍在短路徑="
                        + stillShort + "、停止跟=" + dropped + "），之後只計 loopAdds（+" + (MdcFluidDrySkip.loopAdds - la7) + "）、cuts 不變（" + counted
                        + "）；下一輪交 " + expect7 + " 件且依原陣列順序（" + entry7 + "）",
                thrown2 != null && stillShort && dropped && counted && entry7 && !MdcFluidDrySkip.disabled);

        // P19 follow 的另兩條路：(a) 迴圈還沒讀第一件（cursor=-1）就有新進 S 的 → 整段換成原陣列；
        //     (b) 目前這件記的位置因 bucket 增刪失效、重找成功 → 照重找到的位置切
        EntityBucket b9 = bucket(B_INDEX + 9);
        List<Obj> o9 = fresh(b9, 10);
        round(b9);
        fc(o9.get(2)).adjustAmount(0.5F);
        fc(o9.get(9)).adjustAmount(0.5F);
        ImmutableArray<GameEntity> all9 = b9.getEntities();
        r = MdcFluidDrySkip.entities(b9);
        long cut9 = MdcFluidDrySkip.cuts;
        boolean twoPicked = r == MdcFluidDrySkip.OUT_VIEW && MdcFluidDrySkip.OUT.size == 2;
        fc(o9.get(5)).adjustAmount(0.5F);
        boolean wholeOk = MdcFluidDrySkip.OUT.size == all9.size() && MdcFluidDrySkip.cuts == cut9 + 1 && !MdcFluidDrySkip.shortLoop;
        for (int i = 0; wholeOk && i < all9.size(); i++) {
            wholeOk = MdcFluidDrySkip.OUT.get(i) == all9.get(i);
        }
        MdcFluidDrySkip.afterLoop(null);
        fc(o9.get(5)).getAmount();
        check("P19a 迴圈還沒讀第一件就有成員新進 S → OUT 整段換成原陣列（" + MdcFluidDrySkip.OUT.size + " 件）、切 1 次", twoPicked && wholeOk);
        r = MdcFluidDrySkip.entities(b9);
        boolean pair = r == MdcFluidDrySkip.OUT_VIEW && r.size() == 2 && r.get(0) == o9.get(2) && r.get(1) == o9.get(9);
        Obj gone9 = o9.get(1);
        ((GameEntity) gone9).removeComponent(gone9.getFluidContainer());
        b9.updateMembership(gone9);
        boolean moved = all9.get(1) == o9.get(9);
        cut9 = MdcFluidDrySkip.cuts;
        fc(o9.get(5)).adjustAmount(0.5F);
        boolean relOk = MdcFluidDrySkip.OUT.size == all9.size() && MdcFluidDrySkip.OUT.get(0) == o9.get(2) && MdcFluidDrySkip.cuts == cut9 + 1
                && !MdcFluidDrySkip.shortLoop;
        for (int i = 1; relOk && i < all9.size(); i++) {
            relOk = MdcFluidDrySkip.OUT.get(i) == all9.get(i);
        }
        MdcFluidDrySkip.afterLoop(null);
        check("P19b 讀到第 2 件（原第 10 格）時 bucket 移掉一件、它被換到第 2 格 → 重找到新位置，OUT 保留已讀 2 件、接原陣列第 3 格起（" + MdcFluidDrySkip.OUT.size
                + " 件）、切 1 次", pair && moved && relOk);

        // P18 背景停用與主執行緒稽核交錯：只有贏得停用的呼叫印 DISABLED，原因（含心跳）是先到的那個
        java.io.ByteArrayOutputStream buf = captureLog();
        EntityBucket b8 = bucket(B_INDEX + 7);
        fresh(b8, 3);
        round(b8);
        Thread bgStop = new Thread(() -> MdcFluidDrySkip.fail("touch", new IllegalStateException("<test> bg")));
        bgStop.start();
        bgStop.join();
        boolean stopped = MdcFluidDrySkip.auditMiss(1, 3);
        String lg = buf.toString(java.nio.charset.StandardCharsets.UTF_8);
        check("P18 背景先停用、主執行緒稽核後到 → 只記 MISMATCH、不印 DISABLED reason=audit，原因留 touch（" + MdcFluidDrySkip.disabledReason + "）",
                stopped && count(lg, "DISABLED reason=") == 1 && lg.contains("DISABLED reason=touch java.lang.IllegalStateException")
                        && lg.contains("MISMATCH mode=on misses=1") && "touch_java.lang.IllegalStateException".equals(MdcFluidDrySkip.disabledReason));
        int bad = 0;
        int auditWins = 0;
        String badSample = "";
        for (int it = 0; it < 300; it++) {
            MdcFluidDrySkip.resetForTest();
            buf.reset();
            CountDownLatch go = new CountDownLatch(1);
            Thread th = new Thread(() -> {
                try {
                    go.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                MdcFluidDrySkip.fail("touch", new IllegalStateException("<test> race"));
            });
            th.start();
            go.countDown();
            MdcFluidDrySkip.auditMiss(1, 3);
            th.join();
            MdcFluidDrySkip.armBeatForTest();
            round(b8);
            String s = buf.toString(java.nio.charset.StandardCharsets.UTF_8);
            String reason = MdcFluidDrySkip.disabledReason;
            boolean audit = "audit".equals(reason);
            auditWins += audit ? 1 : 0;
            boolean ok = count(s, "DISABLED reason=") == 1 && s.contains(audit ? "DISABLED reason=audit" : "DISABLED reason=touch ")
                    && MdcFluidDrySkip.lastLine.contains(" disabled=" + reason + " ");
            if (!ok && bad++ == 0) {
                badSample = reason + " / " + s;
            }
        }
        check("P18 同時開跑 300 次：每次恰一行 DISABLED、心跳原因＝印出的原因（稽核贏 " + auditWins + " 次）" + (bad == 0 ? "" : "，錯 " + bad + " 次：" + badSample),
                bad == 0);

        // P18b 背景停用與主執行緒重建交錯（重建「未停用才開記錄」與停用同一把鎖）：停用後一定不在記錄，之後改容器不會進 S
        List<Obj> o8 = new ArrayList<>();
        for (int i = 0; i < b8.getEntities().size(); i++) {
            o8.add((Obj) b8.getEntities().get(i));
        }
        int bad2 = 0;
        int rebuildFirst = 0;
        String bad2Sample = "";
        for (int it = 0; it < 300; it++) {
            MdcFluidDrySkip.resetForTest();
            CountDownLatch go = new CountDownLatch(1);
            Thread th = new Thread(() -> {
                try {
                    go.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                MdcFluidDrySkip.fail("touch", new IllegalStateException("<test> race"));
            });
            th.start();
            go.countDown();
            MdcFluidDrySkip.entities(b8);
            th.join();
            rebuildFirst += MdcFluidDrySkip.rebuilds > 0 ? 1 : 0;
            boolean recOff = MdcFluidDrySkip.disabled && !MdcFluidDrySkip.recording;
            Obj tgt = o8.get(it % o8.size());
            boolean had = MdcFluidDrySkip.S.containsKey(tgt);
            fc(tgt).adjustAmount(0.01F);
            boolean notAdded = had || !MdcFluidDrySkip.S.containsKey(tgt);
            fc(tgt).getAmount();
            MdcFluidDrySkip.afterLoop(null);
            if (!(recOff && notAdded) && bad2++ == 0) {
                bad2Sample = "it=" + it + " disabled=" + MdcFluidDrySkip.disabled + " recording=" + MdcFluidDrySkip.recording + " had=" + had;
            }
        }
        check("P18b 背景停用×主執行緒重建同時開跑 300 次（重建先拿到鎖 " + rebuildFirst + " 次）：每次停用後 recording=false、之後改容器不進 S"
                + (bad2 == 0 ? "" : "，錯 " + bad2 + " 次：" + bad2Sample), bad2 == 0);

        // P20 組成取樣（心跳與 BIG 行的診斷）讀容器失敗：只把那一筆記成 ?，不停用。模擬另一個執行緒正在縮短流體清單（size 讀到舊值、get 越界）
        EntityBucket b10 = bucket(B_INDEX + 10);
        List<Obj> o10 = fresh(b10, 6);
        // rainCatcher 0：W95 探針（entities 開頭，每 64 次抽掃集雨容器）不讀這個容器的清單，失敗一定落在 W111 自己的讀取
        fc(o10.get(0)).setRainCatcher(0.0F);
        fc(o10.get(0)).addFluid(Fluid.Petrol, 0.2F);
        fc(o10.get(0)).getAmount();
        round(b10);
        @SuppressWarnings("unchecked")
        Flaky flaky = new Flaky((ArrayList<FluidInstance>) fFluids.get(fc(o10.get(0))));
        fFluids.set(fc(o10.get(0)), flaky);
        ImmutableArray<GameEntity> r20 = round(b10);
        check("P20 前提：含 Petrol 的乾淨容器常駐 S、走短路徑（" + r20.size() + " 件）",
                r20 == MdcFluidDrySkip.OUT_VIEW && r20.size() == 1 && r20.contains(o10.get(0), true) && !MdcFluidDrySkip.disabled);
        long an20 = MdcFluidDrySkip.anomalies;
        flaky.failNext = 1;
        MdcFluidDrySkip.armBeatForTest();
        Throwable t20 = null;
        try {
            r20 = round(b10);
        } catch (Throwable e) {
            t20 = e;
        }
        check("P20 心跳的組成取樣讀取失敗 → 不外拋（" + t20 + "）、不停用、照常走短路徑，三欄印 ?、同一行 anomalies 已加 1（" + MdcFluidDrySkip.lastLine + "）",
                t20 == null && flaky.failNext == 0 && !MdcFluidDrySkip.disabled && r20 == MdcFluidDrySkip.OUT_VIEW && r20.size() == 1
                        && MdcFluidDrySkip.anomalies == an20 + 1 && MdcFluidDrySkip.lastLine != null && MdcFluidDrySkip.lastLine.startsWith("beat ")
                        && MdcFluidDrySkip.lastLine.endsWith(" anomalies=" + (an20 + 1) + " sDirty=? sPetrol=? sTop=?"));
        MdcFluidDrySkip.armBeatForTest();
        round(b10);
        check("P20 下一個心跳照常取樣、視窗有歸零（" + MdcFluidDrySkip.lastLine + "）", MdcFluidDrySkip.lastLine != null
                && MdcFluidDrySkip.lastLine.startsWith("beat mode=on rounds=1 ")
                && MdcFluidDrySkip.lastLine.contains(" sDirty=0 sPetrol=1 sTop=") && !MdcFluidDrySkip.lastLine.contains("?")
                && MdcFluidDrySkip.anomalies == an20 + 1);
        // 負對照：同一種讀取失敗落在選擇（scan／pick 的 keep）→ 照舊永久停用、當輪回原陣列
        flaky.failNext = 1;
        t20 = null;
        try {
            r20 = round(b10);
        } catch (Throwable e) {
            t20 = e;
        }
        check("P20 負對照：讀取失敗落在選擇 → 不外拋（" + t20 + "）、永久停用（" + MdcFluidDrySkip.disabledReason + "）、回原陣列",
                t20 == null && flaky.failNext == 0 && MdcFluidDrySkip.disabled && r20 == b10.getEntities()
                        && MdcFluidDrySkip.disabledReason.startsWith("exception_java.lang.IndexOutOfBoundsException"));

        // P21 組成的計法：同時髒又含 Petrol 的只算 petrol；S 空時 top 印 -
        EntityBucket b11 = bucket(B_INDEX + 11);
        List<Obj> o11 = fresh(b11, 8);
        round(b11);
        fc(o11.get(0)).addFluid(Fluid.Water, 0.1F);
        fc(o11.get(1)).addFluid(Fluid.Petrol, 0.2F);
        fc(o11.get(1)).getAmount();
        fc(o11.get(2)).addFluid(Fluid.Petrol, 0.2F);
        String comp = MdcFluidDrySkip.composition(" d=", " p=", " t=");
        check("P21 髒水 1、乾淨汽油 1、髒汽油 1 → 只因髒 1 件、含汽油 2 件、類別 3 件（" + comp + "）", " d=1 p=2 t=Obj:3".equals(comp));
        MdcFluidDrySkip.resetForTest();
        comp = MdcFluidDrySkip.composition(" d=", " p=", " t=");
        check("P21 S 空 → 0 件、top 印 -（" + comp + "）", " d=0 p=0 t=-".equals(comp));

        // P22 BIG 那一輪拋 Error（照常外拋）：拋出時旗標已是「回原陣列、等重建」，下一輪不誤計 aborted
        // (a) 組成取樣讀清單時 OOM。髒容器在 scan／pick 的 keep 走快取短路、不讀清單，只有組成取樣會讀到
        EntityBucket b12 = bucket(B_INDEX + 12);
        List<Obj> o12 = fresh(b12, 6);
        round(b12);
        for (int i = 0; i < 4; i++) {
            fc(o12.get(i)).setRainCatcher(0.0F);
            fc(o12.get(i)).adjustAmount(0.5F);
        }
        @SuppressWarnings("unchecked")
        Flaky oom = new Flaky((ArrayList<FluidInstance>) fFluids.get(fc(o12.get(0))));
        fFluids.set(fc(o12.get(0)), oom);
        oom.error = true;
        oom.failNext = 1;
        long big22 = MdcFluidDrySkip.bigRounds;
        long ab22 = MdcFluidDrySkip.aborted;
        Throwable t22 = null;
        try {
            MdcFluidDrySkip.entities(b12);
        } catch (Throwable e) {
            t22 = e;
        }
        check("P22 BIG 的組成取樣拋 OutOfMemoryError → 照常外拋（" + t22 + "）；拋出時已停止記錄、待重建、退避 " + MdcFluidDrySkip.BACKOFF_ROUNDS + " 輪、沒停用",
                t22 instanceof OutOfMemoryError && oom.failNext == 0 && MdcFluidDrySkip.bigRounds == big22 + 1 && !MdcFluidDrySkip.recording
                        && MdcFluidDrySkip.needRebuild && MdcFluidDrySkip.backoff == MdcFluidDrySkip.BACKOFF_ROUNDS && !MdcFluidDrySkip.disabled);
        boolean back22 = true;
        for (int i = 0; i < MdcFluidDrySkip.BACKOFF_ROUNDS; i++) {
            back22 &= round(b12) == b12.getEntities();
        }
        long reb22 = MdcFluidDrySkip.rebuilds;
        ImmutableArray<GameEntity> r22 = round(b12);
        check("P22 之後退避期間都交原陣列、不誤計 aborted（" + MdcFluidDrySkip.aborted + "），退避結束清 S 全掃重建（rebuilds " + reb22 + "→"
                        + MdcFluidDrySkip.rebuilds + "，仍過半 → 回原陣列）",
                back22 && MdcFluidDrySkip.aborted == ab22 && MdcFluidDrySkip.rebuilds == reb22 + 1 && r22 == b12.getEntities() && !MdcFluidDrySkip.disabled);
        // (b) BIG 行寫記錄時 OOM
        EntityBucket b13 = bucket(B_INDEX + 13);
        List<Obj> o13 = fresh(b13, 6);
        round(b13);
        for (int i = 0; i < 4; i++) {
            fc(o13.get(i)).setRainCatcher(0.0F);
            fc(o13.get(i)).adjustAmount(0.5F);
        }
        StringBuilder seen22 = new StringBuilder();
        zombie.debug.DebugLog.getInstance().setStdOut(new java.io.OutputStream() {
            @Override
            public void write(int b) {
                write(new byte[]{(byte) b}, 0, 1);
            }

            @Override
            public void write(byte[] b, int off, int len) {
                seen22.append(new String(b, off, len, java.nio.charset.StandardCharsets.UTF_8));
                if (seen22.indexOf(" BIG ") >= 0) {
                    throw new OutOfMemoryError("<test> oom at BIG");
                }
            }
        });
        ab22 = MdcFluidDrySkip.aborted;
        t22 = null;
        try {
            MdcFluidDrySkip.entities(b13);
        } catch (Throwable e) {
            t22 = e;
        }
        recordLog(lines);
        check("P22 BIG 行寫記錄拋 OutOfMemoryError → 照常外拋（" + t22 + "）；拋出時已停止記錄、S 已清、待重建、退避 " + MdcFluidDrySkip.BACKOFF_ROUNDS + " 輪",
                t22 instanceof OutOfMemoryError && !MdcFluidDrySkip.recording && MdcFluidDrySkip.S.isEmpty() && MdcFluidDrySkip.needRebuild
                        && MdcFluidDrySkip.backoff == MdcFluidDrySkip.BACKOFF_ROUNDS && !MdcFluidDrySkip.disabled);
        r22 = round(b13);
        check("P22 記錄拋出時還沒開始計時 → 下一輪不誤計 aborted（" + MdcFluidDrySkip.aborted + "）、照常交原陣列",
                MdcFluidDrySkip.aborted == ab22 && r22 == b13.getEntities());
    }

    /** 讀取可指定失敗幾次的流體清單：模擬清單在另一個執行緒被縮短（size 是舊值、get 越界）；{@code error} 時改拋 OutOfMemoryError。 */
    static final class Flaky extends ArrayList<FluidInstance> {
        private static final long serialVersionUID = 1L;
        int failNext;
        boolean error;

        Flaky(ArrayList<FluidInstance> src) {
            super(src);
        }

        @Override
        public FluidInstance get(int index) {
            if (failNext > 0) {
                failNext--;
                if (error) {
                    throw new OutOfMemoryError("<test> oom while sampling");
                }
                throw new IndexOutOfBoundsException("<test> list shrank under the reader");
            }
            return super.get(index);
        }
    }

    static boolean ascending(EntityBucket b, ImmutableArray<GameEntity> r) {
        ImmutableArray<GameEntity> all = b.getEntities();
        int last = -1;
        for (int i = 0; i < r.size(); i++) {
            int p = all.indexOf(r.get(i), true);
            if (p <= last) {
                return false;
            }
            last = p;
        }
        return true;
    }

    static int count(String s, String what) {
        int c = 0;
        for (int i = s.indexOf(what); i >= 0; i = s.indexOf(what, i + 1)) {
            c++;
        }
        return c;
    }

    // ------------------------------------------------------------------ off

    static void off() throws Exception {
        check("模式與參數一致（" + MdcFluidDrySkip.modeName() + "）", MdcFluidDrySkip.MODE == MdcFluidDrySkip.OFF);
        java.io.ByteArrayOutputStream logBuf = captureLog();
        EntityBucket bucket = bucket(B_INDEX);
        List<Obj> objs = fresh(bucket, 6);
        FluidContainerUpdateSystem sys = new FluidContainerUpdateSystem(0);
        field(FluidContainerUpdateSystem.class, "fluidContainerEntities").set(sys, bucket);
        boolean same = true;
        for (int i = 0; i < 70; i++) {
            fc(objs.get(i % 6)).addFluid(Fluid.Water, 0.1F);
            same &= MdcFluidDrySkip.entities(bucket) == bucket.getEntities();
            MdcFluidDrySkip.afterLoop(sys);
        }
        sys.updateSimulation();
        check("off：70 輪都回原版同一個陣列；手術後 updateSimulation 照跑", same && !dirty(objs.get(0)));
        String log = logBuf.toString(java.nio.charset.StandardCharsets.UTF_8);
        check("off：不掛 listener、S 空、不記錄、沒有計數、整個 JVM 沒有本 tag 的記錄", listeners(bucket) == 0 && MdcFluidDrySkip.S.isEmpty()
                && !MdcFluidDrySkip.recording && MdcFluidDrySkip.rounds == 0 && MdcFluidDrySkip.touches == 0 && !log.contains(TAG));
    }

    // ------------------------------------------------------------------ logthrow

    static void logThrow() throws Exception {
        check("logthrow 配 on（" + MdcFluidDrySkip.modeName() + "）", MdcFluidDrySkip.MODE == MdcFluidDrySkip.ON);
        zombie.debug.DebugType.General.setLogSeverity(zombie.debug.LogSeverity.All);
        zombie.debug.DebugLog.getInstance().setStdOut(new java.io.OutputStream() {
            @Override
            public void write(int b) {
                explode();
            }

            @Override
            public void write(byte[] b, int off, int len) {
                explode();
            }
        });
        Throwable self = null;
        try {
            zombie.debug.DebugLog.log("[MdcFluidDrySkipTest] self-check");
        } catch (Throwable e) {
            self = e;
        }
        check("自驗：DebugLog.log 真的拋例外（" + self + "）", self instanceof IllegalStateException);
        EntityBucket bucket = bucket(B_INDEX);
        List<Obj> objs = fresh(bucket, 6);
        Throwable t = null;
        ImmutableArray<GameEntity> r = null;
        try {
            r = round(bucket);
        } catch (Throwable e) {
            t = e;
        }
        check("首次生效記錄拋例外：不外拋（" + t + "）、照常回 OUT_VIEW、記 anomalies", t == null && r == MdcFluidDrySkip.OUT_VIEW
                && MdcFluidDrySkip.anomalies >= 1 && !MdcFluidDrySkip.disabled);
        MdcFluidDrySkip.armBeatForTest();
        round(bucket);
        check("心跳記錄拋例外：心跳行有組出來（" + MdcFluidDrySkip.lastLine + "）", MdcFluidDrySkip.lastLine != null && MdcFluidDrySkip.lastLine.startsWith("beat "));
        fDirty.setBoolean(fc(objs.get(0)), true);
        long a0 = MdcFluidDrySkip.anomalies;
        boolean sawAll = false;
        try {
            for (int i = 0; i < MdcFluidDrySkip.AUDIT_EVERY && !MdcFluidDrySkip.disabled; i++) {
                sawAll = round(bucket) == bucket.getEntities();
            }
        } catch (Throwable e) {
            t = e;
        }
        check("MISMATCH／DISABLED 記錄拋例外：不外拋（" + t + "）、照樣停用、回原陣列、anomalies +2",
                t == null && MdcFluidDrySkip.disabled && sawAll && MdcFluidDrySkip.anomalies == a0 + 2);
        MdcFluidDrySkip.armBeatForTest();
        t = null;
        try {
            round(bucket);
        } catch (Throwable e) {
            t = e;
        }
        check("停用時記錄失敗，推進一個心跳週期後心跳行仍讀得到 disabled=audit（" + MdcFluidDrySkip.lastLine + "）",
                t == null && MdcFluidDrySkip.lastLine != null && MdcFluidDrySkip.lastLine.startsWith("beat ") && MdcFluidDrySkip.lastLine.contains(" disabled=audit "));

        // MISMATCH 那一行拋 Error：外拋，而且拋出時已停用（先停用再記）
        StringBuilder written = new StringBuilder();
        zombie.debug.DebugLog.getInstance().setStdOut(new java.io.OutputStream() {
            @Override
            public void write(int b) {
                write(new byte[]{(byte) b}, 0, 1);
            }

            @Override
            public void write(byte[] b, int off, int len) {
                written.append(new String(b, off, len, java.nio.charset.StandardCharsets.UTF_8));
                if (written.indexOf("MISMATCH") >= 0) {
                    throw new OutOfMemoryError("<test> oom at MISMATCH");
                }
            }
        });
        EntityBucket bucket3 = bucket(B_INDEX + 2);
        List<Obj> objs3 = fresh(bucket3, 6);
        round(bucket3);
        fDirty.setBoolean(fc(objs3.get(0)), true);
        t = null;
        boolean disabledAtThrow = false;
        try {
            for (int i = 0; i < MdcFluidDrySkip.AUDIT_EVERY + 1 && !MdcFluidDrySkip.disabled; i++) {
                round(bucket3);
            }
        } catch (Throwable e) {
            t = e;
            disabledAtThrow = MdcFluidDrySkip.disabled;
        }
        check("MISMATCH 那行拋 Error：照常外拋（" + t + "），外拋時已停用（reason=" + MdcFluidDrySkip.disabledReason + "）",
                t instanceof OutOfMemoryError && disabledAtThrow && "audit".equals(MdcFluidDrySkip.disabledReason));
        MdcFluidDrySkip.afterLoop(null);

        zombie.debug.DebugLog.getInstance().setStdOut(new java.io.OutputStream() {
            @Override
            public void write(int b) {
                explode();
            }

            @Override
            public void write(byte[] b, int off, int len) {
                explode();
            }
        });
        oom = true;
        EntityBucket bucket2 = bucket(B_INDEX + 1);
        fresh(bucket2, 3);
        t = null;
        try {
            MdcFluidDrySkip.entities(bucket2);
        } catch (Throwable e) {
            t = e;
        }
        check("Error 照常外拋：日誌鏈拋 OutOfMemoryError 時不被吞（" + t + "）", t instanceof OutOfMemoryError);
    }

    static void explode() {
        if (oom) {
            throw new OutOfMemoryError("<test> logger oom");
        }
        throw new IllegalStateException("<test> logger exploded");
    }

    // ------------------------------------------------------------------ fixture

    /** 數回呼與 sync 的 IsoObject；isOutside 由測試指定（原版走 square）。onSync／onUpdate 給連鎖與 Engine 雙胞胎掛回呼。 */
    public static class Obj extends IsoObject {
        int fluidUpdates;
        int syncs;
        boolean outside;
        Runnable onSync;
        Runnable onUpdate;

        @Override
        public void onFluidContainerUpdate() {
            fluidUpdates++;
            if (onUpdate != null) {
                onUpdate.run();
            }
        }

        @Override
        public void sync() {
            syncs++;
            if (onSync != null) {
                onSync.run();
            }
        }

        @Override
        public boolean isOutside() {
            return outside;
        }
    }

    /** isMeta() 為真的成員（原版迴圈的資格判斷改走 isMeta 分支）。 */
    public static class Meta extends Obj {
        @Override
        public boolean isMeta() {
            return true;
        }
    }

    /** 真 InventoryItem 成員：isEntityValid 用原版（equipParent 的主手是自己才有效），不是 IsoObject 所以原版不 sync。 */
    public static class Item extends InventoryItem {
        int fluidUpdates;
        boolean outside;

        public Item() {
            super(null, null, null, (String) null);
        }

        @Override
        public void onFluidContainerUpdate() {
            fluidUpdates++;
        }

        @Override
        public boolean isOutside() {
            return outside;
        }
    }

    /** 真 FluidContainer（private 建構子）經真 addComponent 裝到 Unsafe 配置的 entity；bucket 非 null 時加入；settled 時先重算一次。 */
    static <T extends GameEntity> T make(Class<T> type, EntityBucket bucket, float rc, float cap, Fluid fluid, float amount, boolean settled,
            boolean addedToEngine) throws Exception {
        FluidContainer fc = fcCtor.newInstance();
        fc.setCapacity(cap);
        fc.setRainCatcher(rc);
        if (fluid != null) {
            fc.addFluid(fluid, amount);
        }
        T o = alloc(type);
        o.addComponent(fc);
        o.addedToEngine = addedToEngine;
        if (settled) {
            fc.getAmount();
            if (o instanceof Obj x) {
                x.fluidUpdates = 0;
            } else if (o instanceof Item x) {
                x.fluidUpdates = 0;
            }
        }
        if (bucket != null) {
            bucket.updateMembership(o);
        }
        return o;
    }

    static Obj make(EntityBucket bucket, float rc, float cap, Fluid fluid, float amount, boolean settled) throws Exception {
        return make(Obj.class, bucket, rc, cap, fluid, amount, settled, true);
    }

    /** 新 bucket、helper 回到初始狀態、n 個戶外乾淨水容器。 */
    static List<Obj> fresh(EntityBucket bucket, int n) throws Exception {
        MdcFluidDrySkip.resetForTest();
        List<Obj> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            Obj o = make(bucket, 1.0F, 5.0F, Fluid.Water, 1.0F, true);
            o.outside = true;
            out.add(o);
        }
        return out;
    }

    static ImmutableArray<GameEntity> round(EntityBucket bucket) {
        ImmutableArray<GameEntity> r = MdcFluidDrySkip.entities(bucket);
        MdcFluidDrySkip.afterLoop(null);
        return r;
    }

    static EntityBucket bucket(int index) {
        return new EntityBucket.FamilyBucket(index, Family.all(ComponentType.FluidContainer).get());
    }

    static int listeners(EntityBucket bucket) throws Exception {
        return ((zombie.entity.util.Array<?>) field(EntityBucket.class, "listeners").get(bucket)).size;
    }

    static FluidContainer fc(GameEntity e) {
        return e.getFluidContainer();
    }

    static boolean dirty(Obj o) throws Exception {
        return fDirty.getBoolean(fc(o));
    }

    /** 不重算快取地看 fluids 裡有沒有 Petrol。 */
    static boolean hasPetrol(FluidContainer fc) throws Exception {
        for (Object x : (ArrayList<?>) fFluids.get(fc)) {
            Fluid f = ((FluidInstance) x).getFluid();
            if (f != null && "Petrol".equals(f.getFluidTypeString())) {
                return true;
            }
        }
        return false;
    }

    static void setOutside(GameEntity e, boolean v) {
        if (e instanceof Obj o) {
            o.outside = v;
        } else {
            ((Item) e).outside = v;
        }
    }

    /** 不經會重算快取的 getter 的完整狀態。 */
    static String state(GameEntity e) throws Exception {
        StringBuilder sb = new StringBuilder(96);
        if (e instanceof Obj o) {
            sb.append(o.syncs).append(',').append(o.fluidUpdates);
        } else {
            Item it = (Item) e;
            sb.append("item,").append(it.fluidUpdates).append(",eq=").append(it.isEntityValid());
        }
        sb.append(',').append(e.addedToEngine).append(',').append(e.isOutside());
        FluidContainer fc = e.getFluidContainer();
        if (fc == null) {
            return sb.append(",noFc").toString();
        }
        zombie.core.Color col = (zombie.core.Color) fColor.get(fc);
        sb.append(",cap=").append(fc.getCapacity()).append(",amt=").append(Float.floatToRawIntBits(fAmountCache.getFloat(fc)))
                .append(",dirty=").append(fDirty.getBoolean(fc)).append(",rc=").append(fc.getRainCatcher()).append(",ce=").append(fc.canPlayerEmpty())
                .append(",col=").append(Float.floatToRawIntBits(col.r)).append('/').append(Float.floatToRawIntBits(col.g)).append('/')
                .append(Float.floatToRawIntBits(col.b));
        for (Object x : (ArrayList<?>) fFluids.get(fc)) {
            FluidInstance fi = (FluidInstance) x;
            sb.append(",[").append(fi.getFluid() == null ? "null" : fi.getFluid().getFluidTypeString()).append(' ')
                    .append(Float.floatToRawIntBits(fiAmount.getFloat(fi))).append(' ').append(Float.floatToRawIntBits(fiPct.getFloat(fi))).append(']');
        }
        return sb.toString();
    }

    static UpdateLimit syncLimiter(FluidContainerUpdateSystem sys) throws Exception {
        return (UpdateLimit) field(FluidContainerUpdateSystem.class, "objectSyncLimiter").get(sys);
    }

    /** 兩個世界同值：delay=0、last=0 → Check() 為真；last 在遙遠未來 → 為假。 */
    static void limiter(UpdateLimit l, boolean doSync) throws Exception {
        field(UpdateLimit.class, "delay").setLong(l, 0L);
        field(UpdateLimit.class, "last").setLong(l, doSync ? 0L : Long.MAX_VALUE / 2);
    }

    static void precip(float v) throws Exception {
        precipFinal.setFloat(precipObj, v);
    }

    static java.io.ByteArrayOutputStream captureLog() {
        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
        zombie.debug.DebugType.General.setLogSeverity(zombie.debug.LogSeverity.All);
        zombie.debug.DebugLog.getInstance().setStdOut(buf);
        return buf;
    }

    /** 每行記下寫出當下的 disabled（驗「先停用再記」）。 */
    static void recordLog(List<String> lines) {
        zombie.debug.DebugType.General.setLogSeverity(zombie.debug.LogSeverity.All);
        zombie.debug.DebugLog.getInstance().setStdOut(new java.io.OutputStream() {
            final java.io.ByteArrayOutputStream cur = new java.io.ByteArrayOutputStream();

            @Override
            public void write(int b) {
                if (b == '\n') {
                    lines.add(cur.toString(java.nio.charset.StandardCharsets.UTF_8).stripTrailing() + "|disabled=" + MdcFluidDrySkip.disabled);
                    cur.reset();
                } else {
                    cur.write(b);
                }
            }
        });
    }

    static long avg(long sum, long n) {
        return n == 0 ? 0 : sum / n;
    }

    /** 只有 FluidContainerUpdateSystem 從遊戲 jar 自己定義（原版位元組），其餘委派 parent（共用同一份 FluidContainer、GameEntity）。 */
    static final class VanillaLoader extends URLClassLoader {
        VanillaLoader(URL jar, ClassLoader parent) {
            super(new URL[]{jar}, parent);
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (!name.equals(FCUS)) {
                return super.loadClass(name, resolve);
            }
            synchronized (getClassLoadingLock(name)) {
                Class<?> c = findLoadedClass(name);
                if (c == null) {
                    c = findClass(name);
                }
                if (resolve) {
                    resolveClass(c);
                }
                return c;
            }
        }
    }

    private static void check(String what, boolean ok) {
        System.out.println((ok ? "OK   " : "FAIL ") + what);
        if (!ok) {
            failed++;
        }
    }

    static Field field(Class<?> owner, String name) throws Exception {
        Field f = owner.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    @SuppressWarnings("unchecked")
    static <T> T alloc(Class<T> type) throws Exception {
        Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        return (T) ((sun.misc.Unsafe) f.get(null)).allocateInstance(type);
    }

    private MdcFluidDrySkipTest() {}
}
