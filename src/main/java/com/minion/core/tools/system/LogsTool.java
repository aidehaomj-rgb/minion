package com.minion.core.tools.system;

import com.minion.core.config.Config;
import com.minion.core.tools.ToolArguments;

import com.google.gson.JsonObject;
import com.minion.core.diagnostics.DiagnosticLog;
import com.minion.core.tools.SchemaGenerator;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/** 诊断日志查看与脱敏导出。 */
public final class LogsTool implements Tool {
    private final Workspace workspace;
    private final Config config;
    public LogsTool(Workspace workspace) { this(workspace, null); }
    /** @param config 用于读 diagnostic.ring.enabled；传 null 时 metrics-export 与旧版逐字一致（不带工具诊断 ring） */
    public LogsTool(Workspace workspace, Config config) { this.workspace = workspace; this.config = config; }
    @Override public String name() { return "Logs"; }
    @Override public String description() { return "查看、聚类、导出或清理 Minion 脱敏诊断日志；cluster按本地错误模板聚合高频问题，不联网"; }
    @Override public JsonObject schema() { return SchemaGenerator.objectSchema("诊断日志", new String[]{"action", "lines", "path"}, new String[]{"action"}); }
    @Override public boolean isHighRisk(JsonObject args) { return "clear".equalsIgnoreCase(str(args, "action")); }
    @Override public ToolResult execute(JsonObject args) throws Exception {
        String action = str(args, "action").toLowerCase(Locale.ROOT);
        if ("cluster".equals(action)) {
            int count=Math.max(1,Math.min(integer(args,"lines",1000),5000));
            List<String> lines=DiagnosticLog.tail(count);
            return ToolResult.success(lines.isEmpty()?"暂无日志；路径="+DiagnosticLog.file():LogCluster.summarize(lines));
        }
        if ("tail".equals(action) || "status".equals(action)) {
            int count = integer(args, "lines", 100);
            List<String> lines = DiagnosticLog.tail(count);
            if (lines.isEmpty()) return ToolResult.success("暂无日志；路径=" + DiagnosticLog.file());
            StringBuilder sb = new StringBuilder();
            for (String line : lines) sb.append(line).append('\n');
            return ToolResult.success(sb.toString().trim());
        }
        if ("export".equals(action) || "metrics-export".equals(action)) {
            boolean metrics = "metrics-export".equals(action);
            String value = str(args, "path");
            Path target = exportTarget(value.isEmpty()
                    ? (metrics ? "minion-metrics.json" : "minion-support.log") : value);
            if (target == null) return ToolResult.error("日志与指标只能导出到当前工作区");
            boolean includeRing = metrics && config != null && config.diagnosticRingEnabled();
            Path exported = metrics ? com.minion.core.diagnostics.LocalMetrics.exportTo(target, includeRing)
                    : DiagnosticLog.exportTo(target);
            return ToolResult.success((metrics ? "脱敏指标" : "日志") + "已导出: " + exported
                    + (includeRing ? "（已含最近工具调用诊断 ring）" : ""));
        }
        if ("metrics".equals(action)) return ToolResult.success(
                com.minion.core.diagnostics.LocalMetrics.summaryText());
        if ("clear".equals(action)) { DiagnosticLog.clear(); return ToolResult.success("日志已清理"); }
        return ToolResult.error("未知 action: " + action + "（支持 status/tail/cluster/export/metrics/metrics-export/clear）");
    }
    private Path exportTarget(String value) {
        Path root = workspace.cwd().toAbsolutePath().normalize();
        Path target = root.resolve(value).normalize().toAbsolutePath();
        return com.minion.core.tools.PathsGuard.inside(workspace.workDir(), target) ? target : null;
    }
    private static String str(JsonObject o, String k) { return o.has(k) && !o.get(k).isJsonNull() ? o.get(k).getAsString() : ""; }
    private static int integer(JsonObject o, String k, int d) { return ToolArguments.integer(o, k, d); }
}
