package zombie.entity;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;

import zombie.characters.animals.MdcAnimalProbes;
import zombie.debug.DebugLog;
import zombie.entity.components.fluids.Fluid;
import zombie.entity.components.fluids.FluidContainer;
import zombie.entity.components.fluids.FluidContainerUpdateSystem;
import zombie.entity.components.fluids.FluidInstance;
import zombie.entity.util.Array;
import zombie.entity.util.ImmutableArray;
import zombie.iso.weather.ClimateManager;
import zombie.network.GameServer;

/**
 * W111 沒下雨時跳過集雨容器（2026-11-28；docs/patches.md 2ds）。
 *
 * <p><b>熱點</b>：{@code FluidContainerUpdateSystem.updateSimulation} 每幀掃過 fluid bucket 全部 entity。沒下雨時原版對
 * 「快取乾淨（{@code cacheInvalidated} 為假）且不含 Petrol」的容器只做純讀：{@code isEmpty}／{@code getPrimaryFluid} 不重算、
 * 雨分支要 {@code precip > 0}，汽油分支要 primary 是 Petrol。
 *
 * <p><b>手術</b>：W95 已把 offset 19 的 {@code getEntities()} 改道探針，本刀把目標換成 {@link #entities}（先照原樣呼叫探針，
 * 探針不變）、三個 RETURN 前加 {@link #afterLoop} 量迴圈耗時；{@code FluidContainer} 七個會設髒或加流體的方法頭加 {@link #touch}；
 * {@code GameEntity.addComponent} 頭加 {@link #onAddComponent}；新成員用原版 {@code EntityBucket.addListener}。
 * helper 維護 S＝「bucket 成員中快取髒或含 Petrol 的 entity → 它在原陣列的位置」，乾燥幀 on 只把 S 依原陣列順序交給原版迴圈，
 * 雨幀整輪交原陣列。短路徑迴圈進行中有 S 外的成員新進 S（回呼改到別的容器），而它排在目前這件之後時，
 * 把精簡陣列還沒讀的部分換成原陣列從目前這件之後的整段（之後逐件就是原版）。
 *
 * <p><b>自我稽核</b>：每 {@code auditEvery} 個「一般乾燥輪」（不含重建、settle、過半退避、雨與背景事件輪）全掃一次，
 * 找「keep 卻不在 S」的成員；on 遇到就先停用、再記錄，本次啟動永久回原版。背景執行緒改到 engine 內的容器時，
 * 當輪交原陣列、下一輪照原版 settle、再下一輪全掃重建。過半或單輪重找位置超過 {@link #RELOC_CAP} 件時，
 * 接下來 {@link #BACKOFF_ROUNDS} 個乾燥輪直接交原陣列，之後才再試重建（與 auditEvery 無關）。
 *
 * <p>三態 {@code -Dmdc.fluidDrySkip}：{@code 2|observe}（預設：回原陣列，只維護 S、稽核與記錄）、{@code 1|on}、
 * {@code 0|off}（不掛 listener、不記錄，純直通）。未知值落回 observe。{@code -Dmdc.fluidDrySkip.auditEvery}（預設 64）。需重啟。
 * 自身例外只接 RuntimeException／LinkageError（先停用再記錄），Error 照常外拋；探針呼叫不在 try 內。停用後照樣每 5 分鐘心跳。
 */
public final class MdcFluidDrySkip {

    static final int OFF = 0;
    static final int ON = 1;
    static final int OBSERVE = 2;
    static final int MODE = parseMode(System.getProperty("mdc.fluidDrySkip"));
    static final int AUDIT_EVERY = Math.max(1, Integer.getInteger("mdc.fluidDrySkip.auditEvery", 64));
    /** 單輪要重找位置（記的位置失效或還不知道，要 indexOf）的件數上限：超過就照過半處理（整輪原陣列、退避、重建時位置一起拿到）。 */
    static final int RELOC_CAP = 64;
    /** 短路徑迴圈中 S 外成員新進 S 時查它原陣列位置的次數上限：超過就直接切回原陣列後綴（不查也等價，只是多跑原版的後段）。 */
    static final int LOOP_LOOKUP_CAP = 16;
    /** 過半或重找過多之後直接交原陣列的乾燥輪數（固定；auditEvery 只管稽核頻率，否則 auditEvery=1 時持續過半會每兩輪全掃重建一次）。 */
    static final int BACKOFF_ROUNDS = 64;
    /** 每次啟動印幾行 BIG（過半／重找過多時 S 的組成）。 */
    static final int BIG_LOG_MAX = 3;

    private static final String TAG = "[MinidoracatJavaPatch][FluidDrySkip] ";
    private static final long HEARTBEAT_MS = 300_000L;
    private static final Listener LISTENER = new Listener();
    /** 迴圈耗時分桶：走短路徑（observe 為「本來會走」）的乾燥輪／其他乾燥輪（settle、退避、過半、背景事件）／雨輪。 */
    static final int SHORT = 0, DRY = 1, RAIN = 2;

    static volatile boolean recording;
    static volatile boolean offThread;
    static volatile boolean disabled;
    static volatile String disabledReason = "no";
    /** 停用後第一個主執行緒入口清過殘留（S、OUT、排序緩衝、hooked）沒有。 */
    private static boolean cleaned;
    static boolean needRebuild = true;
    static boolean settle;
    static int backoff;
    static EntityBucket hooked;
    static int index;
    /** {@link #hooked} 的原陣列（{@code select} 記下；listener 拿 {@code size()-1} 當新成員的位置提示，不呼叫 {@code getEntities()}）。 */
    static ImmutableArray<GameEntity> hookedAll;
    /** S：值是長度 1 的陣列，放上次知道的原陣列位置（-1＝還不知道）。 */
    static final IdentityHashMap<GameEntity, int[]> S = new IdentityHashMap<>();
    static final Array<GameEntity> OUT = new Array<>(true, 64);
    static final View OUT_VIEW = new View(OUT);
    /** 組 OUT 的排序緩衝：KEYS[k]＝位置 << 32 | PICK 槽；排序後 OUT[k] 的原陣列位置是 KEYS[k] 的高 32 位（從 pick 到這一輪第一次 cut 之前有效；cut 後由 shortLoop=false 保證不再讀）。 */
    static long[] KEYS = new long[64];
    static GameEntity[] PICK = new GameEntity[64];
    /** 短路徑迴圈目前讀到 OUT 的哪一格（{@link View#get}）、本輪原陣列；只在 on 的短路徑輪有效，{@link #afterLoop} 清掉。 */
    static int cursor = -1;
    static ImmutableArray<GameEntity> curAll;
    static boolean shortLoop;
    private static int loopLookups;
    private static long t0;
    private static int roundKind;
    private static long auditRound;
    private static long lastBeat;
    private static boolean mismatchLogged;
    private static int bigLogged;
    // 累計
    static long mismatches, aborted, anomalies;
    // 心跳視窗
    static long rounds, dry, rain, shortRounds, bucketSum, activeSum, activeMax, skippedSum, selects, selectNs, scanNs, scans,
            rebuilds, bigRounds, audits, touches, compAdds, bucketAdds, loopAdds, cuts, relocs, offThreadRounds;
    static final long[] LOOP_NS = new long[3];
    static final long[] LOOPS = new long[3];
    static String lastLine;

    /** {@code FluidContainer} 的 private 欄位；查找的 checked 例外留在巢狀類別，主類別 static init 不做反射（失敗時七個掛點不會拋 NoClassDefFoundError）。 */
    static final class Fields {
        static final VarHandle CACHE = find("cacheInvalidated", boolean.class);
        static final VarHandle LIST = find("fluids", ArrayList.class);
        static final boolean OK = CACHE != null && LIST != null;

        private static VarHandle find(String name, Class<?> type) {
            try {
                return MethodHandles.privateLookupIn(FluidContainer.class, MethodHandles.lookup()).findVarHandle(FluidContainer.class, name, type);
            } catch (ReflectiveOperationException | RuntimeException e) {
                return null;
            }
        }
    }

    /** 新成員：原版在 {@code entities.add}、{@code bits.set} 之後才呼叫。停用或 off 後靠第一行擋（原版 removeListener 移不掉）。 */
    static final class Listener implements IBucketListener {
        @Override
        public void onBucketEntityAdded(EntityBucket bucket, GameEntity e) {
            if (!recording) {
                return;
            }
            try {
                if (Thread.currentThread() != GameServer.mainThread) {
                    offThread = true;
                    return;
                }
                // 位置提示：剛 add 在原陣列尾端；提示錯了 pick 驗不過會自己 indexOf
                ImmutableArray<GameEntity> all = bucket == hooked ? hookedAll : null;
                admit(e, all != null ? all.size() - 1 : -1);
                bucketAdds++;
            } catch (RuntimeException | LinkageError t) {
                fail("listener", t);
            }
        }

        @Override
        public void onBucketEntityRemoved(EntityBucket bucket, GameEntity e) {
        }
    }

    /** 交給原版迴圈的精簡陣列：原版每圈 {@code invokevirtual ImmutableArray.get}，這裡順手記下讀到第幾格。 */
    static final class View extends ImmutableArray<GameEntity> {
        View(Array<GameEntity> array) {
            super(array);
        }

        @Override
        public GameEntity get(int i) {
            cursor = i;
            return super.get(i);
        }
    }

    private MdcFluidDrySkip() {
    }

    static int parseMode(String raw) {
        if (raw == null) {
            return OBSERVE;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "0", "off" -> OFF;
            case "1", "on" -> ON;
            default -> OBSERVE;
        };
    }

    /** {@code updateSimulation} offset 19 的改道點：回傳型別同原版 {@code getEntities()}。 */
    public static ImmutableArray<GameEntity> entities(EntityBucket bucket) {
        ImmutableArray<GameEntity> all = MdcAnimalProbes.fluidEntities(bucket);
        if (MODE == OFF || !GameServer.server || Thread.currentThread() != GameServer.mainThread) {
            return all;
        }
        try {
            if (disabled) {
                idle();
                return all;
            }
            return select(bucket, all);
        } catch (RuntimeException | LinkageError t) {
            fail("exception", t);
            return all;
        }
    }

    /** 停用後：第一次進來時清掉殘留參照（入口處沒有迴圈在跑；背景執行緒停用時不碰這些），之後只計數與心跳。 */
    private static void idle() {
        endRound();
        if (!cleaned) {
            cleaned = true;
            recording = false;
            clearS();
            OUT.clear();
            hooked = null;
            hookedAll = null;
            KEYS = new long[0];
            PICK = new GameEntity[0];
        }
        rounds++;
        tickBeat();
    }

    /** 上一輪沒走到 afterLoop（原版迴圈拋例外）時計 aborted，並清掉上一輪的迴圈狀態。 */
    private static void endRound() {
        if (t0 != 0) {
            aborted++;
            t0 = 0;
        }
        shortLoop = false;
        curAll = null;
        cursor = -1;
        loopLookups = 0;
    }

    private static void tickBeat() {
        long ms = System.currentTimeMillis();
        if (lastBeat == 0) {
            lastBeat = ms;
        } else if (ms - lastBeat >= HEARTBEAT_MS) {
            lastBeat = ms;
            beat();
        }
    }

    private static ImmutableArray<GameEntity> select(EntityBucket bucket, ImmutableArray<GameEntity> all) {
        endRound();
        tickBeat();
        if (!Fields.OK) {
            disable("reflect");
            return all;
        }
        int n = all.size();
        rounds++;
        bucketSum += n;
        if (hooked != bucket) {
            bucket.addListener(0, LISTENER);
            hooked = bucket;
            index = bucket.getIndex();
            needRebuild = true;
            log("active mode=" + modeName() + " auditEvery=" + AUDIT_EVERY + " bucket=" + n);
        }
        hookedAll = all;
        float precip = ClimateManager.getInstance().getPrecipitationIntensity();
        boolean raining = precip > 0.0F;
        if (raining || offThread) {
            if (raining) {
                rain++;
            } else {
                dry++;
                offThreadRounds++;
            }
            return fullRound(all, true, raining ? RAIN : DRY);
        }
        dry++;
        if (settle) {
            settle = false;
            return begin(all, DRY);
        }
        if (backoff > 0) {
            backoff--;
            return begin(all, DRY);
        }
        if (needRebuild) {
            clearS();
            if (!startRecording()) {
                // 背景執行緒已停用：不再記錄
                return all;
            }
            scan(all, false);
            needRebuild = false;
            rebuilds++;
        } else if (++auditRound % AUDIT_EVERY == 0) {
            audits++;
            int miss = scan(all, true);
            if (miss > 0 && auditMiss(miss, n)) {
                return all;
            }
        }
        long s0 = System.nanoTime();
        int active = pick(all, n);
        long now = System.nanoTime();
        selects++;
        selectNs += now - s0;
        if (active < 0 || active * 2 > n) {
            bigRounds++;
            backoff = BACKOFF_ROUNDS;
            // 先把旗標轉成「回原陣列、等重建」：之後取樣、組字串或記錄拋 Error 外拋，退避結束仍會清 S 全掃重建
            recording = false;
            needRebuild = true;
            OUT.clear();
            String big = null;
            if (bigLogged < BIG_LOG_MAX) {
                // 冷路徑：清 S 之前留下「S 裡是誰」（重找過多時 S 只 prune 了一部分，active 改報 S 的件數）
                bigLogged++;
                big = "BIG active=" + (active < 0 ? S.size() : active) + " bucket=" + n + " cause=" + (active < 0 ? "reloc" : "half")
                        + composition(" dirty=", " petrol=", " top=");
            }
            clearS();
            if (big != null) {
                // 開始計時之前記錄：寫記錄的時間不算進迴圈耗時；記錄鏈拋 Error 外拋時 t0 仍是 0，下一輪不誤計 aborted
                log(big);
            }
            return begin(all, DRY);
        }
        shortRounds++;
        activeSum += active;
        activeMax = Math.max(activeMax, active);
        skippedSum += n - active;
        roundKind = SHORT;
        t0 = now;
        if (MODE == ON) {
            curAll = all;
            shortLoop = true;
            return OUT_VIEW;
        }
        OUT.clear();
        return all;
    }

    /** 稽核找到漏記：計數；on 時停用（只有贏得停用的呼叫印 DISABLED，背景執行緒先停用時只記 MISMATCH）。回傳是否停用。 */
    static boolean auditMiss(int miss, int n) {
        mismatches += miss;
        if (MODE != ON) {
            logMismatch(miss, n);
            return false;
        }
        boolean won = stop("audit");
        logMismatch(miss, n);
        if (won) {
            log("DISABLED reason=audit");
        }
        return true;
    }

    /**
     * prune S（不再是成員或不再 keep）、驗每件記的位置（失效或不知道才 indexOf，計 relocs；找不到＝還不在原陣列，這輪不交、留在 S），
     * 依原陣列位置排序後填 OUT。回傳件數（過半時不排序、不填 OUT）；單輪重找超過 {@link #RELOC_CAP} 件時回 -1（呼叫端照過半處理，S 會清掉）。
     */
    private static int pick(ImmutableArray<GameEntity> all, int n) {
        OUT.clear();
        int m = 0;
        int rel = 0;
        // 走 keySet：JDK 的 IdentityHashMap entrySet 迭代每件配置一個 Entry
        for (Iterator<GameEntity> it = S.keySet().iterator(); it.hasNext(); ) {
            GameEntity e = it.next();
            if (!member(e) || !keep(e)) {
                it.remove();
                continue;
            }
            int[] pos = S.get(e);
            int p = pos[0];
            if (p < 0 || p >= n || all.get(p) != e) {
                if (++rel > RELOC_CAP) {
                    relocs += rel;
                    Arrays.fill(PICK, 0, m, null);
                    return -1;
                }
                p = all.indexOf(e, true);
                pos[0] = p;
                if (p < 0) {
                    continue;
                }
            }
            if (m == KEYS.length) {
                KEYS = Arrays.copyOf(KEYS, Math.max(64, m * 2));
                PICK = Arrays.copyOf(PICK, KEYS.length);
            }
            PICK[m] = e;
            KEYS[m] = (long) p << 32 | m;
            m++;
        }
        relocs += rel;
        if (m * 2 > n) {
            // 呼叫端照過半處理、回原陣列：不必排序與填 OUT
            Arrays.fill(PICK, 0, m, null);
            return m;
        }
        Arrays.sort(KEYS, 0, m);
        for (int k = 0; k < m; k++) {
            OUT.add(PICK[(int) KEYS[k]]);
        }
        Arrays.fill(PICK, 0, m, null);
        return m;
    }

    private static ImmutableArray<GameEntity> begin(ImmutableArray<GameEntity> all, int kind) {
        roundKind = kind;
        t0 = System.nanoTime();
        return all;
    }

    /** 整輪交原陣列並停止記錄，之後重建；{@code settleNext}（降水／背景事件）時重建前再照原版跑一輪。 */
    private static ImmutableArray<GameEntity> fullRound(ImmutableArray<GameEntity> all, boolean settleNext, int kind) {
        if (settleNext) {
            offThread = false;
            settle = true;
        }
        recording = false;
        clearS();
        OUT.clear();
        needRebuild = true;
        return begin(all, kind);
    }

    /** IdentityHashMap.clear 不論 size 都清整張表：空的時候不呼叫。 */
    private static void clearS() {
        if (!S.isEmpty()) {
            S.clear();
        }
    }

    private static void logMismatch(int miss, int n) {
        if (!mismatchLogged) {
            mismatchLogged = true;
            log("MISMATCH mode=" + modeName() + " misses=" + miss + " round=" + auditRound + " bucket=" + n);
        }
    }

    /** 把成員中 keep 的補進 S 並記下位置；回傳原本不在 S 的件數（稽核用）。 */
    private static int scan(ImmutableArray<GameEntity> all, boolean audit) {
        long s0 = System.nanoTime();
        int miss = 0;
        for (int i = 0, n = all.size(); i < n; i++) {
            GameEntity e = all.get(i);
            if (keep(e)) {
                int[] pos = S.get(e);
                if (pos == null) {
                    S.put(e, new int[]{i});
                    if (audit) {
                        miss++;
                    }
                } else {
                    pos[0] = i;
                }
            }
        }
        scanNs += System.nanoTime() - s0;
        scans++;
        return miss;
    }

    /**
     * 主執行緒把 e 記進 S（{@code hint}＝位置提示，-1＝不知道；pick 會驗）。原版迴圈進行中新記進來的計 loopAdds；
     * on 的短路徑輪再照原版順序決定要不要切回原陣列後綴。已在 S（先經 addComponent／touch 登記、位置未知）時只補上提示。
     */
    static void admit(GameEntity e, int hint) {
        int[] pos = S.get(e);
        if (pos != null) {
            if (pos[0] < 0 && hint >= 0) {
                pos[0] = hint;
            }
            return;
        }
        S.put(e, new int[]{hint});
        if (t0 == 0) {
            return;
        }
        loopAdds++;
        if (shortLoop) {
            follow(e);
        }
    }

    /**
     * on 的短路徑迴圈中，S 外的 e 新進 S。原版當幀會不會再輪到它，看它在原陣列是否排在目前這件之後：會，就把 OUT 還沒讀的部分
     * 換成原陣列從目前這件之後的整段（{@link #cut}），之後迴圈逐件就是原版；不會就不動（原版當幀也不會再處理它）。
     * 查位置的次數超過 {@link #LOOP_LOOKUP_CAP} 就不查直接切（切了也與原版等價）。查到的位置只用來決定這次切不切、不寫回 S，
     * 下一輪 on 與 observe 要重找的件數才一樣。目前這件已不在原陣列（迴圈中 bucket 被增刪、或拋例外後被移出）時，這一輪不再跟。
     */
    private static void follow(GameEntity e) {
        ImmutableArray<GameEntity> all = curAll;
        int c = cursor;
        int pc = -1;
        if (c >= 0) {
            if (c >= OUT.size) {
                return;
            }
            GameEntity cur = OUT.get(c);
            pc = (int) (KEYS[c] >>> 32);
            if (pc >= all.size() || all.get(pc) != cur) {
                pc = all.indexOf(cur, true);
                if (pc < 0) {
                    shortLoop = false;
                    return;
                }
            }
        }
        if (++loopLookups <= LOOP_LOOKUP_CAP && all.indexOf(e, true) <= pc) {
            return;
        }
        cut(all, c, pc);
    }

    /** OUT 截到目前這件（含），接上原陣列 {@code pc+1} 起的整段；本輪之後的新進 S 只計數。 */
    private static void cut(ImmutableArray<GameEntity> all, int c, int pc) {
        OUT.truncate(c + 1);
        for (int i = pc + 1, n = all.size(); i < n; i++) {
            OUT.add(all.get(i));
        }
        shortLoop = false;
        cuts++;
    }

    static boolean member(GameEntity e) {
        return e.hasComponents() && e.getBucketBits().get(index);
    }

    /** 保守版：快取髒，或任一 instance 是 Petrol（不照抄原版 isEmpty／primary，那兩個會重算快取）。 */
    static boolean keep(GameEntity e) {
        FluidContainer fc = e.getFluidContainer();
        if (fc == null) {
            return false;
        }
        return (boolean) Fields.CACHE.get(fc) || hasPetrol(fc);
    }

    private static boolean hasPetrol(FluidContainer fc) {
        ArrayList<?> list = (ArrayList<?>) Fields.LIST.get(fc);
        for (int i = 0, n = list.size(); i < n; i++) {
            Fluid f = list.get(i) instanceof FluidInstance fi ? fi.getFluid() : null;
            if (f != null && "Petrol".equals(f.getFluidTypeString())) {
                return true;
            }
        }
        return false;
    }

    /**
     * S 的組成（冷路徑：BIG 行與心跳）：只因髒（不含 Petrol）的件數、含 Petrol 的件數、entity 類別件數前 3 名（{@code 類別:件數,…}，空時 {@code -}）。
     * 只讀 {@link Fields}，不呼叫會重算快取的方法。這是診斷，不是選擇器：讀取失敗（例如另一個執行緒正在改那個容器的流體清單，
     * size 與 get 對不上）只把這一筆記成 {@code ?} 並計 anomalies，不停用；同樣的失敗落在 scan／pick 才照舊永久停用。Error 照常外拋。
     */
    static String composition(String dirtyKey, String petrolKey, String topKey) {
        try {
            return compose(dirtyKey, petrolKey, topKey);
        } catch (RuntimeException | LinkageError t) {
            anomalies++;
            return dirtyKey + "?" + petrolKey + "?" + topKey + "?";
        }
    }

    private static String compose(String dirtyKey, String petrolKey, String topKey) {
        int dirtyOnly = 0;
        int petrol = 0;
        HashMap<String, int[]> byClass = new HashMap<>();
        for (GameEntity e : S.keySet()) {
            FluidContainer fc = e.getFluidContainer();
            if (fc != null && Fields.OK) {
                if (hasPetrol(fc)) {
                    petrol++;
                } else if ((boolean) Fields.CACHE.get(fc)) {
                    dirtyOnly++;
                }
            }
            String name = e.getClass().getSimpleName();
            String key = name.isEmpty() ? e.getClass().getName() : name;
            int[] c = byClass.get(key);
            if (c == null) {
                byClass.put(key, c = new int[1]);
            }
            c[0]++;
        }
        StringBuilder top = new StringBuilder();
        for (int k = 0; k < 3 && !byClass.isEmpty(); k++) {
            String best = null;
            int bestN = 0;
            for (Map.Entry<String, int[]> en : byClass.entrySet()) {
                int c = en.getValue()[0];
                if (c > bestN || c == bestN && en.getKey().compareTo(best) < 0) {
                    best = en.getKey();
                    bestN = c;
                }
            }
            top.append(k == 0 ? "" : ",").append(best).append(':').append(bestN);
            byClass.remove(best);
        }
        return dirtyKey + dirtyOnly + petrolKey + petrol + topKey + (top.length() == 0 ? "-" : top);
    }

    /** {@code FluidContainer} 七個 mutator 的方法頭（比 putfield 早、範圍大：只多不少，多的下一輪 prune 掉）。 */
    public static void touch(FluidContainer fc) {
        if (!recording) {
            return;
        }
        try {
            GameEntity e = fc.getGameEntity();
            if (e == null) {
                return;
            }
            if (Thread.currentThread() != GameServer.mainThread) {
                if (e.isValidEngineEntity()) {
                    offThread = true;
                }
                return;
            }
            if (member(e)) {
                admit(e, -1);
                touches++;
            }
        } catch (RuntimeException | LinkageError t) {
            fail("touch", t);
        }
    }

    /** {@code GameEntity.addComponent} 方法頭：Engine.processing 期間替換容器時 bucket 事件會被合併，listener 收不到。 */
    public static void onAddComponent(GameEntity e, Component c) {
        if (!recording || !(c instanceof FluidContainer)) {
            return;
        }
        try {
            if (Thread.currentThread() != GameServer.mainThread) {
                if (e.isValidEngineEntity()) {
                    offThread = true;
                }
                return;
            }
            admit(e, -1);
            compAdds++;
        } catch (RuntimeException | LinkageError t) {
            fail("addComponent", t);
        }
    }

    /** {@code updateSimulation} 每個 RETURN 前：迴圈耗時入分桶。offset 6 的客戶端 return 在入口之前，此時 t0==0。 */
    public static void afterLoop(FluidContainerUpdateSystem system) {
        if (t0 == 0) {
            return;
        }
        LOOP_NS[roundKind] += System.nanoTime() - t0;
        LOOPS[roundKind]++;
        t0 = 0;
        shortLoop = false;
        curAll = null;
        cursor = -1;
    }

    /** 先停用再記錄；已停用就什麼都不做（不重複記、不蓋原因）。 */
    static void disable(String reason) {
        if (stop(reason)) {
            log("DISABLED reason=" + reason);
        }
    }

    /** helper 自己的例外：先停用，再記例外的 toString 與第一個 stack frame（組訊息失敗只計 anomalies）。 */
    static void fail(String where, Throwable t) {
        if (!stop(where + " " + t.getClass().getName())) {
            return;
        }
        String detail;
        try {
            StackTraceElement[] st = t.getStackTrace();
            detail = st.length > 0 ? t + " at " + st[0] : String.valueOf(t);
        } catch (RuntimeException | LinkageError e) {
            anomalies++;
            detail = t.getClass().getName();
        }
        log("DISABLED reason=" + where + " " + detail);
    }

    /**
     * 本次啟動永久回原版；回傳是否由這次呼叫停用（同時多個呼叫只有一個贏，原因先寫好才發布 disabled，之後才關記錄；
     * 與 {@link #startRecording} 同一把鎖，重建輪不會在停用途中把記錄打開）。
     * 不動 S、OUT：背景執行緒可能進來，原版迴圈也可能正在讀 OUT（每圈重讀 size）；由停用後第一個主執行緒入口（{@link #idle}）清。
     */
    private static synchronized boolean stop(String reason) {
        if (disabled) {
            return false;
        }
        disabledReason = reason.replace(' ', '_');
        disabled = true;
        recording = false;
        return true;
    }

    /** 重建輪開記錄：已停用就不開（只鎖旗標轉換，不鎖掃描）。 */
    private static synchronized boolean startRecording() {
        if (disabled) {
            return false;
        }
        recording = true;
        return true;
    }

    private static void beat() {
        // 先取樣：取樣失敗會加 anomalies，同一行就要印出加過的值
        String comp = composition(" sDirty=", " sPetrol=", " sTop=");
        String line = "beat mode=" + modeName() + " rounds=" + rounds + " dry=" + dry + " rain=" + rain + " short=" + shortRounds
                + " bucketAvg=" + avg(bucketSum, rounds) + " activeAvg=" + avg(activeSum, shortRounds) + " activeMax=" + activeMax
                + " skippedAvg=" + avg(skippedSum, shortRounds) + " loopUsAvg=" + us(LOOP_NS[SHORT], LOOPS[SHORT]) + "/"
                + us(LOOP_NS[DRY], LOOPS[DRY]) + "/" + us(LOOP_NS[RAIN], LOOPS[RAIN]) + " selectUsAvg=" + us(selectNs, selects)
                + " scanUsAvg=" + us(scanNs, scans) + " rebuilds=" + rebuilds + " bigRounds=" + bigRounds + " audits=" + audits
                + " mismatches=" + mismatches + " touches=" + touches + " compAdds=" + compAdds + " bucketAdds=" + bucketAdds
                + " loopAdds=" + loopAdds + " cuts=" + cuts + " relocs=" + relocs + " offThread=" + offThreadRounds + " aborted=" + aborted
                + " disabled=" + (disabled ? disabledReason : "no") + " reflect=" + (Fields.OK ? "ok" : "n/a") + " anomalies=" + anomalies
                + comp;
        clearWindow();
        lastLine = line;
        log(line);
    }

    private static void clearWindow() {
        rounds = dry = rain = shortRounds = bucketSum = activeSum = activeMax = skippedSum = selects = selectNs = scanNs = scans = 0;
        rebuilds = bigRounds = audits = touches = compAdds = bucketAdds = loopAdds = cuts = relocs = offThreadRounds = 0;
        for (int i = 0; i < LOOPS.length; i++) {
            LOOP_NS[i] = LOOPS[i] = 0;
        }
    }

    private static long avg(long sum, long n) {
        return n == 0 ? 0 : sum / n;
    }

    private static String us(long ns, long n) {
        return n == 0 ? "0" : String.format(Locale.ROOT, "%.1f", ns / 1000.0 / n);
    }

    static String modeName() {
        return MODE == OFF ? "off" : MODE == ON ? "on" : "observe";
    }

    /** 記錄不外拋：日誌鏈的 RuntimeException／LinkageError 只記 anomalies；Error 照常外拋。 */
    private static void log(String s) {
        lastLine = s;
        try {
            DebugLog.log(TAG + s);
        } catch (RuntimeException | LinkageError ignored) {
            anomalies++;
        }
    }

    /** 測試用：下一輪就印心跳。 */
    static void armBeatForTest() {
        lastBeat = System.currentTimeMillis() - HEARTBEAT_MS;
    }

    /** 測試用：回到剛啟動的狀態（換新 bucket 時重新掛 listener）。 */
    static void resetForTest() {
        recording = offThread = disabled = settle = mismatchLogged = shortLoop = cleaned = false;
        bigLogged = 0;
        disabledReason = "no";
        needRebuild = true;
        hooked = null;
        hookedAll = null;
        curAll = null;
        cursor = -1;
        loopLookups = 0;
        backoff = 0;
        S.clear();
        OUT.clear();
        KEYS = new long[64];
        PICK = new GameEntity[64];
        t0 = auditRound = lastBeat = 0;
        mismatches = aborted = anomalies = 0;
        clearWindow();
    }
}
