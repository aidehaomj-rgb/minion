package com.minion.gui.input;

import com.minion.core.skills.Skill;

import java.util.ArrayList;
import java.util.List;

/** 斜杠补全数据：本地命令 + 技能条目（label=/skill <名>，desc=frontmatter 描述）。纯静态。 */
public final class SlashSuggester {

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

    /** 技能条目：选中插入 /skill <名>；desc 前标注来源（与 /skills 的 hint() 一致） */
    public static List<Suggestion> skillEntries(List<Skill> skills) {
        List<Suggestion> out = new ArrayList<Suggestion>();
        if (skills == null) return out;
        for (Skill s : skills) {
            String label = "/skill " + s.name;
            out.add(new Suggestion(label, label,
                    (com.minion.core.skills.Skill.SOURCE_PROJECT.equals(s.source) ? "[项目] " : "[内置] ")
                            + s.description, Suggestion.Type.SKILL));
        }
        return out;
    }

    /** SLASH 模式全集：内置命令 + 技能条目（每次敲键都会调用：内置部分只算一次） */
    public static List<Suggestion> all(List<Skill> skills) {
        List<Suggestion> out = new ArrayList<Suggestion>(BUILTINS);
        out.addAll(skillEntries(skills));
        return out;
    }

    private SlashSuggester() { }
}
