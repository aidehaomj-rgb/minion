package com.minion.gui.chat;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/**
 * Win7 内网适配开发文档 T7：模型直接写路径（没写成 Markdown 链接）时，回复里的本机路径也变成可点击的链接。
 * 识别只看字符串，不做任何 IO；点开之后的校验仍在 LocalFileLinks。
 */
public class MarkdownRendererBarePathTest {
    /** 用正斜杠写用例，按 Windows 反斜杠路径喂进去 */
    private static String w(String forwardSlashes) { return forwardSlashes.replace('/', (char) 92); }

    private static List<MarkdownRenderer.Span> spansOf(String markdown) {
        List<MarkdownRenderer.Span> out = new ArrayList<MarkdownRenderer.Span>();
        for (MarkdownRenderer.Block block : MarkdownRenderer.parse(markdown)) out.addAll(block.spans);
        return out;
    }

    private static List<String> hrefs(String markdown) {
        List<String> out = new ArrayList<String>();
        for (MarkdownRenderer.Span span : spansOf(markdown)) if (span.href != null) out.add(span.href);
        return out;
    }

    private static String text(String markdown) {
        StringBuilder sb = new StringBuilder();
        for (MarkdownRenderer.Span span : spansOf(markdown)) sb.append(span.text);
        return sb.toString();
    }

    @Test public void windowsAbsolutePathsBecomeLinks() {
        String path = w("D:/out/报关单.docx");
        assertEquals(java.util.Arrays.asList(path), hrefs("已保存到 " + path + "，请查收。"));
        assertEquals("原文一字不改", "已保存到 " + path + "，请查收。", text("已保存到 " + path + "，请查收。"));
        // 带空格的路径：空格后面跟着分隔符或扩展名才继续，所以不会被截断也不会把后半句吞进去
        String spaced = w("D:/My Docs/报告 v2.docx");
        assertEquals(java.util.Arrays.asList(spaced), hrefs("见 " + spaced + " 请查收"));
        assertEquals(java.util.Arrays.asList(w("C:/工作/季度(终稿).xlsx")), hrefs("（见 " + w("C:/工作/季度(终稿).xlsx") + "）"));
        assertEquals("盘符根目录也是路径", java.util.Arrays.asList("E:" + w("/")), hrefs("资料在 E:" + w("/") + " 下面"));
    }

    @Test public void relativePathsWithADeliveryExtensionBecomeLinks() {
        assertEquals(java.util.Arrays.asList("output/报告.docx"), hrefs("成果：output/报告.docx"));
        assertEquals(java.util.Arrays.asList(w("output/数据.xlsx")), hrefs("成果：" + w("output/数据.xlsx") + "。"));
        assertEquals(java.util.Arrays.asList("site/网页.html", "slides/幻灯.odp"), hrefs("生成了 site/网页.html 和 slides/幻灯.odp"));
        assertTrue("不带分隔符的文件名不算相对路径", hrefs("生成了 网页.html").isEmpty());
    }

    @Test public void fileUrisBecomeLinks() {
        assertEquals(java.util.Arrays.asList("file:///D:/out/a%20b.docx"), hrefs("见 file:///D:/out/a%20b.docx"));
    }

    @Test public void urlsEmailsTimesAndOrdinaryWordsAreLeftAlone() {
        assertTrue(hrefs("https://example.com/a.docx").isEmpty());
        assertTrue(hrefs("www.example.com/a.docx").isEmpty());
        assertTrue(hrefs("http://x:8080/y 和 10:30 开会").isEmpty());
        assertTrue("没有分隔符的文件名不算路径", hrefs("见 AgentLoop.java 的说明").isEmpty());
        assertTrue("脚本 / 配置不以相对路径形式链接", hrefs("改了 src/a.py 和 pom.xml").isEmpty());
        assertTrue("纯单词之间的斜杠不算", hrefs("和/或、yes/no、km/h").isEmpty());
    }

    @Test public void codeRealLinksAndLineReferencesAreNotTouched() {
        assertTrue("行内代码不链接化", hrefs("行内代码 `" + w("D:/out/a.docx") + "` 不动").isEmpty());
        assertTrue("代码块不链接化", hrefs("```\n" + w("D:/out/a.docx") + "\n```").isEmpty());
        assertEquals(java.util.Arrays.asList(w("D:/out/a.docx")), hrefs("[报告](" + w("D:/out/a.docx") + ")"));
        // 路径:行号 仍走原来的 #L 链接，不会再被裸路径规则重复识别
        assertEquals(java.util.Arrays.asList("src/a.py#L31"), hrefs("出在 src/a.py:31"));
        assertEquals(java.util.Arrays.asList(w("D:/work/Main.java") + "#L7"), hrefs("看 " + w("D:/work/Main.java") + ":7"));
    }

    @Test public void plainTextCopyDoesNotRepeatThePath() {
        String path = w("D:/out/报关单.docx");
        assertEquals("已保存到 " + path + "，请查收。", MarkdownRenderer.toPlainText("已保存到 " + path + "，请查收。"));
    }
}
