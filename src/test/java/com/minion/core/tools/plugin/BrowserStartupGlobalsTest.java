package com.minion.core.tools.plugin;

import com.minion.core.skills.BuiltinSkills;
import com.minion.core.tools.skills.SkillAdminTool;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

/** 审查 P1-6：桌面启动扫描内置技能前从 tools.json 只读同步 browser 静态开关（即使浏览器插件没启用）；附带核对 copy/copyFrom 字段完整。 */
public class BrowserStartupGlobalsTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private boolean promptBefore, fastBefore, appendBefore;
    private boolean captured;

    @After public void restore() {
        if (captured) {
            BuiltinSkills.disciplinePrompt = promptBefore;
            BuiltinSkills.fastLocatorTimeout = fastBefore;
            SkillAdminTool.appendEnabled = appendBefore;
        }
    }

    private void capture() {
        promptBefore = BuiltinSkills.disciplinePrompt;
        fastBefore = BuiltinSkills.fastLocatorTimeout;
        appendBefore = SkillAdminTool.appendEnabled;
        captured = true;
    }

    @Test public void toolsJsonBrowserSwitchesSyncBeforeBuiltinSkillScanWithoutCreatingOrTouchingFile() throws Exception {
        capture();
        Path dir = tmp.getRoot().toPath();
        String json = "{\"browser\":{\"enabled\":false,\"disciplinePrompt\":false,\"fastLocatorTimeout\":false,\"reliabilityFastTimeout\":true,\"skillAdminAppendEnabled\":false}}";
        Path file = dir.resolve(ToolStore.FILE_NAME);
        Files.write(file, json.getBytes(StandardCharsets.UTF_8));
        byte[] before = Files.readAllBytes(file);

        BrowserConfig cfg = ToolStore.loadBrowserConfigQuietly(dir);
        cfg.publishGlobals();
        assertFalse("disciplinePrompt=false 在启动即同步到 BuiltinSkills（即使 browser.enabled=false）", BuiltinSkills.disciplinePrompt);
        assertFalse("fastLocatorTimeout=false 同步到 BuiltinSkills.fastLocatorTimeout", BuiltinSkills.fastLocatorTimeout);
        assertFalse("浏览器插件禁用时 skillAdminAppendEnabled=false 也同步给 SkillAdminTool", SkillAdminTool.appendEnabled);

        SkillManagerProbe probe = new SkillManagerProbe();
        assertFalse("内置 browser-automation 技能正文按关闭后的纪律生成", probe.browserAutomationSkill().contains("【浏览器操作纪律"));
        assertArrayEquals("只读加载不改写 tools.json", before, Files.readAllBytes(file));

        // 只关 reliabilityFastTimeout 时 fastLocatorTimeout 全局静态副本同样为 false（AND 配套）
        Files.write(file, "{\"browser\":{\"reliabilityFastTimeout\":false}}".getBytes(StandardCharsets.UTF_8));
        ToolStore.loadBrowserConfigQuietly(dir).publishGlobals();
        assertFalse(BuiltinSkills.fastLocatorTimeout);
        assertTrue(BuiltinSkills.disciplinePrompt);   // 未写字段保持出厂 true
    }

    @Test public void missingToolsJsonYieldsFactoryDefaultsAndDoesNotCreateFile() {
        capture();
        Path dir = tmp.getRoot().toPath();
        BrowserConfig cfg = ToolStore.loadBrowserConfigQuietly(dir);
        assertTrue(cfg.disciplinePrompt && cfg.fastLocatorTimeout && cfg.reliabilityFastTimeout && cfg.skillAdminAppendEnabled);
        assertFalse(Files.exists(dir.resolve(ToolStore.FILE_NAME)));
        cfg.publishGlobals();
        assertTrue(BuiltinSkills.disciplinePrompt && BuiltinSkills.fastLocatorTimeout && SkillAdminTool.appendEnabled);
    }

    @Test public void copyAndCopyFromCoverEveryPublicField() throws Exception {
        verifyCopyFieldsWithBooleanValue(true);
        verifyCopyFieldsWithBooleanValue(false);
    }

    private static void verifyCopyFieldsWithBooleanValue(boolean flagValue) throws Exception {
        BrowserConfig src = new BrowserConfig();
        int i = 1;
        for (Field f : BrowserConfig.class.getFields()) {
            if (f.getType() == boolean.class) f.setBoolean(src, flagValue);
            else if (f.getType() == int.class) f.setInt(src, 100 + i);
            else if (f.getType() == String.class) f.set(src, "v" + i);
            i++;
        }
        BrowserConfig copied = src.copy();
        BrowserConfig from = new BrowserConfig();
        from.copyFrom(src);
        for (Field f : BrowserConfig.class.getFields()) {
            Object expected = f.get(src);
            assertEquals("copy 覆盖字段 " + f.getName() + " (boolean=" + flagValue + ")", expected, f.get(copied));
            assertEquals("copyFrom 覆盖字段 " + f.getName() + " (boolean=" + flagValue + ")", expected, f.get(from));
        }
    }

    private static final class SkillManagerProbe {
        String browserAutomationSkill() {
            for (com.minion.core.skills.Skill s : BuiltinSkills.all()) if ("browser-automation".equals(s.name)) return s.instructions;
            return "";
        }
    }
}
