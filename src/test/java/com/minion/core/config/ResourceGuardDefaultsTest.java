package com.minion.core.config;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

/**
 * Win7 / 8GB 资源兜底的出厂默认值：config.properties 模板里的值就是所有安装读到的值
 * （外部 config.properties 是首启时从这份模板生成的，老安装的文件里没有这些键，读到的同样是模板值）。
 * 另外把各项之间的数量关系钉住：token 是累计口径（每次模型请求的输入 token 也算），
 * 取值之间不自洽的话，看起来是请求数 / 时长在把关，实际几步之后 token 先耗尽。
 */
public class ResourceGuardDefaultsTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private Config fresh() throws Exception {
        return Config.load(tmp.newFolder().toPath());   // 空目录：外部文件按模板生成
    }

    @Test public void shippedDefaultsGuardAn8gbMachine() throws Exception {
        Config c = fresh();
        assertEquals("并行子 Agent 数：每个子 Agent 是一个完整的 AgentLoop，8GB 机器上 4 个并行是 OOM 的直接来源",
                2, c.childConcurrency());
        assertEquals(3_000_000L, c.childMaxTokensPerRun());
        assertEquals(24L, c.runBudgetMaxChildren());
        assertEquals(30_000_000L, c.runBudgetMaxTokens());
        assertEquals("24 小时", 86_400_000L, c.runBudgetMaxWallMillis());
        assertEquals(400L, c.runBudgetMaxRequests());
        assertEquals(6L, c.runBudgetMaxManualRetries());
        assertFalse("后台任意Python默认拒绝",c.agentChildPythonRunCode());
    }

    @Test public void anInstallCanStillLiftOrTightenEveryLimit() throws Exception {
        Path dir = tmp.newFolder().toPath();
        Files.write(dir.resolve("config.properties"), (
                "agent.childConcurrency=4\n"
                + "agent.child.maxTokensPerRun=0\n"
                + "agent.run.maxChildren=0\n"
                + "agent.run.maxTokens=0\n"
                + "agent.run.maxWallMillis=0\n"
                + "agent.run.maxRequests=0\n"
                + "agent.run.maxManualRetries=0\n").getBytes(StandardCharsets.UTF_8));
        Config c = Config.load(dir);
        assertEquals(4, c.childConcurrency());
        assertEquals(0L, c.childMaxTokensPerRun());
        assertEquals(0L, c.runBudgetMaxChildren());
        assertEquals(0L, c.runBudgetMaxTokens());
        assertEquals(0L, c.runBudgetMaxWallMillis());
        assertEquals(0L, c.runBudgetMaxRequests());
        assertEquals(0L, c.runBudgetMaxManualRetries());
    }

    /** 按平均每次模型请求 5 万 token（含输入）估：请求数上限应当先于 token 上限到来，token 只是极端大上下文的兜底 */
    @Test public void tokenCapDoesNotUndercutTheRequestCapAtNormalContextSizes() throws Exception {
        Config c = fresh();
        assertTrue("根任务 token 上限 " + c.runBudgetMaxTokens() + " 容不下 " + c.runBudgetMaxRequests()
                        + " 次平均 5 万 token 的请求", c.runBudgetMaxTokens() >= c.runBudgetMaxRequests() * 50_000L);
        assertTrue("单个子任务的 token 上限 " + c.childMaxTokensPerRun() + " 容不下 40 次平均 5 万 token 的请求",
                c.childMaxTokensPerRun() >= 40 * 50_000L);
        assertTrue("根任务 token 上限至少要容得下 4 个子任务各自跑满",
                c.runBudgetMaxTokens() >= 4 * c.childMaxTokensPerRun());
    }
}
