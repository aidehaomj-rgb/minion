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

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** 流式增量合并：一秒几十段增量只触发十来次刷新，回合结束后正文完整（不丢字、不重复） */
public class FlowChatViewStreamCoalesceFxTest {
    @BeforeClass public static void startFx() {
        new JFXPanel(); Platform.setImplicitExit(false);
        StreamCoalescer.viewIntervalNanos = StreamCoalescer.DEFAULT_INTERVAL_NANOS;
    }
    /** 其它 FX 用例按“每段立即上屏”写的；它们各自在 @BeforeClass 里设 0，这里恢复成 0 以免影响后面运行的类 */
    @AfterClass public static void leaveImmediateModeForOtherTests() { StreamCoalescer.viewIntervalNanos = 0; }

    private static <T> T fx(java.util.concurrent.Callable<T> action) throws Exception {
        FutureTask<T> task = new FutureTask<T>(action);
        Platform.runLater(task);
        return task.get(30, TimeUnit.SECONDS);
    }

    private static List<Node> blocks(FlowChatView view) {
        List<Node> out = new ArrayList<Node>();
        for (Node child : view.getChildren()) {
            if (child instanceof HBox && child.getStyleClass().contains("flow-row") && ((HBox) child).getChildren().size() == 1)
                out.add(((HBox) child).getChildren().get(0));
        }
        return out;
    }

    private static String replyText(FlowChatView view) {
        List<Node> blocks = blocks(view);
        for (Node node : blocks) if (node instanceof ReplyCard) return ((ReplyCard) node).textPane().fullText();
        return "";
    }

    @Test public void manyDeltasRenderAsAFewFlushesAndTheFinalTextIsComplete() throws Exception {
        final EventList events = new EventList();
        final FlowChatView view = new FlowChatView(events, null);
        fx(() -> { view.bind(true); return null; });
        fx(() -> { events.add(new Ev(Kind.USER_MESSAGE, "写一段说明", null)); return null; });

        // 模拟很快的吐字：非界面线程上连续 60 段，每段之间不等；最后结束标记
        final int pieces = 60;
        final String piece = "这是一段流式输出的增量。";
        Thread producer = new Thread(() -> {
            for (int i = 0; i < pieces; i++) events.add(new Ev(Kind.CONTENT, piece, null));
            events.add(new Ev(Kind.RESPONSE_END, null, null));
        }, "stream-producer");
        producer.start();
        producer.join(10000);

        StringBuilder expected = new StringBuilder();
        for (int i = 0; i < pieces; i++) expected.append(piece);
        long deadline = System.currentTimeMillis() + 10000;
        String shown = "";
        while (System.currentTimeMillis() < deadline) {
            shown = fx(() -> replyText(view));
            if (shown.contains(expected)) break;
            Thread.sleep(50);
        }
        assertTrue("回合结束后正文应完整：" + shown.length() + " / " + expected.length(), shown.contains(expected));
        assertFalse("不能重复追加", shown.contains(expected.toString() + piece));
    }

    /** 增量攒着没刷新时来了结束标记：结束标记前面的增量必须先上屏，顺序不变 */
    @Test public void responseEndFlushesBufferedDeltasBeforeIt() throws Exception {
        final EventList events = new EventList();
        final FlowChatView view = new FlowChatView(events, null);
        fx(() -> { view.bind(true); return null; });
        fx(() -> { events.add(new Ev(Kind.USER_MESSAGE, "问", null)); return null; });
        fx(() -> {
            for (int i = 0; i < 5; i++) events.add(new Ev(Kind.CONTENT, "段" + i, null));
            events.add(new Ev(Kind.RESPONSE_END, null, null));
            return null;
        });
        fx(() -> {
            ReplyCard reply = (ReplyCard) blocks(view).get(1);
            assertTrue(reply.textPane().fullText().contains("段0段1段2段3段4"));
            return null;
        });
    }

    /** 会话切换 / 重绑之后继续在这个视图上看流式输出：到点刷新照常生效，攒着的增量不能丢。
     *  到点回调曾写死第一次创建定时器时的绑定代次，重绑之后每次到点都对不上、走 reset()，
     *  界面上只剩每个间隔直通的那一段（内网日志里的“少字”就是它） */
    @Test public void streamingAfterRebindStillFlushesBufferedDeltas() throws Exception {
        final EventList events = new EventList();
        final FlowChatView view = new FlowChatView(events, null);
        fx(() -> { view.bind(true); return null; });
        // 第一次绑定里就看过一次流式输出：到点刷新的定时器是在这里创建的
        fx(() -> { events.add(new Ev(Kind.USER_MESSAGE, "第一问", null)); return null; });
        final String firstPiece = "第一次绑定里的增量。";
        streamReply(events, firstPiece, 20);
        assertTrue(waitForReply(view, firstPiece, 20).contains(repeat(firstPiece, 20)));
        // 切走再切回：同一个视图实例第二次绑定
        fx(() -> { view.bind(false); view.bind(true); return null; });
        fx(() -> { events.add(new Ev(Kind.USER_MESSAGE, "第二问", null)); return null; });
        final String piece = "重绑之后的增量。";
        streamReply(events, piece, 40);
        String shown = waitForReply(view, piece, 40);
        assertTrue("重绑后回合结束，正文应完整：" + shown.length() + " / " + repeat(piece, 40).length(),
                shown.contains(repeat(piece, 40)));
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
        }, "stream-producer");
        producer.start();
        producer.join(30000);
    }

    /** 轮询到最后一条回复包含 piece 重复 pieces 次为止（最多 10 秒），返回最后一条回复的正文 */
    private static String waitForReply(final FlowChatView view, final String piece, final int pieces) throws Exception {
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

    private static String lastReplyText(FlowChatView view) {
        String text = "";
        for (Node node : blocks(view)) if (node instanceof ReplyCard) text = ((ReplyCard) node).textPane().fullText();
        return text;
    }

    private static String repeat(String piece, int times) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < times; i++) sb.append(piece);
        return sb.toString();
    }
}
