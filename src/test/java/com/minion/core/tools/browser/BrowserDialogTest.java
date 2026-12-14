package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.Assert.*;

/**
 * 页面弹窗在本机真实 Chrome 上（内网浏览器方案 BR3）：{@code dialog.html} 的 alert / confirm / prompt，按 ref 原生点击。
 * 动手前用探针量过：没有这一包时点下会弹窗的按钮，{@code Input.dispatchMouseEvent} 一直卡到命令超时（20 秒），随后清理命令再各卡 20 秒。
 * 这里盯的是：点击带着弹窗内容很快回来、弹窗开着时别的动作被挡、处理之后接着核对回执、页面拿到的结果是对的、不重复点击。
 *
 * <p>只访问本机回环；Chrome 是 {@link RealChrome} 起的无头实例。没装 Chrome 的机器上整类跳过。Win7 + Chrome 109 未实测。</p>
 */
public class BrowserDialogTest {
    private static final Pattern REF_LINE = Pattern.compile("^\\s*\\[(e\\d+)\\] (\\w+) \"([^\"]*)\"");

    private static BrowserFixtureServer fixtures;
    private static RealChrome chrome;
    private static Path workspaceDir;
    private BrowserManager manager;
    private BrowserActionTool tool;

    @BeforeClass public static void start() throws Exception {
        fixtures = BrowserFixtureServer.start();
        chrome = RealChrome.start();          // 没装 Chrome 的机器上这里整类跳过
        workspaceDir = Files.createTempDirectory("minion-dialog-ws");
    }

    @AfterClass public static void stop() throws Exception {
        if (chrome != null) chrome.close();
        if (fixtures != null) fixtures.stop();
        if (workspaceDir != null) {
            try (Stream<Path> walk = Files.walk(workspaceDir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) { } });
            }
        }
    }

    @Before public void openTheDialogPage() {
        fixtures.clearReports();
        manager = chrome.manager();
        tool = new BrowserActionTool(manager, new Workspace(workspaceDir.toString()));
        ToolResult opened = new BrowserTool(manager).execute(json("action", "open", "url", fixtures.url("/dialog.html")));
        assertTrue(opened.output, opened.ok);
    }

    /** 每个用例自己的管理器：用完只断开自己的调试连接（页签留给 Chrome，进程在类结束时统一结束） */
    @After public void closeManager() { if (manager != null) manager.shutdown(); }

    private static JsonObject json(String... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) o.addProperty(pairs[i], pairs[i + 1]);
        return o;
    }

    private static JsonObject parse(ToolResult r) { return new JsonParser().parseString(r.output).getAsJsonObject(); }

    private JsonObject snapshot() {
        ToolResult r = tool.execute(json("action", "ax_snapshot"));
        assertTrue(r.output, r.ok);
        return parse(r);
    }

    private static String ref(JsonObject snapshot, String name) {
        for (String line : snapshot.get("tree").getAsString().split("\n")) {
            Matcher m = REF_LINE.matcher(line);
            if (m.find() && m.group(3).equals(name)) return m.group(1);
        }
        fail("快照里没有按钮 \"" + name + "\": " + snapshot.get("tree").getAsString());
        return "";
    }

    /** 按 ref 原生点击那个按钮；回执等的是 #out 里出现 receipt */
    private ToolResult click(JsonObject snapshot, String button, String receipt) {
        return tool.execute(json("action", "click", "ref", "@" + ref(snapshot, button), "expectedVersion", snapshot.get("snapshotVersion").getAsString(),
                "receiptSelector", "#out", "receiptText", receipt, "timeoutMs", "4000"));
    }

    /** 这次点击被弹窗打断了：返回的不是成功，是 waiting_user + 弹窗内容 */
    private JsonObject interrupted(ToolResult clicked, String type) {
        assertFalse("不该当成成功：" + clicked.output, clicked.ok);
        JsonObject out = parse(clicked);
        assertEquals(clicked.output, "waiting_user", out.get("status").getAsString());
        assertEquals("ax_click", out.get("interruptedAction").getAsString());
        JsonObject dialog = out.getAsJsonObject("dialog");
        assertEquals(type, dialog.get("type").getAsString());
        return dialog;
    }

    private List<String> awaitReport(String wanted) throws Exception {
        long end = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < end && !fixtures.reports("dialog").contains(wanted)) Thread.sleep(50);
        return fixtures.reports("dialog");
    }

    /** 点「挂上离开确认」：之后离开这个页面时浏览器会先问一句（夹具回传 beforeunload|armed） */
    private void armLeaveConfirmation() {
        ToolResult armed = click(snapshot(), "挂上离开确认", "beforeunload|armed");
        assertTrue(armed.output, armed.ok);
    }

    /** 有上限地等到导航工具报的当前地址里出现 wanted（导航在弹窗处理之后才继续）；超时返回最后看到的那句 */
    private String awaitUrl(BrowserTool navigator, String wanted) throws Exception {
        String seen = "";
        long end = System.currentTimeMillis() + 10000;
        while (System.currentTimeMillis() < end) {
            seen = navigator.execute(json("action", "status")).output;
            if (seen.contains(wanted)) return seen;
            Thread.sleep(50);
        }
        return seen;
    }

    @Test public void aClickThatOpensAConfirmComesBackWithTheDialogInsteadOfHanging() {
        long start = System.currentTimeMillis();
        JsonObject dialog = interrupted(click(snapshot(), "confirm", "confirm|"), "confirm");
        assertTrue("不该等到命令超时（20 秒）：" + (System.currentTimeMillis() - start) + "ms", System.currentTimeMillis() - start < 15000);
        assertEquals("确认提交吗？", dialog.get("message").getAsString());
        assertTrue(dialog.get("url").getAsString(), dialog.get("url").getAsString().endsWith("/dialog.html"));
        assertTrue("页面还停在弹窗上，什么都没回传", fixtures.reports("dialog").isEmpty());
    }

    @Test public void whileTheDialogIsOpenNothingElseTouchesThePageAndStatusCarriesTheDialog() throws Exception {
        interrupted(click(snapshot(), "alert", "alert|"), "alert");
        ToolResult snapshot = tool.execute(json("action", "ax_snapshot"));
        assertFalse(snapshot.output, snapshot.ok);
        assertEquals("waiting_user", parse(snapshot).get("status").getAsString());
        ToolResult again = tool.execute(json("action", "snapshot", "selector", "#out"));
        assertFalse(again.output, again.ok);
        assertEquals("waiting_user", parse(again).get("status").getAsString());
        JsonObject state = parse(tool.execute(json("action", "status")));
        assertEquals("alert", state.getAsJsonObject("dialog").get("type").getAsString());
        assertFalse("弹窗开着的时候不探页面", state.has("page"));
        assertTrue(tool.execute(json("action", "dialog_accept")).ok);
        assertTrue(awaitReport("alert|closed").contains("alert|closed"));
    }

    @Test public void acceptingTheConfirmFinishesTheInterruptedClickAndThePageSeesTrue() throws Exception {
        interrupted(click(snapshot(), "confirm", "confirm|true"), "confirm");
        ToolResult accepted = tool.execute(json("action", "dialog_accept"));
        assertTrue(accepted.output, accepted.ok);
        JsonObject out = parse(accepted);
        assertEquals("handled", out.get("status").getAsString());
        assertEquals("accept", out.get("handled").getAsString());
        JsonObject action = out.getAsJsonObject("action");
        assertEquals("接着把被打断的点击做完了", "passed", action.get("status").getAsString());
        assertEquals("ax_click", action.get("interruptedAction").getAsString());
        assertTrue(action.getAsJsonObject("receipt").get("text").getAsString(), action.getAsJsonObject("receipt").get("text").getAsString().startsWith("confirm|true"));
        assertEquals("native", action.get("input").getAsString());
        assertEquals(java.util.Arrays.asList("confirm|true"), awaitReport("confirm|true"));
        JsonObject state = parse(tool.execute(json("action", "status")));
        assertEquals("ready", state.get("status").getAsString());
        assertTrue("弹窗没了，页面又能用了", tool.execute(json("action", "ax_snapshot")).ok);
    }

    @Test public void dismissingTheConfirmMakesThePageSeeFalse() throws Exception {
        interrupted(click(snapshot(), "confirm", "confirm|false"), "confirm");
        ToolResult dismissed = tool.execute(json("action", "dialog_dismiss"));
        assertTrue(dismissed.output, dismissed.ok);
        JsonObject out = parse(dismissed);
        assertEquals("dismiss", out.get("handled").getAsString());
        assertEquals("passed", out.getAsJsonObject("action").get("status").getAsString());
        assertEquals(java.util.Arrays.asList("confirm|false"), awaitReport("confirm|false"));
    }

    @Test public void promptTextReachesThePageAndOnlyItsLengthComesBack() throws Exception {
        JsonObject dialog = interrupted(click(snapshot(), "prompt", "prompt|"), "prompt");
        assertEquals("默认原因", dialog.get("defaultPrompt").getAsString());
        ToolResult accepted = tool.execute(json("action", "dialog_accept", "promptText", "测试原因"));
        assertTrue(accepted.output, accepted.ok);
        JsonObject out = parse(accepted);
        assertEquals(4, out.get("promptLength").getAsInt());
        // 工具自己不回显输入的文字；回执里 #out 的内容是页面自己写上去的（夹具把输入结果写进了页面），另算
        JsonObject echo = out.deepCopy();
        echo.remove("action");
        assertFalse("工具结果里不该有输入的文字：" + echo, echo.toString().contains("测试原因"));
        assertTrue("回执里是页面写的结果", out.getAsJsonObject("action").getAsJsonObject("receipt").get("text").getAsString().endsWith("测试原因"));
        assertEquals(java.util.Arrays.asList("prompt|测试原因"), awaitReport("prompt|测试原因"));
        assertEquals("passed", parse(accepted).getAsJsonObject("action").get("status").getAsString());
    }

    @Test public void handlingADialogThatIsNotThereIsAnError() {
        ToolResult none = tool.execute(json("action", "dialog_accept"));
        assertFalse(none.output, none.ok);
        assertTrue(none.output, none.output.contains("没有待处理的弹窗"));
    }

    @Test public void aLeaveConfirmationStopsTheNavigationAndAcceptingLetsItThrough() throws Exception {
        armLeaveConfirmation();
        BrowserTool navigator = new BrowserTool(manager);
        long start = System.currentTimeMillis();
        ToolResult opened = navigator.execute(json("action", "open", "url", fixtures.url("/plain.html")));
        assertFalse("导航被离开确认挡住，不能报「已打开」：" + opened.output, opened.ok);
        JsonObject out = parse(opened);
        assertEquals(opened.output, "waiting_user", out.get("status").getAsString());
        assertEquals("beforeunload", out.getAsJsonObject("dialog").get("type").getAsString());
        assertEquals("open", out.get("interruptedAction").getAsString());
        assertTrue("不该等到命令超时（20 秒）：" + (System.currentTimeMillis() - start) + "ms", System.currentTimeMillis() - start < 15000);
        ToolResult state = navigator.execute(json("action", "status"));
        assertTrue(state.output, state.ok);
        assertTrue("status 要说页面停在弹窗上：" + state.output, state.output.contains("beforeunload") && state.output.contains("弹窗"));
        ToolResult accepted = tool.execute(json("action", "dialog_accept"));
        assertTrue(accepted.output, accepted.ok);
        assertEquals("handled", parse(accepted).get("status").getAsString());
        String page = awaitUrl(navigator, "/plain.html");
        assertTrue("离开确认点了确定，导航继续——现在应当在 plain.html：" + page, page.contains("/plain.html") && !page.contains("弹窗"));
        JsonObject tree = snapshot();
        assertTrue(tree.get("tree").getAsString(), tree.get("tree").getAsString().contains("plain button"));
        assertFalse(tree.get("tree").getAsString(), tree.get("tree").getAsString().contains("挂上离开确认"));
    }

    @Test public void aLeaveConfirmationCanBeDismissedToStayOnThePage() throws Exception {
        armLeaveConfirmation();
        BrowserTool navigator = new BrowserTool(manager);
        ToolResult opened = navigator.execute(json("action", "open", "url", fixtures.url("/plain.html")));
        assertEquals(opened.output, "waiting_user", parse(opened).get("status").getAsString());
        ToolResult dismissed = tool.execute(json("action", "dialog_dismiss"));
        assertTrue(dismissed.output, dismissed.ok);
        String stayed = navigator.execute(json("action", "status")).output;
        assertTrue("点了取消应当还在原来的页面：" + stayed, stayed.contains("/dialog.html") && !stayed.contains("/plain.html"));
        assertEquals("ready", parse(tool.execute(json("action", "status"))).get("status").getAsString());
        // 页面还在、还能用（真导航走了的话快照里就没有这些按钮了）：再弹一个 alert，处理掉
        interrupted(click(snapshot(), "alert", "alert|"), "alert");
        assertTrue(tool.execute(json("action", "dialog_accept")).ok);
    }

    @Test public void withTheAcceptPolicyTheDialogIsHandledForTheUserAndTheClickJustPasses() throws Exception {
        manager.shutdown();
        BrowserConfig config = chrome.config();
        config.dialogPolicy = "accept";
        manager = new BrowserManager(config);
        tool = new BrowserActionTool(manager, new Workspace(workspaceDir.toString()));
        assertTrue(new BrowserTool(manager).execute(json("action", "open", "url", fixtures.url("/dialog.html"))).ok);
        ToolResult clicked = click(snapshot(), "confirm", "confirm|true");
        assertTrue(clicked.output, clicked.ok);
        JsonObject receipt = parse(clicked);
        assertEquals("passed", receipt.get("status").getAsString());
        assertNotNull("替用户处理过的弹窗要带在结果里：" + clicked.output, receipt.get("dialogsHandled"));
        JsonArray handled = receipt.getAsJsonArray("dialogsHandled");
        assertEquals(1, handled.size());
        assertEquals("confirm", handled.get(0).getAsJsonObject().get("type").getAsString());
        assertEquals("accept", handled.get(0).getAsJsonObject().get("handled").getAsString());
        assertEquals(java.util.Arrays.asList("confirm|true"), awaitReport("confirm|true"));
    }

    @Test public void withTheDismissPolicyThePageSeesACancel() throws Exception {
        manager.shutdown();
        BrowserConfig config = chrome.config();
        config.dialogPolicy = "dismiss";
        manager = new BrowserManager(config);
        tool = new BrowserActionTool(manager, new Workspace(workspaceDir.toString()));
        assertTrue(new BrowserTool(manager).execute(json("action", "open", "url", fixtures.url("/dialog.html"))).ok);
        ToolResult clicked = click(snapshot(), "confirm", "confirm|false");
        assertTrue(clicked.output, clicked.ok);
        assertNotNull("替用户处理过的弹窗要带在结果里：" + clicked.output, parse(clicked).get("dialogsHandled"));
        assertEquals("dismiss", parse(clicked).getAsJsonArray("dialogsHandled").get(0).getAsJsonObject().get("handled").getAsString());
        assertEquals(java.util.Arrays.asList("confirm|false"), awaitReport("confirm|false"));
    }
}
