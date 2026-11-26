package com.minion.gui.chat;

import com.minion.core.agent.Session;
import com.minion.core.checkpoint.TurnChanges.FileChange;
import com.minion.gui.session.SessionController;
import com.minion.gui.session.SessionHandle;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.layout.HBox;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.Assert.*;

/** 回复下方的「本轮变更」怎么挂到新对话界面上（路线图 T08）：定稿后取一次数、窗口是这一轮、取回后折叠条出现 */
public class FlowChatViewTurnTest {
    @BeforeClass public static void startFx() { new JFXPanel(); Platform.setImplicitExit(false); }

    private static void fx(Runnable action) throws Exception {
        FutureTask<Void> task = new FutureTask<Void>(action, null);
        Platform.runLater(task);
        task.get(30, TimeUnit.SECONDS);
    }

    /** 事件是经 Platform.runLater 送到视图的：多冲几次 FX 队列 */
    private static void settle() throws Exception {
        for (int i = 0; i < 4; i++) fx(() -> { });
    }

    private static List<Node> blocks(FlowChatView view) {
        List<Node> out = new ArrayList<Node>();
        for (Node child : view.getChildren())
            if (child instanceof HBox && child.getStyleClass().contains("flow-row") && ((HBox) child).getChildren().size() == 1)
                out.add(((HBox) child).getChildren().get(0));
        return out;
    }

    private static ReplyCard replyCard(FlowChatView view) {
        for (Node node : blocks(view)) if (node instanceof ReplyCard) return (ReplyCard) node;
        return null;
    }

    @SuppressWarnings("unchecked")
    @Test public void aFinalReplyAsksOnceForTheTurnsFileChangesAndShowsThemUnderItself() throws Exception {
        Session session = Session.create(".", "no-model");
        SessionController controller = new SessionController();
        SessionHandle handle = new SessionHandle(session.id, "项目", session, null, controller, "标题", false, null);
        final FlowChatView[] view = new FlowChatView[1];
        final List<long[]> windows = new ArrayList<long[]>();
        final Consumer<List<FileChange>>[] done = new Consumer[1];
        final List<FileChange> opened = new ArrayList<FileChange>();
        fx(() -> {
            view[0] = FlowChatView.forSession(handle);
            view[0].setTurnChanges((h, since, until, callback) -> {
                assertSame(handle, h);
                windows.add(new long[] {since, until});
                done[0] = callback;
            }, opened::add);
            view[0].bind(true);
        });
        settle();
        final long[] started = new long[1];
        fx(() -> {
            started[0] = System.currentTimeMillis();
            controller.onUserMessage("整理周报");
            controller.onContent("完成了");
            controller.onResponseEnd();
        });
        settle();
        assertEquals("回复定稿后取一次数", 1, windows.size());
        assertTrue("窗口从用户下达任务开始", windows.get(0)[0] >= started[0]);
        assertTrue("到回复定稿为止", windows.get(0)[1] >= windows.get(0)[0]);

        final ReplyCard[] card = new ReplyCard[1];
        fx(() -> {
            card[0] = replyCard(view[0]);
            assertNotNull(card[0]);
            assertFalse("取回之前不显示", card[0].changesBar().isVisible());
            done[0].accept(Arrays.asList(
                    new FileChange("周报.md", "C:\\work\\周报.md", "cp-1", false, false, false, null, 40, 0, 1L)));
            assertTrue("取回之后折叠条出现在回复卡里", card[0].changesBar().isVisible());
            assertEquals("▸ 本轮变更 1 个文件（+40 / −0）",
                    ((Button) card[0].changesBar().getChildren().get(0)).getText());
        });
        fx(() -> controller.onStatsLine("⏱ 耗时 3 秒"));
        settle();
        assertEquals("同一轮不会因为回复又有更新而重复取数", 1, windows.size());
        assertTrue(card[0].changesBar().isVisible());
        assertEquals("取回时还没点过任何一行", 0, opened.size());
    }

    @Test public void aReplyWithoutAKnownTurnStartNeverAsks() throws Exception {
        Session session = Session.create(".", "no-model");
        SessionController controller = new SessionController();
        SessionHandle handle = new SessionHandle(session.id, "项目", session, null, controller, "标题", false, null);
        final FlowChatView[] view = new FlowChatView[1];
        final int[] asks = new int[1];
        fx(() -> {
            view[0] = FlowChatView.forSession(handle);
            view[0].setTurnChanges((h, since, until, done) -> asks[0]++, change -> { });
            view[0].bind(true);
            controller.onContent("没有用户消息的直接输出");
            controller.onResponseEnd();
        });
        settle();
        assertEquals("没有用户下达任务的时刻就不取", 0, asks[0]);
        assertNotNull(replyCard(view[0]));
        assertFalse(replyCard(view[0]).changesBar().isVisible());
    }
}
