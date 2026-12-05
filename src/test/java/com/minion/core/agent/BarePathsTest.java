package com.minion.core.agent;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 裸文本里的本机路径识别（Win7 内网适配开发文档 T7）。纯字符串判断，不做 IO；
 * 宁漏勿误：URL、域名、时间、代码里的路径、没有分隔符的文件名都不认。
 */
public class BarePathsTest {
    /** 用正斜杠写用例，按 Windows 反斜杠路径喂进去 */
    private static String w(String forwardSlashes) { return forwardSlashes.replace('/', (char) 92); }

    private static List<String> hrefs(String text) {
        List<String> out = new ArrayList<String>();
        for (BarePaths.Match m : BarePaths.find(text)) {
            assertEquals("链接目标就是原文片段本身", text.substring(m.start, m.end), m.href);
            out.add(m.href);
        }
        return out;
    }

    @Test public void windowsAbsolutePaths() {
        String path = w("D:/out/报关单.docx");
        assertEquals(java.util.Arrays.asList(path), hrefs("已保存到 " + path + "，请查收。"));
        assertEquals("半角标点同样截断", java.util.Arrays.asList(path), hrefs("saved to " + path + ", then check."));
        assertEquals("路径后面直接跟右括号不算路径", java.util.Arrays.asList(path), hrefs("（见 " + path + "）"));
        assertEquals("拖在带扩展名的路径末尾的括号组是注释", java.util.Arrays.asList(path), hrefs(path + "(共 3 页)"));
        assertEquals("文件名中间的括号属于路径", java.util.Arrays.asList(w("C:/工作/季度(终稿).xlsx")), hrefs("见 " + w("C:/工作/季度(终稿).xlsx") + "。"));
        assertEquals("目录名以括号结尾就留着", java.util.Arrays.asList(w("D:/输出(终稿)")), hrefs("见 " + w("D:/输出(终稿)") + " 这个目录"));
        assertEquals("盘符根目录", java.util.Arrays.asList("E:" + w("/")), hrefs("资料在 E:" + w("/") + " 下面"));
        assertEquals("目录", java.util.Arrays.asList(w("D:/projects/minion/docs")), hrefs("文档在 " + w("D:/projects/minion/docs") + " 里"));
    }

    @Test public void spacesJoinThePathOnlyWhenThePathClearlyContinues() {
        assertEquals(java.util.Arrays.asList(w("D:/My Docs/报告 v2.docx")), hrefs("见 " + w("D:/My Docs/报告 v2.docx") + " 请查收"));
        assertEquals("空格后面是句子就不吞", java.util.Arrays.asList(w("D:/out/a.docx")), hrefs("见 " + w("D:/out/a.docx") + " 请查收"));
        assertEquals("已经有扩展名就不再往后接", java.util.Arrays.asList(w("D:/out/a.docx")), hrefs("见 " + w("D:/out/a.docx") + " 说明.md"));
        assertEquals("版本号不是扩展名", java.util.Arrays.asList(w("D:/out/说明")), hrefs("见 " + w("D:/out/说明") + " v1.2 版本"));
    }

    @Test public void quotedPathsMayContainSpacesAndPunctuation() {
        String spaced = w("D:/My Docs/报告 (终稿) v2.docx");
        assertEquals(java.util.Arrays.asList(spaced), hrefs("已保存到 \"" + spaced + "\"，请查收"));
        assertEquals(java.util.Arrays.asList(spaced), hrefs("已保存到「" + spaced + "」"));
        assertEquals("引号要配对，不能跨行", java.util.Arrays.asList(w("D:/My")), hrefs("\"" + w("D:/My Docs") + "\n没有闭引号"));
    }

    @Test public void fileUris() {
        assertEquals(java.util.Arrays.asList("file:///D:/out/a%20b.docx"), hrefs("见 file:///D:/out/a%20b.docx"));
        assertEquals(java.util.Arrays.asList("file:///C:/工作/"), hrefs("见 file:///C:/工作/ 目录"));
    }

    @Test public void relativePathNeedASeparatorAndADeliveryExtension() {
        assertEquals(java.util.Arrays.asList("output/报告.docx"), hrefs("成果：output/报告.docx"));
        assertEquals(java.util.Arrays.asList(w("output/数据.xlsx")), hrefs("成果：" + w("output/数据.xlsx") + "。"));
        assertEquals(java.util.Arrays.asList("../out/a.pdf", "./b.odt"), hrefs("见 ../out/a.pdf 与 ./b.odt"));
        assertEquals("结尾句点不属于文件名", java.util.Arrays.asList("out/a.docx"), hrefs("见 out/a.docx."));
        assertTrue("没有分隔符的文件名不算路径", hrefs("见 AgentLoop.java 的说明").isEmpty());
        assertTrue("脚本 / 配置不以相对路径形式链接", hrefs("改了 src/a.py 和 pom.xml").isEmpty());
        assertTrue("纯单词之间的斜杠不算", hrefs("和/或 yes/no km/h").isEmpty());
    }

    @Test public void urlsDomainsAndTimesAreNotPaths() {
        assertTrue(hrefs("https://example.com/a.docx").isEmpty());
        assertTrue(hrefs("www.example.com/a.docx").isEmpty());
        assertTrue(hrefs("http://x:8080/y 10:30 a:b").isEmpty());
        assertTrue("盘符前面紧挨着单词字符或分隔符的不算", hrefs("xD:/a.docx a/" + w("/D:/b.docx")).isEmpty());
        assertTrue("mailto: 不是 file:", hrefs("mailto:a@b.docx").isEmpty());
    }

    @Test public void codeIsNotScanned() {
        String inCode = w("D:/out/a.docx");
        assertTrue("行内代码", hrefs("运行 `" + inCode + "`").isEmpty());
        assertTrue("围栏代码块", hrefs("```\n" + inCode + "\n```").isEmpty());
        assertTrue("波浪线围栏代码块", hrefs("~~~\n" + inCode + "\n~~~").isEmpty());
        assertEquals("代码块外的照常识别", java.util.Arrays.asList(inCode), hrefs("```\n别的\n```\n见 " + inCode));
        // 换成等长的空格：下标不变
        String text = "a `" + inCode + "` b";
        String masked = BarePaths.maskCode(text);
        assertEquals(text.length(), masked.length());
        assertEquals("a " + new String(new char[inCode.length() + 2]).replace('\0', ' ') + " b", masked);
    }

    @Test public void outputIsBoundedForUntrustedText() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < BarePaths.MAX_MATCHES * 2; i++) sb.append(w("D:/out/f")).append(i).append(".docx ");
        assertEquals(BarePaths.MAX_MATCHES, BarePaths.find(sb.toString()).size());
        assertTrue(BarePaths.find(null).isEmpty());
        assertTrue(BarePaths.find("").isEmpty());
        assertFalse(BarePaths.couldContain("没有任何路径的句子"));
    }
}
