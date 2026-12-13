package com.minion.gui.session;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.TaskBoardEvent;
import com.minion.core.agent.TodoList;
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

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/**
 * WP20 §9.4 / §9.6 第 6 条：界面会话的任务清单事件接线——SessionLoader 把会话控制器的清单事件接到 Manager 的监听上；
 * 用户引导一被接受就发 pending_guidance；删会话之后迟到的清单事件不再送到界面；会话副本各有各的清单，互不串。
 */
public class SessionManagerBoardWiringTest {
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

    private static final class BoardLog implements SessionManager.Listener {
        final List<Object[]> events = new ArrayList<Object[]>();
        @Override public void onSessionTitleChanged(SessionHandle h) { }
        @Override public void onSessionRunningChanged(SessionHandle h, boolean running) { }
        @Override public void onSessionActivated(SessionHandle h) { }
        @Override public void onWorkspaceChanged() { }
        @Override public void onError(String message) { fail("不应有错误: " + message); }
        @Override public void onTaskBoardChanged(SessionHandle h, TaskBoardEvent event) { events.add(new Object[]{h, event}); }
        List<String> kindsFor(SessionHandle h) {
            List<String> out = new ArrayList<String>();
            for (Object[] e : events) if (e[0] == h) out.add(((TaskBoardEvent) e[1]).kind + ":" + ((TaskBoardEvent) e[1]).reconciliationState);
            return out;
        }
    }

    /** 宿主（SDK）在回合之外写清单：先 TodoRead 取版本，再带 expectedListVersion 提交 */
    private static ToolResult commit(SessionHandle h, String content, String status) throws Exception {
        String readOutput = h.loop.registry().get("TodoRead").execute(new JsonObject()).output;
        JsonObject read = JsonParser.parseString(readOutput.substring(0, readOutput.indexOf('\n'))).getAsJsonObject();
        JsonObject args = new JsonObject();
        com.google.gson.JsonArray items = new com.google.gson.JsonArray();
        JsonObject item = new JsonObject();
        item.addProperty("content", content);
        item.addProperty("status", status);
        items.add(item);
        args.add("items", items);
        args.addProperty("expectedListVersion", read.getAsJsonObject("todo_snapshot").get("listVersion").getAsLong());
        return h.loop.registry().get("TodoWrite").execute(args);
    }

    private Manager manager() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        WorkspaceManager ws = WorkspaceManager.load(jar);
        Path project = tmp.newFolder("project").toPath();
        assertTrue(ws.update("default", project.toString(), null, null));      // 项目放临时目录，不落在仓库里
        return new Manager(Config.load(jar), jar, ws, ModelManager.load(jar));
    }

    @Test public void aCommittedTodoWriteReachesManagerListenersWithItsSessionHandle() throws Exception {
        Manager m = manager();
        try {
            BoardLog log = new BoardLog();
            m.addListener(log);
            SessionHandle h = m.createSession("清单接线");

            ToolResult result = commit(h, "甲", "completed");

            assertTrue(result.output, result.ok);
            assertEquals("界面监听收到一个事件：带着会话句柄", Collections.singletonList("todo_updated:current"), log.kindsFor(h));
            TaskBoardEvent event = (TaskBoardEvent) log.events.get(0)[1];
            assertSame(h, log.events.get(0)[0]);
            assertEquals(h.id, event.sessionId);
            assertEquals(1, event.listVersion);
            assertEquals("甲", event.snapshot.getAsJsonArray("items").get(0).getAsJsonObject().get("content").getAsString());

            // 相同清单再提交：成功但不算变更，界面监听不会收到第二个事件
            assertTrue(commit(h, "甲", "completed").ok);
            assertEquals(1, log.events.size());
        } finally { m.shutdown(); }
    }

    @Test public void acceptedGuidanceIsPublishedAsPendingRightAway() throws Exception {
        Manager m = manager();
        try {
            BoardLog log = new BoardLog();
            m.addListener(log);
            SessionHandle h = m.createSession("中途引导");
            assertTrue(commit(h, "甲", "pending").ok);

            h.loop.offerSteering("改为按单号处理", null);

            assertEquals("引导一被接受就通知界面（不等主循环排空）", Arrays.asList("todo_updated:current", "reconciliation:pending_guidance"), log.kindsFor(h));
        } finally { m.shutdown(); }
    }

    @Test public void deletingTheSessionStopsDeliveringItsTodoEvents() throws Exception {
        Manager m = manager();
        try {
            BoardLog log = new BoardLog();
            m.addListener(log);
            SessionHandle h = m.createSession("将被删除");
            assertTrue(commit(h, "甲", "pending").ok);
            assertEquals(1, log.events.size());

            m.deleteSession(h);

            assertEquals("会话关了：清单事件总线的监听全部摘掉", 0, h.loop.taskBoardEvents().listenerCount());
            h.loop.taskBoardEvents().publish(TaskBoardEvent.published(h.id, null, 0, 1, 99, TaskBoardEvent.TODO_UPDATED,
                    TodoList.CURRENT, null, "", Collections.<String>emptyList(), Collections.<TodoList.TodoItem>emptyList(), new JsonObject()));
            assertEquals("删除以后迟到的清单事件不再送到界面", 1, log.events.size());
        } finally { m.shutdown(); }
    }

    @Test public void aForkedConversationHasItsOwnTodoList() throws Exception {
        Manager m = manager();
        try {
            SessionHandle source = m.createSession("原会话");
            assertTrue(commit(source, "原会话的清单项", "completed").ok);

            m.sessionLoader.forkSession(source);
            SessionHandle fork = null;
            for (SessionHandle h : m.sessions()) if (h != source) fork = h;
            assertNotNull(fork);

            assertNotSame("副本有自己的清单实例", source.session.todos, fork.session.todos);
            assertEquals("副本从空清单开始，不继承原会话此刻的清单", 0, fork.session.todos.items.size());
            assertTrue(commit(fork, "副本自己的清单项", "pending").ok);
            assertEquals("原会话的清单不受副本影响", 1, source.session.todos.items.size());
            assertEquals("原会话的清单项", source.session.todos.items.get(0).content());
        } finally { m.shutdown(); }
    }
}
