package com.minion.core.context;

import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.Message;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 服务端报的 token 数对应的是“发给模型的投影”，不是原始历史。shouldCompress 判断这份观测还能不能代表
 * 当前大小时，要比投影条数；以前比的是原始条数，投影已经缩水（内部控制消息不再发出等）还继续拿旧观测当现状。
 */
public class ContextManagerObservationProjectionTest {

    @Test public void observedTokensStopCountingOnceTheProjectedHistoryShrinks() {
        ContextManager cm = new ContextManager(1000000, 0.9, 50, new FakeLlmClient(), 0);
        List<Message> history = new ArrayList<Message>();
        history.add(Message.user("当前任务"));
        history.add(Message.assistant("先看状态"));
        history.add(Message.toolResult("c1", "AgentControl", "{\"ok\":true}"));   // 内部控制结果：不发给模型
        history.add(Message.user("继续"));
        List<Message> projected = cm.prepareForRequest(history);
        assertEquals(3, projected.size());

        // 服务端对这份投影报了正好到压缩线的总输入
        cm.observeRequestTokens(projected, projected, 0, cm.autoCompressAtTokens());
        assertTrue(cm.shouldCompress(history));

        // 原始条数没少（仍是 3 条），但投影只剩 2 条：旧观测对应的是更大的历史，不能再当作当前大小
        List<Message> shrunk = new ArrayList<Message>(history.subList(0, 3));
        assertEquals(3, shrunk.size());
        assertEquals(2, cm.prepareForRequest(shrunk).size());
        assertTrue("缩水后的本地预估应低于压缩线，实际 " + cm.estimate(shrunk),
                cm.estimate(shrunk) < cm.autoCompressAtTokens());
        assertFalse(cm.shouldCompress(shrunk));

        // 投影条数没缩水时观测照常有效
        assertTrue(cm.shouldCompress(history));
    }
}
