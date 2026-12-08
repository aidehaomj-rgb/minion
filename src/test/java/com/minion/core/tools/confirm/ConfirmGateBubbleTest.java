package com.minion.core.tools.confirm;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/**
 * W13 后台权限冒泡（确认门这一层）：非交互作用域里，处在冒泡作用域且界面支持时，询问带着来源标记交给用户；
 * 界面不支持、或不在冒泡作用域时逐字保持“后台问 = 拒”；排队等前一张卡的时间也算等用户。
 */
public class ConfirmGateBubbleTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private com.minion.core.config.Config config;

    @Before
    public void setup() throws Exception {
        config = com.minion.core.config.Config.load(tmp.getRoot().toPath());
    }

    private static Tool risky() {
        return new Tool() {
            @Override public String name() { return "risky"; }
            @Override public String description() { return "需要用户确认的操作"; }
            @Override public JsonObject schema() { return new JsonObject(); }
            @Override public boolean isHighRisk(JsonObject args) { return true; }
            @Override public ToolResult execute(JsonObject args) { return ToolResult.success("ok"); }
        };
    }

    private static JsonObject args() { return JsonParser.parseString("{\"target\":\"report.docx\"}").getAsJsonObject(); }

    /** 支持冒泡的界面：记录来源、解释与文案；决定由测试给 */
    private static class BubbleUi implements ConfirmUi {
        final List<String[]> bubbles = new CopyOnWriteArrayList<String[]>();
        final List<String[]> foreground = new CopyOnWriteArrayList<String[]>();
        volatile boolean support = true;
        volatile Decision answer = Decision.APPROVE;
        @Override public Decision ask(String message) { foreground.add(new String[]{"ask", message}); return Decision.APPROVE; }
        @Override public Decision askDetailed(PermissionExplainer.Explanation ex, String message) { foreground.add(new String[]{"askDetailed", message}); return Decision.APPROVE; }
        @Override public Decision askBubbled(String source, PermissionExplainer.Explanation explanation, String message) {
            bubbles.add(new String[]{source, explanation == null ? null : explanation.decisionSource, message});
            return answer;
        }
        @Override public boolean supportsBubble() { return support; }
    }

    @Test public void bubbleScope_handsTheAskToTheUserWithItsSource() {
        BubbleUi ui = new BubbleUi();
        ConfirmGate g = new ConfirmGate(config, ui);
        Boolean allowed = ConfirmGate.nonInteractive(() -> ConfirmGate.bubblingFrom("子Agent:c-1/worker",
                () -> g.check(risky(), args())));
        assertTrue("用户同意后放行", allowed);
        assertEquals(1, ui.bubbles.size());
        assertEquals("子Agent:c-1/worker", ui.bubbles.get(0)[0]);
        assertTrue("卡片文案就是确认门的提示", ui.bubbles.get(0)[2].startsWith("! 高危操作 "));
        assertNotNull("v2 引擎的结构化解释要原样带给界面（卡片上的判定来源 / 风险行）", ui.bubbles.get(0)[1]);
        assertTrue("前台询问通道不得被后台调用", ui.foreground.isEmpty());
    }

    @Test public void bubbleScope_userReject_blocksTheCall() {
        BubbleUi ui = new BubbleUi();
        ui.answer = ConfirmUi.Decision.REJECT;
        ConfirmGate g = new ConfirmGate(config, ui);
        assertFalse(ConfirmGate.nonInteractive(() -> ConfirmGate.bubblingFrom("子Agent:c-2/worker", () -> g.check(risky(), args()))));
        assertEquals(1, ui.bubbles.size());
    }

    @Test public void uiWithoutBubbleSupport_rejectsWithoutAsking() {
        BubbleUi ui = new BubbleUi();
        ui.support = false;
        ConfirmGate g = new ConfirmGate(config, ui);
        assertFalse(ConfirmGate.nonInteractive(() -> ConfirmGate.bubblingFrom("子Agent:c-3/worker", () -> g.check(risky(), args()))));
        assertTrue("界面不支持冒泡：不弹卡、不等待，直接拒绝", ui.bubbles.isEmpty());
        assertTrue(ui.foreground.isEmpty());
    }

    @Test public void outsideBubbleScope_rejectsWithoutAsking() {
        BubbleUi ui = new BubbleUi();
        ConfirmGate g = new ConfirmGate(config, ui);
        assertFalse("没有来源标记就不冒泡", ConfirmGate.nonInteractive(() -> g.check(risky(), args())));
        assertTrue(ui.bubbles.isEmpty());
        assertTrue(ui.foreground.isEmpty());
    }

    @Test public void foregroundConfirm_neverBubbles() {
        BubbleUi ui = new BubbleUi();
        ConfirmGate g = new ConfirmGate(config, ui);
        assertTrue("作用域外前台确认照常走前台通道", ConfirmGate.bubblingFrom("子Agent:c-4/worker", () -> g.check(risky(), args())));
        assertTrue(ui.bubbles.isEmpty());
        assertEquals(1, ui.foreground.size());
        assertEquals("askDetailed", ui.foreground.get(0)[0]);
    }

    @Test public void scopeIsRestoredAfterBodyAndAfterException() {
        BubbleUi ui = new BubbleUi();
        ConfirmGate g = new ConfirmGate(config, ui);
        ConfirmGate.bubblingFrom("子Agent:c-5/worker", () -> { assertEquals("子Agent:c-5/worker", ConfirmGate.bubbleSource()); return null; });
        assertNull("离开作用域后不残留", ConfirmGate.bubbleSource());
        try {
            ConfirmGate.bubblingFrom("", () -> { throw new IllegalStateException("boom"); });
            fail("应抛出异常");
        } catch (IllegalStateException expected) { }
        assertNull("空白来源等同于没有来源，异常后也不残留", ConfirmGate.bubbleSource());
        assertFalse(ConfirmGate.nonInteractive(() -> g.check(risky(), args())));
        assertTrue(ui.bubbles.isEmpty());
    }

    @Test public void denyRule_isNotBubbled() {
        BubbleUi ui = new BubbleUi();
        ConfirmGate g = new ConfirmGate(config, ui);
        com.google.gson.JsonArray deny = new com.google.gson.JsonArray();
        JsonObject rule = new JsonObject(); rule.addProperty("behavior", "deny"); rule.addProperty("tool", "risky");
        deny.add(rule);
        g.applySessionPermissionUpdates(deny);
        assertFalse("规则拒绝不问用户（也冒不到用户那里）",
                ConfirmGate.nonInteractive(() -> ConfirmGate.bubblingFrom("子Agent:c-6/worker", () -> g.check(risky(), args()))));
        assertTrue(ui.bubbles.isEmpty());
    }

    @Test public void sessionAutoApprove_winsOverBubble() {
        BubbleUi ui = new BubbleUi();
        ui.answer = ConfirmUi.Decision.REJECT;
        ConfirmGate g = new ConfirmGate(config, ui);
        g.setSessionAutoApprove(true);
        assertTrue("对话级自动审批优先：不弹卡",
                ConfirmGate.nonInteractive(() -> ConfirmGate.bubblingFrom("子Agent:c-7/worker", () -> g.check(risky(), args()))));
        assertTrue(ui.bubbles.isEmpty());
    }

    @Test public void legacyEngine_plainPromptBubblesToo() throws Exception {
        java.nio.file.Files.write(config.externalFile(),
                "permission.engine.v2=false\n".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                java.nio.file.StandardOpenOption.APPEND);
        BubbleUi ui = new BubbleUi();
        ConfirmGate g = new ConfirmGate(com.minion.core.config.Config.load(tmp.getRoot().toPath()), ui);
        assertTrue(ConfirmGate.nonInteractive(() -> ConfirmGate.bubblingFrom("子Agent:c-8/worker", () -> g.check(risky(), args()))));
        assertEquals(1, ui.bubbles.size());
        assertNull("旧引擎没有结构化解释：按纯文本询问", ui.bubbles.get(0)[1]);
    }

    @Test public void outsideReadPrompt_bubblesAsPlainText() throws Exception {
        // 出厂配置 paths.read.allowOutside=false（越界读要确认）；测试用的空白配置没有这个键，显式写上
        java.nio.file.Files.write(config.externalFile(), "paths.read.allowOutside=false\n".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                java.nio.file.StandardOpenOption.APPEND);
        BubbleUi ui = new BubbleUi();
        ui.answer = ConfirmUi.Decision.REJECT;
        ConfirmGate g = new ConfirmGate(com.minion.core.config.Config.load(tmp.getRoot().toPath()), ui);
        assertFalse("用户拒绝越界读取",
                ConfirmGate.nonInteractive(() -> ConfirmGate.bubblingFrom("子Agent:c-9/worker",
                        () -> g.checkReadOutside(risky(), args(), "D:/elsewhere/x.txt"))));
        assertEquals(1, ui.bubbles.size());
        assertNull(ui.bubbles.get(0)[1]);
        assertTrue(ui.bubbles.get(0)[2].contains("越界读取"));
    }

    /** 排队等前一张卡的时间也算等用户：B 的监听器在拿到询问锁之前就收到“开始等待”，且只收到一对开始 / 结束 */
    @Test public void queuedAsk_countsQueueingAsUserWait_andNotifiesOnce() throws Exception {
        final CountDownLatch firstAsked = new CountDownLatch(1), releaseFirst = new CountDownLatch(1);
        BubbleUi slow = new BubbleUi() {
            @Override public Decision askBubbled(String source, PermissionExplainer.Explanation explanation, String message) {
                if ("A".equals(source)) { firstAsked.countDown(); await(releaseFirst); }
                return super.askBubbled(source, explanation, message);
            }
        };
        slow.answer = ConfirmUi.Decision.REJECT;
        final ConfirmGate g = new ConfirmGate(config, slow);
        Thread a = new Thread(() -> ConfirmGate.nonInteractive(() -> ConfirmGate.bubblingFrom("A", () -> g.check(risky(), args()))), "ask-a");
        final List<Boolean> events = new CopyOnWriteArrayList<Boolean>();
        final CountDownLatch bWaiting = new CountDownLatch(1);
        final AtomicBoolean bAllowed = new AtomicBoolean(true);
        Thread b = new Thread(() -> {
            try {
                bAllowed.set(ConfirmGate.withUserWaitListener(started -> {
                    events.add(started);
                    if (started) bWaiting.countDown();
                }, () -> ConfirmGate.nonInteractive(() -> ConfirmGate.bubblingFrom("B", () -> g.check(risky(), args())))));
            } catch (Exception e) { throw new RuntimeException(e); }
        }, "ask-b");
        a.start();
        assertTrue("A 的卡应已到达界面", firstAsked.await(5, TimeUnit.SECONDS));
        b.start();
        assertTrue("B 排队期间监听器就应收到“开始等待”", bWaiting.await(5, TimeUnit.SECONDS));
        Thread.sleep(150);
        assertEquals("排队中：只有开始，没有结束", java.util.Collections.singletonList(true), new ArrayList<Boolean>(events));
        for (String[] bubble : slow.bubbles) assertNotEquals("A 的卡还没回答，B 不能先弹卡", "B", bubble[0]);
        releaseFirst.countDown();
        a.join(10000); b.join(10000);
        assertFalse(a.isAlive()); assertFalse(b.isAlive());
        assertFalse("A 被拒绝", bAllowed.get());
        assertEquals("嵌套等待只由最外层通知：恰好一对", java.util.Arrays.asList(true, false), new ArrayList<Boolean>(events));
        assertEquals(2, slow.bubbles.size());
    }

    /** 排队中被停止（线程带中断标志）：不再弹卡，直接按拒绝 */
    @Test public void interruptedWhileQueued_rejectsWithoutAsking() throws Exception {
        final CountDownLatch firstAsked = new CountDownLatch(1), releaseFirst = new CountDownLatch(1);
        BubbleUi slow = new BubbleUi() {
            @Override public Decision askBubbled(String source, PermissionExplainer.Explanation explanation, String message) {
                if ("A".equals(source)) { firstAsked.countDown(); await(releaseFirst); }
                return super.askBubbled(source, explanation, message);
            }
        };
        final ConfirmGate g = new ConfirmGate(config, slow);
        Thread a = new Thread(() -> ConfirmGate.nonInteractive(() -> ConfirmGate.bubblingFrom("A", () -> g.check(risky(), args()))), "ask-a");
        final CountDownLatch bWaiting = new CountDownLatch(1);
        final AtomicReference<Boolean> bAllowed = new AtomicReference<Boolean>();
        Thread b = new Thread(() -> {
            try {
                bAllowed.set(ConfirmGate.withUserWaitListener(started -> { if (started) bWaiting.countDown(); },
                        () -> ConfirmGate.nonInteractive(() -> ConfirmGate.bubblingFrom("B", () -> g.check(risky(), args())))));
            } catch (Exception e) { throw new RuntimeException(e); }
        }, "ask-b");
        a.start();
        assertTrue(firstAsked.await(5, TimeUnit.SECONDS));
        b.start();
        assertTrue(bWaiting.await(5, TimeUnit.SECONDS));
        b.interrupt();                       // 子 Agent 被取消：还在排队就被停止
        b.join(5000);
        assertFalse("排队中的线程被中断后应立即返回，不等前面那张卡", b.isAlive());
        assertEquals(Boolean.FALSE, bAllowed.get());
        for (String[] bubble : slow.bubbles) assertNotEquals("被停止的询问不能再弹卡", "B", bubble[0]);
        releaseFirst.countDown();
        a.join(10000);
        assertFalse(a.isAlive());
    }

    /** 回合已被停止的线程（带着中断标志进来）：不再弹卡，直接按拒绝 */
    @Test public void interruptedThread_rejectsWithoutAsking() throws Exception {
        BubbleUi ui = new BubbleUi();
        final ConfirmGate g = new ConfirmGate(config, ui);
        final AtomicBoolean allowed = new AtomicBoolean(true);
        Thread stopped = new Thread(() -> {
            Thread.currentThread().interrupt();
            allowed.set(ConfirmGate.nonInteractive(() -> ConfirmGate.bubblingFrom("子Agent:c-10/worker", () -> g.check(risky(), args()))));
        }, "stopped-child");
        stopped.start();
        stopped.join(10000);
        assertFalse("已停止的线程按拒绝", allowed.get());
        assertTrue("已停止的线程不能再弹卡", ui.bubbles.isEmpty());
    }

    // ==================== W13：整条循环都无人值守（团队成员）——作用域记在门上 ====================
    // 团队成员是整条 AgentLoop，工具在线程池里执行，线程上的非交互 / 冒泡作用域传不到工具线程。

    /** 在另一条线程上过门：那条线程上没有任何线程作用域，只有门上的标记起作用 */
    private Boolean checkOnAnotherThread(final ConfirmGate gate) throws Exception {
        final AtomicReference<Boolean> result = new AtomicReference<Boolean>();
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        Thread worker = new Thread(() -> {
            try { result.set(gate.check(risky(), args())); } catch (Throwable t) { failure.set(t); }
        }, "team-tool-thread");
        worker.start();
        worker.join(10000);
        if (failure.get() != null) throw new AssertionError(failure.get());
        return result.get();
    }

    @Test public void unattendedGate_bubblesWithItsSourceEvenWithoutAThreadScope() throws Exception {
        BubbleUi ui = new BubbleUi();
        ConfirmGate g = new ConfirmGate(config, ui);
        g.setUnattended("团队成员:dev/coder/coder", tmp.newFolder("worktree").toPath());
        assertTrue("用户同意后放行", checkOnAnotherThread(g));
        assertEquals(1, ui.bubbles.size());
        assertEquals("团队成员:dev/coder/coder", ui.bubbles.get(0)[0]);
        assertTrue("卡片文案就是确认门的提示", ui.bubbles.get(0)[2].startsWith("! 高危操作 "));
        assertTrue("不落到现在没人回答的前台询问", ui.foreground.isEmpty());
    }

    @Test public void unattendedGate_rejectsWhenTheUserSaysNoOrNobodyCanAnswer() throws Exception {
        BubbleUi ui = new BubbleUi(); ui.answer = ConfirmUi.Decision.REJECT;
        ConfirmGate g = new ConfirmGate(config, ui);
        g.setUnattended("团队成员:dev/coder/coder", null);
        assertFalse("用户拒绝就不放行", checkOnAnotherThread(g));
        assertEquals(1, ui.bubbles.size());
        ui.support = false;
        assertFalse("界面不支持冒泡：问即拒", checkOnAnotherThread(g));
        assertEquals(1, ui.bubbles.size());
        assertTrue(ui.foreground.isEmpty());
    }

    @Test public void anUnmarkedGateStillAsksInTheForegroundOnAnotherThread() throws Exception {
        BubbleUi ui = new BubbleUi();
        final ConfirmGate g = new ConfirmGate(config, ui);
        final AtomicReference<Boolean> allowed = new AtomicReference<Boolean>();
        Thread worker = new Thread(() -> allowed.set(g.check(risky(), args())), "team-tool-thread");
        worker.start();
        worker.join(10000);
        assertTrue("主会话的门照旧：交互式前台询问", allowed.get());
        assertEquals(1, ui.foreground.size());
        assertTrue("没有标记就不冒泡", ui.bubbles.isEmpty());
    }

    @Test public void unattendedGate_bubblesOutsideReadsAsPlainTextWithItsSource() throws Exception {
        // 出厂配置 paths.read.allowOutside=false（越界读要确认）；测试用的空白配置没有这个键，显式写上
        java.nio.file.Files.write(config.externalFile(), "paths.read.allowOutside=false\n".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                java.nio.file.StandardOpenOption.APPEND);
        BubbleUi ui = new BubbleUi(); ui.answer = ConfirmUi.Decision.REJECT;
        final ConfirmGate g = new ConfirmGate(com.minion.core.config.Config.load(tmp.getRoot().toPath()), ui);
        g.setUnattended("团队成员:docs/drafter/office", tmp.newFolder("out").toPath());
        final AtomicBoolean allowed = new AtomicBoolean(true);
        Thread worker = new Thread(() -> allowed.set(g.checkReadOutside(risky(), args(), "D:/elsewhere/x.txt")), "team-tool-thread");
        worker.start();
        worker.join(10000);
        assertFalse("用户拒绝越界读取", allowed.get());
        assertEquals(1, ui.bubbles.size());
        assertEquals("团队成员:docs/drafter/office", ui.bubbles.get(0)[0]);
        assertTrue(ui.bubbles.get(0)[2].contains("越界读取"));
    }

    @Test public void unattendedGate_treatsItsRootAsTheTrustedWorkspaceOnAnyThread() throws Exception {
        BubbleUi ui = new BubbleUi();
        final ConfirmGate g = new ConfirmGate(config, ui);
        java.nio.file.Path root = tmp.newFolder("project").toPath();
        java.nio.file.Path worktree = root.resolve(".minion/teams/dev/worktrees/coder");
        com.google.gson.JsonObject write = com.google.gson.JsonParser.parseString("{\"path\":\"" + worktree.resolve("src/App.java").toString().replace('\\', '/') + "\",\"content\":\"x\"}").getAsJsonObject();
        g.setWorkspaceRoot(root);   // 可信根是 worktree 自己：它在 .minion 之下，没有它时这些路径按敏感路径逐次询问
        assertTrue("没有可信根时按敏感路径处理", g.evaluatePolicy(new com.minion.core.tools.WriteTool(new com.minion.core.tools.Workspace(worktree.toString())), write).needsAsk());
        g.setUnattended("团队成员:dev/coder/coder", worktree);
        assertFalse("标了可信根之后，它之下的写入不再逐次询问", g.evaluatePolicy(new com.minion.core.tools.WriteTool(new com.minion.core.tools.Workspace(worktree.toString())), write).needsAsk());
        assertTrue("可信根之下的 .git 仍然敏感", g.evaluatePolicy(new com.minion.core.tools.WriteTool(new com.minion.core.tools.Workspace(worktree.toString())),
                com.google.gson.JsonParser.parseString("{\"path\":\"" + worktree.resolve(".git/config").toString().replace('\\', '/') + "\",\"content\":\"x\"}").getAsJsonObject()).needsAsk());
        assertTrue(ui.bubbles.isEmpty());
    }

    private static void await(CountDownLatch latch) {
        try { latch.await(15, TimeUnit.SECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
