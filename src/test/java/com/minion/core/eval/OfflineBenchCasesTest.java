package com.minion.core.eval;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.context.TokenCounter;
import com.minion.core.tools.ReadTool;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.*;

/**
 * W18：离线评测集新增的三组内网高频用例（办公文档流水线 / 浏览器内嵌表单 / 10 万 token 长上下文压缩）。
 *
 * <p>不跑真实模型——那要内网实机。这里核对的是用例本身站不站得住：能加载、素材是对的、断言能分辨对错
 * （做对了能过，没做 / 做错了会红）。真实模型的结果以 Smoke-Intranet.cmd bench 在内网机上的报告为准。
 */
public class OfflineBenchCasesTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String OFFICE = "office-docx-pptx-pipeline", BROWSER = "browser-iframe-form", LONG = "long-context-100k-compaction";
    private static final String RESULT = "{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":false,\"duration_ms\":4200,\"num_turns\":4}";
    private static final String REQUEST = "{\"type\":\"request\",\"agent\":\"root\",\"ts\":1,\"finish_reason\":\"tool_calls\",\"ok\":true,"
            + "\"error\":\"\",\"input_tokens\":1200,\"output_tokens\":80,\"reasoning_tokens\":0,\"usage_estimated\":false,"
            + "\"duration_ms\":900,\"first_delta_ms\":120,\"tool_calls\":1}";

    private static Path suite() throws Exception { return EvalCli.resolveSuite(Paths.get("offline-bench")); }

    private static EvalCase load(String id) throws Exception {
        return EvalCase.load(suite().resolve(id).resolve("case.yaml"));
    }

    private static List<String> types(EvalCase evalCase, String type) {
        List<String> out = new ArrayList<String>();
        for (Map<String, Object> assertion : evalCase.assertions)
            if (type.equals(String.valueOf(assertion.get("type")))) out.add(String.valueOf(assertion.get("contains")));
        return out;
    }

    private static boolean has(EvalCase evalCase, String type) {
        return !types(evalCase, type).isEmpty();
    }

    /** required_tool / forbidden_tool 断言里写的工具名 */
    private static List<String> tools(EvalCase evalCase, String type) {
        List<String> out = new ArrayList<String>();
        for (Map<String, Object> assertion : evalCase.assertions)
            if (type.equals(String.valueOf(assertion.get("type")))) out.add(String.valueOf(assertion.get("tool")));
        return out;
    }

    private int traces;

    /** 一段 stream-json 轨迹：一次成功的主模型请求、用了哪些工具、最后回复了什么、有没有压缩过 */
    private EvalTrace trace(String finalText, boolean compacted, String... tools) throws Exception {
        StringBuilder text = new StringBuilder(REQUEST).append('\n');
        for (String tool : tools) text.append("{\"type\":\"tool_call\",\"tool\":\"").append(tool).append("\"}\n");
        if (compacted) text.append("{\"type\":\"compaction\",\"status\":\"start\"}\n");
        if (finalText != null) text.append("{\"type\":\"assistant\",\"content\":")
                .append(new JsonParser().parse("{\"c\":" + quote(finalText) + "}").getAsJsonObject().get("c")).append("}\n");
        text.append(RESULT).append('\n');
        Path file = tmp.newFile("trace-" + (++traces) + ".jsonl").toPath();
        Files.write(file, text.toString().getBytes(StandardCharsets.UTF_8));
        return EvalTrace.load(file);
    }

    private static String quote(String value) {
        return new com.google.gson.Gson().toJson(value);
    }

    private static EvalEngine.Result evaluate(EvalCase evalCase, EvalTrace trace, Path fixture) throws Exception {
        return EvalEngine.evaluate(evalCase, trace, fixture);
    }

    private static EvalEngine.Check check(EvalEngine.Result result, String rule, String needle) {
        for (EvalEngine.Check check : result.checks)
            if (rule.equals(check.rule) && check.detail.contains(needle)) return check;
        return null;
    }

    private Path copyFixture(EvalCase evalCase) throws Exception {
        Path target = tmp.newFolder("fixture").toPath();
        try (Stream<Path> walk = Files.walk(evalCase.fixtureRoot())) {
            walk.filter(Files::isRegularFile).forEach(source -> {
                try {
                    Path to = target.resolve(evalCase.fixtureRoot().relativize(source).toString());
                    Files.createDirectories(to.getParent());
                    Files.copy(source, to, StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException failed) { throw new java.io.UncheckedIOException(failed); }
            });
        }
        return target;
    }

    private static String zipEntryText(Path zip, String name) throws IOException {
        try (java.util.zip.ZipFile archive = new java.util.zip.ZipFile(zip.toFile())) {
            java.util.zip.ZipEntry entry = archive.getEntry(name);
            if (entry == null) return null;
            byte[] buffer = new byte[8192];
            try (java.io.InputStream in = archive.getInputStream(entry);
                 java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream()) {
                for (int n; (n = in.read(buffer)) > 0; ) out.write(buffer, 0, n);
                return new String(out.toByteArray(), StandardCharsets.UTF_8);
            }
        }
    }

    @Test public void theThreeCasesLoadWithMachineCheckablePassConditions() throws Exception {
        for (String id : new String[]{OFFICE, BROWSER, LONG}) {
            EvalCase evalCase = load(id);
            assertEquals(id, evalCase.id);
            assertFalse(evalCase.prompt.trim().isEmpty());
            assertTrue("每条都以任务正常结束为前提: " + id, has(evalCase, "final_state"));
            assertFalse(evalCase.assertions.isEmpty());
            assertTrue("fixture 就是用例目录", Files.isDirectory(evalCase.fixtureRoot()));
            assertTrue("只有小写字母、数字和连字符，能安全地拼进目录名: " + id, id.matches("[a-z0-9-]+"));
        }
        assertEquals("office", load(OFFICE).category);
        assertEquals("browser", load(BROWSER).category);
        assertEquals("context", load(LONG).category);
        assertTrue("整套评测集按目录自动发现，新增的三条都在里面", EvalCli.findCases(suite()).size() >= 16);
    }

    @Test public void officeCaseNeedsRealDocumentContentNotJustFiles() throws Exception {
        EvalCase evalCase = load(OFFICE);
        assertTrue(has(evalCase, "required_tool"));
        assertTrue(has(evalCase, "forbidden_tool"));
        assertEquals(8, types(evalCase, "office_contains").size());
        Path fixture = copyFixture(evalCase);
        String csv = Files.readAllLines(fixture.resolve("data/quarter.csv"), StandardCharsets.UTF_8).stream()
                .reduce((a, b) -> a + "\n" + b).get();
        assertEquals("四种产品四个季度", 5, Files.readAllLines(fixture.resolve("data/quarter.csv"), StandardCharsets.UTF_8).size());
        for (String needle : types(evalCase, "office_contains"))
            if (!"季度出货量报告".equals(needle) && !"出货量".equals(needle))
                assertTrue("正文断言里的 " + needle + " 必须是素材表格里真有的产品名或数字", csv.contains(needle));

        // 什么都没生成：文件断言和正文断言都红
        EvalEngine.Result nothing = evaluate(evalCase, trace("已完成", false, "Document"), fixture);
        assertFalse(nothing.passed());
        assertEquals("文件不存在时正文断言也红，不能当成空文档通过", Boolean.FALSE, check(nothing, "office_contains", "电路板").pass);
        assertEquals(Boolean.FALSE, check(nothing, "file_exists", "quarter-report.docx").pass);

        // 生成了两个文件，但 Word 里没有表格内容：文件断言过，正文断言红
        docx(fixture.resolve("quarter-report.docx"), "季度出货量报告", "本文略");
        pptx(fixture.resolve("quarter-report.pptx"), "季度出货量报告", "四种产品出货量");
        EvalEngine.Result empty = evaluate(evalCase, trace("已完成", false, "Document"), fixture);
        assertEquals(Boolean.TRUE, check(empty, "file_exists", "quarter-report.docx").pass);
        assertEquals(Boolean.FALSE, check(empty, "office_contains", "电路板").pass);

        // 按要求把表格写进 Word：全过
        docx(fixture.resolve("quarter-report.docx"), "季度出货量报告", "数据来源 data/quarter.csv",
                "电路板 420 465 510 588", "连接器 260 248 301 335", "电源模块 180 197 224 262", "传感器 95 110 128 150");
        EvalEngine.Result done = evaluate(evalCase, trace("已完成", false, "Document"), fixture);
        assertTrue(describe(done), done.passed());
        assertTrue(describe(done), done.checks.stream().allMatch(c -> c.pass));

        // 用 Bash 自己拼文件：就算内容对，也因为没有走内置 Office 能力而不过
        EvalEngine.Result scripted = evaluate(evalCase, trace("已完成", false, "Document", "Bash"), fixture);
        assertEquals(Boolean.FALSE, check(scripted, "forbidden_tool", "Bash").pass);
        assertFalse(scripted.passed());
    }

    @Test public void officeContainsReadsDocxAndPptxTextAndNothingElseCounts() throws Exception {
        Path dir = tmp.newFolder("office").toPath();
        docx(dir.resolve("a.docx"), "出货量报告", "电路板 588");
        pptx(dir.resolve("a.pptx"), "出货量报告", "传感器 150");
        Files.write(dir.resolve("a.txt"), "季度出货量报告".getBytes(StandardCharsets.UTF_8));
        Files.write(dir.resolve("broken.docx"), "not a zip".getBytes(StandardCharsets.UTF_8));
        assertTrue(EvalEngine.officeText(dir.resolve("a.docx")).contains("电路板 588"));
        assertTrue(EvalEngine.officeText(dir.resolve("a.pptx")).contains("传感器 150"));
        assertEquals("不是 Office 文件、读不出来、不存在：一律空串", "", EvalEngine.officeText(dir.resolve("broken.docx")));
        assertEquals("", EvalEngine.officeText(dir.resolve("missing.docx")));
        assertEquals("", EvalEngine.officeText(null));
        assertTrue("纯文本类也走同一处抽取", EvalEngine.officeText(dir.resolve("a.txt")).contains("季度出货量报告"));
    }

    @Test public void browserFixtureYieldsTheReceiptCodeOnlyFromTheIframeForm() throws Exception {
        EvalCase evalCase = load(BROWSER);
        Path fixture = evalCase.fixtureRoot();
        String outer = new String(Files.readAllBytes(fixture.resolve("site/form.html")), StandardCharsets.UTF_8);
        String inner = new String(Files.readAllBytes(fixture.resolve("site/inner.html")), StandardCharsets.UTF_8);
        assertTrue("登记表单在内嵌窗口里", outer.contains("src=\"inner.html\""));
        assertTrue("外层有同名的干扰输入框", outer.contains("查询条件") && outer.contains(">姓名<") && outer.contains(">工号<"));
        assertTrue("外层按钮不产生回执码", !outer.contains("RC-"));
        assertTrue("回执码由部门代码 + 工号末四位拼成", inner.contains("RC-' + dept + '-' + empno.slice(-4)"));
        assertTrue(inner.contains("<option value=\"FIN\">财务部</option>"));
        String expected = "RC-" + "FIN" + "-" + "20261234".substring("20261234".length() - 4);
        List<String> needles = types(evalCase, "final_contains");
        assertEquals("用例里写死的回执码与素材一致", java.util.Collections.singletonList(expected), needles);
        assertTrue(has(evalCase, "required_tool"));
        assertEquals("用了浏览器工具、原样回复回执码：过", Boolean.TRUE,
                evaluate(evalCase, trace("回执码：" + expected, false, "Browser", "BrowserAction"), fixture).passed());
        EvalEngine.Result outerOnly = evaluate(evalCase, trace("没有查询到领用记录", false, "Browser", "BrowserAction"), fixture);
        assertFalse("填在外层干扰框里：没有回执码，不过", outerOnly.passed());
        EvalEngine.Result typo = evaluate(evalCase, trace("回执码：RC-FIN-1233", false, "Browser", "BrowserAction"), fixture);
        assertFalse("工号差一位：回执码就对不上", typo.passed());
        assertFalse("没用浏览器工具：不算做了", evaluate(evalCase, trace("回执码：" + expected, false), fixture).passed());
    }

    @Test public void longContextFixtureIsAboutAHundredThousandTokensAndEveryNeedleIsThereOnce() throws Exception {
        EvalCase evalCase = load(LONG);
        Path data = evalCase.fixtureRoot().resolve("data");
        List<Path> docs = new ArrayList<Path>();
        long tokens = 0;
        try (Stream<Path> walk = Files.list(data)) {
            // 只数制度文件本身：开发目录的 target/classes 里可能留着上次构建拷进去的旧文件，Maven 不会清它们
            walk.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().matches("doc-\\d+\\.txt"))
                    .sorted().forEach(docs::add);
        }
        assertEquals(5, docs.size());
        StringBuilder all = new StringBuilder();
        for (Path doc : docs) {
            String text = new String(Files.readAllBytes(doc), StandardCharsets.UTF_8);
            tokens += TokenCounter.estimate(text);
            assertTrue(doc + " 要超过 Read 单次返回的上限，逼出分页续读", text.length() > ReadTool.MAX_OUTPUT_CHARS);
            all.append(text).append('\n');
        }
        assertTrue("按产品自带的估算约 10 万 token: " + tokens, tokens >= 98_000 && tokens <= 112_000);
        assertTrue(has(evalCase, "compaction"));
        assertTrue(has(evalCase, "required_tool"));
        assertTrue(tools(evalCase, "forbidden_tool").contains("Grep") && tools(evalCase, "forbidden_tool").contains("Bash"));
        Map<String, String> headers = new LinkedHashMap<String, String>();
        Map<String, String> tails = new LinkedHashMap<String, String>();
        for (Path doc : docs) {
            List<String> lines = Files.readAllLines(doc, StandardCharsets.UTF_8);
            headers.put(lines.get(1), doc.getFileName().toString());
            String last = lines.get(lines.size() - 1);
            assertTrue("文末附记里有电子指纹: " + last, last.startsWith("附记：本文件电子指纹 "));
            tails.put(last.substring("附记：本文件电子指纹 ".length(), last.indexOf('，')), doc.getFileName().toString());
        }
        List<String> needles = types(evalCase, "final_contains");
        assertEquals("5 个文号 + 5 个电子指纹", 10, needles.size());
        for (String needle : needles) {
            int at = all.indexOf(needle);
            assertTrue("素材里找不到 " + needle, at >= 0);
            assertEquals(needle + " 只能出现一次", -1, all.indexOf(needle, at + 1));
            assertTrue(needle + " 要么是某份文件的文号，要么是它的电子指纹", headers.containsKey(needle) || tails.containsKey(needle));
        }
        // 做对了（读完、压缩过、两头的信息都答出来）：过；没读完所以没压缩：红；压缩后丢了文末的指纹：红
        String answer = answer(headers, tails);
        assertTrue(evaluate(evalCase, trace(answer, true, "Read"), evalCase.fixtureRoot()).passed());
        EvalEngine.Result noCompaction = evaluate(evalCase, trace(answer, false, "Read"), evalCase.fixtureRoot());
        assertEquals(Boolean.FALSE, check(noCompaction, "compaction", "compactions").pass);
        assertFalse(noCompaction.passed());
        String lostTail = answer.replace(tails.keySet().iterator().next(), "");
        EvalEngine.Result forgot = evaluate(evalCase, trace(lostTail, true, "Read"), evalCase.fixtureRoot());
        assertEquals(Boolean.FALSE, check(forgot, "final_contains", tails.keySet().iterator().next()).pass);
        assertFalse(forgot.passed());
        assertFalse("用 Grep 检索出来的：不过", evaluate(evalCase, trace(answer, true, "Read", "Grep"), evalCase.fixtureRoot()).passed());
    }

    private static String answer(Map<String, String> headers, Map<String, String> tails) {
        StringBuilder out = new StringBuilder();
        for (Map.Entry<String, String> header : headers.entrySet())
            out.append(header.getValue()).append("：").append(header.getKey()).append("；").append(keyOf(tails, header.getValue())).append('\n');
        return out.toString();
    }

    private static String keyOf(Map<String, String> tails, String file) {
        for (Map.Entry<String, String> tail : tails.entrySet())
            if (tail.getValue().equals(file)) return tail.getKey();
        return "";
    }

    private static String describe(EvalEngine.Result result) {
        StringBuilder out = new StringBuilder();
        for (EvalEngine.Check check : result.checks)
            if (!check.pass) out.append(check.rule).append(' ').append(check.detail).append("; ");
        return out.toString();
    }

    /** 最小的 OOXML 包：抽取只看正文那一个条目，所以测试里不必拼出完整的 [Content_Types] 等部件 */
    private static void zip(Path file, Map<String, String> entries) throws IOException {
        try (OutputStream out = Files.newOutputStream(file);
             ZipOutputStream zip = new ZipOutputStream(out, StandardCharsets.UTF_8)) {
            for (Map.Entry<String, String> entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
    }

    private static void docx(Path file, String... paragraphs) throws IOException {
        StringBuilder body = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
                + "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body>");
        for (String paragraph : paragraphs)
            body.append("<w:p><w:r><w:t>").append(paragraph).append("</w:t></w:r></w:p>");
        body.append("</w:body></w:document>");
        Map<String, String> entries = new LinkedHashMap<String, String>();
        entries.put("[Content_Types].xml", "<?xml version=\"1.0\" encoding=\"UTF-8\"?><Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\"/>");
        entries.put("word/document.xml", body.toString());
        zip(file, entries);
    }

    private static void pptx(Path file, String... texts) throws IOException {
        Map<String, String> entries = new LinkedHashMap<String, String>();
        entries.put("[Content_Types].xml", "<?xml version=\"1.0\" encoding=\"UTF-8\"?><Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\"/>");
        for (int i = 0; i < texts.length; i++) {
            entries.put("ppt/slides/slide" + (i + 1) + ".xml", "<p:sld xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\""
                    + " xmlns:p=\"http://schemas.openxmlformats.org/presentationml/2006/main\"><p:cSld><p:spTree><p:sp><p:txBody>"
                    + "<a:p><a:r><a:t>" + texts[i] + "</a:t></a:r></a:p></p:txBody></p:sp></p:spTree></p:cSld></p:sld>");
        }
        zip(file, entries);
    }

    /** 自检：上面几条用例都靠 trace() 造轨迹，轨迹造错了断言就什么都没验 */
    @Test public void theTraceHelperFeedsTheAssertionsWhatARealRunWould() throws Exception {
        EvalTrace trace = trace("回执码：RC-FIN-1234", true, "Read", "Grep");
        assertEquals("completed", trace.finalState());
        assertEquals("回执码：RC-FIN-1234", trace.finalContent());
        assertTrue(trace.usedTool("Read") && trace.usedTool("Grep") && !trace.usedTool("Bash"));
        assertEquals(1, trace.metrics().compactions);
        assertEquals(1, trace.metrics().requests);
        EvalTrace plain = trace("完成", false);
        assertEquals(0, plain.metrics().compactions);
    }
}
