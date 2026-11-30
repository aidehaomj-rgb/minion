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
        assertEquals("项目级选择随 workspace.json 恢复", "auto", m.conversationPermission());
        assertTrue(m.setConversationPermission("default").contains("已记住"));
        m.shutdown();

        m = new Manager(Config.load(currentJar), currentJar,
                WorkspaceManager.load(currentJar), ModelManager.load(currentJar));
        SessionHandle reset = m.createSession("恢复默认后");
        m.activateSession(reset);
        assertEquals("default", m.conversationPermission());
        m.shutdown();
    }
}
