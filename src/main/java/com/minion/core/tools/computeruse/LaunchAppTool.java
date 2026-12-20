package com.minion.core.tools.computeruse;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.minion.core.tools.SchemaGenerator;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolArguments;
import com.minion.core.tools.ToolResult;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/** 只启动 approvedApps 明确批准的 exe，不经过命令解释器。 */
public final class LaunchAppTool implements Tool {
    private final ComputerUseConfig config;
    private final ComputerUseSession session;
    public LaunchAppTool(ComputerUseConfig config, ComputerUseSession session) { this.config = config; this.session = session; }

    @Override public String name() { return "LaunchApp"; }
    @Override public String description() { return "启动 computerUse.approvedApps 中明确批准的桌面 exe。action=launch，path 为 exe 路径，arguments 为字符串数组；不经过 shell。返回进程和前台窗口核验状态。"; }
    @Override public JsonObject schema() {
        JsonObject out = SchemaGenerator.objectSchema(description(), new String[]{"action", "path", "arguments"}, new String[]{"action", "path"});
        JsonObject items = new JsonObject(); items.addProperty("type", "string");
        out.getAsJsonObject("properties").getAsJsonObject("arguments").add("items", items);
        return out;
    }
    @Override public boolean isHighRisk(JsonObject args) { return true; }
    @Override public String riskDetail(JsonObject args) { return "启动批准的桌面程序 " + ToolArguments.text(args, "path", ""); }

    @Override public ToolResult execute(JsonObject args) {
        String backgroundProblem = ComputerUseSession.backgroundRejection("LaunchApp", args);
        if (backgroundProblem != null) return ToolResult.errorWithoutSideEffects(backgroundProblem);
        if (!"launch".equals(ToolArguments.text(args, "action", ""))) return ToolResult.errorWithoutSideEffects("action 必须是 launch");
        try {
            Path exe = Paths.get(ToolArguments.text(args, "path", "")).toRealPath();
            if (!Files.isRegularFile(exe) || !exe.getFileName().toString().toLowerCase().endsWith(".exe"))
                return ToolResult.errorWithoutSideEffects("只允许启动真实存在的 exe 文件");
            String identity = exe.toString();
            if (!ComputerAppPolicy.explicitlyApproved(identity, config.approvedApps, config.deniedApps))
                return ToolResult.errorWithoutSideEffects("程序未被 computerUse.approvedApps 明确批准，或已被 deniedApps 拒绝：" + identity);
            List<String> command = new ArrayList<String>(); command.add(identity);
            if (args.has("arguments")) {
                if (!args.get("arguments").isJsonArray()) return ToolResult.errorWithoutSideEffects("arguments 必须是字符串数组");
                JsonArray values = args.getAsJsonArray("arguments");
                if (values.size() > 16) return ToolResult.errorWithoutSideEffects("arguments 最多 16 项");
                for (JsonElement value : values) {
                    if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) return ToolResult.errorWithoutSideEffects("arguments 必须是字符串数组");
                    String argument = value.getAsString();
                    if (argument.length() > 1024 || argument.indexOf('\0') >= 0) return ToolResult.errorWithoutSideEffects("启动参数超长或含 NUL");
                    command.add(argument);
                }
            }
            Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
            drain(process);
            Thread.sleep(200);
            JsonObject out = new JsonObject(); out.addProperty("status", "started"); out.addProperty("processAlive", process.isAlive());
            out.addProperty("path", identity);
            if (!process.isAlive()) {
                out.addProperty("status", "start_failed"); out.addProperty("reason", "进程启动后立即退出");
                return ToolResult.error(out.toString());
            }
            String foreground = Win32Gui.foregroundProcessPath();
            boolean confirmed = !foreground.isEmpty() && ComputerAppPolicy.normalize(foreground).equals(ComputerAppPolicy.normalize(identity));
            out.addProperty("foregroundConfirmed", confirmed);
            if (confirmed) out.addProperty("inputTargetId", session.bindInputTarget().id);
            else out.addProperty("next", "进程已启动，但目标窗口尚未成为可核验前台；请 Window list/activate 后再输入，不要重复启动");
            return ToolResult.success(out.toString());
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt(); session.markUncertain("LaunchApp:launch");
            return ToolResult.error("程序已经尝试启动，前台状态未核验；不要重复启动，请人工核对");
        } catch (Exception problem) {
            return ToolResult.errorWithoutSideEffects("启动失败：" + problem.getMessage());
        }
    }

    private static void drain(final Process process) {
        Thread thread = new Thread(() -> {
            try (java.io.InputStream in = process.getInputStream()) {
                byte[] buffer = new byte[1024]; while (in.read(buffer) >= 0) { }
            } catch (Exception ignored) { }
        }, "minion-launched-app-output");
        thread.setDaemon(true); thread.start();
    }
}
