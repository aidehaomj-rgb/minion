package com.minion.gui.command;

import com.minion.gui.command.PaletteModel.Item;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/** 命令面板（路线图 T10）的模糊检索与排序，纯函数 */
public class PaletteModelTest {
    private static Item item(String group, String label, String hint) {
        return new Item(group, label, hint, () -> { });
    }

    @Test public void anEmptyQueryListsPinnedItemsInAssemblyOrder() {
        List<Item> items = Arrays.asList(item("会话", "周报整理", null), item("命令", "/compact", "立即压缩上下文"),
                new Item("会话", "很早的对话", null, () -> { }, false), item("主题", "明亮浅色", "light"));
        List<Item> found = PaletteModel.search(items, "   ");
        assertEquals(3, found.size());
        assertEquals("周报整理", found.get(0).label);
        assertEquals("/compact", found.get(1).label);
        assertEquals("明亮浅色", found.get(2).label);
    }

    @Test public void searchingAlsoReachesItemsThatAreNotListedByDefault() {
        List<Item> items = Arrays.asList(new Item("会话", "很早的对话", null, () -> { }, false));
        assertEquals(1, PaletteModel.search(items, "早的对").size());
        assertEquals(0, PaletteModel.search(items, "").size());
    }

    @Test public void prefixBeatsContainsBeatsSubsequenceAndHint() {
        List<Item> items = Arrays.asList(item("命令", "/plan", "下一条消息使用只读计划模式"),
                item("会话", "制定计划", null), item("命令", "/compact", "压缩"), item("主题", "极光青", "purple-ish"), item("模型", "purple", null),
                item("模型", "plan 审查", null));
        List<Item> found = PaletteModel.search(items, "pl");
        assertEquals("前缀 > 包含 > 跳字 > 说明命中，不匹配的不出现",
                Arrays.asList("plan 审查", "/plan", "purple", "极光青"), labels(found));
        List<Item> zh = PaletteModel.search(items, "计划");
        assertEquals("包含命中排在说明命中之前", Arrays.asList("制定计划", "/plan"), labels(zh));
    }

    @Test public void typingAGroupNameListsThatGroup() {
        List<Item> items = Arrays.asList(item("会话", "周报整理", null), item("主题", "深夜黑", "obsidian"),
                item("主题", "明亮浅色", "light"), item("命令", "/compact", "立即压缩上下文"));
        assertEquals("输“主题”就把所有主题列出来", Arrays.asList("深夜黑", "明亮浅色"), labels(PaletteModel.search(items, "主题")));
        assertEquals(Arrays.asList("/compact"), labels(PaletteModel.search(items, "命令")));
        assertEquals("主文字命中不牵连其它组", Arrays.asList("周报整理"), labels(PaletteModel.search(items, "整")));
    }

    @Test public void matchingIgnoresCaseAndOuterSpaces() {
        List<Item> items = Arrays.asList(item("主题", "极光青", "Aurora"));
        assertEquals(1, PaletteModel.search(items, "  aurora ").size());
        assertEquals("说明里没有就不命中", 0, PaletteModel.search(items, "mist").size());
    }

    @Test public void equalScoresKeepAssemblyOrder() {
        List<Item> items = new ArrayList<Item>();
        for (int i = 0; i < 20; i++) items.add(item("命令", String.format("/cmd%02d", i), "同一说明"));
        List<Item> found = PaletteModel.search(items, "/cmd");
        assertEquals(20, found.size());
        for (int i = 0; i < 20; i++) assertEquals(String.format("/cmd%02d", i), found.get(i).label);
    }

    @Test public void nothingMatchesGivesAnEmptyListWithoutTouchingTheInput() {
        List<Item> items = new ArrayList<Item>();
        items.add(item("会话", "甲", null));
        assertTrue(PaletteModel.search(items, "zzz").isEmpty());
        assertEquals(1, items.size());
    }

    @Test public void subsequenceSpreadMeasuresHowTightlyTheCharactersSit() {
        assertEquals(0, PaletteModel.subsequence("abc", "abc"));
        assertEquals(2, PaletteModel.subsequence("a-b-c", "abc"));
        assertEquals(-1, PaletteModel.subsequence("cab", "abc"));
        assertEquals(-1, PaletteModel.subsequence("ab", "abc"));
    }

    private static List<String> labels(List<Item> items) {
        List<String> out = new ArrayList<String>();
        for (Item item : items) out.add(item.label);
        return out;
    }
}
