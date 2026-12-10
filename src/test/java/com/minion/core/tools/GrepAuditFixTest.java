package com.minion.core.tools;

import com.google.gson.JsonObject;
import com.minion.core.tools.search.RipgrepSidecar;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

/**
 * 审计 P1 #1～#3（2026-12-09）：files_with_matches / count 模式漏判 head_limit；rg 的 -g 顺序与 glob+type 并集；
 * path 指向单个文件时跳过 rg。
 */
public class GrepAuditFixTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private GrepTool tool() {
        Workspace ws = new Workspace(tmp.getRoot().getPath());
        return new GrepTool(ws);
    }

    private JsonObject args(String json) {
        return com.google.gson.JsonParser.parseString(json).getAsJsonObject();
    }

    private void file(String name, String content) throws Exception {
        Path p = tmp.newFolder().toPath().getParent().resolve(name);
        Files.createDirectories(p.getParent());
        Files.write(p, content.getBytes(StandardCharsets.UTF_8));
    }

    /** 输出里的条目行数（去掉末尾那条“... 共 N 条”的说明） */
    private static int entries(String output) {
        int n = 0;
        for (String line : output.split("\n"))
            if (!line.trim().isEmpty() && !line.startsWith("...")) n++;
        return n;
    }

    /** #1：head_limit / maxResults 对 files_with_matches / count 同样生效，超出的交代总数和落盘位置 */
    @Test public void headLimitAppliesToFilesAndCountModesToo() throws Exception {
        for (int i = 1; i <= 5; i++) file("lim/f" + i + ".txt", "hit\n");
        for (String mode : new String[]{"files_with_matches", "count"}) {
            ToolResult limited = tool().execute(args(
                    "{\"pattern\":\"hit\",\"output_mode\":\"" + mode + "\",\"head_limit\":2}"));
            assertTrue(limited.output, limited.ok);
            assertEquals(mode + ": " + limited.output, 2, entries(limited.output));
            // 没接会话临时目录时落不了盘，提示语不同，但都要交代总数
            assertTrue(mode + " 超出的要交代总数: " + limited.output, limited.output.contains("共 5 条")
                    && (limited.output.contains("完整结果已保存到") || limited.output.contains("落盘失败未保存完整结果")));
            assertEquals(mode, 3, entries(tool().execute(args(
                    "{\"pattern\":\"hit\",\"output_mode\":\"" + mode + "\",\"maxResults\":3}")).output));
            String paged = tool().execute(args(
                    "{\"pattern\":\"hit\",\"output_mode\":\"" + mode + "\",\"head_limit\":1,\"offset\":1}")).output;
            assertEquals(mode + " offset 之后只出 1 条: " + paged, 1, entries(paged));
            assertTrue(paged, paged.contains("已跳过前 1 条"));
        }
    }

    /** #2：glob 与 type 同时给的时候是交集（rg 的多个 -g 是并集） */
    @Test public void globAndTypeCombineAsAnIntersection() throws Exception {
        file("gt/a.java", "hit\n");
        file("gt/b.txt", "hit\n");
        ToolResult r = tool().execute(args("{\"pattern\":\"hit\",\"glob\":\"*.txt\",\"type\":\"java\"}"));
        assertTrue(r.output, r.ok && r.output.startsWith("未匹配"));

        file("gt/c.txt", "hit again\n");
        ToolResult typedText = tool().execute(args("{\"pattern\":\"hit\",\"glob\":\"*.txt\",\"type\":\"txt\"}"));
        assertTrue(typedText.output, typedText.output.contains("b.txt") && typedText.output.contains("c.txt")
                && !typedText.output.contains("a.java"));
    }

    /** #2：! 开头的排除 glob 不会被后面的 type 盖掉 */
    @Test public void anExclusionGlobIsNotOverriddenByTheTypeFilter() throws Exception {
        file("ex/src/main/A.java", "hit\n");
        file("ex/src/test/B.java", "hit\n");
        file("ex/src/test/notes.txt", "hit\n");
        ToolResult r = tool().execute(args(
                "{\"pattern\":\"hit\",\"glob\":\"ex/src/**,!ex/src/test/**\",\"type\":\"java\"}"));
        assertTrue(r.output, r.ok && r.output.contains("A.java") && !r.output.contains("B.java"));
        for (String mode : new String[]{"files_with_matches", "count"})
            assertFalse(mode, tool().execute(args(
                    "{\"pattern\":\"hit\",\"glob\":\"ex/src/**,!ex/src/test/**\",\"type\":\"java\",\"output_mode\":\"" + mode + "\"}"))
                    .output.contains("B.java"));
    }

    /** #3：path 指向单个文件时也走 rg——multiline 不再报错；glob / type 对单文件照样生效 */
    @Test public void aSingleFilePathIsSearchedWithRipgrepIncludingMultiline() throws Exception {
        file("one/multi.txt", "start\nfoo\nbar\nend\n");
        ToolResult multi = tool().execute(args(
                "{\"pattern\":\"foo\\nbar\",\"path\":\"one/multi.txt\",\"multiline\":true}"));
        if (RipgrepSidecar.resolve() == null) {
            assertFalse("没有 rg：仍然明确报错", multi.ok);
            assertTrue(multi.output, multi.output.contains("不支持") && multi.output.contains("multiline"));
            return;
        }
        assertTrue(multi.output, multi.ok && multi.output.contains("one/multi.txt:2: foo")
                && multi.output.contains("one/multi.txt:3: bar"));
        ToolResult typed = tool().execute(args("{\"pattern\":\"foo\",\"path\":\"one/multi.txt\",\"type\":\"java\"}"));
        assertTrue("单文件 + 不匹配的 type: " + typed.output, typed.ok && typed.output.startsWith("未匹配"));
        ToolResult counted = tool().execute(args(
                "{\"pattern\":\"foo\",\"path\":\"one/multi.txt\",\"output_mode\":\"count\"}"));
        assertTrue(counted.output, counted.ok && counted.output.contains("one/multi.txt:1"));
    }

    /** 2026-12-10 复核：搜单个文件时文件名直接交给 rg，名字恰好是 rg 的选项时被当成了选项——`-l` 让它在整个上级目录里
     *  列出有匹配的文件、`--help` 让它打印帮助，退出码都是 0，结果悄无声息地不对（不是选项的名字，如 --files，rg 报错退出码 2、
     *  回退 Java 遍历，结果反而对）。文件名和选项之间补上 -- */
    @Test public void aSingleFileWhoseNameLooksLikeAFlagIsStillSearched() throws Exception {
        file("-l", "needle in a dash-prefixed file\n");
        if (RipgrepSidecar.resolve() == null) return;   // 没有 rg 走 Java 遍历，本来就没有这个问题
        ToolResult r = tool().execute(args("{\"pattern\":\"dash-prefixed\",\"path\":\"-l\"}"));
        assertTrue(r.output, r.ok && r.output.contains("-l:1: needle in a dash-prefixed file"));
    }
}
