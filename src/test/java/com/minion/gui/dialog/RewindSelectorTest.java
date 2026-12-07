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
import java.util.Arrays;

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

    /**
     * 2026-12-07 W4：回退点行的解析只有一份。eventId 是随机 UUID，只有约 1/16 以 e 开头——
     * 以前回退后刷新另写了一套“e 开头才算”的过滤，回退一次后约 94% 的回退点从界面消失。
     */
    @Test public void loadingAndRefreshingParseTheSameEntriesWhateverTheEventIdStartsWith() {
        String first = "1a2b3c4d-5e6f-4a70-8a90-000000000001", second = "9f8e7d6c-5b4a-4398-8765-432100000002",
                third = "e0d1c2b3-a4f5-4667-8889-9aabbccddeef";
        String raw = "可回退的用户消息（/rewind <eventId> <code|conversation|both|summarize>）:\r\n"
                + "  " + third + "  第三条  含  空格的预览\r\n"
                + "  " + second + "  第二条\r\n"
                + "  " + first + "  第一条\r\n"
                + "\r\nmode：code=仅代码回到该消息执行前；conversation=仅对话保留到该消息；both=两者同时回退；\r\n"
                + "summarize=截断对话（当前不生成模型摘要）\r\n"
                + "代码范围限带检查点的文件工具/子Agent合并；Shell和外部写入不保证可恢复。";
        java.util.List<String> loaded = RewindSelector.parseRewindEntries(raw);
        assertEquals(Arrays.asList(
                third + "  第三条  含  空格的预览", second + "  第二条", first + "  第一条"), loaded);
        assertEquals(second, RewindSelector.eventIdOf(loaded.get(1)));
        assertTrue(RewindSelector.parseRewindEntries("可回退的用户消息（…）:\n  （无带 eventId 的用户消息）\n").isEmpty());
        assertTrue(RewindSelector.parseRewindEntries(null).isEmpty());
    }
}
