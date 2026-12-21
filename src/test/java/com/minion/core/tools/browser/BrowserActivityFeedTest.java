package com.minion.core.tools.browser;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

/** M4-A：弹窗与文件抽屉（50 条上限、去重、来源/内容/应答者、脱敏与脱敏 URL） */
public class BrowserActivityFeedTest {
    @Test public void dialogTracksSourceContentResponderAndDoesNotDuplicate() {
        BrowserActivityFeed feed = new BrowserActivityFeed();
        feed.dialogOpened("S1", "https://oa.example/secret?token=abc123&x=1", "confirm", "确定删除 2 条记录？\n请确认");
        feed.dialogAnswered("S1", "https://oa.example/secret?token=abc123&x=1", "confirm", "确定删除 2 条记录？\n请确认",
                "agent", "accept");
        List<BrowserActivityFeed.Entry> entries = feed.entries();
        assertEquals(1, entries.size());
        BrowserActivityFeed.Entry entry = entries.get(0);
        assertTrue(entry.isDialog());
        assertTrue("来源 URL 沿用审计脱敏（敏感参数打码）", entry.source.contains("oa.example"));
        assertFalse(entry.source.contains("abc123"));
        assertTrue("内容压缩换行", entry.message.contains("确定删除 2 条记录？ 请确认"));
        assertFalse(entry.message.contains("\n"));
        assertEquals("agent", entry.responder);
        assertEquals("accept", entry.result);
        assertTrue(entry.displayText().contains("来源："));
        assertTrue(entry.displayText().contains("应答：agent / accept"));
        assertFalse("不记 prompt 输入正文", entry.displayText().contains("promptText"));
    }

    @Test public void userCloseIsMarkedUserOnlyIfAgentDidNotAnswer() {
        BrowserActivityFeed feed = new BrowserActivityFeed();
        feed.dialogOpened("S1", "https://a.example", "alert", "hello");
        feed.dialogClosed("S1", "true");
        BrowserActivityFeed.Entry entry = feed.entries().get(0);
        assertEquals("user", entry.responder);
        assertEquals("accept", entry.result);

        feed.dialogOpened("S2", "https://a.example", "prompt", "name?");
        feed.dialogAnswered("S2", "https://a.example", "prompt", "name?", "agent", "dismiss");
        feed.dialogClosed("S2", "false");
        assertEquals("agent 应答后关闭事件不覆盖也不重复记", 2, feed.entries().size());
        boolean sawAgent = false;
        for (BrowserActivityFeed.Entry e : feed.entries())
            if ("prompt".equals(e.title)) { sawAgent = true; assertEquals("agent", e.responder); assertEquals("dismiss", e.result); }
        assertTrue(sawAgent);
    }

    @Test public void downloadsMergeByGuidAndKeepPathForFolderButton() {
        BrowserActivityFeed feed = new BrowserActivityFeed();
        String url = "https://oa.example/export?code=secret";
        feed.recordDownload("g1", url, "导出结果.xlsx", "inProgress", "");
        feed.recordDownload("g1", "", "", "completed", "/workspace/downloads/导出结果.xlsx");
        feed.recordDownload("g1", "", "", "completed", "/workspace/downloads/导出结果.xlsx");
        assertEquals("同一 guid 合并成一条", 1, feed.size());
        BrowserActivityFeed.Entry entry = feed.entries().get(0);
        assertTrue(entry.isDownload());
        assertEquals("导出结果.xlsx", entry.title);
        assertEquals("已完成", entry.status);
        assertEquals("/workspace/downloads/导出结果.xlsx", entry.path);
        assertTrue(entry.canOpenFolder());
        assertTrue(entry.displayText().contains("来源："));
        assertFalse(entry.source.contains("secret"));
    }

    @Test public void boundedTo50AndNewestFirst() {
        BrowserActivityFeed feed = new BrowserActivityFeed();
        for (int i = 0; i < 70; i++) feed.recordDownload("g" + i, "https://a.example/" + i, "f" + i + ".bin", "completed", "/tmp/f" + i);
        assertEquals(50, feed.size());
        assertEquals("最新一条在最上面", "f69.bin", feed.entries().get(0).title);
        assertEquals("f20.bin", feed.entries().get(49).title);
        assertEquals("/tmp/f20", feed.entries().get(49).path);
    }

    @Test public void longDialogMessageIsTruncatedAndControlCharsStripped() {
        BrowserActivityFeed feed = new BrowserActivityFeed();
        StringBuilder message = new StringBuilder();
        for (int i = 0; i < 400; i++) message.append("字");
        feed.dialogOpened("S", "https://a.example", "alert", "\u0000\u202E" + message);
        BrowserActivityFeed.Entry entry = feed.entries().get(0);
        assertFalse(entry.message.contains("\u0000"));
        assertFalse(entry.message.contains("\u202E"));
        assertTrue(entry.message.endsWith("…"));
        assertTrue(entry.message.length() <= BrowserActivityFeed.MAX_MESSAGE);
    }

    @Test public void evictingUnansweredPendingDialogAtFullCapacityDoesNotThrowConcurrentModification() {
        BrowserActivityFeed feed = new BrowserActivityFeed();
        try {
            // 选 a/b 两个会话键：HashMap 默认桶顺序 a(1) 在 b(2) 前，淘汰旧弹窗时旧实现先删 a 再取 b 必触发 CME
            feed.dialogOpened("a", "https://a.example", "alert", "旧弹窗还没人处理");
            feed.dialogOpened("b", "https://a.example", "alert", "新弹窗还没人处理");
            for (int i = 0; i < BrowserActivityFeed.MAX_ENTRIES - 2; i++)
                feed.recordDownload("g" + i, "https://a.example/" + i, "f" + i + ".bin", "completed", "/tmp/f" + i);
            assertEquals(BrowserActivityFeed.MAX_ENTRIES, feed.size());
            // 再加一条触发满额淘汰：pendingDialogs 里有两个未应答弹窗，淘汰最老那个时旧实现一边
            // for-each pendingDialogs 一边 remove，下一次 next() 会抛 ConcurrentModificationException
            feed.recordDownload("g-last", "https://a.example/last", "last.bin", "completed", "/tmp/last");
        } catch (RuntimeException unexpected) {
            fail("满额淘汰未应答弹窗不应抛异常: " + unexpected);
        }
        assertEquals(BrowserActivityFeed.MAX_ENTRIES, feed.size());
        boolean sawOld = false, sawNew = false;
        for (BrowserActivityFeed.Entry e : feed.entries()) {
            if (e.isDialog() && e.message.contains("旧弹窗")) sawOld = true;
            if (e.isDialog() && e.message.contains("新弹窗")) sawNew = true;
        }
        assertFalse("被淘汰的未应答弹窗不应留在列表", sawOld);
        assertTrue("未淘汰的较新弹窗应仍在列表", sawNew);
        feed.clear();
        assertEquals(0, feed.size());
    }
}
