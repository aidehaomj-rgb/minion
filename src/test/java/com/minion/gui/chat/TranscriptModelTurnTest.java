package com.minion.gui.chat;

import com.minion.gui.chat.TranscriptModel.Block;
import com.minion.gui.chat.TranscriptModel.ReplyBlock;
import com.minion.gui.session.EventList.Ev;
import com.minion.gui.session.EventList.Kind;
import org.junit.Test;

import static org.junit.Assert.*;

/** 回复所归属的那一轮（路线图 T08）：窗口 = 用户下达任务的时刻 → 回复定稿的时刻；补一句算同一轮，控制消息不另起一轮 */
public class TranscriptModelTurnTest {
    private final TranscriptModel model = new TranscriptModel();

    private static Ev at(Kind kind, String text, long at, boolean control) {
        return new Ev(kind, text, null, null, null, at, control);
    }

    @Test public void aReplyRemembersWhenItsTurnStartedAndEnded() {
        model.accept(at(Kind.USER_MESSAGE, "整理周报", 1_000L, false));
        model.accept(at(Kind.CONTENT, "已完成", 3_000L, false));
        model.accept(at(Kind.RESPONSE_END, null, 5_000L, false));
        ReplyBlock reply = (ReplyBlock) model.blocks().get(1);
        assertEquals(1_000L, reply.turnStartedAt);
        assertEquals(5_000L, reply.turnEndedAt);
        assertTrue(reply.finalized);
    }

    @Test public void supplementsAndAnswersStayInTheSameTurn() {
        model.accept(at(Kind.USER_MESSAGE, "整理周报", 1_000L, false));
        model.accept(at(Kind.CONTENT, "先看看文件", 1_500L, false));
        model.accept(at(Kind.RESPONSE_END, null, 1_600L, false));
        model.accept(at(Kind.USER_SUPPLEMENT, "两种都要", 2_000L, false));
        model.accept(at(Kind.CONTENT, "完成", 4_000L, false));
        model.accept(at(Kind.RESPONSE_END, null, 5_000L, false));
        ReplyBlock reply = (ReplyBlock) model.blocks().get(model.blocks().size() - 1);
        assertEquals("运行中补充不另起一轮", 1_000L, reply.turnStartedAt);
        assertEquals(5_000L, reply.turnEndedAt);
    }

    @Test public void controlMessagesReplayedFromHistoryDoNotStartATurn() {
        model.accept(at(Kind.USER_MESSAGE, "整理周报", 1_000L, false));
        model.accept(at(Kind.RESPONSE_END, null, 2_000L, false));
        model.accept(at(Kind.USER_MESSAGE, "技能已激活", 3_000L, true));
        model.accept(at(Kind.CONTENT, "这是下一轮之前的内容", 3_500L, false));
        model.accept(at(Kind.RESPONSE_END, null, 4_000L, false));
        ReplyBlock reply = (ReplyBlock) model.blocks().get(model.blocks().size() - 1);
        assertEquals(1_000L, reply.turnStartedAt);
    }

    @Test public void aNewTaskStartsANewWindow() {
        model.accept(at(Kind.USER_MESSAGE, "第一件", 1_000L, false));
        model.accept(at(Kind.CONTENT, "好", 1_200L, false));
        model.accept(at(Kind.RESPONSE_END, null, 1_300L, false));
        model.accept(at(Kind.USER_MESSAGE, "第二件", 9_000L, false));
        model.accept(at(Kind.CONTENT, "也好", 9_500L, false));
        model.accept(at(Kind.RESPONSE_END, null, 9_800L, false));
        int replies = 0;
        for (Block block : model.blocks()) {
            if (!(block instanceof ReplyBlock)) continue;
            replies++;
            ReplyBlock reply = (ReplyBlock) block;
            if (replies == 1) { assertEquals(1_000L, reply.turnStartedAt); assertEquals(1_300L, reply.turnEndedAt); }
            else { assertEquals(9_000L, reply.turnStartedAt); assertEquals(9_800L, reply.turnEndedAt); }
        }
        assertEquals(2, replies);
        model.reset();
        model.accept(at(Kind.CONTENT, "没有用户消息就没有轮次", 100L, false));
        assertEquals("重置后要等新的任务才有窗口", 0L, ((ReplyBlock) model.blocks().get(0)).turnStartedAt);
    }
}
