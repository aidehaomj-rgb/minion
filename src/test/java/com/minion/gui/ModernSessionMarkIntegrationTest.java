package com.minion.gui;

import com.minion.core.agent.Session;
import com.minion.core.agent.TerminalDecision;
import com.minion.core.tools.confirm.ConfirmWaitRegistry;
import com.minion.gui.config.UiConfig;
import com.minion.gui.mark.SessionStatusDecision;
import com.minion.gui.mark.SessionStatusMarks;
import com.minion.gui.mark.StatusMarkView;
import com.minion.gui.session.SessionController;
import com.minion.gui.session.SessionHandle;
import com.minion.gui.theme.Theme;
import com.minion.gui.theme.UiStyle;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.control.Tab;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.HBox;
import javafx.scene.shape.Circle;
import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** Wave 2 modern 会话标记三入口与 classic 隔离集成测试。 */
public class ModernSessionMarkIntegrationTest {

    private String savedStyle;
    private String savedCompletedRead;
    private final List<SessionHandle> handles = new ArrayList<SessionHandle>();

    @BeforeClass public static void startFx() {
        new JFXPanel();
        Platform.setImplicitExit(false);
    }

    @Before public void setUp() {
        savedStyle = System.getProperty(UiStyle.PROPERTY);
        savedCompletedRead = System.getProperty(UiConfig.SYS_COMPLETED_READ);
        System.setProperty(UiStyle.PROPERTY, "modern");
        System.clearProperty(UiConfig.SYS_COMPLETED_READ);
        UiStyle.reload();
    }

    @After public void tearDown() throws Exception {
        for (SessionHandle h : handles) {
            ConfirmWaitRegistry.end(h.id);
            ConfirmWaitRegistry.end(h.id);
            h.pool.shutdownNow();
        }
        restore(UiStyle.PROPERTY, savedStyle);
        restore(UiConfig.SYS_COMPLETED_READ, savedCompletedRead);
        UiStyle.reload();
    }

    private static void restore(String key, String value) {
        if (value == null) System.clearProperty(key);
        else System.setProperty(key, value);
    }

    private static <T> T fx(Callable<T> task) throws Exception {
        FutureTask<T> future = new FutureTask<T>(task);
        Platform.runLater(future);
        return future.get(30, TimeUnit.SECONDS);
    }

    private SessionHandle newHandle(boolean running, String status) {
        Session s = Session.create(".", "no-model");
        s.taskState.status = status;
        SessionHandle h = new SessionHandle("mark-" + System.nanoTime(), "项目甲", s, null,
                new SessionController(), "测试会话", false, null);
        h.running = running;
        handles.add(h);
        return h;
    }

    @Test public void modernTabMarkUsesStatusMarkViewAndClassicOverloadKeepsCircle() throws Exception {
        SessionHandle h = newHandle(true, "running");
        Tab tab = new Tab("测试会话");
        fx(() -> {
            MainWindow.updateTabModernMark(tab, h);
            assertTrue(tab.getGraphic() instanceof StatusMarkView);
            assertEquals(SessionStatusDecision.RUNNING, ((StatusMarkView) tab.getGraphic()).getKind());
            assertEquals(12.0, ((StatusMarkView) tab.getGraphic()).getPrefWidth(), 0.01);

            MainWindow.updateTabStatus(tab, h.activityState());
            assertTrue("classic 重载保持 Circle 兼容", tab.getGraphic() instanceof Circle);
            MainWindow.updateTabModernMark(tab, h);
            assertTrue("modern 重算先回收旧 Circle 再换矢量标记", tab.getGraphic() instanceof StatusMarkView);
            return null;
        });
    }

    @Test public void completedUnreadToDimOrHideAndNewTurnLifecycle() throws Exception {
        SessionHandle h = newHandle(false, "completed");
        h.completionUnread = true;
        Tab tab = new Tab("会话");
        String unread = fx(() -> {
            MainWindow.updateTabModernMark(tab, h);
            return ((StatusMarkView) tab.getGraphic()).getKind();
        });
        assertEquals(SessionStatusDecision.COMPLETED_UNREAD, unread);

        // 查看后未读位清除 -> dim 细勾
        h.completionUnread = false;
        assertEquals(SessionStatusDecision.COMPLETED_READ,
                fx(() -> { MainWindow.updateTabModernMark(tab, h); return ((StatusMarkView) tab.getGraphic()).getKind(); }));

        // hide 配置 -> IDLE 空槽 12×12 且无子图形
        System.setProperty(UiConfig.SYS_COMPLETED_READ, "hide");
        assertEquals(SessionStatusDecision.IDLE,
                fx(() -> { MainWindow.updateTabModernMark(tab, h); return ((StatusMarkView) tab.getGraphic()).getKind(); }));
        fx(() -> {
            StatusMarkView mark = (StatusMarkView) tab.getGraphic();
            assertEquals(0, mark.getChildren().size());
            assertTrue(mark.isManaged());
            assertFalse(mark.isFocusTraversable());
            return null;
        });

        // 新一轮运行开始后不残留完成勾
        System.setProperty(UiConfig.SYS_COMPLETED_READ, "dim");
        h.running = true;
        h.session.taskState.status = "running";
        assertEquals(SessionStatusDecision.RUNNING,
                fx(() -> { MainWindow.updateTabModernMark(tab, h); return ((StatusMarkView) tab.getGraphic()).getKind(); }));
    }

    @Test public void approvalAndAskOverrideRunningAndFailedClearsOnViewWithoutFalseSuccess() throws Exception {
        SessionHandle h = newHandle(true, "running");
        ConfirmWaitRegistry.begin(h.id);
        try {
            assertEquals(SessionStatusDecision.WAIT_CONFIRM, SessionStatusMarks.decide(h).getKind());
            ConfirmWaitRegistry.begin(h.id);
            assertEquals(2, ConfirmWaitRegistry.pendingFor(h.id));
            ConfirmWaitRegistry.end(h.id);
            assertEquals("审批未清零时仍是待确认", SessionStatusDecision.WAIT_CONFIRM, SessionStatusMarks.decide(h).getKind());
        } finally {
            ConfirmWaitRegistry.end(h.id);
        }
        assertEquals(SessionStatusDecision.RUNNING, SessionStatusMarks.decide(h).getKind());

        h.askPending = true;
        assertEquals(SessionStatusDecision.WAIT_CONFIRM, SessionStatusMarks.decide(h).getKind());
        h.askPending = false;

        // 可信失败轮：status 落 paused、出口记录 FAILED、pauseUnread=true
        h.running = false;
        h.session.taskState.status = "paused";
        TerminalDecision.End end = new TerminalDecision.End();
        end.exitCode = "hook_failed";
        end.exitReason = "完成前检查未通过";
        h.session.taskState.terminalDecision = TerminalDecision.resolve(end);
        h.pauseUnread = true;
        assertEquals(SessionStatusDecision.FAILED, SessionStatusMarks.decide(h).getKind());

        // 查看后清 pauseUnread：红叉消退且不误出绿勾
        h.pauseUnread = false;
        assertEquals(SessionStatusDecision.IDLE, SessionStatusMarks.decide(h).getKind());

        // 用户取消不报失败
        TerminalDecision.End cancelled = new TerminalDecision.End();
        cancelled.exitCode = "interrupted";
        cancelled.interrupted = true;
        h.session.taskState.terminalDecision = TerminalDecision.resolve(cancelled);
        h.pauseUnread = true;
        assertEquals(SessionStatusDecision.IDLE, SessionStatusMarks.decide(h).getKind());
        h.pauseUnread = false;
    }

    @Test public void decisionTooltipAndAccessibleTextCompositionAndModernRootFlags() throws Exception {
        SessionHandle h = newHandle(true, "running");
        h.askPending = true;
        fx(() -> {
            SessionStatusDecision d = SessionStatusMarks.decide(h);
            StatusMarkView mark = SessionStatusMarks.applyDecision(null, d);
            HBox line = new HBox(mark);
            Tab tab = new Tab("标题");
            tab.setGraphic(mark);
            tab.setTooltip(new Tooltip(SessionStatusMarks.appendTooltip("项目甲 / 标题", d)));
            mark.setAccessibleText(SessionStatusMarks.accessibleText("标题", d));
            assertEquals(SessionStatusDecision.WAIT_CONFIRM, mark.getKind());
            assertTrue(tab.getTooltip().getText().startsWith("项目甲 / 标题"));
            assertTrue(tab.getTooltip().getText().contains("提问"));
            assertTrue(mark.getAccessibleText().contains("待回答"));
            assertEquals(12.0, line.getChildren().get(0).prefWidth(0), 0.01);

            javafx.scene.layout.BorderPane root = new javafx.scene.layout.BorderPane();
            root.getStyleClass().add("minion-workbench");
            Theme.apply(root, "obsidian");
            assertTrue(Theme.isModernApplied(root));
            return null;
        });
        assertEquals("modern", UiConfig.styleMode());
        assertTrue(UiStyle.isModern());

        // classic 根节点不挂 ui-modern 与 modern.css
        System.setProperty(UiStyle.PROPERTY, "classic");
        UiStyle.reload();
        fx(() -> {
            javafx.scene.layout.BorderPane root = new javafx.scene.layout.BorderPane();
            root.getStyleClass().add("minion-workbench");
            Theme.apply(root, "obsidian");
            assertFalse(Theme.isModernApplied(root));
            assertFalse(root.getStyleClass().contains("ui-modern"));
            return null;
        });
    }
}
