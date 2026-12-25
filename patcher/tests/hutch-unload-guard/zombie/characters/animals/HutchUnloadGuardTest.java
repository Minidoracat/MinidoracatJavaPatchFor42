package zombie.characters.animals;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Stream;

import zombie.ZomboidFileSystem;
import zombie.ai.State;
import zombie.ai.astar.AStarPathFinderResult;
import zombie.ai.states.animals.AnimalFollowWallState;
import zombie.ai.states.animals.AnimalPathFindState;
import zombie.ai.states.animals.AnimalWalkState;
import zombie.characters.IsoGameCharacter;
import zombie.characters.animals.behavior.BaseAnimalBehavior;
import zombie.characters.animals.behavior.BehaviorAction;
import zombie.characters.animals.datas.AnimalData;
import zombie.characters.ecs.ECSComponent;
import zombie.core.logger.ZLogger;
import zombie.core.skinnedmodel.advancedanimation.IAnimationVariableSlot;
import zombie.debug.DebugLog;
import zombie.debug.DebugType;
import zombie.debug.LogSeverity;
import zombie.iso.IsoCell;
import zombie.iso.IsoChunk;
import zombie.iso.IsoGridSquare;
import zombie.iso.objects.IsoHutch;
import zombie.mdc.HutchUnloadGuardAccess;

/**
 * W133 區塊卸載時正要進雞舍的動物（issue #13）。argv：{@code on}／{@code off}／{@code logthrow}／{@code vanilla}，自驗旗標；
 * {@code vanilla} 的 classpath 不放 dist/java，跑測試 jar 的原版。
 *
 * <p>真的：{@code AnimalPopulationManager.removeChunkFromWorld}、{@code n_addAnimal} 到 {@code AnimalCell}／{@code AnimalChunk}
 * 的儲存、三個走路類狀態的 {@code exit}、{@code BaseAnimalBehavior}、{@code IsoHutch.addAnimalInside}、
 * {@code IsoMovingObject.removeFromSquare}。替身：動物（Unsafe 配置的子類）只換掉要完整世界才能跑的 {@code unloaded}、
 * {@code setDefaultState}（直接跑目前狀態的真 {@code exit}）、{@code removeFromWorld}、{@code removeFromUpdateLists} 與動畫變數；
 * 雞舍只換掉送封包的 {@code sync}。
 */
public final class HutchUnloadGuardTest {
    private static final PrintStream OUT = System.out;
    private static int failed;
    private static boolean patched;
    private static boolean on;
    private static Path cache;

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        cache = Files.createTempDirectory("mdc-hutch");
        ZomboidFileSystem.instance.setCacheDir(cache.toString());   // DebugLog 會在快取目錄開檔，不要寫進家目錄
        try {
            scenarios(mode);
        } finally {
            deleteCache();
        }
        finish(mode);
    }

    private static void scenarios(String mode) throws Exception {
        patched = !mode.equals("vanilla");
        on = mode.equals("on") || mode.equals("logthrow");
        boolean fromJar = AnimalPopulationManager.class.getProtectionDomain().getCodeSource().getLocation().getPath().endsWith(".jar");
        expect("AnimalPopulationManager 來自" + (patched ? " dist\\java（手術版）" : "測試 jar（原版）"), fromJar != patched);
        if (patched) {
            expect("旗標與 argv 相符", HutchUnloadGuardAccess.enabled() == on);
            expect("parseEnabled：null／1／on／亂寫→開，0／off／ OFF →關", HutchUnloadGuardAccess.parse(null)
                    && HutchUnloadGuardAccess.parse("1") && HutchUnloadGuardAccess.parse("on") && HutchUnloadGuardAccess.parse("x")
                    && !HutchUnloadGuardAccess.parse("0") && !HutchUnloadGuardAccess.parse("off") && !HutchUnloadGuardAccess.parse(" OFF "));
        }
        MigrationGroupDefinitions.migrationDef = new HashMap<>();
        if (mode.equals("logthrow")) {
            logThrows();
            return;
        }
        atTheDoor();
        if (on) {
            logBudget();
            countingFails();
        }
        crowd();
        vanillaWouldNotEnter();
        otherActions();
        walksInAgain();
        noBehavior();
    }

    /** 同一格 1、2、3、4：2 號走到門口。原版與 off：2 號兩份、3 號不見；on：每隻恰一份。 */
    private static void atTheDoor() throws Exception {
        for (State state : walking()) {
            World w = new World();
            for (int id = 1; id <= 4; id++) {
                w.animal(id, w.yard);
            }
            w.animals.get(1).goingIn(w.hutch, state);
            long[] before = counts();
            w.unload();
            String at = state.getClass().getSimpleName();
            if (on) {
                expect(at + "：on 四隻各恰一份、雞舍裡沒有", w.stored().equals(List.of(1, 2, 3, 4)) && w.inside().isEmpty());
                expect(at + "：on 2 號的待辦清掉、仍在格子上、轉身速度還原", !w.animals.get(1).own.isDoingBehavior
                        && w.animals.get(1).own.behaviorAction == null && w.animals.get(1).own.behaviorObject == null
                        && w.yard.getMovingObjects().size() == 4 && w.animals.get(1).turn == 0.25F);
                expect(at + "：on 計數 cancelled+1、atDoor+1", delta(before, 1, 1));
            } else {
                expect(at + "：2 號在外面與雞舍各一份、3 號兩邊都沒有（重現 issue）；實際 stored=" + w.stored() + " inside=" + w.inside(),
                        w.stored().equals(List.of(1, 2, 4)) && w.inside().equals(List.of(2)));
                expect(at + "：計數不動", delta(before, 0, 0));
            }
            expect(at + "：走訪到的動物照原版各跑一次 unloaded、切狀態、移出更新清單", w.animals.stream()
                    .allMatch(a -> a.exits == (on || a.id != 3 ? 1 : 0) && a.unloads == a.exits && a.updateListRemovals == a.exits));
        }
    }

    /** 兩格各 9 隻、單號都在門口（18 隻）。 */
    private static void crowd() throws Exception {
        World w = new World();
        for (int id = 1; id <= 18; id++) {
            Bird b = w.animal(id, id <= 9 ? w.yard : w.other);
            if (id % 2 == 1) {
                b.goingIn(w.hutch, AnimalPathFindState.instance());
            }
        }
        long[] before = counts();
        w.unload();
        int doubled = 0;
        int lost = 0;
        for (int id = 1; id <= 18; id++) {
            int copies = w.copies(id);
            doubled += copies > 1 ? 1 : 0;
            lost += copies == 0 ? 1 : 0;
        }
        OUT.println("  18 隻：外面 " + w.stored().size() + "、雞舍 " + w.inside().size() + "、兩份 " + doubled + "、不見 " + lost);
        if (on) {
            expect("18 隻：on 不多不少，cancelled+9、atDoor+9", doubled == 0 && lost == 0 && w.stored().size() == 18
                    && w.inside().isEmpty() && delta(before, 9, 9));
        } else {
            // 第一格 5 隻走進去、後面跟著 4 隻雙號；第二格 4 隻走進去、後面跟著 4 隻雙號
            expect("18 隻：多出 9 份、弄丟 8 隻（負對照）", doubled == 9 && lost == 8);
        }
    }

    /** 原版本來就不會進雞舍的情形：三種組態的動物份數相同，走路中的連待辦欄位也相同。 */
    private static void vanillaWouldNotEnter() throws Exception {
        record Case(String what, Consumer<World> setup, boolean walking) {}
        List<Case> cases = List.of(
                new Case("雞舍關著", w -> set(IsoHutch.class, w.hutch, "open", false), true),
                new Case("雞舍滿了", World::fill, true),
                new Case("離雞舍 2 格以上", w -> w.animals.get(0).setCurrent(w.far), true),
                new Case("雞舍不在格子上", w -> w.hutch.square = null, true),
                new Case("待辦沒有雞舍", w -> w.animals.get(0).own.behaviorObject = null, true),
                new Case("還沒開始走", w -> w.animals.get(0).state = null, false));
        for (Case c : cases) {
            World w = new World();
            w.animal(1, w.yard).goingIn(w.hutch, AnimalWalkState.instance());
            w.animal(2, w.yard);
            c.setup.accept(w);
            int insideBefore = w.inside().size();
            long[] before = counts();
            w.unload();
            expect(c.what + "：兩隻各恰一份、沒進雞舍", w.stored().equals(List.of(1, 2)) && w.inside().size() == insideBefore);
            BaseAnimalBehavior b = w.animals.get(0).own;
            boolean cleared = !b.isDoingBehavior && b.behaviorAction == null && b.behaviorObject == null;
            expect(c.what + "：待辦" + (c.walking ? "三種組態都清掉" : "只有 on 清掉（原版留著舊雞舍）"), cleared == (c.walking || on));
            expect(c.what + "：on 只計 cancelled、不計 atDoor", delta(before, on ? 1 : 0, 0));
        }
    }

    /** 其他十種待辦，以及已經結束的 ENTERHUTCH：切狀態那一刻看到的待辦和卸載前相同。 */
    private static void otherActions() throws Exception {
        for (BehaviorAction action : BehaviorAction.values()) {
            World w = new World();
            Bird bird = w.animal(1, w.yard);
            Object target = new Object();
            List<String> seen = new ArrayList<>();
            bird.own = new BaseAnimalBehavior(bird) {
                @Override
                public void doBehaviorAction() {
                    seen.add(this.isDoingBehavior + " " + this.behaviorAction + " " + (this.behaviorObject == target));
                }
            };
            boolean finished = action == BehaviorAction.ENTERHUTCH;
            bird.own.isDoingBehavior = !finished;
            bird.own.behaviorAction = action;
            bird.own.behaviorObject = target;
            bird.state = AnimalWalkState.instance();
            long[] before = counts();
            w.unload();
            expect(action + (finished ? "（已結束）" : "") + "：不碰，實際=" + seen,
                    seen.equals(List.of(!finished + " " + action + " true")) && w.stored().equals(List.of(1)) && delta(before, 0, 0));
        }
    }

    /**
     * 平常走進雞舍不受影響；on 取消之後把待辦重新排給同一隻，照樣進得去。這裡手動排待辦、直接給走路狀態；載回後原版自己重新
     * 排待辦走進去，由實機情境驗（docs/patches.md 2ep）。
     */
    private static void walksInAgain() throws Exception {
        World w = new World();
        Bird bird = w.animal(1, w.yard);
        if (on) {
            bird.goingIn(w.hutch, AnimalPathFindState.instance());
            w.unload();
            expect("取消後：在外面一份", w.stored().equals(List.of(1)) && w.inside().isEmpty());
        }
        bird.own.hutchPathTimer = 5.0F;
        expect("雞舍開著：原版 canGoToHutch 重新排待辦", bird.own.canGoToHutch(w.hutch, false)
                && bird.own.isDoingBehavior && bird.own.behaviorAction == BehaviorAction.ENTERHUTCH);
        bird.state = AnimalWalkState.instance();
        long[] before = counts();
        bird.setDefaultState();
        expect("走到門口（沒有卸載）：照原版進雞舍一次、離開格子、不計數", w.inside().equals(List.of(1))
                && w.yard.getMovingObjects().isEmpty() && bird.worldRemovals == 1 && delta(before, 0, 0));
    }

    /** 計數那一步出錯（雞舍沒有定義）：待辦已經取消，照原版切狀態、每隻恰一份，記一次 anomaly。 */
    private static void countingFails() throws Exception {
        World w = new World();
        w.animal(1, w.yard).goingIn(w.hutch, AnimalWalkState.instance());
        w.animal(2, w.yard);
        set(IsoHutch.class, w.hutch, "maxAnimals", 0);
        long[] before = counts();
        long anomalies = HutchUnloadGuardAccess.anomalies();
        w.unload();
        expect("計數出錯：不外拋、兩隻各恰一份、cancelled+1、anomalies+1", w.stored().equals(List.of(1, 2)) && w.inside().isEmpty()
                && w.animals.getFirst().exits == 1 && delta(before, 1, 0) && HutchUnloadGuardAccess.anomalies() == anomalies + 1);
    }

    private static void noBehavior() throws Exception {
        World w = new World();
        w.animal(1, w.yard).own = null;
        w.animal(2, w.yard);
        w.unload();
        expect("沒有 behavior 的動物：照原版、後面的照常", w.stored().equals(List.of(1, 2)));
    }

    /** 前面的情境每取消一筆印一行；湊滿 20 行後停，滿 5 分鐘再放一行，沒印到的由下一次卸載補印累計。 */
    private static void logBudget() throws Exception {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        DebugType.General.setLogSeverity(LogSeverity.All);
        DebugLog.getInstance().setStdOut(buf);
        long t = System.nanoTime() - 2 * HutchUnloadGuardAccess.INTERVAL_NS;
        for (int i = 0; i < 40; i++) {
            HutchUnloadGuardAccess.report("budget", t);
        }
        int burst = lines(buf, "budget");
        HutchUnloadGuardAccess.report("budget", t + HutchUnloadGuardAccess.INTERVAL_NS - 1);
        int early = lines(buf, "budget");
        HutchUnloadGuardAccess.report("budget", t + HutchUnloadGuardAccess.INTERVAL_NS);
        int due = lines(buf, "budget");
        expect("紀錄上限：連同前面取消的共 20 行就停、滿 5 分鐘再一行（實際 " + burst + "／" + early + "／" + due + "）",
                burst == 20 - HutchUnloadGuardAccess.cancelled() && burst > 0 && early == burst && due == burst + 1);
        World w = new World();
        w.animal(1, w.yard);
        w.unload();
        int quiet = lines(buf, "total");
        HutchUnloadGuardAccess.report("budget", t + HutchUnloadGuardAccess.INTERVAL_NS);
        w.unload();
        w.unload();
        expect("沒有漏印就不補；有漏印時下一次卸載補一行累計、只補一次（實際 " + quiet + "／" + lines(buf, "total") + "）",
                quiet == 0 && lines(buf, "total") == 1);
    }

    private static int lines(ByteArrayOutputStream buf, String what) {
        return (int) buf.toString(StandardCharsets.UTF_8).lines().filter(l -> l.contains("[HutchUnloadGuard] " + what + " cancelled=")).count();
    }

    private static void logThrows() throws Exception {
        DebugType.General.setLogSeverity(LogSeverity.All);
        consoleThrows(() -> new IllegalStateException("w133 logthrow"));
        boolean throwing = false;
        try {
            DebugLog.log("self-check");
        } catch (IllegalStateException e) {
            throwing = true;
        }
        expect("logthrow 自驗：DebugLog.log 會丟例外", throwing);
        long anomalies = HutchUnloadGuardAccess.anomalies();
        atTheDoor();
        expect("日誌丟例外：不外拋、照樣取消，anomalies +4（首次生效 1 行＋取消 3 行）", HutchUnloadGuardAccess.anomalies() == anomalies + 4);
        consoleThrows(() -> new NoClassDefFoundError("w133 logthrow"));
        atTheDoor();
        expect("日誌丟 LinkageError：同上，anomalies 再 +3", HutchUnloadGuardAccess.anomalies() == anomalies + 7);
        consoleThrows(() -> new OutOfMemoryError("w133 logthrow"));
        World w = new World();
        w.animal(1, w.yard).goingIn(w.hutch, AnimalWalkState.instance());
        boolean fatal = false;
        try {
            w.unload();
        } catch (OutOfMemoryError e) {
            fatal = true;
        }
        expect("日誌丟 OutOfMemoryError：照常往外丟、不計 anomaly", fatal && HutchUnloadGuardAccess.anomalies() == anomalies + 7);
    }

    private static void consoleThrows(Supplier<Throwable> fault) {
        DebugLog.getInstance().setStdOut(new OutputStream() {
            @Override
            public void write(int b) {
                HutchUnloadGuardTest.<RuntimeException>sneaky(fault.get());
            }
        });
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> void sneaky(Throwable t) throws T {
        throw (T) t;
    }

    // ---- 世界替身 ----

    private static List<State> walking() {
        return List.of(AnimalPathFindState.instance(), AnimalWalkState.instance(), AnimalFollowWallState.instance());
    }

    /** 一個 8×8 區塊、一座開著的雞舍、三個格子；動物資料儲存用真的 {@code AnimalManagerWorker}（單一 cell、已載入）。 */
    private static final class World {
        final IsoChunk chunk = alloc(IsoChunk.class);
        final TestHutch hutch = alloc(TestHutch.class);
        final List<Bird> animals = new ArrayList<>();
        final AnimalCell cell = new AnimalCell().init(0, 0);
        final IsoGridSquare yard;
        final IsoGridSquare other;
        final IsoGridSquare far;

        World() {
            chunk.squares = new IsoGridSquare[1][64];
            yard = square(2, 2);
            other = square(4, 2);
            far = square(7, 7);
            hutch.square = square(3, 2);
            hutch.animalInside = new HashMap<>();
            hutch.deadBodiesInside = new HashMap<>();
            hutch.animalOutside = new ArrayList<>();
            set(IsoHutch.class, hutch, "open", true);
            set(IsoHutch.class, hutch, "maxAnimals", 20);
            set(IsoHutch.class, hutch, "maxNestBox", 1);
            set(IsoHutch.class, hutch, "nestBoxes",
                    new HashMap<>(java.util.Map.of(0, new IsoHutch.NestBox(0), 1, new IsoHutch.NestBox(1))));
            cell.loaded = true;
            cell.chunks = new AnimalChunk[1024];
            AnimalManagerWorker worker = AnimalManagerWorker.getInstance();
            worker.minX = worker.minY = 0;
            worker.width = worker.height = 1;
            worker.cells = new AnimalCell[] {cell};
        }

        private IsoGridSquare square(int x, int y) {
            IsoGridSquare sq = alloc(IsoGridSquare.class);
            sq.x = x;
            sq.y = y;
            sq.chunk = chunk;
            set(IsoGridSquare.class, sq, "movingObjects", new ArrayList<>());
            set(IsoGridSquare.class, sq, "staticMovingObjects", new ArrayList<>());
            chunk.squares[0][y * 8 + x] = sq;
            return sq;
        }

        Bird animal(int id, IsoGridSquare sq) {
            Bird b = alloc(Bird.class);
            b.id = id;
            b.adef = alloc(AnimalDefinitions.class);
            b.adef.turnDelta = 0.25F;
            b.farm = alloc(AnimalData.class);
            b.farm.setPreferredHutchPosition(id - 1);
            b.farm.setHutchPosition(-1);
            b.own = new BaseAnimalBehavior(b);
            b.setCurrent(sq);
            b.setMovingSquareNow();
            hutch.animalOutside.add(b);
            animals.add(b);
            return b;
        }

        void fill() {
            for (int i = 0; i < 20; i++) {
                Bird b = alloc(Bird.class);
                b.id = 100 + i;
                hutch.animalInside.put(i, b);
            }
        }

        void unload() {
            AnimalPopulationManager.getInstance().removeChunkFromWorld(chunk);
        }

        List<Integer> stored() {
            List<Integer> ids = new ArrayList<>();
            for (AnimalChunk c : cell.chunks) {
                if (c != null) {
                    c.animals.forEach(v -> v.animals.forEach(a -> ids.add(((Bird) a).id)));
                }
            }
            ids.sort(null);
            return ids;
        }

        List<Integer> inside() {
            return hutch.animalInside.values().stream().map(a -> ((Bird) a).id).sorted().toList();
        }

        int copies(int id) {
            return (int) (stored().stream().filter(i -> i == id).count() + inside().stream().filter(i -> i == id).count());
        }
    }

    public static final class TestHutch extends IsoHutch {
        /** 僅供編譯；實例由 Unsafe 配置。 */
        TestHutch() {
            super((IsoCell) null);
        }

        @Override
        public void sync() {
        }
    }

    public static final class Bird extends IsoAnimal {
        int id;
        int unloads;
        int exits;
        int updateListRemovals;
        int worldRemovals;
        float turn;
        State state;
        AnimalData farm;
        BaseAnimalBehavior own;

        /** 僅供編譯；實例由 Unsafe 配置。 */
        Bird() {
            super((IsoCell) null);
        }

        void goingIn(IsoHutch hutch, State walking) {
            own.isDoingBehavior = true;
            own.behaviorAction = BehaviorAction.ENTERHUTCH;
            own.behaviorObject = hutch;
            state = walking;
        }

        @Override
        public void setDefaultState() {
            exits++;
            State leaving = state;
            state = null;
            if (leaving != null) {
                leaving.exit(this);
            }
        }

        @Override
        public void setStateMachineLocked(boolean locked) {
        }

        /** 沒有網路元件：{@code isLocal()} 照原版回 true（伺服器自己的動物）。 */
        @Override
        public HashMap<Class<? extends ECSComponent>, ECSComponent> getECSComponentMap() {
            return new HashMap<>();
        }

        @Override
        public boolean isCurrentState(State s) {
            return state == s;
        }

        @Override
        public void unloaded() {
            unloads++;
        }

        @Override
        public void removeFromUpdateLists() {
            updateListRemovals++;
        }

        @Override
        public void removeFromWorld() {
            worldRemovals++;
        }

        @Override
        public BaseAnimalBehavior getBehavior() {
            return own;
        }

        @Override
        public AnimalData getData() {
            return farm;
        }

        @Override
        public int getAnimalID() {
            return id;
        }

        @Override
        public void setTurnDelta(float t) {
            turn = t;
        }

        @Override
        public float getForwardDirectionX() {
            return 0.0F;
        }

        @Override
        public float getForwardDirectionY() {
            return 0.0F;
        }

        @Override
        public IAnimationVariableSlot setVariable(String key, boolean value) {
            return null;
        }

        @Override
        public AStarPathFinderResult getFinder() {
            return new AStarPathFinderResult();
        }
    }

    // ---- 工具 ----

    private static long[] counts() {
        return patched ? new long[] {HutchUnloadGuardAccess.cancelled(), HutchUnloadGuardAccess.atDoor()} : new long[2];
    }

    private static boolean delta(long[] before, long cancelled, long atDoor) {
        long[] now = counts();
        return now[0] == before[0] + cancelled && now[1] == before[1] + atDoor;
    }

    private static void set(Class<?> owner, Object target, String name, Object value) {
        try {
            Field f = owner.getDeclaredField(name);
            f.setAccessible(true);
            f.set(target, value);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    @SuppressWarnings({"unchecked", "deprecation", "removal"})
    private static <T> T alloc(Class<T> type) {
        try {
            Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            return (T) ((sun.misc.Unsafe) f.get(null)).allocateInstance(type);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void expect(String what, boolean ok) {
        OUT.println((ok ? "hug pass  " : "hug FAIL  ") + what);
        if (!ok) {
            failed++;
        }
    }

    private static void deleteCache() throws Exception {
        Field f = DebugLog.class.getDeclaredField("logFileLogger");
        f.setAccessible(true);
        if (f.get(DebugLog.getInstance()) instanceof ZLogger own) {
            own.close();
        }
        try (Stream<Path> files = Files.walk(cache)) {
            files.sorted(java.util.Comparator.reverseOrder()).map(Path::toFile).forEach(java.io.File::delete);
        }
        expect("暫存目錄刪乾淨了", !Files.exists(cache));
    }

    private static void finish(String mode) {
        if (failed > 0) {
            OUT.println("HutchUnloadGuardTest 失敗 " + failed + " 項（" + mode + "）");
            System.exit(1);
        }
        OUT.println("HutchUnloadGuardTest 全數通過（" + mode + "）");
        System.exit(0);
    }

    private HutchUnloadGuardTest() {}
}
