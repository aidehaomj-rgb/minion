package com.minion.core.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.tools.CronTool;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

import static com.minion.core.agent.AutomationGrants.DATABASE;
import static com.minion.core.agent.AutomationGrants.DELIVER;
import static com.minion.core.agent.AutomationGrants.cardText;
import static com.minion.core.agent.AutomationGrants.confirmWith;
import static com.minion.core.agent.AutomationGrants.covers;
import static com.minion.core.agent.AutomationGrants.describe;
import static com.minion.core.agent.AutomationGrants.label;
import static com.minion.core.agent.AutomationGrants.problem;
import static org.junit.Assert.*;

/**
 * 内网浏览器方案 BR18 / P3-4：计划任务的浏览器扩展授权。browser.read 只放行「看」的动作（打开、快照、导出表格、取下载），
 * browser.write 才放行点击 / 输入 / 上传；存档案、存流程、人工接管这些永远不因为授权放行。
 * 授权只能由用户在工作台上点出来；浏览器授权管不到数据库，别的授权也管不到浏览器。
 *
 * <p>授权的名字在这里写成字面量、期望的范围也写成本地的清单：这份测试在旧代码上也要编译得过，才知道旧代码是「没有这回事」。
 */
public class BrowserAutomationGrantTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private Path root;

    @Before public void directories() throws Exception {
        root = tmp.newFolder("project").toPath();
    }

    private static final String BROWSER_READ = "browser.read", BROWSER_WRITE = "browser.write";
    private static final List<String> READ = Collections.singletonList(BROWSER_READ);
    private static final List<String> WRITE = Arrays.asList(BROWSER_READ, BROWSER_WRITE);

    private static JsonObject args(String json) { return JsonParser.parseString(json).getAsJsonObject(); }

    private static JsonObject action(String action) { return args("{\"action\":\"" + action + "\"}"); }

    /** 名字像浏览器工具的替身：执行了就记一笔 */
    private static Tool standIn(final String name, final List<String> ran) {
        return new Tool() {
            @Override public String name() { return name; }
            @Override public String description() { return "test"; }
            @Override public JsonObject schema() { return new JsonObject(); }
            /** 除了看快照，别的都算高危：确认门对低危工具本来就不问，这里要的是「会问」的那种调用 */
            @Override public boolean isHighRisk(JsonObject args) {
                return !(args.has("action") && "ax_snapshot".equals(args.get("action").getAsString()));
            }
            @Override public ToolResult execute(JsonObject args) {
                ran.add(name + "." + (args.has("action") ? args.get("action").getAsString() : ""));
                return ToolResult.success("ok");
            }
        };
    }

    private LocalJobs ledger() throws Exception {
        return new LocalJobs(new Workspace(root.toString()), root.resolve(".minion").resolve("reliability").resolve("s1"),
                new GrantSeal(root.getParent().resolve("keys").resolve("automation.key")));
    }

    // ---------- 范围 ----------

    private static final String[] LOOKING = {"open", "back", "refresh", "status", "snapshot", "ax_snapshot", "ax_find", "table", "table_export",
            "links", "extract_content", "read_all", "help", "network_idle", "wait", "wait_selector", "wait_text", "wait_url", "wait_gone", "download_setup", "download_status",
            "download_wait", "tabs", "new_tab", "switch_tab", "scroll", "scroll_into_view", "text",
            "site_list", "site_get", "flow_list", "flow_get", "ensure_login", "manual_takeover"};
    private static final String[] TOUCHING = {"click", "ax_click", "type", "select", "select_option", "check", "uncheck", "clear",
            "press_key", "upload", "hover", "paginate", "close_tab", "dialog_accept", "dialog_dismiss"};
    /** 流程本身不算写：只读的作业也能跑，写动作那一步由执行器逐步再判 */
    private static final String FLOW = "flow_run";

    @Test public void theReadGrantCoversLooking_NotTouching() {
        for (String look : LOOKING)
            assertTrue("browser.read 该放行：" + look, covers(READ, null, root, "BrowserAction", action(look)));
        assertTrue("Browser 工具的四个动作都是看", covers(READ, null, root, "Browser", action("open"))
                && covers(READ, null, root, "Browser", action("back")) && covers(READ, null, root, "Browser", action("refresh"))
                && covers(READ, null, root, "Browser", action("status")));
        assertTrue("截图是看", covers(READ, null, root, "BrowserScreenshot", action("screenshot")));
        assertTrue("BrowserScreenshot 的任何动作都是看", covers(READ, null, root, "BrowserScreenshot", args("{\"path\":\"a.png\"}")));

        for (String touch : TOUCHING)
            assertFalse("browser.read 不放行：" + touch, covers(READ, null, root, "BrowserAction", action(touch)));
    }

    @Test public void nothingThatNeedsAHumanIsEverCovered() {
        String[] human = {"site_save", "flow_save", "resume", "form"};
        for (String mine : human) {
            assertFalse("browser.read：" + mine, covers(READ, null, root, "BrowserAction", action(mine)));
            assertFalse("browser.write 也不放行：" + mine, covers(WRITE, null, root, "BrowserAction", action(mine)));
        }
        assertFalse("执行任意脚本的工具不在授权里", covers(WRITE, null, root, "BrowserEval", action("eval")));
        assertFalse("调试工具不在授权里", covers(WRITE, null, root, "BrowserDebug", action("network")));
        assertFalse("批量作业不在授权里", covers(WRITE, null, root, "BrowserBatch", action("start")));
        assertFalse("没带 action 的调用（危险点击的确认卡就是这样）不因为授权放行", covers(WRITE, null, root, "BrowserAction", new JsonObject()));
        assertFalse("不认识的动作不放行：以后新加的动作要明确写进清单", covers(WRITE, null, root, "BrowserAction", action("something_new")));
        assertTrue("动作名大小写、首尾空格不影响判断", covers(READ, null, root, "BrowserAction", args("{\"action\":\"  AX_Snapshot \"}")));
        assertTrue("大写的工具动作名也认", covers(WRITE, null, root, "BrowserAction", action("CLICK")));
    }

    @Test public void theWriteGrantAddsClicksTypingAndUploads() {
        for (String touch : TOUCHING)
            assertTrue("browser.write 该放行：" + touch, covers(WRITE, null, root, "BrowserAction", action(touch)));
        for (String look : LOOKING)
            assertTrue("write 包含 read 的全部：" + look, covers(WRITE, null, root, "BrowserAction", action(look)));
        assertTrue("流程两种授权都能跑：流程里写动作的那一步由执行器逐步再判（见 BrowserAutomationGrantLoopTest）",
                covers(READ, null, root, "BrowserAction", action(FLOW)) && covers(WRITE, null, root, "BrowserAction", action(FLOW)));
    }

    @Test public void browserGrantsCoverNothingElse_andNothingElseCoversTheBrowser() {
        assertFalse("浏览器授权管不到数据库", covers(WRITE, null, root, "Database", action("query")));
        assertFalse("浏览器授权管不到交付目录", covers(WRITE, null, root, "Document", args("{\"outputPath\":\"deliver/日报.md\"}")));
        assertFalse("数据库授权管不到浏览器", covers(Collections.singletonList(DATABASE), null, root, "BrowserAction", action("click")));
        assertFalse("交付目录授权管不到浏览器", covers(Collections.singletonList(DELIVER), root, null, "Browser", action("open")));
        assertFalse("什么授权都没有：浏览器一律不放行", covers(Collections.<String>emptyList(), null, root, "BrowserAction", action("status")));
        assertFalse(covers(null, null, root, "Browser", action("open")));
        assertFalse("参数不是对象：不放行", covers(WRITE, null, root, "BrowserAction", null));
    }

    // ---------- 记录的检查 ----------

    @Test public void writeNeedsRead_andBothAreKnownGrants() {
        assertTrue(AutomationGrants.SUPPORTED.contains(BROWSER_READ));
        assertTrue(AutomationGrants.SUPPORTED.contains(BROWSER_WRITE));
        assertEquals("以前的三个还在", Arrays.asList(DATABASE, AutomationGrants.SEARCH, DELIVER),
                AutomationGrants.SUPPORTED.subList(0, 3));
        assertNull(problem(READ, ""));
        assertNull(problem(WRITE, ""));
        assertTrue(problem(Collections.singletonList(BROWSER_WRITE), "").contains("同时"));
        assertEquals("浏览器只读（打开页面、看快照和表格、取回文件）", label(BROWSER_READ));
        assertEquals("浏览器操作（点击、输入、上传）", label(BROWSER_WRITE));
        assertEquals("浏览器只读（打开页面、看快照和表格、取回文件）、浏览器操作（点击、输入、上传）", describe(WRITE));
    }

    /** 授权的名字跟着计划任务的指令一起交给模型：里面不能有「导出」「下载」这类字样，否则只是看看的浏览器任务会被完成契约
     *  （{@link CompletionContract} 按指令里的字样判断）当成要改东西的任务，每一轮都去远程核验 */
    @Test public void theGrantNamesDoNotTurnAReadJobIntoAMutationTask() {
        String note = "\n[自动化授权] 用户已授权本任务使用：", tail = "。授权只对本回合有效。";
        String run = "运行站点流程 oa-leave month=上一个自然月";
        for (String grant : new String[] {BROWSER_READ, BROWSER_WRITE}) {
            CompletionContract bare = CompletionContract.from(run, null);
            CompletionContract withNote = CompletionContract.from(run + note + label(grant) + tail, null);
            assertEquals("带上授权说明不改变这一轮的契约（要不要改东西）：" + grant, bare.mutation, withNote.mutation);
            assertEquals("也不改变它算不算要动手的任务：" + grant, bare.action, withNote.action);
        }
        assertFalse("只是看看的任务，带上只读授权的说明仍然不算要改东西",
                CompletionContract.from("打开请假台账的页面看一眼，汇报有没有要补的记录" + note + describe(WRITE) + tail, null).mutation);
        assertTrue("对照：指令自己写了导出，才算要改东西的任务", CompletionContract.from("导出请假台账", null).mutation);
    }

    @Test public void theModelCannotGiveItselfBrowserAccess() throws Exception {
        LocalJobs jobs = ledger();
        CronTool cron = new CronTool(jobs);
        for (String grant : new String[] {BROWSER_READ, BROWSER_WRITE}) {
            ToolResult refused = cron.execute(args("{\"action\":\"add\",\"prompt\":\"每天导一份请假台账\",\"cron\":\"0 8 * * *\",\"grants\":[\"" + grant + "\"]}"));
            assertFalse(refused.ok);
            assertTrue(refused.output, refused.output.contains("浏览器") && refused.output.contains("只能由用户"));
        }
        assertTrue("被拒的登记不留痕迹", jobs.snapshot().isEmpty());

        LocalJobs.Job form = new LocalJobs.Job();
        form.title = "请假台账"; form.kind = "cron"; form.cron = "0 8 * * *"; form.prompt = "运行站点流程 oa-leave-export month=上一个自然月";
        form.grants = new ArrayList<String>(WRITE);
        try { jobs.saveJob(null, form, "model-a"); fail("没人确认过就不能带着浏览器授权保存"); }
        catch (IllegalArgumentException expected) { assertTrue(expected.getMessage(), expected.getMessage().contains("只能由用户")); }
        assertNull("表单本身没问题", jobs.problemWith(null, form));

        // 浏览器工具不在「只读工具」清单里：授权才是放开浏览器的那一个开关，工具清单不用（也不能）把它们勾进去
        LocalJobs.Job withTools = new LocalJobs.Job();
        withTools.title = "t"; withTools.kind = "cron"; withTools.cron = "0 8 * * *"; withTools.prompt = "p";
        withTools.allowedTools = new ArrayList<String>(Arrays.asList("Read", "BrowserAction"));
        withTools.grants = new ArrayList<String>(WRITE);
        String problem = jobs.problemWith(null, withTools);
        assertTrue("浏览器工具写进只读工具清单：不认——" + problem, problem != null && problem.contains("只读工具"));
    }

    // ---------- 两道闸 ----------

    @Test public void theGuardLetsAScheduledTurnLookWithRead_andTouchOnlyWithWrite() throws Exception {
        List<String> ran = new ArrayList<String>();
        Tool action = standIn("BrowserAction", ran), browser = standIn("Browser", ran);
        ToolExecutionGuard guard = new ToolExecutionGuard(new Workspace(root.toString()), false);
        guard.scheduledReadOnly(new HashSet<String>(Arrays.asList("Read", "Browser", "BrowserAction")));
        assertFalse("没有授权：计划任务回合里连打开都不行", guard.execute(browser, action("open")).ok);
        assertTrue(ran.isEmpty());

        guard.scheduledGrant(READ, null, root);
        assertTrue(guard.execute(browser, action("open")).ok);
        assertTrue(guard.execute(action, action("ax_snapshot")).ok);
        ToolResult click = guard.execute(action, action("click"));
        assertFalse(click.ok);
        assertTrue(click.output, click.output.contains("计划任务不允许此工具动作"));
        assertEquals("被拦的点击没有执行", Arrays.asList("Browser.open", "BrowserAction.ax_snapshot"), ran);

        guard.scheduledGrant(WRITE, null, root);
        assertTrue(guard.execute(action, action("click")).ok);
        ToolResult save = guard.execute(action, action("flow_save"));
        assertFalse(save.ok);
        assertEquals("存流程没有执行", Arrays.asList("Browser.open", "BrowserAction.ax_snapshot", "BrowserAction.click"), ran);
    }

    /** 问了也没人答（无人值守的那种门）：记录问过什么，一律拒绝 */
    private static class NobodyThere implements ConfirmUi {
        final List<String> asked = new ArrayList<String>();
        @Override public Decision ask(String message) { asked.add(message); return Decision.REJECT; }
    }

    /** 危险点击的确认卡长什么样（{@code BrowserDanger.card}）：工具名 BrowserAction、参数是空的、高危 */
    private static Tool dangerousClickCard() {
        return new Tool() {
            @Override public String name() { return "BrowserAction"; }
            @Override public String description() { return "浏览器操作确认（只用于确认）"; }
            @Override public JsonObject schema() { return new JsonObject(); }
            @Override public boolean isHighRisk(JsonObject args) { return true; }
            @Override public ToolResult execute(JsonObject args) { throw new IllegalStateException("只用于确认"); }
        };
    }

    @Test public void theGateStopsAskingOnlyForCallsInsideTheGrant_neverForADangerousClickCard() throws Exception {
        NobodyThere ui = new NobodyThere();
        ConfirmGate gate = new ConfirmGate(Config.load(tmp.newFolder("cfg").toPath()), ui);
        Tool action = standIn("BrowserAction", new ArrayList<String>());
        JsonObject click = args("{\"action\":\"click\",\"selector\":\"#query\",\"expectedVersion\":\"v1\"}");
        assertFalse("没有授权：问了也没人答，拒绝", gate.check(action, click));
        assertEquals(1, ui.asked.size());

        gate.setScheduledGrant((name, args) -> covers(READ, null, root, name, args));
        assertTrue("读动作在授权里：不再惊动用户", gate.check(action, action("ax_snapshot")));
        assertFalse("读授权不管点击：照旧要问", gate.check(action, click));
        assertEquals(2, ui.asked.size());

        gate.setScheduledGrant((name, args) -> covers(WRITE, null, root, name, args));
        assertTrue("写授权里的点击不问", gate.check(action, click));
        // 危险点击的确认卡：授权范围里没有「空动作」，压不过它——要人点头的还是要人
        assertFalse("危险点击仍然要人点头：没人答就是拒绝", gate.check(dangerousClickCard(), new JsonObject()));
        assertEquals("问过危险点击这一张", 3, ui.asked.size());

        JsonArray deny = new JsonArray();
        JsonObject rule = new JsonObject();
        rule.addProperty("behavior", "deny");
        rule.addProperty("tool", "BrowserAction");
        deny.add(rule);
        gate.applySessionPermissionUpdates(deny);
        assertFalse("deny 规则压过授权", gate.check(action, click));
        assertEquals("deny 不问", 3, ui.asked.size());
    }

    // ---------- 创建期：一张清单卡 ----------

    /** 记下确认门问了什么；决定由测试给 */
    private static class RecordingUi implements ConfirmUi {
        final List<String> asked = new ArrayList<String>();
        volatile Decision answer = Decision.APPROVE;
        @Override public Decision ask(String message) { asked.add(message); return answer; }
    }

    private int configs;

    private ConfirmGate gate(ConfirmUi ui) throws Exception {
        return new ConfirmGate(Config.load(tmp.newFolder("cfg-" + configs++).toPath()), ui);
    }

    @Test public void theGrantCardSaysWhatUnattendedMeans() throws Exception {
        RecordingUi ui = new RecordingUi();
        assertTrue(confirmWith(gate(ui), "每日请假台账", WRITE, ""));
        assertEquals("只问这一张卡", 1, ui.asked.size());
        String card = ui.asked.get(0);
        assertTrue(card, card.contains("自动化「每日请假台账」扩展授权：浏览器只读"));
        assertTrue("说清无人值守", card.contains("无人值守"));
        assertTrue("说清不替用户启动 Chrome（附着模式）", card.contains("不替你启动"));
        assertTrue("说清登录 / 验证码 / 结果不确定会停下来等人、这一轮按失败记",
                card.contains("碰到登录、验证码或者结果不确定，浏览器会停下来等你处理，这一轮同样按失败记"));
        assertTrue("说清危险点击：命中危险字样的点击没有你点头不执行", card.contains("命中危险字样的点击没有你点头不执行"));
        assertTrue("说清导出和下载会落文件", card.contains("写进工作区"));
        assertTrue("写授权的卡要说点击输入上传不再逐次确认", card.contains("点击、输入、上传不再逐次确认"));
        String readCard = cardText("t", READ, "");
        assertTrue(readCard, readCard.contains("不替你启动") && readCard.contains("写进工作区"));
        assertFalse("只读的卡不说操作：" + readCard, readCard.contains("点击、输入、上传不再逐次确认"));
    }

    @Test public void aDenyRuleOnTheBrowserToolBlocksTheGrantWithoutAsking() throws Exception {
        // 操作授权拿 BrowserAction 去查策略，只读授权拿 Browser 去查：拒了哪一个，含它的授权就给不了；直接拒，不弹卡
        RecordingUi ui = new RecordingUi();
        ConfirmGate gate = gate(ui);
        JsonArray deny = new JsonArray();
        JsonObject rule = new JsonObject();
        rule.addProperty("behavior", "deny");
        rule.addProperty("tool", "BrowserAction");
        deny.add(rule);
        gate.applySessionPermissionUpdates(deny);
        assertFalse("项目 / 本对话拒了 BrowserAction：浏览器操作的授权给不了", confirmWith(gate, "每日请假台账", WRITE, ""));
        assertTrue("直接拒，不弹卡", ui.asked.isEmpty());

        RecordingUi other = new RecordingUi();
        ConfirmGate gate2 = gate(other);
        JsonArray denyBrowser = new JsonArray();
        JsonObject rule2 = new JsonObject();
        rule2.addProperty("behavior", "deny");
        rule2.addProperty("tool", "Browser");
        denyBrowser.add(rule2);
        gate2.applySessionPermissionUpdates(denyBrowser);
        assertFalse("拒了 Browser：浏览器只读的授权给不了", confirmWith(gate2, "每日请假台账", READ, ""));
        assertTrue(other.asked.isEmpty());

        RecordingUi no = new RecordingUi();
        no.answer = ConfirmUi.Decision.REJECT;
        assertFalse("用户在卡上点了拒绝：不给", confirmWith(gate(no), "每日请假台账", WRITE, ""));
        assertEquals(1, no.asked.size());
    }
}
