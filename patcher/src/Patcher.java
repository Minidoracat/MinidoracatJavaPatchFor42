import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.jar.JarFile;

/**
 * PZ loose-class patcher（B42 伺服器）。
 *
 * 原則：只做「堆疊形狀不變」的 bytecode 手術，原 class 的 StackMapFrames 與
 * max stack/locals 原樣保留（ClassWriter flags=0），把驗證風險壓到最低：
 *   1. redirect —— 把指定呼叫指令改道為指定 helper 的同形 INVOKESTATIC 方法
 *      （receiver 變第一參數；淨堆疊效果與指令長度皆不變）。helper 用 javac
 *      對遊戲 jar 正常編譯，不做方法合成。字串串接的 INVOKEDYNAMIC 也能這樣改道
 *      （Site 的 opcode 填 INVOKEDYNAMIC，owner、name 填 bootstrap 方法的類別與名字，desc 填 call site 的，helper 描述子相同）：
 *      堆疊效果與 frames 不變，指令由 5 bytes 變 3 bytes；recipe 由 SmokeCheck 鎖原版本體。
 *   2. constChange —— 替換方法內 LDC/BIPUSH/SIPUSH 數值常數（同長度指令、堆疊不變）。
 *
 * 守門：每個 MethodOps 帶 expectedHits，逐方法核對實際命中數——任何 build 漂移
 * （呼叫點增減、descriptor 變更、方法改名）都讓建置失敗而非默默出錯。
 * 輸出 manifest：每個 patch class 的「原版 jar class SHA256＋手術後 SHA256」——
 * install.sh 據此做同源驗證與 payload 完整性 preflight。
 */
public final class Patcher {

    record Site(int opcode, String owner, String name, String desc, String redirectOwner, String redirectName) {
        Site(int opcode, String owner, String name, String desc, String redirectName) {
            this(opcode, owner, name, desc, FILTER_OWNER, redirectName);
        }
    }
    record ConstChange(Object from, Object to) {}

    /**
     * 分頁筆數 clamp：鎖定「INVOKESTATIC site → istore C → iload O → iload C → iadd → istore O」
     * 全序（C＝筆數 slot、O＝offset slot，slot 一致性逐步核對），在 istore O 之後插入
     * 「iload C; INVOKESTATIC helper(I)I; istore C」。線性插入、無新分支、堆疊峰值 1、
     * frames 不需增補；序列任何一步不符即整段放棄（命中數守門會讓建置失敗）。
     * helper 內部以 v3 專用 buffer 的 remaining() 計算上限（保險絲，隔離後不應觸發）。
     */
    record CountClamp(String siteOwner, String siteName, String siteDesc,
                      String helperOwner, String helperName) {}

    /**
     * 欄位讀取同形替換：在每個 {@code opcode}（GETFIELD／GETSTATIC）owner.name:desc 之後插入
     * 「INVOKESTATIC helper(desc)desc」——吃掉共享欄位值、回傳替身。堆疊 1→1、線性、
     * 無新分支；只作用於所屬 MethodOps 的方法，命中數計入該方法守門。
     *
     * <p>GETFIELD 版原用於 popman v3 buffer 隔離（42.20.2 官方收編已退役）；
     * GETSTATIC 版用於 W7 朝向暫存執行緒隔離（見 PatchConfig）。指令長度兩者皆 3 bytes，
     * 且插入的 INVOKESTATIC 同樣 3 bytes，故 offset 位移只來自插入本身，frames 不受影響。
     */
    record FieldGetSwap(int opcode, String owner, String name, String desc,
                        String helperOwner, String helperName) {
        // 契約封死：只有兩種 GET 的堆疊效果是 1→1（推一個值），插入 helper 才是同形替換。
        // 誤傳 PUT 會讓 visitor 對「已被消費的值」插入 helper——assignment-expression 那類
        // 留有 duplicated value 的 bytecode 甚至不保證 verifier 會攔住（codex 審查發現）。
        FieldGetSwap {
            if (opcode != Opcodes.GETFIELD && opcode != Opcodes.GETSTATIC) {
                throw new IllegalArgumentException(
                        "FieldGetSwap 只支援 GETFIELD／GETSTATIC，收到 opcode=" + opcode);
            }
        }
        String helperDesc() {
            return "(" + desc + ")" + desc;
        }
    }

    /**
     * 欄位讀取改道：把 {@code GETFIELD owner.name:desc} 換成 {@code INVOKESTATIC helper(Lowner;)desc}——receiver 變成
     * helper 的唯一參數，回傳值取代欄位值。與 redirect 同形：堆疊效果（objectref → 值）與指令長度（3 bytes）都不變，
     * 原 frames 照舊有效；和 FieldGetSwap 不同的是 helper 拿得到 receiver。只作用於所屬 MethodOps 的方法，命中數計入
     * 該方法守門。W37 首用（2026-10-21）：放下動物時建構子的格子座標改讀 helper。
     */
    record FieldGetRedirect(String owner, String name, String desc, String helperOwner, String helperName) {
        String helperDesc() {
            return "(L" + owner + ";)" + desc;
        }
    }

    /**
     * 欄位寫入改道：把 {@code PUTFIELD owner.name:desc} 換成 {@code INVOKESTATIC helper(Lowner;desc)V}——receiver 與要寫的值
     * 變成 helper 的兩個參數，寫入由 helper 自己做。堆疊效果（objectref, 值 → 空）與指令長度（3 bytes）都不變，原 frames
     * 照舊有效；和 FieldPutWrap 不同的是 helper 拿得到 receiver，也就讀得到寫入前的舊值。只作用於所屬 MethodOps 的方法，
     * 命中數計入該方法守門。W150 首用：合成貼圖換新時歸還舊的那張。
     */
    record FieldPutRedirect(String owner, String name, String desc, String helperOwner, String helperName) {
        String helperDesc() {
            return "(L" + owner + ";" + desc + ")V";
        }
    }

    /**
     * 欄位寫入前包裝：在每個 {@code opcode}（PUTFIELD／PUTSTATIC）owner.name:desc <b>之前</b>插入
     * 「INVOKESTATIC helper(desc)desc」——把即將寫入的值換成 helper 的回傳值。堆疊 1→1（PUTFIELD 的
     * objectref 留在值的下方不受影響）、線性、無新分支；只作用於所屬 MethodOps 的方法，命中數計入該方法守門。
     *
     * <p>與 FieldGetSwap 方向相反：GET 在「之後」接 helper；PUT 必須在「之前」——寫入之後值已被消費
     * （FieldGetSwap 拒收 PUT 的原因）。W45 首用：IsoCell 建構子把 processItems 的新 ArrayList 包成
     * 自帶身分索引的子類。
     */
    record FieldPutWrap(int opcode, String owner, String name, String desc,
                        String helperOwner, String helperName) {
        FieldPutWrap {
            if (opcode != Opcodes.PUTFIELD && opcode != Opcodes.PUTSTATIC) {
                throw new IllegalArgumentException(
                        "FieldPutWrap 只支援 PUTFIELD／PUTSTATIC，收到 opcode=" + opcode);
            }
        }
        String helperDesc() {
            return "(" + desc + ")" + desc;
        }
    }

    /**
     * 方法頭部 null 守衛：aload &lt;slot&gt;［; invokevirtual owner.name desc］; ifnonnull L; return; L:[F_SAME]。
     * 插在原第一條指令前（含 super 呼叫之前）；堆疊峰值 1、locals 不變、原 frames 照舊——
     * 新 branch target 只需補一個 F_SAME（與初始 frame 等價，後續壓縮 frame 的 delta 鏈不受影響）。
     */
    record HeadGuard(int varSlot, String callOwner, String callName, String callDesc) {}

    /**
     * 方法頭線性呼叫（v2.0 起，貼圖洩漏根治用）：visitCode 後插
     * `[ai]load &lt;slots...&gt;; invokestatic helperOwner.helperName helperDesc`（desc 依序收各
     * slot 的型別、回 void；載入指令依 desc 的參數型別選 aload 或 iload）。預設 slots={0}＝原 receiver 版
     * （instance 方法的 this；static 方法的第一參數）。W20 起支援多 reference slot（如 ContainerID.set 雙參
     * 的 slot 1+2），W84 起也收 int 參數（FBORenderCell.renderOneLevel_Blood 的 chunk 與範圍）——仍純線性、
     * 無分支、無新 branch target，frames 完全不需增補；堆疊峰值 = slots.length，visitMaxs 以其保底。
     * slot 必須是方法簽名內、型別與 desc 相符的 reference 或 int 參數（頭部尚無任何 store，local 只有參數本身）。
     * helper 對遊戲 jar 正常編譯，內部自帶冪等與例外紀律。
     */
    record HeadCall(String helperOwner, String helperName, String helperDesc, int[] slots) {
        HeadCall(String helperOwner, String helperName, String helperDesc) {
            this(helperOwner, helperName, helperDesc, new int[]{0});
        }
        HeadCall {
            org.objectweb.asm.Type[] args = org.objectweb.asm.Type.getArgumentTypes(helperDesc);
            if (args.length != slots.length || !helperDesc.endsWith(")V")) {
                throw new IllegalArgumentException("HeadCall desc 與 slots 不符：" + helperDesc);
            }
            for (org.objectweb.asm.Type t : args) {
                int sort = t.getSort();
                if (sort != org.objectweb.asm.Type.OBJECT && sort != org.objectweb.asm.Type.ARRAY
                        && sort != org.objectweb.asm.Type.INT) {
                    throw new IllegalArgumentException("HeadCall 只收 reference 與 int 參數：" + helperDesc);
                }
            }
        }
        /** 第 k 個 slot 的載入指令（ALOAD 或 ILOAD）。 */
        int loadOpcode(int k) {
            return org.objectweb.asm.Type.getArgumentTypes(helperDesc)[k].getOpcode(Opcodes.ILOAD);
        }
    }

    /**
     * instance 方法頭部的 int 參數過濾（W49 首用）：visitCode 後插
     * {@code aload_0; iload <slot>; invokestatic helper(L<owner>;I)I; istore <slot>}——以 helper 回傳值取代該參數。
     * 純線性、無新 branch target；slot 型別仍是 int，原 frames 照舊有效；堆疊峰值 2。只支援 instance 方法
     * （slot 0＝this）且 slot 必須是 int 參數（頭部尚無任何 store）。
     */
    record HeadIntFilter(int slot, String helperOwner, String helperName, String helperDesc) {}

    /**
     * void instance 方法尾部線性呼叫：每個 RETURN 前插
     * {@code aload_0; invokestatic helperOwner.helperName helperDesc}。與 HeadCall 同形，
     * 純線性、無新 branch/frame（RETURN 前的 frame 狀態不變，插入的兩條指令不引入 branch
     * target）。W16 首用（2026-09-02 隨其退役移除）；W10-C 復用於 NetTimedAction.start 尾部
     * （setTimeData 之後讀 duration）。
     */
    record TailCall(String helperOwner, String helperName, String helperDesc) {}

    /**
     * 建構子中途丟例外時的收尾（W129 首用）：從 {@code super(...)} 返回之後到方法結尾包一個 catch-any，handler 加在方法最後：
     * {@code [F_FULL locals={owner} stack={Throwable}]; aload_0; invokestatic helper(Throwable, owner)Throwable; athrow}。
     * 原碼與原 frames 一條不動；super() 返回後 slot 0 就是初始化完的 this，範圍內每一點都能併進 handler 的 frame。
     * helper 回傳要拋的例外（照原版就回傳收到的那個）。super() 自己丟的例外不在範圍內。
     */
    record CtorCatch(String owner, String superOwner, String helperOwner, String helperName) {
        String helperDesc() {
            return "(Ljava/lang/Throwable;L" + owner + ";)Ljava/lang/Throwable;";
        }
    }

    static final class MethodOps {
        final String name, desc;
        final List<Site> redirects = new ArrayList<>();
        final List<ConstChange> consts = new ArrayList<>();
        HeadGuard headGuard = null;
        HeadCall headCall = null;
        HeadIntFilter headIntFilter = null;
        TailCall tailCall = null;
        CtorCatch ctorCatch = null;
        CountClamp countClamp = null;
        FieldGetSwap fieldGetSwap = null;
        final List<FieldPutWrap> fieldPutWraps = new ArrayList<>();
        final List<FieldGetRedirect> fieldGetRedirects = new ArrayList<>();
        final List<FieldPutRedirect> fieldPutRedirects = new ArrayList<>();
        int expectedHits = 0;
        int actualHits = 0;
        MethodOps(String name, String desc) { this.name = name; this.desc = desc; }
    }

    static final class ClassPatch {
        final String internalName;
        final List<MethodOps> methods = new ArrayList<>();
        ClassPatch(String internalName) { this.internalName = internalName; }
        MethodOps method(String name, String desc) {
            MethodOps m = new MethodOps(name, desc);
            methods.add(m);
            return m;
        }
    }

    static final String FILTER_OWNER = "zombie/mdc/LogFilter";

    static final class PatchingVisitor extends ClassVisitor {
        final ClassPatch patch;
        PatchingVisitor(ClassVisitor cv, ClassPatch patch) {
            super(Opcodes.ASM9, cv);
            this.patch = patch;
        }
        @Override
        public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
            MethodVisitor mv = super.visitMethod(access, name, desc, sig, ex);
            for (MethodOps ops : patch.methods) {
                if (ops.name.equals(name) && ops.desc.equals(desc)) {
                    return new MethodSurgeon(mv, ops);
                }
            }
            return mv;
        }
    }

    static final class MethodSurgeon extends MethodVisitor {
        final MethodOps ops;
        /** CountClamp 狀態機：0=待命 1=看到 site 呼叫 2=istore C 3=iload O 4=iload C 5=iadd。 */
        int clampState = 0;
        int clampCountSlot = -1;
        int clampOffsetSlot = -1;
        /** CtorCatch 的 handler；null＝還沒看到 super()。 */
        org.objectweb.asm.Label ctorCatchHandler = null;
        MethodSurgeon(MethodVisitor mv, MethodOps ops) {
            super(Opcodes.ASM9, mv);
            this.ops = ops;
        }
        @Override
        public void visitCode() {
            super.visitCode();
            HeadGuard g = ops.headGuard;
            if (g != null) {
                super.visitVarInsn(Opcodes.ALOAD, g.varSlot());
                if (g.callOwner() != null) {
                    super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, g.callOwner(), g.callName(), g.callDesc(), false);
                }
                org.objectweb.asm.Label cont = new org.objectweb.asm.Label();
                super.visitJumpInsn(Opcodes.IFNONNULL, cont);
                super.visitInsn(Opcodes.RETURN);
                super.visitLabel(cont);
                super.visitFrame(Opcodes.F_SAME, 0, null, 0, null);
                ops.actualHits++;
            }
            HeadCall hc = ops.headCall;
            if (hc != null) {
                for (int k = 0; k < hc.slots().length; k++) {
                    super.visitVarInsn(hc.loadOpcode(k), hc.slots()[k]);
                }
                super.visitMethodInsn(Opcodes.INVOKESTATIC, hc.helperOwner(), hc.helperName(),
                        hc.helperDesc(), false);
                ops.actualHits++;
            }
            HeadIntFilter hf = ops.headIntFilter;
            if (hf != null) {
                super.visitVarInsn(Opcodes.ALOAD, 0);
                super.visitVarInsn(Opcodes.ILOAD, hf.slot());
                super.visitMethodInsn(Opcodes.INVOKESTATIC, hf.helperOwner(), hf.helperName(), hf.helperDesc(), false);
                super.visitVarInsn(Opcodes.ISTORE, hf.slot());
                ops.actualHits++;
            }
        }

        @Override
        public void visitMaxs(int maxStack, int maxLocals) {
            CtorCatch cc = ops.ctorCatch;
            if (cc != null) {
                if (ctorCatchHandler == null) {
                    throw new IllegalStateException("CtorCatch 找不到 " + cc.superOwner() + ".<init>：" + ops.name + ops.desc);
                }
                super.visitLabel(ctorCatchHandler);
                super.visitFrame(Opcodes.F_FULL, 1, new Object[]{cc.owner()}, 1, new Object[]{"java/lang/Throwable"});
                super.visitVarInsn(Opcodes.ALOAD, 0);
                super.visitMethodInsn(Opcodes.INVOKESTATIC, cc.helperOwner(), cc.helperName(), cc.helperDesc(), false);
                super.visitInsn(Opcodes.ATHROW);
                maxStack = Math.max(maxStack, 2);
            }
            // 頭部插入峰值＝載入的 slot 數（單 slot 版=1）；HeadIntFilter 的 this＋int 峰值為 2
            int minimum;
            if (ops.headCall != null) {
                minimum = Math.max(ops.headCall.slots().length,
                        ops.headGuard != null || ops.tailCall != null ? 1 : 0);
            } else {
                minimum = ops.headGuard != null || ops.tailCall != null ? 1 : 0;
            }
            super.visitMaxs(Math.max(maxStack, ops.headIntFilter != null ? Math.max(minimum, 2) : minimum), maxLocals);
        }
        @Override
        public void visitMethodInsn(int opcode, String owner, String name, String desc, boolean itf) {
            for (Site s : ops.redirects) {
                if (s.opcode() == opcode && s.owner().equals(owner) && s.name().equals(name) && s.desc().equals(desc)) {
                    clampState = 0;
                    super.visitMethodInsn(Opcodes.INVOKESTATIC, s.redirectOwner(), s.redirectName(),
                            redirectDesc(opcode, owner, desc), false);
                    ops.actualHits++;
                    return;
                }
            }
            super.visitMethodInsn(opcode, owner, name, desc, itf);
            CtorCatch cc = ops.ctorCatch;
            if (cc != null && opcode == Opcodes.INVOKESPECIAL && name.equals("<init>") && owner.equals(cc.superOwner())) {
                // 命中數和 RETURN 共用一個計數，多一個 super 類別的建構呼叫、少一個 RETURN 會互相抵銷，所以這裡自己守恰一次。
                if (ctorCatchHandler != null) {
                    throw new IllegalStateException("CtorCatch 有兩個 " + cc.superOwner() + ".<init>：" + ops.name + ops.desc);
                }
                ctorCatchHandler = new org.objectweb.asm.Label();
                org.objectweb.asm.Label start = new org.objectweb.asm.Label();
                super.visitTryCatchBlock(start, ctorCatchHandler, ctorCatchHandler, null);   // ASM 規定先於 label
                super.visitLabel(start);
                ops.actualHits++;
            }
            CountClamp c = ops.countClamp;
            clampState = c != null && opcode == Opcodes.INVOKESTATIC && c.siteOwner().equals(owner)
                    && c.siteName().equals(name) && c.siteDesc().equals(desc) ? 1 : 0;
        }

        @Override
        public void visitVarInsn(int opcode, int var) {
            super.visitVarInsn(opcode, var);
            CountClamp c = ops.countClamp;
            if (c == null) {
                return;
            }
            switch (clampState) {
                case 1 -> {
                    if (opcode == Opcodes.ISTORE) { clampCountSlot = var; clampState = 2; } else { clampState = 0; }
                }
                case 2 -> {
                    if (opcode == Opcodes.ILOAD && var != clampCountSlot) {
                        clampOffsetSlot = var; clampState = 3;
                    } else { clampState = 0; }
                }
                case 3 -> {
                    clampState = opcode == Opcodes.ILOAD && var == clampCountSlot ? 4 : 0;
                }
                case 5 -> {
                    if (opcode == Opcodes.ISTORE && var == clampOffsetSlot) {
                        super.visitVarInsn(Opcodes.ILOAD, clampCountSlot);
                        super.visitMethodInsn(Opcodes.INVOKESTATIC, c.helperOwner(), c.helperName(), "(I)I", false);
                        super.visitVarInsn(Opcodes.ISTORE, clampCountSlot);
                        ops.actualHits++;
                    }
                    clampState = 0;
                }
                default -> clampState = 0;
            }
        }

        @Override
        public void visitInsn(int opcode) {
            TailCall tc = ops.tailCall;
            if (tc != null && opcode == Opcodes.RETURN) {
                super.visitVarInsn(Opcodes.ALOAD, 0);
                super.visitMethodInsn(Opcodes.INVOKESTATIC, tc.helperOwner(), tc.helperName(),
                        tc.helperDesc(), false);
                ops.actualHits++;
            }
            super.visitInsn(opcode);
            clampState = clampState == 4 && opcode == Opcodes.IADD ? 5 : 0;
        }

        @Override
        public void visitJumpInsn(int opcode, org.objectweb.asm.Label label) {
            super.visitJumpInsn(opcode, label);
            clampState = 0;
        }

        @Override
        public void visitFieldInsn(int opcode, String owner, String name, String desc) {
            if (opcode == Opcodes.GETFIELD) {
                for (FieldGetRedirect fr : ops.fieldGetRedirects) {
                    if (fr.owner().equals(owner) && fr.name().equals(name) && fr.desc().equals(desc)) {
                        super.visitMethodInsn(Opcodes.INVOKESTATIC, fr.helperOwner(), fr.helperName(), fr.helperDesc(), false);
                        ops.actualHits++;
                        clampState = 0;
                        return;
                    }
                }
            }
            if (opcode == Opcodes.PUTFIELD) {
                for (FieldPutRedirect pr : ops.fieldPutRedirects) {
                    if (pr.owner().equals(owner) && pr.name().equals(name) && pr.desc().equals(desc)) {
                        super.visitMethodInsn(Opcodes.INVOKESTATIC, pr.helperOwner(), pr.helperName(), pr.helperDesc(), false);
                        ops.actualHits++;
                        clampState = 0;
                        return;
                    }
                }
            }
            for (FieldPutWrap pw : ops.fieldPutWraps) {
                if (opcode == pw.opcode() && pw.owner().equals(owner) && pw.name().equals(name) && pw.desc().equals(desc)) {
                    super.visitMethodInsn(Opcodes.INVOKESTATIC, pw.helperOwner(), pw.helperName(), pw.helperDesc(), false);
                    ops.actualHits++;
                }
            }
            super.visitFieldInsn(opcode, owner, name, desc);
            FieldGetSwap sw = ops.fieldGetSwap;
            if (sw != null && opcode == sw.opcode()
                    && sw.owner().equals(owner) && sw.name().equals(name) && sw.desc().equals(desc)) {
                super.visitMethodInsn(Opcodes.INVOKESTATIC, sw.helperOwner(), sw.helperName(), sw.helperDesc(), false);
                ops.actualHits++;
            }
            clampState = 0;
        }

        @Override
        public void visitTypeInsn(int opcode, String type) {
            super.visitTypeInsn(opcode, type);
            clampState = 0;
        }

        @Override
        public void visitIincInsn(int varIndex, int increment) {
            super.visitIincInsn(varIndex, increment);
            clampState = 0;
        }

        @Override
        public void visitInvokeDynamicInsn(String name, String desc, org.objectweb.asm.Handle handle, Object... args) {
            clampState = 0;
            for (Site s : ops.redirects) {
                if (s.opcode() == Opcodes.INVOKEDYNAMIC && s.owner().equals(handle.getOwner())
                        && s.name().equals(handle.getName()) && s.desc().equals(desc)) {
                    super.visitMethodInsn(Opcodes.INVOKESTATIC, s.redirectOwner(), s.redirectName(),
                            redirectDesc(s.opcode(), s.owner(), desc), false);
                    ops.actualHits++;
                    return;
                }
            }
            super.visitInvokeDynamicInsn(name, desc, handle, args);
        }

        @Override
        public void visitTableSwitchInsn(int min, int max, org.objectweb.asm.Label dflt, org.objectweb.asm.Label... labels) {
            super.visitTableSwitchInsn(min, max, dflt, labels);
            clampState = 0;
        }

        @Override
        public void visitLookupSwitchInsn(org.objectweb.asm.Label dflt, int[] keys, org.objectweb.asm.Label[] labels) {
            super.visitLookupSwitchInsn(dflt, keys, labels);
            clampState = 0;
        }

        @Override
        public void visitMultiANewArrayInsn(String descriptor, int numDimensions) {
            super.visitMultiANewArrayInsn(descriptor, numDimensions);
            clampState = 0;
        }

        @Override
        public void visitFrame(int type, int numLocal, Object[] local, int numStack, Object[] stack) {
            super.visitFrame(type, numLocal, local, numStack, stack);
            // StackMapFrame＝控制流合流點；pattern 跨越合流點即語意不明，放棄（codex 對抗審查發現）
            clampState = 0;
        }
        @Override
        public void visitLdcInsn(Object value) {
            clampState = 0;
            for (ConstChange c : ops.consts) {
                if (c.from().equals(value)) {
                    super.visitLdcInsn(c.to());
                    ops.actualHits++;
                    return;
                }
            }
            super.visitLdcInsn(value);
        }
        @Override
        public void visitIntInsn(int opcode, int operand) {
            clampState = 0;
            if (opcode == Opcodes.BIPUSH || opcode == Opcodes.SIPUSH) {
                for (ConstChange c : ops.consts) {
                    if (c.from() instanceof Integer i && i == operand && c.to() instanceof Integer t) {
                        super.visitIntInsn(opcode, t);
                        ops.actualHits++;
                        return;
                    }
                }
            }
            super.visitIntInsn(opcode, operand);
        }
    }

    /** redirect 目標簽名：有 receiver 時前置（static 與 invokedynamic 沒有），回傳型別沿用原 desc。 */
    static String redirectDesc(int opcode, String owner, String desc) {
        if (opcode == Opcodes.INVOKESTATIC || opcode == Opcodes.INVOKEDYNAMIC) {
            return desc;
        }
        return "(L" + owner + ";" + desc.substring(1);
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 3 && args.length != 4) {
            System.err.println("用法: Patcher <projectzomboid.jar> <輸出目錄> <manifest> [client|client-lowmem|client-compat|client-core|client-profiler|server-profiler|server-profiler-only]");
            System.exit(2);
        }
        Path jarPath = Path.of(args[0]);
        Path outDir = Path.of(args[1]);
        Path manifestPath = Path.of(args[2]);

        List<ClassPatch> patches = switch (args.length == 4 ? args[3] : "server") {
            case "server" -> PatchConfig.all();
            case "client" -> PatchConfig.client(false);
            case "client-lowmem" -> PatchConfig.client(true);
            case "client-compat" -> PatchConfig.clientCompat();
            case "client-core" -> PatchConfig.clientCore();
            case "client-profiler" -> PatchConfig.clientProfiler();
            case "server-profiler" -> PatchConfig.serverProfiler();
            case "server-profiler-only" -> PatchConfig.serverProfilerOnly();
            default -> throw new IllegalArgumentException("未知 patch 集合: " + args[3]);
        };
        List<String> manifest = new ArrayList<>();
        List<String> failures = new ArrayList<>();
        MessageDigest sha = MessageDigest.getInstance("SHA-256");

        try (JarFile jar = new JarFile(jarPath.toFile())) {
            for (ClassPatch p : patches) {
                String entryName = p.internalName + ".class";
                var entry = jar.getEntry(entryName);
                if (entry == null) {
                    failures.add("jar 內找不到 " + entryName);
                    continue;
                }
                byte[] original = jar.getInputStream(entry).readAllBytes();
                String origSha = HexFormat.of().formatHex(sha.digest(original));

                ClassReader cr = new ClassReader(original);
                ClassWriter cw = new ClassWriter(0);   // frames/maxs 原樣保留
                cr.accept(new PatchingVisitor(cw, p), 0);

                // 遊戲更新對版時一次列出全部漂移，不在第一個不符就停
                int total = 0;
                boolean drifted = false;
                for (MethodOps m : p.methods) {
                    if (m.actualHits != m.expectedHits) {
                        failures.add(p.internalName + "." + m.name + m.desc
                                + " 命中數 " + m.actualHits + " != 預期 " + m.expectedHits);
                        drifted = true;
                    }
                    total += m.actualHits;
                }
                if (drifted) {
                    continue;
                }

                byte[] patched = cw.toByteArray();
                Path out = outDir.resolve(entryName);
                Files.createDirectories(out.getParent());
                Files.write(out, patched);
                manifest.add(entryName + "\t" + origSha + "\t"
                        + HexFormat.of().formatHex(sha.digest(patched)) + "\t" + total + "hits");
                System.out.printf("patched %-70s %d hits%n", entryName, total);
            }
        }
        if (!failures.isEmpty()) {
            failures.forEach(f -> System.err.println("[漂移] " + f));
            // -Dpatcher.partial=true：遊戲更新對版期間，先寫出沒漂移的 class 與 manifest 給個別測試用，
            // 結束碼仍非 0，build.ps1 照樣中止（不會出包）
            if (!Boolean.getBoolean("patcher.partial")) {
                throw new IllegalStateException(failures.size() + " 處命中數不符或 class 不存在"
                        + "（build 已漂移？重新分析後更新 PatchConfig）");
            }
        }
        Files.createDirectories(manifestPath.getParent());
        // 強制 LF：manifest 會被伺服器端 bash 逐行解析，CRLF 會污染欄位
        Files.writeString(manifestPath, String.join("\n", manifest) + "\n");
        System.out.println("manifest -> " + manifestPath + "（" + manifest.size() + " classes）");
        if (!failures.isEmpty()) {
            System.err.println("[partial] " + failures.size() + " 處漂移未寫出，結束碼 3");
            System.exit(3);
        }
    }

    private Patcher() {}
}
