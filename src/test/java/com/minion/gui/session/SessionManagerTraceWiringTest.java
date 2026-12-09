package com.minion.gui.session;

import com.minion.core.agent.AgentLoop;
import com.minion.core.agent.AgentUi;
import com.minion.core.agent.AgentUiTee;
import com.minion.core.agent.ModelRequestObservation;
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
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.confirm.ConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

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

    /** 2026-12-10 审计 P1 #37：删会话先停用时间轴记录器——循环停下以后还有晚到的回调，以前会把刚删掉的文件写回来 */
    @Test public void aLateCallbackAfterTheConversationIsDeletedCannotBringItsTraceBack() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        WorkspaceManager ws = WorkspaceManager.load(jar);
        Path project = tmp.newFolder("project").toPath();
        assertTrue(ws.update("default", project.toString(), null, null));      // 项目放临时目录，不落在仓库里
        Manager m = new Manager(Config.load(jar), jar, ws, ModelManager.load(jar));
        try {
            SessionHandle h = m.createSession("时间轴");
            AgentUi late = h.loop.ui();          // 循环手里那份回调：会话删了以后它还会被调用一会儿
            Path file = SessionTrace.file(project, h.id);
            late.onUserMessage("任务还在跑");      // 任务开着（没有统计行）
            assertTrue(Files.isRegularFile(file));

            m.deleteSession(h);
            assertFalse(Files.exists(file));

            // 删除以后才到的：被中断的请求报失败、工具线程晚到的返回、收尾的统计行
            late.onModelRequest(new ModelRequestObservation("error", false, "interrupted", 0, 0, 0, false, 5, -1, 0));
            late.onToolResult("z", "Read", ToolResult.success("x"));
            late.onWarning("连接已关闭");
            late.onStatsLine("⏱ 0.1s");
            assertFalse("删掉的会话不能被晚到的回调写回来一份没人认领的时间轴", Files.exists(file));
        } finally { m.shutdown(); }
    }

    /** 2026-12-10 审计 P1 #37：删空间把这个空间里会话的时间轴一起删（文件在项目的 .minion/traces 里，remove 删不到） */
    @Test public void removingAWorkspaceTakesTheTracesOfItsConversationsWithIt() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        WorkspaceManager ws = WorkspaceManager.load(jar);
        Path a = tmp.newFolder("a").toPath(), b = tmp.newFolder("b").toPath();
        assertTrue(ws.update("default", b.toString(), null, null));            // 项目放临时目录，不落在仓库里
        ws.add("projA", a.toString(), "", null);
        Manager m = new Manager(Config.load(jar), jar, ws, ModelManager.load(jar));
        try {
            m.switchWorkspace("projA");   // 先切换再挂通知：只捕获删除触发的
            final CountDownLatch gone = new CountDownLatch(1);
            m.addListener(new SessionManager.Listener() {
                @Override public void onSessionTitleChanged(SessionHandle h) { }
                @Override public void onSessionRunningChanged(SessionHandle h, boolean running) { }
                @Override public void onSessionActivated(SessionHandle h) { }
                @Override public void onWorkspaceChanged() { gone.countDown(); }
                @Override public void onError(String message) { fail("不应有错误: " + message); }
            });
            SessionHandle h = m.createSession("空间 A 的会话");
            AgentUi late = h.loop.ui();
            late.onUserMessage("留一份时间轴");
            Path file = SessionTrace.file(a, h.id);
            assertTrue(Files.isRegularFile(file));
            h.running = true;              // 有会话在跑：终止 + 删除走后台那条路

            assertTrue(m.deleteWorkspace("projA"));
            assertTrue("等后台删完", gone.await(10, TimeUnit.SECONDS));
            assertNull("空间没了", ws.get("projA"));
            assertFalse("空间删了：里面会话的时间轴跟着删", Files.exists(file));

            // 会话的线程池停了以后还在跑的线程（工具线程、子 Agent）这时候才回调：不能把文件写回来
            late.onModelRequest(new ModelRequestObservation("error", false, "interrupted", 0, 0, 0, false, 5, -1, 0));
            late.onStatsLine("⏱ 0.1s");
            assertFalse("晚到的回调不能把时间轴写回来", Files.exists(file));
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
