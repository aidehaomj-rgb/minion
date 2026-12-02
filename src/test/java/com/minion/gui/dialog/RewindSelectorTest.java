package com.minion.gui.dialog;

import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.skills.Skill;
import com.minion.gui.session.SessionHandle;
import com.minion.gui.session.SessionManager;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.ArrayList;

import static org.junit.Assert.*;

/** 回退选择器点“回退”前的复核：选择器开着期间，会话不能已经被删、切走或开始运行 */
public class RewindSelectorTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private final class Manager extends SessionManager {
        Manager(Config config, Path jar, WorkspaceManager ws, ModelManager models) {
            super(new com.minion.core.tools.confirm.ConfirmUi() {
                @Override public Decision ask(String message) { return Decision.REJECT; }
            }, config, jar, ws, models, new ArrayList<Skill>(), null, null);
        }
        @Override public LlmClient newLlm(ModelConfig mc) { return new FakeLlmClient(); }
    }

    @Test public void executeIsRefusedOnceTheSessionIsSwitchedDeletedOrRunning() throws Exception {
        Path jar = tmp.newFolder("rewind").toPath();
        Manager manager = new Manager(Config.load(jar), jar, WorkspaceManager.load(jar), ModelManager.load(jar));
        SessionHandle handle = manager.createSession("回退测试");
        manager.activateSession(handle);
        assertNull("当前会话、空闲：可以回退", RewindSelector.refusal(manager, handle));

        // 选择器开着的时候开始运行
        handle.running = true;
        assertNotNull(RewindSelector.refusal(manager, handle));
        handle.running = false;
        assertNull(RewindSelector.refusal(manager, handle));

        // 选择器开着的时候切到了别的会话
        SessionHandle other = manager.createSession("另一个会话");
        manager.activateSession(other);
        assertNotNull("会话已切走仍允许回退", RewindSelector.refusal(manager, handle));
        assertNull(RewindSelector.refusal(manager, other));

        // 选择器开着的时候会话被删 / 尚未加载
        manager.activateSession(handle);
        handle.deleted = true;
        assertNotNull(RewindSelector.refusal(manager, handle));
        handle.deleted = false;
        handle.session = null;
        assertNotNull(RewindSelector.refusal(manager, handle));
    }
}
