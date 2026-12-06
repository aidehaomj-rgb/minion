package com.minion.core.tools.data;

import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.python.PythonRuntime;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

public class ExcelAdvancedTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test public void reconcileUsesUniqueKeysDecimalToleranceAndFullReport() throws Exception {
        Path root = tmp.newFolder("reconcile").toPath();
        Files.write(root.resolve("left.csv"), ("id,amount,name\n001,10.00,甲\n002,2.00,乙\n003,3.00,丙\n").getBytes(StandardCharsets.UTF_8));
        Files.write(root.resolve("right.csv"), ("id,amount,name\n001,10.04,甲\n002,2.10,乙\n004,4.00,丁\n").getBytes(StandardCharsets.UTF_8));
        ExcelTool tool = new ExcelTool(new Workspace(root.toString()), runtime());
        JsonObject args = args("reconcile", "left.csv", "report.csv");
        args.addProperty("otherPath", "right.csv"); args.addProperty("on", "id");
        args.addProperty("valueColumn", "amount,name"); args.addProperty("textColumns", "id");
        args.addProperty("data", "{\"tolerance\":\"0.05\"}");
        ToolResult result = tool.execute(args);
        assertTrue(result.output, result.ok);
        String csv = new String(Files.readAllBytes(root.resolve("report.csv")), StandardCharsets.UTF_8);
        assertTrue(csv, csv.contains("001"));
        assertTrue(csv, csv.contains("match"));
        assertTrue(csv, csv.contains("mismatch"));
        assertTrue(csv, csv.contains("left_only"));
        assertTrue(csv, csv.contains("right_only"));
        assertTrue(result.output, result.output.contains("\"mismatch\": 1"));
    }

    @Test public void reconcileRejectsAmbiguousKeysWithoutOutput() throws Exception {
        Path root = tmp.newFolder("duplicates").toPath();
        Files.write(root.resolve("left.csv"), "id,amount\n1,2\n1,3\n".getBytes(StandardCharsets.UTF_8));
        Files.write(root.resolve("right.csv"), "id,amount\n1,2\n".getBytes(StandardCharsets.UTF_8));
        ExcelTool tool = new ExcelTool(new Workspace(root.toString()), runtime());
        JsonObject args = args("reconcile", "left.csv", "report.csv");
        args.addProperty("otherPath", "right.csv"); args.addProperty("on", "id"); args.addProperty("valueColumn", "amount");
        ToolResult result = tool.execute(args);
        assertFalse(result.ok); assertTrue(result.output, result.output.contains("重复键"));
        assertFalse(Files.exists(root.resolve("report.csv")));
    }

    @Test public void csvChunkReadsGbkAndPublishesVerifiedManifest() throws Exception {
        Path root = tmp.newFolder("chunks").toPath();
        Files.write(root.resolve("gbk.csv"), "编号,名称\n001,甲\n002,乙\n003,丙\n004,丁\n005,戊\n".getBytes(Charset.forName("GBK")));
        ExcelTool tool = new ExcelTool(new Workspace(root.toString()), runtime());
        JsonObject args = args("csv_chunk", "gbk.csv", "parts");
        args.addProperty("textColumns", "编号"); args.addProperty("data", "{\"rowsPerChunk\":2}");
        ToolResult result = tool.execute(args);
        assertTrue(result.output, result.ok);
        assertTrue(Files.isRegularFile(root.resolve("parts/part-00003.csv")));
        String manifest = new String(Files.readAllBytes(root.resolve("parts/manifest.json")), StandardCharsets.UTF_8);
        assertTrue(manifest, manifest.contains("\"rows\": 5"));
        assertTrue(manifest, manifest.contains("gbk"));
        byte[] first = Files.readAllBytes(root.resolve("parts/part-00001.csv"));
        assertEquals(0xef, first[0] & 0xff); assertEquals(0xbb, first[1] & 0xff); assertEquals(0xbf, first[2] & 0xff);
        assertTrue(new String(first, StandardCharsets.UTF_8).contains("001"));
        ToolResult existing = tool.execute(args);
        assertFalse(existing.ok); assertTrue(existing.output, existing.output.contains("必须不存在"));
    }

    private PythonRuntime runtime() throws Exception {
        String exe = System.getProperty("minion.test.python", "");
        Assume.assumeTrue(Files.isRegularFile(java.nio.file.Paths.get(exe)));
        PythonRuntime py = new PythonRuntime(exe);
        PythonRuntime.RunResult check = py.runCode("import pandas", new Workspace(tmp.getRoot().getPath()).cwd(), 30);
        Assume.assumeTrue("test Python lacks pandas: " + check.output, check.ok());
        return py;
    }

    private static JsonObject args(String action, String path, String output) {
        JsonObject o = new JsonObject(); o.addProperty("action", action);
        o.addProperty("path", path); o.addProperty("outputPath", output); return o;
    }
}
