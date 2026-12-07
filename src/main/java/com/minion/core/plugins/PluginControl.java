package com.minion.core.plugins;

import com.minion.core.tools.plugin.ToolPlugin;
import com.minion.core.tools.plugin.ToolPluginManager;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * 统一的插件控制门面（2026-12-07 内网效能升级 W8）：内置工具插件与外部包插件走同一组入口——
 * {@link #listAll()}、{@link #enable(String)}、{@link #disable(String)}、{@link #install(String)}、
 * {@link #uninstall(String)}、{@link #rollback(String)}、{@link #health(String)}、{@link #reload()}。
 * 两类插件仍各有自己的配置格式，但启停、健康检查、重载只有这一套。
 *
 * <p>状态变了之后要重载并让已打开的会话生效：装配方用 {@link #onReload(Reload)} 接上
 * （界面 SessionManager / Headless 各自实现）。没接的话这里只改落盘状态。
 */
public final class PluginControl {
    /** 状态变了之后：重载并把结果对已打开的会话生效，返回一句附加说明（没有可空串） */
    public interface Reload {
        /** @param focusPlugin 刚启用 / 刚装上、可能带着没批准的可执行能力的插件（没有传 null） */
        String reload(String focusPlugin);
    }

    private final PluginInstaller packages;
    private final ToolPluginManager builtins;
    private Reload reload;

    public PluginControl(PluginInstaller packages, ToolPluginManager builtins) {
        this.packages = packages;
        this.builtins = builtins;
    }

    public PluginControl onReload(Reload reload) {
        this.reload = reload;
        return this;
    }

    public boolean isBuiltin(String id) {
        return builtins != null && builtins.plugin(id) != null;
    }

    /** null 表示不是内置插件，由调用方继续走包插件流程。 */
    public String setBuiltinEnabled(String id, boolean enabled) {
        if (!isBuiltin(id)) return null;
        ToolPlugin plugin = builtins.plugin(id);
        if (enabled && !plugin.canEnable() && !plugin.enabled())
            return "启用失败：" + id + " 尚未完成必要配置，请先在“插件与工具”设置页配置";
        builtins.setEnabled(id, enabled);
        return (enabled ? "已启用内置工具插件 " : "已停用内置工具插件 ") + id + "（各会话下一轮工具请求生效）";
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

    /** 全部插件的状态行：内置工具插件在前，包插件在后 */
    public List<String> listAll() {
        List<String> out = builtinHealth();
        if (packages != null) for (PluginInstaller.Health report : packages.health()) out.add(report.text());
        return out;
    }

    /** 启用一个插件：内置的或包插件都行。返回一句结果（含重载说明） */
    public String enable(String id) { return setEnabled(id, true); }

    /** 停用一个插件：内置的或包插件都行。返回一句结果（含重载说明） */
    public String disable(String id) { return setEnabled(id, false); }

    public String setEnabled(String id, boolean enabled) {
        if (isBuiltin(id)) return setBuiltinEnabled(id, enabled);
        if (packages == null || !installed(id)) return "未安装: " + id;
        return packages.setEnabled(id, enabled) + afterChange(enabled ? id : null);
    }

    /** 安装：参数是一个存在的文件（.zip 离线包）就按离线包导入，否则到本地市场里找同名插件 */
    public String install(String nameOrArchive) {
        if (packages == null) return "插件子系统没有装配";
        Path archive = Paths.get(nameOrArchive);
        String result = Files.isRegularFile(archive) ? packages.installArchive(archive) : packages.install(nameOrArchive);
        return result.startsWith("已安装") ? result + afterChange(packages.lastInstalled()) : result;
    }

    public String uninstall(String id) {
        if (packages == null) return "插件子系统没有装配";
        String result = packages.uninstall(id);
        return result.startsWith("已卸载") ? result + afterChange(null) : result;
    }

    public String rollback(String id) {
        if (packages == null) return "插件子系统没有装配";
        String result = packages.rollback(id);
        return result.startsWith("已回退") ? result + afterChange(id) : result;
    }

    /** 一个插件的健康报告：内置的或包插件都行 */
    public String health(String id) {
        String builtin = builtinHealth(id);
        return builtin != null ? builtin : packages == null ? "未安装: " + id : packages.health(id).text();
    }

    /** 全部插件的健康报告（内置在前） */
    public List<String> health() {
        return listAll();
    }

    /** 按当前落盘状态重载（装配方实现）；没接重载 = 空串 */
    public String reload() {
        return afterChange(null);
    }

    private boolean installed(String id) {
        for (PluginInstaller.Installed i : packages.installed()) if (i.name.equals(id)) return true;
        return false;
    }

    private String afterChange(String focusPlugin) {
        return reload == null ? "" : reload.reload(focusPlugin);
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
