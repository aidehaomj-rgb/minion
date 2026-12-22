package com.minion.core.tools;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

public class PatchMatchEngineTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final Charset GBK = Charset.forName("GBK");

    private static PatchMatchEngine.Options defaultOpts() { return new PatchMatchEngine.Options(); }

    private static PatchMatchEngine.FileResult runEngine(String text, String... rawHunkLines) {
        return runEngine(text, defaultOpts(), rawHunkLines);
    }

    private static PatchMatchEngine.FileResult runEngine(String text, PatchMatchEngine.Options opts, String... rawHunkLines) {
        PatchMatchEngine.Hunk hunk = PatchMatchEngine.Hunk.fromRaw(Arrays.asList(rawHunkLines), "@@ -1,5 +1,5 @@");
        return PatchMatchEngine.apply(text, Arrays.asList(hunk), opts, "a.txt");
    }

    @Test public void fourLevelsStrictOrderAndSwitches() {
        PatchMatchEngine.FileResult l0 = runEngine("a\n  b\n", " a", "-  b", "+  B");
        assertTrue(l0.ok);
        assertEquals("L0_EXACT", l0.matchedLevels.get(0));

        // L1：行尾空格差异；context 行保留文件原行尾空格
        PatchMatchEngine.FileResult l1 = runEngine("alpha   \nbeta\n", " alpha", " beta", "+gamma");
        assertTrue(l1.ok);
        assertEquals("L1_TRAILING_WS", l1.matchedLevels.get(0));
        assertEquals("alpha   \nbeta\ngamma\n", l1.nextText);

        // L2：缩进差异；context 行保留文件原缩进
        PatchMatchEngine.FileResult l2 = runEngine("def f():\n        x = 1\n", "    def f():", "- x = 1", "+    x = 2", "    # end");
        assertFalse(l2.ok); // # end 不在文件里
        PatchMatchEngine.FileResult l2ok = runEngine("def f():\n        x = 1\n", "    def f():", "- x = 1", "+    x = 2");
        assertTrue(l2ok.ok);
        assertEquals("L2_TRIM", l2ok.matchedLevels.get(0));
        assertEquals("def f():\n    x = 2\n", l2ok.nextText);

        // fuzzyWhitespace=false 时 L1/L2 都关闭
        PatchMatchEngine.Options off = defaultOpts();
        off.fuzzyWhitespaceEnabled = false;
        PatchMatchEngine.FileResult disabled = runEngine("alpha   \n", off, " alpha");
        assertFalse(disabled.ok);
        assertEquals("CONTEXT_NOT_FOUND", disabled.error.errorCategory);
        assertEquals("L0_EXACT", disabled.error.matchedLevel);

        // L3 默认关：弯引号不匹配直引号
        PatchMatchEngine.FileResult l3off = runEngine("System.out.println(\"hi\");\n", " System.out.println(“hi”);");
        assertFalse(l3off.ok);
        assertEquals("L2_TRIM", l3off.error.matchedLevel);

        PatchMatchEngine.Options unicodeOn = defaultOpts();
        unicodeOn.unicodePunctuationEnabled = true;
        String src = "foo — “bar”，（baz）\nkeep（原）\n";
        PatchMatchEngine.FileResult l3 = runEngine(src, unicodeOn, " foo - \"bar\",(baz)", "-keep（原）", "+new（保）");
        assertTrue(l3.error == null ? "l3 failed" : l3.error.formatBlock(), l3.ok);
        assertEquals("L3_UNICODE", l3.matchedLevels.get(0));
        assertEquals("foo — “bar”，（baz）\nnew（保）\n", l3.nextText);
        String puncInput = "“a”—（b），";
        assertEquals(puncInput.length(), PatchMatchEngine.normalizePunctuation(puncInput).length());
        assertEquals("\"a\"-(b),", PatchMatchEngine.normalizePunctuation(puncInput));
    }

    @Test public void ambiguityAtAnyLevelRejectsImmediatelyWithoutFallback() {
        // L0 找到 2 处完全相同候选：绝不降级，直接 AMBIGUOUS_MATCH
        PatchMatchEngine.FileResult amb0 = runEngine("x=1\ny=2\nx=1\n", " x=1");
        assertFalse(amb0.ok);
        assertEquals("AMBIGUOUS_MATCH", amb0.error.errorCategory);
        assertEquals("L0_EXACT", amb0.error.matchedLevel);
        assertEquals(2, amb0.error.candidateCount);
        assertNull(amb0.error.exactContextSnippet); // 歧义时不给单一 exactContextSnippet

        // L0 0 候选（行尾空白不同），L1 找到 2 处：拒写，不降级 L2
        PatchMatchEngine.FileResult amb1 = runEngine("foo  \nfoo\t\n", " foo", "+bar");
        assertFalse(amb1.ok);
        assertEquals("AMBIGUOUS_MATCH", amb1.error.errorCategory);
        assertEquals("L1_TRAILING_WS", amb1.error.matchedLevel);

        // L0/L1 0 候选（缩进不同），L2 找到 2 处：拒写
        PatchMatchEngine.FileResult amb2 = runEngine("  v=1\n\tv=1\n", " v=1");
        assertFalse(amb2.ok);
        assertEquals("AMBIGUOUS_MATCH", amb2.error.errorCategory);
        assertEquals("L2_TRIM", amb2.error.matchedLevel);
    }

    @Test public void hunksAreLocatedSequentiallyWithoutOverlap() {
        // 两个 hunk 都想用同一行唯一上下文定位：第二个必须向后找，不能重叠复用同一行
        List<PatchMatchEngine.Hunk> hunks = Arrays.asList(
                PatchMatchEngine.Hunk.fromRaw(Arrays.asList(" anchor", "-a", "+A"), "@@ -1 +1 @@"),
                PatchMatchEngine.Hunk.fromRaw(Arrays.asList(" anchor", "-b", "+B"), "@@ -2 +2 @@"));
        PatchMatchEngine.FileResult r = PatchMatchEngine.apply("anchor\na\nb\n", hunks, defaultOpts(), "f.txt");
        assertFalse("第二 hunk 的 anchor 在前一 hunk 匹配区之前，不能重叠抢位置", r.ok);
        assertEquals("CONTEXT_NOT_FOUND", r.error.errorCategory);

        PatchMatchEngine.FileResult ok = PatchMatchEngine.apply("anchor\na\nanchor\nb\n", hunks, defaultOpts(), "f.txt");
        assertTrue(ok.ok);
        assertEquals("anchor\nA\nanchor\nB\n", ok.nextText);
    }

    @Test public void trailingNewlineAndCrAndEofMarkerSemantics() throws Exception {
        Path dir = tmp.newFolder("nl").toPath();
        // CRLF + 尾行无换行 + BOM：替换末行且末尾仍无换行、BOM 保留
        byte[] raw = concat(new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF}, "首行\r\n末行".getBytes(StandardCharsets.UTF_8));
        Path bomFile = dir.resolve("bom.txt");
        Files.write(bomFile, raw);
        ToolResult r = exec(tool(dir), patch("bom.txt", " 首行", "-末行", "+改后末行"));
        assertTrue(r.output, r.ok);
        byte[] expected = concat(new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF}, "首行\r\n改后末行".getBytes(StandardCharsets.UTF_8));
        assertArrayEquals(expected, Files.readAllBytes(bomFile));

        // No newline 标记：显式去掉尾换行
        Path nlFile = dir.resolve("explicit.txt");
        Files.write(nlFile, "a\nb\n".getBytes(StandardCharsets.UTF_8));
        ToolResult r2 = exec(tool(dir), patch("explicit.txt", "-b", "+c", "\\ No newline at end of file"));
        assertTrue(r2.output, r2.ok);
        assertEquals("a\nc", new String(Files.readAllBytes(nlFile), StandardCharsets.UTF_8));
    }

    @Test public void gbkEncodingPreservedAndUnencodableNewCharRejected() throws Exception {
        Path dir = tmp.newFolder("gbk").toPath();
        String originalText = "配置标题中文\r\n    参数甲 = 旧值  \r\n尾行注释乙";
        Path gbkFile = dir.resolve("gbk.txt");
        Files.write(gbkFile, originalText.getBytes(GBK));
        // L1 行尾空白容错（文件末尾多两空格）+ context 保留文件原行
        ToolResult ok = exec(tool(dir), patch("gbk.txt", " 配置标题中文", "-    参数甲 = 旧值", "+    参数甲 = 新值", " 尾行注释乙"));
        assertTrue(ok.output, ok.ok);
        byte[] expected = ("配置标题中文\r\n    参数甲 = 新值\r\n尾行注释乙").getBytes(GBK);
        assertArrayEquals(expected, Files.readAllBytes(gbkFile));

        // 写入 GBK 表示不了的字符（emoji）→ ENCODING_UNSUPPORTED 且原字节不变
        byte[] before = Files.readAllBytes(gbkFile);
        ToolResult bad = exec(tool(dir), patch("gbk.txt", " 尾行注释乙", "+😀emoji"));
        assertFalse(bad.ok);
        assertEquals("ENCODING_UNSUPPORTED", receiptOf(bad).get("errorCategory").getAsString());
        assertArrayEquals(before, Files.readAllBytes(gbkFile));

        // UTF-16 BOM / 二进制 NUL 明确 ENCODING_UNSUPPORTED；二进制 Delete 允许
        Path utf16 = dir.resolve("u16.txt");
        Files.write(utf16, new byte[]{(byte) 0xFF, (byte) 0xFE, 0x61, 0, 0x62, 0});
        ToolResult u16res = exec(tool(dir), patch("u16.txt", "-a", "+b"));
        assertFalse(u16res.ok);
        assertEquals("ENCODING_UNSUPPORTED", receiptOf(u16res).get("errorCategory").getAsString());
    }

    @Test public void outsidePathsAndCrossFileAtomicRejection() throws Exception {
        Path root = tmp.newFolder("ws").toPath();
        Path outsideDir = tmp.newFolder("outside").toPath();
        Path outsideFile = outsideDir.resolve("outside.txt");
        Files.write(outsideFile, "外部原始内容".getBytes(StandardCharsets.UTF_8));
        byte[] outsideSha = ReadStateStoreSha.sha256Bytes(outsideFile);

        Path in = root.resolve("in.txt");
        Files.write(in, "good\n".getBytes(StandardCharsets.UTF_8));
        ApplyPatchTool tool = tool(root);

        for (String target : new String[]{"../outside/outside.txt", outsideFile.toAbsolutePath().toString()}) {
            ToolResult r = exec(tool, patch(target, "-外部原始内容", "+被篡改"));
            assertFalse(r.ok);
            assertEquals("PATH_OUTSIDE_WORKSPACE", receiptOf(r).get("errorCategory").getAsString());
        }
        ToolResult addOutside = exec(tool, "*** Begin Patch\n*** Add File: ../outside/new.txt\n+hacked\n*** End Patch");
        assertFalse(addOutside.ok);
        assertEquals("PATH_OUTSIDE_WORKSPACE", receiptOf(addOutside).get("errorCategory").getAsString());

        // 跨文件原子性：A 合法 + B 歧义 / 越界 / 已存在 Add → A 完全不变
        String atomicBadAmb = "*** Begin Patch\n*** Update File: in.txt\n@@\n-good\n+changed\n"
                + "*** Update File: dup.txt\n@@\n-d\n+e\n*** End Patch";
        Path dup = root.resolve("dup.txt");
        Files.write(dup, "d\nd\n".getBytes(StandardCharsets.UTF_8));
        ToolResult r1 = exec(tool, atomicBadAmb);
        assertFalse(r1.ok);
        assertEquals("AMBIGUOUS_MATCH", receiptOf(r1).get("errorCategory").getAsString());
        assertEquals("good\n", new String(Files.readAllBytes(in), StandardCharsets.UTF_8));

        String atomicOutside = "*** Begin Patch\n*** Update File: in.txt\n@@\n-good\n+changed\n"
                + "*** Update File: ../outside/outside.txt\n@@\n-x\n+y\n*** End Patch";
        assertFalse(exec(tool, atomicOutside).ok);
        assertEquals("good\n", new String(Files.readAllBytes(in), StandardCharsets.UTF_8));

        // Add 已存在 / 更新不存在 / 删除不存在 的类别明确
        assertEquals("TARGET_ALREADY_EXISTS", receiptOf(exec(tool, "*** Begin Patch\n*** Add File: in.txt\n+z\n*** End Patch")).get("errorCategory").getAsString());
        assertEquals("FILE_NOT_FOUND", receiptOf(exec(tool, "*** Begin Patch\n*** Update File: nope.txt\n@@\n-a\n+b\n*** End Patch")).get("errorCategory").getAsString());
        assertEquals("FILE_NOT_FOUND", receiptOf(exec(tool, "*** Begin Patch\n*** Delete File: nope.txt\n*** End Patch")).get("errorCategory").getAsString());

        // 目录新增文件前后一致、外部对照文件 SHA-256 不变
        assertArrayEquals(outsideSha, ReadStateStoreSha.sha256Bytes(outsideFile));
        assertEquals("外部原始内容", new String(Files.readAllBytes(outsideFile), StandardCharsets.UTF_8));
        assertFalse(Files.exists(outsideDir.resolve("new.txt")));
    }

    @Test public void concurrentModificationBeforeWriteAbortsWholePatchWithoutOverwriting() throws Exception {
        Path root = tmp.newFolder("cc").toPath();
        Path a = root.resolve("a.txt");
        Path b = root.resolve("b.txt");
        Files.write(a, "a1\n".getBytes(StandardCharsets.UTF_8));
        Files.write(b, "b1\n".getBytes(StandardCharsets.UTF_8));

        ApplyPatchTool tool = tool(root);
        tool.beforeWriteHook = () -> {
            try { Files.write(b, "外部刚写入的内容\n".getBytes(StandardCharsets.UTF_8)); }
            catch (Exception e) { throw new RuntimeException(e); }
        };
        String patch = "*** Begin Patch\n*** Update File: a.txt\n@@\n-a1\n+A2\n"
                + "*** Update File: b.txt\n@@\n-b1\n+B2\n*** End Patch";
        ToolResult r = exec(tool, patch);
        assertFalse(r.ok);
        assertEquals("CONCURRENT_MODIFICATION", receiptOf(r).get("errorCategory").getAsString());
        assertEquals("a1\n", new String(Files.readAllBytes(a), StandardCharsets.UTF_8));
        assertEquals("外部刚写入的内容\n", new String(Files.readAllBytes(b), StandardCharsets.UTF_8));
    }

    @Test public void structuredErrorReceiptFieldsAndOneShotCorrectionClosedLoop() throws Exception {
        Path root = tmp.newFolder("corr").toPath();
        Path file = root.resolve("code.txt");
        String content = "package demo;\npublic class A {\n    int b = 2;\n    int c = 3;\n}\n";
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));
        ApplyPatchTool tool = tool(root);

        // 故意写错 1 行上下文（int b = 99 而非 2），首轮失败但返回高相似 exactContextSnippet
        ToolResult first = exec(tool, patch("code.txt", " public class A {", "-    int b = 99;", "+    int b = 20;", "     int c = 3;", " }"));
        assertFalse(first.ok);
        JsonObject json = receiptOf(first);
        assertEquals(Boolean.FALSE, json.get("ok").getAsBoolean());
        assertEquals("CONTEXT_NOT_FOUND", json.get("errorCategory").getAsString());
        assertEquals("code.txt", json.get("file").getAsString());
        assertEquals(1, json.get("hunkIndex").getAsInt());
        assertTrue(json.has("hunkHeader"));
        assertTrue(json.has("expectedLine"));
        assertTrue(json.has("candidateCount"));
        assertTrue(json.get("nearbyCandidates").isJsonArray());
        assertTrue(json.getAsJsonArray("nearbyCandidates").size() <= 3);
        assertTrue(json.get("matchedLevel").isJsonPrimitive());
        assertTrue(json.get("correctionHint").getAsString().contains("Read"));
        assertTrue(json.has("exactContextSnippet"));

        // 用 PatchMatchEngine.suggestCorrection 也给出确定性上下文
        List<String> currentLines = Arrays.asList(content.split("\n"));
        List<String> suggested = PatchMatchEngine.suggestCorrection(json, currentLines);
        assertEquals(Arrays.asList("public class A {", "    int b = 2;", "    int c = 3;", "}"), suggested);

        // 纠错后重发真实工具命中，非目标字节不变
        ToolResult second = exec(tool, patch("code.txt", " public class A {", "-    int b = 2;", "+    int b = 20;", "     int c = 3;", " }"));
        assertTrue(second.output, second.ok);
        assertEquals("package demo;\npublic class A {\n    int b = 20;\n    int c = 3;\n}\n",
                new String(Files.readAllBytes(file), StandardCharsets.UTF_8));

        // 错误行号 + hunkHeader + nearbyCandidates 预览 ≤80 字符
        ToolResult notFound = exec(tool, "*** Begin Patch\n*** Update File: code.txt\n@@ -10,2 +10,2 @@\n-完全不存在的超长远行内容用于测试预览截断长度限制所以这里继续写足够多的字符直到超过八十字符限制还要更多更多更多\n+新\n*** End Patch");
        assertFalse(notFound.ok);
        JsonObject nf = receiptOf(notFound);
        assertEquals(10, nf.get("expectedLine").getAsInt());
        assertTrue(nf.get("hunkHeader").getAsString().startsWith("@@"));
        if (nf.getAsJsonArray("nearbyCandidates").size() > 0) {
            JsonObject n0 = nf.getAsJsonArray("nearbyCandidates").get(0).getAsJsonObject();
            assertTrue(n0.get("similarity").getAsDouble() >= 0 && n0.get("similarity").getAsDouble() <= 1);
            assertTrue(n0.get("preview").getAsString().length() <= 80);
        }
    }

    @Test public void symlinkEscapeRejectedAndOutsideBytesUnchanged() throws Exception {
        Path wsDir = tmp.newFolder("sym-ws").toPath();
        Path outDir = tmp.newFolder("sym-out").toPath();
        Path outFile = outDir.resolve("real-out.txt");
        Files.write(outFile, "外部原样".getBytes(StandardCharsets.UTF_8));
        byte[] before = Files.readAllBytes(outFile);
        Path link = wsDir.resolve("link.txt");
        boolean linked = false;
        try { Files.createSymbolicLink(link, outFile); linked = true; }
        catch (Exception noPrivilege) { linked = false; }
        if (!linked) return; // 无符号链接权限环境跳过（规约：有权限环境测）
        ToolResult r = exec(new ApplyPatchTool(new Workspace(wsDir.toString())),
                "*** Begin Patch\n*** Update File: link.txt\n@@\n-外部原样\n+越界改写\n*** End Patch");
        assertFalse(r.ok);
        assertEquals("PATH_OUTSIDE_WORKSPACE", receiptOf(r).get("errorCategory").getAsString());
        assertArrayEquals(before, Files.readAllBytes(outFile));
    }

    private static ToolResult exec(ApplyPatchTool t, String patch) throws Exception {
        JsonObject o = new JsonObject();
        o.addProperty("patch", patch);
        return t.execute(o);
    }

    private static ApplyPatchTool tool(Path root) { return new ApplyPatchTool(new Workspace(root.toString())); }

    private static String patch(String rel, String... lines) {
        StringBuilder sb = new StringBuilder("*** Begin Patch\n*** Update File: ").append(rel).append("\n@@\n");
        for (String l : lines) sb.append(l).append('\n');
        return sb.append("*** End Patch").toString();
    }

    static JsonObject receiptOf(ToolResult r) {
        assertFalse("预期失败但实际成功: " + r.output, r.ok);
        String marker = PatchMatchEngine.ERROR_JSON_PREFIX;
        int at = r.output.lastIndexOf(marker);
        assertTrue("回执缺少 PATCH_ERROR_JSON 前缀: " + r.output, at >= 0);
        String jsonLine = r.output.substring(at + marker.length()).trim();
        int newline = jsonLine.indexOf('\n');
        if (newline >= 0) jsonLine = jsonLine.substring(0, newline);
        return JsonParser.parseString(jsonLine).getAsJsonObject();
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    /** 测试内 SHA-256 辅助（不引外部类依赖） */
    static final class ReadStateStoreSha {
        static byte[] sha256Bytes(Path p) throws Exception {
            return java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(p));
        }
    }
}
