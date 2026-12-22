package com.minion.core.tools;

import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

public class EditFuzzySupportTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private static final Charset GBK = Charset.forName("GBK");

    private EditTool edit(Path root) { return new EditTool(new Workspace(root.toString())); }

    private static ToolResult exec(EditTool tool, String path, String oldStr, String newStr, boolean replaceAll) throws Exception {
        JsonObject o = new JsonObject();
        o.addProperty("path", path);
        o.addProperty("oldString", oldStr);
        o.addProperty("newString", newStr);
        if (replaceAll) o.addProperty("replaceAll", true);
        return tool.execute(o);
    }

    @Test public void exactMatchHasPriorityEvenWhenPrefixRuleCouldApply() throws Exception {
        Path root = tmp.newFolder("exact").toPath();
        Path f = root.resolve("a.txt");
        // 文件里真实存在以 "1: " 开头的文本时，精确匹配直接命中，不剥行号
        String text = "1: real text\nother\n";
        Files.write(f, text.getBytes(StandardCharsets.UTF_8));
        ToolResult r = exec(edit(root), "a.txt", "1: real text", "2: replaced", false);
        assertTrue(r.output, r.ok);
        assertEquals("2: replaced\nother\n", new String(Files.readAllBytes(f), StandardCharsets.UTF_8));
    }

    @Test public void readLineNumberPrefixStrippedForBothOldAndNew() throws Exception {
        Path root = tmp.newFolder("ln").toPath();
        Path f = root.resolve("a.txt");
        Files.write(f, "int a = 1;\r\nint b = 2;\r\nint c = 3;\r\n".getBytes(StandardCharsets.UTF_8));
        // ReadTool 实际格式为 "1: "（无前导填充空格）
        ToolResult r = exec(edit(root), "a.txt", "1: int a = 1;\n2: int b = 2;", "1: int a = 10;\n2: int b = 20;", false);
        assertTrue(r.output, r.ok);
        assertEquals("int a = 10;\r\nint b = 20;\r\nint c = 3;\r\n", new String(Files.readAllBytes(f), StandardCharsets.UTF_8));

        // 两位行号 / 多行 newString 同步剥前缀（不残留行号进文件）
        StringBuilder big = new StringBuilder();
        for (int i = 1; i <= 15; i++) big.append("line ").append(i).append('\n');
        Files.write(f, big.toString().getBytes(StandardCharsets.UTF_8));
        ToolResult r2 = exec(edit(root), "a.txt", "12: line 12\n13: line 13", "12: L12-new\n13: L13-new", false);
        assertTrue(r2.output, r2.ok);
        String content = new String(Files.readAllBytes(f), StandardCharsets.UTF_8);
        assertTrue(content.contains("L12-new\nL13-new"));
        assertFalse(content.contains("12: L12-new"));
        assertTrue(content.contains("line 11\nL12-new"));

        // GBK + CRLF 编码与换行保留
        Path gbkFile = root.resolve("g.txt");
        Files.write(gbkFile, "中文甲\r\n中文乙\r\n".getBytes(GBK));
        ToolResult gr = exec(edit(root), "g.txt", "1: 中文甲", "1: 中文丙", false);
        assertTrue(gr.output, gr.ok);
        assertEquals("中文丙\r\n中文乙\r\n", new String(Files.readAllBytes(gbkFile), GBK));
    }

    @Test public void safeRuleDoesNotStripWhenOnlyOldHasNumbersOrMixedLines() throws Exception {
        Path root = tmp.newFolder("safe").toPath();
        Path f = root.resolve("a.txt");
        String text = "int a = 1;\nplain line\n";
        Files.write(f, text.getBytes(StandardCharsets.UTF_8));
        byte[] before = Files.readAllBytes(f);

        // 安全规则：newString 非空但非全部带 ": " 行号前缀 → 不剥，保持精确语义
        ToolResult r1 = exec(edit(root), "a.txt", "1: int a = 1;", "int a = 5;", false);
        assertFalse(r1.ok);
        assertTrue(r1.output, r1.output.contains("未找到"));

        // oldString 部分带行号前缀（非全部非空行）→ 不剥
        ToolResult r2 = exec(edit(root), "a.txt", "1: int a = 1;\nplain line", "x\ny", false);
        assertFalse(r2.ok);
        assertArrayEquals(before, Files.readAllBytes(f));

        // 空 newString（删除整行）允许对 oldString 单独剥行号
        ToolResult r3 = exec(edit(root), "a.txt", "1: int a = 1;", "", false);
        assertTrue(r3.output, r3.ok);
        assertEquals("\nplain line\n", new String(Files.readAllBytes(f), StandardCharsets.UTF_8));
    }

    @Test public void fallbackRechecksUniquenessAndReplaceAll() throws Exception {
        Path root = tmp.newFolder("uniq").toPath();
        Path f = root.resolve("a.txt");
        String dup = "x=1\ny=2\nx=1\ny=2\n";
        Files.write(f, dup.getBytes(StandardCharsets.UTF_8));
        byte[] before = Files.readAllBytes(f);

        // 剥行号后命中 2 处：replaceAll=false 拒写且文件字节不变
        ToolResult r1 = exec(edit(root), "a.txt", "1: x=1\n2: y=2", "1: A\n2: B", false);
        assertFalse(r1.ok);
        assertTrue(r1.output, r1.output.contains("拒绝写入") || r1.output.contains("多处"));
        assertArrayEquals(before, Files.readAllBytes(f));

        // replaceAll=true 替换全部明确非重叠区间
        ToolResult r2 = exec(edit(root), "a.txt", "1: x=1\n2: y=2", "1: A\n2: B", true);
        assertTrue(r2.output, r2.ok);
        assertEquals("A\nB\nA\nB\n", new String(Files.readAllBytes(f), StandardCharsets.UTF_8));

        // 弯直引号回退：唯一时替换并保留文件其余部分字节
        Path q = root.resolve("q.txt");
        Files.write(q, "String s = \"abc\";\nString keep = \"原文\";\n".getBytes(StandardCharsets.UTF_8));
        ToolResult r3 = exec(edit(root), "q.txt", "String s = “abc”;", "String s = \"xyz\";", false);
        assertTrue(r3.output, r3.ok);
        assertEquals("String s = \"xyz\";\nString keep = \"原文\";\n", new String(Files.readAllBytes(q), StandardCharsets.UTF_8));

        // 弯直引号候选 ≥2 时非 replaceAll 拒写
        Files.write(q, "“abc”\n“abc”\n".getBytes(StandardCharsets.UTF_8));
        byte[] qBefore = Files.readAllBytes(q);
        ToolResult r4 = exec(edit(root), "q.txt", "“abc”", "x", false);
        assertFalse(r4.ok);
        assertArrayEquals(qBefore, Files.readAllBytes(q));
    }

    @Test public void fallbackSwitchOffRevertsToPureExact() throws Exception {
        Path root = tmp.newFolder("off").toPath();
        Config cfg = Config.load(tmp.newFolder("off-cfg").toPath());
        cfg.set("edit.fallbackNormalize.enabled", "false");
        EditTool tool = edit(root);
        tool.setConfig(cfg);

        Path q = root.resolve("q.txt");
        String original = "String s = \"abc\";\n";
        Files.write(q, original.getBytes(StandardCharsets.UTF_8));
        ToolResult r1 = exec(tool, "q.txt", "String s = “abc”;", "x", false);
        assertFalse(r1.ok);
        assertTrue(r1.output.contains("未找到待替换内容"));
        assertEquals(original, new String(Files.readAllBytes(q), StandardCharsets.UTF_8));
    }
}
