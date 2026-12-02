package com.minion.core.context;

import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmException;
import com.minion.core.llm.LlmRecovery;
import com.minion.core.llm.Message;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 2026-12-02 内网实测后的恢复压缩口径（主 Agent 在 9.8 万 token 上首 token 超时 → 强制压缩十几分钟，按停止也停不下来）。
 * 与 Claude Code 的 compact 一致：一次请求概括；请求本身过长就丢掉最早的部分；用户中止立即结束。
 */
public class ContextManagerOverflowRecoveryTest {
    /** 16 个回合、每个约 7.6K token，合计约 12 万 token：超过单批上限（3.2 万）的 3 倍以上 */
    private static List<Message> bigHistory() {
        List<Message> history = new ArrayList<Message>();
        char[] payload = new char[16000]; Arrays.fill(payload, '历');
        for (int i = 0; i < 16; i++) {
            history.add(Message.user(String.format("阶段%02d", i) + new String(payload)));
            history.add(Message.assistant("已记录" + String.format("阶段%02d", i)));
        }
        return history;
    }

    @Test public void recoverySummarizesTheNewestSegmentInOneRequestAndSkipsTheRest() {
        FakeLlmClient llm = new FakeLlmClient();
        ContextManager cm = new ContextManager(200000, 0.8, 10, llm, 0);
        List<Message> history = bigHistory();
        int before = cm.estimate(history);
        assertTrue(before > 96000);

        List<Message> compacted = cm.compressNewestForRecovery(history, "清单", "当前目标不变");

        assertNotSame(history, compacted);
        assertEquals("恢复压缩只发一次摘要请求（以前切段摘要再合并，要 7～8 次串行请求）", 1, llm.completeChatRequests.size());
        String request = llm.completeChatRequests.get(0);
        assertTrue(TokenCounter.estimate(request) < 40000);
        // 要压的 14 个回合共约 15.7 万 token；最新的 2 个（阶段12、13，约 2.2 万）放进这一次请求
        assertTrue("摘要在概括最新的几段", request.contains("阶段12") && request.contains("阶段13"));
        for (int i = 0; i <= 11; i++)
            assertFalse("最早的几段不再逐段摘要: 阶段" + i, request.contains(String.format("阶段%02d", i)));
        assertTrue("要告诉摘要模型：更早的 12 个没有纳入", request.contains("更早的 12 个回合没有纳入本次摘要"));
        assertTrue("当前目标原样带给摘要模型", request.contains("当前目标不变"));
        assertFalse(cm.compressionAborted());
        // 结果 = 摘要 + 原样保留的最近 4 条消息（阶段14、15）；早期的大段内容不再占用上下文
        assertTrue(compacted.get(0).summary);
        assertEquals(5, compacted.size());
        assertTrue(cm.estimate(compacted) < before / 2);
        StringBuilder live = new StringBuilder();
        for (Message m : compacted) live.append(m.content == null ? "" : m.content);
        assertFalse(live.toString().contains("阶段00"));
        assertFalse(live.toString().contains("阶段11"));
        assertTrue(live.toString().contains("阶段14") && live.toString().contains("阶段15"));
    }

    /** 一次请求就能放下全部要压的历史时，不丢任何东西（与 Claude Code 的常规路径一致） */
    @Test public void recoveryKeepsEverythingWhenItFitsOneRequest() {
        FakeLlmClient llm = new FakeLlmClient();
        ContextManager cm = new ContextManager(200000, 0.8, 2, llm, 0);
        List<Message> history = new ArrayList<Message>();
        for (int i = 0; i < 6; i++) { history.add(Message.user("要求" + i)); history.add(Message.assistant("结果" + i)); }
        List<Message> compacted = cm.compressNewestForRecovery(history, "清单", "目标");
        assertNotSame(history, compacted);
        assertEquals(1, llm.completeChatRequests.size());
        assertFalse(llm.completeChatRequests.get(0).contains("没有纳入本次摘要"));
        assertTrue(llm.completeChatRequests.get(0).contains("要求0"));
    }

    /** 手动 /compact 仍是完整摘要：每一段都概括到，不受恢复路径的影响 */
    @Test public void manualRecoveryCompactionStillSummarizesEverySegment() {
        FakeLlmClient llm = new FakeLlmClient();
        ContextManager cm = new ContextManager(200000, 0.8, 10, llm, 0);
        List<Message> compacted = cm.compressForRecovery(bigHistory(), "清单", "当前目标不变");
        assertNotNull(compacted);
        assertTrue(llm.completeChatRequests.size() > 1);
        boolean earliest = false;
        for (String request : llm.completeChatRequests) earliest |= request.contains("阶段00");
        assertTrue("手动压缩要概括到最早的一段", earliest);
    }

    /** 用户按停止：当前摘要请求被取消后不重试，整次压缩立即放弃、原历史不动（主 Agent 与子 Agent 共用这一层） */
    @Test public void userCancellationAbortsTheWholeCompressionWithoutRetry() {
        final int[] calls = {0};
        FakeLlmClient llm = new FakeLlmClient() {
            @Override public String completeChat(List<Message> messages, String systemPrompt) throws LlmException {
                if (!systemPrompt.contains("上下文压缩器")) return super.completeChat(messages, systemPrompt);
                calls[0]++;
                throw new LlmRecovery.Failure(LlmRecovery.Category.CANCELLED, LlmException.Type.NETWORK, "请求已取消", false, 0, null);
            }
        };
        ContextManager cm = new ContextManager(200000, 0.8, 10, llm, 0);
        List<Message> history = bigHistory();
        assertSame(history, cm.compressNewestForRecovery(history, "清单", "目标"));
        assertEquals("被取消的摘要请求不得重试", 1, calls[0]);
        assertTrue(cm.compressionAborted());

        calls[0] = 0;
        assertSame(history, cm.compressForRecovery(history, "清单", "目标"));
        assertEquals("完整摘要路径同样立即放弃（以前：重试一次后还对半切继续发）", 1, calls[0]);
    }

    /** 普通失败（不是用户取消）照旧重试一次：取消的判定不能误伤瞬时错误 */
    @Test public void ordinaryFailureIsStillRetriedOnce() {
        final int[] calls = {0};
        FakeLlmClient llm = new FakeLlmClient() {
            @Override public String completeChat(List<Message> messages, String systemPrompt) throws LlmException {
                if (!systemPrompt.contains("上下文压缩器")) return super.completeChat(messages, systemPrompt);
                calls[0]++;
                if (calls[0] == 1) throw new LlmException(LlmException.Type.TIMEOUT, "请求超时", true);
                return super.completeChat(messages, systemPrompt);
            }
        };
        ContextManager cm = new ContextManager(200000, 0.8, 2, llm, 0);
        List<Message> history = new ArrayList<Message>();
        for (int i = 0; i < 6; i++) { history.add(Message.user("要求" + i)); history.add(Message.assistant("结果" + i)); }
        assertNotSame(history, cm.compressNewestForRecovery(history, "清单", "目标"));
        assertEquals(2, calls[0]);
        assertFalse(cm.compressionAborted());
    }
}
