package mdc.diagnostics;

import com.sun.tools.attach.VirtualMachine;
import java.nio.file.Path;

/** 用法：LuaHistAttach &lt;pid&gt; &lt;agent.jar 絕對路徑&gt; '&lt;output 絕對路徑&gt;|&lt;seconds&gt;' */
public final class LuaHistAttach {
    public static void main(String[] args) throws Exception {
        if (args.length != 3) {
            throw new IllegalArgumentException("pid agent.jar 'output|seconds'");
        }
        Path jar = Path.of(args[1]);
        Path out = Path.of(args[2].split("\\|")[0]);
        if (!jar.isAbsolute() || !out.isAbsolute()) {
            throw new IllegalArgumentException("absolute paths required");
        }
        VirtualMachine vm = VirtualMachine.attach(args[0]);
        try {
            vm.loadAgent(jar.toString(), args[2]);
        } finally {
            vm.detach();
        }
    }

    private LuaHistAttach() {}
}
