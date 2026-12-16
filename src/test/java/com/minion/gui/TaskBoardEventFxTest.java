package com.minion.gui;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.TaskBoardEvent;
import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.skills.Skill;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.gui.session.SessionHandle;
import com.minion.gui.session.SessionManager;
import javafx.embed.swing.JFXPanel;
import javafx.scene.control.Label;
import javafx.scene.control.TextArea;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/**
 * WP20 §9.4.4 / §9.6 第 5 条：工具提交成功之后，任务条和任务面板在下一个 FX pulse 就能看到，不等 1 秒轮询；
 * 切换会话立即从权威快照重画；后台会话的事件不重绘；会话删除后不串状态。
 *
 * <p>不显示窗口（JFXPanel 只启动工具箱，面板的 Stage 不 show），轮询一建好就停掉——画面上出现的任何变化只可能来自事件。
 * 会话、循环、控制器和接线都是 SessionManager 真实装配出来的。
 */
public class TaskBoardEventFxTest {
    @BeforeClass public static void startFx() { new JFXPanel(); javafx.application.Platform.setImplicitExit(false); }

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

    private static <T> T fx(Callable<T> task) throws Exception {
        FutureTask<T> future = new FutureTask<T>(task);
        javafx.application.Platform.runLater(future);
        return future.get(30, TimeUnit.SECONDS);
    }

    /** 排一个空任务到 FX 队列末尾再等它执行：之前排着的重画都执行完了 */
    private static void pulse() throws Exception { fx(() -> null); }

    @SuppressWarnings("unchecked")
    private static <T> T field(Object owner, String name) throws Exception {
        Field field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return (T) field.get(owner);
    }

    /** 按宿主（SDK）的用法写清单：先 TodoRead 取当前版本，再带 expectedListVersion 提交（回合之外的写入必须带版本） */
    private static ToolResult commit(SessionHandle h, String... contentsAndStatuses) throws Exception {
        String readOutput = h.loop.registry().get("TodoRead").execute(new JsonObject()).output;
        JsonObject read = JsonParser.parseString(readOutput.substring(0, readOutput.indexOf('\n'))).getAsJsonObject();
        long version = read.getAsJsonObject("todo_snapshot").get("listVersion").getAsLong();
        JsonObject args = new JsonObject();
        com.google.gson.JsonArray items = new com.google.gson.JsonArray();
        for (int i = 0; i < contentsAndStatuses.length; i += 2) {
            JsonObject item = new JsonObject();
            item.addProperty("content", contentsAndStatuses[i]);
            item.addProperty("status", contentsAndStatuses[i + 1]);
            items.add(item);
        }
        args.add("items", items);
        args.addProperty("expectedListVersion", version);
        return h.loop.registry().get("TodoWrite").execute(args);
    }

    @Test public void aCommittedListShowsOnTheTaskStripAndTheDashboardOnTheNextPulse() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        WorkspaceManager ws = WorkspaceManager.load(jar);
        Path project = tmp.newFolder("project").toPath();
        assertTrue(ws.update("default", project.toString(), null, null));      // 项目放临时目录，不落在仓库里
        Manager m = new Manager(Config.load(jar), jar, ws, ModelManager.load(jar));
        final List<TaskBoardEvent> seen = new ArrayList<TaskBoardEvent>();
        m.addListener(new SessionManager.Listener() {
            @Override public void onSessionTitleChanged(SessionHandle h) { }
            @Override public void onSessionRunningChanged(SessionHandle h, boolean running) { }
            @Override public void onSessionActivated(SessionHandle h) { }
            @Override public void onWorkspaceChanged() { }
            @Override public void onError(String message) { fail("不应有错误: " + message); }
            @Override public void onTaskBoardChanged(SessionHandle h, TaskBoardEvent event) { seen.add(event); }
        });
        try {
            SessionHandle h = m.createSession("清单事件");
            m.activateSession(h);
            final TaskStrip[] strip = new TaskStrip[1];
            final TaskDashboard[] dashboard = new TaskDashboard[1];
            fx(() -> {
                strip[0] = new TaskStrip(m, Config.load(jar), () -> { });
                strip[0].pausePolling();                 // 只停 1 秒轮询：之后的变化只可能来自事件
                dashboard[0] = new TaskDashboard(null, m, h);   // 不 show：它的 1 秒定时器不会启动
                return null;
            });
            Label summary = fx(() -> field(strip[0], "summary"));
            TextArea board = fx(() -> field(dashboard[0], "board"));
            pulse();
            assertFalse("空清单：任务条隐藏", strip[0].isVisible());
            String before = board.getText();

            // 先把 FX 线程按住（让它在下面这个任务里等我们放行）再提交：排到 FX 队列的重画这时不可能执行，
            // “提交之后任务条还隐藏”才是确定的。以前提交完直接断言，和空闲的 FX 线程赛跑——
            // FX 线程手快时重画已经做完，单独跑也时好时坏（能力补齐 WP10）
            final CountDownLatch fxHeld = new CountDownLatch(1), releaseFx = new CountDownLatch(1);
            FutureTask<Void> hold = new FutureTask<Void>(() -> {
                fxHeld.countDown();
                releaseFx.await();
                return null;
            });
            javafx.application.Platform.runLater(hold);
            assertTrue("FX 线程没有执行按住它的任务", fxHeld.await(30, TimeUnit.SECONDS));
            ToolResult result;
            boolean visibleBeforeTheFxPulse;
            try {
                result = commit(h, "甲", "completed", "乙", "completed", "丙", "pending");
                visibleBeforeTheFxPulse = strip[0].isVisible();
            } finally {
                releaseFx.countDown();
            }
            hold.get(30, TimeUnit.SECONDS);

            assertTrue(result.output, result.ok);
            assertEquals("提交成功只发一个事件，带着会话句柄和会话 ID", 1, seen.size());
            assertEquals(h.id, seen.get(0).sessionId);
            assertEquals(TaskBoardEvent.TODO_UPDATED, seen.get(0).kind);
            assertEquals(1, seen.get(0).listVersion);
            assertFalse("重画不同步改控件：提交之后、FX 线程下一拍之前，任务条还是隐藏的", visibleBeforeTheFxPulse);

            pulse();

            assertTrue("下一个 FX pulse 就可见，不用等 1 秒", strip[0].isVisible());
            assertEquals("任务清单 2/3 完成  当前：丙", fx(() -> summary.getText()));
            String text = fx(() -> board.getText());
            assertTrue(text, text.contains("清单版本 1"));
            assertTrue(text, text.contains("☑ 甲"));
            assertTrue(text, text.contains("☐ 丙"));
            assertNotEquals(before, text);
            assertEquals("SDK 事件、面板、任务条读到的是同一个清单版本", 1,
                    seen.get(0).snapshot.get("listVersion").getAsLong());

            // 用户中途引导：行没变、只是对账状态变了——摘要也要在下一拍跟着变（对账状态进了重绘签名）
            h.session.todos.guidancePending();
            pulse();
            assertEquals("待确认 · 任务清单 2/3 完成  当前：丙", fx(() -> summary.getText()));

            fx(() -> { strip[0].stop(); return null; });
        } finally { m.shutdown(); }
    }

    @Test public void switchingSessionsRedrawsImmediatelyAndBackgroundEventsDoNotTouchTheScreen() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        WorkspaceManager ws = WorkspaceManager.load(jar);
        Path project = tmp.newFolder("project").toPath();
        assertTrue(ws.update("default", project.toString(), null, null));
        Manager m = new Manager(Config.load(jar), jar, ws, ModelManager.load(jar));
        try {
            SessionHandle first = m.createSession("第一个会话");
            m.activateSession(first);
            final TaskStrip[] strip = new TaskStrip[1];
            fx(() -> {
                strip[0] = new TaskStrip(m, Config.load(jar), () -> { });
                strip[0].pausePolling();
                return null;
            });
            Label summary = fx(() -> field(strip[0], "summary"));
            assertTrue(commit(first, "甲", "completed").ok);
            pulse();
            assertTrue(strip[0].isVisible());
            assertEquals("✓ 任务清单 1/1 已完成", fx(() -> summary.getText()));

            SessionHandle second = m.createSession("第二个会话");
            m.activateSession(second);
            pulse();
            assertFalse("切到空清单的会话：任务条立即隐藏，不残留上一个会话", strip[0].isVisible());

            assertTrue("后台会话又提交了一次", commit(first, "甲", "completed", "乙", "pending").ok);
            pulse();
            assertFalse("后台会话的事件不重绘：画面上还是第二个会话", strip[0].isVisible());

            m.activateSession(first);
            pulse();
            assertTrue("切回来：立即显示第一个会话的最新清单（版本 2）", strip[0].isVisible());
            assertEquals("任务清单 1/2 完成  当前：乙", fx(() -> summary.getText()));

            first.deleted = true;                          // 会话被删除之后，它的线程才把一次迟到的提交发出来
            assertTrue(commit(first, "甲", "completed", "乙", "completed").ok);
            pulse();
            assertFalse("删除后迟到的清单事件不会把它画回来", strip[0].isVisible());

            fx(() -> { strip[0].stop(); return null; });
        } finally { m.shutdown(); }
    }
}
