package com.minion.core.agent;

import com.minion.core.llm.Message;

import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.fail;

/**
 * 严格 wire 合法性校验（规约 4）：tool_call↔tool 完整配对且顺序相邻、无孤儿 tool 消息、
 * assistant 必带 content 或 tool_calls。任何不满足都直接 fail（JUnit 断言失败），绝不返回假通过。
 */
final class WireValidator {
    private WireValidator() { }

    static void assertWireValid(List<Message> messages) {
        boolean[] consumed = new boolean[messages.size()];
        for (int i = 0; i < messages.size(); i++) {
            Message m = messages.get(i);
            if (m == null) fail("消息为空 at " + i);
            if (m.role == Message.Role.ASSISTANT) {
                boolean hasCalls = m.toolCalls != null && !m.toolCalls.isEmpty();
                if (!hasCalls) {
                    if (m.content == null)
                        fail("assistant 既无 content 又无 tool_calls（空壳必 400）at " + i);
                } else {
                    Set<String> expected = new LinkedHashSet<String>();
                    for (com.minion.core.llm.ToolCall tc : m.toolCalls) {
                        if (tc == null || tc.id == null || tc.id.isEmpty())
                            fail("assistant toolCall 缺 id at " + i);
                        if (!expected.add(tc.id))
                            fail("同一 assistant 内重复 toolCall id: " + tc.id);
                    }
                    int j = i + 1;
                    Set<String> seen = new HashSet<String>();
                    while (j < messages.size() && messages.get(j) != null
                            && messages.get(j).role == Message.Role.TOOL) {
                        String cid = messages.get(j).toolCallId;
                        if (!expected.contains(cid))
                            fail("TOOL 消息 toolCallId=" + cid + " 不属于紧邻 assistant 的 tool_calls at " + j);
                        if (!seen.add(cid))
                            fail("同一 toolCallId 出现重复结果: " + cid);
                        consumed[j] = true;
                        j++;
                    }
                    if (seen.size() != expected.size())
                        fail("assistant tool_calls 未全部配对返回：期望 " + expected + "，实际 " + seen);
                    i = j - 1;
                }
            } else if (m.role == Message.Role.TOOL) {
                if (!consumed[i]) fail("孤儿 TOOL 消息（前邻非含对应 tool_calls 的 assistant）at " + i);
            }
        }
    }
}
