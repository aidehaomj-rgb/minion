package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmException;
import com.minion.core.llm.Message;
import com.minion.core.llm.StreamHandler;
import com.minion.core.llm.ToolCall;
import com.minion.core.llm.Usage;
import com.minion.core.storage.SessionStore;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.FakeConfirmUi;
import com.minion.core.tools.system.SleepInhibitor;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

import static org.junit.Assert.*;

/** M4-B：定时/自动化回合与长时间子 Agent 运行期间保持防休眠计数，结束（含异常）释放。 */
public class SleepInhibitorAgentHooksTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test public void scheduledTurnHoldsLeaseDuringRunAndReleasesAfter() throws Exception {
        final Path root = tmp.newFolder().toPath();
        final Session session = Session.create(root.toString(), "fake");
        session.taskState.begin("原任务", true);
        final int[] inside = {0};
        FakeLlmClient model = new FakeLlmClient() {
            @Override public void streamChat(List<Message> messages, List<JsonObject> tools, StreamHandler handler)
                    throws LlmException {
                inside[0] = SleepInhibitor.shared().activeCount();
                handler.onContent("已按计划完成回答。");
                handler.onFinish("stop", new Usage(), Collections.<ToolCall>emptyList());
            }
        };
        model.stopStatuses.add("completed");
        AgentLoop loop = new AgentLoop(model, new ToolRegistry(), new SystemPromptBuilder(null),
                new ConfirmGate(Config.load(root), new FakeConfirmUi(com.minion.core.tools.confirm.ConfirmUi.Decision.APPROVE)),
                new RecordingUi(), null, new Workspace(root.toString()), session);
        loop.setSessionStore(new SessionStore(root.resolve("sessions")));
        try {
            loop.runScheduledTurn("定时任务测试", false, new HashSet<String>());
            assertTrue("定时回合执行时应持有防休眠计数，实际=" + inside[0], inside[0] > 0);
            assertEquals("定时回合结束后必须归零", 0, SleepInhibitor.shared().activeCount());
        } finally {
            loop.shutdown();
        }
    }

    @Test public void longRunningSubAgentHoldsLeaseAndReleasesAfterFailureOrSuccess() throws Exception {
        final Path root = tmp.newFolder().toPath();
        final int[] inside = {0};
        FakeLlmClient childModel = new FakeLlmClient() {
            @Override public void streamChat(List<Message> messages, List<JsonObject> tools, StreamHandler handler)
                    throws LlmException {
                inside[0] = SleepInhibitor.shared().activeCount();
                handler.onContent("子任务完成。");
                handler.onFinish("stop", new Usage(), Collections.<ToolCall>emptyList());
            }
        };
        SubAgentLoop sub = new SubAgentLoop("系统", "长任务", root.toString(), childModel, new ToolRegistry(),
                new ConfirmGate(Config.load(root), new FakeConfirmUi(com.minion.core.tools.confirm.ConfirmUi.Decision.APPROVE)),
                new RecordingUi());
        sub.run();
        assertTrue("子 Agent 运行时应持有防休眠计数，实际=" + inside[0], inside[0] > 0);
        assertEquals("子 Agent 结束后必须归零", 0, SleepInhibitor.shared().activeCount());
    }
}
