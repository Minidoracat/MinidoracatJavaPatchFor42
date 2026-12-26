package zombie.mdc;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Arrays;
import java.util.Locale;

import zombie.GameTime;
import zombie.MovingObjectUpdateScheduler;
import zombie.MovingObjectUpdateSchedulerUpdateBucket;
import zombie.UpdateSchedulerSimulationLevel;
import zombie.ai.states.animals.AnimalIdleState;
import zombie.characters.IsoPlayer;
import zombie.characters.animals.AnimalDefinitions;
import zombie.characters.animals.IsoAnimal;
import zombie.characters.animals.behavior.BaseAnimalBehavior;
import zombie.characters.animals.datas.AnimalData;
import zombie.debug.DebugLog;
import zombie.iso.IsoWorld;
import zombie.iso.SpriteDetails.IsoFlagType;
import zombie.network.GameServer;
import zombie.vehicles.BaseVehicle;

/**
 * W138 遠處沒在動的動物每 4 幀更新一次（2026-12-26；docs/patches.md 2eu）。
 *
 * <p><b>做法</b>：原版單機就有「遠處的東西隔幾幀更新一次」的 QUARTER 桶（4 幀跑一次，那一次的 {@code perObjectMultiplier}＝4，照時間算的
 * 計時器自動補足），伺服器一律用每幀的 FULL 桶。{@code IdleVehicleThrottle.add} 的動物分支轉到 {@link #add}，由這裡決定放哪個桶。
 *
 * <p><b>一組 4 幀</b>：QUARTER 桶在 {@code frame % 4 == id % 4} 那一幀跑。只在它的下一幀（一組的第一幀）做完整判斷：符合就整組放 QUARTER，
 * 前 3 幀不跑、第 4 幀跑一次 ×4；不符合就整組照原版。第一幀要上一幀剛更新過（{@code ECSEntity.getFrameNo()}）才算，之後每一幀都要接著
 * 上一幀放 QUARTER（{@link #seats}），所以 ×4 恰好涵蓋上次更新以後的 4 幀；剛載入、剛從車上或雞舍放下的動物先照原版更新到下一組。
 * 中途每幀只看「要立刻醒來」的條件（{@link #busy}），成立就從那一幀起照原版，已經略過的 1–3 幀不補。
 *
 * <p><b>結果和每幀更新一樣的理由</b>：飢渴、健康、奶、毛、蛋、懷孕天數、年齡、成長、死亡都在換小時那一次算，換小時前後不降頻；
 * 會到期的計時器（找吃喝、閒晃、坐下起身、畜牧區檢查）快到期的那一組不降頻，到期那一次照原版的倍率算；照次數擲骰的兩件事，流產（壓力高的
 * 懷孕動物）不降頻，待機小動作由 {@link #idleEmoteChance} 補機率；看殭屍與玩家的次數由 W18 {@code AnimalLosGate} 照涵蓋的幀數補。
 *
 * <p><b>模式</b>（{@code -Dmdc.farAnimalThrottle}，需重啟）：{@code 2|observe}（預設，未知值也是）照原版跑，只記有幾隻符合、少更新幾成、
 * 其他的為什麼不行；{@code 1|on} 降頻；{@code 0|off} 原版。心跳每 5 分鐘一行。判斷出錯就本次啟動永久回原版。只在主執行緒讀寫。
 */
public final class FarAnimalThrottle {

    static final int OFF = 0, ON = 1, OBSERVE = 2;
    static final String RAW = System.getProperty("mdc.farAnimalThrottle");
    static final int MODE = parseMode(RAW);
    /** 離每個玩家都超過這麼多格才降頻；野生動物的警戒距離更遠時用警戒距離。 */
    static final float RADIUS = 20F;
    /** 流產門檻是 80，每次更新擲一次；留 5 點，途中升高也來得及先回到每幀。 */
    static final float PREG_STRESS = 75F;
    /** 一組跑一次的倍率超過這個值就照原版：原版在 40、50、60 以上會換算法（當成快轉）。 */
    static final float MAX_GROUP_MULTIPLIER = 40F;

    private static final int NEAR = 0, MOVING = 1, ACTING = 2, ALERT = 3, HURT = 4, PREGNANT = 5, HOUR = 6, TIMER = 7;
    private static final String[] WHY = {"near", "moving", "acting", "alert", "hurt", "pregnant", "hour", "timer"};
    private static final long HEARTBEAT_MS = 300_000L;
    private static final String TAG = "[MinidoracatJavaPatch][FarAnimalThrottle] ";

    private static boolean disabled, started;
    private static MovingObjectUpdateSchedulerUpdateBucket quarter;
    private static long curFrame = Long.MIN_VALUE, lastBeat;
    private static VarHandle zoneCheckTimer, vehicleToTest;
    /** 這一組上次放 QUARTER 的是誰、在第幾幀（{@link #seat}）。兩隻剛好用同一格時，先寫的那隻這一組照原版。 */
    private static final long[] seats = new long[1 << 16];
    private static int worldFrame;
    private static boolean fullFrame;      // 快轉或這一幀的倍率太大，全部照原版
    private static float timerMargin;      // 計時器剩這麼多以下，這一組可能到期
    private static boolean hourSoon;       // 這一組可能換小時
    private static int hour;
    private static long sitDue;            // 坐下、起身的時間在這之前，這一組可能到期（遊戲秒）
    private static float[] px = new float[64], py = new float[64];
    private static int players;

    private static long frames, fullFrames, visits, groups, eligible, skipped, woken, anomalies;
    private static final long[] reasons = new long[WHY.length];
    static String lastBeatLine;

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

    /** 動物這一幀放進哪個桶；{@code full} 是原版要放的那個。 */
    static void add(MovingObjectUpdateSchedulerUpdateBucket full, IsoAnimal a) {
        MovingObjectUpdateSchedulerUpdateBucket to = full;
        if (MODE != OFF && !disabled && GameServer.server) {
            try {
                if (decide(a)) {
                    to = quarter;
                }
            } catch (RuntimeException | LinkageError e) {
                anomalies++;
                disabled = true;
                log("判斷出錯，本次啟動照原版每幀更新：" + e);
            }
        }
        to.add(a);
    }

    /** true＝這一幀放 QUARTER 桶。 */
    private static boolean decide(IsoAnimal a) {
        long frame = MovingObjectUpdateScheduler.instance.getFrameCounter();
        if (frame != curFrame) {
            newFrame(frame);
        }
        visits++;
        if (fullFrame) {
            return false;
        }
        int id = a.getID();
        int phase = (int) (frame - id) & 3;
        if (phase != 1) {
            if (MODE != ON || seats[id & 0xFFFF] != seat(id, frame - 1)) {
                return false;
            }
            if (busy(a) >= 0) {
                woken++;
                return false;   // 接不起來了，這一組剩下的幀也照原版
            }
            seats[id & 0xFFFF] = seat(id, frame);
            if (phase != 0) {
                skipped++;
            }
            return true;
        }
        if (worldFrame - a.getFrameNo() != 1) {
            return false;   // 剛回到世界，先照原版更新
        }
        groups++;
        int why = busy(a);
        if (why < 0) {
            why = soon(a);
        }
        if (why >= 0) {
            reasons[why]++;
            return false;
        }
        eligible++;
        if (MODE != ON) {
            return false;
        }
        seats[id & 0xFFFF] = seat(id, frame);
        skipped++;
        return true;
    }

    private static long seat(int id, long frame) {
        return (long) id << 32 | frame & 0xFFFFFFFFL;
    }

    /** 要立刻回到每幀更新的原因；沒有回 -1。一組的第一幀與中途每一幀都看。 */
    private static int busy(IsoAnimal a) {
        float r = a.isWild() ? Math.max(RADIUS, a.adef.spottingDist) : RADIUS;
        float x = a.getX(), y = a.getY(), r2 = r * r;
        for (int i = 0; i < players; i++) {
            float dx = px[i] - x, dy = py[i] - y;
            if (dx * dx + dy * dy <= r2) {
                return NEAR;
            }
        }
        BaseAnimalBehavior b = a.getBehavior();
        AnimalData d = a.getData();
        if (b == null || d == null || a.fromMeta || a.getCurrentSquare() == null || a.isOnHook() || a.getVehicle() != null || a.hutch != null
                || a.heldBy != null || a.luredBy != null || d.getAttachedPlayer() != null
                || b.isDoingBehavior || b.blockMovement || d.eatingGrass || a.eatFromTrough != null || a.eatFromGround != null
                || a.drinkFromTrough != null || a.drinkFromRiver != null || a.drinkFromPuddle != null) {
            return ACTING;
        }
        if (a.getCurrentState() != AnimalIdleState.instance() || a.getPath2() != null || a.getFallTime() > 0F) {
            return MOVING;
        }
        if (a.isAlerted() || a.spottedChr != null || a.getLastSoundRespondedTo() != null
                || a.fightingOpponent != null || a.atkTarget != null || a.thumpTarget != null || a.getLastTargettedBy() != null) {
            return ALERT;
        }
        // 被打過（原版過 18 遊戲分鐘左右才清 attackedBy）、站在火上、車子正要撞上；餓或老扣的血不算，那是換小時才算的
        if (a.isDead() || a.isOnFire() || a.getCurrentSquare().has(IsoFlagType.burning) || (BaseVehicle) vehicleToTest.get((IsoPlayer) a) != null
                || a.getAttackedBy() != null || a.hasHitReaction() || b.isWildAndHurt()) {
            return HURT;
        }
        if (d.pregnant && a.stressLevel > PREG_STRESS) {
            return PREGNANT;
        }
        return d.lastHourCheck != hour ? HOUR : -1;
    }

    /** 這一組裡會發生事情的原因（只在一組的第一幀看）；沒有回 -1。 */
    private static int soon(IsoAnimal a) {
        if (hourSoon) {
            return HOUR;
        }
        // 上一次更新有移動（被別的動物推開也算）；重疊時每次只推八分之一，差一點點也是在動
        if (a.getX() != a.getLastX() || a.getY() != a.getLastY() || a.getZ() != a.getLastZ()
                || a.getVariableBoolean("bMoving") || a.getVariableBoolean("bPathfind")) {
            return MOVING;
        }
        String idle = a.getVariableString("idleAction");
        boolean sitting = "sit".equals(idle);
        if (!sitting && idle != null && !idle.isEmpty()) {
            return ACTING;   // 待機小動作播完的動畫事件
        }
        String sit = a.getVariableString("sittingAnim");
        if (sit != null && !sit.isEmpty()) {
            return ACTING;
        }
        BaseAnimalBehavior b = a.getBehavior();
        // 餓或渴時原版把 behaviorCheckTimer 壓到 150，比 timerMargin 的上限 60 大，不會提早到期。坐著時閒晃計時器會一直往負數走、不會觸發
        if (b.behaviorCheckTimer <= timerMargin || !sitting && a.getStateEventDelayTimer() <= timerMargin || (float) zoneCheckTimer.get(a) <= timerMargin
                || b.sitInTime > 0 && b.sitInTime <= sitDue || b.sitOutTime > 0 && b.sitOutTime <= sitDue) {
            return TIMER;
        }
        return -1;
    }

    /**
     * {@code BaseAnimalBehavior.wanderIdle()} 兩次讀待機小動作機率（每次更新擲一次 1/n）。合併 4 幀的那次用 n/4，次數與每幀擲時相同。
     */
    public static int idleEmoteChance(AnimalDefinitions def) {
        int n = def.idleEmoteChance;
        if (MODE != ON || !GameServer.server) {
            return n;
        }
        float covered = GameTime.getInstance().perObjectMultiplier;
        return covered > 1F ? Math.max(1, Math.round(n / covered)) : n;
    }

    private static void lookUp() {
        try {
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            zoneCheckTimer = MethodHandles.privateLookupIn(IsoAnimal.class, lookup).findVarHandle(IsoAnimal.class, "zoneCheckTimer", float.class);
            vehicleToTest = MethodHandles.privateLookupIn(IsoPlayer.class, lookup)
                    .findVarHandle(IsoPlayer.class, "vehicle4testCollision", BaseVehicle.class);
            quarter = ((MovingObjectUpdateSchedulerUpdateBucket[]) MethodHandles.privateLookupIn(MovingObjectUpdateScheduler.class, lookup)
                    .findVarHandle(MovingObjectUpdateScheduler.class, "simulationLevels", MovingObjectUpdateSchedulerUpdateBucket[].class)
                    .get(MovingObjectUpdateScheduler.instance))[UpdateSchedulerSimulationLevel.QUARTER.getUpdateOrderIndex()];
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void newFrame(long frame) {
        curFrame = frame;
        if (quarter == null) {
            lookUp();
        }
        worldFrame = IsoWorld.instance.getFrameNo();
        GameTime gt = GameTime.getInstance();
        float m = gt.getMultiplier();
        fullFrame = GameServer.fastForward || !(m * 4F <= MAX_GROUP_MULTIPLIER);
        // 一組扣 4 幀，幀率變動留一半裕度
        timerMargin = m * 6F;
        float hours = timerMargin / gt.getMinutesPerDay() / 120F;   // 6 幀走多少遊戲小時（GameTime.update 的算式）
        float time = gt.getTimeOfDay();
        hourSoon = 1F - (time - (int) time) <= hours;
        hour = gt.getHour();
        sitDue = gt.getCalender().getTimeInMillis() / 1000L + 60L + (long) (hours * 3600F);   // 日曆一次跳一分鐘
        players = 0;
        for (IsoPlayer p : GameServer.IDToPlayerMap.values()) {
            if (players == px.length) {
                px = Arrays.copyOf(px, players * 2);
                py = Arrays.copyOf(py, players * 2);
            }
            px[players] = p.getX();
            py[players++] = p.getY();
        }
        frames++;
        if (fullFrame) {
            fullFrames++;
        }
        long now = System.currentTimeMillis();
        if (!started) {
            started = true;
            lastBeat = now;
            log("首次生效 mode=" + (MODE == ON ? "on" : "observe") + " raw=" + RAW
                    + "（-Dmdc.farAnimalThrottle=0|off 原版、2|observe 照原版只記錄、1|on 離所有玩家 20 格外又沒在動的動物每 4 幀更新一次；心跳每 5 分鐘一行）");
        } else if (now - lastBeat >= HEARTBEAT_MS) {
            lastBeat = now;
            beat();
        }
    }

    /** animals＝平均隻數；eligible＝一組開始時符合的比例；saved＝少更新的比例（observe 是假設 on 時的上限：符合的每組少 3 次）。 */
    private static void beat() {
        StringBuilder s = new StringBuilder(200).append("beat mode=").append(MODE == ON ? "on" : "observe")
                .append(" frames=").append(frames).append(" fullFrames=").append(fullFrames)
                .append(" animals=").append(frames == 0 ? 0 : visits / frames)
                .append(" eligible=").append(pct(eligible, groups))
                .append(" saved=").append(pct(MODE == ON ? skipped : eligible * 3, visits))
                .append(" woken=").append(woken).append(" |");
        for (int i = 0; i < WHY.length; i++) {
            s.append(' ').append(WHY[i]).append('=').append(pct(reasons[i], groups));
        }
        lastBeatLine = s.append(" | anomalies=").append(anomalies).toString();
        frames = fullFrames = visits = groups = eligible = skipped = woken = 0;
        Arrays.fill(reasons, 0);
        log(lastBeatLine);
    }

    private static String pct(long part, long whole) {
        return whole == 0 ? "0%" : String.format(Locale.ROOT, "%.1f%%", part * 100.0 / whole);
    }

    private static void log(String s) {
        try {
            DebugLog.log(TAG + s);
        } catch (RuntimeException | LinkageError ignored) {
            anomalies++;
        }
    }

    static void beatNextFrameForTest() { lastBeat = System.currentTimeMillis() - HEARTBEAT_MS; }
    static boolean disabledForTest() { return disabled; }
    static long skippedForTest() { return skipped; }
    static long eligibleForTest() { return eligible; }
    static long wokenForTest() { return woken; }
    static long reasonForTest(String why) { return reasons[Arrays.asList(WHY).indexOf(why)]; }

    private FarAnimalThrottle() {}
}
