package zombie.mdc;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import zombie.GameTime;
import zombie.MovingObjectUpdateScheduler;
import zombie.ZomboidFileSystem;
import zombie.ai.State;
import zombie.ai.states.animals.AnimalIdleState;
import zombie.ai.states.animals.AnimalWalkState;
import zombie.characters.CharacterStat;
import zombie.characters.IsoGameCharacter;
import zombie.characters.IsoPlayer;
import zombie.characters.IsoZombie;
import zombie.characters.Stats;
import zombie.characters.animals.AnimalDefinitions;
import zombie.characters.animals.IsoAnimal;
import zombie.characters.animals.behavior.BaseAnimalBehavior;
import zombie.characters.animals.datas.AnimalData;
import zombie.characters.component.FrameKeeperComponent;
import zombie.core.properties.PropertyContainer;
import zombie.debug.DebugLog;
import zombie.debug.DebugType;
import zombie.debug.LogSeverity;
import zombie.iso.IsoCell;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoMovingObject;
import zombie.iso.IsoObject;
import zombie.iso.IsoWorld;
import zombie.iso.SpriteDetails.IsoFlagType;
import zombie.iso.objects.IsoFeedingTrough;
import zombie.iso.objects.IsoHutch;
import zombie.network.GameServer;
import zombie.pathfind.Path;
import zombie.vehicles.BaseVehicle;

/**
 * W138 遠處沒在動的動物每 4 幀更新一次。argv：{@code on}、{@code observe}（出貨組態）、{@code off}、{@code vanilla}（classpath 不放 dist/java）、
 * {@code throw}（on，判斷拋例外）、{@code logthrow}（on，日誌一寫就拋例外）。
 *
 * <p>真的：{@code MovingObjectUpdateScheduler} 的 {@code startFrame}／{@code update}／{@code postupdate}、FULL 與 QUARTER 桶、
 * {@code GameTime.getMultiplier}、{@code frameStep} 的幀序號。替身動物的 {@code update} 只做原版的倒數與「上次位置」，記下每次更新的倍率。
 * 到期的幀另有一份每幀倒數的影本對照。
 */
public final class FarAnimalThrottleTest {
    private static final java.io.PrintStream OUT = System.out;
    private static final float FPS_12 = 5F;      // fpsMultiplier＝60/12，getMultiplier＝4
    private static int failed;
    private static boolean on;
    private static final java.util.LinkedHashSet<IsoMovingObject> objects = new java.util.LinkedHashSet<>();
    private static final IsoGridSquare SQUARE = square(), BURNING = square();
    private static IsoPlayer player;
    private static GameTime gt;

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        on = mode.equals("on") || mode.equals("logthrow");
        ZomboidFileSystem.instance.setCacheDir(Files.createTempDirectory("mdc-far").toString());
        DebugType.General.setLogSeverity(LogSeverity.All);
        ByteArrayOutputStream console = new ByteArrayOutputStream();
        DebugLog.getInstance().setStdOut(!mode.equals("logthrow") ? console : new OutputStream() {
            @Override
            public void write(int b) {
                throw new IllegalStateException("log");
            }
        });
        world();
        boolean vanilla = mode.equals("vanilla");
        boolean fromJar = MovingObjectUpdateScheduler.class.getProtectionDomain().getCodeSource().getLocation().getPath().endsWith(".jar");
        expect("排程器來自" + (vanilla ? "測試 jar（原版）" : " dist\\java（手術版）"), fromJar == vanilla);
        if (!vanilla) {
            expect("旗標與 argv 相符", FarAnimalThrottle.MODE == (on || mode.equals("throw") ? FarAnimalThrottle.ON
                    : mode.equals("off") ? FarAnimalThrottle.OFF : FarAnimalThrottle.OBSERVE));
            expect("旗標：null／2／observe／亂寫→observe，1／ON→on，0／off→off", FarAnimalThrottle.parseMode(null) == 2
                    && FarAnimalThrottle.parseMode("2") == 2 && FarAnimalThrottle.parseMode("observe") == 2 && FarAnimalThrottle.parseMode("x") == 2
                    && FarAnimalThrottle.parseMode("1") == 1 && FarAnimalThrottle.parseMode(" ON ") == 1
                    && FarAnimalThrottle.parseMode("0") == 0 && FarAnimalThrottle.parseMode("off") == 0);
        }
        if (mode.equals("throw")) {
            throwing();
        } else {
            steady();
            timersAndHours();
            if (!vanilla) {
                distances();
                excluded();
                wakesAtOnce();
                comesBack();
                fastClock();
                idleEmote();
                heartbeat(mode, console);
            }
        }
        if (failed > 0) {
            OUT.println("far-animal-throttle 失敗 " + failed + " 項 mode=" + mode);
            System.exit(1);
        }
        OUT.println("far-animal-throttle OK mode=" + mode);
        System.exit(0);
    }

    /** 8 隻靜止的動物跑 400 幀：on 每隻更新次數約四分之一、倍率加總恰好等於經過的幀數；其他組態每幀一次 ×1。 */
    private static void steady() throws Exception {
        List<Beast> herd = herd(8);
        run(400);
        for (Beast a : herd) {
            int since = (int) (a.lastRun - a.firstRun) + 1;
            expect("靜止 400 幀，編號 " + (a.getID() & 3) + "：第一幀就更新，共 " + a.runs + " 次，倍率加總 " + a.weight + "＝涵蓋的 " + since + " 幀",
                    a.firstRun == now() - 399 && a.weight == since && since > 396 && (on ? a.runs <= 107 : a.runs == 400));
            expect("update 與 postupdate 的倍率相同、次數相同", a.posts == a.runs && a.postWeight == a.weight);
        }
        objects.clear();
    }

    /** 計時器、換小時：到期的幀和每幀更新時完全相同，那一次都是原版的倍率；換小時那一幀每隻都有更新；總扣量不變。 */
    private static void timersAndHours() throws Exception {
        List<Beast> herd = herd(8);
        for (Beast a : herd) {
            a.shadow = new Timers(100 + 37 * (a.getID() & 7), 60 + 41 * (a.getID() & 7));
            a.own.behaviorCheckTimer = a.shadow.behavior;
            a.setStateEventDelayTimer(a.shadow.delay);
            a.timers = new Timers(0F, 0F);
        }
        gt.setTimeOfDay(9.99F);
        int hours = 0;
        int lastHour = gt.getHour();
        boolean everyHour = true;
        for (int i = 0; i < 4000; i++) {
            tickClock();
            frame();
            for (Beast a : herd) {
                a.shadow.tick();
            }
            if (gt.getHour() != lastHour) {
                lastHour = gt.getHour();
                hours++;
                for (Beast a : herd) {
                    everyHour &= a.lastRun == now() && a.multiplier == 1F;
                }
            }
        }
        int fired = 0, late = 0, runs = 0;
        boolean sameFrames = true;
        for (Beast a : herd) {
            fired += a.timers.fired.size();
            late += a.timers.late;
            runs += a.runs;
            sameFrames &= a.timers.fired.equals(a.shadow.fired);
            expect("計時中倍率加總＝幀數（" + a.weight + "）", a.weight == a.lastRun - a.firstRun + 1);
        }
        expect("換小時 " + hours + " 次，那一幀 8 隻都照原版更新", hours >= 2 && everyHour);
        expect("計時器到期 " + fired + " 次，每一次都和每幀倒數時同一幀，用合併倍率到期 " + late + " 次；更新 " + runs + "/32000 次",
                fired > 200 && sameFrames && late == 0 && (on ? runs < 16000 : runs == 32000));
        objects.clear();
    }

    /** 20 格的邊界；野生動物用自己的警戒距離；第 65 個玩家也算；不看樓層。 */
    private static void distances() throws Exception {
        record Case(float dx, boolean wild, float spotting, boolean slow) {}
        for (Case c : List.of(new Case(19.99F, false, 0F, false), new Case(20F, false, 0F, false), new Case(20.05F, false, 0F, true),
                new Case(25F, true, 30F, false), new Case(30.05F, true, 30F, true), new Case(25F, false, 30F, true), new Case(25F, true, 10F, true))) {
            Beast a = beast();
            a.wild = c.wild;
            a.adef.spottingDist = (int) c.spotting;
            player.setX(a.getX() + c.dx);
            player.setY(a.getY());
            player.setZ(3F);
            expect("離玩家 " + c.dx + " 格" + (c.wild ? "、野生、警戒 " + c.spotting : "") + " → " + (c.slow && on ? "降頻" : "每幀"), slows(a) == (c.slow && on));
        }
        Beast a = beast();
        farPlayer();
        for (int i = 0; i < 70; i++) {
            IsoPlayer p = person();
            p.setX(5000F);
            GameServer.IDToPlayerMap.put((short) (100 + i), p);
        }
        expect("71 個玩家都很遠 → " + (on ? "降頻" : "每幀"), slows(a) == on);
        GameServer.IDToPlayerMap.get((short) 169).setX(a.getX() + 5F);
        GameServer.IDToPlayerMap.get((short) 169).setY(a.getY());
        expect("其中一個走近 → 每幀", !slows(a));
        GameServer.IDToPlayerMap.keySet().removeIf(k -> k >= 100);
    }

    /** 每一種要照原版的狀態：設上去不降頻、拿掉又降頻。 */
    private static void excluded() throws Exception {
        Map<String, Flip> flips = new LinkedHashMap<>();
        flips.put("acting 待辦中", (a, b) -> a.own.isDoingBehavior = b);
        flips.put("acting 被擋住（交配、餵奶、擠奶）", (a, b) -> a.own.blockMovement = b);
        flips.put("acting 吃草", (a, b) -> a.data.eatingGrass = b);
        flips.put("acting 吃食槽", (a, b) -> a.eatFromTrough = b ? allocQuiet(IsoFeedingTrough.class) : null);
        flips.put("acting 喝食槽", (a, b) -> a.drinkFromTrough = b ? allocQuiet(IsoFeedingTrough.class) : null);
        flips.put("acting 吃地上的東西", (a, b) -> a.eatFromGround = b ? allocQuiet(zombie.iso.objects.IsoWorldInventoryObject.class) : null);
        flips.put("acting 喝河水", (a, b) -> a.drinkFromRiver = b ? SQUARE : null);
        flips.put("acting 喝水窪", (a, b) -> a.drinkFromPuddle = b ? SQUARE : null);
        flips.put("acting 被引誘", (a, b) -> a.luredBy = b ? player : null);
        flips.put("acting 被抱", (a, b) -> a.heldBy = b ? player : null);
        flips.put("acting 被牽", (a, b) -> set(AnimalData.class, a.data, "attachedPlayer", b ? player : null));
        flips.put("acting 在雞舍", (a, b) -> a.hutch = b ? allocQuiet(IsoHutch.class) : null);
        flips.put("acting 在車上", (a, b) -> set(IsoGameCharacter.class, a, "vehicle", b ? allocQuiet(BaseVehicle.class) : null));
        flips.put("acting 在掛鉤上", (a, b) -> set(IsoAnimal.class, a, "onHook", b));
        flips.put("acting 剛從虛擬動物轉回", (a, b) -> a.fromMeta = b);
        flips.put("acting 沒有格子", (a, b) -> set(IsoMovingObject.class, a, "current", b ? null : SQUARE));
        flips.put("acting 待機小動作", (a, b) -> a.vars.put("idleAction", b ? "idle1" : null));
        flips.put("acting 坐著的小動作", (a, b) -> a.vars.put("sittingAnim", b ? "sit1" : ""));
        flips.put("moving 走路狀態", (a, b) -> a.state = b ? AnimalWalkState.instance() : AnimalIdleState.instance());
        flips.put("moving 有路徑", (a, b) -> set(IsoGameCharacter.class, a, "path2", b ? allocQuiet(Path.class) : null));
        flips.put("moving 正要走", (a, b) -> a.vars.put("bMoving", b ? "true" : null));
        flips.put("moving 正在尋路", (a, b) -> a.vars.put("bPathfind", b ? "true" : null));
        flips.put("moving 往下掉", (a, b) -> a.setFallTime(b ? 0.1F : 0F));
        flips.put("moving 每次被推 0.001 格", (a, b) -> a.push = b ? 0.001F : 0F);
        flips.put("alert 警戒", (a, b) -> a.setIsAlerted(b));
        flips.put("alert 看到東西", (a, b) -> a.spottedChr = b ? player : null);
        flips.put("alert 聽到聲音", (a, b) -> set(IsoAnimal.class, a, "lastSoundRespondedTo", b ? allocQuiet(zombie.WorldSoundManager.WorldSound.class) : null));
        flips.put("alert 打架", (a, b) -> a.fightingOpponent = b ? allocQuiet(IsoAnimal.class) : null);
        flips.put("alert 攻擊目標", (a, b) -> a.atkTarget = b ? player : null);
        flips.put("alert 撞柵欄", (a, b) -> a.thumpTarget = b ? allocQuiet(zombie.iso.objects.IsoFeedingTrough.class) : null);
        flips.put("alert 殭屍盯上", (a, b) -> set(IsoMovingObject.class, a, "lastTargettedBy", b ? allocQuiet(IsoZombie.class) : null));
        flips.put("hurt 著火", (a, b) -> set(IsoGameCharacter.class, a, "onFire", b));
        flips.put("hurt 站在火上", (a, b) -> set(IsoMovingObject.class, a, "current", b ? BURNING : SQUARE));
        flips.put("hurt 車子正要撞上", (a, b) -> a.setVehicle4TestCollision(b ? allocQuiet(BaseVehicle.class) : null));
        flips.put("hurt 被打過", (a, b) -> a.setAttackedBy(b ? player : null));
        flips.put("hurt 受擊反應", (a, b) -> a.hit = b);
        flips.put("hurt 野生受傷", (a, b) -> set(BaseAnimalBehavior.class, a.own, "wildAndHurt", b));
        flips.put("hurt 死了", (a, b) -> a.dead = b);
        flips.put("pregnant 壓力 75.01", (a, b) -> {
            a.data.pregnant = true;
            a.stressLevel = b ? 75.01F : 75F;
        });
        flips.put("hour 這小時還沒算", (a, b) -> a.staleHour = b);
        flips.put("timer 找吃喝剩 24（6 幀）", (a, b) -> a.own.behaviorCheckTimer = b ? 24F : 24.1F);
        flips.put("timer 閒晃剩 24", (a, b) -> a.setStateEventDelayTimer(b ? 24F : 24.1F));
        flips.put("timer 畜牧區檢查剩 24", (a, b) -> set(IsoAnimal.class, a, "zoneCheckTimer", b ? 24F : 24.1F));
        flips.put("timer 坐下時間到了", (a, b) -> a.own.sitInTime = b ? seconds() + 60 : 0);
        flips.put("timer 起身時間到了", (a, b) -> a.own.sitOutTime = b ? seconds() + 60 : 0);
        for (Map.Entry<String, Flip> e : flips.entrySet()) {
            Flip flip = e.getValue();
            Beast a = beast();
            String why = e.getKey().substring(0, e.getKey().indexOf(' '));
            flip.set(a, true);
            long before = FarAnimalThrottle.reasonForTest(why);
            boolean slowed = slows(a);
            boolean counted = FarAnimalThrottle.reasonForTest(why) > before;
            flip.set(a, false);
            expect(e.getKey() + " → 每幀" + (FarAnimalThrottle.MODE == FarAnimalThrottle.OFF ? "" : "，記在 " + why) + "；拿掉 → " + (on ? "降頻" : "每幀"),
                    !slowed && counted == (FarAnimalThrottle.MODE != FarAnimalThrottle.OFF) && slows(a) == on);
        }

        // 不該擋住的：坐著（閒晃計時器一直是負的）、坐下起身時間是 0 或還早、懷孕但壓力不高、餓或老扣過血、媽媽不在的小孩
        Map<String, Flip> fine = new LinkedHashMap<>();
        fine.put("坐著，閒晃計時器 -5000", (a, b) -> {
            a.vars.put("idleAction", "sit");
            a.setStateEventDelayTimer(-5000F);
        });
        fine.put("3 小時後才坐下", (a, b) -> a.own.sitInTime = seconds() + 3 * 3600);
        fine.put("懷孕、壓力 75", (a, b) -> {
            a.data.pregnant = true;
            a.stressLevel = 75F;
        });
        fine.put("沒懷孕、壓力 95", (a, b) -> a.stressLevel = 95F);
        fine.put("健康 0.4、沒被打過", (a, b) -> set(IsoGameCharacter.class, a, "health", 0.4F));
        fine.put("媽媽不在的小孩", (a, b) -> {
            a.motherId = 77;
            a.attachBackToMother = 77;
        });
        fine.put("餓 0.9、找吃喝剩 140", (a, b) -> {
            a.stats.set(CharacterStat.HUNGER, 0.9F);
            a.own.behaviorCheckTimer = 140F;
        });
        for (Map.Entry<String, Flip> e : fine.entrySet()) {
            Beast a = beast();
            e.getValue().set(a, true);
            expect(e.getKey() + " → " + (on ? "照樣降頻" : "每幀"), slows(a) == on);
        }
    }

    /** 一組中途玩家走近、被攻擊：同一幀就更新，倍率 ×1；最多少算 3 幀，之後每幀。 */
    private static void wakesAtOnce() throws Exception {
        for (int phase = 1; phase <= 4; phase++) {
            for (boolean near : new boolean[]{true, false}) {
                Beast a = beast();
                run(8);
                while (((int) (now() - a.getID()) & 3) != (phase & 3)) {
                    frame();
                }
                long weight = (long) a.weight, last = a.lastRun;
                if (near) {
                    player.setX(a.getX() + 10F);
                    player.setY(a.getY());
                } else {
                    a.setAttackedBy(player);
                }
                frame();
                expect("第 " + phase + " 幀後" + (near ? "玩家走近" : "被攻擊") + "：下一幀就更新、倍率 1",
                        a.lastRun == now() && a.multiplier == 1F && a.weight == weight + 1);
                long lost = now() - last - 1;
                expect("沒算到的幀 " + lost + " ≤ 3", lost <= (on ? 3 : 0));
                int runs = a.runs;
                run(12);
                expect("之後每幀更新", a.runs == runs + 12);
                farPlayer();
            }
        }
    }

    /** 一組中途離開世界（區塊卸載、裝上車、進雞舍），隔幾幀回來：回來那一幀就照原版更新，不會憑空多算、也不會先略過。 */
    private static void comesBack() throws Exception {
        boolean once = true, slowAgain = true;
        for (int leave = 0; leave < 4; leave++) {
            for (int away = 1; away <= 9; away++) {
                Beast a = beast();
                run(8 + leave);
                objects.remove(a);
                run(away);
                objects.add(a);
                frame();
                once &= a.lastRun == now() && a.multiplier == 1F;
                int runs = a.runs;
                run(40);
                slowAgain &= on ? a.runs - runs <= 14 : a.runs - runs == 40;
            }
        }
        expect("離開 1–9 幀再回來（36 種）：回來那一幀就更新、倍率 1", once);
        expect("回來後 40 幀照樣" + (on ? "降頻" : "每幀"), slowAgain);
    }

    /** 幀率太低或快轉：全部照原版。 */
    private static void fastClock() throws Exception {
        Beast a = beast();
        gt.fpsMultiplier = 60F / 5F;   // 5 fps：倍率 9.6，一組 38.4
        expect("5 fps（一組 38.4）→ " + (on ? "降頻" : "每幀"), slows(a) == on);
        gt.fpsMultiplier = 60F / 4F;   // 4 fps：一組 48
        expect("4 fps（一組 48）→ 每幀", !slows(a));
        gt.fpsMultiplier = FPS_12;
        GameServer.fastForward = true;
        expect("快轉 → 每幀", !slows(a));
        GameServer.fastForward = false;
        GameServer.server = false;
        long groups = FarAnimalThrottle.eligibleForTest();
        FarAnimalThrottle.add(new zombie.MovingObjectUpdateSchedulerUpdateBucket(zombie.UpdateSchedulerSimulationLevel.FULL), a);
        expect("不是伺服器 → 不判斷", FarAnimalThrottle.eligibleForTest() == groups);
        GameServer.server = true;
    }

    private static void idleEmote() {
        AnimalDefinitions def = new AnimalDefinitions();
        StringBuilder got = new StringBuilder();
        for (int n : new int[]{1000, 500, 3, 1}) {
            def.idleEmoteChance = n;
            for (float covered : new float[]{1F, 4F}) {
                gt.perObjectMultiplier = covered;
                got.append(FarAnimalThrottle.idleEmoteChance(def)).append(' ');
            }
        }
        def.idleEmoteChance = 1000;
        GameServer.server = false;
        got.append(FarAnimalThrottle.idleEmoteChance(def));
        GameServer.server = true;
        gt.perObjectMultiplier = 1F;
        expect("待機小動作的機率分母：" + (on ? "×1 照原值、×4 除以 4、最少 1" : "照原值") + "；不是伺服器照原值（" + got + "）",
                got.toString().equals(on ? "1000 250 500 125 3 1 1 1 1000" : "1000 1000 500 500 3 3 1 1 1000"));
    }

    private static void heartbeat(String mode, ByteArrayOutputStream console) throws Exception {
        herd(10);
        IsoAnimal near = (IsoAnimal) objects.getFirst();
        near.setAttackedBy(player);
        FarAnimalThrottle.beatNextFrameForTest();
        frame();
        run(400);
        FarAnimalThrottle.beatNextFrameForTest();
        frame();
        String line = FarAnimalThrottle.lastBeatLine;
        OUT.println("  " + line);
        if (mode.equals("off")) {
            expect("off 不記錄", line == null && !console.toString(StandardCharsets.UTF_8).contains("FarAnimalThrottle"));
            return;
        }
        expect("心跳：10 隻、9 成符合、" + (on ? "實際略過" : "估計可略過") + "約 67.5%、被打過的那隻記在 hurt", line.contains("mode=" + (on ? "on" : "observe"))
                && line.contains(" animals=10 ") && line.matches(".* eligible=(89\\.9|90\\.0)% .*") && line.matches(".* saved=6[78]\\.\\d% .*")
                && line.matches(".* hurt=10\\.[01]% .*") && line.endsWith("anomalies=" + (mode.equals("logthrow") ? "2" : "0")));
        String text = console.toString(StandardCharsets.UTF_8);
        expect("首次生效與心跳有寫進紀錄", mode.equals("logthrow") || text.contains("[FarAnimalThrottle] 首次生效") && text.contains(line));
    }

    /** 判斷拋例外：那一隻照原版更新，之後整個停用、每幀一次。 */
    private static void throwing() throws Exception {
        List<Beast> herd = herd(8);
        run(40);
        int before = herd.stream().mapToInt(a -> a.runs).sum();
        expect("出錯前有降頻（" + before + "/320）", before < 160);
        herd.get(3).bad = true;
        int bad = herd.get(3).runs;
        frame();
        expect("出錯的那一隻，那一幀照樣更新", herd.get(3).runs == bad + 1);
        run(3);
        expect("出錯後停用", FarAnimalThrottle.disabledForTest());
        before = herd.stream().mapToInt(a -> a.runs).sum();
        run(40);
        expect("停用後 8 隻每幀更新", herd.stream().mapToInt(a -> a.runs).sum() == before + 320
                && herd.stream().allMatch(a -> a.multiplier == 1F));
    }

    // ---- 跑幀 ----

    private static boolean slows(Beast a) throws Exception {
        run(8);
        int runs = a.runs;
        run(16);
        return a.runs - runs < 16;
    }

    private static void run(int frames) throws Exception {
        for (int i = 0; i < frames; i++) {
            frame();
        }
    }

    private static void frame() throws Exception {
        MovingObjectUpdateScheduler s = MovingObjectUpdateScheduler.instance;
        Field f = IsoWorld.class.getDeclaredField("frameNo");
        f.setAccessible(true);
        f.setInt(IsoWorld.instance, f.getInt(IsoWorld.instance) + 1);
        s.startFrame();
        s.update();
        s.postupdate();
    }

    private static void tickClock() {
        gt.setTimeOfDay((gt.getTimeOfDay() + 1F / gt.getMinutesPerDay() / 60F * gt.getMultiplier() / 2F) % 24F);
    }

    /** 遊戲日曆的秒數，原版坐下、起身的時間用它。 */
    private static int seconds() {
        return (int) (gt.getCalender().getTimeInMillis() / 1000L);
    }

    private static long now() {
        return IsoWorld.instance.getFrameNo();
    }

    // ---- 替身 ----

    interface Flip {
        void set(Beast a, boolean b) throws Exception;
    }

    static final class Beast extends IsoAnimal {
        BaseAnimalBehavior own;
        AnimalData data;
        Stats stats;
        State state;
        Map<String, String> vars;
        boolean wild, hit, dead, staleHour, bad;
        float push, weight, multiplier, postWeight;
        int runs, posts;
        long firstRun, lastRun;
        Timers timers, shadow;

        Beast() { super(null); }

        @Override
        public void preupdate() {}

        @Override
        public void update() {
            multiplier = GameTime.getInstance().perObjectMultiplier;
            weight += multiplier;
            lastRun = now();
            if (runs++ == 0) {
                firstRun = lastRun;
            }
            data.lastHourCheck = staleHour ? -1 : GameTime.getInstance().getHour();
            setLastX(getX());
            setLastY(getY());
            if (timers != null) {
                timers.behavior = own.behaviorCheckTimer;
                timers.delay = getStateEventDelayTimer();
                timers.tick();
                own.behaviorCheckTimer = timers.behavior;
                setStateEventDelayTimer(timers.delay);
            }
        }

        @Override
        public void postupdate() {
            posts++;
            postWeight += GameTime.getInstance().perObjectMultiplier;
            if (push != 0F) {
                setX(getX() + push);
            }
        }

        /** 沒有格子的動物，排程器每幀會先呼叫這個；測試世界沒有地圖。 */
        @Override
        public void setCurrentSquareFromPosition() {}

        @Override
        public BaseAnimalBehavior getBehavior() {
            if (bad) {
                throw new IllegalStateException("bad");
            }
            return own;
        }

        @Override
        public AnimalData getData() { return data; }

        @Override
        public Stats getStats() { return stats; }

        @Override
        public State getCurrentState() { return state; }

        @Override
        public boolean isWild() { return wild; }

        @Override
        public boolean isDead() { return dead; }

        @Override
        public boolean hasHitReaction() { return hit; }

        @Override
        public String getVariableString(String key) { return vars.get(key); }

        @Override
        public boolean getVariableBoolean(String key) { return "true".equals(vars.get(key)); }
    }

    /** 原版的兩個倒數：{@code BaseAnimalBehavior.update} 開始時已經到零才做；{@code IsoGameCharacter} 用 30 FPS 的單位扣，待機狀態同一次就判。 */
    static final class Timers {
        final List<Long> fired = new ArrayList<>();
        float behavior, delay;
        int late;

        Timers(float behavior, float delay) {
            this.behavior = behavior;
            this.delay = delay;
        }

        void tick() {
            if (behavior > 0F) {
                behavior = Math.max(0F, behavior - gt.getMultiplier());
            } else {
                behavior = 500F;
                fire();
            }
            delay -= gt.getThirtyFPSMultiplier();
            if (delay <= 0F) {
                delay = 333F;
                fire();
            }
        }

        private void fire() {
            fired.add(now());
            late += gt.perObjectMultiplier > 1F ? 1 : 0;
        }
    }

    private static int nextId;

    private static List<Beast> herd(int n) throws Exception {
        objects.clear();
        farPlayer();
        List<Beast> herd = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            Beast a = alloc(Beast.class);
            set(IsoMovingObject.class, a, "id", nextId++);
            set(IsoObject.class, a, "ecsComponentMap", new HashMap<>());
            a.setECSComponent(new FrameKeeperComponent());
            set(IsoMovingObject.class, a, "current", SQUARE);
            a.adef = new AnimalDefinitions();
            a.own = new BaseAnimalBehavior(a);
            a.own.behaviorCheckTimer = 1e6F;
            a.data = alloc(AnimalData.class);
            a.data.lastHourCheck = gt.getHour();
            a.stats = new Stats();
            a.vars = new HashMap<>();
            a.state = AnimalIdleState.instance();
            a.setStateEventDelayTimer(1e6F);
            set(IsoAnimal.class, a, "zoneCheckTimer", 1e6F);
            set(IsoGameCharacter.class, a, "health", 1F);
            a.setX(1000F + i);
            a.setLastX(1000F + i);
            a.setY(1000F);
            a.setLastY(1000F);
            objects.add(a);
            herd.add(a);
        }
        return herd;
    }

    private static Beast beast() throws Exception { return herd(1).getFirst(); }

    private static IsoPlayer person() throws Exception {
        IsoPlayer p = alloc(IsoPlayer.class);
        set(IsoGameCharacter.class, p, "stats", new Stats());
        return p;
    }

    private static void farPlayer() {
        player.setX(3000F);
        player.setY(3000F);
        player.setZ(0F);
    }

    private static void world() throws Exception {
        GameServer.server = true;
        GameServer.mainThread = Thread.currentThread();
        IsoCell cell = alloc(IsoCell.class);
        set(IsoCell.class, cell, "objectList", objects);
        IsoWorld world = alloc(IsoWorld.class);
        world.currentCell = cell;
        IsoWorld.instance = world;
        gt = GameTime.getInstance();
        gt.fpsMultiplier = FPS_12;
        gt.setMinutesPerDay(60F);
        gt.setTimeOfDay(9.5F);
        player = person();
        farPlayer();
        GameServer.IDToPlayerMap.put((short) 1, player);
        BURNING.getProperties().set(IsoFlagType.burning);
    }

    private static IsoGridSquare square() {
        try {
            IsoGridSquare sq = alloc(IsoGridSquare.class);
            set(IsoGridSquare.class, sq, "properties", new PropertyContainer());
            return sq;
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static void set(Class<?> cls, Object o, String name, Object value) throws Exception {
        Field f = cls.getDeclaredField(name);
        f.setAccessible(true);
        f.set(o, value);
    }

    @SuppressWarnings({"deprecation", "removal", "unchecked"})
    private static <T> T alloc(Class<T> type) throws Exception {
        Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        return (T) ((sun.misc.Unsafe) f.get(null)).allocateInstance(type);
    }

    private static <T> T allocQuiet(Class<T> type) {
        try {
            return alloc(type);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static void expect(String what, boolean ok) {
        OUT.println((ok ? "fat pass  " : "fat FAIL  ") + what);
        if (!ok) {
            failed++;
        }
    }
}
