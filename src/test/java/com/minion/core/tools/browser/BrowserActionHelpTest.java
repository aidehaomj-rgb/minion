package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.AutomationGrants;
import com.minion.core.agent.ToolExecutionGuard;
import com.minion.core.config.Config;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.ValidationResult;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/**
 * M1：BrowserAction 说明精简 + action=help 分主题渐进披露。
 * 覆盖长度上限、全部旧帮助常量仍可按 topic 取回、未知/非标量 topic fail-closed、
 * 只读分类与纯静态返回（不建 BrowserSession、不探测 Chrome、不弹确认卡）。
 */
public class BrowserActionHelpTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static JsonObject args(String action, String topic) {
        JsonObject o = new JsonObject();
        o.addProperty("action", action);
        if (topic != null) o.addProperty("topic", topic);
        return o;
    }

    private static JsonObject parseHelp(ToolResult result) {
        assertTrue("help 应返回成功: " + (result == null ? "null" : result.output), result != null && result.ok);
        return JsonParser.parseString(result.output).getAsJsonObject();
    }

    @Test public void descriptionIsSlimAndKeepsSafetyAndDiscoveryHints() {
        BrowserActionTool tool = new BrowserActionTool((BrowserSession) null);
        String description = tool.description();
        assertTrue("BrowserAction 常驻描述 ≤350 字符，实际 " + description.length(), description.length() <= 350);
        for (String point : new String[]{"只读", "extract_content", "read_all", "browser-automation",
                "BrowserAction(action=\"help\"", "form|wait|export|site|flow|visual",
                "userConfirmed=true", "站点清单", "登录/验证码由人处理", "上传/回车按确认规则", "不绕过确认或接管"}) {
            assertTrue("常驻描述缺少 " + point + "：" + description, description.contains(point));
        }
        assertFalse("大段表单说明不再常驻 Schema", description.contains("select_option 选下拉"));
        assertFalse("大段流程说明不再常驻 Schema", description.contains("${site.entryUrl}"));
    }

    @Test public void everyHelpTopicReturnsTheOriginalGuidanceAndTheDirectoryCoversAllTopics() {
        BrowserActionTool tool = new BrowserActionTool((BrowserSession) null);
        JsonObject defaultHelp = parseHelp(tool.execute(args("help", null)));
        assertEquals("all", defaultHelp.get("topic").getAsString());
        String all = defaultHelp.get("help").getAsString();
        // 2026-12-25 对标优化（B 组）：新增的 discipline 主题也在 all 里
        for (String block : new String[]{BrowserActionTool.HELP_OVERVIEW, BrowserActionTool.DISCIPLINE_HELP, BrowserActionTool.FORM_HELP,
                BrowserActionTool.WAIT_HELP, BrowserActionTool.EXPORT_HELP, BrowserActionTool.SITE_HELP,
                BrowserActionTool.FLOW_HELP, BrowserActionTool.VISUAL_HELP, BrowserActionTool.SNAPSHOT_HELP,
                BrowserActionTool.CONTENT_HELP, BrowserActionTool.POLICY_HELP, BrowserActionTool.LOGIN_HELP,
                BrowserActionTool.LOCK_HELP}) {
            assertTrue("默认 help 应返回完整分主题说明", all.contains(block));
        }
        assertEquals(BrowserActionTool.helpText("all"), all);

        Map<String, String[]> expected = new LinkedHashMap<String, String[]>();
        expected.put("overview", new String[]{"BrowserAction 帮助主题", "overview", "form", "wait", "export", "site", "flow", "visual", "snapshot", "content", "policy", "login", "lock", "userConfirmed=true"});
        expected.put("form", new String[]{"select_option", "check / uncheck", "clear", "press_key", "yyyy-mm-dd", "custom=true", "submit=true", "回车"});
        expected.put("wait", new String[]{"wait_text", "wait_url", "wait_gone", "state=visible|enabled|gone", "regex=true", "gone=true", "elapsedMs"});
        expected.put("export", new String[]{"download_wait", "browser-downloads", "browser.downloadDir", "format=csv", "按主键去重"});
        expected.put("site", new String[]{"站点档案", "site_list", "site_get", "site_save", "denyClickText", "userConfirmed", ".minion/browser/sites"});
        expected.put("flow", new String[]{"flow_list", "flow_get", "flow_save", "flow_run", "${site.entryUrl}", "${snap.ref.button.查询}", "${out}", "不重试", "userConfirmed=true"});
        expected.put("visual", new String[]{"BrowserScreenshot", "xy_click", "xy_doubleclick", "xy_rightclick", "xy_drag", "xy_scroll", "observationId", "expectedVersion", "receiptSelector"});
        expected.put("snapshot", new String[]{"ax_snapshot", "focused", "in-viewport", "scrollable", "diff=true", "@no_change", "diffUnavailable", "ax_find"});
        expected.put("content", new String[]{"extract_content", "read_all", "within", "maxChars", "fields", "attr", "text", "href", "value", "limit", "200", "50", "Shadow DOM", "只读"});
        expected.put("policy", new String[]{"allowedOrigins", "deniedOrigins", "dangerousPatterns", "userConfirmed=true", "确认卡", "审计"});
        expected.put("login", new String[]{"ensure_login", "selector=登录成功后才有的唯一可见元素", "resumeToken", "不要替用户填账号密码", "不要处理验证码"});
        expected.put("lock", new String[]{"siteLockTimeoutMs", "写动作", "排队", "没有执行", "不要换别的办法绕", "读动作"});
        for (Map.Entry<String, String[]> e : expected.entrySet()) {
            JsonObject out = parseHelp(tool.execute(args("help", e.getKey())));
            assertEquals(e.getKey(), out.get("topic").getAsString());
            JsonArray topics = out.getAsJsonArray("topics");
            assertEquals(BrowserActionTool.HELP_TOPICS.size(), topics.size());
            String help = out.get("help").getAsString();
            assertFalse("topic=" + e.getKey() + " 说明不能为空", help.trim().isEmpty());
            for (String word : e.getValue())
                assertTrue("topic=" + e.getKey() + " 缺少 " + word + "：" + help, help.contains(word));
        }
        // 无论 topic 大小写/带空白都能识别
        JsonObject upper = parseHelp(tool.execute(args("help", "  FORM  ")));
        assertEquals("form", upper.get("topic").getAsString());
    }

    @Test public void unknownOrNonScalarTopicFailsClosedAndListsAllowedTopics() {
        BrowserActionTool tool = new BrowserActionTool((BrowserSession) null);
        ValidationResult unknown = tool.validateInput(args("help", "nope"));
        assertFalse("未知 topic 在输入校验阶段就拒绝", unknown.ok);
        assertTrue(unknown.message, unknown.message.contains("未知 help topic「nope」"));
        for (String topic : BrowserActionTool.HELP_TOPICS)
            assertTrue("错误文案要列出可选值 " + topic, unknown.message.contains(topic));
        ToolResult out = tool.execute(args("help", "nope"));
        assertFalse(out.ok);
        assertTrue("未知 topic 明确无副作用拒绝", out.noSideEffect);
        assertTrue(out.output, out.output.contains("未知 help topic「nope」") && out.output.contains("可选值"));

        JsonObject array = new JsonObject();
        array.addProperty("action", "help");
        JsonArray bad = new JsonArray(); bad.add("form"); array.add("topic", bad);
        ValidationResult invalid = tool.validateInput(array);
        assertFalse("topic 是非标量（单元素数组）时必须拒绝", invalid.ok);
        assertTrue(invalid.message, invalid.message.contains("topic") && invalid.message.contains("标量"));
        ToolResult result = tool.execute(array);
        assertFalse(result.ok);
        assertTrue(result.noSideEffect);
        assertTrue(result.output, result.output.contains("标量"));

        JsonObject objectTopic = new JsonObject();
        objectTopic.addProperty("action", "help");
        JsonObject topicObj = new JsonObject(); topicObj.addProperty("topic", "form"); objectTopic.add("topic", topicObj);
        assertFalse(tool.validateInput(objectTopic).ok);
        assertFalse(tool.execute(objectTopic).ok);
    }

    private static final class CountingManager extends BrowserManager {
        int detects, launchers;
        CountingManager() { super(new BrowserConfig()); }
        @Override protected ChromeLauncher.Detection detectBrowser() {
            detects++;
            return ChromeLauncher.Detection.NONE;
        }
        @Override protected ChromeLauncher newLauncher(String path) {
            launchers++;
            throw new AssertionError("help 不应创建 ChromeLauncher");
        }
    }

    @Test public void helpIsReadOnlyPureStaticAndNeverTouchesBrowserOrConfirm() throws Exception {
        CountingManager manager = new CountingManager();
        final int[] asks = {0};
        ConfirmGate gate = new ConfirmGate(Config.load(tmp.newFolder("cfg").toPath()), new ConfirmUi() {
            @Override public Decision ask(String message) { asks[0]++; return Decision.APPROVE; }
        }).forSession("m1-help");
        BrowserActionTool tool = new BrowserActionTool(manager, null, null, gate);
        JsonObject help = args("help", "overview");

        assertTrue("help 是只读动作", tool.isReadOnly(help));
        assertTrue("执行守卫只读分类放行 help", ToolExecutionGuard.readOnly("BrowserAction", help));
        assertTrue("计划任务只读授权覆盖 help",
                AutomationGrants.covers(Collections.singletonList(AutomationGrants.BROWSER_READ), null, null, "BrowserAction", help));
        assertFalse("help 不是高危", tool.isHighRisk(help));
        assertNull(tool.riskDetail(help));
        assertFalse("help 不拿站点写锁", SiteLockManager.isWrite("help"));
        assertTrue("纯只读清单包含 help", BrowserActionTool.readOnlyAction("help"));
        assertTrue(tool.isReadOnly(args("status", null)));
        assertFalse(tool.isReadOnly(args("click", null)));

        ToolResult result = tool.execute(help);
        assertTrue(result.ok);
        assertEquals("help 不应触发 ChromeLauncher.detect", 0, manager.detects);
        assertEquals("help 不应创建 ChromeLauncher", 0, manager.launchers);
        assertNull("help 不应创建 BrowserSession", manager.existingSession());
        assertEquals("help 不应弹确认卡", 0, asks[0]);

        // 固定会话为 null（没配置浏览器 / 没连页面）也必须能返回纯静态帮助
        ToolResult noSession = new BrowserActionTool((BrowserSession) null).execute(args("help", "form"));
        assertTrue(noSession.ok);
        assertTrue(noSession.output.contains("select_option"));
    }

    @Test public void helpSchemaAndTopicEnumStayInSync() {
        JsonObject schema = new BrowserActionTool((BrowserSession) null).schema();
        JsonObject props = schema.getAsJsonObject("properties");
        assertTrue(props.has("topic"));
        JsonObject topic = props.getAsJsonObject("topic");
        assertEquals("string", topic.get("type").getAsString());
        assertTrue(topic.has("description"));
        JsonArray values = topic.getAsJsonArray("enum");
        assertEquals(BrowserActionTool.HELP_TOPICS.size(), values.size());
        for (int i = 0; i < BrowserActionTool.HELP_TOPICS.size(); i++)
            assertEquals(BrowserActionTool.HELP_TOPICS.get(i), values.get(i).getAsString());
        for (String key : new String[]{"action", "selector", "within", "ref", "frameSelector", "expectedVersion",
                "receiptSelector", "value", "path", "outputPath", "targetId", "resumeToken", "key", "modifiers",
                "state", "format", "siteId", "flowId", "observationId", "x", "y", "x2", "y2", "deltaX", "deltaY",
                "diff", "mode", "submit", "fields", "site", "flow", "inputs", "steps"})
            assertTrue("原有参数不能丢：" + key, props.has(key));
        assertEquals("action", schema.getAsJsonArray("required").get(0).getAsString());
    }
}
