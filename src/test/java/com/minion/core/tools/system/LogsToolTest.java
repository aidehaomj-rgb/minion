package com.minion.core.tools.system;

import com.google.gson.JsonObject;
import com.minion.core.diagnostics.DiagnosticLog;
import com.minion.core.diagnostics.LocalMetrics;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

public class LogsToolTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static JsonObject action(String action, String path) {
        JsonObject args = new JsonObject();
        args.addProperty("action", action);
        if (path != null) args.addProperty("path", path);
        return args;
    }

    @Test public void metricsCanBeViewedAndExportedOnlyInsideTheWorkspace() throws Exception {
        Path app = tmp.newFolder("app").toPath();
        Path work = tmp.newFolder("work").toPath();
        DiagnosticLog.initialize(app);
        LocalMetrics.recordTool("Read", 9, true);
        LogsTool tool = new LogsTool(new Workspace(work.toString()));
        ToolResult summary = tool.execute(action("metrics", null));
        assertTrue(summary.ok);
        assertTrue(summary.output.contains("工具调用: 1"));

        ToolResult exported = tool.execute(action("metrics-export", "reports/metrics.json"));
        assertTrue(exported.output, exported.ok);
        assertTrue(Files.exists(work.resolve("reports/metrics.json")));

        ToolResult rejected = tool.execute(action("metrics-export", "../escape.json"));
        assertFalse(rejected.ok);
        assertFalse(Files.exists(work.resolveSibling("escape.json")));
    }
}
