package com.minion.gui.chat;

import com.minion.gui.session.EventList;
import com.minion.gui.session.EventList.Ev;
import com.minion.gui.session.EventList.Kind;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Node;
import javafx.scene.layout.HBox;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** classic 对话界面（ChatView）的流式增量合并：重绑之后到点刷新照常生效，攒着的增量不能丢。
 *  到点回调曾写死第一次创建定时器时的绑定代次，重绑之后每次到点都对不上、走 reset()，
 *  界面上只剩每个间隔直通的那一段（和 FlowChatView 同一个缺陷） */
public class ChatViewStreamCoalesceFxTest {
    @BeforeClass public static void startFx() {
        new JFXPanel(); Platform.setImplicitExit(false);
        StreamCoalescer.viewIntervalNanos = StreamCoalescer.DEFAULT_INTERVAL_NANOS;
    }
    @AfterClass public static void leaveImmediateModeForOtherTests() { StreamCoalescer.viewIntervalNanos = 0; }

    private static <T> T fx(Callable<T> action) throws Exception {
        FutureTask<T> task = new FutureTask<T>(action);
        Platform.runLater(task);
        return task.get(30, TimeUnit.SECONDS);
    }

    private static String lastReplyText(ChatView view) {
        String text = "";
        for (int i = 0; i < view.getChildren().size(); i++) {
            Node node = view.getChildren().get(i);
            if (!(node instanceof HBox)) continue;
            HBox row = (HBox) node;
            if (!row.getStyleClass().contains("transcript-reply") || row.getChildren().size() < 2) continue;
            Node body = row.getChildren().get(1);
            if (body instanceof MessageTextPane) text = ((MessageTextPane) body).fullText();
        }
        return text;
    }

    /** 非界面线程上每 5 毫秒吐一段、共 pieces 段，最后发结束标记 */
    private static void streamReply(final EventList events, final String piece, final int pieces) throws Exception {
        Thread producer = new Thread(() -> {
            try {
                for (int i = 0; i < pieces; i++) {
                    events.add(new Ev(Kind.CONTENT, piece, null));
                    Thread.sleep(5);
                }
            } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return; }
            events.add(new Ev(Kind.RESPONSE_END, null, null));
        }, "stream-producer-classic");
        producer.start();
        producer.join(30000);
    }

    private static String waitForReply(final ChatView view, final String piece, final int pieces) throws Exception {
        String expected = repeat(piece, pieces);
        long deadline = System.currentTimeMillis() + 10000;
        String shown = "";
        while (System.currentTimeMillis() < deadline) {
            shown = fx(() -> lastReplyText(view));
            if (shown.contains(expected)) break;
            Thread.sleep(50);
        }
        return shown;
    }

    private static String repeat(String piece, int times) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < times; i++) sb.append(piece);
        return sb.toString();
    }

    @Test public void streamingAfterRebindStillFlushesBufferedDeltas() throws Exception {
        final EventList events = new EventList();
        final ChatView view = new ChatView(events, null);
        fx(() -> { view.bind(true); return null; });
        // 第一次绑定里就看过一次流式输出：到点刷新的定时器是在这里创建的
        fx(() -> { events.add(new Ev(Kind.USER_MESSAGE, "第一问", null)); return null; });
        final String firstPiece = "第一次绑定里的增量。";
        streamReply(events, firstPiece, 20);
        assertTrue("第一次绑定的回复应完整", waitForReply(view, firstPiece, 20).contains(repeat(firstPiece, 20)));
        // 切走再切回：同一个视图实例第二次绑定
        fx(() -> { view.bind(false); view.bind(true); return null; });
        fx(() -> { events.add(new Ev(Kind.USER_MESSAGE, "第二问", null)); return null; });
        final String piece = "重绑之后的增量。";
        streamReply(events, piece, 40);
        String shown = waitForReply(view, piece, 40);
        assertTrue("重绑后回合结束，正文应完整：" + shown.length() + " / " + repeat(piece, 40).length(),
                shown.contains(repeat(piece, 40)));
    }
}
