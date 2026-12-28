package com.minion.gui.chat;

import com.google.gson.JsonParser;
import com.minion.core.agent.Session;
import com.minion.core.agent.SteeringReceipt;
import com.minion.core.config.Config;
import com.minion.core.llm.Message;
import com.minion.core.tools.ToolResult;
import com.minion.gui.session.EventList;
import com.minion.gui.session.EventList.Ev;
import com.minion.gui.session.EventList.Kind;
import com.minion.gui.session.SessionController;
import com.minion.gui.session.SessionHandle;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.event.EventHandler;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;
import static org.junit.Assert.assertFalse;

/**
 * 新对话界面的界面冒烟（路线图 T01/T05/T06 骨架）：回放一段事件后块序、折叠、富文本切换与分页正确。
 * 块序判定本身由 TranscriptModelTest 锁定，这里只验证模型 → 节点的渲染。
 */
public class FlowChatViewFxTest {
    @BeforeClass public static void startFx() { StreamCoalescer.viewIntervalNanos = 0; new JFXPanel(); Platform.setImplicitExit(false); }

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static void fx(Runnable action) throws Exception {
        FutureTask<Void> task = new FutureTask<Void>(action, null);
        Platform.runLater(task);
        task.get(30, TimeUnit.SECONDS);
    }

    /** 顶层块（每行一个） */
    private static List<Node> blocks(FlowChatView view) {
        List<Node> out = new ArrayList<Node>();
        for (Node child : view.getChildren()) {
            if (child instanceof HBox && child.getStyleClass().contains("flow-row") && ((HBox) child).getChildren().size() == 1)
                out.add(((HBox) child).getChildren().get(0));
        }
        return out;
    }

    private static com.google.gson.JsonObject args(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }

    private static Node styled(Node root, String styleClass) {
        for (Node node : root.lookupAll("." + styleClass)) return node;
        fail("找不到 ." + styleClass);
        return null;
    }

    @SuppressWarnings("unchecked")
    private static void click(Node node) {
        EventHandler<MouseEvent> handler = (EventHandler<MouseEvent>) node.getOnMouseClicked();
        assertNotNull("节点应可点击", handler);
        handler.handle(new MouseEvent(MouseEvent.MOUSE_CLICKED, 0, 0, 0, 0, javafx.scene.input.MouseButton.PRIMARY, 1,
                false, false, false, false, true, false, false, false, false, false, null));
    }

    private static Button historyButton(FlowChatView view, String id) {
        for (Node node : view.getChildren().get(0).lookupAll(".button"))
            if (id.equals(node.getId())) return (Button) node;
        fail("找不到历史按钮 " + id);
        return null;
    }

    @Test public void replayRendersUserTimelineRichReplyAndDeliverableInOrder() throws Exception {
        SessionController c = new SessionController();
        c.onUserMessage("整理目录");
        c.onThinking("先看一下结构");
        c.onToolCall("r1", "Read", args("{\"path\":\"a.txt\"}"));
        c.onToolResult("r1", "Read", ToolResult.success("文件内容"));
        c.onContent("## 结论\n\n已整理 3 个文件。\n\n- A\n- B\n");
        c.onResponseEnd();
        java.nio.file.Path docx = tmp.newFile("报告.docx").toPath();
        c.onArtifactCreated(docx.toAbsolutePath().toString());
        final String[] previewed = new String[1];
        FlowChatView view = new FlowChatView(c.eventList(), null);
        view.setFileLinkHandler(href -> { }, href -> null);
        view.setDeliverableActions(path -> previewed[0] = path, null, null);
        fx(() -> view.bind(true));

        fx(() -> {
            List<Node> blocks = blocks(view);
            assertEquals("用户 → 执行时间轴 → 最终回复 → 交付物", 4, blocks.size());
            FlowChatView.UserRow user = (FlowChatView.UserRow) blocks.get(0);
            assertEquals("你", user.tagLabel().getText());

            TimelineCard timeline = (TimelineCard) blocks.get(1);
            assertFalse("最终回复定稿后时间轴折叠", timeline.isExpanded());
            assertTrue(TimelineCard.summaryText(timeline.block(), false).contains("1 步工具"));

            ReplyCard reply = (ReplyCard) blocks.get(2);
            assertTrue("带标题与列表的回复定稿后切富视图", reply.isRichShown());
            assertNotNull(reply.lookup(".md-heading"));
            assertEquals(1, reply.lookupAll(".md-list").size());
            assertFalse("富视图下不再显示文本区", reply.textPane().isVisible());

            Node deliverables = blocks.get(3);
            assertTrue(deliverables instanceof FlowChatView.DeliverableRow);
            assertEquals(1, deliverables.lookupAll(".flow-deliverable").size());
            assertEquals("DOCX", ((javafx.scene.control.Label) deliverables.lookup(".flow-badge")).getText());
            assertNotNull(button(deliverables, "外部打开"));
            assertNotNull(button(deliverables, "定位文件夹"));
            assertEquals("没有核验证据时不显示盾牌", 0, deliverables.lookupAll(".flow-deliverable-shield").size());
            button(deliverables, "右侧预览").fire();
            assertEquals("预览按钮把文件的绝对路径交给主窗口", docx.toAbsolutePath().normalize().toString(), previewed[0]);
        });
    }

    private static Button button(Node root, String text) {
        for (Node node : root.lookupAll(".button"))
            if (node instanceof Button && text.equals(((Button) node).getText())) return (Button) node;
        fail("找不到按钮 " + text);
        return null;
    }

    @Test public void aStreamingReplyStaysPlainTextUntilFinalizedThenTurnsRichAndCanShowTheSource() throws Exception {
        EventList events = new EventList();
        FlowChatView view = new FlowChatView(events, null);
        fx(() -> view.bind(true));
        fx(() -> {
            events.add(new Ev(Kind.USER_MESSAGE, "问", null));
            events.add(new Ev(Kind.CONTENT, "## 标题\n", null));
            events.add(new Ev(Kind.CONTENT, "正文。\n", null));
        });
        fx(() -> {
            ReplyCard reply = (ReplyCard) blocks(view).get(1);
            assertFalse("流式阶段保持文本区", reply.isRichShown());
            assertTrue(reply.textPane().fullText().contains("## 标题"));
            assertTrue(reply.textPane().isVisible());
            assertFalse(reply.toggle().isVisible());
        });
        fx(() -> events.add(new Ev(Kind.RESPONSE_END, null, null)));
        fx(() -> {
            ReplyCard reply = (ReplyCard) blocks(view).get(1);
            assertTrue("定稿后切富视图", reply.isRichShown());
            assertNotNull(reply.lookup(".md-heading"));
            assertFalse("富视图下不再显示文本区", reply.textPane().isVisible());
            assertTrue(reply.toggle().isVisible());
            assertEquals("原文", reply.toggle().getText());
            reply.toggle().fire();   // 切到可选中的原文
            assertFalse(reply.isRichShown());
            assertTrue(reply.textPane().isVisible());
            assertTrue(reply.textPane().fullText().contains("## 标题"));
            assertEquals("排版", reply.toggle().getText());
            reply.toggle().fire();
            assertTrue(reply.isRichShown());
            reply.selectCopy().fire();
            assertFalse("选择复制会切到可拖选文本", reply.isRichShown());
            assertTrue(reply.textPane().isVisible());
        });
        fx(() -> {
            ReplyCard reply = (ReplyCard) blocks(view).get(1);
            assertTrue(reply.textPane().contentArea().getSelection().getLength() > 0);
        });
    }

    /** 纯段落回答保持可选中，不出现切换按钮 */
    @Test public void aPlainReplyStaysSelectable() throws Exception {
        EventList events = new EventList();
        FlowChatView view = new FlowChatView(events, null);
        fx(() -> view.bind(true));
        fx(() -> {
            events.add(new Ev(Kind.USER_MESSAGE, "问", null));
            events.add(new Ev(Kind.CONTENT, "已完成，共 3 个文件。", null));
            events.add(new Ev(Kind.RESPONSE_END, null, null));
        });
        fx(() -> {
            ReplyCard reply = (ReplyCard) blocks(view).get(1);
            assertFalse(reply.isRichShown());
            assertFalse(reply.toggle().isVisible());
            assertFalse(reply.toggle().isManaged());
            assertTrue("纯文本回答保持可拖选的文本区", reply.textPane().isVisible());
            assertFalse(reply.textPane().contentArea().isEditable());
        });
    }

    @Test public void theTimelineExpandsOnHeaderClickAndListsEveryStep() throws Exception {
        SessionController c = new SessionController();
        c.onUserMessage("核对");
        c.onThinking("想一想");
        c.onToolCall("r1", "Read", args("{}"));
        c.onToolResult("r1", "Read", ToolResult.success("内容"));
        c.onContent("完成。");
        c.onResponseEnd();
        FlowChatView view = new FlowChatView(c.eventList(), null);
        fx(() -> view.bind(true));
        fx(() -> {
            TimelineCard timeline = (TimelineCard) blocks(view).get(1);
            assertFalse(timeline.isExpanded());
            click(styled(timeline, "flow-timeline-header"));
            assertTrue(timeline.isExpanded());
            assertEquals("思考 + 工具调用各一步", 2, timeline.stepNodes().size());
            click(styled(timeline, "flow-timeline-header"));
            assertFalse(timeline.isExpanded());
        });
    }

    @Test public void kernelControlMessagesRenderAsHintsNotAsUserInput() throws Exception {
        EventList events = new EventList();
        FlowChatView view = new FlowChatView(events, null);
        fx(() -> view.bind(true));
        fx(() -> events.add(new Ev(Kind.USER_MESSAGE, "[技能激活] 目录整理", null, null, null, 1L, true)));
        fx(() -> {
            FlowChatView.UserRow row = (FlowChatView.UserRow) blocks(view).get(0);
            assertEquals("系统提示", row.tagLabel().getText());
        });
    }

    @Test public void reopenedIdleSteeringOmittedFromBubblesWithSummaryOnly() throws Exception {
        Session session = Session.create(tmp.getRoot().toString(), "fake");
        Message oldSteering = Message.userSupplement("旧对话里的引导正文");
        oldSteering.steeringId = "old-guide";
        session.messages.add(oldSteering);
        session.messages.add(Message.user("这才是正常新任务"));
        SteeringReceipt receipt = new SteeringReceipt();
        receipt.id = "old-guide";
        receipt.text = "节选";
        receipt.state = "read";
        receipt.revision = 2L;
        SessionController controller = new SessionController();
        controller.replayHistory(session.messages, java.util.Collections.singletonList(receipt));
        SessionHandle handle = new SessionHandle(session.id, "test", session, null,
                controller, "旧对话", false, null);
        FlowChatView view = new FlowChatView(controller.eventList(), handle);
        fx(() -> view.bind(true));
        fx(() -> {
            List<Node> rendered = blocks(view);
            assertEquals("只剩一条精简说明和一个正常用户气泡", 2, rendered.size());
            assertTrue(rendered.get(0) instanceof FlowChatView.SystemRow);
            assertTrue(rendered.get(1) instanceof FlowChatView.UserRow);
            FlowChatView.UserRow user = (FlowChatView.UserRow) rendered.get(1);
            assertFalse(user.isSupplementRow());
            assertEquals("你", user.tagLabel().getText());
            assertEquals("这才是正常新任务", user.bodyPane().fullText());
            assertTrue(user.bodyPane().isVisible());
        });
    }

    @Test public void longSessionsArePagedAndOlderHistoryCanBeLoaded() throws Exception {
        EventList events = new EventList();
        for (int i = 0; i < 400; i++) events.add(new Ev(Kind.USER_MESSAGE, "消息 " + i, null));
        FlowChatView view = new FlowChatView(events, null);
        fx(() -> view.bind(true));
        fx(() -> {
            assertEquals(FlowChatView.HISTORY_PAGE_SIZE, blocks(view).size());
            FlowChatView.UserRow last = (FlowChatView.UserRow) blocks(view).get(blocks(view).size() - 1);
            assertTrue(textOf(last).contains("消息 399"));
            Button older = historyButton(view, "history-older");
            assertFalse(older.isDisabled());
            older.fire();
            assertEquals(FlowChatView.HISTORY_PAGE_SIZE, blocks(view).size());
            assertTrue("翻到更早一页", textOf((VBox) blocks(view).get(0)).contains("消息 100"));
        });
    }

    private static String textOf(VBox row) {
        for (Node node : row.getChildren()) if (node instanceof MessageTextPane) return ((MessageTextPane) node).fullText();
        return "";
    }

    @Test public void theModeSwitchSelectsTheRightView() throws Exception {
        Config defaults = Config.load(tmp.newFolder("default").toPath());
        assertTrue("默认是新对话界面", TranscriptView.isFlow(defaults));
        assertEquals("flow", defaults.chatMode());
        assertEquals(880, defaults.readerMaxWidth());
        assertTrue("旧 880 配置默认走自适应，不锁死阅读列", defaults.readerAdaptive());

        java.nio.file.Path classic = tmp.newFolder("classic").toPath();
        Files.write(classic.resolve("config.properties"), "ui.chat.mode=classic\nui.reader.maxWidth=0\n".getBytes(StandardCharsets.UTF_8));
        Config old = Config.load(classic);
        assertFalse(TranscriptView.isFlow(old));
        assertEquals("铺满", 0, old.readerMaxWidth());

        java.nio.file.Path broken = tmp.newFolder("broken").toPath();
        Files.write(broken.resolve("config.properties"), "ui.reader.maxWidth=abc\n".getBytes(StandardCharsets.UTF_8));
        assertEquals("非法值回默认", 880, Config.load(broken).readerMaxWidth());

        assertTrue(new ChatView(new EventList(), null) instanceof TranscriptView);
        assertTrue(new FlowChatView(new EventList(), null) instanceof TranscriptView);
    }

    @Test public void theReadingColumnNeverExceedsTheConfiguredWidth() {
        assertEquals(880, FlowChatView.columnWidth(1200, 880), 0.001);
        assertEquals(600, FlowChatView.columnWidth(600, 880), 0.001);
        assertEquals(2000, FlowChatView.columnWidth(2000, 0), 0.001);
        assertEquals("过窄时保留最小可读宽度", 240, FlowChatView.columnWidth(100, 880), 0.001);
        assertEquals("自适应宽窗口使用对话区宽度", 1344,
                FlowChatView.columnWidth(1400, 880, true), 0.001);
        assertEquals("自适应超宽屏不再封顶", 2112,
                FlowChatView.columnWidth(2200, 880, true), 0.001);
        // 2026-12-14（用户：内网 1920 宽屏幕左右留空太多）：1920 宽窗口的阅读列不再停在 1100
        assertEquals("1920 宽窗口的阅读列铺到对话区", 1466.88,
                FlowChatView.columnWidth(1528, 880, true), 0.001);
    }
}
