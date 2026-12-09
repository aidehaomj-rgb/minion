package com.minion.core.agent;

import com.minion.core.config.Config;
import com.minion.core.context.ContextManager;
import com.minion.core.context.TokenCounter;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.Message;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 审计 P0-8：本地历史被整体改写（回退）之后，固定召回与旧的 token 观测值都作废，下一份请求重新投影。
 * 不清的话：回退掉一条很大的回复、对话再长回同样的条数时，回退前那份（含大回复的）观测会再顶着压缩线。
 */
public class HistoryRewoundTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test public void rewindingDropsTheFixedRecallAndTheObservedRequestTokens() throws Exception {
        FakeLlmClient llm = new FakeLlmClient();
        ContextManager cm = new ContextManager(1000000, 0.9, 50, llm, 0);
        AgentLoop loop = new AgentLoop(llm, new ToolRegistry(),
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                new ConfirmGate(Config.load(tmp.getRoot().toPath()), new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                new RecordingUi(), cm, new Workspace(tmp.getRoot().getPath()),
                Session.create(tmp.getRoot().getPath(), "test-model"));
        List<Message> history = new ArrayList<Message>();
        history.add(Message.user("当前任务"));
        history.add(Message.assistant(bigReply()));
        // 服务端对这份（含一条很大回复的）历史报了正好到压缩线的总输入
        cm.observeRequestTokens(history, history, 0, cm.autoCompressAtTokens());
        assertTrue(cm.shouldCompress(history));
        loop.fixedRecall = Message.realUser("召回提示");
        loop.fixedRecallTaskId = "task-1";
        loop.fixedRecallText = "原文";

        // 回退掉那条很大的回复，对话又长回两条（这回很短）
        history.remove(1);
        history.add(Message.assistant("很短的回复"));
        assertTrue("不清的话，回退前那份观测还顶着压缩线", cm.shouldCompress(history));
        int computed = cm.projectionComputations();

        loop.historyRewound();

        assertNull(loop.fixedRecall);
        assertNull(loop.fixedRecallTaskId);
        assertNull(loop.fixedRecallText);
        assertTrue("本地预估应低于压缩线，实际 " + cm.estimate(history), cm.estimate(history) < cm.autoCompressAtTokens());
        assertFalse("回退前那份观测对应的是另一份历史，不能再拿来判压缩", cm.shouldCompress(history));
        cm.prepareForRequest(history);
        assertEquals("历史被改写过：下一份请求重新投影，不吃旧缓存", computed + 1, cm.projectionComputations());
        loop.shutdown();
    }

    /** 一条很大的回复（本地估算 10 万 token 以上）：服务端报的总量落在它上面时，校准比例接近 1 */
    private static String bigReply() {
        String text = "很长的回复内容，按字符估算 token。";
        while (TokenCounter.estimate(text) < 100000) text = text + text;
        return text;
    }
}
