package com.minion.core.context;

import com.minion.core.llm.Message;
import com.minion.core.security.ReadStateStore;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/** 压缩后重读最近文件的预算要随压缩线收缩（2026-12-01 审查）：固定 50K 时，压缩线不大的会话
 *  压缩后立刻又被重读内容顶过线，下一轮再压缩、同一批文件再重读。 */
public class CompactionRestoreBudgetTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test public void budgetShrinksWithTheCompactionLineAndKeepsAMargin() {
        assertEquals(CompactionRestore.DEFAULT_TOTAL_TOKEN_BUDGET, CompactionRestore.budgetFor(150_000, 20_000));
        assertEquals("150K 线上预算仍是上限", CompactionRestore.DEFAULT_TOTAL_TOKEN_BUDGET, CompactionRestore.budgetFor(100_000, 20_000));
        assertEquals(50_000 - 20_000 - 4096, CompactionRestore.budgetFor(50_000, 20_000));
        assertEquals("没有余量就不重读", 0, CompactionRestore.budgetFor(40_000, 38_000));
        assertEquals("压缩线未知时按默认", CompactionRestore.DEFAULT_TOTAL_TOKEN_BUDGET, CompactionRestore.budgetFor(0, 20_000));
    }

    @Test public void aSmallBudgetInjectsFewerFilesAndZeroInjectsNone() throws Exception {
        ReadStateStore store = new ReadStateStore();
        for (int i = 1; i <= 4; i++) {
            Path file = tmp.newFile("f" + i + ".txt").toPath();
            String body = repeat(i);
            Files.write(file, body.getBytes(StandardCharsets.UTF_8));
            store.record(ReadStateStore.keyOf(file), body, ReadStateStore.sha256(file), null,
                    Files.getLastModifiedTime(file).toMillis(), 0, 0, false, false);
            Thread.sleep(20);   // recentEntries 按 readAt 倒序，保证顺序确定（Windows 时钟粒度约 15ms）
        }
        List<Message> full = CompactionRestore.restoreRecentFiles(store, Collections.<Message>emptyList(), null);
        assertEquals(1, full.size());
        String text = full.get(0).content;
        for (int i = 1; i <= 4; i++) assertTrue(text.contains("f" + i + ".txt"));
        assertEquals(4, count(text, "=== "));

        // 预算刚好装得下两个文件。注意重读会刷新读状态（readAt 更新为现在），上一次全量重读把顺序颠倒了过来，
        // 所以期望顺序要以此刻的 recentEntries() 为准，而不是写死 f4、f3
        String[] order = new String[4];
        int at = 0;
        for (ReadStateStore.Entry e : store.recentEntries()) order[at++] = e.path;
        int twoFiles = TokenCounter.estimate(repeat(4)) + TokenCounter.estimate(repeat(3));
        String limited = CompactionRestore.restoreRecentFiles(store, Collections.<Message>emptyList(), null, twoFiles).get(0).content;
        assertEquals("预算装不下就不注入", 2, count(limited, "=== "));
        assertTrue(limited, limited.contains(order[0])); assertTrue(limited, limited.contains(order[1]));
        assertFalse(limited, limited.contains(order[2])); assertFalse(limited, limited.contains(order[3]));

        assertTrue("预算为 0：不重读最近文件",
                CompactionRestore.restoreRecentFiles(store, Collections.<Message>emptyList(), null, 0).isEmpty());
    }

    /** 用户固定到上下文的文件是明确选择：预算为 0 也照样重读，最近文件则不再注入 */
    @Test public void pinnedFilesDoNotDependOnTheRecentBudget() throws Exception {
        Path pinnedFile = tmp.newFile("pinned.txt").toPath();
        String body = repeat(9);
        Files.write(pinnedFile, body.getBytes(StandardCharsets.UTF_8));
        ReadStateStore store = new ReadStateStore();
        Path recentFile = tmp.newFile("recent.txt").toPath();
        Files.write(recentFile, repeat(1).getBytes(StandardCharsets.UTF_8));
        store.record(ReadStateStore.keyOf(recentFile), repeat(1), ReadStateStore.sha256(recentFile), null,
                Files.getLastModifiedTime(recentFile).toMillis(), 0, 0, false, false);
        List<Message> restored = CompactionRestore.restoreRecentFiles(store, Collections.<Message>emptyList(),
                Arrays.asList(pinnedFile.toString()), 0);
        assertEquals(1, restored.size());
        assertTrue(restored.get(0).content.contains("pinned.txt"));
        assertFalse(restored.get(0).content.contains("recent.txt"));
    }

    private static int count(String text, String part) {
        int n = 0;
        for (int i = text.indexOf(part); i >= 0; i = text.indexOf(part, i + part.length())) n++;
        return n;
    }

    private static String repeat(int marker) {
        StringBuilder sb = new StringBuilder("file " + marker + "\n");
        for (int i = 0; i < 150; i++) sb.append("line ").append(i).append(" of file ").append(marker).append(" with some words\n");
        return sb.toString();
    }
}
