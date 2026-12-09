package com.minion.core.context;

import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.Message;
import org.junit.Test;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/**
 * 审计 P0-9：投影缓存在会话工作线程和界面线程（/status、/context 的估算）之间共用，源列表随时可能被另一边改写。
 * 界面线程算到一半、工作线程追加了第 N+1 条：以前投影是 N 条的、时间戳却是 N+1 条的，下一轮工作线程命中这份缓存，
 * 发出去的请求就少了刚追加的那条。
 */
public class ContextManagerProjectionRaceTest {

    /** 模拟“读的过程中另一个线程追加了一条”：第一次遍历到末尾时回调一次（默认往真列表后面追加一条） */
    private static class GrowsWhileRead extends AbstractList<Message> {
        final List<Message> real;
        private boolean notified;

        GrowsWhileRead(List<Message> real) { this.real = real; }

        /** 第一次读到末尾时调（只调一次） */
        void onReadEnd() { real.add(Message.user("读的过程中追加的")); }

        @Override public Message get(int index) { return real.get(index); }
        @Override public int size() { return real.size(); }

        @Override public Iterator<Message> iterator() {
            final Iterator<Message> inner = real.iterator();
            return new Iterator<Message>() {
                private boolean ended;

                @Override public boolean hasNext() {
                    if (ended) return false;
                    boolean more = inner.hasNext();
                    if (!more) {
                        ended = true;
                        if (!notified) {
                            notified = true;
                            onReadEnd();
                        }
                    }
                    return more;
                }

                @Override public Message next() { return inner.next(); }
            };
        }
    }

    @Test public void aMessageAppendedWhileTheRequestIsBuiltIsNotLostBehindTheCache() {
        for (boolean preserve : new boolean[]{true, false}) {
            ContextManager cm = new ContextManager(1000000, 0.9, 50, new FakeLlmClient(), 0);
            cm.setPreservePrefixCache(preserve);
            List<Message> real = new ArrayList<Message>();
            for (int i = 0; i < 6; i++)
                real.add(i % 2 == 0 ? Message.user("第 " + i + " 条") : Message.assistant("回复 " + i));
            GrowsWhileRead list = new GrowsWhileRead(real);

            List<Message> first = cm.prepareForRequest(list);      // 读的过程中追加了第 7 条
            assertEquals("preservePrefixCache=" + preserve + "：源列表已经 7 条", 7, list.size());
            assertEquals("追加之前读到的那份投影照样可用", 6, first.size());
            assertEquals("和源列表对不上的投影不进缓存", 1, cm.projectionComputations());

            List<Message> second = cm.prepareForRequest(list);
            assertEquals("下一份请求必须带上追加的那条", 7, second.size());
            assertEquals(2, cm.projectionComputations());
            assertEquals(7, cm.prepareForRequest(list).size());
            assertEquals("没再变就复用缓存", 2, cm.projectionComputations());
        }
    }

    /** 界面线程算得慢：它读到一半，工作线程追加了消息并已经算好了新一轮——别拿界面线程那份旧的把刚算好的覆盖掉 */
    @Test public void aSlowReaderDoesNotOverwriteTheFreshEntryTheWorkerJustComputed() {
        ContextManager cm = new ContextManager(1000000, 0.9, 50, new FakeLlmClient(), 0);
        cm.setPreservePrefixCache(true);
        final List<Message> real = new ArrayList<Message>();
        for (int i = 0; i < 6; i++) real.add(Message.user("第 " + i + " 条"));
        assertEquals(6, cm.prepareForRequest(real).size());
        assertEquals(1, cm.projectionComputations());

        // 界面线程这次读的过程中：工作线程追加了第 7 条，并已经把 7 条的投影算好放进缓存
        List<Message> slowReaderView = new GrowsWhileRead(real) {
            @Override void onReadEnd() {
                real.add(Message.user("工作线程追加的"));
                cm.prepareForRequest(real);
            }
        };
        assertEquals("界面线程拿到的是追加之前读到的那份", 6, cm.prepareForRequest(slowReaderView).size());
        assertEquals("界面线程这一次 + 工作线程嵌在里面的那一次", 3, cm.projectionComputations());

        assertEquals(7, cm.prepareForRequest(real).size());
        assertEquals("工作线程刚算好的那份还在缓存里，不该被界面线程的旧快照挤掉", 3, cm.projectionComputations());
    }

    /** 界面线程估算（/status、/context）的同时工作线程在往历史后面追加：读的这一边不能抛异常 */
    @Test public void readingTheHistoryWhileTheWorkerAppendsToItNeverThrows() throws Exception {
        for (boolean preserve : new boolean[]{true, false}) {
            ContextManager cm = new ContextManager(1000000, 0.9, 50, new FakeLlmClient(), 0);
            cm.setPreservePrefixCache(preserve);
            final List<Message> history = new ArrayList<Message>();
            for (int i = 0; i < 40; i++) history.add(Message.user("已有 " + i));
            final int appends = 600;
            final AtomicLong reads = new AtomicLong();
            final AtomicReference<Throwable> writerFailure = new AtomicReference<Throwable>();
            Thread worker = new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        for (int i = 0; i < appends; i++) {
                            // 每追加一条都等读的一边读完一次再追下一条：追加总落在两次读之间、下一次读刚开始的地方
                            long seen = reads.get();
                            history.add(i % 2 == 0 ? Message.assistant("回复 " + i) : Message.user("继续 " + i));
                            while (reads.get() == seen) Thread.yield();
                        }
                    } catch (Throwable t) { writerFailure.set(t); }
                }
            }, "history-writer");
            worker.start();
            while (worker.isAlive()) {
                cm.prepareForRequest(history);
                cm.estimate(history);
                reads.incrementAndGet();
            }
            worker.join();
            assertNull(writerFailure.get());
            assertTrue("每追加一条至少读到一次，实际读了 " + reads + " 次", reads.get() >= appends);
            assertEquals(40 + appends, cm.prepareForRequest(history).size());
        }
    }

    /** 历史改写来自不同线程时，作废次数一次都不能丢（丢了就等于有一次改写没让缓存失效） */
    @Test public void invalidationsFromSeveralThreadsAreAllCounted() throws Exception {
        final ContextManager cm = new ContextManager(1000000, 0.9, 50, new FakeLlmClient(), 0);
        final long before = cm.projectionEpochForTest();
        final int each = 5000;
        final CountDownLatch go = new CountDownLatch(1);
        Thread[] threads = new Thread[3];
        for (int t = 0; t < threads.length; t++) {
            threads[t] = new Thread(new Runnable() {
                @Override public void run() {
                    try { go.await(); } catch (InterruptedException stop) { return; }
                    for (int i = 0; i < each; i++) cm.clearObservedRequestTokens();
                }
            }, "invalidator-" + t);
            threads[t].start();
        }
        go.countDown();
        for (Thread t : threads) t.join();
        assertEquals(each * threads.length, cm.projectionEpochForTest() - before);
    }
}
