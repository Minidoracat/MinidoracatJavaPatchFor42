package zombie.mdc;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipFile;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import zombie.characterTextures.BloodBodyPartType;
import zombie.characters.BodyDamage.BodyDamage;
import zombie.characters.BodyDamage.BodyPart;
import zombie.characters.BodyDamage.BodyPartType;
import zombie.characters.IsoGameCharacter;
import zombie.characters.IsoPlayer;
import zombie.characters.IsoZombie;
import zombie.characters.animals.IsoAnimal;
import zombie.characters.skills.PerkFactory;
import zombie.debug.DebugLog;
import zombie.debug.DebugType;
import zombie.debug.LogSeverity;
import zombie.network.GameClient;
import zombie.network.GameServer;

/**
 * W122 跌倒後把髒污送給本人與附近玩家（FallDirtSync）行為驗證。
 *
 * <p>測試 JVM 跑不了真的跌倒（衣物、身體部位、網路），所以把 dist 內手術後的 {@code IsoGameCharacter.fallenOnKnees(Z)V} 與 jar
 * 內原版各自原樣搬進一個 static 方法（slot 0 的 this 變成第一個參數，locals 與 frames 不變），把 19 個外部效果與亂數呼叫 1:1 換成
 * 本類別的替身並記錄：{@code isGodMod}、{@code helmetFall}、{@code addDirt}、{@code dropHandItems}×2、{@code addHole}、
 * {@code Rand.Next(II)}×5（回下界）、{@code Rand.NextBool(I)}×4（記參數；4＋Nimble 照腳本、其他回 false）、{@code Rand.Next(I)}、
 * {@code getBodyDamage}、{@code BodyDamage.getBodyPart}、{@code getBodyPartClothingDefense}（回 100，跳過流血段）。
 * 手術後的 4 個 {@code FallDirtSync.nextBool} 不換：真的 helper 經真的 {@code Rand.NextBool} 取亂數，{@code RandStandard} 的
 * {@code Random} 換成 {@link ScriptedRandom}，只對 helper 來的呼叫照同一份腳本回（可設定丟例外）。
 * 原版 {@code getPerkLevel}（Nimble 設 3）、手術後的 {@code FallDirtSync.getPerkLevel}、{@code GameClient.client}、{@code GameServer.server}、
 * {@code DebugOptions} 都是真的；{@code syncVisuals}、{@code getPerkLevel} 由 {@link RecordingPlayer} 覆寫，可設定丟例外。
 * argv：jar、dist、{@code on}／{@code off}／{@code logthrow}（日誌一寫就丟例外，獨立 JVM），自驗旗標。
 */
public final class FallDirtSyncTest {
    static final String GC = "zombie/characters/IsoGameCharacter";
    static final String SELF = "zombie/mdc/FallDirtSyncTest";
    static final String HELPER = "zombie/mdc/FallDirtSync";
    static final String PERK_DESC = "(Lzombie/characters/skills/PerkFactory$Perk;)I";
    static final int NIMBLE = 3;
    static final String ROLL = "nextBool " + (4 + NIMBLE);
    static final String LINE = "[FallDirtSync] requested player=faller";
    /** DebugLog 初始化後會把 System.out 換成自己的 log stream：結果行寫到原本的 stdout。 */
    private static final PrintStream OUT = System.out;

    static final List<String> events = new ArrayList<>();
    static boolean godMode;
    static boolean hit;
    static Throwable logThrow;
    static RuntimeException rollThrow;
    private static int failed;

    /** 覆寫 syncVisuals 記事件、getPerkLevel 可丟例外；Unsafe 配置，不跑建構子。 */
    public static final class RecordingPlayer extends IsoPlayer {
        Throwable throwOnSync;
        RuntimeException throwOnPerk;

        RecordingPlayer() {
            super(null);
        }

        @Override
        public void syncVisuals() {
            events.add("syncVisuals");
            if (throwOnSync instanceof RuntimeException e) {
                throw e;
            }
            if (throwOnSync instanceof Error e) {
                throw e;
            }
        }

        @Override
        public int getPerkLevel(PerkFactory.Perk perk) {
            if (throwOnPerk != null) {
                throw throwOnPerk;
            }
            return super.getPerkLevel(perk);
        }
    }

    // ---- 替身（同形：receiver → 第一個參數）----
    public static boolean godMod(IsoGameCharacter c) {
        return godMode;
    }

    public static boolean helmetFall(IsoGameCharacter c, boolean b) {
        events.add("helmetFall");
        return false;
    }

    public static void addDirt(IsoGameCharacter c, BloodBodyPartType part, Integer amount, boolean b) {
        events.add("addDirt " + part + " " + amount);
    }

    public static void dropHandItems(IsoGameCharacter c) {
        events.add("dropHandItems");
    }

    public static boolean addHole(IsoGameCharacter c, BloodBodyPartType part) {
        events.add("addHole " + part);
        return false;
    }

    public static int next(int lo, int hi) {
        return lo;
    }

    public static int next(int n) {
        return 0;
    }

    public static boolean nextBool(int n) {
        events.add("nextBool " + n);
        return n == 4 + NIMBLE && hit;
    }

    /** 裝進 {@code RandStandard} 的亂數來源：直接由 {@code FallDirtSync.nextBool} 呼叫的 {@code Rand.NextBool} 照腳本（同上），其他照常。 */
    static final class ScriptedRandom extends java.util.Random {
        @Override
        public int nextInt(int bound) {
            boolean fromHelper = StackWalker.getInstance().walk(s -> s
                    .dropWhile(f -> !(f.getClassName().equals("zombie.core.random.Rand") && f.getMethodName().equals("NextBool")))
                    .skip(1).findFirst()
                    .map(f -> f.getClassName().equals("zombie.mdc.FallDirtSync") && f.getMethodName().equals("nextBool"))
                    .orElse(false));
            if (!fromHelper) {
                return super.nextInt(bound);
            }
            events.add("nextBool " + bound);
            if (bound == 4 + NIMBLE && rollThrow != null) {
                throw rollThrow;
            }
            return bound == 4 + NIMBLE && hit ? 0 : 1;   // Rand.NextBool(n) ＝ nextInt(n) == 0
        }
    }

    public static BodyDamage bodyDamage(IsoGameCharacter c) {
        return null;
    }

    public static BodyPart bodyPart(BodyDamage d, BodyPartType t) {
        return null;
    }

    public static float defense(IsoGameCharacter c, Integer part, boolean a, boolean b) {
        events.add("defense");
        return 100.0F;
    }

    public static void main(String[] args) throws Exception {
        zombie.core.random.RandStandard.INSTANCE.init();   // DebugLog 第一次寫行時經 GameClient → ServerOptions 呼叫 Rand
        Field randField = zombie.core.random.RandAbstract.class.getDeclaredField("rand");
        randField.setAccessible(true);
        randField.set(zombie.core.random.RandStandard.INSTANCE, new ScriptedRandom());
        String jar = args[0];
        Path dist = Path.of(args[1]);
        String mode = args[2];
        boolean on = !"off".equals(mode);
        expect("自驗：argv=" + mode + " 與實際旗標相符（-Dmdc.fallDirtSync=" + System.getProperty("mdc.fallDirtSync") + "）",
                FallDirtSync.ENABLED == on);
        expect("parseEnabled：null/1/on/亂寫→on、0/off/ OFF →off",
                FallDirtSync.parseEnabled(null) && FallDirtSync.parseEnabled("1") && FallDirtSync.parseEnabled("on")
                        && FallDirtSync.parseEnabled("x") && !FallDirtSync.parseEnabled("0")
                        && !FallDirtSync.parseEnabled("off") && !FallDirtSync.parseEnabled(" OFF "));

        byte[] vanillaGc;
        try (ZipFile zf = new ZipFile(jar)) {
            vanillaGc = zf.getInputStream(zf.getEntry(GC + ".class")).readAllBytes();
        }
        int[] vanillaCalls = new int[4];
        int[] patchedCalls = new int[4];
        Method vanilla = transplant(vanillaGc, "zombie/mdc/W122VanillaFall", vanillaCalls);
        Method patched = transplant(Files.readAllBytes(dist.resolve(GC + ".class")), "zombie/mdc/W122PatchedFall", patchedCalls);
        expect("搬移：原版換 19 個、手術後換 15 個外部效果與亂數呼叫（helper 的 nextBool 不換）；原版 1 個 invokevirtual getPerkLevel、"
                        + "0 個 FallDirtSync；手術後 0 個原呼叫、1 個 FallDirtSync.getPerkLevel、4 個 FallDirtSync.nextBool",
                vanillaCalls[0] == 19 && patchedCalls[0] == 15 && vanillaCalls[1] == 1 && vanillaCalls[2] == 0 && vanillaCalls[3] == 0
                        && patchedCalls[1] == 0 && patchedCalls[2] == 1 && patchedCalls[3] == 4);

        GameClient.client = false;
        GameServer.server = true;
        if ("logthrow".equals(mode)) {
            logThrow(vanilla, patched);
        } else {
            behaviour(vanilla, patched, on, mode);
        }
        if (failed > 0) {
            OUT.println("fall-dirt-sync FAIL " + failed);
            System.exit(1);
        }
        OUT.println("fall-dirt-sync OK mode=" + mode);
    }

    private static void behaviour(Method vanilla, Method patched, boolean on, String mode) throws Exception {
        ByteArrayOutputStream log = captureLog();
        RecordingPlayer player = player(5, "faller");

        // 原版前提（紅燈）：沒中破洞不同步、中了恰 1 次且在 addHole 之後
        List<String> vMiss = run(vanilla, player, false);
        List<String> vHit = run(vanilla, player, true);
        expect("原版沒中：4 次 addDirt、" + ROLL + " 是最後一筆、零 syncVisuals got=" + vMiss,
                count(vMiss, "addDirt ") == 4 && !vMiss.contains("syncVisuals") && vMiss.get(vMiss.size() - 1).equals(ROLL));
        expect("原版中破洞：syncVisuals 恰 1 次、在 addHole 之後 got=" + vHit,
                count(vHit, "syncVisuals") == 1 && vHit.indexOf("syncVisuals") > vHit.indexOf("addHole Hand_L")
                        && vHit.indexOf("addHole Hand_L") > 0);

        List<String> wantMiss = on ? withSync(vMiss) : vMiss;
        long req0 = FallDirtSync.requestedForTest();
        List<String> pMiss = run(patched, player, false);
        expect((on ? "on 沒中：" + ROLL + " 之後多一個 syncVisuals，其餘逐筆同原版" : "off 沒中：與原版逐筆相同") + " got=" + pMiss,
                pMiss.equals(wantMiss));
        List<String> pHit = run(patched, player, true);
        expect((on ? "on 中破洞：" : "off 中破洞：") + "與原版逐筆相同（syncVisuals 只有原版那 1 次）got=" + pHit, pHit.equals(vHit));
        expect("requested 計數：" + (on ? "+1" : "不變"), FallDirtSync.requestedForTest() == req0 + (on ? 1 : 0));

        // 走不到改道點或不該送的身分：與原版逐筆相同、計數不動，而且不留下待判定的玩家
        long reqBase = FallDirtSync.requestedForTest();
        long anomBase = FallDirtSync.anomaliesForTest();
        godMode = true;
        expect("god mode：兩份都沒有任何事件", run(vanilla, player, false).isEmpty() && run(patched, player, false).isEmpty());
        godMode = false;
        GameClient.client = true;
        expect("客戶端：兩份都沒有任何事件", run(vanilla, player, true).isEmpty() && run(patched, player, true).isEmpty());
        GameClient.client = false;
        IsoZombie zombie = withNimble(alloc(IsoZombie.class));
        for (boolean h : new boolean[]{false, true}) {
            expect("殭屍（hit=" + h + "）：與原版相同", run(patched, zombie, h).equals(run(vanilla, zombie, h)));
        }
        IsoAnimal animal = withNimble(alloc(IsoAnimal.class));
        animal.onlineId = 7;
        expect("動物（真 IsoAnimal）沒中：與原版相同", run(patched, animal, false).equals(run(vanilla, animal, false)));
        RecordingPlayer offline = player(-1, "offline");
        for (boolean h : new boolean[]{false, true}) {
            expect("onlineId=-1（hit=" + h + "）：與原版相同", run(patched, offline, h).equals(run(vanilla, offline, h)));
        }
        GameServer.server = false;
        for (boolean h : new boolean[]{false, true}) {
            expect("單機 GameServer.server=false（hit=" + h + "）：與原版相同", run(patched, player, h).equals(run(vanilla, player, h)));
        }
        GameServer.server = true;
        expect("以上身分 requested 與 anomalies 都不變",
                FallDirtSync.requestedForTest() == reqBase && FallDirtSync.anomaliesForTest() == anomBase);

        // 原版 getPerkLevel 丟例外：原樣外拋、不同步；下一次跌倒照常
        player.throwOnPerk = new IllegalArgumentException("w122-perk");
        Throwable perkErr = null;
        try {
            run(patched, player, false);
        } catch (IllegalArgumentException e) {
            perkErr = e;
        }
        List<String> perkEvents = new ArrayList<>(events);
        player.throwOnPerk = null;
        expect("getPerkLevel 丟例外：原樣外拋、沒有 syncVisuals、沒有亂數（實際=" + perkErr + " got=" + perkEvents + "）",
                perkErr != null && !perkEvents.contains("syncVisuals") && !perkEvents.contains(ROLL)
                        && FallDirtSync.requestedForTest() == reqBase);
        expect("getPerkLevel 丟例外後下一次跌倒照常", run(patched, player, false).equals(wantMiss)
                && FallDirtSync.requestedForTest() == reqBase + (on ? 1 : 0));
        reqBase = FallDirtSync.requestedForTest();

        // 破洞判定的亂數丟例外：原樣外拋、不同步；記下的玩家在取亂數前已清掉，不留到下一次跌倒
        rollThrow = new IllegalStateException("w122-roll");
        Throwable rollErr = null;
        try {
            run(patched, player, false);
        } catch (IllegalStateException e) {
            rollErr = e;
        }
        List<String> rollEvents = new ArrayList<>(events);
        rollThrow = null;
        expect("破洞判定亂數丟例外：原樣外拋、沒有 syncVisuals（實際=" + rollErr + " got=" + rollEvents + "）",
                rollErr != null && rollEvents.contains(ROLL) && !rollEvents.contains("syncVisuals")
                        && FallDirtSync.requestedForTest() == reqBase);
        expect("亂數丟例外後下一次跌倒照常（只有這次的 " + (on ? "1" : "0") + " 次同步）",
                run(patched, player, false).equals(wantMiss) && FallDirtSync.requestedForTest() == reqBase + (on ? 1 : 0));
        reqBase = FallDirtSync.requestedForTest();

        // syncVisuals 丟 RuntimeException：不外拋、原版照跑完、記 anomaly
        FallDirtSync.resetRateForTest();
        player.throwOnSync = new IllegalStateException("w122-test");
        List<String> pThrow = run(patched, player, false);
        expect("syncVisuals 丟 IllegalStateException：不外拋、" + (on ? "anomalies +1" : "anomalies 不變") + " got=" + pThrow,
                pThrow.equals(wantMiss) && FallDirtSync.anomaliesForTest() == anomBase + (on ? 1 : 0)
                        && FallDirtSync.requestedForTest() == reqBase);
        player.throwOnSync = new OutOfMemoryError("w122-test");
        Throwable err = null;
        try {
            run(patched, player, false);
        } catch (OutOfMemoryError e) {
            err = e;
        }
        expect("syncVisuals 丟 Error：" + (on ? "原樣外拋" : "off 不呼叫、不外拋") + "（實際=" + err + "）",
                on ? err == player.throwOnSync : err == null);
        player.throwOnSync = null;

        // 全服每秒上限（契約值 10 次／1 秒，不讀產品常數）：同一秒內連跌 12 次，多出的 2 次照原版不送
        FallDirtSync.resetRateForTest();
        long reqRate = FallDirtSync.requestedForTest();
        long thrRate = FallDirtSync.throttledForTest();
        int syncs = 0;
        for (int i = 0; i < 12; i++) {
            syncs += count(run(patched, player, false), "syncVisuals");
        }
        expect("同一秒連跌 12 次：" + (on ? "requested +10、throttled +2" : "零同步") + "（syncVisuals " + syncs + "）",
                on ? syncs == 10 && FallDirtSync.requestedForTest() == reqRate + 10
                        && FallDirtSync.throttledForTest() == thrRate + 2
                        : syncs == 0 && FallDirtSync.throttledForTest() == thrRate);
        // 時間窗本身用給定的時間值測，不靠 sleep：恰滿 1 秒才歸還名額，時間值 0 也算有效
        FallDirtSync.resetRateForTest();
        int burst = allowedAt(0L, 10);
        boolean early = FallDirtSync.allowRate(999_999_999L);
        int refill = allowedAt(1_000_000_000L, 11);
        expect("時間 0 起 10 次全放、差 1 ns 滿 1 秒的第 11 次拒絕、恰滿 1 秒再放 10 次後第 11 次拒絕（" + burst + "/" + early + "/" + refill + "）",
                burst == 10 && !early && refill == 10);
        // 錯開：只歸還到期的名額
        FallDirtSync.resetRateForTest();
        long t0 = 5_000_000_000L;
        int first = allowedAt(t0, 1);
        int mid = allowedAt(t0 + 600_000_000L, 9);
        int cross = allowedAt(t0 + 1_100_000_000L, 2);
        int late = allowedAt(t0 + 1_600_000_000L, 10);
        expect("錯開：t0 1 次、+0.6 秒 9 次、+1.1 秒 2 次只放 1 次、+1.6 秒 10 次只放 9 次（" + first + "/" + mid + "/" + cross + "/" + late + "）",
                first == 1 && mid == 9 && cross == 1 && late == 9);
        FallDirtSync.resetRateForTest();

        // 日誌限量：連跌 25 次（每次重設每秒上限），requested 行 20、suppressed 5
        FallDirtSync.resetLogWindowForTest();
        long reqBefore = FallDirtSync.requestedForTest();
        long suppressedBefore = FallDirtSync.suppressedForTest();
        int linesBefore = count(log.toString(StandardCharsets.UTF_8), LINE);
        for (int i = 0; i < 25; i++) {
            FallDirtSync.resetRateForTest();
            run(patched, player, false);
        }
        int lines = count(log.toString(StandardCharsets.UTF_8), LINE) - linesBefore;
        expect("連跌 25 次：" + (on ? "requested +25、行 20、suppressed +5" : "requested 不變、零行") + "（行 " + lines + "）",
                on ? FallDirtSync.requestedForTest() == reqBefore + 25 && lines == 20
                        && FallDirtSync.suppressedForTest() == suppressedBefore + 5
                        : FallDirtSync.requestedForTest() == reqBefore && lines == 0
                        && FallDirtSync.suppressedForTest() == suppressedBefore);

        String text = log.toString(StandardCharsets.UTF_8);
        expect("首次生效行恰一次、帶 mode=" + mode, count(text, "[FallDirtSync] 首次生效") == 1 && text.contains("mode=" + mode));
        expect(on ? "anomaly 行帶例外類別、requested 行帶 throttled=2" : "off：零 requested 行、零 anomaly 行",
                on ? text.contains("[FallDirtSync] anomaly reason=IllegalStateException") && text.contains(" throttled=2 ")
                        : count(text, "[FallDirtSync] requested ") == 0 && count(text, "[FallDirtSync] anomaly ") == 0);
    }

    /** 獨立 JVM：第一次跌倒前就讓日誌一寫就丟例外，首次生效行與 requested 行都爆掉時原版照跑完；最後改丟 OOM，照常外拋。 */
    private static void logThrow(Method vanilla, Method patched) throws Exception {
        DebugType.General.setLogSeverity(LogSeverity.All);
        DebugLog.getInstance().setStdOut(new OutputStream() {
            @Override
            public void write(int b) {
                fire();
            }

            @Override
            public void write(byte[] b, int off, int len) {
                fire();
            }

            private void fire() {
                if (logThrow instanceof RuntimeException e) {
                    throw e;
                }
                if (logThrow instanceof Error e) {
                    throw e;
                }
            }
        });
        logThrow = new IllegalStateException("w122 logthrow");
        expect("logthrow 自驗：DebugLog.log 丟 IllegalStateException（實際=" + selfCheck() + "）", selfCheck() instanceof IllegalStateException);

        RecordingPlayer player = player(5, "faller");
        List<String> wantMiss = withSync(run(vanilla, player, false));
        long req = FallDirtSync.requestedForTest();
        long anom = FallDirtSync.anomaliesForTest();
        Throwable thrown = null;
        List<String> first = null;
        try {
            first = run(patched, player, false);
        } catch (Throwable t) {
            thrown = t;
        }
        expect("logthrow 第一次跌倒：首次生效行與 requested 行都爆掉，不外拋、照送、requested +1、anomalies +2 got=" + first + " 拋=" + thrown,
                thrown == null && wantMiss.equals(first) && FallDirtSync.requestedForTest() == req + 1
                        && FallDirtSync.anomaliesForTest() == anom + 2);
        List<String> second = run(patched, player, false);
        expect("logthrow 第二次跌倒：首次生效行不重試，anomalies 只 +1 got=" + second,
                wantMiss.equals(second) && FallDirtSync.requestedForTest() == req + 2 && FallDirtSync.anomaliesForTest() == anom + 3);

        logThrow = new OutOfMemoryError("w122 logthrow");
        expect("logthrow 自驗：DebugLog.log 丟 OutOfMemoryError", selfCheck() == logThrow);
        Throwable oom = null;
        try {
            run(patched, player, false);
        } catch (OutOfMemoryError e) {
            oom = e;
        }
        expect("日誌丟 OutOfMemoryError：照常外拋（同步已送出、requested +1）（實際=" + oom + "）",
                oom == logThrow && events.contains("syncVisuals") && FallDirtSync.requestedForTest() == req + 3);
        logThrow = null;
    }

    private static Throwable selfCheck() {
        try {
            DebugLog.log("[FallDirtSyncTest] self-check");
        } catch (Throwable t) {
            return t;
        }
        return null;
    }

    /** 沒中破洞時 W122 在破洞判定（最後一筆）之後補送一次。 */
    private static List<String> withSync(List<String> vanillaEvents) {
        List<String> out = new ArrayList<>(vanillaEvents);
        out.add(out.lastIndexOf(ROLL) + 1, "syncVisuals");
        return out;
    }

    private static List<String> run(Method fall, IsoGameCharacter self, boolean hitHole) throws Exception {
        events.clear();
        hit = hitHole;
        try {
            fall.invoke(null, self, false);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Error error) {
                throw error;
            }
            throw (Exception) cause;
        }
        return new ArrayList<>(events);
    }

    private static RecordingPlayer player(int onlineId, String name) throws Exception {
        RecordingPlayer p = withNimble(alloc(RecordingPlayer.class));
        p.onlineId = (short) onlineId;
        p.username = name;
        return p;
    }

    private static <T extends IsoGameCharacter> T withNimble(T c) throws Exception {
        IsoGameCharacter.PerkInfo info = c.new PerkInfo();
        info.perk = PerkFactory.Perks.Nimble;
        info.level = NIMBLE;
        ArrayList<IsoGameCharacter.PerkInfo> perks = new ArrayList<>();
        perks.add(info);
        Field f = IsoGameCharacter.class.getDeclaredField("perkList");
        f.setAccessible(true);
        f.set(c, perks);
        return c;
    }

    /**
     * 把 fallenOnKnees 原樣搬成 {@code public static run(IsoGameCharacter, boolean)}，換掉外部效果與亂數呼叫。
     * calls[0]＝換掉的呼叫數，calls[1]＝原版 invokevirtual getPerkLevel 數，calls[2]＝FallDirtSync.getPerkLevel 數，
     * calls[3]＝FallDirtSync.nextBool 數（不換，留給真的 helper）。
     */
    static Method transplant(byte[] classBytes, String name, int[] calls) throws Exception {
        ClassNode src = new ClassNode();
        new ClassReader(classBytes).accept(src, 0);
        MethodNode m = src.methods.stream().filter(x -> x.name.equals("fallenOnKnees") && x.desc.equals("(Z)V")).findFirst()
                .orElseThrow();
        m.access = Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC;
        m.name = "run";
        m.desc = "(L" + GC + ";Z)V";
        m.localVariables = null;
        for (AbstractInsnNode in : m.instructions.toArray()) {
            if (!(in instanceof MethodInsnNode mi)) {
                continue;
            }
            boolean virt = mi.getOpcode() == Opcodes.INVOKEVIRTUAL;
            String to = null;
            String toDesc = null;
            if (virt && mi.owner.equals(GC) && mi.name.equals("isGodMod")) {
                to = "godMod";
            } else if (virt && mi.owner.equals(GC) && mi.name.equals("helmetFall")) {
                to = "helmetFall";
            } else if (virt && mi.owner.equals(GC) && mi.name.equals("addDirt")) {
                to = "addDirt";
            } else if (virt && mi.owner.equals(GC) && mi.name.equals("dropHandItems")) {
                to = "dropHandItems";
            } else if (virt && mi.owner.equals(GC) && mi.name.equals("addHole")) {
                to = "addHole";
            } else if (virt && mi.owner.equals(GC) && mi.name.equals("getBodyDamage")) {
                to = "bodyDamage";
            } else if (virt && mi.owner.equals(GC) && mi.name.equals("getBodyPartClothingDefense")) {
                to = "defense";
            } else if (virt && mi.owner.equals("zombie/characters/BodyDamage/BodyDamage") && mi.name.equals("getBodyPart")) {
                to = "bodyPart";
            } else if (mi.owner.equals("zombie/core/random/Rand") && mi.name.equals("Next")
                    && (mi.desc.equals("(II)I") || mi.desc.equals("(I)I"))) {
                to = "next";
                toDesc = mi.desc;
            } else if (mi.owner.equals("zombie/core/random/Rand") && mi.name.equals("NextBool") && mi.desc.equals("(I)Z")) {
                to = "nextBool";
                toDesc = mi.desc;
            } else if (mi.owner.equals(HELPER) && mi.name.equals("nextBool") && mi.desc.equals("(I)Z")) {
                calls[3]++;
            } else if (virt && mi.owner.equals(GC) && mi.name.equals("getPerkLevel") && mi.desc.equals(PERK_DESC)) {
                calls[1]++;
            } else if (mi.owner.equals(HELPER) && mi.name.equals("getPerkLevel")) {
                calls[2]++;
            }
            if (to != null) {
                calls[0]++;
                if (toDesc == null) {
                    toDesc = "(L" + mi.owner + ";" + mi.desc.substring(1);
                }
                m.instructions.set(mi, new MethodInsnNode(Opcodes.INVOKESTATIC, SELF, to, toDesc, false));
            }
        }
        ClassNode out = new ClassNode();
        out.version = src.version;
        out.access = Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER;
        out.name = name;
        out.superName = "java/lang/Object";
        out.methods.add(m);
        ClassWriter cw = new ClassWriter(0);
        out.accept(cw);
        byte[] bytes = cw.toByteArray();
        Class<?> cls = new ClassLoader(FallDirtSyncTest.class.getClassLoader()) {
            Class<?> define() {
                return defineClass(name.replace('/', '.'), bytes, 0, bytes.length);
            }
        }.define();
        return cls.getMethod("run", IsoGameCharacter.class, boolean.class);
    }

    private static int allowedAt(long now, int tries) {
        int allowed = 0;
        for (int i = 0; i < tries; i++) {
            allowed += FallDirtSync.allowRate(now) ? 1 : 0;
        }
        return allowed;
    }

    private static int count(List<String> list, String prefix) {
        int n = 0;
        for (String s : list) {
            if (s.startsWith(prefix)) {
                n++;
            }
        }
        return n;
    }

    private static int count(String text, String needle) {
        int n = 0;
        for (int i = text.indexOf(needle); i >= 0; i = text.indexOf(needle, i + 1)) {
            n++;
        }
        return n;
    }

    private static ByteArrayOutputStream captureLog() {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        DebugType.General.setLogSeverity(LogSeverity.All);
        DebugLog.getInstance().setStdOut(buf);
        return buf;
    }

    @SuppressWarnings({"deprecation", "removal", "unchecked"})
    private static <T> T alloc(Class<T> type) throws Exception {
        Field theUnsafe = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        return (T) ((sun.misc.Unsafe) theUnsafe.get(null)).allocateInstance(type);
    }

    private static void expect(String what, boolean ok) {
        OUT.println((ok ? "fds pass  " : "fds FAIL  ") + what);
        if (!ok) {
            failed++;
        }
    }
}
