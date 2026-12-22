package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.AgentLoop;
import com.minion.core.agent.AgentUi;
import com.minion.core.agent.P0LedgerToolRun;
import com.minion.core.agent.Session;
import com.minion.core.agent.SystemPromptBuilder;
import com.minion.core.action.ActionEvent;
import com.minion.core.action.ActionStatus;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.Assert.*;

/**
 * P1-1 回归（2026-12-22 审查返工）在真实 Chrome 上的那一份：输入已经发到页面上、页面没有照做（contenteditable 取消了输入、
 * 清空之后又把文字写回去），这时选择器路径报「文字没有写进」、引用路径报「AX 动作明确未执行」、清空报「清空之后值还是…」——
 * 都是已发出的失败，不能归成没发出。路径和 {@link BrowserClosedLoopNotSentRegressionTest} 相同
 * （生产装配的 ToolExecutor → BrowserActionTool → closedLoopAfterRun → 账本），只是浏览器换成了真的。
 *
 * <p>只访问本机回环；Chrome 是 {@link RealChrome} 起的无头实例，页面是 {@code closed-loop-rework.html}。没装 Chrome 的机器上整类跳过。</p>
 */
public class BrowserClosedLoopDispatchedFailureRealTest {
    private static final Pattern REF_LINE = Pattern.compile("^\\s*\\[((?:f\\d+:)?e\\d+)\\] (\\w+) \"([^\"]*)\"");

    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private static BrowserFixtureServer fixtures;
    private static RealChrome chrome;
    private Path workspaceDir;
    private BrowserManager manager;
    private BrowserTool browser;
    private BrowserActionTool tool;
    private AgentLoop loop;
    private int pagesOpened;

    @BeforeClass public static void start() throws Exception {
        fixtures = BrowserFixtureServer.start();
        chrome = RealChrome.start();
    }

    @AfterClass public static void stop() throws Exception {
        if (chrome != null) chrome.close();
        if (fixtures != null) fixtures.stop();
    }

    @Before public void openReworkPage() throws Exception {
        workspaceDir = Files.createTempDirectory("minion-rework-ws");
        manager = chrome.manager();
        browser = new BrowserTool(manager);
        Workspace workspace = new Workspace(workspaceDir.toString());
        ConfirmGate gate = new ConfirmGate(Config.load(tmp.getRoot().toPath()), new FakeConfirmUi(ConfirmUi.Decision.APPROVE))
                .forSession("sess-rework");
        tool = new BrowserActionTool(manager, workspace, null, gate);
        ToolRegistry registry = new ToolRegistry();
        registry.register(tool);
        loop = new AgentLoop(new FakeLlmClient(), registry, new SystemPromptBuilder(null), gate,
                new AgentUi() { }, null, workspace, Session.create(workspace.workDir(), "fake"));
        assertTrue(openPage().output, openPage().ok);
    }

    /** 每次打开带一个新的 tag：页面回传按 tag 区分是哪一次加载 */
    private ToolResult openPage() {
        return browser.execute(json("action", "open", "url", fixtures.url("/closed-loop-rework.html?tag=p" + (++pagesOpened))));
    }

    @After public void closeManager() throws Exception {
        if (loop != null) try { loop.shutdown(); } catch (RuntimeException ignored) { }
        if (manager != null) manager.shutdown();
        if (workspaceDir != null) try (Stream<Path> walk = Files.walk(workspaceDir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) { } });
        }
    }

    private static JsonObject json(Object... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) {
            Object value = pairs[i + 1];
            if (value instanceof Boolean) o.addProperty(String.valueOf(pairs[i]), (Boolean) value);
            else if (value instanceof Number) o.addProperty(String.valueOf(pairs[i]), (Number) value);
            else o.addProperty(String.valueOf(pairs[i]), String.valueOf(value));
        }
        return o;
    }

    private static String text(JsonObject o, String k) {
        return o != null && o.has(k) && !o.get(k).isJsonNull() && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : "";
    }

    private ToolResult run(String callId, JsonObject args) throws Exception {
        return P0LedgerToolRun.run(loop, callId, "BrowserAction", args);
    }

    private ActionEvent ledgerRecord(String callId) throws Exception {
        for (ActionEvent e : loop.actionLedger().latestByActionId(loop.session().id).values())
            if (callId.equals(e.getAttributes().get("toolCallId"))) return e;
        throw new AssertionError("账本里没有这次调用: " + callId);
    }

    private static JsonObject closedLoopOf(ToolResult r) {
        assertNotNull(r);
        String s = r.output == null ? "" : r.output.trim();
        if (s.startsWith("{")) {
            JsonObject obj = new JsonParser().parseString(s).getAsJsonObject();
            assertTrue("回执缺少 closedLoop 块: " + r.output, obj.has("closedLoop"));
            return obj.getAsJsonObject("closedLoop");
        }
        int idx = r.output == null ? -1 : r.output.lastIndexOf("[closedLoop] ");
        assertTrue("非 JSON 回执缺少 [closedLoop] 后缀: " + r.output, idx >= 0);
        return new JsonParser().parseString(r.output.substring(idx + "[closedLoop] ".length()).trim()).getAsJsonObject();
    }

    /** 页面里同步记的「收到过几次输入」：调用返回之后读，不靠等待 */
    private int pageInputs() throws IOException {
        return JsonParser.parseString(manager.session().evaluate("window.__businessWrites")).getAsInt();
    }

    /** 已发出之后的失败：结果不带 noSideEffect、闭环不说没发出、账本停在 UNKNOWN */
    private void assertDispatchedFailureStaysUnknown(ToolResult r, String callId, String expectedWords) throws Exception {
        assertFalse(r.output, r.ok);
        assertFalse("已发出的失败不能带 noSideEffect: " + r.output, r.noSideEffect);
        assertTrue("走的要是上游那条真实报错: " + r.output, r.output.contains(expectedWords));
        JsonObject cl = closedLoopOf(r);
        assertEquals("闭环回读: " + cl, "uncertain", text(cl, "readback"));
        assertEquals("闭环状态: " + cl, "unknown", text(cl, "status"));
        ActionEvent ledger = ledgerRecord(callId);
        assertEquals("账本状态", ActionStatus.UNKNOWN, ledger.getStatus());
        assertEquals("receipt_lost", ledger.getAttributes().get("deliveryEvidence"));
    }

    private static String findRef(String tree, String role, String name) {
        for (String line : tree.split("\n")) {
            Matcher m = REF_LINE.matcher(line);
            if (m.find() && role.equals(m.group(2)) && name.equals(m.group(3))) return m.group(1);
        }
        throw new AssertionError("快照里找不到 " + role + " 「" + name + "」:\n" + tree);
    }

    @Test public void typingThatThePageRejectsIsAnUnknownOutcomeOnTheSelectorPathAndTheRefPath() throws Exception {
        // 选择器路径：聚焦、全选、Input.insertText 都发出去了，页面取消了 beforeinput，回读是空的
        ToolResult bySelector = run("call-reject-selector", json("action", "type", "selector", "#reject", "value", "选择器路径"));
        assertDispatchedFailureStaysUnknown(bySelector, "call-reject-selector", "文字没有写进");
        assertEquals("输入事件到过页面一次（被取消），调用返回时没有第二次", 1, pageInputs());

        // 引用路径：原生 insertText 发出去了，页面取消了，回读没写进去
        ToolResult opened = openPage();
        assertTrue(opened.output, opened.ok);
        JsonObject snap = new JsonParser().parseString(tool.execute(json("action", "ax_snapshot")).output).getAsJsonObject();
        String ref = findRef(text(snap, "tree"), "textbox", "被拒输入");
        ToolResult byRef = run("call-reject-ref", json("action", "type", "ref", "@" + ref, "expectedVersion", text(snap, "snapshotVersion"), "value", "引用路径"));
        assertDispatchedFailureStaysUnknown(byRef, "call-reject-ref", "AX 动作明确未执行");
        assertEquals(1, pageInputs());

        // 之后模型原样再来一次：宿主不许（上次结果不确定），到不了页面，账本里也不说成没发出
        ToolResult again = run("call-reject-ref-again", json("action", "type", "ref", "@" + ref, "expectedVersion", text(snap, "snapshotVersion"), "value", "引用路径"));
        assertFalse(again.output, again.ok);
        assertEquals("页面没有收到第二次输入", 1, pageInputs());
        assertNotEquals(ActionStatus.NOT_SENT, ledgerRecord("call-reject-ref-again").getStatus());
    }

    @Test public void clearingThatThePageUndoesStaysUnknownEvenWhenTheTextSaysNotExecutedOrReobserve() throws Exception {
        ToolResult notExecuted = run("call-sticky", json("action", "clear", "selector", "#sticky"));
        assertDispatchedFailureStaysUnknown(notExecuted, "call-sticky", "未执行");
        assertEquals(1, pageInputs());

        ToolResult reobserve = run("call-sticky2", json("action", "clear", "selector", "#sticky2"));
        assertDispatchedFailureStaysUnknown(reobserve, "call-sticky2", "重观察");
        assertEquals(2, pageInputs());
    }
}
