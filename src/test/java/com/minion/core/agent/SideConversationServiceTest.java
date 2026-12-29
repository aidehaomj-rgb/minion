package com.minion.core.agent;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * 组合 A P0-1：{@code /btw} 旁路只读问答的纯逻辑（{@link SideConversationService}）。
 *
 * <p>不 sleep 计时：等结果靠回显口上的闸门，超时用例靠注入的短超时（到点才触发，不是「等够久就过」）。
 */
public class SideConversationServiceTest {

    /** 记录型通道：按脚本回答 / 失败 / 卡住；可断言打开次数、收到的背景、是否被取消 */
    private static final class RecordingChannel implements SideConversationService.Channel {
        final AtomicInteger opened = new AtomicInteger();
        final AtomicInteger cancelled = new AtomicInteger();
        final List<String> questions = Collections.synchronizedList(new ArrayList<String>());
        final List<String> backgrounds = Collections.synchronizedList(new ArrayList<String>());
        final CountDownLatch openedLatch;
        /** null = 卡住不回答（等取消或超时） */
        volatile String answer;
        volatile RuntimeException failure;
        volatile String failureOnOpen;
        final CountDownLatch release = new CountDownLatch(1);

        RecordingChannel(String answer) { this(answer, 1); }

        RecordingChannel(String answer, int expectedOpens) {
            this.answer = answer;
            this.openedLatch = new CountDownLatch(expectedOpens);
        }

        @Override public Call open(String question, String background) {
            opened.incrementAndGet();
            questions.add(question);
            backgrounds.add(background);
            openedLatch.countDown();
            if (failureOnOpen != null) throw new IllegalStateException(failureOnOpen);
            return new Call() {
                @Override public String await() throws Exception {
                    // 只有「卡住型」通道（既没给答案也没给失败）才等放行；有脚本答案 / 失败的立刻返回
                    if (answer == null && failure == null) release.await();
                    if (failure != null) throw failure;
                    return answer;
                }

                @Override public void cancel() { cancelled.incrementAndGet(); release.countDown(); }
            };
        }
    }

    /** 回显口：收集每次回显，并放闸门 */
    private static final class CollectingReply implements SideConversationService.Reply {
        final List<String> lines = Collections.synchronizedList(new ArrayList<String>());
        final CountDownLatch latch;

        CollectingReply(int expected) { this.latch = new CountDownLatch(expected); }

        @Override public void show(String text) {
            lines.add(text);
            latch.countDown();
        }

        String await() throws Exception {
            assertTrue("回显没有在限时内到达", latch.await(10, TimeUnit.SECONDS));
            synchronized (lines) { return lines.get(0); }
        }

        int count() { synchronized (lines) { return lines.size(); } }
    }

    @Test public void emptyQuestionGivesTheUsageAndNeverOpensAChannel() {
        RecordingChannel channel = new RecordingChannel("答案");
        CollectingReply reply = new CollectingReply(0);
        SideConversationService service = new SideConversationService(channel, () -> "背景", reply);
        assertEquals(SideConversationService.USAGE, service.command(""));
        assertEquals(SideConversationService.USAGE, service.command(null));
        assertEquals(SideConversationService.USAGE, service.command("   "));
        assertEquals("空问题不打开通道", 0, channel.opened.get());
        assertEquals("空问题不回显", 0, reply.count());
    }

    @Test public void disabledSwitchGivesBackTheVerbatimPlaceholderAndNeverOpensAChannel() {
        RecordingChannel channel = new RecordingChannel("答案");
        CollectingReply reply = new CollectingReply(0);
        SideConversationService service =
                new SideConversationService(channel, () -> "背景", reply, 5000L, () -> false);
        assertEquals("开关关掉时逐字回到接线前的占位提示",
                "旁支提问请使用 task 工具（mode=explore）或 AgentControl side_query：\n/btw 的独立通道随 §8.1 接线",
                service.command("旁支问题"));
        assertEquals(SideConversationService.NOT_AVAILABLE, service.command("旁支问题"));
        assertEquals(0, channel.opened.get());
        assertEquals(0, reply.count());
    }

    @Test public void questionIsSentWithTheBackgroundOnlyAndTheAnswerIsShownOnce() throws Exception {
        RecordingChannel channel = new RecordingChannel("旁支答案");
        CollectingReply reply = new CollectingReply(1);
        SideConversationService service = new SideConversationService(channel, () -> "主线目标：整理报表", reply);

        String ack = service.command("  旁支问题是什么  ");
        assertTrue("立即回一句已发出：" + ack, ack.startsWith("旁支问题已发出（不打断主线）："));
        assertTrue(ack.contains("旁支问题是什么"));
        assertEquals("答案只在回显口出现一次", "【旁支】旁支问题是什么\n旁支答案", reply.await());
        assertEquals(1, reply.count());
        assertEquals(1, channel.opened.get());
        assertEquals("问题按原文去掉首尾空白发出", "旁支问题是什么", channel.questions.get(0));
        assertEquals("背景只有主线的目标与必要背景", "主线目标：整理报表", channel.backgrounds.get(0));
        awaitInFlightDrained(service);
        assertEquals("收尾时把连接关掉", 1, channel.cancelled.get());
    }

    @Test public void timeoutCancelsTheInFlightCallAndShowsExactlyOneReply() throws Exception {
        RecordingChannel channel = new RecordingChannel(null);
        CollectingReply reply = new CollectingReply(1);
        // 卡住不回答的通道 + 很短的超时：到点必须取消并回显一句可读的话
        SideConversationService service =
                new SideConversationService(channel, () -> "背景", reply, 150L, () -> true);

        assertTrue(service.command("卡住的问题").startsWith("旁支问题已发出"));
        String line = reply.await();
        assertTrue("超时文案：" + line, line.startsWith("【旁支】卡住的问题\n旁支提问超时（主线不受影响）："));
        assertTrue(line.contains("已取消这次请求"));
        assertTrue("在途请求被取消（超时取消 + 收尾关闭）", channel.cancelled.get() >= 1);
        assertEquals("超时与迟到答案只回显一次", 1, reply.count());
        awaitInFlightDrained(service);
        assertEquals("迟到答案不会再回显", 1, reply.count());
    }

    @Test public void failureOnlyAffectsTheSideChannelWithAShortMaskedError() throws Exception {
        RecordingChannel channel = new RecordingChannel("答案");
        channel.failure = new IllegalStateException(
                "上游拒绝：api_key=sk-side-secret-value-1234567890 余额不足");
        CollectingReply reply = new CollectingReply(1);
        SideConversationService service = new SideConversationService(channel, () -> "背景", reply);

        service.command("会失败的问题");
        String line = reply.await();
        assertTrue("失败文案：" + line, line.startsWith("【旁支】会失败的问题\n旁支提问失败（主线不受影响）："));
        assertFalse("失败原因里的凭据必须先脱敏：" + line, line.contains("sk-side-secret-value-1234567890"));
        assertTrue("脱敏后仍留可读的原因：" + line, line.contains("余额不足"));
        assertEquals(1, reply.count());
        awaitInFlightDrained(service);
    }

    @Test public void failureWhileOpeningIsAlsoReportedOnceAndNeverThrows() throws Exception {
        RecordingChannel channel = new RecordingChannel("答案");
        channel.failureOnOpen = "打不开通道";
        CollectingReply reply = new CollectingReply(1);
        SideConversationService service = new SideConversationService(channel, () -> "背景", reply);

        assertTrue(service.command("打不开的问题").startsWith("旁支问题已发出"));
        String line = reply.await();
        assertTrue(line.startsWith("【旁支】打不开的问题\n旁支提问失败（主线不受影响）："));
        assertTrue(line.contains("打不开通道"));
        awaitInFlightDrained(service);
    }

    @Test public void backgroundIsTruncatedAndAnUnavailableBackgroundIsTolerated() throws Exception {
        StringBuilder huge = new StringBuilder();
        for (int i = 0; i < SideConversationService.MAX_BACKGROUND_CHARS + 500; i++) huge.append('背');
        RecordingChannel channel = new RecordingChannel("答案");
        CollectingReply reply = new CollectingReply(1);
        SideConversationService service = new SideConversationService(channel, () -> huge.toString(), reply);

        service.command("问题一");
        reply.await();
        String background = channel.backgrounds.get(0);
        assertEquals("背景按上限截断并标注",
                SideConversationService.MAX_BACKGROUND_CHARS + "…（已截断）".length(), background.length());
        assertTrue(background.endsWith("…（已截断）"));

        RecordingChannel second = new RecordingChannel("答案二");
        CollectingReply secondReply = new CollectingReply(1);
        SideConversationService tolerant = new SideConversationService(second,
                () -> { throw new IllegalStateException("主线状态读不到"); }, secondReply);
        tolerant.command("问题二");
        assertEquals("背景拿不到不影响旁路问答", "【旁支】问题二\n答案二", secondReply.await());
        assertEquals("", second.backgrounds.get(0));
        awaitInFlightDrained(tolerant);
    }

    @Test public void overlongQuestionIsRefusedWithoutOpeningAChannel() {
        StringBuilder huge = new StringBuilder();
        for (int i = 0; i < SideConversationService.MAX_QUESTION_CHARS + 1; i++) huge.append('问');
        RecordingChannel channel = new RecordingChannel("答案");
        CollectingReply reply = new CollectingReply(0);
        SideConversationService service = new SideConversationService(channel, () -> "背景", reply);

        String refused = service.command(huge.toString());
        assertEquals("旁支问题过长（限 " + SideConversationService.MAX_QUESTION_CHARS + " 字符），请精简后再问", refused);
        assertEquals(0, channel.opened.get());
        assertEquals(0, reply.count());
    }

    @Test public void inFlightCapRefusesTheThirdQuestionWithoutQueuing() throws Exception {
        RecordingChannel channel = new RecordingChannel(null, SideConversationService.MAX_IN_FLIGHT);
        CollectingReply reply = new CollectingReply(0);
        SideConversationService service = new SideConversationService(channel, () -> "背景", reply, 60000L, () -> true);

        for (int i = 0; i < SideConversationService.MAX_IN_FLIGHT; i++)
            assertTrue(service.command("问题" + i).startsWith("旁支问题已发出"));
        assertTrue("在途的请求真的发出去了", channel.openedLatch.await(10, TimeUnit.SECONDS));

        String refused = service.command("第三个问题");
        assertEquals("已有 " + SideConversationService.MAX_IN_FLIGHT + " 个旁支问题在途，请等它们回完再问", refused);
        assertEquals("超限的不排队、不再打开通道", SideConversationService.MAX_IN_FLIGHT, channel.opened.get());
        assertEquals(SideConversationService.MAX_IN_FLIGHT, service.inFlight());

        channel.release.countDown();   // 放行后全部回完
        awaitInFlightDrained(service);
        assertEquals(0, service.inFlight());
    }

    @Test public void answerAndQuestionAreClippedForTheReplyLine() {
        StringBuilder longAnswer = new StringBuilder();
        for (int i = 0; i < SideConversationService.MAX_ANSWER_CHARS + 100; i++) longAnswer.append('答');
        String line = SideConversationService.renderAnswer("问题", longAnswer.toString());
        assertTrue(line.startsWith("【旁支】问题\n"));
        assertTrue(line.endsWith("…（已截断）"));
        StringBuilder expected = new StringBuilder("【旁支】问题\n");
        for (int i = 0; i < SideConversationService.MAX_ANSWER_CHARS; i++) expected.append('答');
        expected.append("…（已截断）");
        assertEquals(expected.toString(), line);

        assertEquals("空答案给一句可读的话", "【旁支】问题\n（模型没有给出内容）",
                SideConversationService.renderAnswer("问题", "   "));
        assertEquals("【旁支】问题\n（模型没有给出内容）", SideConversationService.renderAnswer("问题", null));
    }

    @Test public void aLateAnswerAfterTimeoutIsNeverShownTwice() throws Exception {
        final CountDownLatch answerGate = new CountDownLatch(1);
        final AtomicBoolean answered = new AtomicBoolean(false);
        // 通道不理会中断：超时之后照样把答案答完，用来证明迟到的答案不会再回显一次
        SideConversationService.Channel channel = (question, background) -> new SideConversationService.Channel.Call() {
            @Override public String await() {
                while (true) {
                    try { answerGate.await(); break; }
                    catch (InterruptedException ignored) { /* 通道照常答完 */ }
                }
                answered.set(true);
                return "迟到的答案";
            }

            @Override public void cancel() { }
        };
        CollectingReply reply = new CollectingReply(1);
        SideConversationService service = new SideConversationService(channel, () -> "背景", reply, 100L, () -> true);

        service.command("慢问题");
        String line = reply.await();
        assertTrue(line.contains("旁支提问超时"));

        answerGate.countDown();                       // 放行迟到答案
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!answered.get() && System.nanoTime() < deadline) Thread.sleep(10);
        assertTrue("通道确实答完了", answered.get());
        awaitInFlightDrained(service);                 // 迟到答案已经走完回显路径
        assertEquals("超时之后迟到的答案不再回显", 1, reply.count());
        assertTrue(reply.lines.get(0).contains("旁支提问超时"));
        assertFalse(reply.lines.get(0).contains("迟到的答案"));
    }

    /** 等在途计数归零（有界；由通道的放行推进，不是计时断言） */
    private static void awaitInFlightDrained(SideConversationService service) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (service.inFlight() > 0 && System.nanoTime() < deadline) Thread.sleep(10);
        assertEquals("在途计数应归零", 0, service.inFlight());
    }
}
