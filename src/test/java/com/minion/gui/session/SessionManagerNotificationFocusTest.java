package com.minion.gui.session;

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

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/** W14：点一下「任务结束」的气泡通知，回到对应的对话，再让界面把主窗口提到前面。无界面，只验接线。 */
public class SessionManagerNotificationFocusTest {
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

    /** 只关心“切到了哪个对话”和“通知点击”，其余回调空着 */
    private abstract static class FocusListener implements SessionManager.Listener {
        @Override public void onSessionTitleChanged(SessionHandle h) { }
        @Override public void onSessionRunningChanged(SessionHandle h, boolean running) { }
        @Override public void onSessionActivated(SessionHandle h) { }
        @Override public void onWorkspaceChanged() { }
        @Override public void onError(String message) { }
    }

    @Test public void clickingTheNotificationOpensThatConversationAndThenRaisesTheWindow() throws Exception {
        Path jar = tmp.newFolder("focus").toPath();
        ModelManager models = ModelManager.load(jar);
        Manager m = new Manager(Config.load(jar), jar, WorkspaceManager.load(jar), models);
        try {
            final List<String> events = new ArrayList<String>();
            final SessionHandle report = m.createSession("每日日报");
            m.activateSession(report);
            final SessionHandle other = m.createSession("别的对话");
            m.activateSession(other);
            assertSame("起点：用户正在看别的对话", other, m.currentSession());
            m.addListener(new FocusListener() {
                @Override public void onSessionActivated(SessionHandle h) { events.add(h == report ? "report" : "other"); }
                @Override public void onNotificationClicked(SessionHandle h) { events.add((h == report ? "report" : "other") + " 提到了前面"); }
            });
            m.focusFromNotification(report);
            assertSame("回到发通知的那个对话", report, m.currentSession());
            assertEquals("先切到那个对话，再通知界面把窗口提到前面",
                    Arrays.asList("report", "report 提到了前面"), events);
        } finally { m.shutdown(); }
    }

    @Test public void aClickForADeletedConversationDoesNothing() throws Exception {
        Path jar = tmp.newFolder("stale").toPath();
        ModelManager models = ModelManager.load(jar);
        Manager m = new Manager(Config.load(jar), jar, WorkspaceManager.load(jar), models);
        try {
            final List<String> events = new ArrayList<String>();
            SessionHandle gone = m.createSession("已删除的对话");
            m.activateSession(gone);
            m.addListener(new FocusListener() {
                @Override public void onSessionActivated(SessionHandle h) { events.add("activated"); }
                @Override public void onNotificationClicked(SessionHandle h) { events.add("clicked"); }
            });
            m.deleteSession(gone);
            m.focusFromNotification(null);
            m.focusFromNotification(gone);
            assertTrue("气泡晚到了、对话已经删了：什么都不做", events.isEmpty());
        } finally { m.shutdown(); }
    }

    /** 真接线：后台对话跑完 → 发出的通知带着“回到这个对话”的点击动作。通知器换成记录用的（注入构造是包内可见的，反射一下） */
    @Test public void theCompletionNotificationCarriesAClickThatComesBackToThatConversation() throws Exception {
        Path jar = tmp.newFolder("wire").toPath();
        ModelManager models = ModelManager.load(jar);
        Manager m = new Manager(Config.load(jar), jar, WorkspaceManager.load(jar), models);
        try {
            final List<String> sent = new ArrayList<String>();
            final List<Runnable> handlers = new ArrayList<Runnable>();
            final List<String> clicks = new ArrayList<String>();
            final SessionHandle report = m.createSession("每日日报");
            m.activateSession(report);
            SessionHandle other = m.createSession("别的对话");
            m.activateSession(other);
            m.addListener(new FocusListener() {
                @Override public void onNotificationClicked(SessionHandle h) { clicks.add(h == report ? "report" : "other"); }
            });
            java.lang.reflect.Constructor<com.minion.core.notify.Notifier> ctor = com.minion.core.notify.Notifier.class
                    .getDeclaredConstructor(String.class, com.minion.core.notify.Notifier.Sender.class);
            ctor.setAccessible(true);
            com.minion.core.notify.Notifier.Sender sender = new com.minion.core.notify.Notifier.Sender() {
                @Override public boolean send(String title, String message) { throw new AssertionError("任务结束的通知要带点击动作"); }
                @Override public boolean send(String title, String message, Runnable onClick) { sent.add(title + " | " + message); handlers.add(onClick); return true; }
            };
            java.lang.reflect.Field field = SessionManager.class.getDeclaredField("notifier");
            field.setAccessible(true);
            field.set(m, ctor.newInstance("tray", sender));
            java.lang.reflect.Method finished = SessionManager.class.getDeclaredMethod("notifyRunningChanged", SessionHandle.class, boolean.class);
            finished.setAccessible(true);

            finished.invoke(m, report, false);                      // 后台那个对话跑完了，用户正在看别的对话
            assertEquals(1, handlers.size());
            assertTrue(sent.get(0), sent.get(0).startsWith("Minion 任务结束 | 每日日报 — "));
            handlers.get(0).run();                                  // 用户点了气泡
            assertSame("回到发通知的那个对话", report, m.currentSession());
            assertEquals(Arrays.asList("report"), clicks);
        } finally { m.shutdown(); }
    }

    /** 计划任务的提示词后面附上用户授了什么、交付目录在哪：模型得知道，用户回看记录也看得见 */
    @Test public void aJobWithGrantsTellsTheModelWhatItMayDoAndWhere() {
        com.minion.core.agent.LocalJobs.Job plain = new com.minion.core.agent.LocalJobs.Job();
        plain.prompt = "生成晨报";
        assertEquals("没有扩展授权：原提示词原样", "生成晨报", SessionManager.scheduledPrompt(plain));
        com.minion.core.agent.LocalJobs.Job granted = new com.minion.core.agent.LocalJobs.Job();
        granted.prompt = "生成日报";
        granted.grants = Arrays.asList(com.minion.core.agent.AutomationGrants.DELIVER, com.minion.core.agent.AutomationGrants.DATABASE);
        granted.deliverDir = "reports";
        String prompt = SessionManager.scheduledPrompt(granted);
        assertTrue(prompt, prompt.startsWith("生成日报\n\n[自动化授权]"));
        assertTrue(prompt, prompt.contains("写交付目录里的文档"));
        assertTrue(prompt, prompt.contains("只读数据库查询"));
        assertTrue(prompt, prompt.contains("交付目录：reports"));
        assertTrue(prompt, prompt.contains("只对本回合有效"));
    }
}
