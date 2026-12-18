package com.minion.core.agent;

import com.minion.core.llm.Message;
import org.junit.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/** 界面线程、会话线程池读会话消息时，模型线程正在往同一张表里追加（大多不持锁）：读快照不能抛
 *  ConcurrentModificationException，也不能带出 null 条目 */
public class SessionMessagesSnapshotTest {
    /** 直接拼消息：Message 的工厂方法每条取一次随机 UUID，这台机器上 SecureRandom 第一次取种要三秒多 */
    private static Message text(Message.Role role, String content) {
        Message m = new Message();
        m.role = role;
        m.content = content;
        return m;
    }

    @Test public void snapshotIsADetachedCopyOfTheMessages() {
        Session session = new Session();
        session.messages.add(text(Message.Role.USER, "问"));
        session.messages.add(text(Message.Role.ASSISTANT, "答"));
        List<Message> snapshot = session.messagesSnapshot();
        assertEquals(2, snapshot.size());
        assertEquals("问", snapshot.get(0).content);
        assertEquals("答", snapshot.get(1).content);
        assertNotSame(session.messages, snapshot);
        snapshot.clear();
        assertEquals("清快照不影响会话", 2, session.messages.size());
        session.messages.add(text(Message.Role.USER, "又一句"));
        assertTrue("之后追加的不出现在已经取到的快照里", snapshot.isEmpty());
        assertEquals(3, session.messagesSnapshot().size());
    }

    @Test public void anUnloadedSessionGivesAnEmptySnapshot() {
        Session session = new Session();
        assertTrue(session.messagesSnapshot().isEmpty());
        session.messages = null;
        assertTrue(session.messagesSnapshot().isEmpty());
    }

    @Test public void snapshottingWhileTheAgentAppendsNeverThrows() throws Exception {
        final Session session = new Session();
        for (int i = 0; i < 50; i++) session.messages.add(text(Message.Role.USER, "消息" + i));
        final Message appended = text(Message.Role.TOOL, "工具结果");
        final AtomicBoolean stop = new AtomicBoolean();
        final AtomicInteger appends = new AtomicInteger();
        Thread writer = new Thread(() -> {      // 和 AgentLoop 里绝大多数追加一样：不持锁
            try {
                while (!stop.get() && appends.get() < 100000) {
                    for (int i = 0; i < 2000 && appends.get() < 100000; i++) {
                        session.messages.add(appended);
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
                List<Message> snapshot = session.messagesSnapshot();
                assertTrue(snapshot.size() >= 50);
                for (Message m : snapshot) {
                    assertNotNull("快照里不能有 null 条目", m);
                    assertNotNull(m.content);
                }
                reads++;
            }
        } finally {
            stop.set(true);
            writer.join();
        }
        assertEquals("停下来之后快照与活表一致", 50 + appends.get(), session.messagesSnapshot().size());
        assertTrue("读取次数=" + reads + " 追加次数=" + appends.get(), reads >= 100 || appends.get() >= 100000);
    }
}
