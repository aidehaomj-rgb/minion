package com.minion.gui.session;

import com.minion.core.agent.ExecutionMode;
import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.skills.Skill;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.ConfirmUi.Decision;
import com.minion.gui.input.DockModes;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.ArrayList;

import static org.junit.Assert.*;

/** 输入舱按钮改为命令驱动（2026-11-28）：/model 与 /auto、/full、/default 经会话管理器真正生效（真接线，无界面）。 */
public class SessionManagerCommandControlsTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final ConfirmUi FAKE_UI = new ConfirmUi() {
        @Override public Decision ask(String message) { return Decision.REJECT; }
    };

    private static final class Manager extends SessionManager {
        Manager(Config config, Path jar, WorkspaceManager ws, ModelManager models) {
            super(FAKE_UI, config, jar, ws, models, new ArrayList<Skill>(), null, null);
        }
        @Override public LlmClient newLlm(ModelConfig mc) { return new FakeLlmClient(); }
    }

    private ModelManager models;
    private Manager m;
    private Path currentJar;

    private SessionHandle open(String folder, String title) throws Exception {
        Path jar = tmp.newFolder(folder).toPath();
        currentJar = jar;
        models = ModelManager.load(jar);
        m = new Manager(Config.load(jar), jar, WorkspaceManager.load(jar), models);
        SessionHandle h = m.createSession(title);
        m.activateSession(h);
        return h;
    }

    private String otherThan(String displayName) {
        for (ModelConfig mc : models.list())
            if (!mc.displayName.equals(displayName)) return mc.displayName;
        throw new IllegalStateException("需要至少两个模型");
    }

    @Test public void modelCommandSwitchesOnlyTheCurrentSession() throws Exception {
        try {
            SessionHandle h = open("model-switch", "命令驱动");
            String first = h.session.modelDisplayName, other = otherThan(first);
            m.dispatchCommand(h, "/model " + other);
            assertEquals(other, h.session.modelDisplayName);
            assertEquals("当前会话的模型对象随之更换", other, m.modelForSession(h).displayName);
            assertEquals("全局默认不变", first, models.defaultName());
            assertEquals("新会话仍用全局默认", first, m.createSession("另一个会话").session.modelDisplayName);
        } finally { m.shutdown(); }
    }

    @Test public void displayNameWinsThenTheServerSideNameButOnlyWhenItIsUnambiguous() throws Exception {
        try {
            SessionHandle h = open("model-by-name", "按名匹配");
            String first = h.session.modelDisplayName;
            ModelConfig base = models.get(first);
            ModelConfig twinA = base.copy(), twinB = base.copy(), solo = base.copy(), named = base.copy();
            twinA.displayName = "网关甲"; twinA.modelName = "shared-model";
            twinB.displayName = "网关乙"; twinB.modelName = "shared-model";
            solo.displayName = "Solo 模型"; solo.modelName = "solo-server";
            named.displayName = "solo-model"; named.modelName = "another-server-name";
            assertTrue(models.add(twinA)); assertTrue(models.add(twinB));
            assertTrue(models.add(solo)); assertTrue(models.add(named));

            assertTrue("重名时只列出重名的那几个，不把全部模型都报出来",
                    m.modelSwitchFeedback(h, "shared-model").startsWith("有 2 个模型的服务端名称都是「shared-model」：网关甲、网关乙；请改用显示名"));
            assertEquals("重名不猜，会话不动", first, h.session.modelDisplayName);
            assertTrue(m.modelSwitchFeedback(h, "不存在的模型").startsWith("没有叫「不存在的模型」的模型。可用："));
            assertTrue("不写模型名时给出用法", m.modelSwitchFeedback(h, "  ").startsWith("用法：/model <模型名>。可用："));
            assertEquals("服务端名称唯一时可以按它切", "已切换为：Solo 模型（只影响本会话，全局默认不变）", m.modelSwitchFeedback(h, "SOLO-server"));
            assertEquals("Solo 模型", h.session.modelDisplayName);
            assertEquals("当前已经是：Solo 模型", m.modelSwitchFeedback(h, "Solo 模型"));
            assertEquals("显示名不分大小写，且优先于服务端名称", "已切换为：solo-model（只影响本会话，全局默认不变）",
                    m.modelSwitchFeedback(h, "SOLO-model"));
            assertEquals("solo-model", h.session.modelDisplayName);
            assertEquals("已切换为：Solo 模型（只影响本会话，全局默认不变）", m.modelSwitchFeedback(h, "solo 模型"));
            assertEquals("没有活动会话", "没有活动会话，模型未切换", m.modelSwitchFeedback(null, "Solo 模型"));
        } finally { m.shutdown(); }
    }

    @Test public void switchingIsRefusedWhileTheTaskIsRunning() throws Exception {
        try {
            SessionHandle h = open("model-running", "运行中切换");
            String first = h.session.modelDisplayName, other = otherThan(first);
            h.running = true;
            assertEquals("未切换：当前任务或子 Agent 仍在运行，请结束任务后再切换主模型", m.modelSwitchFeedback(h, other));
            assertEquals(first, h.session.modelDisplayName);
            h.running = false;
            assertTrue(m.modelSwitchFeedback(h, other).startsWith("已切换为：" + other));
            assertEquals(other, h.session.modelDisplayName);
        } finally { m.shutdown(); }
    }

    @Test public void permissionAndPlanCommandsChangeTheStateTheDropdownsAndStatusRead() throws Exception {
        try {
            SessionHandle h = open("permission", "权限命令");
            assertEquals("default", m.conversationPermission());
            m.dispatchCommand(h, "/auto");
            assertEquals("auto", m.conversationPermission());
            assertNull("权限级别由权限下拉显示，只读状态不重复", DockModes.statusText(h.running, h.loop.armedExecutionMode()));
            m.dispatchCommand(h, "/full");
            assertEquals("full", m.conversationPermission());
            m.dispatchCommand(h, "/plan");
            assertEquals(ExecutionMode.PLAN, h.loop.armedExecutionMode());
            assertEquals("规划中", DockModes.statusText(h.running, h.loop.armedExecutionMode()));
            m.dispatchCommand(h, "/default");
            assertEquals("default", m.conversationPermission());
            assertEquals("改权限不影响已武装的规划", "规划中", DockModes.statusText(h.running, h.loop.armedExecutionMode()));
            m.dispatchCommand(h, "/normal");
            assertNull("取消规划：不再显示", DockModes.statusText(h.running, h.loop.armedExecutionMode()));
        } finally { m.shutdown(); }
    }

    /** 2026-12-10 审计 P1 #27：反馈说「本项目之后新建的对话也默认用它」，但内存里的项目默认值以前没跟着改——
     *  同一次运行里新建的对话还是从旧值起步，重启之后才对 */
    @Test public void aNewConversationStartsFromTheNewProjectDefaultWithoutARestart() throws Exception {
        SessionHandle first = open("permission-same-run", "权限即时生效");
        try {
            assertEquals("default", m.conversationPermission());
            assertTrue(m.setConversationPermission("auto").contains("之后新建的对话也默认用它"));
            SessionHandle next = m.createSession("同一轮里新建");
            m.activateSession(next);
            assertEquals("不重启：之后新建的对话从新的项目默认值起步", "auto", next.session.conversationPermission);
            assertEquals("auto", m.conversationPermission());
            assertTrue(m.setConversationPermission("full").contains("之后新建的对话也默认用它"));
            assertEquals("在这个对话里选的只改这个对话", "auto", first.session.conversationPermission);
            SessionHandle last = m.createSession("再新建一个");
            assertEquals("full", last.session.conversationPermission);
        } finally { m.shutdown(); }
    }

    @Test public void conversationPermissionIsRestoredAfterManagerRestart() throws Exception {
        SessionHandle first = open("permission-restart", "权限持久化");
        assertEquals("default", m.conversationPermission());
        assertTrue(m.setConversationPermission("auto").contains("重启后保留"));
        assertEquals("auto", m.conversationPermission());
        m.shutdown();

        m = new Manager(Config.load(currentJar), currentJar,
                WorkspaceManager.load(currentJar), ModelManager.load(currentJar));
        SessionHandle restored = m.createSession("重启后");
        m.activateSession(restored);
        assertEquals("新建的对话从项目级选择起步（workspace.json）", "auto", m.conversationPermission());
        assertTrue(m.setConversationPermission("default").contains("已记住"));
        m.shutdown();

        m = new Manager(Config.load(currentJar), currentJar,
                WorkspaceManager.load(currentJar), ModelManager.load(currentJar));
        SessionHandle reset = m.createSession("恢复默认后");
        m.activateSession(reset);
        assertEquals("default", m.conversationPermission());
        m.shutdown();
    }

    /** 高危探针：不带参数，只看这扇门的会话级别放不放行 */
    private static final com.minion.core.tools.Tool RISKY = new com.minion.core.tools.Tool() {
        @Override public String name() { return "Write"; }
        @Override public String description() { return "高危探针"; }
        @Override public com.google.gson.JsonObject schema() { return new com.google.gson.JsonObject(); }
        @Override public com.minion.core.tools.ToolResult execute(com.google.gson.JsonObject args) {
            return com.minion.core.tools.ToolResult.success("ran");
        }
        @Override public boolean isHighRisk(com.google.gson.JsonObject args) { return true; }
    };

    @Test public void aPermissionChoiceOnlyReachesTheConversationWhereItWasMade() throws Exception {
        try {
            SessionHandle a = open("permission-isolation", "权限隔离");
            SessionHandle b = m.createSession("同项目的另一个对话");
            m.activateSession(b);
            assertNotNull(b.loop);
            assertNotSame("每个对话有自己的一扇确认门", a.loop.confirmGate(), b.loop.confirmGate());

            m.activateSession(a);
            m.dispatchCommand(a, "/full");
            assertEquals("full", m.conversationPermission());
            assertTrue("A：完全授权，高危直接放行", a.loop.confirmGate().check(RISKY, new com.google.gson.JsonObject()));
            assertFalse("B：照常弹确认（替身界面拒绝，所以不放行）",
                    b.loop.confirmGate().check(RISKY, new com.google.gson.JsonObject()));
            assertFalse(b.loop.confirmGate().sessionAutoApprove());

            m.activateSession(b);
            assertEquals("B 还是默认", "default", m.conversationPermission());
            m.dispatchCommand(b, "/auto");
            m.activateSession(a);
            assertEquals("B 的选择不改 A", "full", m.conversationPermission());
            assertEquals("auto", b.session.conversationPermission);

            m.activateSession(b);
            m.dispatchCommand(b, "/default");
            assertTrue("B 改回默认也不影响 A", a.loop.confirmGate().check(RISKY, new com.google.gson.JsonObject()));
            assertFalse(b.loop.confirmGate().check(RISKY, new com.google.gson.JsonObject()));
        } finally { m.shutdown(); }
    }

    @Test public void eachConversationRemembersItsOwnLevelAcrossRestart() throws Exception {
        SessionHandle a = open("permission-own", "记住自己的级别");
        SessionHandle b = m.createSession("另一个对话");
        m.activateSession(a);
        m.dispatchCommand(a, "/auto");
        m.activateSession(b);
        m.dispatchCommand(b, "/default");     // 项目默认值随之改回 default
        String idA = a.id;
        m.shutdown();

        m = new Manager(Config.load(currentJar), currentJar,
                WorkspaceManager.load(currentJar), ModelManager.load(currentJar));
        SessionHandle restoredA = null, restoredB = null;
        for (SessionHandle h : m.sessions()) if (h.id.equals(idA)) restoredA = h; else restoredB = h;
        assertNotNull(restoredA);
        m.activateSession(restoredA);
        assertEquals("A 回到它自己的自动审批", "auto", m.conversationPermission());
        assertTrue(restoredA.loop.confirmGate().sessionAutoApprove());
        m.activateSession(restoredB);
        assertEquals("B 还是它自己的默认", "default", m.conversationPermission());
        assertFalse(restoredB.loop.confirmGate().sessionAutoApprove());
        m.shutdown();
    }

    private static String toolResults(SessionHandle h) {
        StringBuilder out = new StringBuilder();
        for (com.minion.core.llm.Message message : h.session.messages)
            if (message.role == com.minion.core.llm.Message.Role.TOOL) out.append(message.content).append('\n');
        return out.toString();
    }

    private static int probeCounter;

    /** 在对话 h 里走一回合：模型只调一次 tool，然后收尾 */
    private void probeTurn(SessionHandle h, String tool, String arguments) throws Exception {
        com.minion.core.llm.ToolCall call = new com.minion.core.llm.ToolCall();
        call.id = "probe-" + (++probeCounter);
        call.name = tool;
        call.arguments = arguments;
        FakeLlmClient llm = (FakeLlmClient) h.llm;
        llm.addTurnWithTools(java.util.Collections.singletonList(call), null);
        llm.stopKind = "task";
        llm.addTurn("探针跑完了。" + com.minion.core.agent.AgentLoop.TASK_COMPLETE_MARKER);
        m.activateSession(h);
        m.send(h, "帮我优化一下登录流程");
        h.pool.submit(() -> {}).get(30, java.util.concurrent.TimeUnit.SECONDS);
    }

    /** 走真实回合：同项目两个对话，只有 A 切了 /full。模型在两边发同样的高危（但无害）命令、做同样的越界读，
     *  看工具实际按谁的意思办。高危命令的裁决走循环手里那扇门，越界读走登记表里工具自己带着的那扇——两扇都必须是这个对话的 */
    @Test public void theToolsOfEachConversationFollowItsOwnLevelEndToEnd() throws Exception {
        try {
            SessionHandle a = open("permission-e2e", "权限端到端");
            SessionHandle b = m.createSession("同项目的另一个对话");
            Path outside = tmp.newFolder("outside-w14").toPath().resolve("note.txt");
            java.nio.file.Files.write(outside, "OUTSIDE-OK-7781".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            m.activateSession(a);
            m.dispatchCommand(a, "/full");
            // 带重定向，分析器不把它当只读命令；真正执行只会打印 DONE（拒绝的回执里引用的是命令原文，写的是小写的 done）
            for (SessionHandle h : new SessionHandle[] {a, b}) {
                probeTurn(h, "Bash", "{\"command\":\"echo done > /dev/null; echo done|tr a-z A-Z\"}");
                probeTurn(h, "Read", "{\"path\":\"" + outside.toString().replace('\\', '/') + "\"}");
            }

            assertTrue("A 是完全授权：高危命令真的执行了: " + toolResults(a), toolResults(a).contains("DONE"));
            assertTrue("A 是完全授权：越界读放行: " + toolResults(a), toolResults(a).contains("OUTSIDE-OK-7781"));
            assertFalse("B 是默认：高危命令被确认门拦下，没有执行: " + toolResults(b), toolResults(b).contains("DONE"));
            assertTrue("B 收到的是拒绝: " + toolResults(b), toolResults(b).contains("用户拒绝了该操作"));
            assertFalse("B 是默认：越界读被拦下: " + toolResults(b), toolResults(b).contains("OUTSIDE-OK-7781"));
            m.activateSession(a);
            assertEquals("A 还是完全授权", "full", m.conversationPermission());
            m.activateSession(b);
            assertEquals("B 还是默认", "default", m.conversationPermission());
        } finally { m.shutdown(); }
    }
}
