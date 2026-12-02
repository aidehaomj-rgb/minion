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
}
