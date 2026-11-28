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

    private SessionHandle open(String folder, String title) throws Exception {
        Path jar = tmp.newFolder(folder).toPath();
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

    @Test public void theServerSideModelNameMatchesOnlyWhenItIsUnambiguous() throws Exception {
        try {
            SessionHandle h = open("model-by-name", "按名匹配");
            String first = h.session.modelDisplayName;
            ModelConfig base = models.get(first);
            ModelConfig twinA = base.copy(), twinB = base.copy(), solo = base.copy(), named = base.copy();
            twinA.displayName = "网关甲"; twinA.modelName = "shared-model";
            twinB.displayName = "网关乙"; twinB.modelName = "shared-model";
            solo.displayName = "Solo 模型"; solo.modelName = "solo-model";
            named.displayName = "solo-model"; named.modelName = "another-server-name";
            assertTrue(models.add(twinA)); assertTrue(models.add(twinB));
            assertTrue(models.add(solo)); assertTrue(models.add(named));

            assertTrue(m.modelSwitchFeedback(h, "shared-model").startsWith("有 2 个模型的服务端名称都是「shared-model」"));
            assertEquals("重名不猜，会话不动", first, h.session.modelDisplayName);
            assertTrue(m.modelSwitchFeedback(h, "不存在的模型").startsWith("没有叫「不存在的模型」的模型。可用："));
            assertEquals("已切换为：Solo 模型（只影响本会话，全局默认不变）", m.modelSwitchFeedback(h, "SOLO-model"));
            assertEquals("Solo 模型", h.session.modelDisplayName);
            assertEquals("当前已经是：Solo 模型", m.modelSwitchFeedback(h, "Solo 模型"));
            assertEquals("显示名优先于服务端名称", "已切换为：solo-model（只影响本会话，全局默认不变）",
                    m.modelSwitchFeedback(h, "solo-model"));
            assertEquals("solo-model", h.session.modelDisplayName);
            assertEquals("没有活动会话", "没有活动会话，模型未切换", m.modelSwitchFeedback(null, "Solo 模型"));
        } finally { m.shutdown(); }
    }

    @Test public void switchingIsRefusedWhileTheTaskIsRunning() throws Exception {
        try {
            SessionHandle h = open("model-running", "运行中切换");
            String first = h.session.modelDisplayName, other = otherThan(first);
            h.running = true;
            assertTrue(m.modelSwitchFeedback(h, other).startsWith("没有切换"));
            assertEquals(first, h.session.modelDisplayName);
            h.running = false;
            assertTrue(m.modelSwitchFeedback(h, other).startsWith("已切换为：" + other));
            assertEquals(other, h.session.modelDisplayName);
        } finally { m.shutdown(); }
    }

    @Test public void permissionAndPlanCommandsChangeWhatTheStatusShows() throws Exception {
        try {
            SessionHandle h = open("permission", "权限命令");
            assertEquals("default", m.conversationPermission());
            m.dispatchCommand(h, "/auto");
            assertEquals("auto", m.conversationPermission());
            assertEquals("自动审批", DockModes.statusText(h.running, h.loop.armedExecutionMode(), m.conversationPermission()));
            m.dispatchCommand(h, "/full");
            assertEquals("full", m.conversationPermission());
            m.dispatchCommand(h, "/plan");
            assertEquals(ExecutionMode.PLAN, h.loop.armedExecutionMode());
            assertEquals("规划中 · 完全授权", DockModes.statusText(h.running, h.loop.armedExecutionMode(), m.conversationPermission()));
            m.dispatchCommand(h, "/default");
            assertEquals("default", m.conversationPermission());
            assertEquals("规划中", DockModes.statusText(h.running, h.loop.armedExecutionMode(), m.conversationPermission()));
            m.dispatchCommand(h, "/normal");
            assertEquals("取消规划、恢复逐次确认：不再显示", null,
                    DockModes.statusText(h.running, h.loop.armedExecutionMode(), m.conversationPermission()));
        } finally { m.shutdown(); }
    }
}
