package com.minion.core.tools.plugin;

import com.minion.core.agent.AgentDefinitions;
import com.minion.core.skills.BuiltinSkills;
import com.minion.core.tools.browser.BrowserActionTool;
import com.minion.core.tools.skills.SkillAdminTool;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

/**
 * 2026-12-25 对标优化 B 组的 11 个开关（tools.json 的 browser 段，{@link BrowserConfig} 的 public 字段）：出厂值、复制 / 合并带着走、
 * 存盘往返、旧文件缺键按出厂值；其中三个没有配置实例可拿的（内置技能、browser 子 Agent 提示词、SkillAdmin）靠 BrowserConfig 同步静态副本。
 * 浏览器插件的配置不经过 Config / FeatureFlags，没有配置事实表替它守着，所以在这里钉。
 */
public class BrowserGroupBConfigSwitchesTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    /** 名字 → 出厂值 */
    private static final String[][] SWITCHES = {
            {"newTabSwitchDefault", "true"}, {"tabMonitorNarrowing", "true"}, {"actionAuditActualTargetUrl", "true"},
            {"disciplinePromptV2", "true"}, {"fastLocatorTimeout", "true"}, {"siteQuickNoteEnabled", "true"}, {"siteMergeByDefault", "true"},
            {"screenshotJpegDefault", "false"}, {"macroPrecheckV2", "true"}, {"skillAdminAppendEnabled", "true"}, {"siteTimeoutsEnabled", "true"}};

    private static BrowserConfig of() {
        BrowserConfig c = new BrowserConfig();
        c.newTabSwitchDefault = !c.newTabSwitchDefault;
        c.tabMonitorNarrowing = !c.tabMonitorNarrowing;
        c.actionAuditActualTargetUrl = !c.actionAuditActualTargetUrl;
        c.disciplinePromptV2 = !c.disciplinePromptV2;
        c.fastLocatorTimeout = !c.fastLocatorTimeout;
        c.siteQuickNoteEnabled = !c.siteQuickNoteEnabled;
        c.siteMergeByDefault = !c.siteMergeByDefault;
        c.screenshotJpegDefault = !c.screenshotJpegDefault;
        c.macroPrecheckV2 = !c.macroPrecheckV2;
        c.skillAdminAppendEnabled = !c.skillAdminAppendEnabled;
        c.siteTimeoutsEnabled = !c.siteTimeoutsEnabled;
        return c;
    }

    private static boolean value(BrowserConfig config, String name) throws Exception {
        Field field = BrowserConfig.class.getField(name);
        assertEquals(name, boolean.class, field.getType());
        return field.getBoolean(config);
    }

    @Test public void theElevenSwitchesHaveTheFactoryDefaults() throws Exception {
        BrowserConfig defaults = new BrowserConfig();
        for (String[] one : SWITCHES) assertEquals(one[0], Boolean.parseBoolean(one[1]), value(defaults, one[0]));
        assertEquals("就是这 11 个（再加别的要同步改这张表）", 11, SWITCHES.length);
    }

    @Test public void copyAndCopyFromCarryEverySwitch() throws Exception {
        // copyFrom 会把三个开关同步给静态副本（内置技能 / 子 Agent 提示词 / SkillAdmin）：用完改回去，别留给后面的用例
        boolean prompt = BuiltinSkills.disciplinePromptV2, fast = BuiltinSkills.fastLocatorTimeout, append = SkillAdminTool.appendEnabled;
        try {
        BrowserConfig flipped = of();
        BrowserConfig copy = flipped.copy();
        BrowserConfig merged = new BrowserConfig();
        merged.copyFrom(flipped);
        for (String[] one : SWITCHES) {
            boolean expected = !Boolean.parseBoolean(one[1]);
            assertEquals(one[0], expected, value(flipped, one[0]));
            assertEquals("copy 带着走：" + one[0], expected, value(copy, one[0]));
            assertEquals("copyFrom 带着走：" + one[0], expected, value(merged, one[0]));
        }
        } finally {
            BuiltinSkills.disciplinePromptV2 = prompt;
            BuiltinSkills.fastLocatorTimeout = fast;
            SkillAdminTool.appendEnabled = append;
        }
    }

    @Test public void theSwitchesRoundTripThroughToolsJsonAndOldFilesKeepTheDefaults() throws Exception {
        Path dir = tmp.newFolder("tools").toPath();
        ToolStore store = ToolStore.load(dir);
        for (String[] one : SWITCHES) assertEquals(one[0], Boolean.parseBoolean(one[1]), value(store.browserConfig(), one[0]));
        String json = new String(Files.readAllBytes(dir.resolve("tools.json")), StandardCharsets.UTF_8);
        for (String[] one : SWITCHES)
            assertTrue("首次生成的文件里写着出厂值：" + one[0], json.contains("\"" + one[0] + "\": " + one[1]));
        BrowserConfig edited = store.browserConfig();
        for (String[] one : SWITCHES) BrowserConfig.class.getField(one[0]).setBoolean(edited, !Boolean.parseBoolean(one[1]));
        store.save();
        BrowserConfig reloaded = ToolStore.load(dir).browserConfig();
        for (String[] one : SWITCHES) assertEquals("存盘再读回来：" + one[0], !Boolean.parseBoolean(one[1]), value(reloaded, one[0]));
        // 旧版本的 tools.json 里没有这些键：读进来按出厂值
        StringBuilder pattern = new StringBuilder(",?\\s*\"(");
        for (int i = 0; i < SWITCHES.length; i++) pattern.append(i == 0 ? "" : "|").append(SWITCHES[i][0]);
        String old = json.replaceAll(pattern.append(")\"\\s*:\\s*(true|false)").toString(), "");
        for (String[] one : SWITCHES) assertFalse(old, old.contains("\"" + one[0] + "\""));
        Files.write(dir.resolve("tools.json"), old.getBytes(StandardCharsets.UTF_8));
        BrowserConfig fromOld = ToolStore.load(dir).browserConfig();
        for (String[] one : SWITCHES) assertEquals("旧文件缺键按出厂值：" + one[0], Boolean.parseBoolean(one[1]), value(fromOld, one[0]));
    }

    /** 内置技能、browser 子 Agent 的提示词、SkillAdmin 拿不到配置实例：BrowserConfig 把开关同步给它们的静态副本 */
    @Test public void theSwitchesWithoutAConfigInstanceArePublishedFromBrowserConfig() {
        boolean prompt = BuiltinSkills.disciplinePromptV2, fast = BuiltinSkills.fastLocatorTimeout, append = SkillAdminTool.appendEnabled;
        try {
            BrowserConfig live = new BrowserConfig();
            live.copyFrom(of());
            assertFalse(BuiltinSkills.disciplinePromptV2);
            assertFalse(BuiltinSkills.fastLocatorTimeout);
            assertFalse(SkillAdminTool.appendEnabled);
            assertFalse("browser 子 Agent 的提示词跟着开关回到 2.4.40 的原文", AgentDefinitions.browser().systemPrompt.contains("浏览器操作纪律"));
            new BrowserConfig().publishGlobals();
            assertTrue("出厂值同步回去：三个都开着", BuiltinSkills.disciplinePromptV2 && BuiltinSkills.fastLocatorTimeout && SkillAdminTool.appendEnabled);
            assertTrue("出厂值：提示词带操作纪律", AgentDefinitions.browser().systemPrompt.contains("浏览器操作纪律"));
        } finally {
            BuiltinSkills.disciplinePromptV2 = prompt;
            BuiltinSkills.fastLocatorTimeout = fast;
            SkillAdminTool.appendEnabled = append;
        }
    }

    /** 装配工具的时候（带管理器的 BrowserActionTool 建出来）也同步一次：启动时读进来的 tools.json 不用等设置页保存就生效 */
    @Test public void buildingTheBrowserToolsWithAManagerPublishesTheSwitches() {
        boolean prompt = BuiltinSkills.disciplinePromptV2, fast = BuiltinSkills.fastLocatorTimeout, append = SkillAdminTool.appendEnabled;
        try {
            new BrowserActionTool(new BrowserManager(of()), null, null, null);
            assertFalse(BuiltinSkills.disciplinePromptV2);
            assertFalse(BuiltinSkills.fastLocatorTimeout);
            assertFalse(SkillAdminTool.appendEnabled);
            new BrowserActionTool(new BrowserManager(new BrowserConfig()), null, null, null);
            assertTrue(BuiltinSkills.disciplinePromptV2 && BuiltinSkills.fastLocatorTimeout && SkillAdminTool.appendEnabled);
        } finally {
            BuiltinSkills.disciplinePromptV2 = prompt;
            BuiltinSkills.fastLocatorTimeout = fast;
            SkillAdminTool.appendEnabled = append;
        }
    }
}
