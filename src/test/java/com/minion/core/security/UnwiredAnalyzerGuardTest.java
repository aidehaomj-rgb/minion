package com.minion.core.security;

import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.Assert.*;

/**
 * 能力补齐 WP10：`CmdCommandAnalyzer` / `PowerShellCommandAnalyzer` 本轮保留但不接线（开发说明 WP10 第 1 条）——
 * 接线之前要另做安全评估和「判只读但实际有副作用」的对抗测试。这里盯着：主代码里除了这两个文件自己，
 * 不得有任何地方提到它们（import、全限定名、给反射用的字符串、注释里提到都算）。要接线时先过评估，再来改这条用例。
 */
public class UnwiredAnalyzerGuardTest {

    private static final String ROOT = "src/main/java/";
    private static final String[] OWN_FILES = {
            ROOT + "com/minion/core/security/cmd/CmdCommandAnalyzer.java",
            ROOT + "com/minion/core/security/powershell/PowerShellCommandAnalyzer.java",
    };
    private static final String[] NAMES = {
            "CmdCommandAnalyzer", "com.minion.core.security.cmd",
            "PowerShellCommandAnalyzer", "com.minion.core.security.powershell",
    };

    @Test public void theUnusedAnalyzersStayUnwired() throws IOException {
        Path root = Paths.get(ROOT);
        assertTrue("要对着仓库根目录跑（找不到 " + root.toAbsolutePath() + "）", Files.isDirectory(root));
        List<String> hits = new ArrayList<String>();
        try (Stream<Path> files = Files.walk(root)) {
            for (Path file : (Iterable<Path>) files::iterator) {
                String path = file.toString().replace('\\', '/');
                if (!path.endsWith(".java") || isOwnFile(path)) continue;
                String source = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
                for (String name : NAMES)
                    if (source.contains(name)) hits.add(path + " → " + name);
            }
        }
        assertTrue("主代码里提到了还没做安全评估的 shell 分析器（接线前要另做安全评估和副作用对抗测试）: " + hits,
                hits.isEmpty());
        // 两个分析器还在（是「保留、不接线」，不是删除）；要删它们时连同这条用例一起处理
        for (String own : OWN_FILES) assertTrue("分析器应当还在: " + own, Files.isRegularFile(Paths.get(own)));
    }

    private static boolean isOwnFile(String path) {
        for (String own : OWN_FILES) if (path.equals(own)) return true;
        return false;
    }
}
