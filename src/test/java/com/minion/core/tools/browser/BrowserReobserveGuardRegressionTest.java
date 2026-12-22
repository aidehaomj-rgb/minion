package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.AgentLoop;
import com.minion.core.agent.AgentUi;
import com.minion.core.agent.P0LedgerToolRun;
import com.minion.core.agent.Session;
import com.minion.core.agent.SystemPromptBuilder;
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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.Assert.*;

/**
 * P1-2 回归（2026-12-22 审查返工）：{@code reobserve=true} 重观察换绑之后的那一次动作，和第一次执行走同一条受控路径——
 * 挂起弹窗检查、自动动作闸口、跨页签 / 观察代数守卫、站点写锁、危险点击确认、下载动作跟踪，审计记的是实际执行的那一份参数。
 *
 * <p>路径和 P1-1 的回归一样（生产装配的 ToolExecutor → BrowserActionTool → … → 账本）。浏览器是无头真实 Chrome，
 * 会话是 {@link ProbingSession}（真实会话的子类，只多记几样测试要看的）；页面是 {@code closed-loop-rework.html}：
 * {@code window.replace(id)} 把节点换成一个同角色同名的新节点，旧 ref / 快照版本从此过期，重观察会落到新 ref 上。
 * 没装 Chrome 的机器上整类跳过。只访问本机回环。</p>
 */
public class BrowserReobserveGuardRegressionTest {
    private static final Pattern REF_LINE = Pattern.compile("^\\s*\\[((?:f\\d+:)?e\\d+)\\] (\\w+) \"([^\"]*)\"");
    private static final String PAGE = "/closed-loop-rework.html";

    private static BrowserFixtureServer fixtures;
    private static RealChrome chrome;

    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private Path workspaceDir;
    private Path auditFile;
    private ProbingSession session;
    private BrowserManager manager;
    private BrowserTool browser;
    private BrowserActionTool tool;
    private Workspace workspace;
    private final List<AgentLoop> loops = new ArrayList<AgentLoop>();
    private FakeConfirmUi confirmUi;
    private int pagesOpened;

    @BeforeClass public static void start() throws Exception {
        fixtures = BrowserFixtureServer.start();
        chrome = RealChrome.start();
    }

    @AfterClass public static void stop() throws Exception {
        if (chrome != null) chrome.close();
        if (fixtures != null) fixtures.stop();
    }

    /** 一次快照里要用的两样：目标的 ref 和这份快照的版本 */
    private static final class Binding {
        final String ref, version;
        Binding(String ref, String version) { this.ref = ref; this.version = version; }
    }

    /**
     * 真实 Chrome 的会话，只多记几样测试要看的：每次下载动作票据是什么时候记的、每次引用动作是什么时候进到
     * {@code accessibilityAction} 的、重观察是什么时候做完的。动作流程本身一行没改
     */
    private static final class ProbingSession extends BrowserSession {
        /** 每一次下载动作票据：{记下的时刻（nanoTime）, 动作名} */
        final List<Object[]> downloadNotes = new ArrayList<Object[]>();
        /** 每次引用动作进到 accessibilityAction 的时刻（被写前预检拒掉的那一次也算） */
        final List<Long> refActions = new ArrayList<Long>();
        volatile long reobserveDoneAt;
        /** 重观察做完之后、换绑的那一次动作发出去之前要做的事（测试往页面上弹一个对话框） */
        volatile Runnable afterReobserve;
        ProbingSession(ChromeLauncher launcher, CdpClient client) { super(launcher, client); }
        @Override public synchronized void noteDownloadAction(String kind, String targetId) {
            downloadNotes.add(new Object[]{System.nanoTime(), kind});
            super.noteDownloadAction(kind, targetId);
        }
        @Override public synchronized JsonObject accessibilityAction(String action, JsonObject args) throws IOException {
            refActions.add(System.nanoTime());
            return super.accessibilityAction(action, args);
        }
        @Override synchronized JsonObject reobserveRef(String ref) throws IOException {
            JsonObject out = super.reobserveRef(ref);
            reobserveDoneAt = System.nanoTime();
            Runnable hook = afterReobserve;
            if (hook != null) hook.run();
            return out;
        }
        long lastRefAction() { return refActions.isEmpty() ? 0L : refActions.get(refActions.size() - 1); }
    }

    @Before public void openReworkPage() throws Exception {
        workspaceDir = Files.createTempDirectory("minion-reobserve-ws");
        auditFile = tmp.getRoot().toPath().resolve("audit").resolve("audit.jsonl");
        session = new ProbingSession(new ChromeLauncher(chrome.path, chrome.port, chrome.profile, true, 20000, true), new CdpClient(10000, 20000));
        session.setDialogPolicy("ask");
        manager = BrowserManager.ofSession(session);
        manager.bindAudit(new BrowserAudit(auditFile));
        workspace = new Workspace(workspaceDir.toString());
        browser = new BrowserTool(manager);
        wire(new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        assertTrue(openPage().output, openPage().ok);
    }

    /** 按生产装配的样子把工具挂到一个 AgentLoop 上：确认卡换成给定的替身（记下问过什么、按给定回答） */
    private void wire(FakeConfirmUi confirm) {
        confirmUi = confirm;
        ConfirmGate gate = new ConfirmGate(Config.load(tmp.getRoot().toPath()), confirmUi).forSession("sess-reobserve");
        tool = new BrowserActionTool(manager, workspace, null, gate);
        ToolRegistry registry = new ToolRegistry();
        registry.register(tool);
        loop = new AgentLoop(new FakeLlmClient(), registry, new SystemPromptBuilder(null), gate,
                new AgentUi() { }, null, workspace, Session.create(workspace.workDir(), "fake"));
        loops.add(loop);
    }

    @After public void closeEverything() throws Exception {
        for (AgentLoop l : loops) try { l.shutdown(); } catch (RuntimeException ignored) { }
        if (session != null) session.close();
        if (workspaceDir != null) try (Stream<Path> walk = Files.walk(workspaceDir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) { } });
        }
    }

    // ==================== 辅助 ====================

    /** 每次打开带一个新的 tag：页面回传按 tag 区分是哪一次加载 */
    private ToolResult openPage() {
        return browser.execute(json("action", "open", "url", fixtures.url(PAGE + "?tag=g" + (++pagesOpened))));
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

    private AgentLoop loop;

    private ToolResult run(String callId, JsonObject args) throws Exception {
        return P0LedgerToolRun.run(loop, callId, "BrowserAction", args);
    }

    private String evalString(String expression) throws IOException {
        return JsonParser.parseString(session.evaluate(expression)).getAsString();
    }

    /** 取一份快照，找到某个角色 + 名字的控件 */
    private Binding observe(String role, String name) {
        ToolResult snap = tool.execute(json("action", "ax_snapshot"));
        assertTrue(snap.output, snap.ok);
        JsonObject out = new JsonParser().parseString(snap.output).getAsJsonObject();
        for (String line : text(out, "tree").split("\n")) {
            Matcher m = REF_LINE.matcher(line);
            if (m.find() && role.equals(m.group(2)) && name.equals(m.group(3)))
                return new Binding(m.group(1), text(out, "snapshotVersion"));
        }
        throw new AssertionError("快照里找不到 " + role + "「" + name + "」:\n" + text(out, "tree"));
    }

    /** 把节点换成一个一样的新节点：之前取的 ref / 快照版本从此过期 */
    private void replace(String id) throws IOException { replace(id, null); }

    /** 同上，并把看得见的内容换成 words（角色、名字不变） */
    private void replace(String id, String innerHtml) throws IOException {
        String call = innerHtml == null ? "window.replace('" + id + "')" : "window.replace('" + id + "','" + innerHtml + "')";
        assertTrue("页面没有换掉 #" + id, JsonParser.parseString(session.evaluate(call)).getAsBoolean());
    }

    private JsonObject typeInto(Binding binding, String value, boolean reobserve) {
        JsonObject a = json("action", "type", "ref", "@" + binding.ref, "expectedVersion", binding.version, "value", value);
        if (reobserve) a.addProperty("reobserve", true);
        return a;
    }

    private String nameValue() throws IOException { return evalString("document.getElementById('name').value"); }
    private String statusText() throws IOException { return evalString("document.getElementById('status').textContent"); }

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

    /** 「{…}\n[closedLoop] {…}」里前面的那一段 JSON（被挡下时带回的结构化回执） */
    private static JsonObject leadingJson(ToolResult r) {
        String s = r.output == null ? "" : r.output.trim();
        int idx = s.indexOf("\n[closedLoop] ");
        String head = idx >= 0 ? s.substring(0, idx) : s;
        assertTrue("要带回结构化的回执，不是一句异常文字: " + r.output, head.trim().startsWith("{"));
        return new JsonParser().parseString(head).getAsJsonObject();
    }

    private JsonObject lastAuditLine() throws IOException {
        assertTrue("审计文件还没有记录", Files.isRegularFile(auditFile));
        List<String> lines = Files.readAllLines(auditFile, StandardCharsets.UTF_8);
        assertFalse("审计文件是空的", lines.isEmpty());
        return new JsonParser().parseString(lines.get(lines.size() - 1)).getAsJsonObject();
    }

    private static String site() { return SiteLockManager.site(fixtures.url(PAGE)); }

    /** 另一个会话（别的线程）拿着这个站点的写锁，直到 release；拿上了 held 数到 0 */
    private static Thread anotherSessionHoldsTheSiteLock(final SiteLockManager locks, final CountDownLatch held, final CountDownLatch release) {
        Thread other = new Thread(() -> {
            try {
                locks.run(site(), 20000, () -> {
                    held.countDown();
                    try { release.await(); } catch (InterruptedException e) { throw new IOException(e); }
                    return "done";
                });
            } catch (IOException e) { throw new AssertionError("拿锁的那一个出错了", e); }
        }, "test-reobserve-site-lock-holder");
        other.setDaemon(true);
        other.start();
        return other;
    }

    // ==================== a. 站点写锁 ====================

    @Test public void aReobservedWriteDoesNotRunWhileAnotherSessionHoldsTheSiteLock() throws Exception {
        Binding before = observe("textbox", "姓名");
        replace("name");
        final SiteLockManager locks = SiteLockManager.create();
        session.setSiteLock(locks, 500);
        assertFalse("第一次尝试之前站点锁是空的", locks.held(site()));
        final CountDownLatch held = new CountDownLatch(1), release = new CountDownLatch(1);
        final Thread[] holder = new Thread[1];
        // 第一次尝试（观察过期，被拒）之后、换绑的那一次动作发出去之前：另一个会话拿到了这个站点的写锁
        session.afterReobserve = () -> {
            holder[0] = anotherSessionHoldsTheSiteLock(locks, held, release);
            try { assertTrue("另一个会话没拿上锁", held.await(10, TimeUnit.SECONDS)); }
            catch (InterruptedException e) { throw new RuntimeException(e); }
        };
        try {
            ToolResult r = run("call-lock-held", typeInto(before, "绕锁写入", true));
            assertFalse("另一个会话正拿着同站点的写锁，重观察换绑后的那一次不能直接写: " + r.output, r.ok);
            assertTrue(r.output, r.output.contains("另一个会话正在操作"));
            assertTrue("等不到锁 = 动作没发出，写前证据要在源头带: " + r.output, r.noSideEffect);
            assertEquals("not_sent", text(closedLoopOf(r), "readback"));
            assertEquals("页面没被写", "", nameValue());
        } finally {
            session.afterReobserve = null;
            release.countDown();
            if (holder[0] != null) holder[0].join(10000);
        }
    }

    @Test public void aReobservedWriteRunsOnlyAfterTheOtherSessionReleasesTheSiteLock() throws Exception {
        Binding before = observe("textbox", "姓名");
        replace("name");
        final SiteLockManager locks = SiteLockManager.create();
        session.setSiteLock(locks, 15000);
        assertFalse("第一次尝试之前站点锁是空的", locks.held(site()));
        final CountDownLatch held = new CountDownLatch(1), release = new CountDownLatch(1);
        final boolean[] queued = {false};
        final long[] releasedAt = {0L};
        session.afterReobserve = () -> {
            Thread other = new Thread(() -> {
                try {
                    locks.run(site(), 20000, () -> {
                        held.countDown();
                        // 等到有人在站点锁上排队，再放开
                        long end = System.currentTimeMillis() + 8000;
                        while (locks.queued(site()) < 1 && System.currentTimeMillis() < end) LockSupport.parkNanos(20_000_000L);
                        queued[0] = locks.queued(site()) >= 1;
                        releasedAt[0] = System.nanoTime();
                        release.countDown();
                        return "done";
                    });
                } catch (IOException e) { throw new AssertionError("拿锁的那一个出错了", e); }
            }, "test-reobserve-site-lock-holder");
            other.setDaemon(true);
            other.start();
            try { assertTrue("另一个会话没拿上锁", held.await(10, TimeUnit.SECONDS)); }
            catch (InterruptedException e) { throw new RuntimeException(e); }
        };
        try {
            ToolResult r = run("call-lock-queued", typeInto(before, "排队后写入", true));
            assertTrue(r.output, r.ok);
            assertEquals("排队后写入", nameValue());
            assertTrue("换绑后的那一次要在站点锁上排队，等另一个会话放开", queued[0]);
            assertTrue("换绑后的那一次写在另一个会话放开站点锁之后才发出", session.lastRefAction() >= releasedAt[0]);
        } finally {
            session.afterReobserve = null;
            release.countDown();
        }
    }

    // ==================== b. 挂起弹窗 ====================

    /** 往页面上弹一个 confirm（页面自己的按钮，不是从测试里伪造的事件），等到会话看得到它挂着 */
    private void pageOpensADialog() {
        try {
            session.evaluate("setTimeout(function(){document.getElementById('confirm').click();},0)");
            long end = System.currentTimeMillis() + 5000;
            while (session.pendingDialog() == null && System.currentTimeMillis() < end) LockSupport.parkNanos(20_000_000L);
            assertNotNull("页面没有弹出 confirm", session.pendingDialog());
        } catch (IOException e) { throw new RuntimeException(e); }
    }

    @Test public void bAPendingDialogBlocksTheReboundWriteTheSameWayAsTheFirstAttempt() throws Exception {
        Binding before = observe("textbox", "姓名");
        replace("name");
        // 重观察做完、换绑的那一次动作还没发：这时候页面上弹出了对话框
        session.afterReobserve = this::pageOpensADialog;
        try {
            ToolResult r = run("call-dialog", typeInto(before, "弹窗时写入", true));
            assertFalse(r.output, r.ok);
            assertTrue("页面停在弹窗上 = 写前预检拒绝，动作没发出: " + r.output, r.noSideEffect);
            JsonObject refusal = leadingJson(r);
            assertEquals("和第一次执行被弹窗挡下时带回的是同一种回执: " + refusal, "waiting_user", text(refusal, "status"));
            assertEquals("confirm", text(refusal.getAsJsonObject("dialog"), "type"));
            assertEquals("换绑后的那一次没走到动作里（只有被拒的第一次进过 accessibilityAction）", 1, session.refActions.size());
            assertEquals("not_sent", text(closedLoopOf(r), "readback"));
        } finally {
            session.afterReobserve = null;
            tool.execute(json("action", "dialog_dismiss"));
        }
        // 弹窗处理掉了才读得到页面：换绑后的那一次确实没写
        assertEquals("页面没被写", "", nameValue());
        // 弹窗处理掉之后页面照常能写
        Binding fresh = observe("textbox", "姓名");
        assertTrue(run("call-after-dialog", typeInto(fresh, "弹窗之后写入", false)).ok);
        assertEquals("弹窗之后写入", nameValue());
    }

    // ==================== c. 审计 ====================

    @Test public void cAuditRecordsTheReboundRefAndTheArgsThatActuallyRan() throws Exception {
        Binding before = observe("textbox", "姓名");
        replace("name");
        // 页面前面多了一个控件：换上来的「姓名」在新快照里的编号跟着往后挪（同一个位置上的新节点编号不变，看不出换绑）
        assertTrue("页面没有插入额外的控件", JsonParser.parseString(session.evaluate("window.insertExtra()")).getAsBoolean());
        ToolResult r = run("call-audit", typeInto(before, "审计写入", true));
        assertTrue(r.output, r.ok);
        JsonObject receipt = new JsonParser().parseString(r.output).getAsJsonObject();
        assertTrue("这一笔是重观察之后执行的: " + receipt, receipt.getAsJsonObject("closedLoop").get("reobserved").getAsBoolean());
        String rebound = text(receipt, "reobservedTarget");
        assertNotEquals("重观察要落到换上来的新节点上（新 ref）: " + receipt, before.ref, rebound);
        assertEquals("审计写入", nameValue());

        JsonObject line = lastAuditLine();
        JsonObject args = line.getAsJsonObject("args");
        assertEquals("审计记的要是实际执行的新 ref（照模型给的写法）", "@" + rebound, text(args, "ref"));
        assertTrue("带重观察标记", args.get("reobserved").getAsBoolean());
        assertTrue("模型给过的 reobserve=true 也留着", args.get("reobserve").getAsBoolean());
        assertEquals("type", text(line, "action"));
        assertTrue(line.get("ok").getAsBoolean());
    }

    // ==================== d. 危险点击确认、下载动作跟踪 ====================

    @Test public void dADangerousButtonReachedByReobservationIsConfirmedLikeTheFirstAttempt() throws Exception {
        session.setPolicy(BrowserPolicy.parse("", "", "删除"));
        wire(new FakeConfirmUi(ConfirmUi.Decision.REJECT, ConfirmUi.Decision.APPROVE));
        // 模型看到的是「保存草稿」；页面上这个按钮被重新渲染了：名字没变，文字成了「删除全部」。
        // 旧节点已经不在页面上：第一次尝试因为观察过期被拒，危险把关落在重观察换绑之后的那一次
        Binding before = observe("button", "保存草稿");
        replace("danger", "删除全部");
        JsonObject click = json("action", "click", "ref", "@" + before.ref, "expectedVersion", before.version,
                "receiptSelector", "#status", "receiptText", "点了删除", "reobserve", true);

        // 没带 userConfirmed：不点，不弹卡
        ToolResult noConsent = run("call-danger-unconfirmed", click);
        assertFalse(noConsent.output, noConsent.ok);
        assertTrue(noConsent.output, noConsent.output.contains("危险动作未执行") && noConsent.noSideEffect);
        assertEquals("未操作", statusText());
        assertEquals(0, confirmUi.asked.size());

        // 带了 userConfirmed、用户在确认卡上点了拒绝：不点
        JsonObject declined = click.deepCopy();
        declined.addProperty("userConfirmed", true);
        ToolResult refused = run("call-danger-declined", declined);
        assertFalse(refused.output, refused.ok);
        assertTrue(refused.output, refused.output.contains("危险动作被拒绝") && refused.noSideEffect);
        assertEquals("未操作", statusText());
        assertEquals(1, confirmUi.asked.size());

        // 换一个页面：这次用户同意，只点一次
        assertTrue(openPage().output, openPage().ok);
        Binding again = observe("button", "保存草稿");
        replace("danger", "删除全部");
        JsonObject confirmed = json("action", "click", "ref", "@" + again.ref, "expectedVersion", again.version,
                "receiptSelector", "#status", "receiptText", "点了删除", "reobserve", true, "userConfirmed", true);
        int refActionsBefore = session.refActions.size();
        ToolResult clicked = run("call-danger-confirmed", confirmed);
        assertTrue(clicked.output, clicked.ok);
        assertEquals("点了删除", statusText());
        assertEquals("确认卡只为换绑后的那一次问过（第一次没走到危险的节点）", 2, confirmUi.asked.size());
        assertEquals("只发出过一次点击（第一次被拒 + 换绑后的一次）", refActionsBefore + 2, session.refActions.size());
    }

    @Test public void dAReobservedClickNotesTheDownloadActionForTheReboundExecution() throws Exception {
        Binding before = observe("link", "下载返工报表");
        replace("dl");
        JsonObject click = json("action", "click", "ref", "@" + before.ref, "expectedVersion", before.version,
                "receiptSelector", "#status", "receiptText", "dl:started", "reobserve", true);
        ToolResult r = run("call-download", click);
        assertTrue(r.output, r.ok);
        assertEquals("dl:started", statusText());
        assertTrue("重观察之后实际发出去了点击: " + r.output, new JsonParser().parseString(r.output).getAsJsonObject()
                .getAsJsonObject("closedLoop").get("reobserved").getAsBoolean());

        // 下载动作跟踪要记在换绑后的那一次执行上：重观察做完之后、点击发出去之前，有一张 click 的票据
        long reobserved = session.reobserveDoneAt, dispatched = session.lastRefAction();
        boolean notedForRebound = false;
        for (Object[] note : session.downloadNotes)
            if ("click".equals(note[1]) && (Long) note[0] >= reobserved && (Long) note[0] <= dispatched) notedForRebound = true;
        assertTrue("重观察换绑之后的那一次点击要过 noteDownloadAction（现有票据: " + session.downloadNotes.size() + " 张）", notedForRebound);
    }
}
