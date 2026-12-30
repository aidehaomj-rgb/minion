package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * 2.4.46 委托批的接线（纯内存）：哪些子 Agent 才委托、子 Agent 循环对浏览器工具用派生门、切对话时预览列表的同步开关，
 * 以及几处只在生产里走得到的接线（按源码核对）。不起界面、不连浏览器。
 */
public class BrowserDelegationWiringTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String BROWSER = AgentDefinitions.BROWSER_TYPE, BUILTIN = AgentDefinitions.SOURCE_BUILTIN;

    private static boolean should(String root, String child, String role, String defName, String defSource,
                                  boolean configOn, boolean parentAlreadyDelegated) {
        return ChildOrchestrationFacade.shouldDelegateBuiltinBrowserChild(root, child, role, defName, defSource, configOn, parentAlreadyDelegated);
    }

    private static String source(String path) throws Exception {
        File file = new File(path);
        org.junit.Assume.assumeTrue("不在仓库根目录运行时跳过", file.isFile());
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    private static Tool tool(final String name) {
        return new Tool() {
            @Override public String name() { return name; }
            @Override public String description() { return "测试用工具"; }
            @Override public JsonObject schema() { return new JsonObject(); }
            @Override public ToolResult execute(JsonObject args) { return ToolResult.success("ok"); }
        };
    }

    private ConfirmGate gate() throws Exception {
        return new ConfirmGate(Config.load(tmp.newFolder().toPath()), new FakeConfirmUi(ConfirmUi.Decision.REJECT));
    }

    // ==================== 哪些子 Agent 才委托 ====================

    @Test public void onlyTheBuiltinBrowserChildOfARealRootIsDelegated() {
        assertTrue(should("sP", "c1", "browser", BROWSER, BUILTIN, true, false));
        assertTrue("类型名不分大小写、首尾空白不算", should("sP", "c1", " Browser ", BROWSER, BUILTIN, true, false));
        assertTrue("会话号首尾空白不算", should(" sP ", " c1 ", "browser", BROWSER, BUILTIN, true, false));
        assertFalse("类型和定义要同时是 browser：记录里没写类型就不委托", should("sP", "c1", null, BROWSER, BUILTIN, true, false));
    }

    @Test public void everythingElseKeepsItsOwnIndependentTabs() {
        assertFalse("开关关着", should("sP", "c1", BROWSER, BROWSER, BUILTIN, false, false));
        for (String role : new String[]{"worker", "explore", "plan", "general-purpose", "Explore", "Plan", "computer", "", "  "})
            assertFalse("类型是「" + role + "」的子 Agent 不委托", should("sP", "c1", role, BROWSER, BUILTIN, true, false));
        assertFalse("项目里自己写的 .minion/agents/browser.md：同名但不是内置定义", should("sP", "c1", BROWSER, BROWSER, AgentDefinitions.SOURCE_PROJECT, true, false));
        assertFalse("插件里的同名定义", should("sP", "c1", BROWSER, BROWSER, "plugin:x", true, false));
        assertFalse("来源不明", should("sP", "c1", BROWSER, BROWSER, null, true, false));
        assertFalse("类型是 browser、定义却是别的", should("sP", "c1", BROWSER, "worker", BUILTIN, true, false));
        assertFalse("定义已经被删掉", should("sP", "c1", BROWSER, null, null, true, false));
        assertFalse("根会话号空白", should(null, "c1", BROWSER, BROWSER, BUILTIN, true, false));
        assertFalse(should("  ", "c1", BROWSER, BROWSER, BUILTIN, true, false));
        assertFalse("子任务号空白", should("sP", null, BROWSER, BROWSER, BUILTIN, true, false));
        assertFalse(should("sP", "  ", BROWSER, BROWSER, BUILTIN, true, false));
    }

    @Test public void aDelegatedChildNeverDelegatesFurther() {
        assertFalse("派出它的一方自己已经是委托子：不再往下委托", should("sP", "c1", BROWSER, BROWSER, BUILTIN, true, true));
        assertFalse(should("sP", "c1", BROWSER, BROWSER, BUILTIN, false, true));
    }

    @Test public void theSwitchIsReadFromTheConfig() throws Exception {
        Config c = Config.load(tmp.newFolder().toPath());
        assertTrue("默认开", c.browserChildInheritParentTabEnabled());
        assertTrue(should("sP", "c1", BROWSER, BROWSER, BUILTIN, c.browserChildInheritParentTabEnabled(), false));
        c.setTransient("browser.childInheritParentTab.enabled", "false");
        assertFalse(should("sP", "c1", BROWSER, BROWSER, BUILTIN, c.browserChildInheritParentTabEnabled(), false));
    }

    // ==================== 子 Agent 循环用哪扇门 ====================

    @Test public void theSubAgentLoopUsesTheDerivedGateOnlyForBrowserTools() throws Exception {
        ConfirmGate plain = gate(), derived = gate();
        SubAgentLoop loop = new SubAgentLoop("系统提示", "任务", tmp.newFolder("work").toString(), null, new ToolRegistry(), plain, null);
        Tool[] browserTools = {tool("Browser"), tool("BrowserAction"), tool("BrowserEval"), tool("BrowserDebug"), tool("BrowserScreenshot"), tool("BrowserBatch")};
        Tool[] otherTools = {tool("Read"), tool("Bash"), tool("Task"), tool("Skill"), tool("BrowserActionHelper"), tool("browser")};
        for (Tool t : browserTools) assertSame("没有委托：浏览器工具也走循环自己的门", plain, loop.gateForTool(t));
        for (Tool t : otherTools) assertSame(t.name(), plain, loop.gateForTool(t));
        assertSame(plain, loop.gateForTool(null));

        loop.delegatedBrowserConfirmGate = derived;
        for (Tool t : browserTools) assertSame(t.name() + " 用派生门", derived, loop.gateForTool(t));
        for (Tool t : otherTools) assertSame(t.name() + " 不是浏览器工具：还是循环自己的门", plain, loop.gateForTool(t));
        assertSame(plain, loop.gateForTool(null));
    }

    @Test public void theOuterCheckAndTheInnerToolsAreWiredToTheSameGate() throws Exception {
        String loop = source("src/main/java/com/minion/core/agent/SubAgentLoop.java");
        int check = loop.indexOf("private boolean confirmForChild(Tool tool, JsonObject args) {");
        assertTrue("确认方法还在", check >= 0);
        String body = loop.substring(check, loop.indexOf("return allowed;", check));
        assertTrue("外层检查按工具挑门", body.contains("final ConfirmGate gate = gateForTool(tool);"));
        assertTrue(body.contains("gate.supportsBubble()"));
        assertEquals("两处都是挑出来的那扇门", 2, count(body, "gate.check(tool, args)"));
        assertFalse("不再直接读循环自己的门", body.contains("confirmGate.check(tool, args)") || body.contains("confirmGate.supportsBubble()"));

        String plugin = source("src/main/java/com/minion/core/tools/plugin/BrowserPlugin.java");
        String create = plugin.substring(plugin.indexOf("public List<Tool> createTools(ToolContext ctx)"));
        int bind = create.indexOf("manager.bindTabHandle(ctx == null ? null : ctx.sessionId, handle);");
        assertTrue(bind >= 0);
        assertTrue("先按会话登记，再改归属和 actor", create.indexOf("handle.own(del.leaseOwnerKey);") > bind
                && create.indexOf("handle.actor(del.actorKey);") > bind);
        assertTrue("父会话的租约页只从内存里的租约表查", create.contains("manager.leasedMirrorTargetId(del.leaseOwnerKey)"));
        assertFalse("不为了查页签去启动 Chrome", create.contains("manager.session()"));
        assertEquals("浏览器工具构造时传的都是 browserGate：声明 1 处 + 6 个工具各 1 处", 7, count(create, "browserGate"));
        assertTrue("没有委托时它就是原来的那个门", create.contains("? ctx.getDelegatedBrowserGate() : gate;"));

        String assembler = source("src/main/java/com/minion/gui/session/ToolAssembler.java");
        assertTrue(assembler.contains("tc.setBrowserDelegation(bde.delegation);"));
        assertTrue(assembler.contains("tc.setDelegatedBrowserGate(bde.derivedGate);"));

        String facade = source("src/main/java/com/minion/core/agent/ChildOrchestrationFacade.java");
        int register = facade.indexOf("BrowserDelegationRegistry.register(delegation, derived);");
        int runtime = facade.indexOf("try(AgentRuntime runtime=childRuntime(requestedModel,child.id,executionRoot))");
        int fire = facade.indexOf("fireChildTerminal(child, sub, duplicate);", runtime);
        int remove = facade.indexOf("BrowserDelegationRegistry.remove(delegatedChildSessionId);");
        int call = facade.indexOf("final String delegatedChildSessionId=registerBrowserDelegation(child);");
        assertTrue(register >= 0 && runtime >= 0 && fire >= 0 && remove >= 0 && call >= 0);
        assertTrue("委托在建子运行时之前登记（那时才建得出带委托的工具）", call < runtime);
        assertTrue("收尾时收回，排在成功终态清理之后", remove > fire);
        assertTrue("派生门和工具里的是同一个实例", facade.contains("sub.delegatedBrowserConfirmGate=com.minion.core.tools.browser.BrowserDelegationRegistry.derivedGateFor(delegatedChildSessionId);"));
        assertTrue("派生门由 ConfirmGate.forBrowserChild 建", facade.contains("ConfirmGate.forBrowserChild(parentGate, childSessionId)"));
        assertTrue("防子再委托", facade.contains("BrowserDelegationRegistry.hasActiveDelegationForSession(root)"));
    }

    private static int count(String text, String part) {
        int n = 0;
        for (int at = text.indexOf(part); at >= 0; at = text.indexOf(part, at + part.length())) n++;
        return n;
    }

    // ==================== 切对话时预览列表同步 ====================

    @Test public void switchingConversationsSyncsThePreviewListOnlyWhenTheSwitchIsOn() throws Exception {
        Method rule = Class.forName("com.minion.gui.MainWindow").getDeclaredMethod("shouldSyncPreviewOnSwitch", Config.class, boolean.class);
        rule.setAccessible(true);
        Config on = Config.load(tmp.newFolder().toPath());
        assertEquals(Boolean.TRUE, rule.invoke(null, on, true));
        assertEquals("新对话不可用（没有会话、已删除）：不动", Boolean.FALSE, rule.invoke(null, on, false));
        assertEquals("没有配置时按开", Boolean.TRUE, rule.invoke(null, null, true));
        on.setTransient("browser.workspacePreviewSyncEnabled", "false");
        assertEquals("开关关着：切对话不再动这份列表", Boolean.FALSE, rule.invoke(null, on, true));
        on.setTransient("browser.workspacePreviewSyncEnabled", "true");
        assertEquals(Boolean.TRUE, rule.invoke(null, on, true));
    }

    @Test public void thePreviewSyncOnlyRefreshesTheListAndTheLockedLinesStay() throws Exception {
        String window = source("src/main/java/com/minion/gui/MainWindow.java");
        int close = window.indexOf("                        closeArtifactPreview(); // 预览属于原会话");
        int clear = window.indexOf("                        workspaceDock.clear();", close);
        int sync = window.indexOf("if (artifactPreview != null && shouldSyncPreviewOnSwitch(workspaceCfg, h != null && !h.deleted && h.session != null)) {");
        assertTrue("收起工作区的两行原样保留", close >= 0 && clear > close);
        assertTrue("同步紧跟在它们之后", sync > clear && sync < clear + 300);
        String branch = window.substring(clear, sync + 330);
        assertTrue(branch.contains("artifactPreview.setArtifacts(com.minion.gui.artifact.ArtifactSelection.ordered(h.session));"));
        assertTrue(branch.contains("previewOwner = h;"));
        assertFalse("只换列表，不弹文件", branch.contains("artifactPreview.open("));
        assertFalse("不在这里展开工作区", branch.contains("workspaceSplit.getItems().add("));
        int keep = window.indexOf("workspaceDock.keepBrowserOnSessionSwitch(h);");
        assertTrue("停在浏览器页的那段分支排在前面、原样不动", keep >= 0 && keep < close);
    }

    // ==================== 「变更」页的口径提示 ====================

    @Test public void theChangesPaneExplainsItsScopeWhenTheFolderIsNotAGitRepository() throws Exception {
        String pane = source("src/main/java/com/minion/gui/WorkspaceChangesPane.java");
        assertTrue(pane.contains("static final String NOT_A_REPOSITORY_NOTE = \"；Git 变更列表只统计工作目录的未提交改动，本会话的产物请到「预览」页查看\";"));
        assertTrue("取不到仓库根时记下这一笔", pane.contains("if(top.exitCode!=0){notARepository=true;"));
        assertTrue("只在这种情形下把口径接在状态行后面", pane.contains("(noRepository?NOT_A_REPOSITORY_NOTE:\"\")"));
        assertEquals("只声明一处、只用一处：没有另加控件", 2, count(pane, "NOT_A_REPOSITORY_NOTE"));
        int note = pane.indexOf("NOT_A_REPOSITORY_NOTE");
        String noteLine = pane.substring(pane.lastIndexOf("\n", note) + 1, pane.indexOf("\n", note));
        assertTrue("声明的是一句常量文字：" + noteLine, noteLine.trim().startsWith("static final String NOT_A_REPOSITORY_NOTE"));
        assertTrue("用的地方就是状态行", pane.contains("status.setText(!message.isEmpty()?\"读取失败: \"+message+(noRepository?NOT_A_REPOSITORY_NOTE:\"\")"));
    }
}
