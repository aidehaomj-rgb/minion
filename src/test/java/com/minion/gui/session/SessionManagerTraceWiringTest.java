package com.minion.gui.session;

import com.minion.core.agent.AgentLoop;
import com.minion.core.agent.AgentUiTee;
import com.minion.core.agent.SessionTrace;
import com.minion.core.agent.TraceRecorder;
import com.minion.core.agent.TraceTimeline;
import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.skills.Skill;
import com.minion.core.tools.confirm.ConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;

import static org.junit.Assert.*;

/** W18：界面会话的任务时间轴——挂在界面回调旁边（界面收到的回调不变），关掉开关就只剩界面回调；删会话连时间轴一起删 */
public class SessionManagerTraceWiringTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final ConfirmUi NOBODY = new ConfirmUi() {
        @Override public Decision ask(String message) { return Decision.REJECT; }
    };

    private static final class Manager extends SessionManager {
        Manager(Config config, Path jar, WorkspaceManager ws, ModelManager models) {
            super(NOBODY, config, jar, ws, models, new ArrayList<Skill>(), null, null);
        }
        @Override public LlmClient newLlm(ModelConfig mc) { return new FakeLlmClient(); }
    }

    private static String text(Path file) throws Exception {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    @Test public void aConversationTaskLeavesATraceAndDeletingTheConversationRemovesIt() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        WorkspaceManager ws = WorkspaceManager.load(jar);
        Path project = tmp.newFolder("project").toPath();
        ws.add("projA", project.toString(), "", null);
        Manager m = new Manager(Config.load(jar), jar, ws, ModelManager.load(jar));
        try {
            m.switchWorkspace("projA");
            SessionHandle h = m.createSession("时间轴");
            assertTrue("时间轴挂在界面回调旁边", h.loop.ui() instanceof AgentUiTee);
            assertSame("界面回调原样留着", h.controller, ((AgentUiTee) h.loop.ui()).first());
            TraceRecorder recorder = (TraceRecorder) ((AgentUiTee) h.loop.ui()).second();
            ((FakeLlmClient) h.llm).addTurn("完成。" + AgentLoop.TASK_COMPLETE_MARKER);
            h.loop.runUserTurn("帮我回一句话");

            Path file = SessionTrace.file(project, h.id);
            assertTrue("没有时间轴", Files.isRegularFile(file));
            TraceTimeline.Run task = TraceTimeline.load(project, h.id).last();
            assertTrue("任务有始有终; disabled=" + recorder.disabled() + " trace=" + text(file), task.ended);
            assertTrue("用户原话进了时间轴", task.prompt.contains("帮我回一句话"));
            assertEquals(1, task.rounds.size());
            assertFalse("时间轴里要有 StopGate 的判定; trace=" + text(file), task.stops.isEmpty());
            assertEquals("completed", task.stops.get(task.stops.size() - 1).status);
            m.deleteSession(h);
            assertFalse("删会话连时间轴一起删", Files.exists(file));
        } finally { m.shutdown(); }
    }

    @Test public void turningTheSwitchOffLeavesThePlainControllerAndNoTraceDirectory() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config first = Config.load(jar);
        Files.write(first.externalFile(), "trace.enabled=false\n".getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);
        WorkspaceManager ws = WorkspaceManager.load(jar);
        Path project = tmp.newFolder("project").toPath();
        ws.add("projA", project.toString(), "", null);
        Manager m = new Manager(Config.load(jar), jar, ws, ModelManager.load(jar));
        try {
            m.switchWorkspace("projA");
            SessionHandle h = m.createSession("不记录");
            assertSame("trace.enabled=false：循环直接对着界面", h.controller, h.loop.ui());
            ((FakeLlmClient) h.llm).addTurn("完成。" + AgentLoop.TASK_COMPLETE_MARKER);
            h.loop.runUserTurn("回一句话");
            assertFalse("任务照常跑完，但不建时间轴", Files.exists(project.resolve(SessionTrace.DIR)));
        } finally { m.shutdown(); }
    }
}
