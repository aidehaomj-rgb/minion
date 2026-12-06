package com.minion.core.agent;

import com.minion.core.config.Config;
import com.minion.core.context.ContextManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;

import static org.junit.Assert.*;

/** 子 Agent 运行时拿到的是主模型「自动压缩点」的原始值（0 = 留空），不能是已代入默认的 150K：
 *  150000 ≥ 8192 会被当成用户显式填的，小窗口模型的子 Agent 压缩线就会和主 Agent 对不上（审查指出）。 */
public class AgentLoopChildRuntimeConfigTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static AgentRuntime childRuntime(AgentLoop loop, Path root) throws Exception {
        java.lang.reflect.Method method = AgentLoop.class.getDeclaredMethod("childRuntime", String.class, String.class, String.class);
        method.setAccessible(true);
        return (AgentRuntime) method.invoke(loop, null, "child-1", root.toString());
    }

    @Test public void childrenInheritTheRawTriggerNotTheResolvedDefault() throws Exception {
        Path root = tmp.newFolder("child-runtime").toPath();
        ContextManager cm = new ContextManager(131072, 0.8, 50, new FakeLlmClient(), 0);
        AgentLoop loop = new AgentLoop(new FakeLlmClient(), new ToolRegistry(),
                new SystemPromptBuilder(root.resolve("project.md").toString()),
                new ConfirmGate(Config.load(root), new FakeConfirmUi(ConfirmUi.Decision.REJECT)), new AgentUi(){}, cm,
                new Workspace(root.toString()), Session.create(root.toString(), "same-model"));
        try {
            AgentRuntime blank = childRuntime(loop, root);
            assertEquals("留空：传 0，子 Agent 自己按“默认 150K 与比例线取小”算", 0, blank.stableContextTokens);
            assertEquals(131072, blank.maxContext);
            assertEquals(104857, ContextManager.triggerLine(blank.maxContext, blank.threshold, blank.outputReserveTokens, blank.stableContextTokens));

            cm.setStableContextTokens(120000);
            AgentRuntime explicit = childRuntime(loop, root);
            assertEquals("显式：子 Agent 拿到同一个数", 120000, explicit.stableContextTokens);
            assertEquals("主 Agent 的压缩线与子 Agent 按同一规则算出来的一致", cm.autoCompressAtTokens(),
                    ContextManager.triggerLine(explicit.maxContext, explicit.threshold, explicit.outputReserveTokens, explicit.stableContextTokens));
        } finally { loop.interrupt(); loop.shutdown(); }
    }

    @Test public void explicitIndependentReviewModelReachesTheChildRuntimeFactory() throws Exception {
        Path root = tmp.newFolder("explicit-review-model").toPath();
        ContextManager cm = new ContextManager(131072, 0.8, 50, new FakeLlmClient(), 0);
        AgentLoop loop = new AgentLoop(new FakeLlmClient(), new ToolRegistry(),
                new SystemPromptBuilder(root.resolve("project.md").toString()),
                new ConfirmGate(Config.load(root), new FakeConfirmUi(ConfirmUi.Decision.REJECT)), new AgentUi(){}, cm,
                new Workspace(root.toString()), Session.create(root.toString(), "parent-model"));
        final String[] selected = {null};
        try {
            loop.setAgentRuntimeFactory((model, id) -> {
                selected[0] = model;
                FakeLlmClient child = new FakeLlmClient();
                child.addTurn("只读审查完成");
                return new AgentRuntime(child, model, 32768, 0.8,
                        new ToolRegistry(), new Workspace(root.toString()), true);
            });
            com.google.gson.JsonObject args = new com.google.gson.JsonObject();
            args.addProperty("description", "独立只读代码审查");
            args.addProperty("mode", "explore");
            args.addProperty("model", "Dedicated reviewer");
            java.lang.reflect.Method launch = AgentLoop.class.getDeclaredMethod("launchChild", com.google.gson.JsonObject.class);
            launch.setAccessible(true);
            String denied = (String) launch.invoke(loop, args);
            assertTrue(denied, denied.contains("模型已锁定"));
            assertNull("model-authored Task arguments must not select a model", selected[0]);
            java.lang.reflect.Method trusted = AgentLoop.class.getDeclaredMethod(
                    "launchChild", com.google.gson.JsonObject.class, boolean.class);
            trusted.setAccessible(true);
            String result = (String) trusted.invoke(loop, args, true);
            assertEquals("Dedicated reviewer", selected[0]);
            assertTrue(result, result.contains("只读审查完成"));
        } finally { loop.interrupt(); loop.shutdown(); }
    }
}
