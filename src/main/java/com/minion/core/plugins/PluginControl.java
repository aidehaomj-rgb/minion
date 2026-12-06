package com.minion.core.plugins;

import com.minion.core.tools.plugin.ToolPlugin;
import com.minion.core.tools.plugin.ToolPluginManager;

import java.util.ArrayList;
import java.util.List;

/**
 * 统一用户侧插件控制：内置工具插件沿用 ToolRegistry 的真实 gate，包插件沿用安装器状态。
 * 两类插件仍有各自配置格式，但启停和健康检查不再各走一套互相矛盾的命令。
 */
public final class PluginControl {
    private final PluginInstaller packages;
    private final ToolPluginManager builtins;

    public PluginControl(PluginInstaller packages, ToolPluginManager builtins) {
        this.packages = packages;
        this.builtins = builtins;
    }

    public boolean isBuiltin(String id) {
        return builtins != null && builtins.plugin(id) != null;
    }

    /** null 表示不是内置插件，由调用方继续走包插件流程。 */
    public String setBuiltinEnabled(String id, boolean enabled) {
        if (!isBuiltin(id)) return null;
        ToolPlugin plugin = builtins.plugin(id);
        if (enabled && !plugin.canEnable() && !plugin.enabled())
            return "启用失败：" + id + " 尚未完成必要配置，请先在“工具”设置页配置";
        builtins.setEnabled(id, enabled);
        return (enabled ? "已启用内置工具插件 " : "已停用内置工具插件 ") + id + "（下一轮工具请求生效）";
    }

    public String builtinHealth(String id) {
        if (!isBuiltin(id)) return null;
        return health(builtins.plugin(id));
    }

    public List<String> builtinHealth() {
        List<String> reports = new ArrayList<String>();
        if (builtins != null) for (ToolPlugin plugin : builtins.plugins()) reports.add(health(plugin));
        return reports;
    }

    private static String health(ToolPlugin plugin) {
        List<String> issues = new ArrayList<String>();
        if (plugin.enabled() && !plugin.canEnable()) issues.add("已启用但必要配置缺失");
        String status = plugin.statusText();
        return "内置 " + plugin.id() + " [" + (plugin.enabled() ? "启用" : "停用") + "] "
                + (issues.isEmpty() ? "状态正常" : String.join("；", issues))
                + (status == null || status.trim().isEmpty() ? "" : "（" + status.trim() + "）");
    }
}
