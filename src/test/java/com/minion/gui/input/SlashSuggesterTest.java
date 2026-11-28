package com.minion.gui.input;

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
}
