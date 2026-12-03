package com.minion.core.agent;

import org.junit.Test;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.*;

/** 开发说明《多子 Agent 长任务可靠性修复》§5.4：base/ours/theirs 三方合并的决策矩阵 */
public class ThreeWayMergeTest {
    private static byte[] utf8(String s) { return s.getBytes(StandardCharsets.UTF_8); }
    private static String str(byte[] b) { return new String(b, StandardCharsets.UTF_8); }

    @Test public void noChangeTheirsOnlyAndOursOnly() {
        ThreeWayMerge.Result same = ThreeWayMerge.merge(utf8("a\nb\n"), utf8("a\nb\n"), utf8("a\nb\n"));
        assertEquals(ThreeWayMerge.Status.NO_CHANGE, same.status);
        ThreeWayMerge.Result theirs = ThreeWayMerge.merge(utf8("a\nb\n"), utf8("a\nb\n"), utf8("a\nB\n"));
        assertEquals(ThreeWayMerge.Status.TAKE_THEIRS, theirs.status);
        assertEquals("a\nB\n", str(theirs.merged));
        ThreeWayMerge.Result ours = ThreeWayMerge.merge(utf8("a\nb\n"), utf8("A\nb\n"), utf8("a\nb\n"));
        assertEquals(ThreeWayMerge.Status.KEEP_OURS, ours.status);
        assertEquals("A\nb\n", str(ours.merged));
    }

    @Test public void differentRegionsMergeAutomatically() {
        ThreeWayMerge.Result r = ThreeWayMerge.merge(utf8("l1\nl2\nl3\nl4\nl5\n"), utf8("L1\nl2\nl3\nl4\nl5\n"), utf8("l1\nl2\nl3\nl4\nL5\n"));
        assertEquals(ThreeWayMerge.Status.MERGED, r.status);
        assertEquals("L1\nl2\nl3\nl4\nL5\n", str(r.merged));
        // 一边插入、另一边改别处
        ThreeWayMerge.Result inserted = ThreeWayMerge.merge(utf8("a\nb\nc\n"), utf8("a\na1\nb\nc\n"), utf8("a\nb\nC\n"));
        assertEquals(ThreeWayMerge.Status.MERGED, inserted.status);
        assertEquals("a\na1\nb\nC\n", str(inserted.merged));
    }

    @Test public void sameLineConflictIsNotWritten() {
        ThreeWayMerge.Result r = ThreeWayMerge.merge(utf8("a\nb\nc\n"), utf8("a\nOURS\nc\n"), utf8("a\nTHEIRS\nc\n"));
        assertEquals(ThreeWayMerge.Status.CONFLICT, r.status);
        assertEquals(1, r.conflicts);
        String preview = str(r.merged);
        assertTrue(preview, preview.contains("<<<<<<< ours"));
        assertTrue(preview, preview.contains("OURS\n======="));
        assertTrue(preview, preview.contains(">>>>>>> theirs"));
        assertTrue(preview, preview.contains("THEIRS"));
        // 两边改成一样的：不算冲突
        ThreeWayMerge.Result agreed = ThreeWayMerge.merge(utf8("a\nb\nc\n"), utf8("a\nSAME\nc\n"), utf8("a\nSAME\nc\n"));
        assertEquals(ThreeWayMerge.Status.NO_CHANGE, agreed.status);
    }

    @Test public void adjacentInsertionsAtTheSamePointConflict() {
        ThreeWayMerge.Result r = ThreeWayMerge.merge(utf8("a\nb\n"), utf8("a\nours-ins\nb\n"), utf8("a\ntheirs-ins\nb\n"));
        assertEquals(ThreeWayMerge.Status.CONFLICT, r.status);
        assertEquals(1, r.conflicts);
    }

    @Test public void crlfGbkBomAndBinary() throws Exception {
        // CRLF：按 ours 的换行风格输出
        ThreeWayMerge.Result crlf = ThreeWayMerge.merge("a\r\nb\r\nc\r\n".getBytes(StandardCharsets.UTF_8), "A\r\nb\r\nc\r\n".getBytes(StandardCharsets.UTF_8), "a\r\nb\r\nC\r\n".getBytes(StandardCharsets.UTF_8));
        assertEquals(ThreeWayMerge.Status.MERGED, crlf.status);
        assertEquals("A\r\nb\r\nC\r\n", str(crlf.merged));
        // BOM 保留
        byte[] bom = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
        byte[] oursBom = concat(bom, utf8("A\nb\nc\n"));
        ThreeWayMerge.Result withBom = ThreeWayMerge.merge(utf8("a\nb\nc\n"), oursBom, utf8("a\nb\nC\n"));
        assertEquals(ThreeWayMerge.Status.MERGED, withBom.status);
        assertTrue(withBom.merged[0] == (byte) 0xEF && withBom.merged[1] == (byte) 0xBB);
        assertEquals("A\nb\nC\n", str(withBom.merged).substring(1));
        // GBK：中文两处不同改动能合并，输出仍是 GBK
        Charset gbk = Charset.forName("GBK");
        byte[] base = "第一行\n第二行\n第三行\n".getBytes(gbk), o = "第1行\n第二行\n第三行\n".getBytes(gbk), t = "第一行\n第二行\n第3行\n".getBytes(gbk);
        ThreeWayMerge.Result g = ThreeWayMerge.merge(base, o, t);
        assertEquals(ThreeWayMerge.Status.MERGED, g.status);
        assertEquals("第1行\n第二行\n第3行\n", new String(g.merged, gbk));
        // 二进制两边都改：不合并
        byte[] bin = {0, 1, 2, 0, 3};
        ThreeWayMerge.Result binary = ThreeWayMerge.merge(bin, new byte[] {0, 1, 9, 0, 3}, new byte[] {0, 1, 2, 0, 9});
        assertEquals(ThreeWayMerge.Status.BINARY_CONFLICT, binary.status);
        // 二进制只有 theirs 改：整文件采用
        assertEquals(ThreeWayMerge.Status.TAKE_THEIRS, ThreeWayMerge.merge(bin, bin, new byte[] {0, 1, 2, 0, 9}).status);
    }

    @Test public void noBaseWithExistingDifferentTargetIsAConflict() {
        ThreeWayMerge.Result r = ThreeWayMerge.merge(null, utf8("用户后来写的内容\n"), utf8("子Agent产物\n"));
        assertEquals(ThreeWayMerge.Status.CONFLICT, r.status);
        assertTrue(r.summary, r.summary.contains("没有派发基线"));
        // 目标不存在（ours 为空）且 theirs 有内容：采用 theirs
        assertEquals(ThreeWayMerge.Status.TAKE_THEIRS, ThreeWayMerge.merge(null, new byte[0], utf8("新文件\n")).status);
    }

    private static byte[] concat(byte[] a, byte[] b) { byte[] out = new byte[a.length + b.length]; System.arraycopy(a, 0, out, 0, a.length); System.arraycopy(b, 0, out, a.length, b.length); return out; }
}
