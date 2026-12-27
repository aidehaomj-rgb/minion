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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Locale;

import static org.junit.Assert.*;

/** 回归验证：SQL 含英文双引号、换行、超长内容时不再因 Windows argv 拆分损坏，且回执与清理行为正确。 */
public class SqliteToolQuotedSqlTest {
    private static final String DB = "quoted.db";
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test public void queryDoubleQuotedIdentifiersReturnsExactRows() throws Exception {
        SqliteTool tool = tool();
        assertTrue(tool.execute(args("action", "execute", "database", DB, "sql", "create table \"t\"(\"name\" text, \"id\" integer)")).ok);
        assertTrue(tool.execute(args("action", "execute", "database", DB, "sql", "insert into \"t\" values ('张三', 1)")).ok);
        ToolResult r = tool.execute(args("action", "query", "database", DB, "sql", "select \"name\", \"id\" from \"t\" where \"id\" = 1"));
        assertTrue(r.output, r.ok);
        JsonArray rows = JsonParser.parseString(r.output).getAsJsonArray();
        assertEquals(1, rows.size());
        assertEquals("张三", rows.get(0).getAsJsonObject().get("name").getAsString());
        assertEquals(1, rows.get(0).getAsJsonObject().get("id").getAsInt());
    }

    @Test public void queryMixedQuotesKeepsExactStringValue() throws Exception {
        SqliteTool tool = tool();
        assertTrue(tool.execute(args("action", "execute", "database", DB, "sql", "create table m(v text)")).ok);
        ToolResult r = tool.execute(args("action", "query", "database", DB, "sql", "select 'a\"b' as v"));
        assertTrue(r.output, r.ok);
        JsonArray rows = JsonParser.parseString(r.output).getAsJsonArray();
        assertEquals(1, rows.size());
        assertEquals("a\"b", rows.get(0).getAsJsonObject().get("v").getAsString());
    }

    @Test public void queryWithNewlineInSqlStillParsesAndRuns() throws Exception {
        SqliteTool tool = tool();
        assertTrue(tool.execute(args("action", "execute", "database", DB, "sql", "create table t(v text)")).ok);
        assertTrue(tool.execute(args("action", "execute", "database", DB, "sql", "insert into t values ('ok')")).ok);
        ToolResult r = tool.execute(args("action", "query", "database", DB, "sql", "select \"v\"\nfrom \"t\"\nwhere \"v\" = 'ok'"));
        assertTrue(r.output, r.ok);
        JsonArray rows = JsonParser.parseString(r.output).getAsJsonArray();
        assertEquals(1, rows.size());
        assertEquals("ok", rows.get(0).getAsJsonObject().get("v").getAsString());
    }

    @Test public void longSqlOverEightThousandCharsIsNotTruncatedOrSplit() throws Exception {
        SqliteTool tool = tool();
        assertTrue(tool.execute(args("action", "execute", "database", DB, "sql", "create table t(v text)")).ok);
        assertTrue(tool.execute(args("action", "execute", "database", DB, "sql", "insert into t values ('tail')")).ok);
        StringBuilder pad = new StringBuilder();
        for (int i = 0; i < 9000; i++) pad.append('a');
        String sql = "select count(*) as c from t where '" + pad + "' <> '" + pad + "' or \"v\" = 'tail'";
        ToolResult r = tool.execute(args("action", "query", "database", DB, "sql", sql));
        assertTrue(r.output, r.ok);
        JsonArray rows = JsonParser.parseString(r.output).getAsJsonArray();
        assertEquals(1, rows.size());
        assertEquals(1, rows.get(0).getAsJsonObject().get("c").getAsInt());
    }

    @Test public void withReceiptReturnsExactSqlHashAndRowsForQuotedSql() throws Exception {
        SqliteTool tool = tool();
        assertTrue(tool.execute(args("action", "execute", "database", DB, "sql", "create table r(\"v\" text)")).ok);
        assertTrue(tool.execute(args("action", "execute", "database", DB, "sql", "insert into r values ('x\"y')")).ok);
        String sql = "select \"v\" from \"r\"";
        JsonObject args = args("action", "query", "database", DB, "sql", sql);
        args.addProperty("withReceipt", true);
        ToolResult r = tool.execute(args);
        assertTrue(r.output, r.ok);
        JsonObject o = JsonParser.parseString(r.output).getAsJsonObject();
        assertEquals(1, o.get("returnedRows").getAsInt());
        assertEquals("x\"y", o.getAsJsonArray("rows").get(0).getAsJsonObject().get("v").getAsString());
        assertEquals(sha256(sql.trim()), o.get("sqlHash").getAsString());
        assertFalse(o.get("truncated").getAsBoolean());
    }

    @Test public void writeSqlStillRejectedBySqlGuardEvenWithDoubleQuotes() throws Exception {
        SqliteTool tool = tool();
        assertTrue(tool.execute(args("action", "execute", "database", DB, "sql", "create table g(v text)")).ok);
        assertTrue(tool.execute(args("action", "execute", "database", DB, "sql", "insert into g values ('keep')")).ok);
        ToolResult bad = tool.execute(args("action", "query", "database", DB, "sql", "delete from \"g\""));
        assertFalse(bad.ok);
        ToolResult check = tool.execute(args("action", "query", "database", DB, "sql", "select count(*) as c from g"));
        assertEquals(1, JsonParser.parseString(check.output).getAsJsonArray().get(0).getAsJsonObject().get("c").getAsInt());
        assertTemporaryDirHasNoLeftoverFiles();
    }

    @Test public void tempSqlAndHelperFilesAreCleanedUpOnSuccessAndError() throws Exception {
        SqliteTool tool = tool();
        assertTrue(tool.execute(args("action", "execute", "database", DB, "sql", "create table c(v text)")).ok);
        ToolResult err = tool.execute(args("action", "query", "database", DB, "sql", "select \"v\" from \"no_such_table_12345\""));
        assertFalse(err.output, err.ok);
        assertTrue(err.output, err.output.contains("no such table"));
        assertTemporaryDirHasNoLeftoverFiles();
    }

    @Test public void plainSqlDefaultOutputFormatUnchanged() throws Exception {
        SqliteTool tool = tool();
        assertTrue(tool.execute(args("action", "execute", "database", DB, "sql", "create table p(n integer)")).ok);
        assertTrue(tool.execute(args("action", "execute", "database", DB, "sql", "insert into p values (7)")).ok);
        ToolResult plain = tool.execute(args("action", "query", "database", DB, "sql", "select n from p"));
        assertTrue(plain.ok);
        JsonArray rows = JsonParser.parseString(plain.output).getAsJsonArray();
        assertEquals(1, rows.size());
        assertEquals(7, rows.get(0).getAsJsonObject().get("n").getAsInt());
        assertFalse(rows.get(0).getAsJsonObject().has("returnedRows"));
        assertTemporaryDirHasNoLeftoverFiles();
    }

    private SqliteTool tool() throws IOException {
        Path python = new PythonRuntime("").resolve();
        assertNotNull("本机应能找到 Python（与 SqliteTruthReceiptTest 同一运行前提）", python);
        return new SqliteTool(new Workspace(tmp.newFolder("ws").toPath().toString()), new PythonRuntime(""));
    }

    private void assertTemporaryDirHasNoLeftoverFiles() throws IOException {
        Path root = tmp.getRoot().toPath();
        try (java.util.stream.Stream<Path> paths = Files.walk(root)) {
            long leftovers = paths.filter(p -> {
                String n = p.getFileName().toString();
                return n.endsWith(".sql") || (n.startsWith("sqlite-") && n.endsWith(".py"));
            }).count();
            assertEquals("临时 SQL / helper 脚本文件应清理干净", 0L, leftovers);
        }
    }

    private static String sha256(String s) throws Exception {
        byte[] b = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        StringBuilder out = new StringBuilder(64);
        for (byte x : b) out.append(String.format(Locale.ROOT, "%02x", x & 255));
        return out.toString();
    }

    private static JsonObject args(String... kv) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < kv.length; i += 2) o.addProperty(kv[i], kv[i + 1]);
        return o;
    }
}
