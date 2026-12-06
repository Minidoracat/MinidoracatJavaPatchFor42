package zombie.mdc;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.function.IntSupplier;
import java.util.function.Predicate;

import zombie.GameTime;
import zombie.characters.animals.IsoAnimal;
import zombie.characters.animals.datas.AnimalData;
import zombie.iso.IsoGridSquare;
import zombie.iso.areas.DesignationZoneAnimal;
import zombie.iso.objects.IsoFeedingTrough;
import zombie.util.PZCalendar;

/**
 * W56 補算等畜牧區就緒（獨立 JVM；無參數＝出貨組態、{@code nodefer}＝{@code -Dmdc.animalCatchUpDefer=0}、
 * {@code noown}＝{@code -Dmdc.animalOwnClock=0}（延後依賴自身時鐘，一併停用）、{@code notrough}＝{@code -Dmdc.troughZoneRegister=0}）。
 * 畜牧區用 serialization 配置的真 {@code DesignationZoneAnimal}（getZoneF／getAllDZones 走原版），「chunk 已載入」與
 * 「check() 重建」以替身傳進 drain：重建時往槽清單放一個槽，委派時記下當下看不看得到槽。
 * 負對照（nodefer）：chunk 路徑自身時鐘補算時槽清單是空的，之後 zone 路徑被 W42 截成 0 小時——就是玩家回報的「當成沒吃沒喝」。
 * noown＝42.22.2 原版 chunk 路徑：不補、留給 doMeta（check() 之後）以 zone 時數補。
 */
public final class AnimalCatchUpDeferTest {

    private static int failed;
    private static final long HOUR = 3_600_000L;
    private static int sequence;

    public static void main(String[] args) throws Exception {
        String mode = args.length > 0 ? args[0] : "on";
        boolean defer = mode.equals("on") || mode.equals("notrough") || mode.equals("deferms0")
                || mode.equals("budget") || mode.equals("nobudget");
        boolean trough = !mode.equals("notrough");
        long wantDeferNs = (mode.equals("deferms0") || mode.equals("budget") || mode.equals("nobudget"))
                ? 0L : 10_000_000_000L;
        expect("旗標與 argv 相符", AnimalAwayProbe.deferForTest() == defer
                && AnimalAwayProbe.troughRegisterForTest() == trough && AnimalAwayProbe.DEFER_NS == wantDeferNs);

        GameTime gt = (GameTime) raw(GameTime.class);
        gt.setCalender(PZCalendar.getInstance());
        gt.setYear(2026);
        gt.setMonth(5);
        gt.setDay(10);
        GameTime.setInstance(gt);
        long now = gt.getCalender().getTimeInMillis();
        if (mode.equals("budget") || mode.equals("nobudget")) {
            runBudgetCases(mode, now);
            finish(mode);
            return;
        }
        if (mode.equals("deferms0")) {
            // 正式入口：IsoWorld.update 改道到 zoneUpdate；測試環境沒有世界，zoneLoaded 判未載入、check() 失敗只計數，
            // 逾時 0 時同一次 zoneUpdate 就補完。
            DesignationZoneAnimal pen = zone(100, 100, 10, 10);
            Fake cow = animal(102, 102, now - 7 * HOUR);
            AnimalAwayProbe.chunkCatchUp(cow);
            expect("deferms0：先排隊", cow.calls == 0 && cow.fromMeta && AnimalAwayProbe.pendingForTest() == 1);
            AnimalAwayProbe.zoneUpdate();
            expect("deferms0：zoneUpdate 照原版更新後排空（逾時路徑）、補 7h、解凍",
                    cow.calls == 1 && cow.lastHours == 7 && !cow.fromMeta && AnimalAwayProbe.pendingForTest() == 0
                            && AnimalAwayProbe.deferTimeoutsForTest() == 1 && pen.troughs.isEmpty());
            finish(mode);
            return;
        }

        // A、B 相鄰（同一組相連畜牧區），C、D 各自獨立。
        DesignationZoneAnimal a = zone(100, 100, 10, 10);
        DesignationZoneAnimal b = zone(110, 100, 10, 10);
        DesignationZoneAnimal c = zone(300, 300, 10, 10);
        DesignationZoneAnimal d = zone(500, 300, 10, 10);
        Set<DesignationZoneAnimal> loadedZones = Collections.newSetFromMap(new IdentityHashMap<>());
        List<DesignationZoneAnimal> refreshed = new ArrayList<>();
        Predicate<DesignationZoneAnimal> loaded = loadedZones::contains;
        Predicate<DesignationZoneAnimal> refresh = z -> {
            refreshed.add(z);
            if (z == d) {
                throw new IllegalStateException("check boom");
            }
            z.troughs.add(rawTrough());
            return true;
        };

        // chunk 路徑（fromWorker）以動物自身時鐘補算（這裡離線 30h）。
        Fake cow = animal(102, 102, now - 30 * HOUR);
        AnimalAwayProbe.chunkCatchUp(cow);
        if (mode.equals("noown")) {
            // 42.22.2 原版：chunk 路徑不補；doMeta（check() 之後）以 zone 時數補，看得到槽。
            expect("noown：chunk 路徑不補、不排隊", cow.calls == 0 && AnimalAwayProbe.pendingForTest() == 0);
            a.troughs.add(rawTrough());
            AnimalAwayProbe.updateStatsAwayZone(cow, 30);
            expect("noown：zone 路徑補 30h、看得到槽", cow.calls == 1 && cow.lastHours == 30 && cow.sawTroughs);
            troughCase(trough);
            finish(mode);
            return;
        }
        if (!defer) {
            // 負對照：chunk 路徑當場補算，槽清單還是空的；zone 路徑（doMeta，check() 之後）被 W42 截成 0 小時。
            expect("不延後：chunk 路徑當場補 30h，當下看不到槽", cow.calls == 1 && cow.lastHours == 30 && !cow.sawTroughs);
            a.troughs.add(rawTrough());
            AnimalAwayProbe.updateStatsAwayZone(cow, 30);
            expect("不延後：check() 之後的 zone 路徑補 0h（W42 取 min(zone, 自身時鐘)）",
                    cow.calls == 2 && cow.lastHours == 0);
            expect("不延後：不排隊、排空不做事", AnimalAwayProbe.pendingForTest() == 0
                    && AnimalAwayProbe.deferredForTest() == 0 && !AnimalAwayProbe.awaitingCatchUp(cow));
            crossHourNegativeCases(now);
            troughCase(trough);
            finish(mode);
            return;
        }

        expect("延後：chunk 路徑不當場補算、凍結（fromMeta）並排隊", cow.calls == 0 && cow.fromMeta
                && AnimalAwayProbe.pendingForTest() == 1 && AnimalAwayProbe.awaitingCatchUp(cow));
        AnimalAwayProbe.chunkCatchUp(cow);
        expect("同一隻再走 chunk 路徑：不重複排隊", AnimalAwayProbe.pendingForTest() == 1
                && AnimalAwayProbe.deferredForTest() == 1 && cow.calls == 0);
        AnimalAwayProbe.updateStatsAwayZone(cow, 40);
        expect("延後中的 zone 路徑略過", cow.calls == 0 && AnimalAwayProbe.deferZoneSkipsForTest() == 1);
        long t0 = System.nanoTime();
        AnimalAwayProbe.drain(t0, loaded, refresh);
        expect("相連畜牧區還沒全部載入、未逾時：不補、不重建", cow.calls == 0 && refreshed.isEmpty());
        loadedZones.add(a);
        AnimalAwayProbe.drain(t0, loaded, refresh);
        expect("A 載入但相連的 B 還沒：仍等待", cow.calls == 0 && refreshed.isEmpty());
        loadedZones.add(b);
        cow.timeSinceLastUpdate = now;   // 凍結中不該有人動時鐘；排空仍以延後當下的時鐘起算
        AnimalAwayProbe.drain(t0, loaded, refresh);
        expect("就緒：A、B 各重建一次後才補算，補 30h、看得到槽、從延後當下的時鐘起算、解凍",
                refreshed.size() == 2 && refreshed.contains(a) && refreshed.contains(b) && cow.calls == 1
                        && cow.lastHours == 30 && cow.sawTroughs && cow.startClock == now - 30 * HOUR && !cow.fromMeta
                        && AnimalAwayProbe.pendingForTest() == 0 && !AnimalAwayProbe.awaitingCatchUp(cow));

        // 同一批：兩隻共用畜牧區只重建一次，依延後順序補算。
        refreshed.clear();
        Fake first = animal(103, 103, now - 5 * HOUR);
        Fake second = animal(112, 104, now - 6 * HOUR);
        AnimalAwayProbe.chunkCatchUp(first);
        AnimalAwayProbe.chunkCatchUp(second);
        AnimalAwayProbe.drain(System.nanoTime(), loaded, refresh);
        expect("同一批：相連畜牧區各重建一次、依延後順序補算",
                refreshed.size() == 2 && first.calls == 1 && second.calls == 1 && first.order < second.order
                        && first.lastHours == 5 && second.lastHours == 6);

        // 逾時：C 一直沒載入，逾時後以現況補算。
        refreshed.clear();
        Fake far = animal(303, 303, now - 8 * HOUR);
        AnimalAwayProbe.chunkCatchUp(far);
        long t1 = System.nanoTime();
        AnimalAwayProbe.drain(t1, loaded, refresh);
        expect("未載入、未逾時：等待", far.calls == 0);
        AnimalAwayProbe.drain(t1 + AnimalAwayProbe.DEFER_NS, loaded, refresh);
        expect("逾時：照樣重建（check() 自己判斷兩角）並補 8h", far.calls == 1 && far.lastHours == 8
                && refreshed.equals(List.of(c)) && AnimalAwayProbe.deferTimeoutsForTest() == 1 && !far.fromMeta);

        // 延後中被卸載：原版 unloaded() 把時鐘寫成現在，還原成延後當下；之後不再補。
        Fake unloaded = animal(304, 304, now - 12 * HOUR);
        AnimalAwayProbe.chunkCatchUp(unloaded);
        AnimalAwayProbe.unloaded(unloaded);
        expect("延後中卸載：原版 unloaded() 照跑、時鐘還原成延後當下、移出佇列",
                unloaded.unloadedCalls == 1 && unloaded.timeSinceLastUpdate == now - 12 * HOUR
                        && AnimalAwayProbe.pendingForTest() == 0 && AnimalAwayProbe.deferUnloadedForTest() == 1);
        Fake plain = animal(700, 700, now - 2 * HOUR);
        AnimalAwayProbe.unloaded(plain);
        expect("不在佇列的卸載照原版（時鐘寫成現在）", plain.unloadedCalls == 1 && plain.timeSinceLastUpdate == now);

        // 延後中死亡：不補、解凍。
        Fake dead = animal(105, 105, now - 9 * HOUR);
        AnimalAwayProbe.chunkCatchUp(dead);
        dead.dead = true;
        // 延後中被直接呼叫（管理員指令）接手：取消延後。
        Fake direct = animal(106, 106, now - 4 * HOUR);
        AnimalAwayProbe.chunkCatchUp(direct);
        expect("直接呼叫接手：時數照傳入值", AnimalAwayProbe.entryHours(direct, 5) == 5
                && AnimalAwayProbe.deferDirectForTest() == 1);
        AnimalAwayProbe.drain(System.nanoTime(), loaded, refresh);
        expect("延後中死亡：不補算、解凍", dead.calls == 0 && !dead.fromMeta && AnimalAwayProbe.deferDeadForTest() == 1);
        expect("被直接呼叫接手的那筆排空時不再補", direct.calls == 0 && AnimalAwayProbe.pendingForTest() == 0);

        // 不延後的：畜牧區外當場補算；野生、沒有時鐘紀錄的 chunk 路徑不補（42.22.2 原版留給 doMeta）。
        Fake outside = animal(900, 900, now - 7 * HOUR);
        AnimalAwayProbe.chunkCatchUp(outside);
        Fake wild = animal(107, 107, now - 7 * HOUR);
        wild.wild = true;
        AnimalAwayProbe.chunkCatchUp(wild);
        Fake noClock = animal(108, 108, -1L);
        AnimalAwayProbe.chunkCatchUp(noClock);
        expect("畜牧區外當場補 7h；野生、無時鐘不補、不排隊", outside.calls == 1 && outside.lastHours == 7
                && wild.calls == 0 && noClock.calls == 0 && AnimalAwayProbe.pendingForTest() == 0);

        // 例外：重建失敗只計數、照樣補；委派失敗不外拋、解凍、不影響同批下一隻。
        loadedZones.add(d);
        Fake broken = animal(503, 303, now - 3 * HOUR);
        broken.toThrow = new IllegalStateException("boom");
        Fake after = animal(504, 304, now - 3 * HOUR);
        AnimalAwayProbe.chunkCatchUp(broken);
        AnimalAwayProbe.chunkCatchUp(after);
        boolean escaped = false;
        try {
            AnimalAwayProbe.drain(System.nanoTime(), loaded, refresh);
        } catch (RuntimeException e) {
            escaped = true;
        }
        expect("重建與委派例外都不外拋；壞的那隻解凍、同批下一隻照補",
                !escaped && broken.calls == 1 && !broken.fromMeta && after.calls == 1 && after.lastHours == 3
                        && AnimalAwayProbe.deferFailuresForTest() == 1 && AnimalAwayProbe.anomaliesForTest() == 1);

        expect("計數：延後 9、補完 6、逾時 1、卸載 1、死亡 1、接手 1、成功重建 7",
                AnimalAwayProbe.deferredForTest() == 9 && AnimalAwayProbe.deferDrainedForTest() == 6
                        && AnimalAwayProbe.deferUnloadedForTest() == 1 && AnimalAwayProbe.deferDeadForTest() == 1
                        && AnimalAwayProbe.deferDirectForTest() == 1 && AnimalAwayProbe.zoneRefreshesForTest() == 7);

        // 延後中要離開世界（抱起、放進拖車、被移除）：removeFromWorld 頭部當場補完。C 沒有載入，不等逾時。
        Fake picked = animal(303, 305, now - 4 * HOUR);
        AnimalAwayProbe.chunkCatchUp(picked);
        AnimalAwayProbe.leavingWorld(picked);
        AnimalAwayProbe.leavingWorld(plain);
        expect("延後中離開世界：當場補 4h、移出佇列、解凍；不在佇列的不做事",
                picked.calls == 1 && picked.lastHours == 4 && !picked.fromMeta && plain.calls == 0
                        && AnimalAwayProbe.pendingForTest() == 0 && AnimalAwayProbe.deferLeavingForTest() == 1);

        // 放下時原版 copyFrom 建立新物件、共用 AnimalData（parent 改指新物件）：補算跟著資料擁有者。
        Fake old = animal(104, 104, now - 6 * HOUR);
        AnimalAwayProbe.chunkCatchUp(old);
        Fake placed = animal(104, 104, -1L);
        old.ownerData = (AnimalData) raw(AnimalData.class);
        old.ownerData.parent = placed;
        AnimalAwayProbe.drain(System.nanoTime(), loaded, refresh);
        expect("換成新物件：補算 6h 落在新物件、從延後當下的時鐘起算，舊物件不補、解凍",
                placed.calls == 1 && placed.lastHours == 6 && placed.startClock == now - 6 * HOUR && old.calls == 0
                        && !old.fromMeta && AnimalAwayProbe.deferTransferredForTest() == 1);
        crossHourCases(now, loaded, refresh);
        troughCase(trough);
        finish(mode);
    }

    private static void runBudgetCases(String mode, long now) throws Exception {
        long[] fakeTime = {1_000_000_000L};
        AnimalAwayProbe.clock = () -> fakeTime[0];
        boolean nobudget = mode.equals("nobudget");
        expect("budget 旗標與 argv 相符", AnimalAwayProbe.BUDGET_MS == (nobudget ? 0L : 20L));

        DesignationZoneAnimal a = zone(100, 100, 10, 10);
        DesignationZoneAnimal b = zone(110, 100, 10, 10);
        DesignationZoneAnimal e = zone(1200, 1200, 10, 10);
        Set<DesignationZoneAnimal> loadedZones = Collections.newSetFromMap(new IdentityHashMap<>());
        loadedZones.add(a);
        loadedZones.add(b);
        loadedZones.add(e);
        List<DesignationZoneAnimal> refreshed = new ArrayList<>();
        Predicate<DesignationZoneAnimal> loaded = loadedZones::contains;
        Predicate<DesignationZoneAnimal> refresh = z -> {
            refreshed.add(z);
            return true;
        };

        long stepNs = 8_000_000L;
        if (nobudget) {
            List<Fake> list = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                Fake f = animal(102 + i, 102, now - (3 + i) * HOUR);
                f.stepNs = stepNs;
                f.clockRef = fakeTime;
                list.add(f);
                AnimalAwayProbe.chunkCatchUp(f);
            }
            AnimalAwayProbe.zoneUpdate();
            boolean allDone = list.stream().allMatch(f -> f.calls == 1 && !f.fromMeta);
            expect("nobudget（-Dmdc.animalCatchUpBudgetMs=0）：5 筆（40 ms）一幀全部補完",
                    allDone && AnimalAwayProbe.pendingForTest() == 0
                            && AnimalAwayProbe.budgetCarriedForTest() == 0
                            && AnimalAwayProbe.budgetFramesForTest() == 0);
            return;
        }

        // 1. 預算 20 ms：排 5 筆（前 3 筆在相連區 A/B，後 2 筆在獨立區 E），每筆 8 ms → 第 1 幀補 3 筆，E 還沒 check()
        List<Fake> batch = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            float x = i < 3 ? 102 + i : 1202 + i;
            float y = i < 3 ? 102 : 1202;
            Fake f = animal(x, y, now - (5 + i) * HOUR);
            f.stepNs = stepNs;
            f.clockRef = fakeTime;
            batch.add(f);
            AnimalAwayProbe.chunkCatchUp(f);
        }
        AnimalAwayProbe.drain(fakeTime[0], loaded, refresh, AnimalAwayProbe.BUDGET_NS);
        expect("預算 20 ms 第 1 幀補前 3 筆、後 2 筆仍凍結在 PENDING、順序不變",
                batch.get(0).calls == 1 && batch.get(1).calls == 1 && batch.get(2).calls == 1
                        && batch.get(0).order < batch.get(1).order && batch.get(1).order < batch.get(2).order
                        && batch.get(3).calls == 0 && batch.get(3).fromMeta
                        && batch.get(4).calls == 0 && batch.get(4).fromMeta
                        && AnimalAwayProbe.pendingForTest() == 2
                        && AnimalAwayProbe.budgetCarriedForTest() == 2
                        && AnimalAwayProbe.budgetFramesForTest() == 1
                        && AnimalAwayProbe.backlogMaxForTest() == 2);
        expect("check() 每幀每塊最多一次，只對這一幀真的補到的 A/B 跑、E 還沒跑",
                refreshed.size() == 2 && refreshed.contains(a) && refreshed.contains(b) && !refreshed.contains(e));

        // 2. 留下的第 4 筆被卸載（時鐘還原）；第 5 筆離開世界（當場補完）
        AnimalAwayProbe.unloaded(batch.get(3));
        expect("留下來的被卸載：時鐘還原成延後當下並移出佇列",
                batch.get(3).unloadedCalls == 1 && batch.get(3).timeSinceLastUpdate == now - 8 * HOUR
                        && AnimalAwayProbe.pendingForTest() == 1);
        AnimalAwayProbe.leavingWorld(batch.get(4));
        expect("留下來的離開世界：當場補完、解凍、移出佇列",
                batch.get(4).calls == 1 && !batch.get(4).fromMeta && AnimalAwayProbe.pendingForTest() == 0);

        // 3. inline 先用掉 15 ms（剩 5 ms）→ zoneUpdate 這一幀只補 1 筆（8 ms 超過剩餘 5 ms 後停止）
        Fake inline15 = animal(900, 900, now - 4 * HOUR);
        inline15.stepNs = 15_000_000L;
        inline15.clockRef = fakeTime;
        AnimalAwayProbe.chunkCatchUp(inline15);
        List<Fake> q2 = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            Fake f = animal(102 + i, 103, now - (10 + i) * HOUR);
            f.stepNs = stepNs;
            f.clockRef = fakeTime;
            q2.add(f);
            AnimalAwayProbe.chunkCatchUp(f);
        }
        AnimalAwayProbe.zoneUpdate();
        expect("先用掉 15 ms（剩 5 ms）：zoneUpdate 這一幀只補 1 筆、其餘 2 筆留在 PENDING、inlineNs 歸零",
                q2.get(0).calls == 1 && q2.get(1).calls == 0 && q2.get(2).calls == 0
                        && AnimalAwayProbe.pendingForTest() == 2 && AnimalAwayProbe.inlineNsForTest() == 0L
                        && AnimalAwayProbe.inlineMaxNsForTest() >= 15_000_000L);

        // 4. inline 用掉超過預算（25 ms → 剩餘預算 0 ms）：仍保證每幀至少補 1 筆
        Fake inline25 = animal(910, 910, now - 4 * HOUR);
        inline25.stepNs = 25_000_000L;
        inline25.clockRef = fakeTime;
        AnimalAwayProbe.chunkCatchUp(inline25);
        AnimalAwayProbe.zoneUpdate();
        expect("用掉超過預算（25 ms）：仍補恰好 1 筆，最後 1 筆留待下一幀",
                q2.get(1).calls == 1 && q2.get(2).calls == 0 && AnimalAwayProbe.pendingForTest() == 1);
        AnimalAwayProbe.zoneUpdate();
        expect("下一幀補完最後 1 筆、順序正確",
                q2.get(2).calls == 1 && q2.get(0).order < q2.get(1).order && q2.get(1).order < q2.get(2).order
                        && AnimalAwayProbe.pendingForTest() == 0);

        // 5. F2：同一塊區兩筆因預算拆成兩幀 → check() 計數是 1 不是 2；全部補完後再來一批 → 重新 check()
        DesignationZoneAnimal f = zone(1500, 1500, 10, 10);
        loadedZones.add(f);
        Fake r1 = animal(1502, 1502, now - 5 * HOUR);
        Fake r2 = animal(1503, 1502, now - 6 * HOUR);
        r1.stepNs = 25_000_000L;
        r2.stepNs = 25_000_000L;
        r1.clockRef = fakeTime;
        r2.clockRef = fakeTime;
        AnimalAwayProbe.chunkCatchUp(r1);
        AnimalAwayProbe.chunkCatchUp(r2);
        refreshed.clear();
        AnimalAwayProbe.drain(fakeTime[0], loaded, refresh, AnimalAwayProbe.BUDGET_NS);
        long checkAfterFrame1 = refreshed.stream().filter(z -> z == f).count();
        expect("F2 第 1 幀：預算中斷只補第 1 筆，區 f check() 恰 1 次",
                r1.calls == 1 && r2.calls == 0 && AnimalAwayProbe.pendingForTest() == 1 && checkAfterFrame1 == 1);
        AnimalAwayProbe.drain(fakeTime[0], loaded, refresh, AnimalAwayProbe.BUDGET_NS);
        long checkAfterFrame2 = refreshed.stream().filter(z -> z == f).count();
        expect("F2 第 2 幀：跨幀沿用同一集合，補完第 2 筆後區 f check() 計數仍是 1 不是 2",
                r2.calls == 1 && AnimalAwayProbe.pendingForTest() == 0 && checkAfterFrame2 == 1);
        Fake r3 = animal(1504, 1502, now - 7 * HOUR);
        r3.stepNs = stepNs;
        r3.clockRef = fakeTime;
        AnimalAwayProbe.chunkCatchUp(r3);
        AnimalAwayProbe.drain(fakeTime[0], loaded, refresh, AnimalAwayProbe.BUDGET_NS);
        long checkAfterBatch2 = refreshed.stream().filter(z -> z == f).count();
        expect("F2 全部補完後再來一批：會重新 check()（計數變 2）",
                r3.calls == 1 && AnimalAwayProbe.pendingForTest() == 0 && checkAfterBatch2 == 2);

        // 6. G1-1：同一塊區兩隻動物被預算拆成兩幀，第 1 幀 refresh 回 false（沒生效），第 2 幀回 true → 呼叫次數是 2 且第 2 隻看得到槽
        DesignationZoneAnimal g1 = zone(1600, 1600, 10, 10);
        loadedZones.add(g1);
        Fake n1 = animal(1602, 1602, now - 5 * HOUR);
        Fake n2 = animal(1603, 1602, now - 6 * HOUR);
        n1.stepNs = 25_000_000L;
        n2.stepNs = 25_000_000L;
        n1.clockRef = fakeTime;
        n2.clockRef = fakeTime;
        AnimalAwayProbe.chunkCatchUp(n1);
        AnimalAwayProbe.chunkCatchUp(n2);
        boolean[] g1Effective = {false};
        int[] g1Calls = {0};
        Predicate<DesignationZoneAnimal> g1Refresh = z -> {
            g1Calls[0]++;
            if (!g1Effective[0]) {
                return false;
            }
            z.troughs.add(rawTrough());
            return true;
        };
        AnimalAwayProbe.drain(fakeTime[0], loaded, g1Refresh, AnimalAwayProbe.BUDGET_NS);
        expect("G1-1 第 1 幀 refresh 回 false（沒生效）：只補第 1 隻且看不到槽，呼叫次數為 1",
                n1.calls == 1 && !n1.sawTroughs && n2.calls == 0
                        && AnimalAwayProbe.pendingForTest() == 1 && g1Calls[0] == 1);
        g1Effective[0] = true;
        AnimalAwayProbe.drain(fakeTime[0], loaded, g1Refresh, AnimalAwayProbe.BUDGET_NS);
        expect("G1-1 第 2 幀 refresh 回 true：不沿用未生效標記、再呼一次且第 2 隻看得到槽（呼叫次數為 2）",
                n2.calls == 1 && n2.sawTroughs && AnimalAwayProbe.pendingForTest() == 0 && g1Calls[0] == 2);

        // 7. G1-2：第 1 幀 refresh 丟 RuntimeException → anomalies 加 1，第 2 幀會再呼叫一次
        DesignationZoneAnimal g2 = zone(1700, 1700, 10, 10);
        loadedZones.add(g2);
        Fake e1 = animal(1702, 1702, now - 5 * HOUR);
        Fake e2 = animal(1703, 1702, now - 6 * HOUR);
        e1.stepNs = 25_000_000L;
        e2.stepNs = 25_000_000L;
        e1.clockRef = fakeTime;
        e2.clockRef = fakeTime;
        AnimalAwayProbe.chunkCatchUp(e1);
        AnimalAwayProbe.chunkCatchUp(e2);
        boolean[] g2Fail = {true};
        int[] g2Calls = {0};
        long anomaliesBeforeG2 = AnimalAwayProbe.anomaliesForTest();
        Predicate<DesignationZoneAnimal> g2Refresh = z -> {
            g2Calls[0]++;
            if (g2Fail[0]) {
                throw new RuntimeException("refresh boom");
            }
            z.troughs.add(rawTrough());
            return true;
        };
        AnimalAwayProbe.drain(fakeTime[0], loaded, g2Refresh, AnimalAwayProbe.BUDGET_NS);
        expect("G1-2 第 1 幀 refresh 丟 RuntimeException：anomalies 加 1、只補第 1 隻且呼叫次數為 1",
                e1.calls == 1 && !e1.sawTroughs && e2.calls == 0 && AnimalAwayProbe.pendingForTest() == 1
                        && g2Calls[0] == 1 && AnimalAwayProbe.anomaliesForTest() == anomaliesBeforeG2 + 1L);
        g2Fail[0] = false;
        AnimalAwayProbe.drain(fakeTime[0], loaded, g2Refresh, AnimalAwayProbe.BUDGET_NS);
        expect("G1-2 第 2 幀再呼叫一次並成功重建：第 2 隻看得到槽、呼叫次數為 2、anomalies 未再增加",
                e2.calls == 1 && e2.sawTroughs && AnimalAwayProbe.pendingForTest() == 0
                        && g2Calls[0] == 2 && AnimalAwayProbe.anomaliesForTest() == anomaliesBeforeG2 + 1L);

        // 8. G1 同幀去重：回 false 或丟例外在同一幀內每個區最多試一次
        DesignationZoneAnimal g3 = zone(1800, 1800, 10, 10);
        loadedZones.add(g3);
        Fake s1 = animal(1802, 1802, now - 5 * HOUR);
        Fake s2 = animal(1803, 1802, now - 6 * HOUR);
        s1.stepNs = 1_000_000L;
        s2.stepNs = 1_000_000L;
        s1.clockRef = fakeTime;
        s2.clockRef = fakeTime;
        AnimalAwayProbe.chunkCatchUp(s1);
        AnimalAwayProbe.chunkCatchUp(s2);
        int[] g3Calls = {0};
        AnimalAwayProbe.drain(fakeTime[0], loaded, z -> {
            g3Calls[0]++;
            return false;
        }, AnimalAwayProbe.BUDGET_NS);
        expect("G1 同幀去重（回 false）：同一幀內 2 隻共用區只呼叫 refresh 1 次",
                s1.calls == 1 && s2.calls == 1 && AnimalAwayProbe.pendingForTest() == 0 && g3Calls[0] == 1);

        Fake s3 = animal(1804, 1802, now - 5 * HOUR);
        Fake s4 = animal(1805, 1802, now - 6 * HOUR);
        s3.stepNs = 1_000_000L;
        s4.stepNs = 1_000_000L;
        s3.clockRef = fakeTime;
        s4.clockRef = fakeTime;
        AnimalAwayProbe.chunkCatchUp(s3);
        AnimalAwayProbe.chunkCatchUp(s4);
        int[] g3ErrCalls = {0};
        long anomaliesBeforeG3 = AnimalAwayProbe.anomaliesForTest();
        AnimalAwayProbe.drain(fakeTime[0], loaded, z -> {
            g3ErrCalls[0]++;
            throw new RuntimeException("same frame boom");
        }, AnimalAwayProbe.BUDGET_NS);
        expect("G1 同幀去重（丟例外）：同一幀內 2 隻共用區只呼叫 refresh 1 次、anomalies 只加 1",
                s3.calls == 1 && s4.calls == 1 && AnimalAwayProbe.pendingForTest() == 0
                        && g3ErrCalls[0] == 1 && AnimalAwayProbe.anomaliesForTest() == anomaliesBeforeG3 + 1L);
    }

    private static void crossHourNegativeCases(long now) throws Exception {
        IntSupplier origHour = AnimalAwayProbe.gameHour;
        int[] fakeHour = {5};
        AnimalAwayProbe.gameHour = () -> fakeHour[0];
        try {
            // 替身對照：在小時 6 直接執行替身 updateStatsAway 時，lastHourCheck 被寫成 6（解凍後少補跨越的那一小時）。
            Fake directAt6 = animal(102, 102, now - 4 * HOUR);
            directAt6.ownerData = (AnimalData) raw(AnimalData.class);
            directAt6.ownerData.parent = directAt6;
            directAt6.ownerData.lastHourCheck = 2;
            fakeHour[0] = 6;
            directAt6.updateStatsAway(4);
            expect("F3 替身對照：小時 6 直接執行替身 updateStatsAway 時 lastHourCheck == 6",
                    directAt6.ownerData.lastHourCheck == 6);

            // nodefer 替身對照：小時 5 入列當場補完，lastHourCheck 等於 5。
            Fake immediate = animal(102, 102, now - 4 * HOUR);
            immediate.ownerData = (AnimalData) raw(AnimalData.class);
            immediate.ownerData.parent = immediate;
            immediate.ownerData.lastHourCheck = 2;
            fakeHour[0] = 5;
            AnimalAwayProbe.chunkCatchUp(immediate);
            expect("F3 nodefer 替身對照：入列當下補完時 lastHourCheck == 5",
                    immediate.calls == 1 && immediate.ownerData.lastHourCheck == 5);
        } finally {
            AnimalAwayProbe.gameHour = origHour;
        }
    }

    private static void crossHourCases(long now, Predicate<DesignationZoneAnimal> loaded,
            Predicate<DesignationZoneAnimal> refresh) throws Exception {
        IntSupplier origHour = AnimalAwayProbe.gameHour;
        int[] fakeHour = {5};
        AnimalAwayProbe.gameHour = () -> fakeHour[0];
        try {
            // 1. 替身對照：未經過 finish 還原時，在小時 6 補完會將 lastHourCheck 寫成 6
            Fake vanillaLike = animal(102, 102, now - 3 * HOUR);
            vanillaLike.ownerData = (AnimalData) raw(AnimalData.class);
            vanillaLike.ownerData.parent = vanillaLike;
            vanillaLike.ownerData.lastHourCheck = 2;
            fakeHour[0] = 6;
            vanillaLike.updateStatsAway(3);
            expect("F3 替身對照：小時 6 直接呼叫替身補完 lastHourCheck == 6",
                    vanillaLike.ownerData.lastHourCheck == 6);

            // 2. 延後入列小時 5，補完時小時 6 → 補完後 lastHourCheck == 5
            fakeHour[0] = 5;
            Fake crossed = animal(102, 102, now - 4 * HOUR);
            crossed.ownerData = (AnimalData) raw(AnimalData.class);
            crossed.ownerData.parent = crossed;
            crossed.ownerData.lastHourCheck = 2;
            AnimalAwayProbe.chunkCatchUp(crossed);
            fakeHour[0] = 6;
            AnimalAwayProbe.drain(System.nanoTime(), loaded, refresh);
            expect("F3 跨整點：入列小時 5、補完時小時 6 → lastHourCheck == 5",
                    crossed.calls == 1 && crossed.ownerData.lastHourCheck == 5);

            // 3. 入列小時 5，補完時小時仍為 5 → 不動它（等於 updateStatsAway 設的值）
            fakeHour[0] = 5;
            Fake sameHour = animal(102, 102, now - 4 * HOUR);
            sameHour.ownerData = (AnimalData) raw(AnimalData.class);
            sameHour.ownerData.parent = sameHour;
            sameHour.ownerData.lastHourCheck = 2;
            AnimalAwayProbe.chunkCatchUp(sameHour);
            Fake sameOverride = animal(102, 102, now - 4 * HOUR);
            sameOverride.ownerData = (AnimalData) raw(AnimalData.class);
            sameOverride.ownerData.parent = sameOverride;
            sameOverride.ownerData.lastHourCheck = 2;
            sameOverride.hasOverrideLastHourCheck = true;
            sameOverride.overrideLastHourCheck = 77;
            AnimalAwayProbe.chunkCatchUp(sameOverride);
            AnimalAwayProbe.drain(System.nanoTime(), loaded, refresh);
            expect("F3 同整點：小時沒變時保留 updateStatsAway 所設值",
                    sameHour.calls == 1 && sameHour.ownerData.lastHourCheck == 5
                            && sameOverride.calls == 1 && sameOverride.ownerData.lastHourCheck == 77);

            // 4. 動物在補算中死亡、或 run 丟例外時不動 lastHourCheck
            fakeHour[0] = 5;
            Fake diedInRun = animal(102, 102, now - 4 * HOUR);
            diedInRun.ownerData = (AnimalData) raw(AnimalData.class);
            diedInRun.ownerData.parent = diedInRun;
            diedInRun.ownerData.lastHourCheck = 2;
            diedInRun.killOnRun = true;
            AnimalAwayProbe.chunkCatchUp(diedInRun);
            Fake boomInRun = animal(102, 102, now - 4 * HOUR);
            boomInRun.ownerData = (AnimalData) raw(AnimalData.class);
            boomInRun.ownerData.parent = boomInRun;
            boomInRun.ownerData.lastHourCheck = 1;
            boomInRun.toThrow = new IllegalStateException("run boom");
            AnimalAwayProbe.chunkCatchUp(boomInRun);
            fakeHour[0] = 6;
            AnimalAwayProbe.drain(System.nanoTime(), loaded, refresh);
            expect("F3 死亡與 run 例外路徑不動 lastHourCheck",
                    diedInRun.dead && diedInRun.ownerData.lastHourCheck == 6
                            && boomInRun.ownerData.lastHourCheck == 1);

            // 5. restoreCrossedHour 取資料失敗只計 anomalies，不外拋、已解凍、不計 deferFailures
            long anomaliesBefore = AnimalAwayProbe.anomaliesForTest();
            long deferFailBefore = AnimalAwayProbe.deferFailuresForTest();
            fakeHour[0] = 5;
            Fake badData = animal(102, 102, now - 4 * HOUR);
            badData.ownerData = (AnimalData) raw(AnimalData.class);
            badData.ownerData.parent = badData;
            badData.throwGetDataAfterRun = true;
            AnimalAwayProbe.chunkCatchUp(badData);
            fakeHour[0] = 6;
            boolean escaped = false;
            try {
                AnimalAwayProbe.drain(System.nanoTime(), loaded, refresh);
            } catch (RuntimeException e) {
                escaped = true;
            }
            expect("F3 取資料失敗：計 anomalies、不外拋、解凍、不計 deferFailures",
                    !escaped && badData.calls == 1 && !badData.fromMeta
                            && AnimalAwayProbe.anomaliesForTest() == anomaliesBefore + 1L
                            && AnimalAwayProbe.deferFailuresForTest() == deferFailBefore);
        } finally {
            AnimalAwayProbe.gameHour = origHour;
        }
    }

    /** 槽進世界：真 checkZone 以槽所在格找畜牧區。原 checkOverlayAfterAnimalEat 對替身會丟例外，只看登記結果。 */
    private static void troughCase(boolean register) throws Exception {
        DesignationZoneAnimal pen = zone(800, 800, 6, 6);
        IsoFeedingTrough t = rawTrough();
        IsoGridSquare sq = (IsoGridSquare) raw(IsoGridSquare.class);
        sq.x = 802;
        sq.y = 803;
        sq.z = 0;
        t.square = sq;
        try {
            AnimalAwayProbe.troughAddedToWorld(t);
        } catch (RuntimeException expected) {
            // 原版 checkOverlayAfterAnimalEat 需要完整的槽物件
        }
        expect("槽進世界：" + (register ? "登記回所在畜牧區" : "照原版不登記"), pen.troughs.contains(t) == register);
    }

    private static void finish(String mode) {
        if (failed > 0) {
            System.exit(1);
        }
        System.out.println("AnimalCatchUpDeferTest 全數通過（" + mode + "）");
    }

    private static DesignationZoneAnimal zone(int x, int y, int w, int h) throws Exception {
        DesignationZoneAnimal z = (DesignationZoneAnimal) raw(DesignationZoneAnimal.class);
        z.x = x;
        z.y = y;
        z.w = w;
        z.h = h;
        z.z = 0;
        Field troughs = DesignationZoneAnimal.class.getDeclaredField("troughs");
        troughs.setAccessible(true);
        troughs.set(z, new ArrayList<IsoFeedingTrough>());
        DesignationZoneAnimal.designationAnimalZoneList.add(z);
        return z;
    }

    private static IsoFeedingTrough rawTrough() {
        try {
            return (IsoFeedingTrough) raw(IsoFeedingTrough.class);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static Fake animal(float x, float y, long clock) throws Exception {
        Fake f = (Fake) raw(Fake.class);
        f.fx = x;
        f.fy = y;
        f.timeSinceLastUpdate = clock;
        f.startClock = Long.MIN_VALUE;
        return f;
    }

    /** 替身：只覆寫改道與診斷會派送到的方法；updateStatsAway 記下補算當下看不看得到槽並推進時鐘。 */
    public static class Fake extends IsoAnimal {
        float fx, fy;
        int calls, lastHours, order, unloadedCalls;
        long startClock;
        boolean wild, dead, sawTroughs;
        RuntimeException toThrow;
        AnimalData ownerData;
        long stepNs;
        long[] clockRef;
        boolean hasOverrideLastHourCheck;
        int overrideLastHourCheck;
        boolean killOnRun;
        boolean throwGetDataAfterRun;

        /** 僅供編譯；實例一律由 serialization 分配器產生，不跑 IsoAnimal 建構子。 */
        Fake() {
            super((zombie.iso.IsoCell) null);
        }

        @Override
        public void updateStatsAway(int hours) {
            calls++;
            order = ++sequence;
            lastHours = hours;
            startClock = timeSinceLastUpdate;
            if (toThrow != null) {
                throw toThrow;   // 在原版清 fromMeta 之前失敗：解凍要靠 finish
            }
            if (clockRef != null && stepNs > 0L) {
                clockRef[0] += stepNs;
            }
            fromMeta = false;   // 原版第一步
            if (ownerData != null) {
                ownerData.lastHourCheck = hasOverrideLastHourCheck
                        ? overrideLastHourCheck : AnimalAwayProbe.gameHour.getAsInt();
            }
            if (killOnRun) {
                dead = true;
            }
            DesignationZoneAnimal z = DesignationZoneAnimal.getZoneF(fx, fy, 0);
            sawTroughs = z != null && !z.troughs.isEmpty();
            timeSinceLastUpdate += hours * HOUR;
        }

        @Override
        public AnimalData getData() {
            if (throwGetDataAfterRun && calls > 0) {
                throw new IllegalStateException("data boom");
            }
            return ownerData;
        }

        @Override
        public void unloaded() {
            unloadedCalls++;
            timeSinceLastUpdate = GameTime.getInstance().getCalender().getTimeInMillis();
        }

        @Override
        public float getX() {
            return fx;
        }

        @Override
        public float getY() {
            return fy;
        }

        @Override
        public float getZ() {
            return 0;
        }

        @Override
        public boolean isWild() {
            return wild;
        }

        @Override
        public boolean isDead() {
            return dead;
        }

        @Override
        public String getAnimalType() {
            return "cow";
        }

        @Override
        public int getAnimalID() {
            return 9;
        }
    }

    private static Object raw(Class<?> type) throws Exception {
        Constructor<Object> objCtor = Object.class.getDeclaredConstructor();
        Constructor<?> alloc = sun.reflect.ReflectionFactory.getReflectionFactory()
                .newConstructorForSerialization(type, objCtor);
        alloc.setAccessible(true);
        return alloc.newInstance();
    }

    private static void expect(String what, boolean ok) {
        System.out.println((ok ? "acd pass  " : "acd FAIL  ") + what);
        if (!ok) {
            failed++;
        }
    }

    private AnimalCatchUpDeferTest() {}
}
