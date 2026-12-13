package com.minion.core.hooks;

import com.google.gson.JsonObject;
import com.minion.core.agent.AgentLoop;
import com.minion.core.agent.Session;
import com.minion.core.agent.SystemPromptBuilder;
import com.minion.core.config.Config;
import com.minion.core.context.ContextManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.*;

/**
 * Hook 应急总闸 {@code hooks.disableAll}（2026-12-13 审查整改接线）。
 *
 * <p>以前这个键的取值器没有任何调用点：写进 config.properties、settings.json、--config 都不会关掉 hook，
 * 而文档里一直把它当应急总闸。现在拉闸后一个 hook 都不执行（项目 hook、插件 hook 一律，也不问「有没有匹配的」），
 * 批准记录原样保留，松闸即恢复；AgentLoop 构造时把读取点绑到自己那扇确认门的配置上，所以每次用到 hook 时现读，
 * 改了配置立刻生效，企业策略的锁定也一样算。</p>
 */
public class HookMasterSwitchTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String BLOCK = "echo {\"decision\":\"block\",\"reason\":\"hook-was-here\"}";

    private static String config(String event, String command) {
        return "{\"hooks\":{\"" + event + "\":[{\"matcher\":\"\",\"hooks\":[{\"type\":\"command\",\"command\":\""
                + command.replace("\\", "\\\\").replace("\"", "\\\"") + "\"}]}]}}";
    }

    private static String sha256(String s) throws Exception {
        byte[] d = java.security.MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        for (byte b : d) sb.append(String.format("%02x", b & 255));
        return sb.toString();
    }

    private static void approve(HookSystem system) throws Exception {
        system.approve(sha256(system.configurationPreview()));
    }

    /** 一个已批准的 PreToolUse hook：会阻断 */
    private HookSystem approvedBlockingHook() throws Exception {
        Path root = tmp.newFolder().toPath();
        Files.createDirectories(root.resolve(".minion"));
        Files.write(root.resolve(".minion").resolve("cc-hooks.json"),
                config(HookSystem.PRE_TOOL_USE, BLOCK).getBytes(StandardCharsets.UTF_8));
        HookSystem system = new HookSystem(root);
        approve(system);
        return system;
    }

    @Test public void theSwitchStopsEveryHookAndKeepsTheApprovals() throws Exception {
        HookSystem system = approvedBlockingHook();
        assertTrue("对照：没拉闸时这条已批准的 hook 会阻断", system.run(HookSystem.PRE_TOOL_USE, "Bash", new JsonObject()).blocked);

        AtomicBoolean off = new AtomicBoolean(false);
        system.bindMasterSwitch(off::get);
        off.set(true);
        assertFalse(system.enabled());
        assertFalse("先查后跑的便宜路径也要说没有", system.matches(HookSystem.PRE_TOOL_USE, "Bash"));
        assertTrue(system.disabledBySwitch());
        HookSystem.Outcome stopped = system.run(HookSystem.PRE_TOOL_USE, "Bash", new JsonObject());
        assertEquals("一个 hook 进程都不该起", 0, stopped.executed);
        assertFalse(stopped.blocked);
        assertFalse(stopped.ask);

        off.set(false);
        assertFalse(system.disabledBySwitch());
        assertTrue("批准记录原样保留，松闸即恢复", system.enabled());
        assertTrue(system.matches(HookSystem.PRE_TOOL_USE, "Bash"));
        assertTrue(system.run(HookSystem.PRE_TOOL_USE, "Bash", new JsonObject()).blocked);
    }

    /** 没绑定读取点（单独构造的 HookSystem、传 null）：行为与接线以前逐个相同 */
    @Test public void withoutTheSwitchBoundNothingChanges() throws Exception {
        HookSystem unbound = approvedBlockingHook();
        assertFalse(unbound.disabledBySwitch());
        assertTrue(unbound.enabled() && unbound.matches(HookSystem.PRE_TOOL_USE, "Bash"));
        assertTrue(unbound.run(HookSystem.PRE_TOOL_USE, "Bash", new JsonObject()).blocked);
        HookSystem nulled = approvedBlockingHook();
        nulled.bindMasterSwitch(null);
        assertFalse(nulled.disabledBySwitch());
        assertTrue(nulled.run(HookSystem.PRE_TOOL_USE, "Bash", new JsonObject()).blocked);
    }

    /** 接线：AgentLoop 构造时把总闸绑到确认门的配置上——改配置立刻生效，不用重建会话 */
    @Test public void theAgentLoopReadsTheSwitchFromItsGateConfigLive() throws Exception {
        Path root = tmp.newFolder().toPath();
        Path hooks = root.resolve(".minion").resolve("cc-hooks.json");
        Files.createDirectories(hooks.getParent());
        Files.write(hooks, config(HookSystem.USER_PROMPT_SUBMIT, BLOCK).getBytes(StandardCharsets.UTF_8));
        Config config = Config.load(root);
        config.set("hooks.disableAll", "true");
        FakeLlmClient llm = new FakeLlmClient();
        AgentLoop loop = new AgentLoop(llm, new ToolRegistry(), new SystemPromptBuilder(null),
                new ConfirmGate(config, new com.minion.core.tools.confirm.FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                new com.minion.core.agent.AgentUi() {
                    public void onContent(String s) { }
                    public void onWarning(String s) { }
                    public void onError(String s) { }
                }, new ContextManager(900000, .9, 50, llm, 0), new Workspace(root.toString()),
                Session.create(root.toString(), "deepseek-v4-flash-0731"));
        try {
            approve(loop.ccHookSystem());
            assertFalse("拉闸：批准了 hook 也不可跑", loop.ccHookSystem().enabled());
            assertEquals(0, loop.ccHookSystem().run(HookSystem.USER_PROMPT_SUBMIT, "", new JsonObject()).executed);

            config.set("hooks.disableAll", "false");          // 松闸：同一个会话里立刻恢复
            assertTrue(loop.ccHookSystem().enabled());
            assertTrue(loop.ccHookSystem().run(HookSystem.USER_PROMPT_SUBMIT, "", new JsonObject()).blocked);

            config.set("hooks.disableAll", "true");           // 再拉闸
            assertFalse(loop.ccHookSystem().enabled());
            assertEquals(0, loop.ccHookSystem().run(HookSystem.USER_PROMPT_SUBMIT, "", new JsonObject()).executed);
        } finally {
            loop.shutdown();
        }
    }
}
