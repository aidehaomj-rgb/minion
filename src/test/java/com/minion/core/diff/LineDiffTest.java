package com.minion.core.diff;

import com.minion.core.diff.LineDiff.Result;
import com.minion.core.diff.LineDiff.Row;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/** 行级差异（路线图 T08）：对齐、行内变化、折叠、统计与退化，纯函数 */
public class LineDiffTest {
    private static List<String> lines(String... lines) {
        List<String> out = new ArrayList<String>();
        for (String line : lines) out.add(line);
        return out;
    }

    private static String signs(Result result) {
        StringBuilder out = new StringBuilder();
        for (Row row : result.rows) out.append(row.sign);
        return out.toString();
    }

    @Test public void identicalTextsHaveNoChangesAndAreListedAsTheyAre() {
        Result result = LineDiff.of("a\nb\n", "a\nb\n");
        assertTrue(result.identical());
        assertEquals("  ", signs(result));
        assertEquals(0, result.added);
        assertEquals(0, result.removed);
        assertFalse(result.truncated);
    }

    @Test public void pureInsertionsAndDeletionsAreCountedWithLineNumbers() {
        Result inserted = LineDiff.of(lines("a", "b"), lines("a", "b", "c"), 3, 100);
        assertEquals("  +", signs(inserted));
        assertEquals(1, inserted.added);
        assertEquals(0, inserted.removed);
        Row row = inserted.rows.get(2);
        assertEquals('+', row.sign);
        assertEquals("旧行号留空、新行号是 3", 0, row.oldNumber);
        assertEquals(3, row.newNumber);
        Result deleted = LineDiff.of(lines("a", "b", "c"), lines("a", "c"), 3, 100);
        assertEquals(" - ", signs(deleted));
        assertEquals(0, deleted.added);
        assertEquals(1, deleted.removed);
        assertEquals(2, deleted.rows.get(1).oldNumber);
        assertEquals(0, deleted.rows.get(1).newNumber);
        assertEquals("空文件对新文件", 2, LineDiff.of("", "x\ny").added);
        assertEquals("旧文件对空文件", 2, LineDiff.of("x\ny", "").removed);
    }

    @Test public void aChangedLineBecomesAPairedDeleteAndInsertWithTheInlineChangeMarked() {
        Result result = LineDiff.of(lines("a", "b", "c"), lines("a", "B", "c", "d"), 3, 100);
        assertEquals(" -+ +", signs(result));
        assertEquals(2, result.added);
        assertEquals(1, result.removed);
        Row del = result.rows.get(1), ins = result.rows.get(2);
        assertEquals('-', del.sign);
        assertEquals("b", del.text);
        assertEquals(2, del.oldNumber);
        assertEquals('+', ins.sign);
        assertEquals(0, ins.oldNumber);
        assertEquals(2, ins.newNumber);
        assertEquals(0, del.changeStart);
        assertEquals(1, del.changeEnd);
    }

    @Test public void inlineChangeCoversOnlyTheDifferingMiddle() {
        int[] span = LineDiff.change("int count = 1;", "int count = 12;");
        assertEquals("公共前缀到“1”为止", 13, span[0]);
        assertEquals("旧行里没有多出来的字符，变化区间为空；新行里多出的“2”由新行自己标", 13, span[1]);
        assertArrayEquals(new int[] {13, 14}, LineDiff.change("int count = 12;", "int count = 1;"));
        assertArrayEquals(new int[] {-1, -1}, LineDiff.change("same", "same"));
        assertArrayEquals(new int[] {0, 0}, LineDiff.change("", "added"));
        assertArrayEquals(new int[] {3, 4}, LineDiff.change("abcx", "abc"));
    }

    @Test public void longUnchangedRunsAreFoldedKeepingThreeLinesAroundEachChange() {
        List<String> before = new ArrayList<String>(), after = new ArrayList<String>();
        for (int i = 1; i <= 20; i++) { before.add("l" + i); after.add(i == 10 ? "CHANGED" : "l" + i); }
        Result result = LineDiff.of(before, after);
        assertEquals(".   -+   .", signs(result));
        assertEquals("开头只留最后 3 行", 6, result.rows.get(0).skipped);
        assertEquals("l7", result.rows.get(1).text);
        assertEquals("结尾只留开头 3 行", 7, result.rows.get(result.rows.size() - 1).skipped);
        assertEquals("l13", result.rows.get(result.rows.size() - 2).text);
        assertEquals("统计是完整的", 1, result.added);
        assertEquals(1, result.removed);
    }

    @Test public void aRunBetweenTwoChangesKeepsThreeLinesOnBothSides() {
        List<String> before = new ArrayList<String>(), after = new ArrayList<String>();
        for (int i = 0; i < 14; i++) { before.add("r" + i); after.add(i == 0 || i == 13 ? "x" + i : "r" + i); }
        Result result = LineDiff.of(before, after);
        assertEquals("-+   .   -+", signs(result));
        assertEquals("中间一段 12 行未改动，两端各留 3 行", 6, result.rows.get(5).skipped);
    }

    @Test public void shortUnchangedRunsAreNotFolded() {
        Result result = LineDiff.of(lines("a", "b", "c", "d", "e", "f", "g"), lines("a", "b", "c", "d", "e", "f", "G"), 3, 100);
        assertEquals("      -+", signs(result));
    }

    @Test public void splittingLinesUnderstandsBothLineEndingsAndATrailingNewline() {
        assertEquals(lines("a", "b"), LineDiff.lines("a\r\nb\n"));
        assertEquals(lines("a", "b"), LineDiff.lines("a\nb"));
        assertEquals(lines("a", "", "b"), LineDiff.lines("a\n\nb"));
        assertEquals(0, LineDiff.lines("").size());
        assertEquals(0, LineDiff.lines(null).size());
        assertEquals(1, LineDiff.lines("\n").size());
    }

    @Test public void theListingIsCappedButTheCountsStayComplete() {
        List<String> before = new ArrayList<String>(), after = new ArrayList<String>();
        for (int i = 0; i < 100; i++) { before.add("old" + i); after.add("new" + i); }
        Result result = LineDiff.of(before, after, 3, 10);
        assertTrue(result.truncated);
        assertEquals(10, result.rows.size());
        assertEquals(100, result.added);
        assertEquals(100, result.removed);
    }

    @Test public void hugeMiddlesFallBackToWholeReplacementInsteadOfHanging() {
        List<String> before = new ArrayList<String>(), after = new ArrayList<String>();
        for (int i = 0; i < 3000; i++) { before.add("old" + i); after.add("new" + i); }
        long started = System.nanoTime();
        Result result = LineDiff.of(before, after);
        assertTrue("超出对齐规模也要很快", System.nanoTime() - started < 5_000_000_000L);
        assertEquals(3000, result.added);
        assertEquals(3000, result.removed);
        assertTrue(result.truncated);
        assertEquals('-', result.rows.get(0).sign);
    }

    @Test public void textDetectionRejectsBinaryBrokenUtf8AndOversizedInput() {
        assertTrue(LineDiff.textual("héllo 中文".getBytes(StandardCharsets.UTF_8), 1024));
        assertTrue("空文件算文本", LineDiff.textual(new byte[0], 1024));
        assertFalse(LineDiff.textual(null, 1024));
        assertFalse("NUL 是二进制的标志", LineDiff.textual(new byte[] {0x41, 0x00, 0x42}, 1024));
        assertFalse("非法 UTF-8", LineDiff.textual(new byte[] {(byte) 0xC3, 0x28}, 1024));
        assertFalse("超过上限", LineDiff.textual("abc".getBytes(StandardCharsets.UTF_8), 2));
    }
}
