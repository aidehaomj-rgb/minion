package com.minion.gui.input;

import com.minion.core.plugins.PluginLoader.PluginCommand;
import com.minion.core.skills.Skill;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** 斜杠补全数据：本地命令 + 技能条目（label=/skill <名>，desc=frontmatter 描述）+ 插件命令。纯静态。 */
public final class SlashSuggester {

    private static final List<PluginCommand> NO_PLUGIN_COMMANDS = Collections.emptyList();
    private static final List<Suggestion> BUILTINS = builtins();

    /** 内置命令（含描述，供弹层右侧灰字展示）：与 Ctrl+K 面板同取 /help 清单——命令只写进 /help 就会出现在这里
     *  （2026-11-28 前是另一份手写清单，连 /plan 都没有）。另补 /session：它在清单里只作为 /sessions 那行的说明出现。 */
    private static List<Suggestion> builtins() {
        List<Suggestion> out = new ArrayList<Suggestion>();
        for (String[] entry : com.minion.gui.command.CommandDispatcher.helpCatalog())
            out.add(new Suggestion(entry[0], entry[0], entry[1], Suggestion.Type.COMMAND));
        out.add(new Suggestion("/session", "/session", "会话置顶 / 归档 / 分叉 / 导入导出", Suggestion.Type.COMMAND));
        return out;
    }

    /** 技能条目：选中插入 /skill <名>；desc 前标注来源（项目 / 内置 / 插件，与 /skills 的 tag 同口径） */
    public static List<Suggestion> skillEntries(List<Skill> skills) {
        List<Suggestion> out = new ArrayList<Suggestion>();
        if (skills == null) return out;
        for (Skill s : skills) {
            String label = "/skill " + s.name;
            out.add(new Suggestion(label, label, "[" + sourceTag(s.source) + "] " + s.description, Suggestion.Type.SKILL));
        }
        return out;
    }

    /** 插件命令条目（2026-12-07 W6）：/<插件>:<命令>，desc 前标注 [插件:<名>]；写了 argument-hint 的插在命令后面 */
    public static List<Suggestion> pluginCommandEntries(List<PluginCommand> commands) {
        List<Suggestion> out = new ArrayList<Suggestion>();
        if (commands == null) return out;
        for (PluginCommand c : commands) {
            String label = "/" + c.qualified();
            String insert = c.argumentHint.isEmpty() ? label + " " : label + " " + c.argumentHint;
            out.add(new Suggestion(label, insert, "[插件:" + c.plugin + "] " + c.summary(), Suggestion.Type.COMMAND));
        }
        return out;
    }

    private static String sourceTag(String source) {
        return Skill.SOURCE_PROJECT.equals(source) ? "项目"
                : Skill.SOURCE_PLUGIN.equals(source) ? "插件" : "内置";
    }

    /** SLASH 模式全集（内置命令 + 技能条目）：没有装配插件命令的场合 */
    public static List<Suggestion> all(List<Skill> skills) {
        return all(skills, NO_PLUGIN_COMMANDS);
    }

    /** SLASH 模式全集：内置命令 + 技能条目 + 插件命令（每次敲键都会调用：内置部分只算一次） */
    public static List<Suggestion> all(List<Skill> skills, List<PluginCommand> pluginCommands) {
        List<Suggestion> out = new ArrayList<Suggestion>(BUILTINS);
        out.addAll(skillEntries(skills));
        out.addAll(pluginCommandEntries(pluginCommands));
        return out;
    }

    private SlashSuggester() { }
}
