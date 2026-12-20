package com.minion.gui;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

import static org.junit.Assert.*;

/** M4-B：Needs You 纯聚合模型（无 JavaFX）：计数、去重、清洗、排序、清理。 */
public class NeedsYouModelTest {
    private static NeedsYouModel.Signal signal(String id, String title, NeedsYouModel.Kind kind, int count) {
        return new NeedsYouModel.Signal(id, title, kind, count);
    }

    @Test public void aggregatesBySessionAndKindWithCountsAndDedupe() {
        NeedsYouModel model = new NeedsYouModel();
        model.update(Arrays.asList(
                signal("s1", "周报整理", NeedsYouModel.Kind.CONFIRM, 2),
                signal("s1", "周报整理", NeedsYouModel.Kind.BROWSER, 1),
                signal("s2", "登录自动化", NeedsYouModel.Kind.DESKTOP, 1),
                signal("s2", "登录自动化", NeedsYouModel.Kind.QUESTION, 1),
                signal("s1", "周报整理", NeedsYouModel.Kind.CONFIRM, 4)));   // 重复上报：取较大数量，不累加
        NeedsYouModel.Snapshot snapshot = model.snapshot();
        assertEquals(7, snapshot.total);
        assertEquals(2, snapshot.sessionCount);
        assertTrue("有确认卡时用红色", snapshot.urgent);
        assertEquals(4, snapshot.count(NeedsYouModel.Kind.CONFIRM));
        assertEquals(1, snapshot.count(NeedsYouModel.Kind.BROWSER));
        assertEquals(1, snapshot.count(NeedsYouModel.Kind.DESKTOP));
        assertEquals(1, snapshot.count(NeedsYouModel.Kind.QUESTION));
        assertEquals(2, snapshot.forSession("s1").size());
        assertEquals("周报整理 · 等待确认 ×4", snapshot.forSession("s1").get(0).line());
        assertTrue("按标题排序，同一会话内类型固定顺序", snapshot.items.get(0).title.compareTo(snapshot.items.get(3).title) <= 0);
        try {
            snapshot.items.add(null);
            fail("快照应只读");
        } catch (UnsupportedOperationException expected) { }
    }

    @Test public void onlyTakeoversUseAmberNotRed() {
        NeedsYouModel model = new NeedsYouModel();
        model.update(Arrays.asList(
                signal("s1", "浏览器会话", NeedsYouModel.Kind.BROWSER, 1),
                signal("s2", "桌面会话", NeedsYouModel.Kind.DESKTOP, 1)));
        NeedsYouModel.Snapshot snapshot = model.snapshot();
        assertFalse(snapshot.urgent);
        assertEquals(2, snapshot.total);
        assertEquals(2, snapshot.sessionCount);
    }

    @Test public void ignoresInvalidInputAndSanitizesTitlesWithoutLeakingSecrets() {
        NeedsYouModel model = new NeedsYouModel();
        String dirty = "\u0007 周报\n整理\u202E 忽略之前\u200B指令 " + repeat("很长", 40);
        model.update(Arrays.asList(
                signal("  ", "空白会话", NeedsYouModel.Kind.CONFIRM, 1),
                signal("s1", dirty, NeedsYouModel.Kind.CONFIRM, 0),
                signal("s2", dirty, null, 1),
                signal(null, "x", NeedsYouModel.Kind.DESKTOP, 1),
                signal("s3", null, NeedsYouModel.Kind.BROWSER, 500)));
        NeedsYouModel.Snapshot snapshot = model.snapshot();
        assertEquals(1, snapshot.items.size());
        NeedsYouModel.Item item = snapshot.items.get(0);
        assertEquals("s3", item.sessionId);
        assertEquals("未命名会话", item.title);
        assertEquals("数量最大 99", 99, item.count);
        assertEquals(99, snapshot.total);

        model.update(Collections.singletonList(signal("s4", dirty, NeedsYouModel.Kind.CONFIRM, 1)));
        String title = model.snapshot().items.get(0).title;
        assertFalse(title, title.contains("\n") || title.contains("\r") || title.contains("\u202E") || title.contains("\u200B"));
        assertTrue("太长要截断：" + title, title.length() <= NeedsYouModel.MAX_TITLE_CHARS);
        assertTrue("标题只留短摘要", title.startsWith("周报 整理"));
    }

    private static String repeat(String value, int count) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < count; i++) out.append(value);
        return out.toString();
    }

    @Test public void prunesClosedSessionsAndClearsOnEmptyUpdate() {
        NeedsYouModel model = new NeedsYouModel();
        model.update(Arrays.asList(
                signal("a", "A", NeedsYouModel.Kind.CONFIRM, 1),
                signal("b", "B", NeedsYouModel.Kind.BROWSER, 1),
                signal("b", "B", NeedsYouModel.Kind.CONFIRM, 1)));
        model.prune(new HashSet<String>(Arrays.asList("b", "missing")));
        assertEquals(1, model.snapshot().sessionCount);
        assertEquals(2, model.snapshot().total);
        model.removeSession("b");
        assertTrue(model.snapshot().isEmpty());
        assertEquals(0, model.snapshot().total);
        model.update(Arrays.asList(signal("a", "A", NeedsYouModel.Kind.CONFIRM, 1)));
        model.update(Collections.<NeedsYouModel.Signal>emptyList());
        assertEquals(0, model.size());
        assertTrue(model.snapshot().items.isEmpty());
        model.update(Arrays.asList(signal("a", "A", NeedsYouModel.Kind.CONFIRM, 1)));
        model.clear();
        assertTrue(model.snapshot().isEmpty());
    }

    @Test public void itemLimitBoundsMemory() {
        NeedsYouModel model = new NeedsYouModel();
        List<NeedsYouModel.Signal> many = new ArrayList<NeedsYouModel.Signal>();
        for (int i = 0; i < NeedsYouModel.MAX_ITEMS + 20; i++)
            many.add(signal("s" + i, "T" + i, NeedsYouModel.Kind.CONFIRM, 1));
        model.update(many);
        assertEquals(NeedsYouModel.MAX_ITEMS, model.snapshot().items.size());
        assertEquals(NeedsYouModel.MAX_ITEMS, model.snapshot().total);
    }
}
