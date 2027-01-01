package zombie.mdc;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import zombie.core.opengl.RenderThread;
import zombie.core.textures.SmartTexture;
import zombie.core.textures.Texture;
import zombie.core.textures.TextureCombiner;
import zombie.core.textures.TextureFBO;

/**
 * W150 行為驗證（裸 JVM）。真的 {@code SmartTexture.calculate／destroy} 與真的 {@code TextureCombiner.releaseTexture}（含它的池子），
 * 只有需要顯示卡的 {@code TextureCombiner.combine(ArrayList)} 換成這裡的 {@link #combine}：照原版從同尺寸的池子拿，空的才新配一張。
 *
 * <p>先跑 {@code fixture <資料夾>} 產生換過 combine 的 TextureCombiner.class，再把那個資料夾放在 classpath 最前面，
 * 以 {@code vanilla}（沒有手術的 jar）｜{@code off}｜{@code on}｜{@code verify} 各跑一個 JVM；參數必須與 {@code -Dmdc.smartTextureReturn} 相符。
 * vanilla 與 off 是負對照：每重新合成一次就多一張，舊的沒有人還。
 */
public final class SmartTextureReturnBehaviorTest {

    private static final String COMBINER = "zombie/core/textures/TextureCombiner";
    private static final int SIZE = 256;

    static int width = SIZE;
    static int allocated;
    static Runnable onCombine;
    static Texture forced;
    static Texture made;
    static boolean failCombine;

    public static void main(String[] args) throws Exception {
        if (args[0].equals("fixture")) {
            fixture(Path.of(args[1]));
            return;
        }
        String mode = args[0];
        boolean patched = !mode.equals("vanilla");
        boolean gives = mode.equals("on") || mode.equals("verify");
        RenderThread.renderThread = Thread.currentThread();
        int failed = 0;
        if (patched) {
            failed += check("自驗：argv 與 -Dmdc.smartTextureReturn 相符",
                    SmartTextureReturn.ENABLED == gives && SmartTextureReturn.VERIFY == mode.equals("verify"));
        }

        // 同一件衣服連續重新合成 20 次
        ArrayDeque<Texture> pool = pool(SIZE);
        SmartTexture a = new SmartTexture();
        Set<Texture> shown = new HashSet<>();
        boolean inOrder = true;
        for (int i = 0; i < 20; i++) {
            Texture old = a.result;
            boolean[] ok = {true};
            int[] releases = {0};
            onCombine = () -> ok[0] = a.result == old && !holds(pool(SIZE), old);
            if (old != null) {
                ((Fake) old).onRelease = () -> {
                    releases[0]++;
                    ok[0] &= a.result == made && made != old && !holds(pool(SIZE), made);
                };
            }
            a.calculate();
            if (old != null) {
                ((Fake) old).onRelease = null;
            }
            inOrder &= ok[0] && a.result == made && (releases[0] > 0) == (gives && old != null);
            shown.add(a.result);
        }
        onCombine = null;
        failed += check("連續合成 20 次：" + (gives ? "第二張之後輪流用同兩張，池子裡剩一張" : "（原版）配了 20 張，池子是空的，一張都沒還"),
                gives ? allocated == 2 && pool.size() == 1 && !pool.contains(a.result)
                        : allocated == 20 && pool.isEmpty() && shown.size() == 20);
        failed += check("順序：合成當下舊圖還是它的、不在池子裡；歸還時 result 已經是這次合成的那張", inOrder);
        failed += check("合成成功後的寬高照新圖", a.getWidth() == SIZE && a.getHeight() == SIZE);

        // 合成失敗：舊圖留著、不還，寬高照原版標成 -1
        Texture kept = a.result;
        int pooled = pool.size();
        failCombine = true;
        a.calculate();
        failCombine = false;
        failed += check("合成丟例外：舊圖留著、沒有還，寬高照原版標成 -1",
                a.result == kept && !holds(pool, kept) && pool.size() == pooled && a.getWidth() == -1);

        // 新舊是同一張：不還自己
        forced = kept;
        a.calculate();
        forced = null;
        failed += check("新舊是同一張：不還", a.result == kept && !holds(pool, kept));

        // 破洞與暫存圖的用法（addHole、ItemModelRenderer、WorldItemAtlas）：圖交出去、result 設 null，下一次合成不還那張
        Texture handedOver = a.result;
        a.result = null;
        a.calculate();
        failed += check("result 已經被呼叫端拿走：下一次合成不還那張", a.result != handedOver && !holds(pool, handedOver));

        // 池子裡沒有兩個一樣的；銷毀兩次、銷毀後又被合成，都不得把別人正在用的圖再還一次
        SmartTexture b = new SmartTexture();
        SmartTexture c = new SmartTexture();
        Texture x = a.result;
        a.destroy();
        a.destroy();
        failed += check("銷毀兩次：" + (gives ? "只還一次" : "（原版）同一張還了兩次"), count(pool, x) == (gives ? 1 : 2));
        if (gives) {
            failed += check("銷毀後不再指著已經還掉的圖", a.result == null);
        } else {
            pool.remove(x);   // 原版留下的重複，拿掉才能往下比
        }
        b.calculate();
        failed += check("前提：另一個角色拿到剛還的那張", b.result == x);
        a.calculate();
        c.calculate();
        a.calculate();
        c.calculate();
        failed += check("銷毀過的又重新合成：不會把另一個角色正在用的圖還掉",
                b.result == x && !holds(pool, x) && a.result != x && c.result != x && a.result != c.result && distinct(pool));

        // 池子滿 100 張、沒有同尺寸的池子：照原版刪掉那一張
        while (pool.size() < 100) {
            pool.push(texture(SIZE));
        }
        forced = texture(SIZE);
        Fake last = (Fake) b.result;
        b.calculate();
        failed += check("池子滿了：" + (gives ? "舊圖刪掉一次" : "（原版）舊圖沒人管"),
                last.destroyed == (gives ? 1 : 0) && pool.size() == 100 && b.result == forced);
        width = 512;
        forced = texture(512);
        SmartTexture d = new SmartTexture();
        d.calculate();
        last = (Fake) d.result;
        forced = texture(512);
        d.calculate();
        failed += check("沒有同尺寸的池子：" + (gives ? "舊圖刪掉一次" : "（原版）舊圖沒人管"), last.destroyed == (gives ? 1 : 0) && d.result == forced);
        forced = null;
        width = SIZE;
        pool.clear();

        if (gives) {
            int before = SmartTextureReturn.returned;
            Texture replaced = b.result;
            forced = texture(SIZE);
            Thread other = new Thread(b::calculate);
            other.start();
            other.join();
            failed += check("不在繪圖執行緒：只換新圖，不碰池子",
                    b.result == forced && b.result != replaced && pool.isEmpty() && SmartTextureReturn.returned == before && SmartTextureReturn.offThread == 1);
            forced = null;
            if (mode.equals("verify")) {
                failed += check("verify：以上正常用法一件違規都沒有", SmartTextureReturn.Audit.violations == 0);
                Texture twice = b.result;
                pool.push(twice);
                forced = texture(SIZE);
                b.calculate();
                forced = null;
                failed += check("verify 負對照：舊圖已經在池子裡 → 記一件違規、不再還一次、停用",
                        SmartTextureReturn.Audit.violations == 1 && count(pool, twice) == 1 && SmartTextureReturn.stopped);
                SmartTextureReturn.stopped = false;
                pool.clear();
                c.result = b.result;
                c.calculate();
                failed += check("verify 負對照：舊圖還是別人的 → 記一件違規、不還、停用",
                        SmartTextureReturn.Audit.violations == 2 && !holds(pool, b.result) && SmartTextureReturn.stopped);
                SmartTextureReturn.stopped = false;
                Texture shared = b.result;
                pool.push(shared);
                c.calculate();
                failed += check("verify 負對照：池子把別人正在用的圖發出去 → 記一件違規、停用",
                        c.result == shared && SmartTextureReturn.Audit.violations == 3 && SmartTextureReturn.stopped);
                c.calculate();
                b.calculate();
                failed += check("verify 負對照：那張圖之後兩個人先後重畫，都不會還進池子", !holds(pool, shared));
                SmartTextureReturn.stopped = false;
                pool.clear();
            }
            for (Throwable thrown : new Throwable[]{new IllegalStateException("test"), new NoClassDefFoundError("test")}) {
                Fake bad = (Fake) b.result;
                bad.onRelease = () -> sneaky(thrown);
                b.calculate();
                Texture good = b.result;
                failed += check("歸還時丟 " + thrown.getClass().getSimpleName() + "：新圖照樣有效、不外拋，之後不再還",
                        good != bad && b.getWidth() == SIZE && SmartTextureReturn.stopped);
                b.calculate();
                failed += check("停用之後照原版：換新圖、不還", b.result != good && !holds(pool, good));
                SmartTextureReturn.stopped = false;
            }
        }

        System.out.println((failed == 0 ? "SmartTextureReturnBehaviorTest PASS " : "SmartTextureReturnBehaviorTest FAILED " + failed + " ") + mode);
        System.exit(failed == 0 ? 0 : 1);
    }

    @SuppressWarnings("unchecked")
    static <T extends Throwable> void sneaky(Throwable t) throws T {
        throw (T) t;
    }

    /** 換過 combine 的 TextureCombiner 呼叫這裡；{@link #made} 是這次交出去的那張。 */
    public static Texture combine(TextureCombiner combiner, ArrayList<?> commands) {
        return made = next();
    }

    private static Texture next() {
        if (onCombine != null) {
            onCombine.run();
        }
        if (failCombine) {
            throw new IllegalStateException("test");
        }
        if (forced != null) {
            return forced;
        }
        ArrayDeque<Texture> pool = pool(width);
        if (!pool.isEmpty()) {
            return pool.pop();
        }
        allocated++;
        return texture(width);
    }

    /** 沒有顯示卡資源的貼圖；releaseTexture 第一件事是問它的寬，藉此看得到歸還的那一刻。 */
    static final class Fake extends Texture {
        int destroyed;
        transient Runnable onRelease;

        @Override
        public int getWidth() {
            if (onRelease != null) {
                onRelease.run();
            }
            return super.getWidth();
        }

        @Override
        public void destroy() {
            destroyed++;
        }
    }

    static Fake texture(int size) {
        try {
            Fake t = new Fake();
            TestObjects.set(Texture.class, t, "width", size);
            TestObjects.set(Texture.class, t, "height", size);
            return t;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** TextureCombiner 裡 size×size 的池子；只有 256 的會自動建（512 用來測沒有池子）。 */
    @SuppressWarnings("unchecked")
    static ArrayDeque<Texture> pool(int size) {
        try {
            Field poolsField = TextureCombiner.class.getDeclaredField("fboPool");
            poolsField.setAccessible(true);
            List<Object> pools = (List<Object>) poolsField.get(TextureCombiner.instance);
            Class<?> type = Class.forName("zombie.core.textures.TextureCombiner$CombinerFBO");
            Field textures = type.getDeclaredField("textures");
            textures.setAccessible(true);
            if (pools.isEmpty()) {
                TextureFBO fbo = TestObjects.alloc(TextureFBO.class);
                TestObjects.set(TextureFBO.class, fbo, "width", SIZE);
                TestObjects.set(TextureFBO.class, fbo, "height", SIZE);
                var ctor = type.getDeclaredConstructor();
                ctor.setAccessible(true);
                Object made = ctor.newInstance();
                TestObjects.set(type, made, "fbo", fbo);
                pools.add(made);
            }
            return size == SIZE ? (ArrayDeque<Texture>) textures.get(pools.get(0)) : new ArrayDeque<>();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static int count(ArrayDeque<Texture> pool, Texture texture) {
        int n = 0;
        for (Texture t : pool) {
            n += t == texture ? 1 : 0;
        }
        return n;
    }

    static boolean holds(ArrayDeque<Texture> pool, Texture texture) {
        return count(pool, texture) > 0;
    }

    static boolean distinct(ArrayDeque<Texture> pool) {
        return pool.stream().allMatch(t -> count(pool, t) == 1);
    }

    /** 從 classpath 的遊戲 class 產生只換掉 combine(ArrayList) 本體的 TextureCombiner。 */
    private static void fixture(Path dir) throws Exception {
        byte[] original;
        try (var in = SmartTextureReturnBehaviorTest.class.getClassLoader().getResourceAsStream(COMBINER + ".class")) {
            original = in.readAllBytes();
        }
        int[] swapped = {0};
        ClassWriter cw = new ClassWriter(0);
        new ClassReader(original).accept(new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                MethodVisitor mv = super.visitMethod(access, name, desc, sig, ex);
                if (!name.equals("combine") || !desc.equals("(Ljava/util/ArrayList;)Lzombie/core/textures/Texture;")) {
                    return mv;
                }
                swapped[0]++;
                mv.visitCode();
                mv.visitVarInsn(Opcodes.ALOAD, 0);
                mv.visitVarInsn(Opcodes.ALOAD, 1);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC, "zombie/mdc/SmartTextureReturnBehaviorTest", "combine",
                        "(L" + COMBINER + ";Ljava/util/ArrayList;)Lzombie/core/textures/Texture;", false);
                mv.visitInsn(Opcodes.ARETURN);
                mv.visitMaxs(2, 2);
                mv.visitEnd();
                return null;
            }
        }, 0);
        if (swapped[0] != 1) {
            throw new IllegalStateException("TextureCombiner.combine(ArrayList) 找到 " + swapped[0] + " 個");
        }
        Path out = dir.resolve(COMBINER + ".class");
        Files.createDirectories(out.getParent());
        Files.write(out, cw.toByteArray());
    }

    static int check(String what, boolean ok) {
        System.out.println((ok ? "  ok   " : "  FAIL ") + what);
        return ok ? 0 : 1;
    }

    private SmartTextureReturnBehaviorTest() {}
}
