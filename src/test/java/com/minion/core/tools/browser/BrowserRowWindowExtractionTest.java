package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.ToolResult;
import org.junit.Test;

import javax.script.ScriptEngine;
import javax.script.ScriptException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.*;

/**
 * P0-4 功能 1：extract_content 的表格行窗口游标分页（rowOffset / maxRows；不传或 maxRows=0 时关闭，输出与基线完全一致）。
 * JDK 8 Nashorn + 模拟 DOM 跑真实的页面脚本，全部经生产入口 {@code new BrowserActionTool(session).execute(...)}。
 *
 * <p>行计数口径：每张表的行序列 = 原来 tableMarkdown 的数据行（没有单元格的行不算），第 0 行是该表的表头；
 * 所有表按文档顺序排成一个全局序列，totalRows 是它的总行数。</p>
 *
 * <p>片段表头规则：一张表的窗口片段总以「该表第 0 行 + 分隔线」开头。窗口从这张表的开头（或更早处）起时，第 0 行本来就是
 * 窗口里的一行，只输出一次、占片段表头的位置、照常计入 rowCount；窗口从这张表中间起时，先补该表的第 0 行和分隔线，不计入行数。</p>
 *
 * <p>不是真实 Chrome 渲染证据。</p>
 */
public class BrowserRowWindowExtractionTest {
    /** 表头 1 行 + 数据 60 行，3 列 */
    private static final int ROWS = 61, COLS = 3;
    private static final Set<String> BASELINE_KEYS = new HashSet<String>(Arrays.asList(
            "status", "kind", "title", "url", "markdown", "chars", "maxChars", "truncated", "empty"));
    private static final List<String> ROW_KEYS = Arrays.asList("rowOffset", "maxRows", "totalRows", "rowCount", "hasMoreRows");

    /** 浏览器会话替身：inspect 把脚本放到 Nashorn 模拟 DOM 上跑，按 CDP 的 returnByValue 口径回 JSON 字符串；记下最近一次脚本和调用次数 */
    static class RowSession extends BrowserSession {
        final ScriptEngine engine;
        final AtomicInteger inspects = new AtomicInteger();
        volatile String lastExpression = "";
        RowSession(String domScript) throws Exception {
            super(null, new CdpClient(100, 100));
            engine = BrowserDomTestSupport.engine();
            engine.eval(BrowserDomTestSupport.prelude() + domScript);
        }
        @Override synchronized String inspect(String expression) throws IOException {
            inspects.incrementAndGet();
            lastExpression = expression;
            try {
                Object raw = engine.eval("(function(){return JSON.stringify(" + expression + ");})()");
                return raw == null ? "null" : String.valueOf(raw);
            } catch (ScriptException e) {
                throw new IOException("JS 异常: " + e.getMessage(), e);
            }
        }
    }

    // ==================== 夹具 ====================

    private static String pad(int n) { return String.format("%03d", n); }

    /** 单元格文字：表名 + 三位行号 + C 列号，不够 width 用 X 补齐（宽单元格用） */
    private static String cell(String tag, int row, int col, int width) {
        String text = tag + pad(row) + "C" + col;
        while (text.length() < width) text += "X";
        return text;
    }

    /** 一行的 Markdown：与原 tableMarkdown 的拼法一致 */
    private static String line(String tag, int row, int cols, int width) {
        StringBuilder sb = new StringBuilder("| ");
        for (int c = 0; c < cols; c++) {
            if (c > 0) sb.append(" | ");
            sb.append(cell(tag, row, c, width));
        }
        return sb.append(" |").toString();
    }

    private static String separator(int cols) {
        StringBuilder sb = new StringBuilder("| ");
        for (int c = 0; c < cols; c++) {
            if (c > 0) sb.append(" | ");
            sb.append("---");
        }
        return sb.append(" |").toString();
    }

    /** 一次提取整张表时原脚本的输出：表头、分隔线、其余各行 */
    private static String fullTable(String tag, int rows, int cols, int width) {
        StringBuilder sb = new StringBuilder(line(tag, 0, cols, width)).append('\n').append(separator(cols));
        for (int r = 1; r < rows; r++) sb.append('\n').append(line(tag, r, cols, width));
        return sb.toString();
    }

    private static List<String> expectedLines(String tag, int from, int to, int cols, int width) {
        List<String> out = new ArrayList<String>();
        for (int r = from; r <= to; r++) out.add(line(tag, r, cols, width));
        return out;
    }

    /** 一张 rows 行 × cols 列的表（第 0 行用 th）；hiddenRow >= 0 时那一行带 hidden 属性 */
    private static String tableJs(String tag, String id, int rows, int cols, int width, int hiddenRow) {
        StringBuilder js = new StringBuilder("E('table',{id:'").append(id).append("'},[");
        for (int r = 0; r < rows; r++) {
            if (r > 0) js.append(',');
            js.append("E('tr',{").append(r == hiddenRow ? "hidden:''" : "").append("},[");
            for (int c = 0; c < cols; c++) {
                if (c > 0) js.append(',');
                js.append("E('").append(r == 0 ? "th" : "td").append("',{},['").append(cell(tag, r, c, width)).append("'])");
            }
            js.append("])");
        }
        return js.append("])").toString();
    }

    private static String tableJs(String tag, String id, int rows, int cols) {
        return tableJs(tag, id, rows, cols, 6, -1);
    }

    private static String page(String... body) {
        return "var document=D([E('html',{},[E('body',{},[" + String.join("", body) + "])])]);";
    }

    private static JsonObject args(Object... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) {
            String key = String.valueOf(pairs[i]);
            Object v = pairs[i + 1];
            if (v instanceof JsonElement) o.add(key, (JsonElement) v);
            else if (v instanceof Number) o.addProperty(key, (Number) v);
            else if (v instanceof Boolean) o.addProperty(key, (Boolean) v);
            else o.addProperty(key, String.valueOf(v));
        }
        return o;
    }

    private static JsonObject run(BrowserActionTool tool, JsonObject request) {
        ToolResult result = tool.execute(request);
        assertTrue("应成功：" + result.output, result.ok);
        return JsonParser.parseString(result.output).getAsJsonObject();
    }

    private static JsonObject rows(BrowserActionTool tool, int rowOffset, int maxRows) {
        return run(tool, args("action", "extract_content", "rowOffset", rowOffset, "maxRows", maxRows));
    }

    private static int intOf(JsonObject out, String key) {
        assertTrue("结果里缺少 " + key + "：" + out, out.has(key));
        return out.get(key).getAsInt();
    }

    /** 行窗口模式下结果的键集合：基线的 9 个 + 行窗口的 5 个（+ 还有更多行时的 nextRowOffset、带提示时的 hint） */
    private static Set<String> keys(boolean hasNext, boolean hint) {
        Set<String> keys = new HashSet<String>(BASELINE_KEYS);
        keys.addAll(ROW_KEYS);
        if (hasNext) keys.add("nextRowOffset");
        if (hint) keys.add("hint");
        return keys;
    }

    /**
     * 行窗口输出里的窗口行：全局行序列里落在这一页的行，按顺序。每个片段的第一行是该表的第 0 行，第二行是分隔线，
     * 分隔线之后的是窗口行。窗口从某张表的第 0 行起（rowOffset 不大于这张表在全局序列里的起点）时，片段以该表的第 0 行开头，
     * 这一行只输出一次、占片段表头的位置——分隔线前的那一行也是窗口行。tableRows 是页面（或 within 范围）里各表的行数，按文档顺序。
     */
    private static List<String> windowLines(String markdown, int rowOffset, int... tableRows) {
        List<String> out = new ArrayList<String>();
        if (markdown.isEmpty()) return out;
        int t = 0, base = 0;
        for (String fragment : markdown.split("\n\n")) {
            while (t < tableRows.length && rowOffset >= base + tableRows[t]) { base += tableRows[t]; t++; }   // 整张表都在窗口之前的没有片段
            assertTrue("片段数不超过窗口里的表数：" + markdown, t < tableRows.length);
            String[] lines = fragment.split("\n");
            assertTrue("片段至少有表头和分隔线：" + fragment, lines.length >= 2);
            assertTrue("片段第一行是表头：" + fragment, lines[0].startsWith("| "));
            assertTrue("片段第二行是分隔线：" + fragment, lines[1].matches("\\|( --- \\|)+"));
            if (rowOffset <= base) out.add(lines[0]);
            else assertTrue("从表中间起的片段至少有一行窗口行：" + fragment, lines.length >= 3);
            out.addAll(Arrays.asList(lines).subList(2, lines.length));
            base += tableRows[t];
            t++;
        }
        return out;
    }

    /** 从发给页面的脚本里取出页面函数本体（"return (" 到调用处 ")(root…" 之间；调用处是 (root,…)、(roots[0],…) 都认） */
    private static String pageFunction(String script) {
        int call = script.lastIndexOf(")(root");
        assertTrue("脚本里找不到调用处", call > 0);
        int start = script.lastIndexOf("return (", call);
        assertTrue("脚本里找不到页面函数", start >= 0);
        return script.substring(start + "return (".length(), call);
    }

    /** 把页面函数按最外一层的一条条声明切开：function 名(…) { … } / var 名 = …；返回 名 → 那一段原文 */
    private static Map<String, String> segments(String fn) {
        Map<String, String> out = new LinkedHashMap<String, String>();
        Matcher m = Pattern.compile("function\\s+([A-Za-z_$][\\w$]*)\\s*\\(|var\\s+([A-Za-z_$][\\w$]*)\\s*=").matcher(fn);
        List<int[]> marks = new ArrayList<int[]>();
        List<String> names = new ArrayList<String>();
        int depth = 0, scanned = 0;
        while (m.find()) {
            for (int i = scanned; i < m.start(); i++) {
                char ch = fn.charAt(i);
                if (ch == '{') depth++;
                else if (ch == '}') depth--;
            }
            scanned = m.start();
            if (depth != 1) continue;   // 只认最外一层：函数体里面的内嵌函数、局部变量在更深一层
            marks.add(new int[]{m.start(), m.end()});
            names.add(m.group(1) != null ? m.group(1) : m.group(2));
        }
        for (int i = 0; i < marks.size(); i++)
            out.put(names.get(i), fn.substring(marks.get(i)[0], i + 1 < marks.size() ? marks.get(i + 1)[0] : fn.length()));
        return out;
    }

    private static String sha256(String text) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        for (byte b : digest) sb.append(String.format("%02x", b & 0xFF));
        return sb.toString();
    }

    // ==================== 默认关闭：与基线一致 ====================

    /** 1. 不传 maxRows 或传 0（哪怕同时给了 rowOffset）：键集合、markdown、发给页面的脚本都与基线完全一致 */
    @Test public void defaultModeKeepsTheBaselineKeysMarkdownAndPageScript() throws Exception {
        String dom = page(tableJs("A", "sheet", ROWS, COLS));
        String baselineMarkdown = fullTable("A", ROWS, COLS, 6);
        List<JsonObject> requests = Arrays.asList(args("action", "extract_content"),
                args("action", "extract_content", "maxRows", 0),
                args("action", "extract_content", "maxRows", 0, "rowOffset", 7),
                args("action", "extract_content", "rowOffset", 0));
        for (JsonObject request : requests) {
            RowSession session = new RowSession(dom);
            JsonObject out = run(new BrowserActionTool(session), request);
            assertEquals("键集合与基线完全一致：" + out, BASELINE_KEYS, out.keySet());
            assertEquals(baselineMarkdown, out.get("markdown").getAsString());
            assertEquals(baselineMarkdown.length(), out.get("chars").getAsInt());
            assertFalse(out.get("truncated").getAsBoolean());
            assertFalse(out.has("hint"));
            assertEquals("默认模式发给页面的脚本逐字符等于基线",
                    "(function(){" + BrowserReliability.documentScript("")
                            + "var root=d.body||d.documentElement;return (" + BrowserContentExtraction.EXTRACT_FN + ")(root,12000);})()",
                    session.lastExpression);
        }
    }

    /** 12. 新参数不进 Schema：属性名列表和常驻说明里都没有 */
    @Test public void rowWindowParametersAreNotPartOfTheSchemaOrTheDescription() {
        BrowserActionTool tool = new BrowserActionTool((BrowserSession) null);
        Set<String> names = tool.schema().getAsJsonObject("properties").keySet();
        assertFalse(names.contains("rowOffset"));
        assertFalse(names.contains("maxRows"));
        assertTrue("原有参数不能丢：" + names, names.containsAll(Arrays.asList("action", "within", "maxChars", "limit")));
        String description = tool.description();
        assertFalse(description.contains("rowOffset"));
        assertFalse(description.contains("maxRows"));
        assertTrue("常驻说明不超过 350 字符，实际 " + description.length(), description.length() <= 350);
    }

    /** 参数说明在 help 的 content 主题里（运行时帮助文本，不进 Schema 预算） */
    @Test public void helpContentTopicExplainsRowWindowPaging() {
        JsonObject help = run(new BrowserActionTool((BrowserSession) null), args("action", "help", "topic", "content"));
        assertEquals("content", help.get("topic").getAsString());
        String text = help.get("help").getAsString();
        for (String word : new String[]{"rowOffset", "maxRows", "totalRows", "rowCount", "hasMoreRows", "nextRowOffset", "续读"})
            assertTrue("topic=content 缺少 " + word + "：" + text, text.contains(word));
    }

    // ==================== 行窗口模式 ====================

    /** 2. 单表（表头 1 行 + 数据 60 行 = 61 行）取第一页：窗口从表头行起，表头行只输出一次、占片段表头的位置 */
    @Test public void firstWindowOfOneTableReportsTotalsAndExactlyThoseRows() throws Exception {
        JsonObject out = rows(new BrowserActionTool(new RowSession(page(tableJs("A", "sheet", ROWS, COLS)))), 0, 15);
        assertEquals(keys(true, true), out.keySet());
        assertEquals("表头 1 行 + 数据 60 行", 61, intOf(out, "totalRows"));
        assertEquals(0, intOf(out, "rowOffset"));
        assertEquals(15, intOf(out, "maxRows"));
        assertEquals(15, intOf(out, "rowCount"));
        assertEquals(15, intOf(out, "nextRowOffset"));
        assertTrue(out.get("hasMoreRows").getAsBoolean());
        assertFalse(out.get("truncated").getAsBoolean());
        assertFalse(out.get("empty").getAsBoolean());
        String md = out.get("markdown").getAsString();
        assertEquals("窗口行 = 全局序列的第 0–14 行（第 0 行就是表头行，只输出一次、占片段表头的位置）",
                expectedLines("A", 0, 14, COLS, 6), windowLines(md, 0, ROWS));
        assertEquals("窗口从这张表的第 0 行起：片段表头就是窗口的第 0 行，分隔线后直接接第 1 行，不再另补一行",
                line("A", 0, COLS, 6) + "\n" + separator(COLS) + "\n" + line("A", 1, COLS, 6),
                String.join("\n", Arrays.asList(md.split("\n")).subList(0, 3)));
        assertEquals(md.length(), intOf(out, "chars"));
        assertTrue(out.get("hint").getAsString(), out.get("hint").getAsString().contains("rowOffset=15"));
    }

    /**
     * 补丁：单表从 rowOffset=0 取一页，maxRows 小于总行数。窗口从这张表的第 0 行起——片段表头就是窗口的第 0 行，只输出一次：
     * markdown 的行依次是「表头行、分隔线、后面的窗口行」，紧跟分隔线之后那一行不等于表头行，
     * rowCount = 分隔线前的 1 行 + 分隔线后的行数。maxRows=1 时切片只有第 0 行，片段就是表头行加分隔线。
     */
    @Test public void aWindowStartingAtTheHeadRowPrintsTheHeadRowOnce() throws Exception {
        String head = line("A", 0, COLS, 6);
        BrowserActionTool tool = new BrowserActionTool(new RowSession(page(tableJs("A", "sheet", ROWS, COLS))));
        for (int maxRows : new int[]{1, 2, 3, 60}) {
            JsonObject out = rows(tool, 0, maxRows);
            String md = out.get("markdown").getAsString();
            List<String> lines = Arrays.asList(md.split("\n"));
            List<String> expected = new ArrayList<String>();
            expected.add(head);
            expected.add(separator(COLS));
            expected.addAll(expectedLines("A", 1, maxRows - 1, COLS, 6));
            assertEquals("maxRows=" + maxRows + "：行依次是表头行、分隔线、后面的窗口行", expected, lines);
            assertEquals("表头行只出现一次：" + md, 1, Collections.frequency(lines, head));
            if (lines.size() > 2) assertFalse("紧跟分隔线之后那一行不等于表头行：" + md, lines.get(2).equals(head));
            assertEquals("rowCount = 分隔线前的 1 行 + 分隔线后的行数", 1 + (lines.size() - 2), intOf(out, "rowCount"));
            assertEquals(maxRows, intOf(out, "rowCount"));
            assertEquals("nextRowOffset = rowOffset + rowCount", maxRows, intOf(out, "nextRowOffset"));
            assertTrue(out.get("hasMoreRows").getAsBoolean());
            assertFalse(out.get("truncated").getAsBoolean());
            assertEquals(md.length(), intOf(out, "chars"));
        }
    }

    /**
     * 补丁：单表从 rowOffset=0 取一页，maxRows 不小于总行数。整张表都在窗口里：行窗口模式输出的 markdown 与默认模式
     * （不传 maxRows）输出的这张表的 markdown 逐字符相同。
     */
    @Test public void aWindowHoldingTheWholeTableMatchesTheDefaultModeCharacterForCharacter() throws Exception {
        String dom = page(tableJs("A", "sheet", ROWS, COLS));
        String whole = run(new BrowserActionTool(new RowSession(dom)), args("action", "extract_content")).get("markdown").getAsString();
        assertEquals("默认模式：表头、分隔线、其余各行", fullTable("A", ROWS, COLS, 6), whole);
        for (int maxRows : new int[]{ROWS, ROWS + 1, 1000}) {
            JsonObject out = rows(new BrowserActionTool(new RowSession(dom)), 0, maxRows);
            String md = out.get("markdown").getAsString();
            assertEquals("maxRows=" + maxRows + "：与默认模式输出的这张表逐字符相同", whole, md);
            assertEquals(ROWS, intOf(out, "rowCount"));
            assertEquals(md.length(), intOf(out, "chars"));
            assertFalse(out.get("truncated").getAsBoolean());
            assertEquals("已经读到底：没有 nextRowOffset，也没有提示", keys(false, false), out.keySet());
        }
    }

    /**
     * 3. 核心验收：从 rowOffset=0、maxRows=17 起一路按 nextRowOffset 续读，拼起来与一次提取整张表的行序列逐行相等，不丢不重。
     * 第一页从表头行起：表头行只输出一次、占片段表头的位置、照常计入 rowCount；之后的页从表中间起，补的表头和分隔线不计入行数。
     */
    @Test public void pagingWithNextRowOffsetCoversTheTableExactlyOnce() throws Exception {
        String dom = page(tableJs("A", "sheet", ROWS, COLS));
        List<String> expected = tableLines(run(new BrowserActionTool(new RowSession(dom)), args("action", "extract_content")));
        assertEquals("一次提取整张表得到的行序列：表头 1 行 + 数据 60 行", 61, expected.size());

        BrowserActionTool tool = new BrowserActionTool(new RowSession(dom));
        List<String> paged = new ArrayList<String>();
        int offset = 0, pages = 0;
        while (true) {
            JsonObject out = rows(tool, offset, 17);
            pages++;
            assertEquals(offset, intOf(out, "rowOffset"));
            assertEquals(17, intOf(out, "maxRows"));
            assertEquals(61, intOf(out, "totalRows"));
            List<String> window = windowLines(out.get("markdown").getAsString(), offset, ROWS);
            assertEquals("rowCount 就是 markdown 里的窗口行数：" + out.get("markdown"), intOf(out, "rowCount"), window.size());
            paged.addAll(window);
            if (!out.get("hasMoreRows").getAsBoolean()) {
                assertFalse("没有更多行时不输出 nextRowOffset：" + out, out.has("nextRowOffset"));
                break;
            }
            int next = intOf(out, "nextRowOffset");
            assertEquals("nextRowOffset = rowOffset + rowCount", offset + intOf(out, "rowCount"), next);
            assertTrue("每一页都要前进：" + out, next > offset);
            offset = next;
            assertTrue("页数失控：" + pages, pages < 20);
        }
        assertEquals("61 行按 17 行一页：17 + 17 + 17 + 10", 4, pages);
        assertEquals("分页拼起来与一次提取整张表逐行相等（顺序和内容），每一行恰好出现一次", expected, paged);
    }

    /** 一次提取整张表得到的行序列：markdown 里去掉分隔线的每一行（第 0 行是表头） */
    private static List<String> tableLines(JsonObject whole) {
        List<String> out = new ArrayList<String>();
        for (String line : whole.get("markdown").getAsString().split("\n"))
            if (!line.matches("\\|( --- \\|)+")) out.add(line);
        return out;
    }

    /** 4. 最后一页：刚好整除、最后一页不满一页——都是 hasMoreRows=false、没有 nextRowOffset、也没有提示（两页都从表中间起：补的表头和分隔线不计入行数） */
    @Test public void lastPageHasNoNextOffsetWhetherItDividesExactlyOrNot() throws Exception {
        BrowserActionTool tool = new BrowserActionTool(new RowSession(page(tableJs("A", "sheet", ROWS, COLS))));
        JsonObject exact = rows(tool, 51, 10);
        assertEquals("从第 1 行起每 10 行一页，第 6 页刚好到第 60 行", 10, intOf(exact, "rowCount"));
        assertFalse(exact.get("hasMoreRows").getAsBoolean());
        assertEquals(51, intOf(exact, "rowOffset"));
        assertEquals(expectedLines("A", 51, 60, COLS, 6), windowLines(exact.get("markdown").getAsString(), 51, ROWS));

        JsonObject partial = rows(tool, 51, 17);
        assertEquals("最后一页只有 10 行", 10, intOf(partial, "rowCount"));
        assertFalse(partial.get("hasMoreRows").getAsBoolean());
        assertEquals(expectedLines("A", 51, 60, COLS, 6), windowLines(partial.get("markdown").getAsString(), 51, ROWS));

        for (JsonObject out : new JsonObject[]{exact, partial}) {
            assertEquals("没有更多行时不输出 nextRowOffset，也没有提示：" + out, keys(false, false), out.keySet());
            assertFalse("已经没有更多行了，不再给「调大 maxChars」的提示：" + out, out.has("hint"));
            assertFalse(out.get("truncated").getAsBoolean());
        }
    }

    /** 5. rowOffset 大于或等于 totalRows：0 行、不抛异常、hasMoreRows=false */
    @Test public void rowOffsetAtOrPastTheEndYieldsAnEmptyWindow() throws Exception {
        BrowserActionTool tool = new BrowserActionTool(new RowSession(page(tableJs("A", "sheet", ROWS, COLS))));
        for (int offset : new int[]{61, 62, 1000000}) {
            JsonObject out = rows(tool, offset, 15);
            assertEquals("空窗口没有 nextRowOffset，但有一句说明到末尾了的提示：" + out, keys(false, true), out.keySet());
            assertEquals(61, intOf(out, "totalRows"));
            assertEquals(offset, intOf(out, "rowOffset"));
            assertEquals(0, intOf(out, "rowCount"));
            assertFalse(out.get("hasMoreRows").getAsBoolean());
            assertTrue(out.get("hint").getAsString(), out.get("hint").getAsString().contains("totalRows=61"));
            assertEquals("", out.get("markdown").getAsString());
            assertEquals(0, intOf(out, "chars"));
            assertTrue(out.get("empty").getAsBoolean());
            assertFalse(out.get("truncated").getAsBoolean());
        }
    }

    /**
     * 6. 宽单元格 + 小 maxChars：按字符上限停在整行边界，续读不丢不重。两种片段的字符上限都把表头行和分隔线算在内：
     * 第一页从表头行起，表头行 70 + 换行 + 分隔线 19，再加两整行（各带前面的换行，71）放得下、第三行放不下，所以是 3 行窗口行；
     * 之后的页从表中间起，补的表头 70 + 换行 + 分隔线 19 + 换行，再加两整行放得下、第三行放不下，所以是 2 行窗口行。
     */
    @Test public void charLimitStopsOnAWholeRowBoundaryAndPagingStillCoversEveryRow() throws Exception {
        int maxChars = 250;
        BrowserActionTool tool = new BrowserActionTool(new RowSession(page(tableJs("W", "wide", ROWS, COLS, 20, -1))));
        List<String> paged = new ArrayList<String>();
        int offset = 0, pages = 0;
        while (true) {
            JsonObject out = run(tool, args("action", "extract_content", "rowOffset", offset, "maxRows", 1000, "maxChars", maxChars));
            String md = out.get("markdown").getAsString();
            int rowCount = intOf(out, "rowCount");
            pages++;
            List<String> window = windowLines(md, offset, ROWS);
            assertEquals("不输出半截行：markdown 的行数 = 窗口行数 + 表头和分隔线（第一页的表头行自己就是窗口行）",
                    (offset == 0 ? 1 : 2) + rowCount, md.split("\n").length);
            assertEquals("rowCount 就是 markdown 里的窗口行数", rowCount, window.size());
            assertEquals(md.length(), intOf(out, "chars"));
            assertTrue("markdown 不超过 maxChars，实际 " + md.length(), md.length() <= maxChars);
            assertEquals("每一行都是完整的行", expectedLines("W", offset, offset + rowCount - 1, COLS, 20), window);
            paged.addAll(window);
            if (!out.get("hasMoreRows").getAsBoolean()) {
                assertFalse("最后一页没有被字符上限截断", out.get("truncated").getAsBoolean());
                assertFalse(out.has("nextRowOffset"));
                break;
            }
            assertTrue("按字符上限停在整行边界：truncated=true", out.get("truncated").getAsBoolean());
            assertEquals(pages == 1 ? "第一页：片段表头就是窗口的第 0 行，再加两整行" : "之后每一页两整行", pages == 1 ? 3 : 2, rowCount);
            int next = intOf(out, "nextRowOffset");
            assertEquals(offset + rowCount, next);
            offset = next;
            assertTrue("页数失控：" + pages, pages < 40);
        }
        assertEquals("61 行：第一页 3 行，之后每页两行，共 30 页", 30, pages);
        assertEquals(expectedLines("W", 0, ROWS - 1, COLS, 20), paged);
    }

    /**
     * 连表头带第一行都放不下：0 行、如实报 truncated，提示调大 maxChars（nextRowOffset 原地不动，照着续读会原地打转）。
     * 字符上限两种片段都把表头行和分隔线算在内：从表中间起，补的表头 70 + 换行 + 分隔线 19 + 换行 = 91，maxChars=50 放不下；
     * 从表头行起，表头行 70 + 换行 + 分隔线 19 = 90：maxChars=89 放不下，同样是 0 行；maxChars=90 刚好放下，
     * 窗口的第 0 行就是表头行、算一行（片段就是表头行加分隔线），第二行放不下。
     */
    @Test public void aRowThatCannotFitReportsZeroRowsAndSaysToRaiseMaxChars() throws Exception {
        JsonObject out = run(new BrowserActionTool(new RowSession(page(tableJs("W", "wide", ROWS, COLS, 20, -1)))),
                args("action", "extract_content", "rowOffset", 5, "maxRows", 15, "maxChars", 50));
        assertEquals(keys(true, true), out.keySet());
        assertEquals(0, intOf(out, "rowCount"));
        assertEquals(61, intOf(out, "totalRows"));
        assertEquals(5, intOf(out, "rowOffset"));
        assertEquals(5, intOf(out, "nextRowOffset"));
        assertTrue(out.get("truncated").getAsBoolean());
        assertTrue(out.get("hasMoreRows").getAsBoolean());
        assertTrue(out.get("empty").getAsBoolean());
        assertEquals("", out.get("markdown").getAsString());
        String hint = out.get("hint").getAsString();
        assertTrue(hint, hint.contains("maxChars") && hint.contains("rowOffset=5"));

        BrowserActionTool tool = new BrowserActionTool(new RowSession(page(tableJs("W", "wide", ROWS, COLS, 20, -1))));
        JsonObject none = run(tool, args("action", "extract_content", "rowOffset", 0, "maxRows", 15, "maxChars", 89));
        assertEquals(keys(true, true), none.keySet());
        assertEquals(0, intOf(none, "rowCount"));
        assertEquals(0, intOf(none, "nextRowOffset"));
        assertTrue(none.get("truncated").getAsBoolean());
        assertTrue(none.get("hasMoreRows").getAsBoolean());
        assertTrue(none.get("empty").getAsBoolean());
        assertEquals("", none.get("markdown").getAsString());
        assertTrue(none.get("hint").getAsString(),
                none.get("hint").getAsString().contains("maxChars") && none.get("hint").getAsString().contains("rowOffset=0"));

        JsonObject only = run(tool, args("action", "extract_content", "rowOffset", 0, "maxRows", 15, "maxChars", 90));
        assertEquals(keys(true, true), only.keySet());
        assertEquals("刚好放下表头行和分隔线：窗口的第 0 行（表头行）算一行", 1, intOf(only, "rowCount"));
        assertEquals(1, intOf(only, "nextRowOffset"));
        assertTrue(only.get("truncated").getAsBoolean());
        assertTrue(only.get("hasMoreRows").getAsBoolean());
        String md = only.get("markdown").getAsString();
        assertEquals("片段就是表头行加分隔线", line("W", 0, COLS, 20) + "\n" + separator(COLS), md);
        assertEquals(90, md.length());
        assertEquals(md.length(), intOf(only, "chars"));
        assertEquals(expectedLines("W", 0, 0, COLS, 20), windowLines(md, 0, ROWS));
    }

    // ==================== 范围、多表、与其它正文共存 ====================

    /** 7. within 限定某一张表：行窗口只作用于该表的范围 */
    @Test public void withinSelectorLimitsTheRowWindowToThatTable() throws Exception {
        String dom = page("E('div',{id:'wrap'},[E('p',{},['段落正文'])," + tableJs("A", "first", 5, COLS) + "]),"
                + "E('section',{},[" + tableJs("B", "second", 21, COLS) + "])");
        RowSession session = new RowSession(dom);
        JsonObject out = run(new BrowserActionTool(session),
                args("action", "extract_content", "within", "#second", "rowOffset", 2, "maxRows", 5));
        assertEquals("只数 within 范围内的表：表头 1 行 + 数据 20 行", 21, intOf(out, "totalRows"));
        assertEquals(5, intOf(out, "rowCount"));
        assertEquals(7, intOf(out, "nextRowOffset"));
        String md = out.get("markdown").getAsString();
        assertEquals("从表中间起的窗口：补的表头和分隔线不计入行数", expectedLines("B", 2, 6, COLS, 6), windowLines(md, 2, 21));
        assertFalse(md, md.contains("段落正文") || md.contains("A00"));
        assertEquals("#second", out.get("within").getAsString());
        assertEquals("selector", out.get("withinKind").getAsString());
        Set<String> keys = keys(true, true);
        keys.add("within");
        keys.add("withinKind");
        assertEquals(keys, out.keySet());
        assertTrue(session.lastExpression, session.lastExpression.contains("deepQueryAll(d,\"#second\")"));
        assertTrue("行窗口模式下 within 选择器那条路走的是行窗口脚本",
                pageFunction(session.lastExpression).startsWith("function(root,maxChars,rowOffset,maxRows){"));
    }

    /** 8. 多表页面：行窗口按顺序跨表衔接，不丢表边界的行；窗口从第二张表的第 0 行起时，它的表头行就是窗口行、只输出一次 */
    @Test public void windowsCrossTableBoundariesInDocumentOrder() throws Exception {
        String dom = page(tableJs("A", "first", 4, COLS) + "," + tableJs("B", "second", 6, COLS));
        JsonObject out = rows(new BrowserActionTool(new RowSession(dom)), 2, 4);
        assertEquals("两张表的行排成一个序列：4 + 6", 10, intOf(out, "totalRows"));
        assertEquals(4, intOf(out, "rowCount"));
        assertEquals(6, intOf(out, "nextRowOffset"));
        assertTrue(out.get("hasMoreRows").getAsBoolean());
        assertEquals("第一张表的片段从中间起：补 A 的表头和分隔线，取它剩下的第 2、3 行；第二张表的片段从 B 的第 0 行起：B 的表头行就是窗口行、只输出一次",
                line("A", 0, COLS, 6) + "\n" + separator(COLS) + "\n" + line("A", 2, COLS, 6) + "\n" + line("A", 3, COLS, 6)
                        + "\n\n" + line("B", 0, COLS, 6) + "\n" + separator(COLS) + "\n" + line("B", 1, COLS, 6),
                out.get("markdown").getAsString());

        BrowserActionTool fresh = new BrowserActionTool(new RowSession(dom));
        List<String> all = new ArrayList<String>();
        int offset = 0, pages = 0;
        while (true) {
            JsonObject pageOut = rows(fresh, offset, 4);
            all.addAll(windowLines(pageOut.get("markdown").getAsString(), offset, 4, 6));
            pages++;
            if (!pageOut.get("hasMoreRows").getAsBoolean()) break;
            offset = intOf(pageOut, "nextRowOffset");
            assertTrue("页数失控：" + pages, pages < 10);
        }
        List<String> expected = expectedLines("A", 0, 3, COLS, 6);
        expected.addAll(expectedLines("B", 0, 5, COLS, 6));
        assertEquals("跨表续读：两张表的每一行恰好各出现一次", expected, all);
    }

    /**
     * 补丁：窗口从第一张表中间跨到第二张表——第二张表的片段以它自己的第 0 行开头，这一行只输出一次。
     * 按 nextRowOffset 从头续读到底，两张表的每一行（含各自的第 0 行）在整个序列里恰好出现一次。
     */
    @Test public void aWindowCrossingIntoTheNextTablePrintsThatTablesHeadRowOnce() throws Exception {
        String dom = page(tableJs("A", "first", 5, COLS) + "," + tableJs("B", "second", 7, COLS));
        String aHead = line("A", 0, COLS, 6), bHead = line("B", 0, COLS, 6);
        // 全局序列的第 3–6 行：A 的第 3、4 行 + B 的第 0、1 行
        JsonObject out = rows(new BrowserActionTool(new RowSession(dom)), 3, 4);
        assertEquals("两张表的行排成一个序列：5 + 7", 12, intOf(out, "totalRows"));
        assertEquals(4, intOf(out, "rowCount"));
        assertEquals(7, intOf(out, "nextRowOffset"));
        assertTrue(out.get("hasMoreRows").getAsBoolean());
        String md = out.get("markdown").getAsString();
        assertEquals("A 的片段从中间起：补 A 的表头和分隔线（不计入行数）；B 的片段从 B 的第 0 行起：B 的表头行就是窗口行、只输出一次",
                aHead + "\n" + separator(COLS) + "\n" + line("A", 3, COLS, 6) + "\n" + line("A", 4, COLS, 6)
                        + "\n\n" + bHead + "\n" + separator(COLS) + "\n" + line("B", 1, COLS, 6),
                md);
        List<String> bFragment = Arrays.asList(md.split("\n\n")[1].split("\n"));
        assertEquals("第二张表的片段以它自己的第 0 行开头", bHead, bFragment.get(0));
        assertEquals("紧跟分隔线之后那一行不等于表头行", line("B", 1, COLS, 6), bFragment.get(2));
        assertEquals("表头行在它的片段里只出现一次", 1, Collections.frequency(bFragment, bHead));
        assertEquals(Arrays.asList(line("A", 3, COLS, 6), line("A", 4, COLS, 6), bHead, line("B", 1, COLS, 6)), windowLines(md, 3, 5, 7));

        // 两张表整页都在窗口里：都以各自的表头行开头、各出现一次，与默认模式下两张表的输出逐字符相同
        assertEquals(fullTable("A", 5, COLS, 6) + "\n\n" + fullTable("B", 7, COLS, 6),
                rows(new BrowserActionTool(new RowSession(dom)), 0, 12).get("markdown").getAsString());

        // 从头每页 3 行续读到底：第二页是 A 的第 3、4 行 + B 的第 0 行，B 的切片只有第 0 行，片段就是表头行加分隔线
        BrowserActionTool fresh = new BrowserActionTool(new RowSession(dom));
        List<String> all = new ArrayList<String>();
        int offset = 0, pages = 0;
        while (true) {
            JsonObject pageOut = rows(fresh, offset, 3);
            pages++;
            String pageMd = pageOut.get("markdown").getAsString();
            if (pages == 2)
                assertEquals("跨表的那一页", aHead + "\n" + separator(COLS) + "\n" + line("A", 3, COLS, 6) + "\n" + line("A", 4, COLS, 6)
                        + "\n\n" + bHead + "\n" + separator(COLS), pageMd);
            List<String> window = windowLines(pageMd, offset, 5, 7);
            assertEquals("rowCount 就是 markdown 里的窗口行数：" + pageMd, intOf(pageOut, "rowCount"), window.size());
            all.addAll(window);
            if (!pageOut.get("hasMoreRows").getAsBoolean()) break;
            offset = intOf(pageOut, "nextRowOffset");
            assertTrue("页数失控：" + pages, pages < 10);
        }
        assertEquals("12 行按 3 行一页：4 页", 4, pages);
        List<String> expected = new ArrayList<String>(expectedLines("A", 0, 4, COLS, 6));
        expected.addAll(expectedLines("B", 0, 6, COLS, 6));
        assertEquals("续读到底的序列 = 两张表的每一行，顺序和内容", expected, all);
        for (String row : expected) assertEquals("每一行在整个序列里恰好出现一次：" + row, 1, Collections.frequency(all, row));
    }

    /** 9. 非表格的正文（标题、段落、列表、嵌在列表项里的表）与行窗口共存不抛脚本异常；噪音照原来的规则去掉（nav 里的表、hidden 的行） */
    @Test public void nonTableContentCoexistsWithTheRowWindow() throws Exception {
        String dom = page(
                "E('nav',{},[" + tableJs("N", "noise", 3, COLS) + "]),"
                + "E('h1',{},['报表标题']),"
                + "E('p',{},['这是段落正文']),"
                + "E('ul',{},[E('li',{},['项一'," + tableJs("L", "nested", 3, COLS) + "]),E('li',{},['项二'])]),"
                + tableJs("A", "main", 4, COLS, 6, 2) + ","
                + "E('div',{id:'widget'},null,[E('h2',{},['影子标题'])," + tableJs("S", "shadow", 3, COLS) + "])");
        RowSession session = new RowSession(dom);
        BrowserActionTool tool = new BrowserActionTool(session);
        List<String> all = new ArrayList<String>();
        int offset = 0, pages = 0;
        while (true) {
            JsonObject out = rows(tool, offset, 4);
            assertEquals("列表项里的表 3 行 + 主表 4 行去掉 hidden 的 1 行 + 开放 shadowRoot 里的表 3 行", 9, intOf(out, "totalRows"));
            String md = out.get("markdown").getAsString();
            for (String notRow : new String[]{"报表标题", "段落正文", "项一", "项二", "影子标题", "N000C0", "A002C0"})
                assertFalse("行窗口只输出表格行，噪音照旧去掉：" + notRow + "\n" + md, md.contains(notRow));
            all.addAll(windowLines(md, offset, 3, 3, 3));   // 列表项里的表 3 行 + 主表去掉 hidden 行后 3 行 + 影子里的表 3 行
            pages++;
            if (!out.get("hasMoreRows").getAsBoolean()) break;
            offset = intOf(out, "nextRowOffset");
            assertTrue("页数失控：" + pages, pages < 10);
        }
        List<String> expected = expectedLines("L", 0, 2, COLS, 6);
        expected.add(line("A", 0, COLS, 6));
        expected.add(line("A", 1, COLS, 6));
        expected.add(line("A", 3, COLS, 6));
        expected.addAll(expectedLines("S", 0, 2, COLS, 6));
        assertEquals(expected, all);

        JsonObject plain = run(new BrowserActionTool(new RowSession(dom)), args("action", "extract_content"));
        String md = plain.get("markdown").getAsString();
        assertTrue(md, md.contains("# 报表标题") && md.contains("这是段落正文") && md.contains("- 项一") && md.contains("## 影子标题"));
        assertTrue("默认模式下表照旧转成 Markdown 表格：" + md, md.contains(line("A", 1, COLS, 6)));
        assertFalse(md, md.contains("N000C0") || md.contains("A002C0"));
    }

    /** 11. ref 路径在行窗口模式下同样可用，与 selector 路径的结果一致，两条路发给页面的是同一个脚本 */
    @Test public void refPathWorksWithTheRowWindowAndMatchesTheSelectorPath() throws Exception {
        String dom = "var sheet=E('div',{id:'sheet'},[E('h2',{},['范围标题'])," + tableJs("A", "t", ROWS, COLS) + "]);"
                + "var outside=E('p',{},['范围外正文']);"
                + "var document=D([E('html',{},[E('body',{},[sheet,outside])])]);";
        final String[] sent = {""};
        RowSession session = new RowSession(dom) {
            AccessibilitySnapshot snapshot = snapshotAt(100, "http://oa.corp/list");
            @Override public EnterContext enterContext(String targetId) {
                return new EnterContext(true, snapshot, 3, false, false, false, "http://oa.corp/list", BrowserPolicy.none());
            }
            @Override synchronized void preparePageScript() { }
            @Override synchronized String resolveAxObject(AccessibilitySnapshot.Ref target, String objectGroup, String frameSession) { return "obj-" + target.backendNodeId; }
            @Override synchronized JsonObject callOn(String objectGroup, String sessionId, String objectId, String function, String... args) throws IOException {
                sent[0] = function;
                try {
                    Object raw = engine.eval("(function(root){return JSON.stringify((" + function + ").call(root));})(document.getElementById('sheet'))");
                    return JsonParser.parseString(String.valueOf(raw)).getAsJsonObject();
                } catch (ScriptException e) { throw new IOException("JS 异常: " + e.getMessage(), e); }
            }
            @Override synchronized void releaseScriptGroups(String objectGroup, String frameSession) { }
        };
        JsonObject byRef = run(new BrowserActionTool(session), args("action", "extract_content", "within", "@e1", "rowOffset", 20, "maxRows", 6));
        assertEquals("ref", byRef.get("withinKind").getAsString());
        assertEquals("@e1", byRef.get("within").getAsString());
        assertEquals(61, intOf(byRef, "totalRows"));
        assertEquals(expectedLines("A", 20, 25, COLS, 6), windowLines(byRef.get("markdown").getAsString(), 20, ROWS));
        assertFalse(byRef.get("markdown").getAsString().contains("范围外正文"));

        RowSession selectorSession = new RowSession(dom);
        JsonObject bySelector = run(new BrowserActionTool(selectorSession),
                args("action", "extract_content", "within", "#sheet", "rowOffset", 20, "maxRows", 6));
        assertEquals("selector", bySelector.get("withinKind").getAsString());
        JsonObject a = byRef.deepCopy(), b = bySelector.deepCopy();
        a.remove("within");
        a.remove("withinKind");
        b.remove("within");
        b.remove("withinKind");
        assertEquals("ref 路径与 selector 路径的结果一致", b, a);
        assertEquals("两条路径共用同一个行窗口脚本", pageFunction(selectorSession.lastExpression), pageFunction(sent[0]));
    }

    private static AccessibilitySnapshot snapshotAt(int backendId, String url) {
        JsonArray nodes = new JsonArray();
        JsonObject node = new JsonObject();
        node.addProperty("nodeId", "n1");
        node.addProperty("ignored", false);
        JsonObject role = new JsonObject();
        role.addProperty("value", "table");
        node.add("role", role);
        JsonObject name = new JsonObject();
        name.addProperty("value", "范围");
        node.add("name", name);
        node.addProperty("backendDOMNodeId", backendId);
        nodes.add(node);
        JsonObject tree = new JsonObject();
        tree.add("nodes", nodes);
        return AccessibilitySnapshot.from(Collections.singletonList(
                new AccessibilitySnapshot.Frame("F1", null, "", url, tree, null)),
                1280, 720, 3, "", "列表页", url);
    }

    // ==================== 脚本同源 ====================

    /** 去噪 / 取行 / 取单元格的规则与原脚本逐字符相同；原脚本自基线起一个字符没动 */
    @Test public void rowWindowScriptReusesTheBaselineNoiseRulesAndTheBaselineScriptIsUntouched() throws Exception {
        RowSession session = new RowSession(page(tableJs("A", "sheet", ROWS, COLS)));
        rows(new BrowserActionTool(session), 0, 15);
        String rowFn = pageFunction(session.lastExpression);
        assertTrue(rowFn, rowFn.startsWith("function(root,maxChars,rowOffset,maxRows){"));
        assertEquals("行窗口脚本不内嵌原脚本", -1, rowFn.indexOf(BrowserContentExtraction.EXTRACT_FN));
        Map<String, String> base = segments(BrowserContentExtraction.EXTRACT_FN);
        Map<String, String> row = segments(rowFn);
        for (String helper : new String[]{"BLOCKS", "tagOf", "attr", "styleHidden", "isNoise", "kidsOf", "norm", "esc", "escCell",
                "isBlockTag", "collectText", "nestedLists", "rowsOf", "cellsOf"})
            assertEquals("规则 " + helper + " 与原脚本逐字符相同", base.get(helper), row.get(helper));
        // 原脚本的取值自基线 23f148c8 起一个字符没动：基点提交与现在的取值都是这个 SHA-256（6807 个字符）
        String baselineScriptSha = "2436810efa184c28b2619645a9dcc7f11cbb0a71e3729dcc46177ce050064ef8";
        assertEquals(6807, BrowserContentExtraction.EXTRACT_FN.length());
        assertEquals(baselineScriptSha, sha256(BrowserContentExtraction.EXTRACT_FN));
    }

    // ==================== 非法参数 ====================

    /** 10. 非法参数在连浏览器之前拒绝：负数、超上限、字符串、小数、布尔、对象、数组——inspect 一次都没被调用 */
    @Test public void invalidRowWindowArgumentsAreRejectedBeforeTouchingTheBrowser() throws Exception {
        RowSession session = new RowSession(page(tableJs("A", "sheet", ROWS, COLS)));
        BrowserActionTool tool = new BrowserActionTool(session);
        Object[][] bad = {
                {"rowOffset", -1}, {"rowOffset", 1000001}, {"maxRows", -1}, {"maxRows", 2000},
                {"rowOffset", "abc"}, {"rowOffset", "7 天"}, {"rowOffset", ""},
                {"rowOffset", 2.5}, {"maxRows", 1.5}, {"rowOffset", 0.5}, {"rowOffset", true}, {"rowOffset", "2.5"},
        };
        for (Object[] pair : bad) {
            JsonObject request = args("action", "extract_content", pair[0], pair[1]);
            ToolResult result = tool.execute(request);
            assertFalse(pair[0] + "=" + request.get(String.valueOf(pair[0])) + " 应拒绝", result.ok);
            assertTrue(result.output, result.output.contains(String.valueOf(pair[0])));
            assertTrue("参数非法不产生副作用", result.noSideEffect);
            assertFalse("输入校验阶段就拒绝：" + request, tool.validateInput(request).ok);
        }
        JsonObject object = new JsonObject();
        object.addProperty("rowOffset", 3);
        JsonArray array = new JsonArray();
        array.add(3);
        for (JsonObject request : new JsonObject[]{args("action", "extract_content", "rowOffset", object),
                args("action", "extract_content", "maxRows", array)}) {
            assertFalse("对象 / 数组（含单元素数组）在输入校验阶段拒绝：" + request, tool.validateInput(request).ok);
            ToolResult result = tool.execute(request);
            assertFalse(result.ok);
            assertTrue(result.output, result.output.contains("rowOffset") || result.output.contains("maxRows"));
            assertTrue(result.noSideEffect);
        }
        assertEquals("非法参数一次都没连浏览器", 0, session.inspects.get());
    }
}
