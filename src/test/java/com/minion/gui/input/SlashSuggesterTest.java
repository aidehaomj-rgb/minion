package com.minion.gui.input;

import com.minion.core.plugins.PluginLoader.PluginCommand;
import com.minion.core.skills.Skill;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

public class SlashSuggesterTest {

    /** 补全清单与 Ctrl+K 面板同取 /help：命令只写进 /help 就会出现在打 `/` 的弹层里 */
    @Test public void builtins_comeFromTheHelpCatalogPlusSession() {
        List<Suggestion> all = SlashSuggester.all(Arrays.<Skill>asList());
        List<String> listed = new ArrayList<String>();
        List<Suggestion> commands = new ArrayList<Suggestion>();
        for (Suggestion s : all)
            if (s.type == Suggestion.Type.COMMAND) { listed.add(s.insertText); commands.add(s); }
        List<String[]> catalog = com.minion.gui.command.CommandDispatcher.helpCatalog();
        assertEquals(catalog.size() + 1, listed.size());
        int at = 0;
        for (String[] entry : catalog) {
            assertEquals(entry[0], commands.get(at).insertText);
            assertEquals(entry[0] + " 的说明与 /help 一致", entry[1], commands.get(at).desc);
            at++;
        }
        assertEquals("/session", commands.get(at).insertText);
        assertEquals("/help", all.get(0).insertText);
        assertTrue(listed.toString(), listed.containsAll(Arrays.asList(
                "/plan", "/normal", "/model", "/auto", "/full", "/default", "/sessions", "/context", "/permissions")));
        assertEquals("没有重复条目", listed.size(), new java.util.HashSet<String>(listed).size());
    }

    @Test public void skillEntries_insertFullSkillCommand() {
        List<Suggestion> all = SlashSuggester.all(Arrays.asList(
                new Skill("brainstorming", "需求头脑风暴", "正文", "f.md", Skill.SOURCE_GLOBAL)));
        Suggestion skill = null;
        for (Suggestion s : all) if (s.type == Suggestion.Type.SKILL) skill = s;
        assertNotNull(skill);
        assertEquals("/skill brainstorming", skill.insertText);
        assertTrue(skill.desc.contains("需求头脑风暴"));
    }

    @Test public void skillsOnly_excludesBuiltins() {
        List<Suggestion> only = SlashSuggester.skillEntries(Arrays.asList(
                new Skill("brainstorming", "需求头脑风暴", "正文", "f.md", Skill.SOURCE_GLOBAL)));
        assertEquals(1, only.size());
        assertEquals(Suggestion.Type.SKILL, only.get(0).type);
    }

    /** 2026-12-07 W6：插件命令进补全，写作 /<插件>:<命令>，标 [插件:<名>]；技能来源分项目 / 内置 / 插件三种 */
    @Test public void pluginCommandsAreNamespacedAndTaggedWithTheirPlugin() {
        PluginCommand deploy = PluginCommand.parse("demo", "deploy", java.nio.file.Paths.get("C:/plugins/demo"),
                "---\ndescription: 按清单部署\nargument-hint: <环境>\n---\n正文");
        PluginCommand bare = PluginCommand.parse("team", "check", java.nio.file.Paths.get("C:/plugins/team"), "检查");
        List<Suggestion> entries = SlashSuggester.pluginCommandEntries(Arrays.asList(deploy, bare));
        assertEquals(2, entries.size());
        assertEquals("/demo:deploy", entries.get(0).label);
        assertEquals("/demo:deploy <环境>", entries.get(0).insertText);
        assertEquals("[插件:demo] 按清单部署", entries.get(0).desc);
        assertEquals(Suggestion.Type.COMMAND, entries.get(0).type);
        assertEquals("/team:check ", entries.get(1).insertText);
        assertEquals("没写 description 的给一句占位", "[插件:team] 插件命令", entries.get(1).desc);
        assertTrue(SlashSuggester.pluginCommandEntries(null).isEmpty());

        List<Suggestion> all = SlashSuggester.all(Arrays.<Skill>asList(), Arrays.asList(deploy));
        assertEquals("内置 + /session + 技能 + 插件命令",
                com.minion.gui.command.CommandDispatcher.helpCatalog().size() + 1 + 1, all.size());
        assertEquals("/help", all.get(0).insertText);
        assertEquals("/demo:deploy", all.get(all.size() - 1).label);

        List<Suggestion> tags = SlashSuggester.skillEntries(Arrays.asList(
                new Skill("p", "项目技能", "正文", "f.md", Skill.SOURCE_PROJECT),
                new Skill("g", "内置技能", "正文", "f.md", Skill.SOURCE_GLOBAL),
                new Skill("x", "插件技能", "正文", "f.md", Skill.SOURCE_PLUGIN)));
        assertEquals("[项目] 项目技能", tags.get(0).desc);
        assertEquals("[内置] 内置技能", tags.get(1).desc);
        assertEquals("以前插件技能被标成内置", "[插件] 插件技能", tags.get(2).desc);
    }
}
