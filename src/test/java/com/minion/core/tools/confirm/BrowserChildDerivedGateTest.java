package com.minion.core.tools.confirm;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.security.permission.PermissionContext;
import com.minion.core.security.permission.PermissionRule;
import com.minion.core.security.permission.RuleStore;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 2.4.46 委托批：内置 browser 子 Agent 的浏览器工具用的派生确认门（{@link ConfirmGate#forBrowserChild}）。
 * 子共享父门的项目规则库和确认界面，只带回父会话的 ALLOW 与 DENY；父会话自己的放行态（BYPASS、自动审批、计划任务授权、
 * 审批窗口、无人值守标记）一概不带给子；子自己的规则不反向写父。纯内存，不弹真窗口。
 */
public class BrowserChildDerivedGateTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private Config config;
    private Path root;

    @Before public void setup() throws Exception {
        root = tmp.getRoot().toPath();
        config = Config.load(root);
    }

    /** 高危的假浏览器工具：isHighRisk 恒为 true，走完整管线 */
    private static Tool tool(final String name) {
        return new Tool() {
            @Override public String name() { return name; }
            @Override public String description() { return "浏览器工具（测试用）"; }
            @Override public JsonObject schema() { return new JsonObject(); }
            @Override public boolean isHighRisk(JsonObject args) { return true; }
            @Override public ToolResult execute(JsonObject args) { return ToolResult.success("ok"); }
        };
    }

    private static JsonObject args(String json) { return JsonParser.parseString(json).getAsJsonObject(); }

    private static JsonObject rule(String behavior, String toolName, String pattern) {
        JsonObject r = new JsonObject();
        r.addProperty("behavior", behavior);
        r.addProperty("tool", toolName);
        if (pattern != null) r.addProperty("pattern", pattern);
        return r;
    }

    private static JsonArray rules(JsonObject... items) {
        JsonArray all = new JsonArray();
        for (JsonObject item : items) all.add(item);
        return all;
    }

    private ConfirmGate projectGate(ConfirmUi ui) {
        ConfirmGate g = new ConfirmGate(config, ui);
        g.setWorkspaceRoot(root);
        return g;
    }

    private ConfirmGate parent(ConfirmUi ui) { return projectGate(ui).forSession("sP"); }

    /** 这扇门自己那张会话规则表里的规则（不含沿规则链看到的上级规则） */
    private static List<PermissionRule> ownRules(ConfirmGate g) throws Exception {
        Method sessionRules = ConfirmGate.class.getDeclaredMethod("sessionRules");
        sessionRules.setAccessible(true);
        RuleStore store = (RuleStore) sessionRules.invoke(g);
        Field own = RuleStore.class.getDeclaredField("rules");
        own.setAccessible(true);
        @SuppressWarnings("unchecked") List<PermissionRule> out = (List<PermissionRule>) own.get(store);
        return new ArrayList<PermissionRule>(out);
    }

    private static boolean hasRule(List<PermissionRule> rules, PermissionRule.Behavior behavior, String tool, String content) {
        for (PermissionRule r : rules)
            if (r.behavior == behavior && tool.equalsIgnoreCase(r.toolName) && java.util.Objects.equals(content, r.content)) return true;
        return false;
    }

    /** 记录每一次询问的界面；回答由测试给 */
    private static final class RecordingUi implements ConfirmUi {
        final List<String> asked = new ArrayList<String>();
        volatile Decision answer = ConfirmUi.Decision.REJECT;
        @Override public Decision ask(String message) { asked.add(message); return answer; }
    }

    /** 支持冒泡的界面 */
    private static final class BubbleUi implements ConfirmUi {
        final List<String> bubbles = new ArrayList<String>();
        volatile Decision answer = ConfirmUi.Decision.REJECT;
        @Override public Decision ask(String message) { throw new AssertionError("后台调用不该走前台询问通道"); }
        @Override public Decision askBubbled(String source, PermissionExplainer.Explanation explanation, String message) {
            bubbles.add(source);
            return answer;
        }
        @Override public boolean supportsBubble() { return true; }
    }

    // ==================== 带回什么 ====================

    @Test public void sessionAllowRulesOfTheParentLetTheChildThroughWithoutAsking() throws Exception {
        RecordingUi ui = new RecordingUi();
        ConfirmGate parent = parent(ui);
        parent.applySessionPermissionUpdates(rules(
                rule("allow", "BrowserAction", null),      // 整条工具
                rule("allow", "BrowserSave", "src/*")));    // 带 pattern
        ConfirmGate child = ConfirmGate.forBrowserChild(parent, "sP-agent-c1");

        assertTrue("父会话允许过的工具：子不重复问", child.check(tool("BrowserAction"), args("{\"action\":\"click\"}")));
        assertEquals(0, ui.asked.size());
        assertFalse("没被允许过的高危工具：子照样问用户（这里拒绝）", child.check(tool("BrowserEval"), args("{\"code\":\"1\"}")));
        assertEquals(1, ui.asked.size());

        List<PermissionRule> copied = ownRules(child);
        assertTrue("整条工具的 ALLOW 抄过来了", hasRule(copied, PermissionRule.Behavior.ALLOW, "BrowserAction", null));
        assertTrue("带 pattern 的 ALLOW 抄过来了", hasRule(copied, PermissionRule.Behavior.ALLOW, "BrowserSave", "src/*"));
        assertEquals("只抄这两条", 2, copied.size());
        for (PermissionRule r : copied) assertEquals("抄进来的是会话层规则", PermissionRule.Source.SESSION, r.source);
    }

    @Test public void sessionDenyRulesOfTheParentStillBindTheChild() throws Exception {
        RecordingUi ui = new RecordingUi();
        ui.answer = ConfirmUi.Decision.APPROVE;
        ConfirmGate parent = parent(ui);
        parent.applySessionPermissionUpdates(rules(rule("deny", "BrowserAction", null), rule("deny", "BrowserSave", "secret/*")));
        ConfirmGate child = ConfirmGate.forBrowserChild(parent, "sP-agent-c1");

        assertFalse("父会话收回过的工具：子也绕不过", child.check(tool("BrowserAction"), args("{\"action\":\"click\"}")));
        assertFalse("带 pattern 的 DENY 同样有效", child.check(tool("BrowserSave"), args("{\"path\":\"secret/k.txt\"}")));
        assertTrue("被拒绝的调用不问", ui.asked.isEmpty());
        assertFalse(parent.check(tool("BrowserAction"), args("{\"action\":\"click\"}")));
        assertTrue(hasRule(ownRules(child), PermissionRule.Behavior.DENY, "BrowserAction", null));
        assertTrue(hasRule(ownRules(child), PermissionRule.Behavior.DENY, "BrowserSave", "secret/*"));
    }

    @Test public void askRulesAndOtherSourcesAreNotCopiedIntoTheChildsOwnTable() throws Exception {
        RecordingUi ui = new RecordingUi();
        Path project = tmp.getRoot().toPath().resolve("project.json");
        Files.write(project, "{\"permissions\":{\"allow\":[\"BrowserDebug\"]}}".getBytes(StandardCharsets.UTF_8));
        ConfirmGate projectGate = projectGate(ui);
        projectGate.setProjectSettings(project, null);
        ConfirmGate parent = projectGate.forSession("sP");
        parent.applySessionPermissionUpdates(rules(rule("ask", "BrowserScreenshot", null), rule("allow", "BrowserAction", null)));

        ConfirmGate child = ConfirmGate.forBrowserChild(parent, "sP-agent-c1");
        List<PermissionRule> copied = ownRules(child);
        assertEquals("ASK 不抄（更不会抄成 allow）；项目层的规则本来就在共享的规则链上，不抄", 1, copied.size());
        assertTrue(hasRule(copied, PermissionRule.Behavior.ALLOW, "BrowserAction", null));
        // 项目层的允许照常对子生效（规则链共享）
        assertTrue("项目规则放行的工具：子直接过", child.check(tool("BrowserDebug"), args("{\"cmd\":\"x\"}")));
        assertTrue(ui.asked.isEmpty());
    }

    // ==================== 不带什么 ====================

    @Test public void theChildDoesNotInheritAutoApprove() {
        RecordingUi ui = new RecordingUi();
        ConfirmGate parent = parent(ui);
        parent.setSessionAutoApprove(true);
        assertTrue("父：对话级自动审批开着，不问就放行", parent.check(tool("BrowserAction"), args("{\"action\":\"click\"}")));
        assertTrue(ui.asked.isEmpty());

        ConfirmGate child = ConfirmGate.forBrowserChild(parent, "sP-agent-c1");
        assertFalse("子不带自动审批", child.sessionAutoApprove());
        assertFalse("没被允许过的高危动作问到用户，用户拒绝", child.check(tool("BrowserAction"), args("{\"action\":\"click\"}")));
        assertEquals(1, ui.asked.size());
        assertTrue("父自己的照旧", parent.check(tool("BrowserEval"), args("{\"code\":\"1\"}")));
        assertEquals("父仍然不问", 1, ui.asked.size());
    }

    @Test public void theChildDoesNotInheritTheSessionBypassMode() {
        RecordingUi ui = new RecordingUi();
        ConfirmGate parent = parent(ui);
        assertTrue(parent.setSessionPermissionMode("bypassPermissions"));
        assertEquals(PermissionContext.Mode.BYPASS, parent.effectiveMode());
        assertTrue("父：会话级 bypass，不问就放行", parent.check(tool("BrowserAction"), args("{\"action\":\"click\"}")));
        assertTrue(ui.asked.isEmpty());

        ConfirmGate child = ConfirmGate.forBrowserChild(parent, "sP-agent-c1");
        assertNotEquals("子不从父会话继承会话模式覆盖", PermissionContext.Mode.BYPASS, child.effectiveMode());
        assertFalse(child.check(tool("BrowserAction"), args("{\"action\":\"click\"}")));
        assertEquals("子：问到用户，用户拒绝", 1, ui.asked.size());

        // 父会话之后才切到 bypass：也不影响已经派生出来的子
        RecordingUi other = new RecordingUi();
        ConfirmGate lateParent = parent(other);
        ConfirmGate earlier = ConfirmGate.forBrowserChild(lateParent, "sP-agent-c2");
        assertTrue(lateParent.setSessionPermissionMode("full"));
        assertEquals(PermissionContext.Mode.BYPASS, lateParent.effectiveMode());
        assertNotEquals(PermissionContext.Mode.BYPASS, earlier.effectiveMode());
        assertFalse(earlier.check(tool("BrowserAction"), args("{\"action\":\"click\"}")));
        assertEquals(1, other.asked.size());
    }

    @Test public void theChildDoesNotInheritTheScheduledGrant() {
        RecordingUi ui = new RecordingUi();
        ConfirmGate parent = parent(ui);
        ConfirmGate child = ConfirmGate.forBrowserChild(parent, "sP-agent-c1");
        parent.setScheduledGrant((toolName, args) -> true);
        assertTrue("父：计划任务的扩展授权放行", parent.check(tool("BrowserAction"), args("{\"action\":\"click\"}")));
        assertTrue(ui.asked.isEmpty());
        assertFalse("子不带这份授权", child.check(tool("BrowserAction"), args("{\"action\":\"click\"}")));
        assertEquals(1, ui.asked.size());
    }

    @Test public void approvalWindowsAreNotShared() {
        config.setTransient("permission.window.enabled", "true");
        config.setTransient("permission.window.tools", "BrowserAction");
        RecordingUi ui = new RecordingUi();
        ui.answer = ConfirmUi.Decision.APPROVE;
        ConfirmGate parent = parent(ui);
        JsonObject call = args("{\"action\":\"click\",\"selector\":\"#ok\"}");
        assertTrue(parent.check(tool("BrowserAction"), call));
        assertEquals(1, ui.asked.size());
        assertTrue("父：用户批准后开了审批窗口，同样的调用不再问", parent.check(tool("BrowserAction"), call));
        assertEquals(1, ui.asked.size());

        ConfirmGate child = ConfirmGate.forBrowserChild(parent, "sP-agent-c1");
        assertTrue(child.check(tool("BrowserAction"), call));
        assertEquals("子：父的审批窗口不带给它，照样问", 2, ui.asked.size());
        assertTrue(child.check(tool("BrowserAction"), call));
        assertEquals("子自己批准后开的是它自己的窗口", 2, ui.asked.size());
        assertTrue(parent.check(tool("BrowserAction"), call));
        assertEquals("父的窗口没被消耗，也还是不问", 2, ui.asked.size());
    }

    @Test public void theUnattendedMarkIsNotInherited() {
        RecordingUi ui = new RecordingUi();
        ConfirmGate parent = parent(ui);
        parent.setUnattended("", null);
        assertFalse("父：无人值守、问即拒", parent.check(tool("BrowserAction"), args("{\"action\":\"click\"}")));
        assertTrue("没有弹卡", ui.asked.isEmpty());

        ConfirmGate child = ConfirmGate.forBrowserChild(parent, "sP-agent-c1");
        assertFalse(child.check(tool("BrowserAction"), args("{\"action\":\"click\"}")));
        assertEquals("子不带这个标记：问到界面", 1, ui.asked.size());
    }

    @Test public void insideABubbleScopeTheChildsAskStillReachesTheUser() {
        BubbleUi ui = new BubbleUi();
        ConfirmGate parent = parent(ui);
        parent.setSessionAutoApprove(true);
        ConfirmGate child = ConfirmGate.forBrowserChild(parent, "sP-agent-c1");
        JsonObject call = args("{\"action\":\"click\"}");

        Boolean allowed = ConfirmGate.nonInteractive(() -> ConfirmGate.bubblingFrom("子Agent:c-1/browser", () -> child.check(tool("BrowserAction"), call)));
        assertFalse("用户拒绝了子的请求", allowed);
        assertEquals("子的询问冒泡到了用户那里，带着来源", 1, ui.bubbles.size());
        assertEquals("子Agent:c-1/browser", ui.bubbles.get(0));

        ui.answer = ConfirmUi.Decision.APPROVE;
        assertTrue("用户同意：子放行", ConfirmGate.nonInteractive(() -> ConfirmGate.bubblingFrom("子Agent:c-1/browser", () -> child.check(tool("BrowserAction"), call))));
        assertEquals(2, ui.bubbles.size());
        assertTrue("父：同一作用下自动审批直接放行，不问", ConfirmGate.nonInteractive(() -> ConfirmGate.bubblingFrom("子Agent:c-1/browser", () -> parent.check(tool("BrowserEval"), call))));
        assertEquals(2, ui.bubbles.size());
    }

    // ==================== 更严的那一边照旧 ====================

    @Test public void aProjectDenyStillBeatsTheInheritedSessionAllow() throws Exception {
        Path project = tmp.getRoot().toPath().resolve("project.json");
        Files.write(project, "{\"permissions\":{\"deny\":[\"BrowserAction\"]}}".getBytes(StandardCharsets.UTF_8));
        RecordingUi ui = new RecordingUi();
        ui.answer = ConfirmUi.Decision.APPROVE;
        ConfirmGate projectGate = projectGate(ui);
        projectGate.setProjectSettings(project, null);
        ConfirmGate parent = projectGate.forSession("sP");
        parent.applySessionPermissionUpdates(rules(rule("allow", "BrowserAction", null)));

        ConfirmGate child = ConfirmGate.forBrowserChild(parent, "sP-agent-c1");
        assertFalse("项目层的 deny：子带着会话层的 allow 也压不过", child.check(tool("BrowserAction"), args("{\"action\":\"click\"}")));
        assertFalse(parent.check(tool("BrowserAction"), args("{\"action\":\"click\"}")));
        assertTrue("被规则拒绝的调用不问", ui.asked.isEmpty());
    }

    // ==================== 子自己的规则 ====================

    @Test public void theChildsOwnRulesStayWithTheChild() {
        RecordingUi ui = new RecordingUi();
        ui.answer = ConfirmUi.Decision.APPROVE;
        ConfirmGate parent = parent(ui);
        ConfirmGate child = ConfirmGate.forBrowserChild(parent, "sP-agent-c1");

        child.applySessionPermissionUpdates(rules(rule("deny", "BrowserAction", null)));
        assertEquals("子自己的会话层拒绝", 1, child.sessionDenyRules().size());
        assertTrue("不反向写父", parent.sessionDenyRules().isEmpty());
        assertFalse(child.check(tool("BrowserAction"), args("{\"action\":\"click\"}")));
        assertTrue(ui.asked.isEmpty());
        assertTrue("父没被影响", parent.check(tool("BrowserAction"), args("{\"action\":\"click\"}")));
        assertEquals(1, ui.asked.size());

        // 父会话后来收回的工具：子的规则链经过父的会话表，所以对子同样生效
        parent.applySessionPermissionUpdates(rules(rule("deny", "BrowserEval", null)));
        assertFalse("父后来收回的，子也用不了", child.check(tool("BrowserEval"), args("{\"code\":\"1\"}")));
        assertEquals(1, ui.asked.size());
    }

    // ==================== 构造 ====================

    @Test public void aDerivedGateNeedsAParentAndBelongsToTheChildSession() {
        try {
            ConfirmGate.forBrowserChild(null, "sP-agent-c1");
            fail("没有父门不该建出派生门");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("parentGate"));
        }
        RecordingUi ui = new RecordingUi();
        ui.answer = ConfirmUi.Decision.APPROVE;
        ConfirmGate projectGate = projectGate(ui);
        ConfirmGate child = ConfirmGate.forBrowserChild(projectGate, " sP-agent-c1 ");
        assertEquals("sP-agent-c1", child.sessionId());
        assertSame("读的还是同一份配置", config, child.config());
        assertEquals("界面是同一个：前台、后台一个样", projectGate.supportsBubble(), child.supportsBubble());
        assertTrue("直接从项目门派生也行：高危动作问到用户", child.check(tool("BrowserAction"), args("{\"action\":\"click\"}")));
        assertEquals(1, ui.asked.size());
        assertEquals("没有抄进任何规则", 0, ownRulesQuietly(child));
    }

    private static int ownRulesQuietly(ConfirmGate g) {
        try { return ownRules(g).size(); }
        catch (Exception unexpected) { throw new AssertionError(unexpected); }
    }
}
