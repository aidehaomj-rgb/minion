package com.minion;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * 测试辅助进程：把 JVM 输入参数、堆上限、关心的系统属性和程序参数原样写进一个文件，
 * 用来验证经 cmd /c start 派生之后选项没走样（带空格的路径、带逗号和加号的选项）。
 * 第一个程序参数 = 输出文件路径。
 */
public class JvmOptionsProbe {
    public static void main(String[] args) throws Exception {
        List<String> lines = new ArrayList<String>(
                java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments());
        lines.add("maxHeapMB=" + Runtime.getRuntime().maxMemory() / (1024 * 1024));
        lines.add("logDir=" + System.getProperty(CrashDiagnostics.LOG_DIR_PROPERTY));
        lines.add("file.encoding=" + System.getProperty("file.encoding"));
        lines.add("args=" + java.util.Arrays.toString(args));
        java.nio.file.Path target = Paths.get(args[0]);
        java.nio.file.Path tmp = target.resolveSibling(target.getFileName().toString() + ".tmp");
        Files.write(tmp, lines, StandardCharsets.UTF_8);
        try {
            Files.move(tmp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException notAtomic) {
            Files.move(tmp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
