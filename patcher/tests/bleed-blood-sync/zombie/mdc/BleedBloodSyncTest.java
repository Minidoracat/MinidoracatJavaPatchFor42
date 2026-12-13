package zombie.mdc;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipFile;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import zombie.CombatManager;
import zombie.GameTime;
import zombie.characterTextures.BloodBodyPartType;
import zombie.characters.BodyDamage.BodyDamage;
import zombie.characters.BodyDamage.BodyPart;
import zombie.characters.BodyDamage.BodyPartType;
import zombie.characters.IsoGameCharacter;
import zombie.characters.IsoPlayer;
import zombie.characters.IsoZombie;
import zombie.characters.animals.IsoAnimal;
import zombie.core.skinnedmodel.population.OutfitRNG;
import zombie.core.skinnedmodel.visual.HumanVisual;
import zombie.core.skinnedmodel.visual.ItemVisuals;
import zombie.debug.DebugLog;
import zombie.debug.DebugType;
import zombie.debug.LogSeverity;
import zombie.inventory.InventoryItem;
import zombie.inventory.types.HandWeapon;
import zombie.network.GameClient;
import zombie.network.GameServer;
import zombie.scripting.objects.Item;

/**
 * W123 流血沾到衣物的血送回本人與附近玩家（BleedBloodSync）行為驗證。
 *
 * <p>把 jar 原版與 dist 手術後的 {@code BodyPart.DamageUpdate()V} 各自原樣搬成 static 方法（slot 0 的 this 變第一個參數，
 * locals 與 frames 不變），換成替身的是 139 個外部呼叫：{@code GameTime.getInstance}／{@code getMultiplier}（各 57）、
 * {@code CombatManager.getInstance}／{@code applyDamage}（各 7）、{@code IsoGameCharacter.getBodyDamage}（1）、
 * {@code BodyDamage.ReduceGeneralHealth}（1）、{@code LuaEventManager.triggerEvent}（1）、
 * {@code Rand.AdjustForFramerate}（4）、{@code Rand.NextBool}（1，照腳本）、{@code Rand.Next(I)}（3）。
 * {@code addBlood} 不換：{@link RecordingPlayer} 覆寫 {@code addBlood} 與 {@code syncVisuals} 記事件，原版與 helper 都經
 * 虛擬分派走到它。{@code BodyDamage} 以 Unsafe 配置並填入 17 個空 {@code BodyPart}，跑真的 {@code calculateOverallHealth()}，
 * 並以 {@code overallBodyHealth} 從哨兵值變掉證明原版有執行且同步在算完血量之後。
 * argv：jar、dist、{@code on}／{@code off}／{@code logthrow}（日誌一寫就丟例外，獨立 JVM），自驗旗標。
 */
public final class BleedBloodSyncTest {
    static final String BP = "zombie/characters/BodyDamage/BodyPart";
    static final String BD = "zombie/characters/BodyDamage/BodyDamage";
    static final String GC = "zombie/characters/IsoGameCharacter";
    static final String SELF = "zombie/mdc/BleedBloodSyncTest";
    static final String HELPER = "zombie/mdc/BleedBloodSync";
    static final String ADD_BLOOD_DESC = "(Lzombie/characterTextures/BloodBodyPartType;ZZZ)V";
    static final String LINE = "[BleedBloodSync] requested player=bleeder";
    static final float SENTINEL_HEALTH = 42.5F;
    /** DebugLog 初始化後會把 System.out 換成自己的 log stream：結果行寫到原本的 stdout。 */
    private static final PrintStream OUT = System.out;

    static final List<String> events = new ArrayList<>();
    static boolean hit;
    static Throwable logThrow;
    private static int failed;

    /** 覆寫 addBlood 與 syncVisuals 記事件，並可設定丟例外；Unsafe 配置，不跑建構子。 */
    public static final class RecordingPlayer extends IsoPlayer {
        RuntimeException throwOnBlood;
        Throwable throwOnSync;
        float healthAtSync = Float.NaN;

        RecordingPlayer() {
            super(null);
        }

        @Override
        public void addBlood(BloodBodyPartType part, boolean scratched, boolean bitten, boolean allLayers) {
            events.add("addBlood " + part + " " + scratched + " " + bitten + " " + allLayers);
            if (throwOnBlood != null) {
                throw throwOnBlood;
            }
        }

        @Override
        public void syncVisuals() {
            events.add("syncVisuals");
            BodyDamage bd = getBodyDamage();
            healthAtSync = bd == null ? Float.NaN : bd.getOverallBodyHealth();
            if (throwOnSync instanceof RuntimeException e) {
                throw e;
            }
            if (throwOnSync instanceof Error e) {
                throw e;
            }
        }
    }

    // ---- 替身（同形：receiver → 第一個參數）----
    public static GameTime gameTime() {
        return null;
    }

    public static float multiplier(GameTime gt) {
        return 1.0F;
    }

    public static CombatManager combatManager() {
        return null;
    }

    public static void applyDamage(CombatManager cm, BodyPart bp, float dmg) {
        events.add("applyDamage");
    }

    public static BodyDamage bodyDamage(IsoGameCharacter c) {
        return null;
    }

    public static void reduceGeneralHealth(BodyDamage bd, float dmg) {
        events.add("reduceGeneralHealth");
    }

    public static void triggerEvent(String name, Object a, Object b, Object c) {
        events.add("triggerEvent " + name + " " + b);
    }

    public static int adjustForFramerate(int n) {
        return n;
    }

    public static boolean nextBool(int n) {
        events.add("nextBool " + n);
        return hit;
    }

    public static int next(int n) {
        return 1;
    }

    public static void main(String[] args) throws Exception {
        zombie.core.random.RandStandard.INSTANCE.init();   // DebugLog 第一次寫行時經 GameClient → ServerOptions 呼叫 Rand
        OutfitRNG.setSeed(1L);
        String jar = args[0];
        Path dist = Path.of(args[1]);
        String mode = args[2];
        boolean on = !"off".equals(mode);
        expect("自驗：argv=" + mode + " 與實際旗標相符（-Dmdc.bleedBloodSync=" + System.getProperty("mdc.bleedBloodSync") + "）",
                BleedBloodSync.ENABLED == on);
        expect("parseEnabled：null/1/on/亂寫→on、0/off/ OFF →off",
                BleedBloodSync.parseEnabled(null) && BleedBloodSync.parseEnabled("1") && BleedBloodSync.parseEnabled("on")
                        && BleedBloodSync.parseEnabled("x") && !BleedBloodSync.parseEnabled("0")
                        && !BleedBloodSync.parseEnabled("off") && !BleedBloodSync.parseEnabled(" OFF "));

        byte[] vanillaBp;
        try (ZipFile zf = new ZipFile(jar)) {
            vanillaBp = zf.getInputStream(zf.getEntry(BP + ".class")).readAllBytes();
        }
        int[] vanillaCalls = new int[3];
        int[] patchedCalls = new int[3];
        Method vanilla = transplant(vanillaBp, "zombie/characters/BodyDamage/W123VanillaDamageUpdate", vanillaCalls);
        Method patched = transplant(Files.readAllBytes(dist.resolve(BP + ".class")),
                "zombie/characters/BodyDamage/W123PatchedDamageUpdate", patchedCalls);
        expect("搬移：原版與手術後各換 139 個外部呼叫；原版 1 個 invokevirtual addBlood、0 個 BleedBloodSync.addBlood；"
                        + "手術後 0 個原呼叫、1 個 BleedBloodSync.addBlood",
                vanillaCalls[0] == 139 && patchedCalls[0] == 139 && vanillaCalls[1] == 1 && vanillaCalls[2] == 0
                        && patchedCalls[1] == 0 && patchedCalls[2] == 1);

        GameClient.client = false;
        GameServer.server = true;
        if ("logthrow".equals(mode)) {
            logThrow(vanilla, patched);
        } else {
            behaviour(vanilla, patched, on, mode);
        }
        if (failed > 0) {
            OUT.println("bleed-blood-sync FAIL " + failed);
            System.exit(1);
        }
        OUT.println("bleed-blood-sync OK mode=" + mode);
    }

    private static void behaviour(Method vanilla, Method patched, boolean on, String mode) throws Exception {
        ByteArrayOutputStream log = captureLog();
        RecordingPlayer player = player(5, "bleeder");
        BodyDamage bd = bodyDamageFor(player);
        BodyPart forearm = bleedingPart(player, BodyPartType.ForeArm_L);
        BodyPart thigh = bleedingPart(player, BodyPartType.UpperLeg_R);

        // 1. 原版負對照：中了加血、在 bd.calculateOverallHealth() 之後檢查完整事件清單（零 syncVisuals，血量從哨兵值變掉）
        bd.setOverallBodyHealth(SENTINEL_HEALTH);
        events.clear();
        invokeDamage(vanilla, forearm, true);
        bd.calculateOverallHealth();
        List<String> vHit = new ArrayList<>(events);
        expect("1. 原版負對照：中了加血、calculateOverallHealth 後零 syncVisuals 且血量更新 got=" + vHit + " health=" + bd.getOverallBodyHealth(),
                vHit.contains("nextBool 1000") && vHit.contains("addBlood ForeArm_L false false true")
                        && !vHit.contains("syncVisuals") && bd.getOverallBodyHealth() == 100.0F);

        // 2. on 中：DamageUpdate 事件逐筆同原版（加血點不送），補送點恰 1 次 syncVisuals 且在算完血量之後，requested +1；再補送一次不送
        long req0 = BleedBloodSync.requestedForTest();
        bd.setOverallBodyHealth(SENTINEL_HEALTH);
        player.healthAtSync = Float.NaN;
        List<String> pHit = runDamage(patched, forearm, true);
        expect("2a. " + mode + " 中：DamageUpdate 事件逐筆同原版（加血點不送）got=" + pHit,
                pHit.equals(vHit) && BleedBloodSync.hasPendingForTest() == on);
        events.clear();
        BleedBloodSync.calculateOverallHealth(bd);
        List<String> flush1 = new ArrayList<>(events);
        expect("2b. " + mode + " 補送點：" + (on ? "恰 1 次 syncVisuals 且在算完血量之後、requested +1" : "零 syncVisuals、requested 不變")
                        + " flush=" + flush1 + " health=" + bd.getOverallBodyHealth() + " healthAtSync=" + player.healthAtSync,
                bd.getOverallBodyHealth() == 100.0F && !BleedBloodSync.hasPendingForTest()
                        && (on ? flush1.equals(List.of("syncVisuals")) && player.healthAtSync == 100.0F
                                && BleedBloodSync.requestedForTest() == req0 + 1
                                : flush1.isEmpty() && BleedBloodSync.requestedForTest() == req0));
        bd.setOverallBodyHealth(SENTINEL_HEALTH);
        events.clear();
        BleedBloodSync.calculateOverallHealth(bd);
        expect("2c. 再補送一次不送（血量照算、零 syncVisuals）",
                bd.getOverallBodyHealth() == 100.0F && events.isEmpty()
                        && BleedBloodSync.requestedForTest() == req0 + (on ? 1 : 0));

        // 3. on 沒中：原版與手術版皆於健康計算後比對完整事件清單、零同步
        long reqMiss = BleedBloodSync.requestedForTest();
        bd.setOverallBodyHealth(SENTINEL_HEALTH);
        events.clear();
        invokeDamage(vanilla, forearm, false);
        bd.calculateOverallHealth();
        List<String> vMiss = new ArrayList<>(events);
        bd.setOverallBodyHealth(SENTINEL_HEALTH);
        events.clear();
        invokeDamage(patched, forearm, false);
        BleedBloodSync.calculateOverallHealth(bd);
        List<String> pMiss = new ArrayList<>(events);
        expect("3. " + mode + " 沒中：事件同原版、零同步 got=" + pMiss,
                pMiss.equals(vMiss) && !vMiss.contains("addBlood ForeArm_L false false true")
                        && !pMiss.contains("syncVisuals") && !BleedBloodSync.hasPendingForTest()
                        && bd.getOverallBodyHealth() == 100.0F && BleedBloodSync.requestedForTest() == reqMiss);

        // 4. 同一次兩個部位都中：原版與手術版都跑同一組兩部位事件、在 calculateOverallHealth 後擷取完整清單比對
        long reqTwo = BleedBloodSync.requestedForTest();
        bd.setOverallBodyHealth(SENTINEL_HEALTH);
        events.clear();
        invokeDamage(vanilla, forearm, true);
        invokeDamage(vanilla, thigh, true);
        bd.calculateOverallHealth();
        List<String> vTwo = new ArrayList<>(events);
        bd.setOverallBodyHealth(SENTINEL_HEALTH);
        events.clear();
        invokeDamage(patched, forearm, true);
        invokeDamage(patched, thigh, true);
        BleedBloodSync.calculateOverallHealth(bd);
        List<String> pTwo = new ArrayList<>(events);
        List<String> wantTwo = on ? withTailSync(vTwo) : vTwo;
        expect("4. 同一次兩個部位都中：" + (on ? "只在原版完整事件尾端多 1 個 syncVisuals、requested +1" : "與原版完整事件逐筆相同")
                        + " got=" + pTwo,
                count(vTwo, "addBlood ") == 2 && !vTwo.contains("syncVisuals")
                        && pTwo.equals(wantTwo) && bd.getOverallBodyHealth() == 100.0F
                        && !BleedBloodSync.hasPendingForTest()
                        && BleedBloodSync.requestedForTest() == reqTwo + (on ? 1 : 0));

        // 6. 不該送的身分各自同原版、計數不動：殭屍、真 IsoAnimal、onlineId=-1、GameServer.server=false
        long reqId = BleedBloodSync.requestedForTest();
        long anomId = BleedBloodSync.anomaliesForTest();

        IsoZombie zombieV = zombieWithVisuals();
        BodyDamage bdZV = bodyDamageFor(zombieV);
        BodyPart bpZV = bleedingPart(zombieV, BodyPartType.ForeArm_L);
        events.clear();
        invokeDamage(vanilla, bpZV, true);
        bdZV.calculateOverallHealth();
        List<String> evZV = new ArrayList<>(events);
        IsoZombie zombieP = zombieWithVisuals();
        BodyDamage bdZP = bodyDamageFor(zombieP);
        BodyPart bpZP = bleedingPart(zombieP, BodyPartType.ForeArm_L);
        events.clear();
        invokeDamage(patched, bpZP, true);
        BleedBloodSync.calculateOverallHealth(bdZP);
        List<String> evZP = new ArrayList<>(events);
        expect("6a. 殭屍：與原版相同、有跑進原版 addBlood（updateModelTextures=true）、不留記號、零 syncVisuals",
                evZP.equals(evZV) && getBoolField(IsoGameCharacter.class, zombieV, "updateModelTextures")
                        && getBoolField(IsoGameCharacter.class, zombieP, "updateModelTextures")
                        && !BleedBloodSync.hasPendingForTest() && !evZP.contains("syncVisuals"));

        IsoAnimal animal = alloc(IsoAnimal.class);
        animal.onlineId = 7;
        BodyDamage bdAni = bodyDamageFor(animal);
        BodyPart bpAni = bleedingPart(animal, BodyPartType.ForeArm_L);
        events.clear();
        invokeDamage(vanilla, bpAni, true);
        bdAni.calculateOverallHealth();
        List<String> evAV = new ArrayList<>(events);
        events.clear();
        invokeDamage(patched, bpAni, true);
        BleedBloodSync.calculateOverallHealth(bdAni);
        List<String> evAP = new ArrayList<>(events);
        expect("6b. 真 IsoAnimal（onlineId=7）：與原版相同、不留記號、零 syncVisuals",
                evAP.equals(evAV) && !BleedBloodSync.hasPendingForTest() && !evAP.contains("syncVisuals"));

        RecordingPlayer offline = player(-1, "offline");
        BodyDamage bdOff = bodyDamageFor(offline);
        BodyPart bpOff = bleedingPart(offline, BodyPartType.ForeArm_L);
        events.clear();
        invokeDamage(vanilla, bpOff, true);
        bdOff.calculateOverallHealth();
        List<String> evOV = new ArrayList<>(events);
        events.clear();
        invokeDamage(patched, bpOff, true);
        BleedBloodSync.calculateOverallHealth(bdOff);
        List<String> evOP = new ArrayList<>(events);
        expect("6c. onlineId=-1：與原版相同、不留記號、零 syncVisuals",
                evOP.equals(evOV) && !BleedBloodSync.hasPendingForTest() && !evOP.contains("syncVisuals"));

        GameServer.server = false;
        events.clear();
        invokeDamage(vanilla, forearm, true);
        bd.calculateOverallHealth();
        List<String> evSV = new ArrayList<>(events);
        events.clear();
        invokeDamage(patched, forearm, true);
        BleedBloodSync.calculateOverallHealth(bd);
        List<String> evSP = new ArrayList<>(events);
        GameServer.server = true;
        expect("6d. 單機 GameServer.server=false：與原版相同、不留記號、零 syncVisuals",
                evSP.equals(evSV) && !BleedBloodSync.hasPendingForTest() && !evSP.contains("syncVisuals"));

        expect("6e. 以上身分 requested 與 anomalies 都不變",
                BleedBloodSync.requestedForTest() == reqId && BleedBloodSync.anomaliesForTest() == anomId);

        // 7. 記號是 A、補送的是 B 的 bd：都不送，而且記號已清
        long reqAb = BleedBloodSync.requestedForTest();
        RecordingPlayer playerB = player(6, "other");
        BodyDamage bdB = bodyDamageFor(playerB);
        runDamage(patched, forearm, true);
        expect("7a. A 流血加血後 pending 狀態符合 mode", BleedBloodSync.hasPendingForTest() == on);
        bdB.setOverallBodyHealth(SENTINEL_HEALTH);
        events.clear();
        BleedBloodSync.calculateOverallHealth(bdB);
        expect("7b. 補送的是 B 的 bd：B 血量更新、不送 syncVisuals、且記號已清",
                bdB.getOverallBodyHealth() == 100.0F && events.isEmpty() && !BleedBloodSync.hasPendingForTest());
        bd.setOverallBodyHealth(SENTINEL_HEALTH);
        events.clear();
        BleedBloodSync.calculateOverallHealth(bd);
        expect("7c. 接著補送 A 的 bd：因為記號已被清，仍不送、requested 不變",
                bd.getOverallBodyHealth() == 100.0F && events.isEmpty() && BleedBloodSync.requestedForTest() == reqAb);

        // 8. 原版 addBlood 丟例外：原樣外拋、不留記號
        long reqErr = BleedBloodSync.requestedForTest();
        RuntimeException bloodBoom = new IllegalArgumentException("w123-blood");
        player.throwOnBlood = bloodBoom;
        Throwable caughtBlood = null;
        try {
            runDamage(patched, forearm, true);
        } catch (IllegalArgumentException e) {
            caughtBlood = e;
        }
        player.throwOnBlood = null;
        events.clear();
        BleedBloodSync.calculateOverallHealth(bd);
        expect("8. 原版 addBlood 丟例外：原樣外拋、不留記號、補送點零同步（實際=" + caughtBlood + "）",
                caughtBlood == bloodBoom && !BleedBloodSync.hasPendingForTest()
                        && events.isEmpty() && BleedBloodSync.requestedForTest() == reqErr);

        // 13. 第一部位加血命中、第二部位 addBlood 拋例外中止本次 Update 後，同一人緊接著再跑一次沒命中的 Update（例如同一幀收封包落地）：
        //     入口 getNumPartsBleeding 就把殘留記號清掉、補送點不送
        long reqMid = BleedBloodSync.requestedForTest();
        List<String> part1Ev = runDamage(patched, forearm, true);
        expect("13a. 前置條件：第一部位真的命中 addBlood，且 pending 狀態符合 mode（got=" + part1Ev + "）",
                part1Ev.contains("addBlood ForeArm_L false false true") && BleedBloodSync.hasPendingForTest() == on);
        RuntimeException part2Boom = new IllegalArgumentException("w123-part2");
        player.throwOnBlood = part2Boom;
        Throwable caughtPart2 = null;
        try {
            runDamage(patched, thigh, true);
        } catch (IllegalArgumentException e) {
            caughtPart2 = e;
        }
        player.throwOnBlood = null;
        expect("13b. 第二部位 addBlood 拋例外原樣外拋，殘留記號尚未清除（實際=" + caughtPart2 + "）",
                caughtPart2 == part2Boom && BleedBloodSync.hasPendingForTest() == on);
        // 同一人緊接著再次進入沒命中的 BodyDamage.Update
        int entryBleeding = BleedBloodSync.getNumPartsBleeding(bd);
        expect("13c. 同一幀再進同人的 Update：入口 getNumPartsBleeding 回傳原版值（0）並立即清掉殘留記號（bleeding=" + entryBleeding + "）",
                entryBleeding == 0 && !BleedBloodSync.hasPendingForTest());
        bd.setOverallBodyHealth(SENTINEL_HEALTH);
        events.clear();
        invokeDamage(patched, forearm, false);
        BleedBloodSync.calculateOverallHealth(bd);
        expect("13d. 接續沒命中的 DamageUpdate 與 calculateOverallHealth：血量更新、零 syncVisuals、requested 不變",
                bd.getOverallBodyHealth() == 100.0F && !events.contains("syncVisuals")
                        && !BleedBloodSync.hasPendingForTest() && BleedBloodSync.requestedForTest() == reqMid);

        // 14. calculateOverallHealth 拋例外：原樣外拋，記號在呼叫原版前已清
        long reqCalcErr = BleedBloodSync.requestedForTest();
        RecordingPlayer pBroken = player(8, "broken");
        BodyDamage bdBroken = alloc(BodyDamage.class);   // bodyParts 為 null，原版 calculateOverallHealth 必拋 NPE
        setField(IsoGameCharacter.class, pBroken, "bodyDamage", bdBroken);
        BodyPart bpBroken = bleedingPart(pBroken, BodyPartType.ForeArm_L);
        runDamage(patched, bpBroken, true);
        expect("14a. 故障角色加血後 pending 狀態符合 mode", BleedBloodSync.hasPendingForTest() == on);
        Throwable caughtCalc = null;
        events.clear();
        try {
            BleedBloodSync.calculateOverallHealth(bdBroken);
        } catch (NullPointerException e) {
            caughtCalc = e;
        }
        expect("14b. calculateOverallHealth 拋 NPE：原樣外拋、零 syncVisuals、記號已清（實際=" + caughtCalc + "）",
                caughtCalc instanceof NullPointerException && events.isEmpty()
                        && !BleedBloodSync.hasPendingForTest()
                        && BleedBloodSync.requestedForTest() == reqCalcErr);
        BodyDamage bdOk = bodyDamageFor(pBroken);
        bdOk.setOverallBodyHealth(SENTINEL_HEALTH);
        events.clear();
        BleedBloodSync.calculateOverallHealth(bdOk);
        expect("14c. 接著再補送正常 bd：因記號已被清，仍零 syncVisuals",
                bdOk.getOverallBodyHealth() == 100.0F && events.isEmpty()
                        && BleedBloodSync.requestedForTest() == reqCalcErr);

        // 15. 入口 getNumPartsBleeding：有流血部位時回傳值同原版並清掉殘留記號；原版拋例外時原樣外拋且記號已清
        long reqEntry = BleedBloodSync.requestedForTest();
        RecordingPlayer pEntry = player(9, "entry");
        BodyDamage bdEntry = bodyDamageFor(pEntry);
        setField(BodyPart.class, bdEntry.getBodyParts().get(0), "bleeding", true);
        setField(BodyPart.class, bdEntry.getBodyParts().get(3), "bleeding", true);
        runDamage(patched, forearm, true);
        expect("15a. 殘留記號已設（pending 符合 mode）", BleedBloodSync.hasPendingForTest() == on);
        int gotBleed = BleedBloodSync.getNumPartsBleeding(bdEntry);
        expect("15b. 入口 getNumPartsBleeding 回傳與原版相同（2）且立刻清掉殘留記號（got=" + gotBleed + "）",
                gotBleed == 2 && gotBleed == bdEntry.getNumPartsBleeding() && !BleedBloodSync.hasPendingForTest());
        runDamage(patched, forearm, true);
        expect("15c. 再次設殘留記號後呼叫故障 bd 的入口（pending 符合 mode）", BleedBloodSync.hasPendingForTest() == on);
        Throwable caughtEntry = null;
        try {
            BleedBloodSync.getNumPartsBleeding(bdBroken);
        } catch (NullPointerException e) {
            caughtEntry = e;
        }
        bd.setOverallBodyHealth(SENTINEL_HEALTH);
        events.clear();
        BleedBloodSync.calculateOverallHealth(bd);
        expect("15d. 入口原版拋 NPE：原樣外拋、記號在呼叫原版前已清、後續補送零同步（實際=" + caughtEntry + "）",
                caughtEntry instanceof NullPointerException && !BleedBloodSync.hasPendingForTest()
                        && bd.getOverallBodyHealth() == 100.0F && events.isEmpty()
                        && BleedBloodSync.requestedForTest() == reqEntry);

        // 9. syncVisuals 異常注入：先用滿前 3 行 requested 讓閘關閉，驗證第一次 anomaly 不受閘限制必印、第二次走共用閘；
        //    並驗 NoClassDefFoundError 不外拋、OutOfMemoryError 原樣外拋。
        FallDirtSync.resetRateForTest();
        // 先補足第 3 行 requested（案例 2、4 已印 2 行），再多送 1 次確認第 4 次在 5 分鐘內被閘擋下
        long reqPre = BleedBloodSync.requestedForTest();
        runDamage(patched, forearm, true);
        BleedBloodSync.calculateOverallHealth(bd);
        int reqLinesAt3 = count(log.toString(StandardCharsets.UTF_8), LINE);
        runDamage(patched, forearm, true);
        BleedBloodSync.calculateOverallHealth(bd);
        int reqLinesAt4 = count(log.toString(StandardCharsets.UTF_8), LINE);
        expect("9pre. 兩次執行 requested 累加（on +2／off 不變），前 3 行印滿後第 4 次在 5 分鐘內不印 log（req "
                        + reqPre + "->" + BleedBloodSync.requestedForTest() + " at3=" + reqLinesAt3 + " at4=" + reqLinesAt4 + "）",
                on ? BleedBloodSync.requestedForTest() == reqPre + 2 && reqLinesAt3 == 3 && reqLinesAt4 == 3
                        : BleedBloodSync.requestedForTest() == reqPre && reqLinesAt3 == 0 && reqLinesAt4 == 0);

        long reqSyncErr = BleedBloodSync.requestedForTest();
        long anomSyncErr = BleedBloodSync.anomaliesForTest();
        int anomLinesBefore = count(log.toString(StandardCharsets.UTF_8), "[BleedBloodSync] anomaly ");
        player.throwOnSync = new IllegalStateException("w123-sync");
        bd.setOverallBodyHealth(SENTINEL_HEALTH);
        runDamage(patched, forearm, true);
        events.clear();
        BleedBloodSync.calculateOverallHealth(bd);
        int anomLinesAfterFirst = count(log.toString(StandardCharsets.UTF_8), "[BleedBloodSync] anomaly ");
        expect("9a. 閘關閉時首次 syncVisuals 丟 IllegalStateException：不外拋、血量更新、"
                        + (on ? "anomalies +1、requested 不變、不受閘限制必印第 1 行 anomaly" : "不動")
                        + "（anomLines " + anomLinesBefore + "->" + anomLinesAfterFirst + "）",
                bd.getOverallBodyHealth() == 100.0F && !BleedBloodSync.hasPendingForTest()
                        && BleedBloodSync.requestedForTest() == reqSyncErr
                        && BleedBloodSync.anomaliesForTest() == anomSyncErr + (on ? 1 : 0)
                        && (on ? events.equals(List.of("syncVisuals")) && anomLinesAfterFirst == anomLinesBefore + 1
                                : events.isEmpty() && anomLinesAfterFirst == anomLinesBefore));

        player.throwOnSync = new NoClassDefFoundError("w123-ncdf");
        bd.setOverallBodyHealth(SENTINEL_HEALTH);
        runDamage(patched, forearm, true);
        events.clear();
        BleedBloodSync.calculateOverallHealth(bd);
        int anomLinesAfterSecond = count(log.toString(StandardCharsets.UTF_8), "[BleedBloodSync] anomaly ");
        expect("9b. 閘關閉時第二次 syncVisuals 丟 NoClassDefFoundError：不外拋、血量更新、記號已清、"
                        + (on ? "anomalies +1、requested 不變、受共用閘抑制不印" : "不動")
                        + "（anomLines " + anomLinesAfterFirst + "->" + anomLinesAfterSecond + "）",
                bd.getOverallBodyHealth() == 100.0F && !BleedBloodSync.hasPendingForTest()
                        && BleedBloodSync.requestedForTest() == reqSyncErr
                        && BleedBloodSync.anomaliesForTest() == anomSyncErr + (on ? 2 : 0)
                        && (on ? events.equals(List.of("syncVisuals")) && anomLinesAfterSecond == anomLinesAfterFirst
                                : events.isEmpty() && anomLinesAfterSecond == anomLinesAfterFirst));

        // 重設日誌閘（保留 anomalyLogged=true）：第 3 次 NoClassDefFoundError 照共用閘印出
        BleedBloodSync.resetLogGateForTest();
        bd.setOverallBodyHealth(SENTINEL_HEALTH);
        runDamage(patched, forearm, true);
        events.clear();
        BleedBloodSync.calculateOverallHealth(bd);
        int anomLinesAfterReset = count(log.toString(StandardCharsets.UTF_8), "[BleedBloodSync] anomaly ");
        expect("9c. 閘開啟後 NoClassDefFoundError：不外拋、" + (on ? "anomalies +1 且印出 anomaly 行" : "不動")
                        + "（anomLines " + anomLinesAfterSecond + "->" + anomLinesAfterReset + "）",
                bd.getOverallBodyHealth() == 100.0F && !BleedBloodSync.hasPendingForTest()
                        && BleedBloodSync.requestedForTest() == reqSyncErr
                        && BleedBloodSync.anomaliesForTest() == anomSyncErr + (on ? 3 : 0)
                        && (on ? events.equals(List.of("syncVisuals")) && anomLinesAfterReset == anomLinesAfterSecond + 1
                                : events.isEmpty() && anomLinesAfterReset == anomLinesAfterSecond));

        OutOfMemoryError oom = new OutOfMemoryError("w123-oom");
        player.throwOnSync = oom;
        runDamage(patched, forearm, true);
        Throwable caughtOom = null;
        try {
            BleedBloodSync.calculateOverallHealth(bd);
        } catch (OutOfMemoryError e) {
            caughtOom = e;
        }
        player.throwOnSync = null;
        expect("9d. syncVisuals 丟 OutOfMemoryError：" + (on ? "原樣外拋" : "off 不呼叫、不外拋") + "（實際=" + caughtOom + "）",
                (on ? caughtOom == oom : caughtOom == null) && !BleedBloodSync.hasPendingForTest());

        // 10. 同一秒 12 次：requested 10、throttled 2（契約值寫死）；用滿後 FallDirtSync.allowRate 也拒（釘共用）
        FallDirtSync.resetRateForTest();
        long reqRate = BleedBloodSync.requestedForTest();
        long thrRate = BleedBloodSync.throttledForTest();
        int linesBeforeRate = count(log.toString(StandardCharsets.UTF_8), LINE);
        int syncs = 0;
        for (int i = 0; i < 12; i++) {
            runDamage(patched, forearm, true);
            events.clear();
            BleedBloodSync.calculateOverallHealth(bd);
            syncs += count(events, "syncVisuals");
        }
        boolean sharedRejected = !FallDirtSync.allowRate(System.nanoTime());
        int linesDuringRate = count(log.toString(StandardCharsets.UTF_8), LINE) - linesBeforeRate;
        // 9c 已用掉重設後 3 行額度中的第 1 行，所以這 10 次成功應只印出剩餘的 2 行（共用閘）
        expect("10. 同一秒 12 次：" + (on ? "requested +10、throttled +2，用滿後 FallDirtSync.allowRate 拒，且與 9c 共用 3 行額度只再印 2 行" : "零同步")
                        + "（syncs=" + syncs + " sharedRejected=" + sharedRejected + " lines=" + linesDuringRate + "）",
                on ? syncs == 10 && BleedBloodSync.requestedForTest() == reqRate + 10
                        && BleedBloodSync.throttledForTest() == thrRate + 2 && sharedRejected && linesDuringRate == 2
                        : syncs == 0 && BleedBloodSync.requestedForTest() == reqRate
                        && BleedBloodSync.throttledForTest() == thrRate && linesDuringRate == 0);
        FallDirtSync.resetRateForTest();

        // 11. 記錄閘：給定時間值，前 3 行放、之後差 1 ns 未滿 5 分鐘拒、恰滿放（契約值 3 行、300 秒寫死，不讀產品常數）
        BleedBloodSync.resetLogGateForTest();
        boolean g1 = BleedBloodSync.lineDue(0L);
        boolean g2 = BleedBloodSync.lineDue(0L);
        boolean g3 = BleedBloodSync.lineDue(0L);
        boolean g4Early = BleedBloodSync.lineDue(299_999_999_999L);
        boolean g4Due = BleedBloodSync.lineDue(300_000_000_000L);
        boolean g5Early = BleedBloodSync.lineDue(599_999_999_999L);
        boolean g5Due = BleedBloodSync.lineDue(600_000_000_000L);
        expect("11a. 記錄閘純函式（時間 0 有效）：前 3 行放、差 1 ns 滿 5 分鐘拒、恰滿 5 分鐘放，下一輪同樣（"
                        + g1 + "/" + g2 + "/" + g3 + "/" + g4Early + "/" + g4Due + "/" + g5Early + "/" + g5Due + "）",
                g1 && g2 && g3 && !g4Early && g4Due && !g5Early && g5Due);
        BleedBloodSync.resetLogGateForTest();
        long t0 = 10_000_000_000L;
        boolean s1 = BleedBloodSync.lineDue(t0);
        boolean s2 = BleedBloodSync.lineDue(t0 + 1_000_000_000L);
        boolean s3 = BleedBloodSync.lineDue(t0 + 2_000_000_000L);
        boolean s4Early = BleedBloodSync.lineDue(t0 + 2_000_000_000L + 299_999_999_999L);
        boolean s4Due = BleedBloodSync.lineDue(t0 + 2_000_000_000L + 300_000_000_000L);
        expect("11b. 記錄閘錯開時間：第 4 行以第 3 行起算 5 分鐘（" + s1 + "/" + s2 + "/" + s3 + "/" + s4Early + "/" + s4Due + "）",
                s1 && s2 && s3 && !s4Early && s4Due);

        // 實跑記錄閘：重設後連送 5 次只印 3 行，且帶最新累計 throttled=2 anomalies=3
        BleedBloodSync.resetLogGateForTest();
        int linesBefore = count(log.toString(StandardCharsets.UTF_8), LINE);
        for (int i = 0; i < 5; i++) {
            FallDirtSync.resetRateForTest();
            runDamage(patched, forearm, true);
            BleedBloodSync.calculateOverallHealth(bd);
        }
        int linesAdded = count(log.toString(StandardCharsets.UTF_8), LINE) - linesBefore;
        expect("11c. 實跑連送 5 次：" + (on ? "恰印 3 行" : "零行") + "（實得 " + linesAdded + "）",
                on ? linesAdded == 3 : linesAdded == 0);

        // 5. off 與 on 的 console 驗證
        String text = log.toString(StandardCharsets.UTF_8);
        expect("5a. 首次生效行恰一次、帶 mode=" + mode,
                count(text, "[BleedBloodSync] 首次生效（-Dmdc.bleedBloodSync=0|off 照原版）mode=" + mode) == 1);
        expect(on ? "5b. on：有 requested #1、兩類 anomaly 行、帶 throttled=2 anomalies=3"
                        : "5b. off：零 requested 行、零 anomaly 行",
                on ? text.contains("[BleedBloodSync] requested player=bleeder #1 ")
                        && text.contains("[BleedBloodSync] anomaly reason=IllegalStateException anomalies=1")
                        && text.contains("[BleedBloodSync] anomaly reason=NoClassDefFoundError anomalies=3")
                        && text.contains(" throttled=2 anomalies=3")
                        : count(text, "[BleedBloodSync] requested ") == 0 && count(text, "[BleedBloodSync] anomaly ") == 0);
    }

    /** 12. 獨立 JVM：第一次流血前就讓日誌一寫就丟例外，首次生效與 requested 行都爆掉時照送、anomalies 增加；log 丟 OOM 照常外拋。 */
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
        logThrow = new IllegalStateException("w123 logthrow");
        expect("12a. logthrow 自驗：DebugLog.log 丟 IllegalStateException（實際=" + selfCheck() + "）",
                selfCheck() instanceof IllegalStateException);

        RecordingPlayer player = player(5, "bleeder");
        BodyDamage bd = bodyDamageFor(player);
        BodyPart forearm = bleedingPart(player, BodyPartType.ForeArm_L);
        List<String> wantDamage = runDamage(vanilla, forearm, true);

        long req = BleedBloodSync.requestedForTest();
        long anom = BleedBloodSync.anomaliesForTest();
        Throwable thrown = null;
        List<String> firstDamage = null;
        List<String> firstFlush = null;
        try {
            firstDamage = runDamage(patched, forearm, true);
            events.clear();
            BleedBloodSync.calculateOverallHealth(bd);
            firstFlush = new ArrayList<>(events);
        } catch (Throwable t) {
            thrown = t;
        }
        expect("12b. logthrow 第一次：首次生效行與 requested 行都爆掉，不外拋、照送、requested +1、anomalies +2 拋=" + thrown,
                thrown == null && wantDamage.equals(firstDamage) && List.of("syncVisuals").equals(firstFlush)
                        && BleedBloodSync.requestedForTest() == req + 1
                        && BleedBloodSync.anomaliesForTest() == anom + 2);

        List<String> secondDamage = runDamage(patched, forearm, true);
        events.clear();
        BleedBloodSync.calculateOverallHealth(bd);
        expect("12c. logthrow 第二次：首次生效行不重試，anomalies 只 +1",
                wantDamage.equals(secondDamage) && events.equals(List.of("syncVisuals"))
                        && BleedBloodSync.requestedForTest() == req + 2
                        && BleedBloodSync.anomaliesForTest() == anom + 3);

        logThrow = new OutOfMemoryError("w123 logthrow");
        expect("12d. logthrow 自驗：DebugLog.log 丟 OutOfMemoryError", selfCheck() == logThrow);
        Throwable oom = null;
        runDamage(patched, forearm, true);
        events.clear();
        try {
            BleedBloodSync.calculateOverallHealth(bd);
        } catch (OutOfMemoryError e) {
            oom = e;
        }
        expect("12e. 日誌丟 OutOfMemoryError：照常外拋（同步已送出、requested +1）（實際=" + oom + "）",
                oom == logThrow && events.contains("syncVisuals") && BleedBloodSync.requestedForTest() == req + 3);
        logThrow = null;
    }

    private static Throwable selfCheck() {
        try {
            DebugLog.log("[BleedBloodSyncTest] self-check");
        } catch (Throwable t) {
            return t;
        }
        return null;
    }

    private static List<String> runDamage(Method damageUpdate, BodyPart bp, boolean bleedHit) throws Exception {
        events.clear();
        invokeDamage(damageUpdate, bp, bleedHit);
        return new ArrayList<>(events);
    }

    private static void invokeDamage(Method damageUpdate, BodyPart bp, boolean bleedHit) throws Exception {
        bp.setBleedingTime(5.0F);
        hit = bleedHit;
        try {
            damageUpdate.invoke(null, bp);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Error error) {
                throw error;
            }
            throw (Exception) cause;
        }
    }

    private static RecordingPlayer player(int onlineId, String name) throws Exception {
        RecordingPlayer p = alloc(RecordingPlayer.class);
        p.onlineId = (short) onlineId;
        p.username = name;
        return p;
    }

    private static IsoZombie zombieWithVisuals() throws Exception {
        IsoZombie z = alloc(IsoZombie.class);
        setField(IsoZombie.class, z, "humanVisual", new HumanVisual(z));
        setField(IsoZombie.class, z, "itemVisuals", new ItemVisuals());
        // 主手放 splatNumber=-10 的 HandWeapon 讓 addBlood 內 nbr<=0，避開測試環境沒有初始化的 SandboxOptions，
        // 仍完整走過真 IsoGameCharacter.addBlood 直到 updateModelTextures=true。
        HandWeapon w = alloc(HandWeapon.class);
        w.setSplatNumber(-10);
        setField(HandWeapon.class, w, "weaponCategories", Set.of());
        Item scriptItem = alloc(Item.class);
        scriptItem.swingAnim = "";
        setField(InventoryItem.class, w, "scriptItem", scriptItem);
        setField(IsoGameCharacter.class, z, "primaryHandItem", w);
        setField(IsoGameCharacter.class, z, "perkList", new ArrayList<IsoGameCharacter.PerkInfo>());
        return z;
    }

    private static boolean getBoolField(Class<?> owner, Object target, String name) throws Exception {
        Field f = owner.getDeclaredField(name);
        f.setAccessible(true);
        return f.getBoolean(target);
    }

    /** Unsafe 配置 final 的 BodyDamage、填 17 個滿血空 BodyPart，並掛進角色的 bodyDamage 欄位。 */
    private static BodyDamage bodyDamageFor(IsoGameCharacter chr) throws Exception {
        BodyDamage bd = alloc(BodyDamage.class);
        ArrayList<BodyPart> parts = new ArrayList<>();
        int max = BodyPartType.ToIndex(BodyPartType.MAX);
        for (int i = 0; i < max; i++) {
            BodyPart p = alloc(BodyPart.class);
            p.type = BodyPartType.FromIndex(i);
            p.SetHealth(100.0F);
            setField(BodyPart.class, p, "parentChar", chr);
            parts.add(p);
        }
        setField(BodyDamage.class, bd, "bodyParts", parts);
        setField(BodyDamage.class, bd, "parentChar", chr);
        bd.setOverallBodyHealth(100.0F);
        setField(IsoGameCharacter.class, chr, "bodyDamage", bd);
        return bd;
    }

    private static BodyPart bleedingPart(IsoGameCharacter chr, BodyPartType type) throws Exception {
        BodyPart bp = alloc(BodyPart.class);
        bp.type = type;
        bp.SetHealth(100.0F);
        setField(BodyPart.class, bp, "parentChar", chr);
        setField(BodyPart.class, bp, "bleedingTime", 5.0F);
        return bp;
    }

    private static List<String> withTailSync(List<String> vanillaEvents) {
        List<String> out = new ArrayList<>(vanillaEvents);
        out.add("syncVisuals");
        return out;
    }

    private static void setField(Class<?> owner, Object target, String name, Object val) throws Exception {
        Field f = owner.getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, val);
    }

    /**
     * 把 BodyPart.DamageUpdate()V 原樣搬成 {@code public static run(BodyPart)}，換掉 139 個外部呼叫。
     * calls[0]＝換掉的呼叫數，calls[1]＝原版 invokevirtual IsoGameCharacter.addBlood 數，
     * calls[2]＝BleedBloodSync.addBlood 數。
     */
    static Method transplant(byte[] classBytes, String name, int[] calls) throws Exception {
        ClassNode src = new ClassNode();
        new ClassReader(classBytes).accept(src, 0);
        MethodNode m = src.methods.stream().filter(x -> x.name.equals("DamageUpdate") && x.desc.equals("()V")).findFirst()
                .orElseThrow();
        m.access = Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC;
        m.name = "run";
        m.desc = "(L" + BP + ";)V";
        m.localVariables = null;
        for (AbstractInsnNode in : m.instructions.toArray()) {
            if (!(in instanceof MethodInsnNode mi)) {
                continue;
            }
            boolean virt = mi.getOpcode() == Opcodes.INVOKEVIRTUAL;
            boolean stat = mi.getOpcode() == Opcodes.INVOKESTATIC;
            String to = null;
            String toDesc = null;
            if (stat && mi.owner.equals("zombie/GameTime") && mi.name.equals("getInstance") && mi.desc.equals("()Lzombie/GameTime;")) {
                to = "gameTime";
                toDesc = mi.desc;
            } else if (virt && mi.owner.equals("zombie/GameTime") && mi.name.equals("getMultiplier") && mi.desc.equals("()F")) {
                to = "multiplier";
            } else if (stat && mi.owner.equals("zombie/CombatManager") && mi.name.equals("getInstance")
                    && mi.desc.equals("()Lzombie/CombatManager;")) {
                to = "combatManager";
                toDesc = mi.desc;
            } else if (virt && mi.owner.equals("zombie/CombatManager") && mi.name.equals("applyDamage")
                    && mi.desc.equals("(L" + BP + ";F)V")) {
                to = "applyDamage";
            } else if (virt && mi.owner.equals(GC) && mi.name.equals("getBodyDamage") && mi.desc.equals("()L" + BD + ";")) {
                to = "bodyDamage";
            } else if (virt && mi.owner.equals(BD) && mi.name.equals("ReduceGeneralHealth") && mi.desc.equals("(F)V")) {
                to = "reduceGeneralHealth";
            } else if (stat && mi.owner.equals("zombie/Lua/LuaEventManager") && mi.name.equals("triggerEvent")
                    && mi.desc.equals("(Ljava/lang/String;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V")) {
                to = "triggerEvent";
                toDesc = mi.desc;
            } else if (stat && mi.owner.equals("zombie/core/random/Rand") && mi.name.equals("AdjustForFramerate")
                    && mi.desc.equals("(I)I")) {
                to = "adjustForFramerate";
                toDesc = mi.desc;
            } else if (stat && mi.owner.equals("zombie/core/random/Rand") && mi.name.equals("NextBool") && mi.desc.equals("(I)Z")) {
                to = "nextBool";
                toDesc = mi.desc;
            } else if (stat && mi.owner.equals("zombie/core/random/Rand") && mi.name.equals("Next") && mi.desc.equals("(I)I")) {
                to = "next";
                toDesc = mi.desc;
            } else if (virt && mi.owner.equals(GC) && mi.name.equals("addBlood") && mi.desc.equals(ADD_BLOOD_DESC)) {
                calls[1]++;
            } else if (stat && mi.owner.equals(HELPER) && mi.name.equals("addBlood")
                    && mi.desc.equals("(L" + GC + ";" + ADD_BLOOD_DESC.substring(1))) {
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
        Class<?> cls = MethodHandles.privateLookupIn(BodyPart.class, MethodHandles.lookup())
                .defineHiddenClass(bytes, false, MethodHandles.Lookup.ClassOption.NESTMATE).lookupClass();
        return cls.getMethod("run", BodyPart.class);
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
        OUT.println((ok ? "bbs pass  " : "bbs FAIL  ") + what);
        if (!ok) {
            failed++;
        }
    }
}
