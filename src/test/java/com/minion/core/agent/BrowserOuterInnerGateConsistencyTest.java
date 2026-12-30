package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.browser.BrowserActionTool;
import com.minion.core.tools.browser.BrowserDelegation;
import com.minion.core.tools.browser.BrowserDelegationRegistry;
import com.minion.core.tools.browser.BrowserEvalTool;
import com.minion.core.tools.browser.BrowserTabHandle;
import com.minion.core.tools.browser.BrowserTool;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import com.minion.core.tools.plugin.BrowserPlugin;
import com.minion.core.tools.plugin.ToolContext;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * 返工 2 回归（2.4.47 全量 L2：BrowserChildStopRealTest 少了 eval 那一步）：子 Agent 循环的外层检查只在
 * 「子 Agent 实际拿到的 BrowserAction 工具手里就是这次委托的派生门」时才挂派生门，外层与内层看到同一扇门。
 * 手工拼的工具表、自定义运行时工厂没把派生门交给工具时，外层照旧用循环自己的 confirmGate，不会把子 Agent 的浏览器调用误拦。
 * 纯内存，只构造工具，不连接浏览器。
 */
public class BrowserOuterInnerGateConsistencyTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String CHILD = "sP-agent-c1", PARENT = "sP";

    private BrowserManager manager;
    private Workspace workspace;
    private ConfirmGate parentGate, derivedGate;
    private BrowserDelegation delegation;

    @Before public void setUp() throws Exception {
        BrowserDelegationRegistry.clearForTest();
        manager = new BrowserManager(new BrowserConfig());
        workspace = new Workspace(tmp.newFolder("ws").toString());
        parentGate = new ConfirmGate(Config.load(tmp.newFolder("cfg").toPath()), new FakeConfirmUi(ConfirmUi.Decision.REJECT));
        derivedGate = ConfirmGate.forBrowserChild(parentGate, CHILD);
        delegation = new BrowserDelegation(CHILD, PARENT, null);
        BrowserDelegationRegistry.register(delegation, derivedGate);
    }

    @After public void cleanUp() { BrowserDelegationRegistry.clearForTest(); }

    private BrowserTabHandle childHandle() {
        BrowserTabHandle handle = new BrowserTabHandle();
        manager.bindTabHandle(CHILD, handle);
        return handle;
    }

    private static ToolRegistry registryOf(Tool... tools) {
        ToolRegistry registry = new ToolRegistry();
        for (Tool t : tools) registry.register(t);
        return registry;
    }

    private static Tool toolNamed(final String name) {
        return new Tool() {
            @Override public String name() { return name; }
            @Override public String description() { return "测试用工具"; }
            @Override public JsonObject schema() { return new JsonObject(); }
            @Override public ToolResult execute(JsonObject args) { return ToolResult.success("ok"); }
        };
    }

    // ==================== 工具如实报出自己那扇门 ====================

    @Test public void theActionToolReportsTheGateItWasBuiltWith() {
        BrowserTabHandle handle = childHandle();
        assertSame(derivedGate, new BrowserActionTool(manager, workspace, handle, derivedGate).browserConfirmGate());
        assertSame(parentGate, new BrowserActionTool(manager, workspace, handle, parentGate).browserConfirmGate());
        assertNull("没给门的工具报 null", new BrowserActionTool(manager, workspace, handle).browserConfirmGate());
        assertNull(new BrowserActionTool(manager, workspace, handle, null).browserConfirmGate());
    }

    // ==================== 外层挂不挂派生门 ====================

    @Test public void theOuterLoopGetsTheDerivedGateWhenTheChildsToolsHoldThatVeryGate() {
        ToolRegistry childTools = registryOf(new BrowserActionTool(manager, workspace, childHandle(), derivedGate));
        assertSame(derivedGate, ChildOrchestrationFacade.resolveOuterBrowserGate(childTools, CHILD));
    }

    @Test public void toolsBuiltByThePluginForADelegatedChildMakeTheOuterLoopUseTheSameGate() throws Exception {
        // 生产路径：ToolAssembler 把 BrowserPlugin 给委托子建的工具登记进子 Agent 的工具表
        ToolContext tc = new ToolContext(workspace, null, null, derivedGate, null, CHILD);
        tc.setBrowserDelegation(delegation);
        tc.setDelegatedBrowserGate(derivedGate);
        List<Tool> built = new BrowserPlugin(manager.config(), manager, null).createTools(tc);
        ToolRegistry childTools = registryOf(built.toArray(new Tool[0]));
        Tool action = childTools.get("BrowserAction");
        assertTrue(action instanceof BrowserActionTool);
        assertSame("插件把派生门交给了工具", derivedGate, ((BrowserActionTool) action).browserConfirmGate());
        assertSame("外层于是挂同一扇", derivedGate, ChildOrchestrationFacade.resolveOuterBrowserGate(childTools, CHILD));
        for (Tool t : built)
            if (t instanceof BrowserEvalTool)
                assertSame("其余浏览器工具拿的也是它", derivedGate, field(t, "confirmGate"));
    }

    private static Object field(Object target, String name) throws Exception {
        java.lang.reflect.Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    @Test public void aHandBuiltToolTableThatNeverGotTheDerivedGateKeepsTheOuterLoopOnItsOwnGate() {
        // BrowserChildStopRealTest 的夹具就是这一种：手工 new 出来的工具表，子 Agent 直接复用，浏览器工具没拿派生门
        BrowserTabHandle shared = childHandle();
        ToolRegistry handBuilt = registryOf(
                new BrowserTool(manager, shared),
                new BrowserActionTool(manager, workspace, shared),
                new BrowserEvalTool(manager, shared));
        assertNull("外层不挂派生门", ChildOrchestrationFacade.resolveOuterBrowserGate(handBuilt, CHILD));

        ToolRegistry withAnotherGate = registryOf(new BrowserActionTool(manager, workspace, childHandle(), parentGate));
        assertNull("工具拿的是别的门：不算同一扇", ChildOrchestrationFacade.resolveOuterBrowserGate(withAnotherGate, CHILD));
    }

    @Test public void toolsBuiltWithoutADelegationInTheContextDoNotMakeTheOuterLoopSwitchGates() throws Exception {
        // 自定义运行时工厂走了插件、却没把委托放进工具上下文：工具拿的是上下文里原来那个门
        List<Tool> built = new BrowserPlugin(manager.config(), manager, null).createTools(new ToolContext(workspace, null, null, parentGate, null, CHILD));
        ToolRegistry childTools = registryOf(built.toArray(new Tool[0]));
        assertSame(parentGate, ((BrowserActionTool) childTools.get("BrowserAction")).browserConfirmGate());
        assertNull(ChildOrchestrationFacade.resolveOuterBrowserGate(childTools, CHILD));
    }

    @Test public void withoutADelegationOrWithoutTheActionToolThereIsNothingToAttach() {
        ToolRegistry real = registryOf(new BrowserActionTool(manager, workspace, childHandle(), derivedGate));
        assertNull("没有委托", ChildOrchestrationFacade.resolveOuterBrowserGate(real, null));
        assertNull("登记表里没有这个子的委托", ChildOrchestrationFacade.resolveOuterBrowserGate(real, "sP-agent-c9"));
        assertNull("没有工具表", ChildOrchestrationFacade.resolveOuterBrowserGate(null, CHILD));
        assertNull("空工具表", ChildOrchestrationFacade.resolveOuterBrowserGate(new ToolRegistry(), CHILD));
        assertNull("工具表里登记的 BrowserAction 不是浏览器动作工具", ChildOrchestrationFacade.resolveOuterBrowserGate(registryOf(toolNamed("BrowserAction")), CHILD));
        assertNull("工具表里没有 BrowserAction", ChildOrchestrationFacade.resolveOuterBrowserGate(registryOf(toolNamed("Read")), CHILD));

        BrowserDelegationRegistry.remove(CHILD);
        assertNull("委托已经收回：没有派生门可挂", ChildOrchestrationFacade.resolveOuterBrowserGate(real, CHILD));
    }

    // ==================== 外层循环自己的回落 ====================

    @Test public void theOuterLoopFallsBackToItsOwnGateUnlessADerivedGateIsAttached() throws Exception {
        ConfirmGate own = new ConfirmGate(Config.load(tmp.newFolder("cfg2").toPath()), new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        own.setSessionAutoApprove(true);   // 和那个真浏览器用例的夹具一样
        SubAgentLoop loop = new SubAgentLoop("系统提示", "任务", tmp.newFolder("work").toString(), null,
                registryOf(new BrowserEvalTool(manager, childHandle())), own, null);
        assertSame("没挂派生门：BrowserEval 的外层检查用循环自己的门", own, loop.gateForTool(toolNamed("BrowserEval")));
        loop.delegatedBrowserConfirmGate = derivedGate;
        assertSame("挂了才换", derivedGate, loop.gateForTool(toolNamed("BrowserEval")));
        assertSame("非浏览器工具照旧", own, loop.gateForTool(toolNamed("Read")));
    }

    // ==================== 接线（按源码核对） ====================

    @Test public void executeChildOnlyAttachesTheDerivedGateWhenTheChildsToolsHoldIt() throws Exception {
        File file = new File("src/main/java/com/minion/core/agent/ChildOrchestrationFacade.java");
        org.junit.Assume.assumeTrue("不在仓库根目录运行时跳过", file.isFile());
        String facade = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8).replace("\r\n", "\n");
        int attach = facade.indexOf("sub.delegatedBrowserConfirmGate=com.minion.core.tools.browser.BrowserDelegationRegistry.derivedGateFor(delegatedChildSessionId);");
        assertTrue("原来那行赋值还在", attach >= 0);
        int lineStart = facade.lastIndexOf('\n', attach) + 1;          // 赋值这一行的行首
        int guardEnd = lineStart - 1;                                   // 上一行的行尾
        String guard = facade.substring(facade.lastIndexOf('\n', guardEnd - 1) + 1, guardEnd);   // 上一行：条件
        assertEquals("赋值的前一行是「子实际工具拿的就是这把派生门」的条件",
                "            if(delegatedChildSessionId!=null&&resolveOuterBrowserGate(runtime.tools,delegatedChildSessionId)!=null)", guard);
        assertEquals("整个文件里只在这一处给外层挂派生门", 1, count(facade, "sub.delegatedBrowserConfirmGate="));
        assertTrue("条件用的是子 Agent 实际拿到的那份工具表", facade.contains("resolveOuterBrowserGate(runtime.tools,delegatedChildSessionId)"));
        assertTrue("同一个工具对象比的是身份（==），不是相等", facade.contains("browserConfirmGate() == derived ? derived : null"));
    }

    private static int count(String text, String part) {
        int n = 0;
        for (int at = text.indexOf(part); at >= 0; at = text.indexOf(part, at + part.length())) n++;
        return n;
    }
}
