package com.minion.core.tools.confirm;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.security.permission.PermissionContext;
import com.minion.core.security.permission.PermissionRule;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * W14 会话级权限隔离（开发说明验收：会话 A 的 /full 不影响会话 B 正常弹确认）。
 * 一扇项目门下挂多个会话视图：会话模式、自动审批、临时允许规则各会话各一份；
 * 落盘的规则、工作区根、设置文件全项目共享；确认卡仍然一次只排一张。
 */
public class ConfirmGateSessionIsolationTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private Config config;
    private Path project;

    @Before
    public void setup() throws Exception {
        config = Config.load(tmp.newFolder("cfg").toPath());
        project = tmp.newFolder("project").toPath();
        Files.write(project.resolve("a.txt"), "x".getBytes(StandardCharsets.UTF_8));
    }

    /** 记下询问次数、同一时刻的并发询问数，并按给定决定回复的界面替身 */
    private static final class Recording implements ConfirmUi {
        final AtomicInteger asks = new AtomicInteger(), inFlight = new AtomicInteger(), peak = new AtomicInteger();
        volatile Decision decision = Decision.REJECT;
        volatile long pauseMillis;
        @Override public Decision ask(String message) {
            asks.incrementAndGet();
            peak.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
            try {
                if (pauseMillis > 0) try { Thread.sleep(pauseMillis); }
                catch (InterruptedException stopped) { Thread.currentThread().interrupt(); }
                return decision;
            } finally { inFlight.decrementAndGet(); }
        }
    }

    /** 高危探针：不带路径，裁决一定会走到“问用户”这一步（带路径的覆盖写在可写工作区里本来就会放行，测不出隔离） */
    private Tool overwrite() {
        return new Tool() {
             public String name() { return "Write"; }
             public String description() { return "高危探针"; }
             public JsonObject schema() { return new JsonObject(); }
             public ToolResult execute(JsonObject args) { return ToolResult.success("ran"); }
             public boolean isHighRisk(JsonObject args) { return true; }
        };
    }

    private static JsonObject args() { return new JsonObject(); }

    private ConfirmGate projectGate(Recording ui) {
        ConfirmGate projectGate = new ConfirmGate(config, ui);
        projectGate.setWorkspaceRoot(project);
        return projectGate;
    }

    /** 两条线程同时各发 n 次检查，全部返回后交回结果 */
    private List<Boolean> concurrently(final ConfirmGate a, final ConfirmGate b, int n) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            final CountDownLatch go = new CountDownLatch(1);
            List<Future<Boolean>> all = new ArrayList<Future<Boolean>>();
            for (int side = 0; side < 2; side++) {
                final ConfirmGate gate = side == 0 ? a : b;
                for (int i = 0; i < n; i++) all.add(pool.submit(new Callable<Boolean>() {
                    @Override public Boolean call() throws Exception {
                        go.await();
                        return gate.check(overwrite(), args());
                    }
                }));
            }
            go.countDown();
            List<Boolean> out = new ArrayList<Boolean>();
            for (Future<Boolean> f : all) out.add(f.get(60, TimeUnit.SECONDS));
            return out;
        } finally { pool.shutdownNow(); }
    }

    @Test public void fullInOneConversationLeavesTheOtherAsking() throws Exception {
        Recording ui = new Recording();
        ConfirmGate shared = projectGate(ui);
        ConfirmGate a = shared.forSession("A"), b = shared.forSession("B");
        a.setSessionPermissionMode("full");          // 对话 A 的 /full
        a.setSessionAutoApprove(true);

        List<Boolean> results = concurrently(a, b, 30);

        for (int i = 0; i < 30; i++) assertTrue("A 的 30 次高危操作全部直接放行", results.get(i));
        for (int i = 30; i < 60; i++) assertFalse("B 的 30 次照常弹确认，被拒绝就不放行", results.get(i));
        assertEquals("只有 B 的那 30 次问了用户", 30, ui.asks.get());
        assertEquals("确认卡一次只排一张", 1, ui.peak.get());
        assertEquals(PermissionContext.Mode.BYPASS, a.effectiveMode());
        assertNotEquals("B 没有被带到完全授权", PermissionContext.Mode.BYPASS, b.effectiveMode());
        assertFalse(b.sessionAutoApprove());
        assertTrue("A 的自动审批留在 A", a.sessionAutoApprove());
    }

    @Test public void autoInOneConversationLeavesTheOtherAsking() throws Exception {
        Recording ui = new Recording();
        ConfirmGate shared = projectGate(ui);
        ConfirmGate a = shared.forSession("A"), b = shared.forSession("B");
        a.setSessionAutoApprove(true);               // 对话 A 的 /auto

        List<Boolean> results = concurrently(a, b, 20);

        for (int i = 0; i < 20; i++) assertTrue(results.get(i));
        for (int i = 20; i < 40; i++) assertFalse(results.get(i));
        assertEquals(20, ui.asks.get());
        assertNotEquals(PermissionContext.Mode.BYPASS, a.effectiveMode());
        assertNotEquals(PermissionContext.Mode.BYPASS, b.effectiveMode());
    }

    @Test public void sessionAllowChosenInOneConversationIsInvisibleToTheOther() {
        Recording ui = new Recording();
        ConfirmGate shared = projectGate(ui);
        ConfirmGate a = shared.forSession("A"), b = shared.forSession("B");
        ui.decision = ConfirmUi.Decision.APPROVE_SESSION;   // 用户在 A 里选了「本会话允许」

        assertTrue(a.check(overwrite(), args()));
        assertTrue("A 的第二次不再问", a.check(overwrite(), args()));
        assertEquals(1, ui.asks.get());

        ui.decision = ConfirmUi.Decision.REJECT;
        assertFalse("B 没有继承 A 的临时允许，照常问", b.check(overwrite(), args()));
        assertEquals(2, ui.asks.get());
        int ownA = 0, ownB = 0;
        for (PermissionRule rule : a.ruleSnapshot()) if (rule.source == PermissionRule.Source.SESSION) ownA++;
        for (PermissionRule rule : b.ruleSnapshot()) if (rule.source == PermissionRule.Source.SESSION) ownB++;
        assertEquals("临时允许规则只在 A 的规则库里", 1, ownA);
        assertEquals(0, ownB);
    }

    @Test public void sessionRulesSentByTheHostStayInTheirConversation() {
        Recording ui = new Recording();
        ConfirmGate shared = projectGate(ui);
        ConfirmGate a = shared.forSession("A"), b = shared.forSession("B");
        a.applySessionPermissionUpdates(JsonParser.parseString("[{\"behavior\":\"deny\",\"tool\":\"Write\"}]").getAsJsonArray());

        assertFalse("A：宿主给的会话 deny 生效，不问用户", a.check(overwrite(), args()));
        assertEquals(0, ui.asks.get());

        ui.decision = ConfirmUi.Decision.APPROVE;
        assertTrue("B：这条 deny 不是它的，照常问", b.check(overwrite(), args()));
        assertEquals(1, ui.asks.get());
    }

    @Test public void rulesSavedToDiskByOneConversationServeTheWholeProject() throws Exception {
        Recording ui = new Recording();
        ConfirmGate shared = projectGate(ui);
        ConfirmGate a = shared.forSession("A"), b = shared.forSession("B");
        // 视图建好之后才注入设置文件：视图跟着项目门走
        Path settings = project.resolve(".minion").resolve("settings.json");
        shared.setProjectSettings(settings, project.resolve(".minion").resolve("settings.local.json"));

        ui.decision = ConfirmUi.Decision.APPROVE_WHITELIST;   // A 里「允许并写规则」
        assertTrue(a.check(overwrite(), args()));
        assertTrue("规则落了盘", Files.isRegularFile(settings));

        ui.decision = ConfirmUi.Decision.REJECT;
        assertTrue("B 用上了这条项目规则", b.check(overwrite(), args()));
        assertTrue("之后新建的对话也用得上", shared.forSession("C").check(overwrite(), args()));
        assertEquals("只有 A 那一次问了用户", 1, ui.asks.get());
    }

    @Test public void theWorktreeOneConversationEnteredIsNotTrustedForTheOthers() throws Exception {
        ConfirmGate shared = projectGate(new Recording());
        ConfirmGate a = shared.forSession("A"), b = shared.forSession("B");
        java.nio.file.Path worktree = project.resolve(".minion").resolve("worktrees").resolve("A");
        Files.createDirectories(worktree.resolve(".minion"));
        a.setSessionWorktreeRoot(worktree);

        assertEquals("A 信任自己切入的 worktree", worktree.toRealPath().toString(), a.sessionWorktreeRoot().toString());
        assertNull("B 没有跟着信任这个 worktree", b.sessionWorktreeRoot());
        assertNull("项目门自己也不记", shared.sessionWorktreeRoot());
    }

    @Test public void asksFromDifferentConversationsStillQueueOneAtATime() throws Exception {
        Recording ui = new Recording();
        ui.decision = ConfirmUi.Decision.APPROVE;
        ui.pauseMillis = 20;
        ConfirmGate shared = projectGate(ui);

        for (Boolean allowed : concurrently(shared.forSession("A"), shared.forSession("B"), 12)) assertTrue(allowed);

        assertEquals(24, ui.asks.get());
        assertEquals("询问队列全项目共用：不会同时弹两张确认卡", 1, ui.peak.get());
    }

    @Test public void viewsCarryTheirOwnIdAndTheProjectGateHasNone() {
        ConfirmGate shared = projectGate(new Recording());
        assertNull(shared.sessionId());
        assertEquals("s-7", shared.forSession("s-7").sessionId());
        assertEquals("s-8", shared.forSession("s-8").sessionId());
        assertNotSame("每次调用都是新的视图：由调用方按会话号记住", shared.forSession("s-7"), shared.forSession("s-7"));
    }

    /** 上面用的探针是真正的高危覆盖写：不设会话级别时它一定要问用户 */
    @Test public void theProbeUsedAboveIsHighRiskAndAsksByDefault() {
        assertTrue(overwrite().isHighRisk(args()));
        Recording ui = new Recording();
        ui.decision = ConfirmUi.Decision.APPROVE;
        assertTrue(projectGate(ui).check(overwrite(), args()));
        assertEquals(1, ui.asks.get());
    }

    /** 项目门的工作区根对所有会话视图生效：相对路径按它解析，工作区里的编辑照“可写工作区”放行、不问用户 */
    @Test public void viewsResolveRelativePathsAgainstTheSharedWorkspaceRoot() {
        Recording ui = new Recording();
        ConfirmGate shared = projectGate(ui);
        com.minion.core.tools.WriteTool write = new com.minion.core.tools.WriteTool(
                new com.minion.core.tools.Workspace(project.toString()));
        JsonObject edit = JsonParser.parseString("{\"path\":\"a.txt\",\"content\":\"y\"}").getAsJsonObject();
        assertTrue("a.txt 在工作区里：可写工作区直接放行", shared.forSession("A").check(write, edit));
        assertEquals("不需要问用户", 0, ui.asks.get());
    }
}
