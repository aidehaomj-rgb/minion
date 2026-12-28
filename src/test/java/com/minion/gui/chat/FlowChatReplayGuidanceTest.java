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
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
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
 * 重启恢复会话的展示投影：运行中补充以直接可读的用户气泡显示（正文默认可见、铺满阅读列、非单行小胶囊），
 * 每个用户补充段的助手回复不被折叠时间轴全部吞掉；模型历史 session.messages 与回执输入保持零修改。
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

    @Test public void replayKeepsAssistantTextsAndReadableGuidanceBubblesWithoutMutatingSessionMessages() throws Exception {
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
        assertEquals("非补充主任务段、引导1段、最终收尾段各自的助手正文都留在顶层可见", 3, visibleReplies.size());
        assertTrue(visibleReplies.get(0).contains("我先查看当前浏览器页签"));
        assertTrue(visibleReplies.get(1).contains("收到，我改用专属标签再试一次"));
        assertTrue("最终总结在顶层未折叠 ReplyBlock 100% 可见", visibleReplies.get(2).contains("已完成登录并核对：新版应用商城在云享的 H2025 入口，最终总结如下。"));
        assertTrue("时间轴文字零丢失", allModelText.indexOf("我先查看当前浏览器页签") >= 0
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
                new javafx.scene.Scene(view, 900, 600);
                view.resize(900, 600);
                for (int pass = 0; pass < 5; pass++) {
                    view.applyCss();
                    view.requestLayout();
                    view.layout();
                }
                for (Node node : blocks(view)) {
                    if (node instanceof FlowChatView.UserRow) rows.add((FlowChatView.UserRow) node);
                    else if (node instanceof ReplyCard) replyCards.add((ReplyCard) node);
                }
            });
            assertEquals("4 条引导补充 + 1 条真实任务输入", 5, rows.size());
            assertEquals("只出现一个普通「你」主任务标签", 1, countNormalUserRows(rows));
            assertEquals("三段助手回复在视图上都有顶层回复卡", 3, replyCards.size());

            List<String> supplementTexts = new ArrayList<String>();
            for (FlowChatView.UserRow row : rows) {
                assertEquals("所有用户行都铺满阅读列", Priority.ALWAYS, HBox.getHgrow(row));
                assertTrue(row.getParent() instanceof HBox);
                HBox parentRow = (HBox) row.getParent();
                assertEquals("包装行对齐与经典 CSS 一致，不出现居中散落小胶囊", Pos.TOP_CENTER, parentRow.getAlignment());
                assertFalse("不再使用胶囊专用收紧包装类", parentRow.getStyleClass().contains("flow-row-supplement"));
                assertFalse("无内联胶囊小字号样式", row.getStyle().contains("-fx-font-size"));
                assertTrue("正文气泡体默认完整可见", row.bodyPane().isVisible() && row.bodyPane().isManaged());
                if (row.isSupplementRow()) {
                    assertEquals("重开旧会话标签统一为补充", "补充", row.tagLabel().getText());
                    assertTrue(row.getStyleClass().contains("flow-user-supplement"));
                    assertFalse(row.getStyleClass().contains("flow-user-answer"));
                    assertNotNull(row.tagLabel().getTooltip());
                    assertFalse("重开旧会话不显示假未读", row.tagLabel().getTooltip().getText().contains("未读"));
                    assertFalse(row.tagLabel().getTooltip().getText().contains("待处理"));
                    supplementTexts.add(row.bodyPane().fullText());
                } else {
                    assertEquals("你", row.tagLabel().getText());
                    assertEquals("帮我登录 H2025 并找到新版应用商城", row.bodyPane().fullText());
                }
            }
            assertTrue(supplementTexts.equals(Arrays.asList("用你的专属标签", "新版应用商城是在云享那里",
                    "http://h2025.hg.cn/，H2025是这个，你搞对了吗", "再确认一下版本号")));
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

    /** 复刻用户截图场景：几十条运行中插话与工具调用交替，重开旧会话不能只剩一屏小胶囊。 */
    @Test public void manySteeringSupplementsReplayAsAlternatingReadableConversation() throws Exception {
        Session session = Session.create(tmp.getRoot().toString(), "fake");
        session.messages.add(Message.user("开始处理网站核对任务"));
        List<String> expectedSupplementTexts = new ArrayList<String>();
        int toolSeq = 0;
        for (int i = 0; i < 32; i++) {
            if (i % 4 == 3) {
                // 模拟用户连续插两句，模型随后统一回应
                String t1 = "连续补充A-" + i + "：顺便核对表格列宽与分页";
                String t2 = "连续补充B-" + i + "：不要把我的原始配置删掉";
                expectedSupplementTexts.add(t1);
                expectedSupplementTexts.add(t2);
                session.messages.add(Message.userSupplement(t1));
                session.messages.add(Message.userSupplement(t2));
            } else {
                String t = "第 " + i + " 条补充：检查第 " + (i + 1) + " 个页面的筛选条件与导出按钮";
                expectedSupplementTexts.add(t);
                session.messages.add(Message.userSupplement(t));
            }
            String id = "tc-" + (++toolSeq);
            session.messages.add(withCalls(Message.assistant("针对第 " + i + " 组补充的回应：我已调整检查逻辑并继续核对。"),
                    call(id, "BrowserAction", "{\"action\":\"ax_snapshot\"}")));
            session.messages.add(Message.toolResult(id, "BrowserAction", "ok snapshot"));
        }
        session.messages.add(Message.assistant("全部 32 组补充已逐项处理完毕，最终核对汇总如下。"));

        SessionController c = new SessionController();
        c.replayHistory(session.messages);
        SessionHandle handle = new SessionHandle(session.id, "test", session, null, c, "长会话", false, null);
        FlowChatView view = new FlowChatView(c.eventList(), handle);
        fx(() -> view.bind(true));
        settle();
        try {
            final List<FlowChatView.UserRow> rows = new ArrayList<FlowChatView.UserRow>();
            final List<ReplyCard> replies = new ArrayList<ReplyCard>();
            fx(() -> {
                for (Node node : blocks(view)) {
                    if (node instanceof FlowChatView.UserRow) rows.add((FlowChatView.UserRow) node);
                    else if (node instanceof ReplyCard) replies.add((ReplyCard) node);
                }
            });
            assertEquals(40, expectedSupplementTexts.size());
            assertEquals("1 条主任务 + 40 个补充气泡（8 轮里各有一对相邻连发）", 41, rows.size());
            assertEquals("前 31 组补充各恢复 1 条可见说明 + 最后一段保留最终总结共 32 条可见回复（修复前同场景只剩 1 条），绝不再只剩 1 条", 32, replies.size());
            List<String> actualTexts = new ArrayList<String>();
            for (FlowChatView.UserRow row : rows) {
                assertTrue(row.bodyPane().isVisible() && row.bodyPane().isManaged());
                if (row.isSupplementRow()) {
                    assertEquals("补充", row.tagLabel().getText());
                    assertEquals(Priority.ALWAYS, HBox.getHgrow(row));
                }
                if (!"你".equals(row.tagLabel().getText())) actualTexts.add(row.bodyPane().fullText());
            }
            assertEquals("32 条补充原文全部直接可见且顺序不变", expectedSupplementTexts, actualTexts);
        } finally {
            fx(() -> view.bind(false));
        }
    }

    @Test public void overHundredReceiptsFallbackWithoutReceiptStaysReadableAndNeverFakeUnread() throws Exception {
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
                assertTrue("130 条引导全部是 supplement UserBlock", u.supplement);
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
                        assertTrue("引导走可读补充气泡", row.isSupplementRow());
                        assertEquals("补充", row.tagLabel().getText());
                        assertTrue("130 条补充正文无需点击直接可见", row.bodyPane().isVisible() && row.bodyPane().isManaged());
                        assertFalse(row.getStyleClass().contains("flow-user-answer"));
                        guidanceRows.add(row);
                    }
                }
            });
            assertEquals(130, guidanceRows.size());
            fx(() -> assertEquals("第 0 条运行中引导原文：http://h2025.hg.cn/ 专属路径", guidanceRows.get(0).bodyPane().fullText()));
            for (int i = 0; i < guidanceRows.size(); i++) {
                final int idx = i;
                final FlowChatView.UserRow r = guidanceRows.get(i);
                fx(() -> assertEquals("第 " + idx + " 条运行中引导原文：http://h2025.hg.cn/ 专属路径", r.bodyPane().fullText()));
            }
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
                assertFalse("回答不走补充气泡分支", answerRow.isSupplementRow());
                assertTrue(answerRow.getStyleClass().contains("flow-user-answer"));
                assertTrue(answerRow.bodyPane().isVisible());
                assertEquals("用户选择了方案B，附带说明：只改配置", answerRow.bodyPane().fullText());

                boolean sideGuideReadable = false;
                for (Node node : nodes) {
                    if (node instanceof FlowChatView.UserRow) {
                        FlowChatView.UserRow r = (FlowChatView.UserRow) node;
                        if (r.isSupplementRow()) {
                            assertEquals("补充", r.tagLabel().getText());
                            assertTrue(r.bodyPane().isVisible());
                            assertEquals("顺便把标签也用上", r.bodyPane().fullText());
                            sideGuideReadable = true;
                        }
                    }
                }
                assertTrue(sideGuideReadable);
            });
        } finally {
            fx(() -> view.bind(false));
        }
    }

    @Test public void runtimeIncrementalDrainsWithSupplementsStayConsistentAndReadableOnScreen() throws Exception {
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
            final FlowChatView.UserRow[] bubble = new FlowChatView.UserRow[1];
            fx(() -> {
                for (Node node : blocks(view)) {
                    if (node instanceof FlowChatView.UserRow && ((FlowChatView.UserRow) node).isSupplementRow())
                        bubble[0] = (FlowChatView.UserRow) node;
                }
                assertNotNull("运行中引导也是正文直接可见的补充气泡", bubble[0]);
                assertEquals("运行中有回执时显示真实已读徽标", "【引导·未读】", bubble[0].tagLabel().getText());
                assertTrue(bubble[0].bodyPane().isVisible());
                assertEquals("运行中插一句", bubble[0].bodyPane().fullText());
            });
            fx(() -> c.onSteeringReceipt(receipt("live-g", "运行中插一句", "read", 11)));
            settle();
            fx(() -> {
                assertEquals("STEERING_UPDATE 原地刷新徽标为已读", "【引导·已读】", bubble[0].tagLabel().getText());
                assertTrue(bubble[0].bodyPane().isVisible());
                assertEquals("运行中插一句", bubble[0].bodyPane().fullText());
                assertNotNull("运行期已读状态可在 tooltip 中解释", bubble[0].tagLabel().getTooltip());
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
        for (FlowChatView.UserRow r : rows) if (!r.isSupplementRow()) n++;
        return n;
    }

    @Test public void consecutiveSupplementRowsUseNormalSpacingWithoutNegativeMargins() throws Exception {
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
                List<Node> rows = blocks(view);
                assertEquals(4, rows.size());
                assertTrue(rows.get(1) instanceof FlowChatView.UserRow && rows.get(2) instanceof FlowChatView.UserRow);
                for (int i = 1; i <= 2; i++) {
                    Node row = rows.get(i);
                    FlowChatView.UserRow u = (FlowChatView.UserRow) row;
                    assertTrue(u.isSupplementRow() && u.bodyPane().isVisible());
                    assertTrue(((HBox) row.getParent()).getStyleClass().contains("flow-row"));
                    assertFalse(((HBox) row.getParent()).getStyleClass().contains("flow-row-supplement"));
                    Insets margin = VBox.getMargin((HBox) row.getParent());
                    assertTrue("不使用负边距挤压相邻行", margin == null || margin.getTop() >= 0.0);
                }
            });
        } finally {
            fx(() -> view.bind(false));
        }
    }
}
