package com.minion.core.config;

import org.junit.Assume;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

import static org.junit.Assert.*;

/**
 * 2026-12-10 复核：评测子进程经环境变量 MINION_CONFIG 拿到配置覆盖项（efa5bee，里面可能有明文 model.key），
 * 读过之后变量还留在它的环境里——评测跑在 bypassPermissions 下，它起的 Bash / Python / 脚本工具 / Hook / MCP /
 * 构建进程一律继承，用例里一句 echo 就把密钥读走了。JVM 改不了自己的环境，只能每起一个这样的子进程摘一次。
 */
public class ConfigOverridesHideFromChildrenTest {

    /** 会跑模型 / 项目能影响的程序的起进程点：漏一处，那一处就是出口 */
    private static final String[] SPAWN_SITES = {
            "core/tools/BashTool.java", "core/tools/dev/ProcessTool.java", "core/tools/python/PythonRuntime.java",
            "core/plugins/ScriptToolRunner.java", "core/hooks/HookSystem.java", "core/agent/SessionHooks.java",
            "core/mcp/McpStdioTransport.java", "core/tools/dev/ValidationRunner.java", "core/tools/dev/GitCommand.java",
            "core/tools/dev/LspTool.java", "core/tools/data/GdConverter.java", "core/tools/data/LocalOcr.java",
            "core/ui/statusline/StatusLineRunner.java"};

    @Test public void theOverrideVariableIsTakenOutOfTheChildEnvironment() {
        ProcessBuilder pb = new ProcessBuilder("echo", "hi");       // 不启动，只看环境
        pb.environment().put(ConfigOverrides.ENV_NAME, "model.key=secret");
        pb.environment().put("MINION_KEEP_ME", "1");
        ConfigOverrides.hideFromChildren(pb);
        assertFalse(pb.environment().containsKey(ConfigOverrides.ENV_NAME));
        assertEquals("别的变量不动", "1", pb.environment().get("MINION_KEEP_ME"));
        ConfigOverrides.hideFromChildren(null);
        // Windows 的环境变量名不分大小写：换个写法也一样摘掉
        Assume.assumeTrue(System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win"));
        pb.environment().put("minion_config", "model.key=secret");
        ConfigOverrides.hideFromChildren(pb);
        assertTrue(pb.environment().keySet().stream().noneMatch(k -> k.equalsIgnoreCase(ConfigOverrides.ENV_NAME)));
    }

    @Test public void everySpawnThatRunsModelOrProjectInfluencedProgramsHidesIt() throws Exception {
        for (String site : SPAWN_SITES) {
            String source = new String(Files.readAllBytes(
                    Paths.get("src/main/java/com/minion", site)), StandardCharsets.UTF_8);
            assertTrue(site + " 起子进程前要调 ConfigOverrides.hideFromChildren", source.contains("ConfigOverrides.hideFromChildren("));
        }
    }
}
