package com.minion.core.agent;

import com.minion.core.config.Config;
import com.minion.core.context.ContextManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmException;
import com.minion.core.llm.LlmRecovery;
import com.minion.core.llm.Message;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 首 token 超时后的主循环行为（2026-12-02 内网实测：9.8 万 token 的请求 60 秒吐不出首 token → 立刻强制压缩十几分钟，
 * 期间按停止也停不下来）。与 Claude Code 一致：超时先当瞬时故障重试；再超时才压缩一次；用户中止立即结束。
 */
public class AgentLoopSlowContextTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private static final LlmException TIMEOUT = new LlmException(LlmException.Type.TIMEOUT,
            "请求超时：60 秒内未收到模型输出", true);
    private static LlmException cancelled() {
        return new LlmRecovery.Failure(LlmRecovery.Category.CANCELLED, LlmException.Type.NETWORK, "请求已取消", false, 0, null);
    }

    /** 带约 9 万 token 历史的主循环（8 条各 1.6 万字的用户资料）；客户端可替换成会打断自己的那一种 */
    private AgentLoop loop(FakeLlmClient llm, RecordingUi ui) throws Exception {
        Config config = Config.load(tmp.getRoot().toPath());
        ConfirmGate confirm = new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        ContextManager cm = new ContextManager(200000, 0.8, 10, llm, 0);
        AgentLoop loop = new AgentLoop(llm, new ToolRegistry(),
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"), confirm, ui, cm,
                new Workspace(tmp.getRoot().getPath()), Session.create(tmp.getRoot().getPath(), "test-model"));
        loop.retryPolicy = new RetryPolicy(10, 10, 100, 60000);   // 测试短退避
        loop.roundLimit = 4;
        char[] payload = new char[16000]; Arrays.fill(payload, '历');
        for (int i = 0; i < 8; i++) loop.messages().add(Message.user("资料" + i + new String(payload)));
        assertTrue(cm.estimate(loop.messages()) >= 64000);
        return loop;
    }

    @Test public void theFirstTimeoutIsRetriedBeforeAnyCompaction() throws Exception {
        FakeLlmClient llm = new FakeLlmClient(); RecordingUi ui = new RecordingUi();
        AgentLoop loop = loop(llm, ui);
        llm.addTurnThrow(TIMEOUT);
        llm.addTurn("重试后的回复");
        loop.runUserTurn("继续处理", null, true);

        assertTrue("首次超时应先重试同一请求", llm.requests.size() >= 2);
        assertEquals("首次超时不得压缩（以前一超时就强制压缩）", 0, llm.completeChatRequests.size());
        assertTrue(ui.compressing.isEmpty());
        assertTrue(ui.contentParts.contains("重试后的回复"));
    }

    @Test public void aRepeatedTimeoutCompactsOnceWithASingleSummaryRequestAndTheTurnContinues() throws Exception {
        FakeLlmClient llm = new FakeLlmClient(); RecordingUi ui = new RecordingUi();
        AgentLoop loop = loop(llm, ui);
        llm.addTurnThrow(TIMEOUT);
        llm.addTurnThrow(TIMEOUT);
        llm.addTurn("压缩后的回复");
        loop.runUserTurn("继续处理", null, true);

        assertEquals("重试后再次超时：只发一次摘要请求概括最新的一段", 1, llm.completeChatRequests.size());
        // 要压的是前 6 条资料（3 个链）；一次请求只概括得下最新的一个链（资料4、5），资料0～3 不再逐段摘要
        String request = llm.completeChatRequests.get(0);
        assertTrue(request.contains("资料4") && request.contains("资料5"));
        assertTrue(request.contains("没有纳入本次摘要"));
        for (int i = 0; i <= 3; i++) assertFalse("最早的资料不再逐段摘要: 资料" + i, request.contains("资料" + i));
        assertTrue(ui.warnings.stream().anyMatch(w -> w.contains("首个模型输出超时")));
        assertEquals(Arrays.asList(true, false), ui.compressing);
        assertTrue("压缩已采纳", loop.messages().get(0).summary);
        boolean latestKept = false;
        for (Message m : loop.messages()) {
            assertFalse("最早的资料不再占用上下文", m.content != null && m.content.startsWith("资料0"));
            latestKept |= m.content != null && m.content.startsWith("资料7");
        }
        assertTrue("原样保留的最近几条还在", latestKept);
        assertTrue(ui.contentParts.contains("压缩后的回复"));
    }

    @Test public void stopDuringCompactionEndsTheTurnImmediately() throws Exception {
        final FakeLlmClient[] holder = new FakeLlmClient[1];
        final AgentLoop[] owner = new AgentLoop[1];
        final int[] summaryCalls = {0};
        FakeLlmClient llm = new FakeLlmClient() {
            @Override public String completeChat(List<Message> messages, String systemPrompt) throws LlmException {
                if (!systemPrompt.contains("上下文压缩器")) return super.completeChat(messages, systemPrompt);
                summaryCalls[0]++;
                owner[0].interrupt();   // 用户在压缩期间按了停止：底层请求被取消
                throw cancelled();
            }
        };
        RecordingUi ui = new RecordingUi();
        owner[0] = loop(llm, ui);
        llm.addTurnThrow(TIMEOUT);
        llm.addTurnThrow(TIMEOUT);
        llm.addTurn("停止之后不该再发出的回复");
        owner[0].runUserTurn("继续处理", null, true);

        assertEquals("被取消的摘要请求不得重试（以前重试一次后其余各段照发，要等整棵压缩树跑完）", 1, summaryCalls[0]);
        assertEquals("压缩状态要清掉", Arrays.asList(true, false), ui.compressing);
        assertFalse(ui.contentParts.contains("停止之后不该再发出的回复"));
        boolean summarized = false;
        for (Message m : owner[0].messages()) summarized |= m.summary;
        assertFalse("放弃的压缩不得采纳：原历史未改动", summarized);
    }
}
