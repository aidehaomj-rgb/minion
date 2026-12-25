package com.minion.core.tools;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.minion.core.agent.AgentDefinitions;
import com.minion.core.config.Config;
import com.minion.core.context.TokenCounter;
import com.minion.core.skills.BuiltinSkills;
import com.minion.core.skills.Skill;
import com.minion.core.tools.browser.BrowserActionTool;
import com.minion.core.tools.browser.BrowserSession;
import com.minion.core.tools.computeruse.ComputerUseConfig;
import com.minion.core.tools.computeruse.DesktopOverlay;
import com.minion.core.tools.computeruse.ScreenTool;
import com.minion.core.tools.computeruse.WindowTool;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import com.minion.core.tools.plugin.BrowserPlugin;
import com.minion.core.tools.plugin.ComputerUsePlugin;
import com.minion.core.tools.plugin.ToolContext;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.*;

/**
 * M1：Schema 瘦身与渐进式文档披露的跨工具守卫。
 * 覆盖 BrowserAction/Window/Screen 描述长度、参数集合与类型不变、详细范式已沉淀到
 * COMPUTER_PROMPT / BuiltinSkills，以及启用浏览器 + ComputerUse 插件后的工具 Schema Token 下降目标。
 */
public class M1SchemaSlimmingTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    /** M1 前（合并提交 50918bfc）启用浏览器 + ComputerUse 插件后 13 个工具 schema 的 TokenCounter 估算总和 */
    static final int BASELINE_PLUGIN_SCHEMA_TOKENS = 12001;
    static final int MIN_TOKEN_DROP_PERCENT = 40;

    private static String findSkill(String name) {
        for (Skill s : BuiltinSkills.all()) if (name.equals(s.name)) return s.instructions;
        fail("缺少内置技能: " + name);
        return null;
    }

    @Test public void descriptionsFitM1LimitsAndKeepSafetyAndDiscoveryHints() {
        String browser = new BrowserActionTool((BrowserSession) null).description();
        String window = new WindowTool().description();
        String screen = new ScreenTool(new ComputerUseConfig()).description();
        assertTrue("BrowserAction 常驻描述 ≤350 字符，实际 " + browser.length(), browser.length() <= 350);
        assertTrue("Window 常驻描述 ≤250 字符，实际 " + window.length(), window.length() <= 250);
        assertTrue("Screen 常驻描述 ≤250 字符，实际 " + screen.length(), screen.length() <= 250);
        assertTrue("Browser 指向技能与 help", browser.contains("browser-automation") && browser.contains("BrowserAction(action=\"help\""));
        assertTrue("Window 保留关键动作和边界", window.contains("action=ui_tree/ui_find") && window.contains("click_control")
                && window.contains("background=true") && window.contains("不抢焦点") && window.contains("[password]")
                && window.contains("不回读") && window.contains("菜单项/布局写/最小化拒绝") && window.contains("关窗需确认"));
        assertTrue("Screen 保留只读与全部核心动作", screen.contains("只读") && screen.contains("action=screenshot")
                && screen.contains("action=windows") && screen.contains("action=ocr") && screen.contains("action=diff")
                && screen.contains("observationId") && screen.contains("activate=true") && screen.contains("非只读"));
    }

    @Test public void detailedParadigmsMovedToComputerPromptAndBuiltinSkills() {
        String prompt = AgentDefinitions.computer().systemPrompt;
        for (String point : new String[]{"ui_set_range", "RangeValuePattern", "ScrollPattern",
                "默认保留完整树（prune=false）", "传 prune=true 可剪掉无名无交互的布局容器（保留编辑框类控件）",
                "diff=true", "+ 新增、~ 变化、- 消失", "切换 prune 不重置 ref，但 diff=true 会回退完整树",
                "前一次为 ui_find 局部查找", "PrintWindow", "regions 1–4", "psm 3–13", "inputTargetId", "UAC"})
            assertTrue("COMPUTER_PROMPT 缺少 " + point, prompt.contains(point));
        String browserSkill = findSkill("browser-automation");
        assertTrue("browser-automation 技能说明渐进披露与 help topic",
                browserSkill.contains("BrowserAction(action=\"help\"") && browserSkill.contains("topic=overview/form/wait/export/site/flow/visual/snapshot/content/policy/login/lock"));
        String desktopSkill = findSkill("computer-use");
        for (String point : new String[]{"ui_tree", "ui_find", "prune=false", "prune=true", "diff=true",
                "background=true", "ui_set_range", "RangeValuePattern", "ScrollPattern", "wait_text", "wait_enabled", "wait_window",
                "[password]", "不抢焦点", "modalDialog", "PrintWindow", "observationId"})
            assertTrue("computer-use 技能缺少 " + point, desktopSkill.contains(point));
    }

    private static Set<String> names(JsonObject schema) {
        return new HashSet<String>(schema.getAsJsonObject("properties").keySet());
    }

    @Test public void parameterNamesTypesAndDefaultsAreUnchangedExceptAddedHelpTopic() {
        JsonObject browser = new BrowserActionTool((BrowserSession) null).schema();
        Set<String> expectedBrowser = new HashSet<String>(Arrays.asList(
                "action", "selector", "within", "ref", "frameSelector", "nextSelector", "rowSelector", "keySelector",
                "keyAttribute", "pageSelector", "expectedVersion", "receiptSelector", "receiptText", "value", "path",
                "outputPath", "targetId", "guid", "resumeToken", "resolution", "receiptFrame", "promptText", "opener",
                "key", "modifiers", "state", "format", "siteId", "flowId", "observationId", "x", "y", "x2", "y2",
                "deltaX", "deltaY", "diff", "mode", "submit", "timeoutMs", "pages", "expectedPages", "expectedRecords",
                "firstPage", "index", "maxResults", "maxChars", "limit", "interactive", "userConfirmed", "switch",
                "follow", "custom", "regex", "gone", "fields", "site", "flow", "inputs", "steps", "topic",
                // 2026-12-25 对标优化（B 组）：代码一直在读、Schema 里没声明的三个闭环参数，和新增的 appendNote / quickNote / precheckAll
                "reobserve", "expectTargetId", "expectedObservationEpoch", "appendNote", "quickNote", "precheckAll"));
        assertEquals(expectedBrowser, names(browser));
        JsonObject bp = browser.getAsJsonObject("properties");
        for (String k : Arrays.asList("timeoutMs", "pages", "expectedPages", "expectedRecords", "firstPage", "index",
                "maxResults", "maxChars", "limit", "x", "y", "x2", "y2", "deltaX", "deltaY", "expectedObservationEpoch"))
            assertEquals(k, "integer", bp.getAsJsonObject(k).get("type").getAsString());
        for (String k : Arrays.asList("interactive", "userConfirmed", "switch", "follow", "custom", "regex", "gone", "diff", "submit",
                "reobserve", "quickNote", "precheckAll"))
            assertEquals(k, "boolean", bp.getAsJsonObject(k).get("type").getAsString());
        for (String k : Arrays.asList("expectTargetId", "appendNote"))
            assertEquals(k, "string", bp.getAsJsonObject(k).get("type").getAsString());
        for (String k : Arrays.asList("fields", "site", "flow", "inputs"))
            assertEquals(k, "object", bp.getAsJsonObject(k).get("type").getAsString());
        assertEquals("array", bp.getAsJsonObject("steps").get("type").getAsString());
        assertTrue(bp.getAsJsonObject("steps").has("items"));
        assertEquals("string", bp.getAsJsonObject("topic").get("type").getAsString());
        assertTrue(bp.getAsJsonObject("action").has("description"));
        assertEquals("action", browser.getAsJsonArray("required").get(0).getAsString());

        JsonObject window = new WindowTool().schema();
        Set<String> expectedWindow = new HashSet<String>(Arrays.asList(
                "action", "title", "hwnd", "x", "y", "w", "h", "on", "ref", "observationId", "value", "query",
                "depth", "maxControls", "prune", "diff", "maxResults", "background", "direction", "amount",
                "withAncestors", "timeoutMs", "pollMs"));
        assertEquals(expectedWindow, names(window));
        JsonObject wp = window.getAsJsonObject("properties");
        for (String k : Arrays.asList("action", "title", "hwnd", "ref", "observationId", "value", "query", "direction"))
            assertEquals(k, "string", wp.getAsJsonObject(k).get("type").getAsString());
        for (String k : Arrays.asList("x", "y", "w", "h", "depth", "maxControls", "maxResults", "amount", "timeoutMs", "pollMs"))
            assertEquals(k, "integer", wp.getAsJsonObject(k).get("type").getAsString());
        for (String k : Arrays.asList("on", "prune", "diff", "background", "withAncestors"))
            assertEquals(k, "boolean", wp.getAsJsonObject(k).get("type").getAsString());
        assertTrue(wp.getAsJsonObject("prune").get("description").getAsString().contains("默认 false"));
        assertTrue(wp.getAsJsonObject("diff").get("description").getAsString().contains("前一次为 ui_find 局部查找"));

        JsonObject screen = new ScreenTool(new ComputerUseConfig()).schema();
        assertEquals(new HashSet<String>(Arrays.asList("action", "x", "y", "w", "h", "psm", "regions", "hwnd", "activate")), names(screen));
        JsonObject sp = screen.getAsJsonObject("properties");
        for (String k : Arrays.asList("x", "y", "w", "h", "psm"))
            assertEquals(k, "integer", sp.getAsJsonObject(k).get("type").getAsString());
        assertEquals("string", sp.getAsJsonObject("regions").get("type").getAsString());
        assertEquals("object", sp.getAsJsonObject("regions").getAsJsonObject("items").get("type").getAsString());
        assertEquals("boolean", sp.getAsJsonObject("activate").get("type").getAsString());
    }

    @Test public void enabledBrowserAndComputerUsePluginSchemasDropAtLeast40PercentTokens() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Path workspace = tmp.newFolder("workspace").toPath();
        Config config = Config.load(jar);
        BrowserConfig browserConfig = new BrowserConfig();
        BrowserManager manager = new BrowserManager(browserConfig);
        BrowserPlugin browserPlugin = new BrowserPlugin(browserConfig, manager, null);
        ComputerUseConfig computerConfig = new ComputerUseConfig();
        computerConfig.enabled = true;
        computerConfig.borderOverlayEnabled = false;
        ComputerUsePlugin computerPlugin = new ComputerUsePlugin(computerConfig, null, new java.util.function.Supplier<DesktopOverlay>() {
            @Override public DesktopOverlay get() { return DesktopOverlay.NOOP; }
        });
        ToolContext ctx = new ToolContext(new Workspace(workspace.toString()), null, null, null, config, "m1-schema");
        List<Tool> tools = new ArrayList<Tool>();
        tools.addAll(browserPlugin.createTools(ctx));
        tools.addAll(computerPlugin.createTools(ctx));
        ToolRegistry registry = new ToolRegistry();
        for (Tool tool : tools) registry.register(tool);
        List<JsonObject> schemas = registry.schemas();
        Set<String> toolNames = new HashSet<String>();
        Gson gson = new Gson();
        int total = 0;
        for (JsonObject schema : schemas) {
            JsonObject function = schema.getAsJsonObject("function");
            toolNames.add(function.get("name").getAsString());
            total += TokenCounter.estimate(gson.toJson(schema));
        }
        System.out.println("M1_PLUGIN_SCHEMA_TOKENS=" + total + " baseline=" + BASELINE_PLUGIN_SCHEMA_TOKENS + " tools=" + schemas.size());
        assertEquals(new HashSet<String>(Arrays.asList("Browser", "BrowserAction", "BrowserScreenshot", "BrowserDebug", "BrowserBatch",
                "Screen", "Mouse", "Keyboard", "Clipboard", "Window", "ComputerControl", "ComputerBatch", "LaunchApp")), toolNames);
        int maxAfter = BASELINE_PLUGIN_SCHEMA_TOKENS * (100 - MIN_TOKEN_DROP_PERCENT) / 100;
        assertTrue("M1 目标：浏览器 + ComputerUse 插件工具 Schema 估算 Token 至少下降 "
                + MIN_TOKEN_DROP_PERCENT + "%（基线 " + BASELINE_PLUGIN_SCHEMA_TOKENS + "，上限 " + maxAfter + "，实际 " + total + "）",
                total <= maxAfter);
        // help 正文只在按需调用时返回，不进入常驻 Schema
        for (JsonObject schema : schemas) {
            String description = schema.getAsJsonObject("function").get("description").getAsString();
            assertFalse("常驻 Schema 不应包含完整帮助正文", description.contains("select_option 选下拉"));
            assertFalse("常驻 Schema 不应包含完整流程正文", description.contains("${site.entryUrl}"));
        }
    }
}
