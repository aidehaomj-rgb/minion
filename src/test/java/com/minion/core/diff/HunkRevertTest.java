package com.minion.core.diff;

import com.minion.core.diff.LineDiff.Hunk;
import org.junit.Test;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.Assert.*;

/** 变更块的反向套用（W14）：在字节上做，块以外一个字节不动；换回的行跟着现在的文件走换行符 */
public class HunkRevertTest {

    private static final String HEAD = "l1\nl2\nl3\nl4\nl5\nl6\nl7\nl8\nl9\nl10\n";
    private static final String WORK = "l1\nL2\nl3\nl4\nl5\nnew a\nnew b\nl6\nl7\nl8\nl10\nlast\n";

    private static byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }

    private static String text(byte[] data) { return new String(data, StandardCharsets.UTF_8); }

    private static byte[] concat(byte[] first, byte[] second) {
        byte[] out = new byte[first.length + second.length];
        System.arraycopy(first, 0, out, 0, first.length);
        System.arraycopy(second, 0, out, first.length, second.length);
        return out;
    }

    private static List<Hunk> hunks(String head, String work) { return LineDiff.of(head, work).hunks; }

    @Test public void revertingEveryHunkInReverseOrderGivesBackTheOriginalBytes() {
        byte[] head = bytes(HEAD), work = bytes(WORK);
        List<Hunk> hunks = hunks(HEAD, WORK);
        assertEquals("换了一行、插了两行、删了一行、末尾又加了一行：四块", 4, hunks.size());
        byte[] now = work;
        for (int i = hunks.size() - 1; i >= 0; i--) now = HunkRevert.revert(now, head, hunks.get(i));
        assertArrayEquals(head, now);
    }

    @Test public void eachHunkOnlyTouchesItsOwnLines() {
        byte[] head = bytes(HEAD), work = bytes(WORK);
        List<Hunk> hunks = hunks(HEAD, WORK);
        assertEquals("只换回被改的那一行", "l1\nl2\nl3\nl4\nl5\nnew a\nnew b\nl6\nl7\nl8\nl10\nlast\n",
                text(HunkRevert.revert(work, head, hunks.get(0))));
        assertEquals("只拿掉插入的两行", "l1\nL2\nl3\nl4\nl5\nl6\nl7\nl8\nl10\nlast\n",
                text(HunkRevert.revert(work, head, hunks.get(1))));
        assertEquals("只把删掉的那一行放回来", "l1\nL2\nl3\nl4\nl5\nnew a\nnew b\nl6\nl7\nl8\nl9\nl10\nlast\n",
                text(HunkRevert.revert(work, head, hunks.get(2))));
    }

    /** 不解码再编码：GBK 之类的内容重编码可能悄悄改字节。这里中文那几行的字节必须原样留着 */
    @Test public void bytesOutsideTheHunkAreNeverReencoded() {
        byte[] chinese = "第一行\n第二行\n".getBytes(Charset.forName("GBK"));
        try {
            StandardCharsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(chinese));
            fail("这个夹具应当不是合法 UTF-8（否则说明不了“不重编码”）");
        } catch (java.nio.charset.CharacterCodingException expected) { }
        byte[] head = concat(chinese, bytes("x\n")), work = concat(chinese, bytes("y\n"));
        Hunk hunk = hunks(text(head), text(work)).get(0);
        assertArrayEquals(head, HunkRevert.revert(work, head, hunk));
    }

    @Test public void restoredLinesFollowTheLineEndingOfTheCurrentFile() {
        byte[] lfHead = bytes("a\nb\nc\n"), crlfWork = bytes("a\r\nB\r\nc\r\n");
        assertEquals("现在的文件用 CRLF：换回的行也改成 CRLF", "a\r\nb\r\nc\r\n",
                text(HunkRevert.revert(crlfWork, lfHead, hunks(text(lfHead), text(crlfWork)).get(0))));
        byte[] crlfHead = bytes("a\r\nb\r\nc\r\n"), lfWork = bytes("a\nB\nc\n");
        assertEquals("反过来同理", "a\nb\nc\n",
                text(HunkRevert.revert(lfWork, crlfHead, hunks(text(crlfHead), text(lfWork)).get(0))));
    }

    @Test public void aMissingFinalNewlineIsPreserved() {
        assertEquals("a\nb", text(HunkRevert.revert(bytes("a\nB"), bytes("a\nb"), hunks("a\nb", "a\nB").get(0))));
        assertEquals("末行是新加的：拿掉后文件以换行结尾", "a\n",
                text(HunkRevert.revert(bytes("a\nnew"), bytes("a\n"), hunks("a\n", "a\nnew").get(0))));
        assertEquals("末行被删了：放回来，仍然没有换行", "a\nb",
                text(HunkRevert.revert(bytes("a\n"), bytes("a\nb"), hunks("a\nb", "a\n").get(0))));
    }

    @Test public void hunksThatDoNotFitTheContentAreRefused() {
        try { HunkRevert.revert(bytes("a\n"), bytes("b\n"), new Hunk(0, 1, 5, 1)); fail("新内容只有 1 行，块却说从第 6 行开始"); }
        catch (IllegalArgumentException expected) { assertTrue(expected.getMessage(), expected.getMessage().contains("对不上")); }
        try { HunkRevert.revert(bytes("a\n"), bytes("b\n"), new Hunk(0, 9, 0, 1)); fail("原内容只有 1 行"); }
        catch (IllegalArgumentException expected) { }
        try { HunkRevert.revert(bytes("a\n"), bytes("b\n"), null); fail("没有块"); }
        catch (IllegalArgumentException expected) { }
    }

    @Test public void unitsKeepEachLinesOwnTerminatorAndAgreeWithTheTextSplit() {
        List<byte[]> units = HunkRevert.units(bytes("a\r\nb\nc"));
        assertEquals(3, units.size());
        assertArrayEquals(bytes("a\r\n"), units.get(0));
        assertArrayEquals(bytes("b\n"), units.get(1));
        assertArrayEquals(bytes("c"), units.get(2));
        assertTrue(HunkRevert.units(null).isEmpty());
        assertTrue(HunkRevert.units(new byte[0]).isEmpty());
        assertTrue(HunkRevert.usesCrLf(bytes("a\r\nb\r\nc\n")));
        assertFalse("CRLF 与 LF 各半：不算 CRLF", HunkRevert.usesCrLf(bytes("a\r\nb\n")));
        assertFalse(HunkRevert.usesCrLf(new byte[0]));
        for (String sample : new String[] {"", "\n", "a", "a\n", "a\r\n", "a\r\n\r\nb", "\n\n\n", "中文\n"}) {
            assertEquals("[" + sample + "] 按行切出来的行数要与对照用的切法一致",
                    LineDiff.lines(sample).size(), HunkRevert.units(bytes(sample)).size());
            byte[] back = new byte[0];
            for (byte[] unit : HunkRevert.units(bytes(sample))) back = concat(back, unit);
            assertArrayEquals(bytes(sample), back);
        }
    }
}
