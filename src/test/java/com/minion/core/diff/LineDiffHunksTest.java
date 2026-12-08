package com.minion.core.diff;

import com.minion.core.diff.LineDiff.Hunk;
import com.minion.core.diff.LineDiff.Result;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/** 对照里的变更块（W14，块级回滚用）：怎么分块、位置怎么给，纯函数 */
public class LineDiffHunksTest {

    private static List<String> lines(String... lines) {
        List<String> out = new ArrayList<String>();
        for (String line : lines) out.add(line);
        return out;
    }

    private static final List<String> BEFORE = lines("l1", "l2", "l3", "l4", "l5", "l6", "l7", "l8", "l9", "l10");
    private static final List<String> AFTER = lines("l1", "L2", "l3", "l4", "l5", "new a", "new b", "l6", "l7", "l8", "l10");

    @Test public void everyChangedRegionIsOneHunkWithZeroBasedRanges() {
        List<Hunk> hunks = LineDiff.of(BEFORE, AFTER).hunks;
        assertEquals("换了一行、插了两行、删了一行：三块", 3, hunks.size());

        Hunk replaced = hunks.get(0);
        assertEquals("-2,1 +2,1", replaced.toString());
        assertEquals(1, replaced.oldStart);
        assertEquals(1, replaced.oldCount);
        assertEquals(1, replaced.newStart);
        assertEquals(1, replaced.newCount);
        assertFalse(replaced.insertionOnly());
        assertFalse(replaced.deletionOnly());

        Hunk inserted = hunks.get(1);
        assertTrue(inserted.insertionOnly());
        assertEquals("插入位置 = 旧内容第 5 行之后", 5, inserted.oldStart);
        assertEquals(0, inserted.oldCount);
        assertEquals(5, inserted.newStart);
        assertEquals(2, inserted.newCount);

        Hunk deleted = hunks.get(2);
        assertTrue(deleted.deletionOnly());
        assertEquals(8, deleted.oldStart);
        assertEquals(1, deleted.oldCount);
        assertEquals(10, deleted.newStart);   // 新内容里 l8 在第 10 行（下标 9），删掉的位置在它后面
        assertEquals(0, deleted.newCount);
    }

    @Test public void hunksDoNotDependOnFoldingOrTheRowLimit() {
        Result folded = LineDiff.of(BEFORE, AFTER, 0, 3);
        assertTrue(folded.truncated);
        assertEquals("对照行只列了 3 行", 3, folded.rows.size());
        assertEquals("变更块还是那三块，位置一样", LineDiff.of(BEFORE, AFTER, 3, 3000).hunks.toString(), folded.hunks.toString());
    }

    /** 删除与新增之间没有未改动行隔开，就算一块（与对照行的分块一致） */
    @Test public void interleavedDeletesAndInsertsStayOneHunk() {
        List<Hunk> hunks = LineDiff.of(lines("l1", "l2", "l3"), lines("l1", "L2", "extra", "l3")).hunks;
        assertEquals(1, hunks.size());
        assertEquals("-2,1 +2,2", hunks.get(0).toString());
    }

    @Test public void identicalTextsHaveNoHunksAndATotalRewriteIsOneHunk() {
        assertTrue(LineDiff.of("a\n", "a\n").hunks.isEmpty());
        List<Hunk> all = LineDiff.of("a\nb\n", "x\ny\n").hunks;
        assertEquals(1, all.size());
        assertEquals("-1,2 +1,2", all.get(0).toString());
    }

    /** 太长的中段不再逐行对齐、按整段替换处理：同样是一整块，位置照样对 */
    @Test public void oversizedInputsStillGiveOneUsableHunk() {
        List<String> before = new ArrayList<String>(), after = new ArrayList<String>();
        for (int i = 0; i < 2100; i++) { before.add("old " + i); after.add("new " + i); }
        List<Hunk> hunks = LineDiff.of(before, after).hunks;
        assertEquals(1, hunks.size());
        assertEquals(0, hunks.get(0).oldStart);
        assertEquals(2100, hunks.get(0).oldCount);
        assertEquals(0, hunks.get(0).newStart);
        assertEquals(2100, hunks.get(0).newCount);
    }

    @Test public void theHunkListIsReadOnly() {
        List<Hunk> hunks = LineDiff.of(BEFORE, AFTER).hunks;
        try { hunks.clear(); fail("对照结果是只读的"); }
        catch (UnsupportedOperationException expected) { assertEquals(3, hunks.size()); }
    }
}
