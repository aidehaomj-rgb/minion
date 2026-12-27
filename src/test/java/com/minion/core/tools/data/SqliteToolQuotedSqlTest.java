package com.minion.core.tools.data;

import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.python.PythonRuntime;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

/** Regression coverage for SQL containing double quotes on Windows argv. */
public class SqliteToolQuotedSqlTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test public void executeCreateTableWithQuotedIdentifiers() throws Exception {
        SqliteTool tool = tool();
        ToolResult result = tool.execute(args("action", "execute", "database", "quoted.db",
                "sql", "create table \"quoted table\"(\"value\" text)"));
        assertTrue(result.output, result.ok);
    }

    @Test public void executeInsertValueContainingDoubleQuote() throws Exception {
        SqliteTool tool = tool();
        execute(tool, "create table t(value text)");
        ToolResult result = tool.execute(args("action", "execute", "database", "quoted.db",
                "sql", "insert into t values ('a \"quoted\" value')"));
        assertTrue(result.output, result.ok);
    }

    @Test public void queryQuotedIdentifiersReturnsRows() throws Exception {
        SqliteTool tool = tool();
        execute(tool, "create table \"t\"(\"name\" text)");
        execute(tool, "insert into \"t\" values ('alpha')");
        ToolResult result = tool.execute(args("action", "query", "database", "quoted.db",
                "sql", "select \"name\" from \"t\""));
        assertTrue(result.output, result.ok);
        assertTrue(result.output, result.output.contains("alpha"));
    }

    @Test public void queryQuotedStringWithNewlineKeepsSqlIntact() throws Exception {
        SqliteTool tool = tool();
        execute(tool, "create table t(value text)");
        ToolResult result = tool.execute(args("action", "query", "database", "quoted.db",
                "sql", "select 'line 1 \"quoted\"'\nfrom t"));
        assertTrue(result.output, result.ok);
    }

    @Test public void executeMultilineSqlWithQuotedComment() throws Exception {
        SqliteTool tool = tool();
        String sql = "-- \"quoted comment\"\ncreate table t(value text);\ninsert into t values ('ok')";
        ToolResult result = tool.execute(args("action", "execute", "database", "quoted.db", "sql", sql));
        assertTrue(result.output, result.ok);
    }

    @Test public void executeErrorReportsOriginalQuotedSqlLine() throws Exception {
        SqliteTool tool = tool();
        String sql = "create table t(value text);\ninsert into t values ('ok');\nselect \"missing from t";
        ToolResult result = tool.execute(args("action", "execute", "database", "quoted.db", "sql", sql));
        assertFalse(result.ok);
        assertTrue(result.output, result.output.contains("no such column") || result.output.contains("missing"));
    }

    @Test public void schemaActionStillCleansTemporarySqlFile() throws Exception {
        SqliteTool tool = tool();
        execute(tool, "create table t(value text)");
        ToolResult result = tool.execute(args("action", "schema", "database", "quoted.db",
                "sql", "-- \"unused\""));
        assertTrue(result.output, result.ok);
        assertTemporaryDirectoryEmpty();
    }

    @Test public void failedQuotedSqlStillCleansTemporaryFiles() throws Exception {
        SqliteTool tool = tool();
        ToolResult result = tool.execute(args("action", "execute", "database", "quoted.db",
                "sql", "create table \"broken\"(value text"));
        assertFalse(result.ok);
        assertTemporaryDirectoryEmpty();
    }

    private SqliteTool tool() throws IOException {
        Path python = new PythonRuntime("").resolve();
        assertNotNull(python);
        return new SqliteTool(new Workspace(tmp.newFolder("ws").toPath().toString()), new PythonRuntime(""));
    }

    private static void execute(SqliteTool tool, String sql) throws Exception {
        ToolResult result = tool.execute(args("action", "execute", "database", "quoted.db", "sql", sql));
        assertTrue(result.output, result.ok);
    }

    private void assertTemporaryDirectoryEmpty() throws IOException {
        Path root = tmp.getRoot().toPath();
        try (java.util.stream.Stream<Path> paths = Files.walk(root)) {
            assertFalse(paths.anyMatch(p -> p.getFileName().toString().endsWith(".sql") ||
                    p.getFileName().toString().endsWith(".py")));
        }
    }

    private static JsonObject args(String... pairs) {
        JsonObject result = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) result.addProperty(pairs[i], pairs[i + 1]);
        return result;
    }
}
