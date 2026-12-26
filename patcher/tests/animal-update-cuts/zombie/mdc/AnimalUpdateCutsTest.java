package zombie.mdc;

import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

import se.krka.kahlua.vm.LuaClosure;
import zombie.Lua.Event;
import zombie.Lua.LuaEventManager;
import zombie.ai.State;
import zombie.characters.IsoPlayer;
import zombie.characters.animals.AnimalDefinitions;
import zombie.characters.animals.IsoAnimal;
import zombie.characters.animals.behavior.BaseAnimalBehavior;
import zombie.characters.component.CharacterInputComponent;
import zombie.core.skinnedmodel.BaseGrappleable;
import zombie.debug.DebugLog;
import zombie.debug.DebugType;
import zombie.debug.LogSeverity;
import zombie.iso.IsoCell;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoMovingObject;
import zombie.iso.IsoObject;
import zombie.iso.IsoPushableObject;
import zombie.network.GameServer;

/**
 * W136 動物不查鍵盤、W137 推不動的小動物不找鄰居。argv：{@code on}（出貨組態）、{@code off}（兩個 kill switch）、{@code logthrow}
 * （日誌一寫就拋例外，結果和 on 相同）、{@code vanilla}（classpath 不放 dist/java，跑 jar 原版：證明略過的那些呼叫原本就沒有效果）。
 *
 * <p>真的：{@code CharacterInputComponent.frameStep}／{@code updateToggleButtons} 與 11 個按鍵計時器、{@code IsoMovingObject.separate}、
 * 三層 {@code isPushedByForSeparate}、{@code LuaEventManager} 的事件表。替身只數次數、換掉要完整世界才能跑的狀態機與動畫變數。
 */
public final class AnimalUpdateCutsTest {
    private static final java.io.PrintStream OUT = System.out;
    private static final BaseGrappleable NOT_GRAPPLING = new BaseGrappleable();
    private static int failed, logThrows;

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        boolean patched = !mode.equals("vanilla");
        boolean on = mode.equals("on") || mode.equals("logthrow");
        java.nio.file.Path cache = java.nio.file.Files.createTempDirectory("mdc-cuts");
        zombie.ZomboidFileSystem.instance.setCacheDir(cache.toString());
        DebugType.General.setLogSeverity(LogSeverity.All);
        if (mode.equals("logthrow")) {
            DebugLog.getInstance().setStdOut(new OutputStream() {
                @Override
                public void write(int b) {
                    logThrows++;
                    throw new IllegalStateException("log");
                }
            });
        }
        boolean fromJar = CharacterInputComponent.class.getProtectionDomain().getCodeSource().getLocation().getPath().endsWith(".jar");
        expect("CharacterInputComponent 來自" + (patched ? " dist\\java（手術版）" : "測試 jar（原版）"), fromJar != patched);
        if (patched) {
            expect("旗標與 argv 相符", AnimalUpdateCuts.INPUT_ON == on && AnimalUpdateCuts.SEPARATE_ON == on);
            expect("旗標：null／1／on／亂寫→開，0／off／ OFF →關", AnimalUpdateCuts.enabled(null) && AnimalUpdateCuts.enabled("1")
                    && AnimalUpdateCuts.enabled("on") && AnimalUpdateCuts.enabled("x") && !AnimalUpdateCuts.enabled("0")
                    && !AnimalUpdateCuts.enabled("off") && !AnimalUpdateCuts.enabled(" OFF "));
        }
        GameServer.server = true;
        GameServer.mainThread = Thread.currentThread();
        input(on);
        separate(patched, on);
        expect("記 log 拋例外 " + logThrows + " 次", logThrows > 0 == mode.equals("logthrow"));
        if (failed > 0) {
            OUT.println("animal-update-cuts 失敗 " + failed + " 項 mode=" + mode);
            System.exit(1);
        }
        OUT.println("animal-update-cuts OK mode=" + mode);
        System.exit(0);
    }

    // ---- W136 ----

    private static void input(boolean on) throws Exception {
        CountingInput animal = new CountingInput();
        animal.setECSOwnerEntity(small(0F));
        CountingInput player = new CountingInput();
        TestPlayer owner = alloc(TestPlayer.class);
        place(owner, 0F, 0.3F);
        player.setECSOwnerEntity(owner);
        for (int i = 0; i < 100; i++) {
            animal.frameStep();
            player.frameStep();
        }
        expect("動物 100 幀更新按鍵 " + (on ? 0 : 100) + " 次（實際 " + animal.updates + "）", animal.updates == (on ? 0 : 100));
        expect("玩家 100 幀更新按鍵 100 次，三種組態相同（實際 " + player.updates + "）", player.updates == 100);

        // 沒更新過的和真的更新 100 次的，每個查詢（按下、放開、點一下、強制瞄準…）答案都一樣
        CharacterInputComponent updated = new CharacterInputComponent();
        updated.setECSOwnerEntity(small(0F));
        for (int i = 0; i < 100; i++) {
            updated.updateToggleButtons();
        }
        CharacterInputComponent never = new CharacterInputComponent();
        never.setECSOwnerEntity(small(0F));
        int asked = 0;
        List<String> differs = new ArrayList<>();
        for (Method m : CharacterInputComponent.class.getMethods()) {
            if (m.getDeclaringClass() != CharacterInputComponent.class || m.getParameterCount() != 0 || m.getReturnType() != boolean.class
                    || Modifier.isStatic(m.getModifiers()) || m.getName().startsWith("toggle")) {
                continue;
            }
            asked++;
            if (!m.invoke(updated).equals(m.invoke(never))) {
                differs.add(m.getName());
            }
        }
        expect("按鍵查詢 " + asked + " 個，更新過與沒更新過的答案相同（不同：" + differs + "）", asked >= 20 && differs.isEmpty());

        // 模組對動物設了 force 旗標：那一幀照原版更新，該清的清掉（不能用切換鍵的那幾個），留下的也一樣
        int calls = animal.updates;
        for (CharacterInputComponent c : List.of(animal, updated)) {
            c.setForceAim(true);
            c.setForceRun(true);
            c.setForceSprint(true);
        }
        animal.frameStep();
        updated.updateToggleButtons();
        String got = "" + animal.isForceAim() + animal.isForceRun() + animal.isForceSprint();
        expect("模組設了強制瞄準、跑步、衝刺：那一幀照原版更新、結果相同（" + got + "）", animal.updates == calls + 1
                && got.contains("false") && got.equals("" + updated.isForceAim() + updated.isForceRun() + updated.isForceSprint()));

        GameServer.server = false;
        int before = animal.updates;
        animal.frameStep();
        expect("不是伺服器：照原版更新", animal.updates == before + 1);
        GameServer.server = true;
    }

    // ---- W137 ----

    private static void separate(boolean patched, boolean on) throws Exception {
        Field map = LuaEventManager.class.getDeclaredField("EventMap");
        map.setAccessible(true);
        @SuppressWarnings("unchecked")
        HashMap<String, Event> events = (HashMap<String, Event>) map.get(null);
        Event collide = new Event("OnCharacterCollide", 0);
        events.put("OnCharacterCollide", collide);

        // 小動物和一隻小的、一隻大的、一個玩家疊在同一格：原版掃到 3 個都不移動自己
        TestAnimal hen = small(0F);
        TestAnimal chick = small(0.05F);
        TestAnimal cow = big(0.10F);
        TestPlayer player = alloc(TestPlayer.class);
        place(player, 0.15F, 0.3F);
        together(hen, chick, cow, player);
        float x = hen.getNextX(), y = hen.getNextY();
        for (int i = 0; i < 100; i++) {
            run(patched, hen);
        }
        expect("小動物：掃 " + (on ? 0 : 100) + " 次、碰撞事件 " + (on ? 0 : 300) + " 次（沒有人監聽），位置不變（實際 " + hen.scans + "、" + hen.collides + "）",
                hen.scans == (on ? 0 : 100) && hen.collides == (on ? 0 : 300) && hen.getNextX() == x && hen.getNextY() == y);

        // 大動物、玩家掃到小動物：照原版
        float cowX = cow.getNextX();
        run(patched, cow);
        expect("大型動物照原版掃（位移 " + (cow.getNextX() - cowX) + "）", cow.scans == 1 && cow.collides == 3 && cow.getNextX() != cowX);
        float playerX = player.getNextX();
        player.separate();
        expect("玩家照原版掃：碰到兩隻小的一隻大的，被大的推開（位移 " + (player.getNextX() - playerX) + "）",
                player.collides == 3 && player.getNextX() != playerX);

        // 有模組監聽碰撞事件、世界裡有可推動物件、不是伺服器：都照原版掃
        collide.callbacks.add(alloc(LuaClosure.class));
        int scans = hen.scans, collides = hen.collides;
        run(patched, hen);
        expect("有人監聽 OnCharacterCollide：照原版掃、事件照送", hen.scans == scans + 1 && hen.collides == collides + 3);
        collide.callbacks.clear();
        run(patched, hen);
        expect("監聽移除後：" + (on ? "又不掃" : "照掃"), hen.scans == scans + (on ? 1 : 2));
        scans = hen.scans;
        hen.cell.getPushableObjectList().add(alloc(IsoPushableObject.class));
        run(patched, hen);
        expect("有可推動物件：照原版掃", hen.scans == scans + 1);
        hen.cell.getPushableObjectList().clear();
        GameServer.server = false;
        run(patched, hen);
        expect("不是伺服器：照原版掃", hen.scans == scans + 2);
        GameServer.server = true;
    }

    private static void run(boolean patched, TestAnimal a) {
        if (patched) {
            AnimalUpdateCuts.separate(a);
        } else {
            a.separate();
        }
    }

    // ---- 替身 ----

    static final class CountingInput extends CharacterInputComponent {
        int updates;

        @Override
        public void updateToggleButtons() {
            updates++;
            super.updateToggleButtons();
        }
    }

    static final class TestAnimal extends IsoAnimal {
        int scans, collides;
        IsoCell cell;

        TestAnimal() { super(null); }

        @Override
        public void separate() {
            scans++;
            super.separate();
        }

        @Override
        public void collideWith(IsoObject o) { collides++; }

        @Override
        public IsoCell getCell() { return cell; }

        @Override
        public boolean isCurrentState(State s) { return false; }

        @Override
        public boolean isGhostMode() { return false; }

        @Override
        public BaseGrappleable getWrappedGrappleable() { return NOT_GRAPPLING; }

        @Override
        public zombie.iso.Vector2 getForwardDirection() { return new zombie.iso.Vector2(1F, 0F); }

        @Override
        public float getVariableFloat(String key, float def) { return def; }

        @Override
        public boolean getVariableBoolean(String key) { return false; }
    }

    static final class TestPlayer extends IsoPlayer {
        int collides;

        TestPlayer() { super((IsoCell) null); }

        @Override
        public void collideWith(IsoObject o) { collides++; }

        @Override
        public boolean isCurrentState(State s) { return false; }

        @Override
        public boolean isGhostMode() { return false; }

        @Override
        public BaseGrappleable getWrappedGrappleable() { return NOT_GRAPPLING; }

        @Override
        public zombie.iso.Vector2 getForwardDirection() { return new zombie.iso.Vector2(1F, 0F); }

        @Override
        public float getVariableFloat(String key, float def) { return def; }

        @Override
        public boolean getVariableBoolean(String key) { return false; }
    }

    private static TestAnimal small(float dx) throws Exception { return animal(dx, false); }

    private static TestAnimal big(float dx) throws Exception { return animal(dx, true); }

    private static TestAnimal animal(float dx, boolean collidable) throws Exception {
        TestAnimal a = alloc(TestAnimal.class);
        a.adef = new AnimalDefinitions();
        a.adef.collidable = collidable;
        a.cell = alloc(IsoCell.class);
        set(IsoCell.class, a.cell, "pushableObjectList", new ArrayList<IsoPushableObject>());
        set(IsoCell.class, a.cell, "drag", new se.krka.kahlua.vm.KahluaTable[4]);   // isBuildDragMode 查詢用
        set(IsoAnimal.class, a, "behavior", new BaseAnimalBehavior(a));
        place(a, dx, 0.4F);
        return a;
    }

    private static void place(IsoPlayer o, float dx, float width) throws Exception {
        set(IsoObject.class, o, "ecsComponentMap", new HashMap<>());
        o.setX(100.5F + dx);
        o.setY(100.5F);
        o.setNextX(100.5F + dx);
        o.setNextY(100.5F);
        set(IsoMovingObject.class, o, "width", width);
        set(IsoMovingObject.class, o, "solid", true);
    }

    private static void together(IsoMovingObject... all) throws Exception {
        IsoGridSquare sq = alloc(IsoGridSquare.class);
        set(IsoGridSquare.class, sq, "movingObjects", new ArrayList<IsoMovingObject>());
        set(IsoGridSquare.class, sq, "nav", new IsoGridSquare[8]);
        for (IsoMovingObject o : all) {
            sq.getMovingObjects().add(o);
            set(IsoMovingObject.class, o, "current", sq);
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

    private static void expect(String what, boolean ok) {
        OUT.println((ok ? "auc pass  " : "auc FAIL  ") + what);
        if (!ok) {
            failed++;
        }
    }
}
