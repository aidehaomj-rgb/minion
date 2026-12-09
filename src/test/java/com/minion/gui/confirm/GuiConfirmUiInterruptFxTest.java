package com.minion.gui.confirm;

import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.gui.dialog.ConfirmSheet;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Labeled;
import javafx.scene.layout.StackPane;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/**
 * 2026-12-10 审计 P1 #26：主 Agent 自己的确认卡在等待方被中断（回合被停止 / 会话关闭）时也要撤掉。
 * 确认卡是一次只显示一张的队列：这张卡留着，排在后面的确认（下一轮的、后台子 Agent 冒泡的）就一直不动。
 * 真实 JavaFX 控件，不显示窗口（同 GuiConfirmUiBubbleFxTest）。
 */
public class GuiConfirmUiInterruptFxTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @BeforeClass public static void toolkit() {
        new JFXPanel();
        // 卡片收尾的淡出动画依赖界面脉冲；测试里没有显示的窗口，降级成同步收尾
        System.setProperty("minion.animations", "reduced");
    }
    @AfterClass public static void restoreMotion() { System.clearProperty("minion.animations"); }

    private StackPane host;

    @Before public void sheet() throws Exception {
        host = fx(() -> {
            StackPane pane = new StackPane();
            new Scene(pane, 480, 640);
            ConfirmSheet.setHost(pane);
            return pane;
        });
    }

    @After public void noHost() throws Exception {
        fx(() -> { ConfirmSheet.setHost(null); return null; });
    }

    private static <T> T fx(Callable<T> task) throws Exception {
        FutureTask<T> future = new FutureTask<T>(task);
        javafx.application.Platform.runLater(future);
        return future.get(15, TimeUnit.SECONDS);
    }

    private static Tool risky() {
        return new Tool() {
            @Override public String name() { return "risky"; }
            @Override public String description() { return "需要用户确认的操作"; }
            @Override public JsonObject schema() { return new JsonObject(); }
            @Override public boolean isHighRisk(JsonObject args) { return true; }
            @Override public String riskDetail(JsonObject args) { return "改写 report.docx"; }
            @Override public ToolResult execute(JsonObject args) { return ToolResult.success("ok"); }
        };
    }

    private static JsonObject args() {
        return com.google.gson.JsonParser.parseString("{\"target\":\"report.docx\"}").getAsJsonObject();
    }

    private int sheetNodes() throws Exception { return fx(() -> host.getChildren().size()); }

    private List<String> texts() throws Exception {
        return fx(() -> {
            List<String> out = new ArrayList<String>();
            collect(host, out);
            return out;
        });
    }

    private static void collect(Node node, List<String> out) {
        if (node instanceof Labeled && ((Labeled) node).getText() != null) out.add(((Labeled) node).getText());
        if (node instanceof Parent) for (Node child : ((Parent) node).getChildrenUnmodifiable()) collect(child, out);
    }

    /** 等到卡片上出现以 prefix 开头的文字（最多 5 秒） */
    private void awaitLabel(String prefix) throws Exception {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            for (String text : texts()) if (text.startsWith(prefix)) return;
            Thread.sleep(30);
        }
        fail("卡片上应出现「" + prefix + "…」，实际文字: " + texts());
    }

    private void click(String buttonText) throws Exception {
        Boolean fired = fx(() -> {
            List<Node> nodes = new ArrayList<Node>();
            flatten(host, nodes);
            for (Node node : nodes) if (node instanceof Button && buttonText.equals(((Button) node).getText())) { ((Button) node).fire(); return true; }
            return false;
        });
        assertTrue("卡片上应有按钮「" + buttonText + "」", fired);
    }

    private static void flatten(Node node, List<Node> out) {
        out.add(node);
        if (node instanceof Parent) for (Node child : ((Parent) node).getChildrenUnmodifiable()) flatten(child, out);
    }

    private void awaitEmptySheet() throws Exception {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline && sheetNodes() != 0) Thread.sleep(30);
        assertEquals("卡片收尾后确认卡宿主应清空", 0, sheetNodes());
    }

    /** 富卡片（确认门 → askDetailed）：等待方被中断，卡片随即撤掉 */
    @Test public void anInterruptedRichConfirmCardIsDismissed() throws Exception {
        final GuiConfirmUi ui = new GuiConfirmUi();
        final ConfirmGate gate = new ConfirmGate(Config.load(tmp.getRoot().toPath()), ui);
        final AtomicReference<Boolean> allowed = new AtomicReference<Boolean>();
        Thread waiter = new Thread(() -> allowed.set(gate.check(risky(), args())), "foreground-waiter");
        waiter.start();
        awaitLabel("[判定来源]");
        assertEquals("遮罩 + 卡片", 2, sheetNodes());
        waiter.interrupt();                       // 回合被停止 / 会话关闭
        waiter.join(10000);
        assertFalse("被中断的等待方返回了", waiter.isAlive());
        assertEquals(Boolean.FALSE, allowed.get());
        awaitEmptySheet();                        // 不留一张点了也没人接收的卡
    }

    /** 纯文本卡（ask）同样；而且它撤掉之后，排在后面的冒泡卡要能接着显示出来 */
    @Test public void aDismissedPlainCardLetsTheBubblesQueuedBehindItThrough() throws Exception {
        final GuiConfirmUi ui = new GuiConfirmUi();
        final AtomicReference<ConfirmUi.Decision> foreground = new AtomicReference<ConfirmUi.Decision>();
        Thread waiter = new Thread(() -> foreground.set(ui.ask("! 高危操作 del /q build")), "foreground-waiter");
        waiter.start();
        awaitLabel("! 高危操作 del /q build");
        final AtomicReference<ConfirmUi.Decision> bubbled = new AtomicReference<ConfirmUi.Decision>();
        Thread child = new Thread(() -> bubbled.set(ui.askBubbled("子Agent:c-9/worker", null, "! 高危操作 改写 report.docx")), "bubble-child");
        child.start();
        Thread.sleep(300);
        assertEquals("有人排队时新卡不显示：宿主里仍只有第一张卡的遮罩与卡片", 2, sheetNodes());
        waiter.interrupt();                       // 主 Agent 的回合被停止：它的卡应当撤掉
        waiter.join(10000);
        assertEquals(ConfirmUi.Decision.REJECT, foreground.get());
        awaitLabel("[来源] 子Agent:c-9/worker");  // 排在后面的冒泡卡接着显示出来
        click("同意");
        child.join(10000);
        assertEquals(ConfirmUi.Decision.APPROVE, bubbled.get());
        awaitEmptySheet();
    }
}
