package com.minion.gui.chat;

import com.google.gson.Gson;
import com.minion.core.agent.Session;
import com.minion.core.agent.SteeringReceipt;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import com.minion.gui.session.EventList;
import com.minion.gui.session.EventList.Ev;
import com.minion.gui.session.EventList.Kind;
import com.minion.gui.session.SessionController;
import com.minion.gui.session.SessionHandle;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.event.EventHandler;
import javafx.geometry.Insets;
import javafx.scene.Node;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/**
 * 重启恢复会话的展示投影（对齐主流 agent）：引导不画成整宽「你」主任务气泡，
 * 助手正文不被折叠时间轴藏光；模型历史 {@code session.messages} 与回执输入保持零修改。
 */
public class FlowChatReplayGuidanceTest {
    @BeforeClass public static void startFx() {
        StreamCoalescer.viewIntervalNanos = 0;
        new JFXPanel();
        Platform.setImplicitExit(false);
    }

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static void fx(Runnable action) throws Exception {
        FutureTask<Void> task = new FutureTask<Void>(action, null);
        Platform.runLater(task);
        task.get(30, TimeUnit.SECONDS);
    }

    private static void settle() throws Exception {
        for (int i = 0; i < 4; i++) fx(() -> { });
    }

    @SuppressWarnings("unchecked")
    private static void click(Node node) {
        EventHandler<MouseEvent> handler = (EventHandler<MouseEvent>) node.getOnMouseClicked();
        assertNotNull("节点应可点击", handler);
        handler.handle(new MouseEvent(MouseEvent.MOUSE_CLICKED, 0, 0, 0, 0, MouseButton.PRIMARY, 1,
                false, false, false, false, true, false, false, false, false, false, null));
    }

    private static List<Node> blocks(FlowChatView view) {
        List<Node> out = new ArrayList<Node>();
        for (Node child : view.getChildren())
            if (child instanceof HBox && child.getStyleClass().contains("flow-row") && ((HBox) child).getChildren().size() == 1)
                out.add(((HBox) child).getChildren().get(0));
        return out;
    }

    private static ToolCall call(String id, String name, String args) {
        ToolCall tc = new ToolCall();
        tc.id = id; tc.name = name; tc.arguments = args;
        return tc;
    }

    private static SteeringReceipt receipt(String id, String text, String state, long updatedAt) {
        SteeringReceipt r = new SteeringReceipt();
        r.id = id; r.text = text; r.state = state; r.updatedAt = updatedAt; r.createdAt = updatedAt - 1;
        if ("read".equals(state)) r.readAt = updatedAt;
        return r;
    }

    private static TranscriptModel replayModel(SessionController c, boolean running) {
        TranscriptModel model = new TranscriptModel();
        for (Ev e : c.eventList().snapshot()) model.accept(e);
        model.finishReplay(running);
        model.drain();
        return model;
    }

    @Test public void replayKeepsFinalSummaryVisibleAndGuidanceCompactWithoutMutatingSessionMessages() throws Exception {
        Session session = Session.create(tmp.getRoot().toString(), "fake");
        Message m0 = Message.user("帮我登录 H2025 并找到新版应用商城");
        m0.ts = 1000L;
        Message a1 = Message.assistant("我先查看当前浏览器页签，确认登录入口。");
        a1.reasoningContent = "先看页签结构";
        a1.toolCalls = Collections.singletonList(call("t1", "Read", "{\"path\":\"a.txt\"}"));
        Message guide1 = Message.userSupplement("用你的专属标签"); guide1.steeringId = "g1";
        Message a2 = Message.assistant("收到，我改用专属标签再试一次。");
        a2.toolCalls = Collections.singletonList(call("t2", "Read", "{\"path\":\"b.txt\"}"));
        Message guide2 = Message.userSupplement("新版应用商城是在云享那里"); guide2.steeringId = "g2";
        Message guide3 = Message.userSupplement("http://h2025.hg.cn/，H2025是这个，你搞对了吗"); guide3.steeringId = "g3";
        Message guide4 = Message.userSupplement("再确认一下版本号"); guide4.steeringId = "g4";
        Message finalReply = Message.assistant("已完成登录并核对：新版应用商城在云享的 H2025 入口，最终总结如下。");
        session.messages.addAll(Arrays.asList(m0, a1,
                Message.toolResult("t1", "Read", "目录内容"), guide1, a2,
                Message.toolResult("t2", "Read", "点击结果"), guide2, guide3, guide4, finalReply));

        // g1 持久化状态还是 inserted（进程关掉时没收到响应）；g3 模拟超出 100 条上限后没有回执；g4 持久化成 unread
        List<SteeringReceipt> receipts = new ArrayList<SteeringReceipt>(Arrays.asList(
                receipt("g1", "用你的专属标签", "inserted", 20),
                receipt("g2", "新版应用商城是在云享那里", "read", 30),
                receipt("g4", "再确认一下版本号", "unread", 40)));

        Gson gson = new Gson();
        String messagesBefore = gson.toJson(session.messages);
        String receiptsBefore = gson.toJson(receipts);

        SessionController c = new SessionController();
        c.replayHistory(session.messages, receipts);

        TranscriptModel model = replayModel(c, false);
        List<String> visibleReplies = new ArrayList<String>();
        StringBuilder allModelText = new StringBuilder();
        for (TranscriptModel.Block b : model.blocks()) {
            if (b instanceof TranscriptModel.ReplyBlock) {
                TranscriptModel.ReplyBlock reply = (TranscriptModel.ReplyBlock) b;
                assertTrue("顶层 ReplyBlock 正文非空", reply.text != null && !reply.text.trim().isEmpty());
                visibleReplies.add(reply.text);
                allModelText.append(reply.text).append('\n');
            } else if (b instanceof TranscriptModel.TimelineBlock) {
                TranscriptModel.TimelineBlock t = (TranscriptModel.TimelineBlock) b;
                assertFalse("非运行中重放收尾后时间轴折叠", t.expanded);
                assertTrue("折叠时间轴仍有明确步骤数可展开", t.steps.size() > 0);
                for (TranscriptModel.Step s : t.steps) {
                    if (s instanceof TranscriptModel.TextStep) allModelText.append(((TranscriptModel.TextStep) s).text).append('\n');
                }
            }
        }
        assertTrue("最终总结在顶层未折叠 ReplyBlock 100% 可见", !visibleReplies.isEmpty()
                && visibleReplies.get(visibleReplies.size() - 1).contains("已完成登录并核对：新版应用商城在云享的 H2025 入口，最终总结如下。"));
        assertTrue("中间过程说明保留在可展开时间轴里不丢文字", allModelText.indexOf("我先查看当前浏览器页签") >= 0
                && allModelText.indexOf("收到，我改用专属标签再试一次") >= 0);

        SessionHandle handle = new SessionHandle(session.id, "test", session, null, c, "历史", false, null);
        assertFalse(handle.running);
        FlowChatView view = new FlowChatView(c.eventList(), handle);
        fx(() -> view.bind(true));
        settle();
        try {
            final List<FlowChatView.UserRow> rows = new ArrayList<FlowChatView.UserRow>();
            final List<ReplyCard> replyCards = new ArrayList<ReplyCard>();
            fx(() -> {
                for (Node node : blocks(view)) {
                    if (node instanceof FlowChatView.UserRow) rows.add((FlowChatView.UserRow) node);
                    else if (node instanceof ReplyCard) replyCards.add((ReplyCard) node);
                }
            });
            assertEquals("4 条引导 + 1 条真实任务输入", 5, rows.size());
            assertEquals("只出现一个整宽「你」主任务气泡", 1, countNormalUserRows(rows));
            assertEquals(1, replyCards.size());
            assertTrue("视图顶层回复卡完整保留最终正文",
                    replyCards.get(0).textPane().fullText().contains("最终总结如下"));

            final double[] normalHeight = new double[1];
            final double[] maxCompactHeight = new double[1];
            fx(() -> {
                new javafx.scene.Scene(view, 900, 600);
                view.resize(900, 600);
                for (int pass = 0; pass < 5; pass++) {
                    view.applyCss();
                    view.requestLayout();
                    view.layout();
                }
                FlowChatView.UserRow normal = normalRow(rows);
                normalHeight[0] = normal.prefHeight(800);
                assertTrue("普通用户行铺满阅读列", HBox.getHgrow(normal) == javafx.scene.layout.Priority.ALWAYS
                        && normal.getParent() instanceof HBox);
                maxCompactHeight[0] = 0;
                for (FlowChatView.UserRow row : rows) {
                    if (!row.isCompactGuidance()) continue;
                    assertEquals("引导", row.tagLabel().getText());
                    assertTrue(row.getStyleClass().contains("flow-user-supplement"));
                    assertFalse("胶囊条默认收起正文气泡体", row.bodyPane().isVisible());
                    assertFalse(row.bodyPane().isManaged());
                    assertTrue(row.previewLabel().isVisible());
                    assertFalse("预览超长文本省略号截断不折行", row.previewLabel().isWrapText());
                    assertEquals(javafx.scene.control.OverrunStyle.ELLIPSIS, row.previewLabel().getTextOverrun());
                    assertEquals("引导胶囊不横向拉满整列", javafx.scene.layout.Priority.NEVER,
                            HBox.getHgrow(row));
                    assertTrue("引导胶囊父包装行左对齐", ((HBox) row.getParent()).getAlignment() == javafx.geometry.Pos.CENTER_LEFT);
                    assertNotNull(row.tagLabel().getTooltip());
                    assertFalse("重开旧会话不显示假未读", row.tagLabel().getTooltip().getText().contains("未读"));
                    assertFalse(row.tagLabel().getTooltip().getText().contains("待处理"));
                    maxCompactHeight[0] = Math.max(maxCompactHeight[0], row.prefHeight(800));
                }
            });
            assertTrue("紧凑引导胶囊高度显著小于普通用户气泡（实测 compact=" + maxCompactHeight[0]
                            + ", normal=" + normalHeight[0] + "）",
                    maxCompactHeight[0] > 0 && maxCompactHeight[0] < normalHeight[0] * 0.6 && maxCompactHeight[0] < 45);

            // 展开全部引导：每条原文完整可读、一字不丢
            for (final FlowChatView.UserRow row : rows) {
                if (!row.isCompactGuidance()) continue;
                fx(() -> click(row.headerNode()));
            }
            List<String> expandedTexts = new ArrayList<String>();
            for (final FlowChatView.UserRow row : rows) {
                if (!row.isCompactGuidance()) continue;
                fx(() -> {
                    assertTrue(row.isCompactExpanded());
                    assertTrue(row.bodyPane().isVisible() && row.bodyPane().isManaged());
                    expandedTexts.add(row.bodyPane().fullText());
                });
            }
            for (String original : Arrays.asList("用你的专属标签", "新版应用商城是在云享那里",
                    "http://h2025.hg.cn/，H2025是这个，你搞对了吗", "再确认一下版本号")) {
                assertTrue("展开后能找到引导原文「" + original + "」", expandedTexts.contains(original));
            }
        } finally {
            fx(() -> view.bind(false));
        }
        assertEquals("重放与渲染绝不修改 session.messages 内容与顺序", messagesBefore, gson.toJson(session.messages));
        assertEquals("重放不修改调用方传入的回执列表", receiptsBefore, gson.toJson(receipts));
        assertTrue("回执列表里 g1 原始 state 不被篡改", "inserted".equals(receipts.get(0).state));
    }

    @Test public void replayTurnWithoutSurvivingTopLevelReplyRecoversLastNarrationPerTurn() {
        List<Message> messages = Arrays.asList(
                Message.user("任务一"),
                withCalls(Message.assistant("任务一唯一的一段说明"), call("a1", "Bash", "{}")),
                Message.toolResult("a1", "Bash", "done1"),
                Message.user("任务二"),
                withCalls(Message.assistant("任务二中间说明"), call("b1", "Bash", "{}")),
                Message.toolResult("b1", "Bash", "done2"),
                withCalls(Message.assistant("任务二收尾前说明（随后还有工具调用）"), call("b2", "Bash", "{}")),
                Message.toolResult("b2", "Bash", "done3"));

        SessionController c = new SessionController();
        c.replayHistory(messages);
        TranscriptModel model = replayModel(c, false);

        List<TranscriptModel.ReplyBlock> replies = new ArrayList<TranscriptModel.ReplyBlock>();
        boolean sawFirstTurnIntermediate = false;
        for (TranscriptModel.Block b : model.blocks()) {
            if (b instanceof TranscriptModel.ReplyBlock) {
                replies.add((TranscriptModel.ReplyBlock) b);
            } else if (b instanceof TranscriptModel.TimelineBlock) {
                TranscriptModel.TimelineBlock t = (TranscriptModel.TimelineBlock) b;
                assertFalse(t.expanded);
                assertFalse("还原后不留空时间轴壳", t.steps.isEmpty());
                for (TranscriptModel.Step s : t.steps)
                    if (s instanceof TranscriptModel.TextStep && ((TranscriptModel.TextStep) s).text.indexOf("任务二中间说明") >= 0)
                        sawFirstTurnIntermediate = true;
            }
        }
        assertEquals("每个没有幸存顶层回复的任务轮次都恢复一条可见回复", 2, replies.size());
        assertTrue(replies.get(0).text.contains("任务一唯一的一段说明"));
        assertTrue(replies.get(1).text.contains("任务二收尾前说明"));
        assertTrue(sawFirstTurnIntermediate);
    }

    @Test public void overHundredReceiptsFallbackWithoutReceiptStaysCompactAndNeverFakeUnread() throws Exception {
        Session session = Session.create(tmp.getRoot().toString(), "fake");
        List<SteeringReceipt> lastHundred = new ArrayList<SteeringReceipt>();
        for (int i = 0; i < 130; i++) {
            String text = "第 " + i + " 条运行中引导原文：http://h2025.hg.cn/ 专属路径";
            Message m = Message.userSupplement(text);
            m.steeringId = "s" + i;
            session.messages.add(m);
            if (i >= 30) lastHundred.add(receipt("s" + i, text, i == 30 ? "unread" : "read", 100 + i));
        }
        session.messages.add(Message.assistant("最后回复正文：已处理全部引导。"));

        SessionController c = new SessionController();
        c.replayHistory(session.messages, lastHundred);
        TranscriptModel model = replayModel(c, false);

        int supplementBlocks = 0;
        for (TranscriptModel.Block b : model.blocks()) {
            if (b instanceof TranscriptModel.UserBlock) {
                TranscriptModel.UserBlock u = (TranscriptModel.UserBlock) b;
                assertTrue("130 条引导全部是 supplement UserBlock，不会退化成普通新任务气泡", u.supplement);
                supplementBlocks++;
            }
        }
        assertEquals(130, supplementBlocks);
        assertTrue(c.eventList().steeringReceipt("s30").isRead());

        SessionHandle handle = new SessionHandle(session.id, "test", session, null, c, "百条回执", false, null);
        FlowChatView view = new FlowChatView(c.eventList(), handle);
        fx(() -> view.bind(true));
        settle();
        try {
            final List<FlowChatView.UserRow> guidanceRows = new ArrayList<FlowChatView.UserRow>();
            fx(() -> {
                for (Node node : blocks(view)) {
                    if (node instanceof FlowChatView.UserRow) {
                        FlowChatView.UserRow row = (FlowChatView.UserRow) node;
                        assertTrue("无回执 fallback 的引导也走紧凑胶囊条", row.isCompactGuidance());
                        assertEquals("引导", row.tagLabel().getText());
                        assertFalse(row.getStyleClass().contains("flow-user-answer"));
                        guidanceRows.add(row);
                    }
                }
            });
            assertEquals(130, guidanceRows.size());
            // 第一条是没有 receipt 的 fallback 引导：点击展开原文完整可读
            final FlowChatView.UserRow fallbackRow = guidanceRows.get(0);
            fx(() -> {
                click(fallbackRow.headerNode());
                assertTrue(fallbackRow.bodyPane().isVisible());
            });
            fx(() -> assertEquals("第 0 条运行中引导原文：http://h2025.hg.cn/ 专属路径", fallbackRow.bodyPane().fullText()));
        } finally {
            fx(() -> view.bind(false));
        }
    }

    @Test public void askUserQuestionAnswerPairingIsNotTreatedAsGuidance() throws Exception {
        Message task = Message.user("开始配置");
        Message ask = withCalls(Message.assistant(null),
                call("ask-1", "AskUserQuestion", "{\"question\":\"选哪个方案？\",\"header\":\"方案\",\"options\":[\"方案A\",\"方案B\"]}"));
        Message answerTool = Message.toolResult("ask-1", "AskUserQuestion", "用户选择了方案B，附带说明：只改配置");
        Message guide = Message.userSupplement("顺便把标签也用上");
        guide.steeringId = "g-side";
        List<Message> messages = Arrays.asList(task, ask, answerTool, guide, Message.assistant("已按方案B完成配置。"));

        SessionController c = new SessionController();
        c.replayHistory(messages, Collections.singletonList(receipt("g-side", "顺便把标签也用上", "read", 50)));
        TranscriptModel model = replayModel(c, false);

        boolean paired = false;
        for (int i = 0; i < model.blocks().size(); i++) {
            if (!(model.blocks().get(i) instanceof TranscriptModel.AskBlock)) continue;
            assertTrue(i + 1 < model.blocks().size());
            TranscriptModel.Block next = model.blocks().get(i + 1);
            assertTrue(next instanceof TranscriptModel.UserBlock);
            TranscriptModel.UserBlock u = (TranscriptModel.UserBlock) next;
            assertTrue(u.answer && u.supplement);
            paired = true;
        }
        assertTrue("模型层提问与回答相邻成对", paired);

        Session session = Session.create(tmp.getRoot().toString(), "fake");
        SessionHandle handle = new SessionHandle(session.id, "test", session, null, c, "问答", false, null);
        FlowChatView view = new FlowChatView(c.eventList(), handle);
        fx(() -> view.bind(true));
        settle();
        try {
            fx(() -> {
                List<Node> nodes = blocks(view);
                int answerIndex = -1;
                for (int i = 0; i < nodes.size(); i++) {
                    if (nodes.get(i) instanceof FlowChatView.UserRow
                            && ((FlowChatView.UserRow) nodes.get(i)).tagLabel().getText().equals("你的回答")) answerIndex = i;
                }
                assertTrue("渲染出「你的回答」块", answerIndex > 0);
                assertTrue("提问卡紧邻回答块上方", nodes.get(answerIndex - 1) instanceof FlowChatView.AskRow);
                FlowChatView.UserRow answerRow = (FlowChatView.UserRow) nodes.get(answerIndex);
                assertFalse("回答不走引导胶囊分支", answerRow.isCompactGuidance());
                assertTrue(answerRow.getStyleClass().contains("flow-user-answer"));
                assertTrue(answerRow.bodyPane().isVisible());
                assertEquals("用户选择了方案B，附带说明：只改配置", answerRow.bodyPane().fullText());

                boolean sideGuideCompact = false;
                for (Node node : nodes) {
                    if (node instanceof FlowChatView.UserRow) {
                        FlowChatView.UserRow r = (FlowChatView.UserRow) node;
                        if ("引导".equals(r.tagLabel().getText())) {
                            assertTrue(r.isCompactGuidance());
                            assertTrue(r.previewLabel().getText().contains("顺便把标签也用上"));
                            sideGuideCompact = true;
                        }
                    }
                }
                assertTrue(sideGuideCompact);
            });
        } finally {
            fx(() -> view.bind(false));
        }
    }

    @Test public void runtimeIncrementalDrainsWithSupplementsStayConsistentAndCompactOnScreenToo() throws Exception {
        // 1) 纯模型层：连续 drain 维护镜像列表，逐事件验证 ADD/REMOVE/UPDATE 不越界、不漂移
        final TranscriptModel model = new TranscriptModel();
        final List<TranscriptModel.Block> mirror = new ArrayList<TranscriptModel.Block>();
        List<Ev> live = new ArrayList<Ev>();
        live.add(new Ev(Kind.USER_MESSAGE, "运行中任务", null));
        live.add(new Ev(Kind.CONTENT, "先查一下", null));
        live.add(new Ev(Kind.TOOL_CALL, "Read", "{}", null, "r1"));
        SteeringReceipt r1 = receipt("live-g", "运行中插一句", "unread", 1);
        live.add(new Ev(Kind.USER_SUPPLEMENT, "运行中插一句", r1));
        live.add(new Ev(Kind.TOOL_RESULT, "Read", "ok\n内容", null, "r1"));
        live.add(new Ev(Kind.CONTENT, "中段进度", null));
        live.add(new Ev(Kind.USER_SUPPLEMENT, "第二条引导", null));
        r1.state = "read";
        live.add(new Ev(Kind.STEERING_UPDATE, null, r1));
        live.add(new Ev(Kind.TOOL_CALL, "Grep", "{}", null, "r2"));
        live.add(new Ev(Kind.TOOL_RESULT, "Grep", "ok\n匹配", null, "r2"));
        live.add(new Ev(Kind.CONTENT, "运行时最终总结", null));
        live.add(new Ev(Kind.RESPONSE_END, null, null));
        for (Ev e : live) {
            model.accept(e);
            applyDrain(model.drain(), mirror);
            assertEquals("每次 drain 后镜像块序与模型 blocks 完全一致", model.blocks(), mirror);
        }

        // 2) 视图层：会话正在运行（handle.running=true）时追加引导同样是紧凑胶囊条，回执刷新不打乱展开态
        Session session = Session.create(tmp.getRoot().toString(), "fake");
        SessionController c = new SessionController();
        SessionHandle handle = new SessionHandle(session.id, "test", session, null, c, "运行中", false, null);
        handle.running = true;
        FlowChatView view = new FlowChatView(c.eventList(), handle);
        fx(() -> view.bind(true));
        try {
            fx(() -> {
                c.onUserMessage("运行中任务");
                c.onContent("先查一下");
                c.onToolCall("r1", "Read", new com.google.gson.JsonObject());
                c.onSteeringReceipt(receipt("live-g", "运行中插一句", "unread", 10));
            });
            settle();
            final FlowChatView.UserRow[] chip = new FlowChatView.UserRow[1];
            fx(() -> {
                for (Node node : blocks(view)) {
                    if (node instanceof FlowChatView.UserRow && ((FlowChatView.UserRow) node).isCompactGuidance())
                        chip[0] = (FlowChatView.UserRow) node;
                }
                assertNotNull("运行中引导也画成紧凑胶囊条而不是大蓝泡", chip[0]);
                assertEquals("引导", chip[0].tagLabel().getText());
                click(chip[0].headerNode());
                assertTrue(chip[0].isCompactExpanded());
            });
            fx(() -> c.onSteeringReceipt(receipt("live-g", "运行中插一句", "read", 11)));
            settle();
            fx(() -> {
                assertTrue("STEERING_UPDATE 原地刷新不折叠已展开的胶囊", chip[0].isCompactExpanded());
                assertTrue(chip[0].bodyPane().isVisible());
                assertEquals("运行中插一句", chip[0].bodyPane().fullText());
            });
        } finally {
            fx(() -> view.bind(false));
        }
    }

    private static void applyDrain(List<TranscriptModel.Change> changes, List<TranscriptModel.Block> mirror) {
        for (TranscriptModel.Change change : changes) {
            switch (change.type) {
                case ADD:
                    assertFalse(mirror.contains(change.block));
                    mirror.add(change.block);
                    break;
                case REMOVE:
                    assertTrue("REMOVE 的块必须在当前镜像中，不越界", mirror.remove(change.block));
                    break;
                case UPDATE:
                    assertTrue("UPDATE 的块必须在当前镜像中", mirror.contains(change.block));
                    break;
                default:
                    fail("未知变更类型 " + change.type);
            }
        }
    }

    private static Message withCalls(Message m, ToolCall... calls) {
        m.toolCalls = Arrays.asList(calls);
        return m;
    }

    private static long countNormalUserRows(List<FlowChatView.UserRow> rows) {
        long n = 0;
        for (FlowChatView.UserRow r : rows) if (!r.isCompactGuidance()) n++;
        return n;
    }

    private static FlowChatView.UserRow normalRow(List<FlowChatView.UserRow> rows) {
        for (FlowChatView.UserRow r : rows) if (!r.isCompactGuidance()) return r;
        throw new AssertionError("缺少普通用户行");
    }

    /** 相邻引导胶囊包装行的上外边距收紧为 -8px，组与组之间保持默认行距 */
    @Test public void consecutiveGuidanceChipsTightenVerticalGapsInView() throws Exception {
        EventList events = new EventList();
        FlowChatView view = new FlowChatView(events, null);
        fx(() -> view.bind(true));
        try {
            fx(() -> {
                events.add(new Ev(Kind.USER_MESSAGE, "主任务", null));
                events.add(new Ev(Kind.USER_SUPPLEMENT, "引导A", null));
                events.add(new Ev(Kind.USER_SUPPLEMENT, "引导B", null));
                events.add(new Ev(Kind.CONTENT, "回答正文", null));
                events.add(new Ev(Kind.RESPONSE_END, null, null));
            });
            settle();
            fx(() -> {
                List<Node> children = view.getChildren();
                int firstGuidance = -1, secondGuidance = -1;
                for (int i = 0; i < children.size(); i++) {
                    Node n = children.get(i);
                    if (n instanceof HBox && n.getStyleClass().contains("flow-row-supplement")) {
                        if (firstGuidance < 0) firstGuidance = i;
                        else if (secondGuidance < 0) secondGuidance = i;
                    }
                }
                assertTrue(firstGuidance > 0 && secondGuidance == firstGuidance + 1);
                Insets firstMargin = VBox.getMargin(children.get(firstGuidance));
                Insets secondMargin = VBox.getMargin(children.get(secondGuidance));
                assertTrue(firstMargin == null || firstMargin.getTop() == 0.0);
                assertNotNull(secondMargin);
                assertEquals(-8.0, secondMargin.getTop(), 0.001);
                assertEquals(0.0, VBox.getMargin(children.get(secondGuidance + 1)) == null
                        ? 0.0 : VBox.getMargin(children.get(secondGuidance + 1)).getTop(), 0.001);
            });
        } finally {
            fx(() -> view.bind(false));
        }
    }
}
