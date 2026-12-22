import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.JarFile;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

/** 新模組的版本漂移守門；由 SmokeCheck 呼叫，不啟動遊戲。 */
public final class ClientModuleCheck {
    private ClientModuleCheck() {}

    public static void verify(Path output, Path jarPath, String mode) throws Exception {
        if (mode.equals("server-profiler")) {
            String owner = "zombie/network/GameServer";
            String desc = "(Ljava/lang/String;Lzombie/core/raknet/UdpConnection;)Ljava/lang/String;";
            String find = "(Ljava/lang/String;)Ljava/lang/Class;";
            ClassNode server;
            try (JarFile jar = new JarFile(jarPath.toFile())) {
                verifyLuaEntries(output, jar);
                server = vanilla(jar, owner);
            }
            require(!Files.exists(output.resolve("zombie/GameWindow.class")), "伺服器變體不帶客戶端的幀掛點 GameWindow");
            MethodNode before = method(server, "handleServerCommand", desc);
            int lookups = 0;
            for (MethodNode m : server.methods) lookups += calls(m, "zombie/commands/CommandBase", "findCommandCls", find);
            require(lookups == 1, "vanilla 前提：GameServer 全 class 只有 handleServerCommand 這一個 CommandBase.findCommandCls");
            // SHA 鎖只抓方法本體變動；遊戲更新多出新的指令來源時，靠全 jar 參照清冊擋下來重新盤點。
            // 清冊含任何 descriptor 的同名方法、欄位存取與 invokedynamic／ldc 的 method handle，一減一增也會變紅。
            selfTestRefs();
            requireRefs(jarPath, owner, "handleServerCommand", List.of(
                    "zombie/network/GameServer.main([Ljava/lang/String;)V call",
                    "zombie/network/GameServer.rcon(Ljava/lang/String;)Ljava/lang/String; call",
                    "zombie/network/GameServer.receiveReceiveCommand(Lzombie/core/network/ByteBufferReader;Lzombie/core/raknet/UdpConnection;S)V call"),
                    "主控台、rcon、遊戲內");
            requireRefs(jarPath, owner, "rcon", List.of(
                    "zombie/network/DiscordBot.receiveMessage(Lorg/javacord/api/event/message/MessageCreateEvent;)V call",
                    "zombie/network/RCONServer$ExecCommand.update()V call"),
                    "Discord 執行緒、RCON 主執行緒");
            String main = "zombie/network/GameServer.main([Ljava/lang/String;)V field";
            String stdin = "zombie/network/GameServer.lambda$launchCommandHandler$0()V field";
            requireRefs(jarPath, owner, "consoleCommands", List.of("zombie/network/GameServer.<clinit>()V field",
                    stdin, stdin, stdin, main, main, main, main), "主控台佇列：stdin 執行緒放入、主迴圈取出");
            String rconMain = "zombie/network/RCONServer.updateMain()V field";
            requireRefs(jarPath, "zombie/network/RCONServer", "toMain", List.of(
                    "zombie/network/RCONServer$ClientThread.handlePacket(IILjava/lang/String;)V field",
                    "zombie/network/RCONServer.<init>(ILjava/lang/String;Z)V field", rconMain, rconMain),
                    "RCON 佇列：連線執行緒放入、主執行緒取出");
            MethodNode after = method(patched(output, owner), "handleServerCommand", desc);
            require(calls(before, "zombie/commands/CommandBase", "findCommandCls", find) == 1,
                    "vanilla 前提：handleServerCommand 恰一個 CommandBase.findCommandCls");
            require(calls(after, "zombie/commands/CommandBase", "findCommandCls", find) == 0
                    && calls(after, "zombie/mdc/MdcProfileCommand", "findCommandCls", find) == 1,
                    "handleServerCommand 的 findCommandCls 同形改道 MdcProfileCommand 恰1");
            require(real(before).size() == real(after).size(), "handleServerCommand 指令數不變");
            return;
        }
        try (JarFile jar = new JarFile(jarPath.toFile())) {
            if (mode.equals("client-profiler")) {
                verifyLuaEntries(output, jar);
                verifyFrameHook(output, jarPath, jar);
                return;
            }
            if (!mode.equals("client-core")) {
                throw new IllegalArgumentException("Unknown client module: " + mode);
            }
            String exposerName = "zombie/Lua/LuaManager$Exposer";
            MethodNode originalExpose = method(vanilla(jar, exposerName), "exposeAll", "()V");
            MethodNode exposed = method(patched(output, exposerName), "exposeAll", "()V");
            List<AbstractInsnNode> tail = real(exposed);
            require(real(exposed).size() == real(originalExpose).size() + 2, "Lua expose只新增2條指令");
            require(tail.get(tail.size() - 3) instanceof VarInsnNode load && load.getOpcode() == Opcodes.ALOAD && load.var == 0
                    && tail.get(tail.size() - 2) instanceof MethodInsnNode call
                    && call.getOpcode() == Opcodes.INVOKESTATIC && call.owner.equals("zombie/mdc/MdcPatchRuntime")
                    && call.name.equals("register") && call.desc.equals("(Lzombie/Lua/LuaManager$Exposer;)V")
                    && tail.getLast().getOpcode() == Opcodes.RETURN, "Lua bridge在原註冊結束後才發布");

            ClassNode originalCore = vanilla(jar, "zombie/core/Core");
            ClassNode core = patched(output, "zombie/core/Core");
            String resetDesc = "(Ljava/lang/String;Ljava/lang/String;)V";
            List<AbstractInsnNode> reset = real(method(core, "ResetLua", resetDesc));
            require(reset.size() == real(method(originalCore, "ResetLua", resetDesc)).size() + 2,
                    "ResetLua只新增2條指令");
            require(reset.getFirst() instanceof VarInsnNode load && load.var == 0
                    && reset.get(1) instanceof MethodInsnNode call && call.name.equals("onLuaReset")
                    && call.owner.equals("zombie/mdc/MdcPatchRuntime"), "Lua reset先停止舊capture");
            MethodNode beforeRender = method(originalCore, "EndFrameUI", "()V");
            MethodNode afterRender = method(core, "EndFrameUI", "()V");
            require(calls(beforeRender, "zombie/core/logger/ExceptionLogger", "render", "()V") == 1,
                    "啟動畫面掛在原版exception popup的唯一呼叫點");
            require(calls(afterRender, "zombie/core/logger/ExceptionLogger", "render", "()V") == 0
                    && calls(afterRender, "zombie/mdc/MdcPatchRuntime", "renderEndFrameUI", "()V") == 1
                    && real(afterRender).size() == real(beforeRender).size(), "UI顯示同形改道且指令數不变");
            MethodNode renderHelper = method(patched(output, "zombie/mdc/MdcPatchRuntime"), "renderEndFrameUI", "()V");
            require(calls(renderHelper, "zombie/core/logger/ExceptionLogger", "render", "()V") == 1,
                    "啟動畫面保留原版exception popup");
        }
    }

    /** 客戶端與伺服器分析器共用的 LuaCaller 15 站。 */
    private static void verifyLuaEntries(Path output, JarFile jar) throws Exception {
        String owner = "se/krka/kahlua/integration/LuaCaller";
        ClassNode vanilla = vanilla(jar, owner);
        ClassNode patched = patched(output, owner);
        require(countOwner(vanilla, "se/krka/kahlua/vm/KahluaThread", true) == 15,
                "LuaCaller vanilla VM 邊界必須恰15處；新入口需重新盤點");
        require(countOwner(patched, "se/krka/kahlua/vm/KahluaThread", true) == 0,
                "LuaCaller 原VM邊界必須全數改道");
        require(countOwner(patched, "zombie/mdc/MdcProfilerHooks", false) == 15,
                "LuaCaller profiler helper 呼叫必須恰15處");
        for (Patcher.MethodOps op : PatchConfig.luaEntries().methods) {
            MethodNode before = method(vanilla, op.name, op.desc);
            MethodNode after = method(patched, op.name, op.desc);
            Patcher.Site site = op.redirects.getFirst();
            require(real(before).size() == real(after).size(), op.name + op.desc + " 指令數不变");
            require(calls(after, "zombie/mdc/MdcProfilerHooks", site.redirectName(),
                    Patcher.redirectDesc(site.opcode(), site.owner(), site.desc())) == 1,
                    op.name + op.desc + " 同形改道恰1");
        }
        // array overload 的 protected 包裝仍只委派給同一個 pcall，不能再量外層。
        for (String name : new String[]{"protectedCallVoid", "protectedCallBoolean"}) {
            String result = name.equals("protectedCallVoid") ? "V" : "Ljava/lang/Boolean;";
            String desc = "(Lse/krka/kahlua/vm/KahluaThread;Ljava/lang/Object;[Ljava/lang/Object;)" + result;
            require(real(method(vanilla, name, desc)).size() == real(method(patched, name, desc)).size(),
                    name + "[] 包裝沒有額外插樁");
        }
    }

    /** 客戶端才有的幀掛點：每幀恰一次、在 logic 與畫面之前，改道後前後語境不變。 */
    private static void verifyFrameHook(Path output, Path jarPath, JarFile jar) throws Exception {
        String window = "zombie/GameWindow", fps = "zombie/FPSTracking", hooks = "zombie/mdc/MdcProfilerHooks";
        requireRefs(jarPath, fps, "frameStep", List.of(window + ".frameStep()V call"), "幀掛點");
        requireRefs(jarPath, window, "frameStep", List.of(window + ".mainThreadStep()V call", window + ".mainThreadStep()V call"),
                "不限幀與限幀兩條路徑，都在遊戲主執行緒的主迴圈");
        List<AbstractInsnNode> before = real(method(vanilla(jar, window), "frameStep", "()V"));
        List<AbstractInsnNode> after = real(method(patched(output, window), "frameStep", "()V"));
        require(before.size() == after.size(), "GameWindow.frameStep 指令數不變");
        int at = -1, logic = -1;
        for (int i = 0; i < before.size(); i++) {
            if (!(before.get(i) instanceof MethodInsnNode call)) continue;
            if (call.owner.equals(fps) && call.name.equals("frameStep")) at = i;
            if (call.owner.equals(window) && call.name.equals("logic") && logic < 0) logic = i;
        }
        require(at > 0 && at < logic, "vanilla 前提：FPSTracking.frameStep 在 logic 之前");
        for (List<AbstractInsnNode> code : List.of(before, after)) {
            require(code.get(at - 1) instanceof FieldInsnNode field && field.getOpcode() == Opcodes.GETSTATIC && field.name.equals("s_fpsTracking")
                    && code.get(at + 1).getOpcode() == Opcodes.POP2, "幀掛點前接 GETSTATIC s_fpsTracking、後接 POP2（" + (code == before ? "原版" : "改後") + "）");
        }
        require(after.get(at) instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKESTATIC && call.owner.equals(hooks)
                && call.name.equals("frameStep") && call.desc.equals("(L" + fps + ";)J"), "FPSTracking.frameStep 同形改道 MdcProfilerHooks.frameStep");
        require(calls(method(patched(output, hooks), "frameStep", "(L" + fps + ";)J"), fps, "frameStep", "()J") == 1,
                "幀掛點 helper 呼叫原方法恰一次");
    }

    private static int countOwner(ClassNode node, String owner, boolean pcallOnly) {
        int count = 0;
        for (MethodNode method : node.methods) {
            for (AbstractInsnNode instruction : method.instructions) {
                if (instruction instanceof MethodInsnNode call && call.owner.equals(owner)
                        && (!pcallOnly || call.name.equals("pcall") || call.name.equals("pcallvoid") || call.name.equals("pcallBoolean"))) {
                    count++;
                }
            }
        }
        return count;
    }

    private static int calls(MethodNode node, String owner, String name, String desc) {
        int count = 0;
        for (AbstractInsnNode instruction : node.instructions) {
            if (instruction instanceof MethodInsnNode call && call.owner.equals(owner)
                    && call.name.equals(name) && call.desc.equals(desc)) count++;
        }
        return count;
    }

    private static void requireRefs(Path jarPath, String owner, String name, List<String> expected, String what) throws Exception {
        List<String> got = new ArrayList<>();
        try (JarFile jar = new JarFile(jarPath.toFile())) {
            for (var entries = jar.entries(); entries.hasMoreElements(); ) {
                var entry = entries.nextElement();
                if (!entry.getName().endsWith(".class")) continue;
                ClassNode node = new ClassNode();
                try (var in = jar.getInputStream(entry)) {
                    new ClassReader(in).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                }
                got.addAll(refs(node, owner, name));
            }
        }
        got.sort(null);
        if (!got.equals(expected)) System.out.println("  實際清冊 " + owner + "." + name + "：" + got);
        require(got.equals(expected), "vanilla 前提：全 jar 參照 " + owner + "." + name + " 的清冊不變（" + what + "）；新來源需重新盤點");
    }

    /** node 裡對 owner.name 的參照，每處一筆「class.method desc 種類」：任何 descriptor 的呼叫、欄位存取、indy／ldc 的 method handle。 */
    static List<String> refs(ClassNode node, String owner, String name) {
        List<String> found = new ArrayList<>();
        for (MethodNode m : node.methods) {
            String at = node.name + "." + m.name + m.desc;
            for (AbstractInsnNode in : m.instructions) {
                if (in instanceof MethodInsnNode c && c.owner.equals(owner) && c.name.equals(name)) found.add(at + " call");
                else if (in instanceof FieldInsnNode f && f.owner.equals(owner) && f.name.equals(name)) found.add(at + " field");
                else if (in instanceof InvokeDynamicInsnNode indy) {
                    if (handle(indy.bsm, owner, name)) found.add(at + " indy");
                    for (Object arg : indy.bsmArgs) if (handle(arg, owner, name)) found.add(at + " indy");
                } else if (in instanceof LdcInsnNode ldc && handle(ldc.cst, owner, name)) found.add(at + " ldc");
            }
        }
        return found;
    }

    private static boolean handle(Object value, String owner, String name) {
        return value instanceof Handle h && h.getOwner().equals(owner) && h.getName().equals(name);
    }

    // 負對照：清冊掃描真的看得到 method reference、ldc handle、欄位存取與別的 descriptor
    private static void selfTestRefs() {
        String gs = "zombie/network/GameServer";
        Handle rcon = new Handle(Opcodes.H_INVOKESTATIC, gs, "rcon", "(Ljava/lang/String;)Ljava/lang/String;", false);
        MethodNode m = new MethodNode(Opcodes.ACC_STATIC, "probe", "()V", null, null);
        InsnList code = m.instructions;
        code.add(new InvokeDynamicInsnNode("apply", "()Ljava/util/function/Function;",
                new Handle(Opcodes.H_INVOKESTATIC, "java/lang/invoke/LambdaMetafactory", "metafactory",
                        "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;", false),
                org.objectweb.asm.Type.getType("(Ljava/lang/Object;)Ljava/lang/Object;"), rcon,
                org.objectweb.asm.Type.getType("(Ljava/lang/String;)Ljava/lang/String;")));
        code.add(new LdcInsnNode(rcon));
        code.add(new FieldInsnNode(Opcodes.GETSTATIC, gs, "consoleCommands", "Ljava/util/ArrayList;"));
        code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, gs, "rcon", "(Ljava/lang/String;I)Ljava/lang/String;", false));
        ClassNode probe = new ClassNode();
        probe.name = "Probe";
        probe.methods.add(m);
        require(refs(probe, gs, "rcon").equals(List.of("Probe.probe()V indy", "Probe.probe()V ldc", "Probe.probe()V call"))
                && refs(probe, gs, "consoleCommands").equals(List.of("Probe.probe()V field")),
                "清冊負對照：method reference、ldc handle、新 overload 與欄位存取都會進清冊");
    }

    private static List<AbstractInsnNode> real(MethodNode node) {
        List<AbstractInsnNode> instructions = new ArrayList<>();
        for (AbstractInsnNode instruction : node.instructions) if (instruction.getOpcode() >= 0) instructions.add(instruction);
        return instructions;
    }

    private static MethodNode method(ClassNode node, String name, String desc) {
        return node.methods.stream().filter(m -> m.name.equals(name) && m.desc.equals(desc)).findFirst()
                .orElseThrow(() -> new IllegalStateException("Missing method " + node.name + "." + name + desc));
    }

    private static ClassNode vanilla(JarFile jar, String owner) throws Exception {
        var entry = jar.getJarEntry(owner + ".class");
        if (entry == null) throw new IllegalStateException("Missing vanilla class " + owner);
        try (var in = jar.getInputStream(entry)) {
            ClassNode node = new ClassNode();
            new ClassReader(in).accept(node, 0);
            return node;
        }
    }

    private static ClassNode patched(Path output, String owner) throws Exception {
        ClassNode node = new ClassNode();
        new ClassReader(Files.readAllBytes(output.resolve(owner + ".class"))).accept(node, 0);
        return node;
    }

    private static void require(boolean condition, String label) {
        if (!condition) throw new IllegalStateException(label);
        System.out.println("PASS " + label);
    }
}
