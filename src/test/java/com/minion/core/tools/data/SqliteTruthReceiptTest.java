package com.minion.core.tools.data;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.python.PythonRuntime;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;

import static org.junit.Assert.*;

/** P0-2 功能 B：SQLite 查询的真值回执。真实的 PythonRuntime 和 Python 标准库 sqlite3，全部经 execute 生产入口。 */
public class SqliteTruthReceiptTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String DB = "test.db";
    private static final String CREATE = "create table t(n integer, name text)";
    private static final HashSet<String> RECEIPT_KEYS = new HashSet<String>(Arrays.asList("rows", "returnedRows",
            "truncated", "limit", "columns", "sqlHash", "schemaHash", "database", "capturedAt"));

    @Test public void queryWithoutReceiptKeepsBaselineArray() throws Exception {
        SqliteTool tool = tool();
        assertEquals("执行成功，变更行数: 25", seed(tool).output);
        ToolResult plain = tool.execute(query("select * from t", 10, null));
        assertTrue(plain.output, plain.ok);
        assertTrue(plain.output, plain.output.startsWith("[\n  {\n    \"n\": 1,\n    \"name\": \"名称1\"\n  },"));
        assertTrue(plain.output, plain.output.endsWith("\n  }\n]"));
        JsonArray rows = new JsonParser().parseString(plain.output).getAsJsonArray();
        assertEquals(10, rows.size());
        for (int i = 0; i < 10; i++) assertRow(rows.get(i).getAsJsonObject(), i + 1);
        assertFalse(plain.output, plain.output.contains("returnedRows"));
        assertEquals(plain.output, tool.execute(query("select * from t", 10, Boolean.FALSE)).output);
        assertEquals(25, new JsonParser().parseString(tool.execute(query("select * from t", null, null)).output)
                .getAsJsonArray().size());
        ToolResult schema = tool.execute(args("action", "schema", "database", DB));
        assertTrue(schema.output, schema.ok);
        assertTrue(schema.output, schema.output.startsWith("table t\n"));
        assertFalse("回执只属于 query", schema.output.contains("returnedRows"));
        assertEquals(schema.output, tool.execute(withReceipt(args("action", "schema", "database", DB), true)).output);
    }

    @Test public void receiptReportsTruncationColumnsAndHashes() throws Exception {
        SqliteTool tool = tool();
        seed(tool);
        JsonObject receipt = receipt(tool.execute(query("select * from t", 10, Boolean.TRUE)));
        JsonArray rows = receipt.getAsJsonArray("rows");
        assertEquals(10, rows.size());
        assertEquals(10, receipt.get("returnedRows").getAsInt());
        assertTrue(receipt.get("truncated").getAsBoolean());
        assertEquals(10, receipt.get("limit").getAsInt());
        assertEquals(Arrays.asList("n", "name"), strings(receipt.getAsJsonArray("columns")));
        assertEquals(sha256("select * from t"), receipt.get("sqlHash").getAsString());
        assertTrue(receipt.get("schemaHash").getAsString(), receipt.get("schemaHash").getAsString().matches("[0-9a-f]{64}"));
        assertEquals(DB, receipt.get("database").getAsString());
        long capturedAt = receipt.get("capturedAt").getAsLong();
        assertTrue(capturedAt > 0);
        assertTrue("capturedAt 应是毫秒级的时间戳", capturedAt > 1_500_000_000_000L);
        for (int i = 0; i < 10; i++) assertRow(rows.get(i).getAsJsonObject(), i + 1);
    }

    @Test public void limitBoundaryIsNotReportedAsTruncated() throws Exception {
        SqliteTool tool = tool();
        seed(tool);
        int[][] cases = {{25, 25, 0}, {26, 25, 0}, {100, 25, 0}, {1000, 25, 0}, {5000, 25, 0},
                {24, 24, 1}, {1, 1, 1}, {0, 1, 1}, {-3, 1, 1}};
        for (int[] c : cases) {
            JsonObject receipt = receipt(tool.execute(query("select * from t", c[0], Boolean.TRUE)));
            assertEquals("limit=" + c[0], c[1], receipt.get("returnedRows").getAsInt());
            assertEquals("limit=" + c[0], c[1], receipt.getAsJsonArray("rows").size());
            assertEquals("limit=" + c[0] + " truncated", c[2] == 1, receipt.get("truncated").getAsBoolean());
            assertEquals("limit=" + c[0], Math.max(1, Math.min(c[0], 1000)), receipt.get("limit").getAsInt());
        }
    }

    @Test public void emptyResultKeepsColumnsAndIsNotTruncated() throws Exception {
        SqliteTool tool = tool();
        seed(tool);
        JsonObject empty = receipt(tool.execute(query("select n, name from t where 1 = 0", 50, Boolean.TRUE)));
        assertEquals(0, empty.get("returnedRows").getAsInt());
        assertEquals(0, empty.getAsJsonArray("rows").size());
        assertEquals(Arrays.asList("n", "name"), strings(empty.getAsJsonArray("columns")));
        assertFalse(empty.get("truncated").getAsBoolean());
        JsonObject expression = receipt(tool.execute(query("select 1 as one where 0", 50, Boolean.TRUE)));
        assertEquals(Arrays.asList("one"), strings(expression.getAsJsonArray("columns")));
        assertEquals(0, expression.get("returnedRows").getAsInt());
        assertFalse(expression.get("truncated").getAsBoolean());
        assertEquals("[]", tool.execute(query("select n from t where 1 = 0", null, null)).output);
    }

    @Test public void sqlHashIsStableAndSchemaHashTracksStructure() throws Exception {
        SqliteTool tool = tool();
        seed(tool);
        JsonObject first = receipt(tool.execute(query("select * from t", 3, Boolean.TRUE)));
        String schemaHash = first.get("schemaHash").getAsString();
        assertEquals(sha256("select * from t"), first.get("sqlHash").getAsString());
        assertEquals(first.get("sqlHash").getAsString(),
                receipt(tool.execute(query("select * from t", 3, Boolean.TRUE))).get("sqlHash").getAsString());
        assertEquals("首尾空白不进哈希", first.get("sqlHash").getAsString(),
                receipt(tool.execute(query("  select * from t \n", 3, Boolean.TRUE))).get("sqlHash").getAsString());
        assertNotEquals(first.get("sqlHash").getAsString(),
                receipt(tool.execute(query("select n from t", 3, Boolean.TRUE))).get("sqlHash").getAsString());
        // 数据变了、结构没变：schemaHash 不动，并且真的等于库里建表语句原文（多条时用换行连接）的 SHA-256
        tool.execute(args("action", "execute", "database", DB, "sql", "insert into t values(26,'新增')"));
        JsonObject afterInsert = receipt(tool.execute(query("select * from t", 3, Boolean.TRUE)));
        assertEquals(schemaHash, afterInsert.get("schemaHash").getAsString());
        assertEquals(sha256(createSql(tool)), schemaHash);
        // 结构变了：schemaHash 跟着变
        tool.execute(args("action", "execute", "database", DB, "sql", "alter table t add column note text"));
        JsonObject altered = receipt(tool.execute(query("select * from t", 3, Boolean.TRUE)));
        assertNotEquals(schemaHash, altered.get("schemaHash").getAsString());
        assertEquals(sha256(createSql(tool)), altered.get("schemaHash").getAsString());
        assertEquals(Arrays.asList("n", "name", "note"), strings(altered.getAsJsonArray("columns")));
    }

    @Test public void writeSqlIsRejectedEvenWithReceipt() throws Exception {
        SqliteTool tool = tool();
        seed(tool);
        String schemaHash = receipt(tool.execute(query("select * from t", 5, Boolean.TRUE))).get("schemaHash").getAsString();
        for (String write : new String[]{"delete from t", "update t set name='x'", "drop table t",
                "insert into t values(99,'x')", "alter table t add column y text", "select 1; delete from t",
                "select n, name from t; drop table t"}) {
            ToolResult rejected = tool.execute(query(write, 10, Boolean.TRUE));
            assertFalse(write, rejected.ok);
            assertTrue(write + " -> " + rejected.output, rejected.output.contains("只读工具拒绝执行"));
            assertFalse(write, rejected.output.contains("returnedRows"));
        }
        JsonObject after = receipt(tool.execute(query("select * from t", null, Boolean.TRUE)));
        assertEquals(25, after.get("returnedRows").getAsInt());
        assertEquals(schemaHash, after.get("schemaHash").getAsString());
    }

    @Test public void databaseOutsideWorkspaceIsRejectedEvenWithReceipt() throws Exception {
        SqliteTool tool = tool();
        seed(tool);
        Path outside = tmp.newFolder("outside").toPath();
        JsonObject absolute = query("select * from t", 10, Boolean.TRUE);
        absolute.addProperty("database", outside.resolve("steal.db").toString());
        ToolResult rejected = tool.execute(absolute);
        assertFalse(rejected.output, rejected.ok);
        assertTrue(rejected.output, rejected.output.contains("路径在工作路径之外"));
        assertFalse(rejected.output, rejected.output.contains("returnedRows"));
        JsonObject relative = query("select * from t", 10, Boolean.TRUE);
        relative.addProperty("database", "../outside/steal.db");
        ToolResult traversal = tool.execute(relative);
        assertFalse(traversal.output, traversal.ok);
        assertTrue(traversal.output, traversal.output.contains("路径在工作路径之外"));
        assertFalse(Files.exists(outside.resolve("steal.db")));
        // 工作区里子目录下的库：database 记成工作区相对路径
        Path nested = tmp.getRoot().toPath().resolve("ws").resolve("data");
        Files.createDirectories(nested);
        assertTrue(tool.execute(args("action", "execute", "database", "data/inner.db", "sql", "create table x(a)")).ok);
        JsonObject inner = query("select 1 as one", 5, Boolean.TRUE);
        inner.addProperty("database", "data/inner.db");
        assertEquals("data/inner.db", receipt(tool.execute(inner)).get("database").getAsString());
    }

    @Test public void successiveQueriesDoNotMixResults() throws Exception {
        SqliteTool tool = tool();
        seed(tool);
        JsonObject low = receipt(tool.execute(query("select n, name from t where n <= 5", null, Boolean.TRUE)));
        JsonObject high = receipt(tool.execute(query("select n, name from t where n > 5", null, Boolean.TRUE)));
        JsonObject again = receipt(tool.execute(query("select n, name from t where n <= 5", null, Boolean.TRUE)));
        assertEquals(5, low.get("returnedRows").getAsInt());
        assertEquals(20, high.get("returnedRows").getAsInt());
        assertEquals(5, low.getAsJsonArray("rows").size());
        assertEquals(20, high.getAsJsonArray("rows").size());
        assertRow(low.getAsJsonArray("rows").get(0).getAsJsonObject(), 1);
        assertRow(high.getAsJsonArray("rows").get(0).getAsJsonObject(), 6);
        assertNotEquals(low.get("sqlHash").getAsString(), high.get("sqlHash").getAsString());
        assertEquals(sha256("select n, name from t where n <= 5"), low.get("sqlHash").getAsString());
        assertEquals(low.get("sqlHash").getAsString(), again.get("sqlHash").getAsString());
        assertEquals(low.getAsJsonArray("rows"), again.getAsJsonArray("rows"));
        assertTrue(tool.execute(query("select n from t", 3, null)).output.startsWith("[\n"));
    }

    @Test public void incompleteHelperOutputNeverBecomesARceipt() throws Exception {
        SqliteTool tool = tool();
        seed(tool);
        // 两行各 4 万字符：helper 的输出超过运行时的输出上限，送回来的 JSON 不完整
        ToolResult oversized = tool.execute(query("select n, hex(zeroblob(20000)) as big from t", 2, Boolean.TRUE));
        assertFalse("输出被截断时不该把回执当成功返回", oversized.ok);
        assertFalse(oversized.output, oversized.output.contains("returnedRows"));
        assertTrue(oversized.output, oversized.output.contains("回执"));
        JsonObject total = receipt(tool.execute(query("select count(*) as total from t", null, Boolean.TRUE)));
        assertEquals(1, total.get("returnedRows").getAsInt());
        assertEquals(25, total.getAsJsonArray("rows").get(0).getAsJsonObject().get("total").getAsInt());
    }

    // ---- 夹具 ----

    /** 每个用例开头都调它：找不到 Python 直接失败，不跳过 */
    private SqliteTool tool() throws IOException {
        Path python = new PythonRuntime("").resolve();
        assertNotNull("本机找不到 Python（PythonRuntime(\"\").resolve() 为空）。SQLite 回执的用例要真实的 Python 和"
                + "标准库 sqlite3，这里按失败处理，不跳过。", python);
        return new SqliteTool(new Workspace(tmp.newFolder("ws").toPath().toString()), new PythonRuntime(""));
    }

    private static ToolResult seed(SqliteTool tool) throws Exception {
        ToolResult created = tool.execute(args("action", "execute", "database", DB, "sql", CREATE));
        assertEquals(created.output, "执行成功，变更行数: 0", created.output);
        StringBuilder values = new StringBuilder();
        for (int i = 1; i <= 25; i++)
            values.append(i == 1 ? "" : ",").append("(").append(i).append(",'名称").append(i).append("')");
        ToolResult inserted = tool.execute(args("action", "execute", "database", DB, "sql", "insert into t(n, name) values" + values));
        assertEquals(inserted.output, "执行成功，变更行数: 25", inserted.output);
        return inserted;
    }

    private static JsonObject args(String... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i + 1 < pairs.length; i += 2) o.addProperty(pairs[i], pairs[i + 1]);
        return o;
    }

    private static JsonObject query(String sql, Integer limit, Boolean withReceipt) {
        JsonObject o = args("action", "query", "database", DB, "sql", sql);
        if (limit != null) o.addProperty("limit", limit);
        if (withReceipt != null) o.addProperty("withReceipt", withReceipt);
        return o;
    }

    private static JsonObject withReceipt(JsonObject o, boolean value) {
        o.addProperty("withReceipt", value);
        return o;
    }

    private static JsonObject receipt(ToolResult result) {
        assertTrue(result.output, result.ok);
        assertTrue("应返回 JSON 回执: " + result.output, result.output.trim().startsWith("{"));
        JsonObject receipt = new JsonParser().parseString(result.output).getAsJsonObject();
        assertEquals(RECEIPT_KEYS, receipt.keySet());
        assertEquals(receipt.get("returnedRows").getAsInt(), receipt.getAsJsonArray("rows").size());
        return receipt;
    }

    private static void assertRow(JsonObject row, int n) {
        assertEquals(new HashSet<String>(Arrays.asList("n", "name")), row.keySet());
        assertEquals(n, row.get("n").getAsInt());
        assertEquals("名称" + n, row.get("name").getAsString());
    }

    private static List<String> strings(JsonArray array) {
        List<String> out = new ArrayList<String>();
        for (int i = 0; i < array.size(); i++) out.add(array.get(i).getAsString());
        return out;
    }

    /** schema 动作输出的建表语句原文（库里只有一张表 t） */
    private static String createSql(SqliteTool tool) throws Exception {
        ToolResult schema = tool.execute(args("action", "schema", "database", DB));
        assertTrue(schema.output, schema.output.startsWith("table t\n") && schema.output.indexOf("\n\n") < 0);
        return schema.output.substring("table t\n".length());
    }

    private static String sha256(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes("UTF-8"));
            StringBuilder out = new StringBuilder();
            for (byte b : digest) out.append(String.format("%02x", b & 0xff));
            return out.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
