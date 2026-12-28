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
import javafx.scene.Node;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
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
 * 重开旧会话的回放投影（对齐 Claude Code 普通视图过滤 isMeta/isVisibleInTranscriptOnly、ZCode model-only）：
 * 正常「用户↔Minion」对话直接可读；运行中引导不逐条刷屏，连续一串只在原位留一条精简说明；
 * 运行中实时引导反馈照常显示；session.messages（模型上下文）与回执列表零修改。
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

    private static Message withCall(Message m, String id) {
        m.toolCalls = Collections.singletonList(call(id, "BrowserAction", "{\"action\":\"ax_snapshot\"}"));
        return m;
    }

    private static SteeringReceipt receipt(String id, String text, String state, long updatedAt) {
        SteeringReceipt r = new SteeringReceipt();
        r.id = id; r.text = text; r.state = state; r.updatedAt = updatedAt; r.createdAt = updatedAt - 1;
        if ("read".equals(state)) r.readAt = updatedAt;
        return r;
    }

    @Test public void replayShowsCleanAlternatingDialogueWithCoalescedSteeringSummary() throws Exception {
        Session session = Session.create(tmp.getRoot().toString(), "fake");
        session.messages.add(Message.user("任务A"));
        Message g1 = Message.userSupplement("补充A1"); g1.steeringId = "g1";
        Message g2 = Message.userSupplement("补充A2"); g2.steeringId = "g2";
        session.messages.add(g1);
        session.messages.add(g2);
        session.messages.add(Message.assistant("答复A：已完成第一部分。"));
        session.messages.add(Message.user("任务B"));
        session.messages.add(Message.userSupplement("补充B1无回执"));
        session.messages.add(Message.assistant("答复B：已完成第二部分。"));

        List<SteeringReceipt> receipts = Arrays.asList(
                receipt("g1", "补充A1", "inserted", 20),
                receipt("g2", "补充A2", "unread", 30));
        Gson gson = new Gson();
        String beforeMsgs = gson.toJson(session.messages);
        String beforeReceipts = gson.toJson(receipts);

        SessionController c = new SessionController();
        c.replayHistory(session.messages, receipts);

        List<EventList.Ev> evs = c.eventList().snapshot();
        assertEquals(8, evs.size());
        assertEquals(Kind.USER_MESSAGE, evs.get(0).kind);
        assertEquals(Kind.SYSTEM, evs.get(1).kind);
        assertEquals(Kind.CONTENT, evs.get(2).kind);
        assertEquals(Kind.RESPONSE_END, evs.get(3).kind);
        assertEquals(Kind.USER_MESSAGE, evs.get(4).kind);
        assertEquals(Kind.SYSTEM, evs.get(5).kind);
        assertEquals(Kind.CONTENT, evs.get(6).kind);
        assertEquals(Kind.RESPONSE_END, evs.get(7).kind);

        SessionHandle handle = new SessionHandle(session.id, "test", session, null, c, "历史", false, null);
        FlowChatView view = new FlowChatView(c.eventList(), handle);
        fx(() -> view.bind(true));
        settle();
        try {
            final List<Node> rendered = new ArrayList<Node>();
            fx(() -> rendered.addAll(blocks(view)));
            assertEquals("重开后只渲染 2 个正常用户气泡、2 个助手回复卡与 2 条精简说明", 6, rendered.size());
            assertTrue(rendered.get(0) instanceof FlowChatView.UserRow);
            assertTrue(rendered.get(1) instanceof FlowChatView.SystemRow);
            assertTrue(rendered.get(2) instanceof ReplyCard);
            assertTrue(rendered.get(3) instanceof FlowChatView.UserRow);
            assertTrue(rendered.get(4) instanceof FlowChatView.SystemRow);
            assertTrue(rendered.get(5) instanceof ReplyCard);

            FlowChatView.UserRow u1 = (FlowChatView.UserRow) rendered.get(0);
            FlowChatView.UserRow u2 = (FlowChatView.UserRow) rendered.get(3);
            assertEquals("你", u1.tagLabel().getText());
            assertEquals("任务A", u1.bodyPane().fullText());
            assertEquals("你", u2.tagLabel().getText());
            assertEquals("任务B", u2.bodyPane().fullText());
            assertEquals("答复A：已完成第一部分。", ((ReplyCard) rendered.get(2)).textPane().fullText());
            assertEquals("答复B：已完成第二部分。", ((ReplyCard) rendered.get(5)).textPane().fullText());
        } finally {
            fx(() -> view.bind(false));
        }
        assertEquals("回放渲染绝不修改 session.messages（引导原文仍在模型上下文）", beforeMsgs, gson.toJson(session.messages));
        assertEquals("回放渲染绝不修改调用方回执", beforeReceipts, gson.toJson(receipts));
    }

    /** 复刻用户截图场景：多轮正常对话中间穿插 40 条运行中引导，重开后只剩 5 轮干净的一问一答与每轮最终答复。 */
    @Test public void manySteeringAcrossFiveTurnsReopensAsFiveCleanQnAPairs() throws Exception {
        Session session = Session.create(tmp.getRoot().toString(), "fake");
        List<SteeringReceipt> receipts = new ArrayList<SteeringReceipt>();
        String[] steerWords = {"跟之前的chrome不一样", "109是找不到工作区吗", "页面是一片空白你检查一下", "不要用无头模式"};
        int steerIdx = 0;
        for (int turn = 0; turn < 5; turn++) {
            session.messages.add(Message.user("第 " + turn + " 个正常任务"));
            String tool1 = "tool-a-" + turn;
            session.messages.add(withCall(Message.assistant("先查一下当前页面结构。"), tool1));
            session.messages.add(Message.toolResult(tool1, "BrowserAction", "ok tree"));

            // 每轮中间插 8 条运行中引导（混合 supplement 标志与仅靠 steeringId 命中的存储形态），拆成两小串
            for (int half = 0; half < 2; half++) {
                for (int k = 0; k < 4; k++) {
                    String text = steerWords[steerIdx % steerWords.length] + "-编号" + (steerIdx++);
                    if (steerIdx % 3 == 0) {
                        Message u = Message.user(text); // 兼容 supplement=false 但有 steeringId 的历史记录
                        u.steeringId = "sg" + steerIdx;
                        session.messages.add(u);
                        receipts.add(receipt(u.steeringId, text, "unread", 100 + steerIdx));
                    } else {
                        Message u = Message.userSupplement(text);
                        u.steeringId = "sg" + steerIdx;
                        session.messages.add(u);
                        receipts.add(receipt(u.steeringId, text, "read", 100 + steerIdx));
                    }
                }
                String tool = "tool-mid-" + turn + "-" + half;
                session.messages.add(withCall(Message.assistant("根据你的补充调整做法。"), tool));
                session.messages.add(Message.toolResult(tool, "BrowserAction", "ok adjusted"));
            }
            // 正常插入的回合最终答复（无工具调用）
            session.messages.add(Message.assistant("第 " + turn + " 轮最终答复：任务已全部完成。"));
        }
        assertEquals(40, steerIdx);
        Gson gson = new Gson();
        String beforeMsgs = gson.toJson(session.messages);

        SessionController c = new SessionController();
        c.replayHistory(session.messages, receipts);
        SessionHandle handle = new SessionHandle(session.id, "test", session, null, c, "长会话", false, null);
        FlowChatView view = new FlowChatView(c.eventList(), handle);
        fx(() -> view.bind(true));
        settle();
        try {
            final List<Node> rendered = new ArrayList<Node>();
            fx(() -> rendered.addAll(blocks(view)));
            List<String> userTexts = new ArrayList<String>();
            List<String> replyTexts = new ArrayList<String>();
            int summaryBars = 0;
            for (Node n : rendered) {
                assertFalse("历史回放不再产生 supplement 引导气泡", n instanceof FlowChatView.UserRow && ((FlowChatView.UserRow) n).isSupplementRow());
                if (n instanceof FlowChatView.UserRow) {
                    FlowChatView.UserRow u = (FlowChatView.UserRow) n;
                    assertEquals("你", u.tagLabel().getText());
                    assertTrue(u.bodyPane().isVisible() && u.bodyPane().isManaged());
                    userTexts.add(u.bodyPane().fullText());
                } else if (n instanceof ReplyCard) {
                    replyTexts.add(((ReplyCard) n).textPane().fullText());
                } else if (n instanceof FlowChatView.SystemRow) {
                    summaryBars++;
                }
            }
            assertEquals("只有 5 个正常用户任务气泡", 5, userTexts.size());
            for (int i = 0; i < 5; i++) assertEquals("第 " + i + " 个正常任务", userTexts.get(i));
            assertEquals("5 轮最终答复全部在顶层可见（不丢总结）", 5, replyTexts.size());
            for (int i = 0; i < 5; i++) assertTrue(replyTexts.get(i).contains("第 " + i + " 轮最终答复：任务已全部完成。"));
            // 每轮 2 小串引导之间夹了一个助手工具说明，原位灰字说明最多 10 条，且内容里绝不含引导原文
            assertTrue("精简说明条数量远小于 40 条引导（实测 " + summaryBars + "）", summaryBars >= 5 && summaryBars <= 10);
            // 严格顺序校验：第 i 个用户气泡之后、第 i+1 个用户气泡之前必须恰好有第 i 轮最终答复卡
            int cursor = 0;
            for (int i = 0; i < 5; i++) {
                int userPos = -1, replyPos = -1;
                for (int j = cursor; j < rendered.size(); j++) {
                    Node n = rendered.get(j);
                    if (userPos < 0 && n instanceof FlowChatView.UserRow) userPos = j;
                    else if (userPos >= 0 && n instanceof ReplyCard) { replyPos = j; break; }
                }
                assertTrue(userPos >= 0 && replyPos > userPos);
                assertEquals("第 " + i + " 个正常任务", ((FlowChatView.UserRow) rendered.get(userPos)).bodyPane().fullText());
                assertTrue(((ReplyCard) rendered.get(replyPos)).textPane().fullText().contains("第 " + i + " 轮最终答复"));
                cursor = replyPos + 1;
            }
        } finally {
            fx(() -> view.bind(false));
        }
        assertEquals("40 条引导原话完整留在 session.messages 模型上下文里，一字未删", beforeMsgs, gson.toJson(session.messages));
    }

    @Test public void askUserQuestionAnswerPairingStillVisibleWhileSteeringHidden() throws Exception {
        Message task = Message.user("开始配置");
        Message ask = withCall(Message.assistant(null), "ask-1");
        ask.toolCalls.get(0).name = "AskUserQuestion";
        ask.toolCalls.get(0).arguments = "{\"question\":\"选哪个方案？\",\"header\":\"方案\",\"options\":[\"方案A\",\"方案B\"]}";
        Message answerTool = Message.toolResult("ask-1", "AskUserQuestion", "用户选择了方案B，附带说明：只改配置");
        Message guide = Message.userSupplement("顺便把标签也用上"); guide.steeringId = "g-side";
        List<Message> messages = Arrays.asList(task, ask, answerTool, guide, Message.assistant("已按方案B完成配置。"));

        SessionController c = new SessionController();
        c.replayHistory(messages, Collections.singletonList(receipt("g-side", "顺便把标签也用上", "read", 50)));

        Session session = Session.create(tmp.getRoot().toString(), "fake");
        SessionHandle handle = new SessionHandle(session.id, "test", session, null, c, "问答", false, null);
        FlowChatView view = new FlowChatView(c.eventList(), handle);
        fx(() -> view.bind(true));
        settle();
        try {
            fx(() -> {
                List<Node> nodes = blocks(view);
                int answerIndex = -1, guideBubbles = 0;
                for (int i = 0; i < nodes.size(); i++) {
                    Node n = nodes.get(i);
                    if (n instanceof FlowChatView.UserRow) {
                        FlowChatView.UserRow r = (FlowChatView.UserRow) n;
                        if (r.tagLabel().getText().equals("你的回答")) answerIndex = i;
                        if (r.isSupplementRow()) guideBubbles++;
                        assertFalse("引导原文不出现在任何用户气泡里", "顺便把标签也用上".equals(r.bodyPane().fullText()));
                    }
                }
                assertEquals(0, guideBubbles);
                assertTrue(answerIndex > 0);
                assertTrue(nodes.get(answerIndex - 1) instanceof FlowChatView.AskRow);
                assertEquals("用户选择了方案B，附带说明：只改配置", ((FlowChatView.UserRow) nodes.get(answerIndex)).bodyPane().fullText());
            });
        } finally {
            fx(() -> view.bind(false));
        }
    }

    @Test public void liveRuntimeSteeringStillShowsBadgeAndReadableBody() throws Exception {
        Session session = Session.create(tmp.getRoot().toString(), "fake");
        SessionController c = new SessionController();
        SessionHandle handle = new SessionHandle(session.id, "test", session, null, c, "运行中", false, null);
        handle.running = true;
        FlowChatView view = new FlowChatView(c.eventList(), handle);
        fx(() -> view.bind(true));
        try {
            fx(() -> c.onSteeringReceipt(receipt("live-g", "运行中插一句", "unread", 10)));
            settle();
            final FlowChatView.UserRow[] row = new FlowChatView.UserRow[1];
            fx(() -> {
                for (Node node : blocks(view)) {
                    if (node instanceof FlowChatView.UserRow && ((FlowChatView.UserRow) node).isSupplementRow())
                        row[0] = (FlowChatView.UserRow) node;
                }
                assertNotNull("运行中实时引导仍有行反馈", row[0]);
                assertEquals("【引导·未读】", row[0].tagLabel().getText());
                assertTrue(row[0].bodyPane().isVisible());
                assertEquals("运行中插一句", row[0].bodyPane().fullText());
                assertEquals(Priority.ALWAYS, HBox.getHgrow(row[0]));
            });
            fx(() -> c.onSteeringReceipt(receipt("live-g", "运行中插一句", "read", 11)));
            settle();
            fx(() -> {
                assertEquals("【引导·已读】", row[0].tagLabel().getText());
                assertEquals("运行中插一句", row[0].bodyPane().fullText());
            });
        } finally {
            fx(() -> view.bind(false));
        }
    }

    @Test public void normalUserWithUnmatchedSteeringIdAndUninsertedPendingReceiptHandledCleanly() throws Exception {
        Session session = Session.create(tmp.getRoot().toString(), "fake");
        Message normal = Message.user("带旧 steeringId 但无匹配回执的正常用户消息");
        normal.steeringId = "no-such-receipt";
        session.messages.add(normal);
        session.messages.add(Message.assistant("正常回答"));
        List<SteeringReceipt> receipts = new ArrayList<SteeringReceipt>();
        receipts.add(receipt("never-inserted", "未插入过的排队草稿", "unread", 99));

        SessionController c = new SessionController();
        c.replayHistory(session.messages, receipts);
        for (Ev e : c.eventList().snapshot()) {
            if (e.kind == Kind.USER_SUPPLEMENT) fail("未插入的排队草稿不得在回放末尾冒充用户气泡");
            assertFalse(e.text != null && e.text.contains("未插入过的排队草稿"));
        }

        SessionHandle handle = new SessionHandle(session.id, "test", session, null, c, "草稿", false, null);
        FlowChatView view = new FlowChatView(c.eventList(), handle);
        fx(() -> view.bind(true));
        settle();
        try {
            final List<FlowChatView.UserRow> users = new ArrayList<FlowChatView.UserRow>();
            fx(() -> {
                for (Node n : blocks(view)) if (n instanceof FlowChatView.UserRow) users.add((FlowChatView.UserRow) n);
            });
            assertEquals(1, users.size());
            assertEquals("你", users.get(0).tagLabel().getText());
            assertEquals("带旧 steeringId 但无匹配回执的正常用户消息", users.get(0).bodyPane().fullText());
        } finally {
            fx(() -> view.bind(false));
        }
    }

    @Test public void replayFeedsZeroSteeringUserBlocksIntoTranscriptModelWhileSessionUntouched() {
        List<Message> messages = Arrays.asList(
                Message.user("原始任务"),
                Message.userSupplement("第一条运行中插话"),
                Message.userSupplement("第二条运行中插话"),
                Message.assistant("处理后的最终答复"));
        Gson gson = new Gson();
        String snapshotBefore = gson.toJson(messages);

        SessionController c = new SessionController();
        c.replayHistory(messages);
        TranscriptModel model = new TranscriptModel();
        for (Ev e : c.eventList().snapshot()) model.accept(e);
        model.finishReplay(false);

        int normalUserBlocks = 0, steeringBlocks = 0;
        boolean finalReplyVisible = false;
        for (TranscriptModel.Block b : model.blocks()) {
            if (b instanceof TranscriptModel.UserBlock) {
                TranscriptModel.UserBlock u = (TranscriptModel.UserBlock) b;
                if (u.supplement && !u.answer && !u.control) steeringBlocks++;
                else normalUserBlocks++;
            } else if (b instanceof TranscriptModel.ReplyBlock
                    && ((TranscriptModel.ReplyBlock) b).text != null
                    && ((TranscriptModel.ReplyBlock) b).text.contains("处理后的最终答复")) {
                finalReplyVisible = true;
            }
        }
        assertEquals(1, normalUserBlocks);
        assertEquals("TranscriptModel 里没有任何运行中引导 UserBlock", 0, steeringBlocks);
        assertTrue(finalReplyVisible);
        assertEquals("session.messages 内容与条数零改动", snapshotBefore, gson.toJson(messages));
    }

    @Test public void rowLayoutUsesStandardColumnAlignmentWithoutCapsuleInlineStyles() throws Exception {
        EventList events = new EventList();
        FlowChatView view = new FlowChatView(events, null);
        fx(() -> view.bind(true));
        try {
            fx(() -> {
                events.add(new Ev(Kind.USER_MESSAGE, "主任务", null));
                events.add(new Ev(Kind.USER_SUPPLEMENT, "运行中补充", null));
                events.add(new Ev(Kind.CONTENT, "回答", null));
                events.add(new Ev(Kind.RESPONSE_END, null, null));
            });
            settle();
            fx(() -> {
                List<Node> rows = blocks(view);
                assertEquals(3, rows.size());
                for (Node n : rows) {
                    assertEquals(Priority.ALWAYS, HBox.getHgrow(n));
                    HBox parent = (HBox) n.getParent();
                    assertFalse(parent.getStyleClass().contains("flow-row-supplement"));
                    assertFalse(n.getStyle().contains("-fx-font-size"));
                }
            });
        } finally {
            fx(() -> view.bind(false));
        }
    }
}
