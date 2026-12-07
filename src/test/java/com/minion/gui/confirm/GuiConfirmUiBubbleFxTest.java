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
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/**
 * W13 权限冒泡在界面这一层（真实 JavaFX 控件，不显示窗口）：确认门在非交互 + 冒泡作用域里把请求经 GuiConfirmUi
 * 投到 ConfirmSheet，卡片带来源行、按钮的决定回到等待的线程；等待方被取消时卡片被撤掉。
 */
public class GuiConfirmUiBubbleFxTest {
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

    /** 当前卡片上的文字控件（递归） */
    private List<Labeled> labels() throws Exception {
        return fx(() -> {
            List<Labeled> out = new ArrayList<Labeled>();
            collect(host, out);
            return out;
        });
    }

    private static void collect(Node node, List<Labeled> out) {
        if (node instanceof Labeled) out.add((Labeled) node);
        if (node instanceof Parent) for (Node child : ((Parent) node).getChildrenUnmodifiable()) collect(child, out);
    }

    private static String text(Labeled labeled) { return labeled.getText() == null ? "" : labeled.getText(); }

    /** 等到卡片上出现以 prefix 开头的文字（最多 5 秒） */
    private List<Labeled> awaitLabel(String prefix) throws Exception {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            List<Labeled> labels = labels();
            for (Labeled label : labels) if (text(label).startsWith(prefix)) return labels;
            Thread.sleep(30);
        }
        fail("卡片上应出现「" + prefix + "…」，实际文字: " + texts(labels()));
        return null;
    }

    private static List<String> texts(List<Labeled> labels) {
        List<String> out = new ArrayList<String>();
        for (Labeled label : labels) out.add(text(label));
        return out;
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

    private int sheetNodes() throws Exception { return fx(() -> host.getChildren().size()); }

    private void awaitEmptySheet() throws Exception {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline && sheetNodes() != 0) Thread.sleep(30);
        assertEquals("卡片收尾后确认卡宿主应清空", 0, sheetNodes());
    }

    @Test public void bubbleNeedsToolkitAndHost() throws Exception {
        assertTrue("界面工具包已启动、主窗口已注册宿主：支持冒泡", new GuiConfirmUi().supportsBubble());
        assertTrue(ConfirmSheet.ready());
        fx(() -> { ConfirmSheet.setHost(null); return null; });
        assertFalse("主窗口没注册确认卡宿主时不能把后台的确认交给用户", new GuiConfirmUi().supportsBubble());
        assertFalse(ConfirmSheet.ready());
    }

    @Test public void confirmGateBubble_showsASourceCard_andTheDecisionReturnsToTheChild() throws Exception {
        final GuiConfirmUi ui = new GuiConfirmUi();
        final ConfirmGate gate = new ConfirmGate(Config.load(tmp.getRoot().toPath()), ui);
        final AtomicReference<Boolean> allowed = new AtomicReference<Boolean>();
        Thread child = new Thread(() -> allowed.set(ConfirmGate.nonInteractive(() -> ConfirmGate.bubblingFrom("子Agent:c-1/worker",
                () -> gate.check(risky(), args())))), "bubble-child");
        child.start();
        List<Labeled> labels = awaitLabel("[来源] 子Agent:c-1/worker");
        boolean styled = false, hasPrompt = false, hasVerdict = false;
        for (Labeled label : labels) {
            if (text(label).startsWith("[来源] 子Agent:c-1/worker")) styled = label.getStyleClass().contains("sheet-source");
            if (text(label).startsWith("! 高危操作 改写 report.docx")) hasPrompt = true;
            if (text(label).startsWith("[判定来源]")) hasVerdict = true;
        }
        assertTrue("来源行用独立的样式类（警示色，和主 Agent 自己的确认卡区分）", styled);
        assertTrue("卡片正文是确认门的提示：" + texts(labels), hasPrompt);
        assertTrue("v2 的结构化解释照常渲染（判定来源行）", hasVerdict);
        assertNull("用户还没点，确认门不能返回", allowed.get());
        click("同意");
        child.join(10000);
        assertFalse("用户同意后等待的线程应返回", child.isAlive());
        assertEquals(Boolean.TRUE, allowed.get());
        awaitEmptySheet();
    }

    @Test public void plainPrompt_showsTheSourceLineToo_rejectReturnsReject() throws Exception {
        final GuiConfirmUi ui = new GuiConfirmUi();
        final AtomicReference<ConfirmUi.Decision> decision = new AtomicReference<ConfirmUi.Decision>();
        Thread child = new Thread(() -> decision.set(ui.askBubbled("团队成员:t1/office", null, "! 越界写入 Document → D:/out/x.docx")), "bubble-child");
        child.start();
        List<Labeled> labels = awaitLabel("[来源] 团队成员:t1/office");
        assertTrue(texts(labels).toString(), texts(labels).contains("! 越界写入 Document → D:/out/x.docx"));
        assertFalse("纯文本卡没有结构化解释，不该出现判定来源行", texts(labels).toString().contains("[判定来源]"));
        click("拒绝");
        child.join(10000);
        assertEquals(ConfirmUi.Decision.REJECT, decision.get());
        awaitEmptySheet();
    }

    @Test public void cancelledWaiter_removesItsCard() throws Exception {
        final GuiConfirmUi ui = new GuiConfirmUi();
        final AtomicReference<ConfirmUi.Decision> decision = new AtomicReference<ConfirmUi.Decision>();
        Thread child = new Thread(() -> decision.set(ui.askBubbled("子Agent:c-3/worker", null, "! 高危操作 risky")), "bubble-child");
        child.start();
        awaitLabel("[来源] 子Agent:c-3/worker");
        assertEquals("遮罩 + 卡片", 2, sheetNodes());
        child.interrupt();                       // 子 Agent 被取消 / 会话停止
        child.join(10000);
        assertFalse(child.isAlive());
        assertEquals(ConfirmUi.Decision.REJECT, decision.get());
        awaitEmptySheet();                       // 卡片随即撤掉，不留一张点了也没人接收的卡
    }

    @Test public void queuedBubble_isWithdrawnBeforeItIsShown() throws Exception {
        final LinkedBlockingQueue<ConfirmUi.Decision> first = new LinkedBlockingQueue<ConfirmUi.Decision>();
        fx(() -> { ConfirmSheet.show("第一张卡（主 Agent）", first::offer); return null; });   // 先占住确认卡
        final GuiConfirmUi ui = new GuiConfirmUi();
        final AtomicReference<ConfirmUi.Decision> decision = new AtomicReference<ConfirmUi.Decision>();
        Thread child = new Thread(() -> decision.set(ui.askBubbled("子Agent:c-4/worker", null, "! 高危操作 risky")), "bubble-child");
        child.start();
        Thread.sleep(300);
        assertEquals("有人排队时新卡不显示：宿主里仍只有第一张卡的遮罩与卡片", 2, sheetNodes());
        child.interrupt();                       // 排队中的子 Agent 被取消：它的卡直接出队
        child.join(10000);
        assertEquals(ConfirmUi.Decision.REJECT, decision.get());
        click("拒绝");                           // 处理第一张卡
        assertEquals(ConfirmUi.Decision.REJECT, first.poll(5, TimeUnit.SECONDS));
        awaitEmptySheet();
        Thread.sleep(200);
        assertEquals("被撤回的冒泡卡不该在后面冒出来", 0, sheetNodes());
    }
}
