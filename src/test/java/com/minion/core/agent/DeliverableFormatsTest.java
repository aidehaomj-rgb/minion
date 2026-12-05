package com.minion.core.agent;

import org.junit.Test;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.Assert.*;

/**
 * “什么算面向用户的交付文件”只有这一份定义：工具写出的文件算不算交付、脚本 stdout 的措辞回执与兜底扫描、
 * F4 手动扫描全部引用它。此前三处各写一份，OFD / 书生 GD 在两条兜底路径里都不认
 * （Win7 内网适配开发文档 T9）。
 */
public class DeliverableFormatsTest {
    private static final String SEP = String.valueOf((char) 92);   // Windows 路径分隔符

    @Test public void theSetIsTheUserFacingListPlusHtml() {
        Set<String> expected = new HashSet<String>(Arrays.asList(
                "md", "markdown", "txt", "html", "htm", "doc", "docx", "pdf", "ofd", "gd", "ppt", "pptx",
                "xls", "xlsx", "csv", "png", "jpg", "jpeg", "gif", "bmp", "rtf", "odt", "ods", "odp"));
        assertEquals(expected, DeliverableFormats.all());
        // 开发文档说 userFacingDelivery 是“23 种”，实际逐个数是 22 种；加上 html / htm 共 24 种
        assertEquals("AgentLoop.userFacingDelivery 的 22 种 + 预览支持的 html / htm", 24, DeliverableFormats.all().size());
    }

    @Test public void extensionIsTakenAfterTheLastSeparatorCaseInsensitively() {
        assertTrue(DeliverableFormats.isDeliverable("D:" + SEP + "out" + SEP + "报关单.OFD"));
        assertTrue(DeliverableFormats.isDeliverable("docs/书生.gd"));
        assertTrue(DeliverableFormats.isDeliverable("notes.MARKDOWN"));
        assertTrue(DeliverableFormats.isDeliverable("网页.htm"));
        assertTrue(DeliverableFormats.isDeliverable("x.jpeg"));
        assertTrue(DeliverableFormats.isDeliverable(".txt"));           // 与旧 userFacingDelivery 一致
        assertFalse("扩展名在目录名里不算", DeliverableFormats.isDeliverable("dir.doc" + SEP + "name"));
        assertFalse(DeliverableFormats.isDeliverable("a/b/noext"));
        assertFalse(DeliverableFormats.isDeliverable("a/b/"));
        assertFalse(DeliverableFormats.isDeliverable("file."));
        assertFalse(DeliverableFormats.isDeliverable(""));
        assertFalse(DeliverableFormats.isDeliverable(null));
    }

    @Test public void fallbackScanSkipsOnlyTheTextFormatFoundInEveryCodeTree() {
        assertTrue(DeliverableFormats.isFallbackDeliverable("报关单.ofd"));
        assertTrue(DeliverableFormats.isFallbackDeliverable("合同.rtf"));
        assertTrue(DeliverableFormats.isFallbackDeliverable("说明.md"));       // 兜底以前就认 .md
        assertTrue(DeliverableFormats.isFallbackDeliverable("网页.html"));
        assertFalse("requirements.txt 这类文件一条 ls 就能刷满成果列表：.txt 只走措辞回执，不走裸路径",
                DeliverableFormats.isFallbackDeliverable("requirements.txt"));
    }

    @Test public void receiptRegexIsBuiltFromTheSameTokens() {
        assertEquals("md|markdown|txt|html?|docx?|pdf|ofd|gd|pptx?|xlsx?|csv|png|jpe?g|gif|bmp|rtf|odt|ods|odp",
                DeliverableFormats.RECEIPT_ALTERNATION);
        // 紧凑写法展开后与完整集合一一对应，没有多也没有少
        Set<String> expanded = new TreeSet<String>();
        for (String token : DeliverableFormats.RECEIPT_ALTERNATION.split("\\|")) expanded.addAll(DeliverableFormats.expand(token));
        assertEquals(DeliverableFormats.all(), expanded);
    }
}
