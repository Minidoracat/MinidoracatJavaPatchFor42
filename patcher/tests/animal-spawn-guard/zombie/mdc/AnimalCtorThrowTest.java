package zombie.mdc;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.zip.ZipFile;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import zombie.characters.SurvivorDesc;
import zombie.characters.animals.AnimalDefinitions;
import zombie.characters.animals.IsoAnimal;
import zombie.characters.animals.datas.AnimalBreed;
import zombie.characters.animals.datas.AnimalData;
import zombie.core.random.RandStandard;

/**
 * W129 行為驗證。用法：{@code AnimalCtorThrowTest <jar> <distJava> on|off|vanilla}（off 帶 {@code -Dmdc.animalSpawnGuard=0}，
 * vanilla 的 classpath 不放 dist）。
 *
 * <p>品種：真 {@code AnimalData} 建構子，固定種子各跑一次。原版有越界的種子（負對照）；on 一次都不丟，原版沒越界的種子
 * 挑到同一個品種、之後的亂數也相同；off 與 vanilla 逐種子等於原版公式。品種存在時三種模式都不動亂數。
 *
 * <p>中途丟例外：真 {@code IsoAnimal} 的四個帶座標建構子（只留建構子，父類換成空殼），super() 之後第一個呼叫就會丟；
 * 手術後的先交給 {@code ctorThrew}、再拋出同一個例外，原版的直接拋出（負對照）。
 */
public final class AnimalCtorThrowTest {
    static final String ANIMAL = "zombie/characters/animals/IsoAnimal";
    static final String PLAYER = "zombie/characters/IsoPlayer";
    static final String GUARD = "zombie/mdc/AnimalSpawnGuard";
    static final int SEEDS = 4000;

    private static int failed;

    public static void main(String[] args) throws Exception {
        String mode = args[2];
        boolean on = mode.equals("on");
        if (!mode.equals("vanilla")) {
            expect("旗標與 argv 相符", AnimalSpawnGuard.enabledForTest() == on);
        }
        for (int breeds : new int[]{1, 3, 7}) {
            breedFallback(breeds, on);
        }
        noBreeds(mode.equals("vanilla"));
        if (on) {
            try (ZipFile zf = new ZipFile(args[0])) {
                ctorThrows("原版", zf.getInputStream(zf.getEntry(ANIMAL + ".class")).readAllBytes(), false);
            }
            ctorThrows("手術後", Files.readAllBytes(Path.of(args[1]).resolve(ANIMAL + ".class")), true);
        }
        if (failed > 0) {
            throw new AssertionError("AnimalCtorThrowTest 失敗 " + failed + " 項");
        }
        System.out.println("AnimalCtorThrowTest 全數通過（" + mode + "）");
    }

    private static void breedFallback(int n, boolean on) throws Exception {
        IsoAnimal animal = animal(n);
        List<AnimalBreed> breeds = animal.adef.breeds;
        int threw = 0, wrong = 0, vanillaThrows = 0, known = 0;
        int[] picked = new int[n];
        for (int seed = 0; seed < SEEDS; seed++) {
            Random model = random(seed);
            int want = model.nextInt(n + 1);
            boolean out = want == n;
            if (out) {
                vanillaThrows++;
                if (on) {
                    want = model.nextInt(n);
                }
            }
            seed(seed);
            try {
                int got = breeds.indexOf(new AnimalData(animal, null).getBreed());
                picked[got]++;
                wrong += got == want ? 0 : 1;
            } catch (IndexOutOfBoundsException e) {
                threw++;
                wrong += out && !on ? 0 : 1;
            }
            wrong += RandStandard.INSTANCE.Next(1000000) == model.nextInt(1000000) ? 0 : 1;

            seed(seed);
            AnimalBreed given = breeds.get(seed % n);
            if (new AnimalData(animal, given).getBreed() != given
                    || RandStandard.INSTANCE.Next(1000000) != random(seed).nextInt(1000000)) {
                known++;
            }
        }
        System.out.println("  品種 " + n + " 個、" + SEEDS + " 個種子：原版公式越界 " + vanillaThrows + "，實際丟例外 " + threw
                + "，挑到各品種 " + java.util.Arrays.toString(picked));
        expect("品種 " + n + " 個：原版公式確實有越界的種子", vanillaThrows > 0);
        expect("品種 " + n + " 個：" + (on ? "不再丟例外" : "越界的種子照原版丟例外"), threw == (on ? 0 : vanillaThrows));
        expect("品種 " + n + " 個：原版沒越界的種子挑到同一個品種、之後的亂數也相同", wrong == 0);
        expect("品種 " + n + " 個：品種存在時照用、不動亂數", known == 0);
        for (int count : picked) {
            expect("品種 " + n + " 個：每個品種都挑得到", count > 0);
        }
    }

    /** 沒有任何品種可挑：三種模式都照原版越界（交給建構子的例外收尾）。 */
    private static void noBreeds(boolean vanilla) throws Exception {
        boolean threw = false;
        long before = vanilla ? 0 : AnimalSpawnGuard.breedRedrawsForTest();
        try {
            new AnimalData(animal(0), null);
        } catch (IndexOutOfBoundsException e) {
            threw = true;
        }
        expect("種類沒有任何品種：照原版越界、不算重抽",
                threw && (vanilla || AnimalSpawnGuard.breedRedrawsForTest() == before));
    }

    private static IsoAnimal animal(int breeds) throws Exception {
        AnimalDefinitions def = (AnimalDefinitions) raw(AnimalDefinitions.class);
        def.female = true;   // 性別走固定分支，不另外抽亂數
        def.breeds = new ArrayList<>();
        for (int i = 0; i < breeds; i++) {
            def.breeds.add((AnimalBreed) raw(AnimalBreed.class));
        }
        IsoAnimal animal = (IsoAnimal) raw(IsoAnimal.class);
        animal.adef = def;
        animal.setDescriptor((SurvivorDesc) raw(SurvivorDesc.class));
        return animal;
    }

    private static void seed(int seed) throws Exception {
        Field f = RandStandard.class.getSuperclass().getDeclaredField("rand");
        f.setAccessible(true);
        f.set(RandStandard.INSTANCE, random(seed));
    }

    /** 連號的小種子第一抽幾乎一樣，先打散。 */
    private static Random random(int seed) {
        return new Random(seed * 0x9E3779B97F4A7C15L);
    }

    // ---- 建構子中途丟例外 ----

    /** 空殼 ctorThrew 記到這裡（隔離 loader 委派回本類別）。 */
    public static final List<Object[]> CAUGHT = new ArrayList<>();

    public static Throwable caught(Throwable e, Object animal) {
        CAUGHT.add(new Object[]{e, animal});
        return e;
    }

    private static void ctorThrows(String what, byte[] animalBytes, boolean patched) throws Exception {
        Map<String, byte[]> classes = new HashMap<>();
        classes.put(ANIMAL.replace('/', '.'), ctorsOnly(animalBytes));
        classes.put(PLAYER.replace('/', '.'), playerStub());
        classes.put(GUARD.replace('/', '.'), guardStub());
        ClassLoader loader = new ClassLoader(AnimalCtorThrowTest.class.getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                byte[] bytes = classes.remove(name);
                if (bytes != null) {
                    return defineClass(name, bytes, 0, bytes.length);
                }
                Class<?> loaded = findLoadedClass(name);
                return loaded != null ? loaded : super.loadClass(name, resolve);
            }
        };
        int tested = 0;
        for (Constructor<?> ctor : loader.loadClass(ANIMAL.replace('/', '.')).getDeclaredConstructors()) {
            if (ctor.getParameterCount() < 6) {
                continue;   // (IsoCell) 轉呼叫、測試用的其他建構子不在手術範圍
            }
            Object[] argv = new Object[ctor.getParameterCount()];
            argv[1] = argv[2] = argv[3] = 0;
            if (argv.length == 7) {
                argv[6] = false;
            }
            CAUGHT.clear();
            Throwable thrown = null;
            try {
                ctor.setAccessible(true);
                ctor.newInstance(argv);
            } catch (InvocationTargetException e) {
                thrown = e.getCause();
            }
            expect(what + " " + ctor.getParameterCount() + " 參數（" + ctor.getParameterTypes()[5].getSimpleName() + "）："
                            + (patched ? "先交給 ctorThrew 恰一次，再拋同一個例外" : "例外直接拋出，沒有收尾"),
                    thrown != null && (patched
                            ? CAUGHT.size() == 1 && CAUGHT.get(0)[0] == thrown && CAUGHT.get(0)[1].getClass() == ctor.getDeclaringClass()
                            : CAUGHT.isEmpty()));
            tested++;
        }
        expect(what + "：四個帶座標建構子都跑到", tested == 4);
    }

    private static byte[] ctorsOnly(byte[] bytes) {
        ClassWriter cw = new ClassWriter(0);
        new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] exceptions) {
                return name.equals("<init>") ? super.visitMethod(access, name, desc, sig, exceptions) : null;
            }
        }, 0);
        return cw.toByteArray();
    }

    private static byte[] playerStub() {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, PLAYER, null, "java/lang/Object", null);
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>",
                "(Lzombie/iso/IsoCell;Lzombie/characters/SurvivorDesc;IIIZ)V", null, null);
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(1, 7);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] guardStub() {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, GUARD, null, "java/lang/Object", null);
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "ctorThrew",
                "(Ljava/lang/Throwable;L" + ANIMAL + ";)Ljava/lang/Throwable;", null, null);
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "zombie/mdc/AnimalCtorThrowTest", "caught",
                "(Ljava/lang/Throwable;Ljava/lang/Object;)Ljava/lang/Throwable;", false);
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitMaxs(2, 2);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static Object raw(Class<?> type) throws Exception {
        Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        return ((sun.misc.Unsafe) f.get(null)).allocateInstance(type);
    }

    private static void expect(String what, boolean ok) {
        System.out.println((ok ? "PASS " : "FAIL ") + what);
        if (!ok) {
            failed++;
        }
    }

    private AnimalCtorThrowTest() {}
}
