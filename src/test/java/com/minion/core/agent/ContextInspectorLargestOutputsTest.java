package com.minion.core.agent;

import com.minion.core.llm.Message;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/** 输入框的上下文浮层在界面线程上读“最大的工具输出”，同一时刻工作线程在往会话消息里追加（内网日志里实测到
 *  ConcurrentModificationException：ContextInspector.largestToolOutputs ← InputView.refreshContextItems） */
public class ContextInspectorLargestOutputsTest {
    /** 直接拼消息：Message.toolResult 每条取一次随机 UUID，这台机器上 SecureRandom 第一次取种要三秒多 */
    private static Message tool(String callId, String name, String content) {
        Message m = new Message();
        m.role = Message.Role.TOOL;
        m.toolCallId = callId;
        m.name = name;
        m.content = content;
        return m;
    }

    private static Message assistant(String content) {
        Message m = new Message();
        m.role = Message.Role.ASSISTANT;
        m.content = content;
        return m;
    }

    private static String toolOutput(int base) {
        StringBuilder sb = new StringBuilder();
        while (sb.length() < base) sb.append('x');
        return sb.toString();
    }

    @Test public void readingWhileTheAgentAppendsDoesNotThrow() throws Exception {
        final List<Message> messages = new ArrayList<Message>();
        for (int i = 0; i < 50; i++) messages.add(tool("c" + i, "Read", toolOutput(2500 + i)));
        for (int i = 0; i < 50; i++) messages.add(assistant("不是工具结果"));
        final Message appended = tool("w", "Bash", toolOutput(9000));
        final AtomicBoolean stop = new AtomicBoolean();
        final AtomicInteger appends = new AtomicInteger();
        Thread writer = new Thread(() -> {      // 和 AgentLoop 里绝大多数追加一样：不持锁
            try {
                while (!stop.get() && appends.get() < 100000) {
                    for (int i = 0; i < 2000 && appends.get() < 100000; i++) {
                        messages.add(appended);
                        appends.incrementAndGet();
                    }
                    Thread.sleep(1);            // 追加持续几百毫秒，读取有足够次数和工作线程重叠
                }
            } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        }, "message-writer");
        writer.start();
        int reads = 0;
        try {
            while (appends.get() == 0) { /* 等工作线程开始追加，两边一定重叠 */ }
            while (reads < 100 && writer.isAlive()) {
                List<Object[]> largest = ContextInspector.largestToolOutputs(messages, 3);
                assertEquals("只列最大的三条", 3, largest.size());
                assertEquals("后追加的那条最大", 9000, largest.get(0)[2]);
                reads++;
            }
        } finally {
            stop.set(true);
            writer.join();
        }
        assertTrue("读取次数=" + reads + " 追加次数=" + appends.get(), reads >= 100 || appends.get() >= 100000);
    }

    @Test public void listsTheLargestToolResultsOnly() {
        List<Message> messages = new ArrayList<Message>();
        messages.add(assistant("回复"));
        messages.add(tool("small", "Read", toolOutput(1999)));
        messages.add(tool("b", "Bash", toolOutput(5000)));
        messages.add(tool("a", "Bash", "[已折叠：原文见 stubs/x.txt]"));
        messages.add(tool("c", "Grep", toolOutput(7000)));
        List<Object[]> largest = ContextInspector.largestToolOutputs(messages, 3);
        assertEquals(2, largest.size());
        assertEquals("c", largest.get(0)[1]);
        assertEquals(7000, largest.get(0)[2]);
        assertEquals("b", largest.get(1)[1]);
        assertEquals(1, ContextInspector.largestToolOutputs(messages, 1).size());
        assertTrue(ContextInspector.largestToolOutputs(new ArrayList<Message>(), 3).isEmpty());
        assertTrue(ContextInspector.largestToolOutputs(null, 3).isEmpty());
    }
}
