package com.minion.core.tools.dev;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/** 路线图 T18：RepoMap（CodeIndex action=map）——定义与入度、SQL、孤儿符号、上限、缓存按内容失效、越界与取消。 */
public class RepoMapTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    @Before @After public void cleanCache() { RepoMap.clearCache(); }

    private Path write(String path, String source) throws Exception {
        Path p = tmp.getRoot().toPath().resolve(path);
        Files.createDirectories(p.getParent());
        Files.write(p, source.getBytes("UTF-8"));
        return p;
    }
    private JsonObject args() { JsonObject o = new JsonObject(); o.addProperty("action", "map"); return o; }
    private JsonObject run(JsonObject args) throws Exception {
        ToolResult result = new CodeIndexTool(new Workspace(tmp.getRoot().getAbsolutePath())).execute(args);
        assertTrue(result.output, result.ok);
        return new JsonParser().parse(result.output).getAsJsonObject();
    }
    private static List<String> strings(JsonElement array, String field) {
        List<String> out = new ArrayList<String>();
        for (JsonElement e : array.getAsJsonArray()) out.add(e.getAsJsonObject().get(field).getAsString());
        return out;
    }
    private static JsonObject symbol(JsonObject map, String name) {
        for (JsonElement e : map.getAsJsonArray("hot_symbols")) {
            JsonObject s = e.getAsJsonObject();
            if (name.equals(s.get("symbol").getAsString())) return s;
        }
        return null;
    }

    @Test public void ranksFilesAndSymbolsByInboundReferences() throws Exception {
        write("src/core/Order.java", "public class Order {\n    private String id;\n    public String getId() { return id; }\n}\n");
        write("src/core/OrderService.java", "public class OrderService {\n    public Order load(String id) { return new Order(); }\n    public OrderService() { load(\"x\"); }\n}\n");
        write("src/web/OrderController.java", "public class OrderController {\n    private final OrderService service;\n    public OrderController(OrderService s) { service = s; Order o = service.load(\"1\"); }\n}\n");
        JsonObject map = run(args());
        assertTrue(map.get("complete").getAsBoolean());
        assertEquals(3, map.get("files_scanned").getAsInt());
        assertEquals("miss", map.get("cache").getAsString());
        // Order 被两个文件各引用若干次；OrderService 被 Controller 提及；Controller 没人引用 → 孤儿
        assertTrue(symbol(map, "Order").get("refs").getAsInt() >= 3);
        assertTrue(symbol(map, "OrderService").get("refs").getAsInt() >= 2);
        assertEquals("class", symbol(map, "Order").get("kind").getAsString());
        assertEquals("method", symbol(map, "load").get("kind").getAsString());
        assertTrue("热点按入度降序", strings(map.get("hot_symbols"), "symbol").indexOf("Order") < strings(map.get("hot_symbols"), "symbol").indexOf("OrderService"));
        List<String> files = strings(map.get("hot_files"), "file");
        assertEquals("定义了最常被引用的符号的文件排最前", "src/core/Order.java", files.get(0));
        assertTrue(files.contains("src/web/OrderController.java"));
        JsonObject top = map.getAsJsonArray("hot_files").get(0).getAsJsonObject();
        assertEquals("Order", top.getAsJsonArray("top").get(0).getAsJsonObject().get("symbol").getAsString());
        assertTrue(top.get("symbols").getAsInt() >= 2);
    }

    @Test public void onlyTheExternallyVisibleSkeletonCountsNotLocals() throws Exception {
        write("svc/Service.java", "public class Service {\n"
                + "    public static final int MAX = 9;\n"
                + "    private final String name = \"x\";\n"
                + "    public int work(String input) {\n"
                + "        StringBuilder out = new StringBuilder();\n"
                + "        final String local = input.trim();\n"
                + "        for (int i = 0; i < MAX; i++) out.append(local);\n"
                + "        return out.length();\n"
                + "    }\n"
                + "    void helper() { }\n"                       // 包内可见、无修饰符：不算（词法上分不清与局部的区别）
                + "}\n");
        JsonObject map = run(args());
        assertEquals("field", symbol(map, "MAX").get("kind").getAsString());
        assertEquals("method", symbol(map, "work").get("kind").getAsString());
        assertEquals("class", symbol(map, "Service").get("kind").getAsString());
        for (String local : new String[] {"out", "local", "input", "i", "for", "helper", "StringBuilder", "String"})
            assertNull("不是对外骨架：" + local, symbol(map, local));
        assertTrue(symbol(map, "name") == null || symbol(map, "name").get("kind").getAsString().equals("field"));
    }

    @Test public void pythonAndExportsContributeDefinitions() throws Exception {
        write("a.py", "class Worker:\n    def work(self):\n        return 1\n\nlocal_variable = 3\n");
        write("b.js", "export function launch() {}\nfunction hidden() {}\nconst inner = () => launch();\n");
        JsonObject map = run(args());
        assertEquals("class", symbol(map, "Worker").get("kind").getAsString());
        assertEquals("def", symbol(map, "work").get("kind").getAsString());
        assertNull("模块级赋值不算符号", symbol(map, "local_variable"));
        assertEquals("function", symbol(map, "launch").get("kind").getAsString());
        assertEquals("function", symbol(map, "hidden").get("kind").getAsString());
        assertNull(symbol(map, "inner"));
    }

    @Test public void commentsAndStringsDoNotCountAsReferences() throws Exception {
        write("a.js", "function launch() {}\n// launch()\nconst s = 'launch()'; /* launch */\n");
        write("b.js", "// launch was mentioned here only in a comment\n");
        JsonObject map = run(args());
        assertEquals("注释和字符串里的提及不算入度", 0, symbol(map, "launch").get("refs").getAsInt());
        JsonObject orphans = map.getAsJsonObject("orphans");
        assertEquals(1, orphans.get("count").getAsInt());
        assertEquals("launch", orphans.getAsJsonArray("sample").get(0).getAsString());
    }

    @Test public void sqlTablesAndViewsAreSymbolsWithCaseInsensitiveReferences() throws Exception {
        write("db/schema.sql", "CREATE TABLE IF NOT EXISTS t_order (\n  id BIGINT PRIMARY KEY\n);\nCREATE VIEW v_daily AS SELECT id FROM t_order; -- t_order in a comment\n");
        write("db/report.sql", "SELECT o.id FROM T_ORDER o JOIN v_daily v ON v.id = o.id;\nUPDATE t_order SET id = 1;\n");
        JsonObject map = run(args());
        assertEquals("table", symbol(map, "t_order").get("kind").getAsString());
        assertEquals("view", symbol(map, "v_daily").get("kind").getAsString());
        assertTrue("大小写不敏感：T_ORDER 也算", symbol(map, "t_order").get("refs").getAsInt() >= 3);
        assertTrue(symbol(map, "v_daily").get("refs").getAsInt() >= 1);
        assertEquals("db/schema.sql", symbol(map, "t_order").get("file").getAsString());
    }

    @Test public void languagesFilterAndNoiseNames() throws Exception {
        write("a.java", "public class A { public String toString() { return \"a\"; } }\n");
        write("b.py", "class B:\n    pass\n");
        JsonObject only = args(); only.addProperty("languages", "java");
        JsonObject onlyJava = run(only);
        assertEquals(1, onlyJava.get("files_scanned").getAsInt());
        assertEquals("[\"java\"]", onlyJava.get("languages").toString());
        assertEquals(2, run(args()).get("files_scanned").getAsInt());
        assertEquals("到处都有的名字不进热点", null, symbol(run(args()), "toString"));
        JsonObject unknownArgs = args(); unknownArgs.addProperty("languages", "cobol");
        assertEquals("认不出的语言等同不限定", 2, run(unknownArgs).get("files_scanned").getAsInt());
    }

    @Test public void cacheIsKeyedByContentNotBySizeOrMtime() throws Exception {
        String before = "public class A { public void launch() { launch(); } }\n", after_text = before.replace("launch();", "         ");
        Path file = write("a.java", before);
        JsonObject first = run(args());
        assertEquals("miss", first.get("cache").getAsString());
        assertEquals(0, first.getAsJsonObject("orphans").get("count").getAsInt());
        assertEquals("hit", run(args()).get("cache").getAsString());
        long size = Files.size(file), time = Files.getLastModifiedTime(file).toMillis();
        // 同样大小、把修改时间也改回去，只改内容：去掉那次调用，launch 就成了孤儿——缓存必须失效
        assertEquals(before.length(), after_text.length());
        Files.write(file, after_text.getBytes("UTF-8"));
        Files.setLastModifiedTime(file, FileTime.fromMillis(time));
        assertEquals(size, Files.size(file));
        JsonObject after = run(args());
        assertEquals("miss", after.get("cache").getAsString());
        assertEquals("内容变了：launch 不再被引用", 1, after.getAsJsonObject("orphans").get("count").getAsInt());
        assertTrue("最多只留 4 份", RepoMap.cachedEntries() <= 4);
    }

    @Test public void limitsAndSkippedDirectoriesAreReported() throws Exception {
        write("node_modules/x.js", "function hidden() {}\n");
        write("target/A.java", "class Skipped {}\n");
        for (int i = 0; i < 5; i++) write("src/C" + i + ".java", "public class C" + i + " { public void go" + i + "() { go" + i + "(); } }\n");
        JsonObject limitedArgs = args(); limitedArgs.addProperty("max_files", 2);
        JsonObject limited = run(limitedArgs);
        assertEquals(2, limited.get("files_scanned").getAsInt());
        assertTrue(limited.get("truncated").getAsBoolean());
        assertFalse(limited.get("complete").getAsBoolean());
        assertTrue(limited.get("reasons").toString().contains("max_files"));
        JsonObject fewArgs = args(); fewArgs.addProperty("max_entries", 1);
        JsonObject few = run(fewArgs);
        assertEquals(1, few.getAsJsonArray("hot_files").size());
        assertEquals(1, few.getAsJsonArray("hot_symbols").size());
        assertEquals("node_modules / target 不扫描", 5, run(args()).get("files_scanned").getAsInt());
        JsonObject bad = args(); bad.addProperty("max_files", 0);
        assertFalse(new CodeIndexTool(new Workspace(tmp.getRoot().getAbsolutePath())).execute(bad).ok);
    }

    @Test public void pathStaysInsideTheWorkspaceAndCancellationStopsEarly() throws Exception {
        write("src/A.java", "class A {}\n");
        JsonObject outside = run(args()); outside.addProperty("path", "..");
        ToolResult refused = new CodeIndexTool(new Workspace(tmp.getRoot().getAbsolutePath())).execute(outside);
        assertFalse(refused.ok);
        java.util.concurrent.atomic.AtomicInteger polls = new java.util.concurrent.atomic.AtomicInteger();
        CodeIndexTool cancelling = new CodeIndexTool(new Workspace(tmp.getRoot().getAbsolutePath()), () -> polls.incrementAndGet() > 3);
        ToolResult stopped = cancelling.execute(args());
        assertTrue(stopped.output, stopped.ok);
        JsonObject map = new JsonParser().parse(stopped.output).getAsJsonObject();
        assertTrue(map.get("cancelled").getAsBoolean());
        assertFalse(map.get("complete").getAsBoolean());
        JsonObject wrong = args(); wrong.addProperty("action", "graph");
        assertFalse(new CodeIndexTool(new Workspace(tmp.getRoot().getAbsolutePath())).execute(wrong).ok);
    }
}
