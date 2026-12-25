package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import com.minion.core.storage.SessionStore;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.browser.BrowserSession;
import com.minion.core.tools.browser.BrowserTabHandle;
import com.minion.core.tools.browser.BrowserTool;
import com.minion.core.tools.browser.FakeBrowserCdp;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.ConfirmWaitRegistry;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/**
 * 运行中引导打断在飞的浏览器调用（浏览器对标优化 P1-3，2026-12-25）。走真实的工具批次（AgentLoop.dispatchToolBatch + 执行守卫 + BrowserTool），
 * 浏览器是内存里的假浏览器；不弹窗、不连网络。
 * 开着 browser.steerGracefulAbort（默认）：先协作中止，调用在软退出窗口里自己带着结构化的结果回来；
 * 停不下来的（卡在一条慢命令里）窗口到了照旧硬中断，回执是「结果未确认」加一句面板核对提示。
 * 关着就是 2.4.40 的原路径：立刻硬中断。等用户点头的时候不碰；steer.immediateDelivery=false 根本不打断；只动本对话的浏览器调用。
 */
public class BrowserSteerAbortLoopTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    private static final String STEER = "改为只做A";
    private static final String RESULT_UNCONFIRMED = "[结果未确认]";
    private static final String PANEL_HINT = "右侧浏览器面板";

    /** 可取消的长工具（不是浏览器工具）：一直等到测试放行；线程被中断就抛出去 */
    private static final class LongTool implements Tool {
        final CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        @Override public String name() { return "LongBuild"; }
        @Override public String description() { return "长任务夹具"; }
        @Override public JsonObject schema() { return new JsonObject(); }
        @Override public ToolResult execute(JsonObject args) throws Exception {
            entered.countDown();
            try { release.await(30, TimeUnit.SECONDS); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw interrupted; }
            return ToolResult.success("长任务原始后续步骤全部完成");
        }
    }

    /** 几个对话共用同一个假浏览器；每个对话自己的工具注册表（里面一个绑了自己页签句柄的 BrowserTool）和循环 */
    private final class Fixture implements AutoCloseable {
        final Path root = temp.newFolder().toPath();
        final FakeBrowserCdp fake = new FakeBrowserCdp("P1");
        final BrowserSession browser = fake.session();
        final com.minion.core.tools.plugin.BrowserManager manager = FakeBrowserCdp.manager(browser);
        final List<AgentLoop> loops = new ArrayList<AgentLoop>();
        final Map<AgentLoop, Session> sessions = new HashMap<AgentLoop, Session>();
        final List<Thread> batches = new ArrayList<Thread>();
        final Throwable[] failure = {null};

        Fixture() throws Exception { }

        Session sessionOf(AgentLoop loop) { return sessions.get(loop); }

        AgentLoop conversation(String name) throws Exception {
            Path home = root.resolve(name);
            java.nio.file.Files.createDirectories(home);
            Session s = Session.create(home.toString(), "fake");
            Config config = Config.load(home);
            ToolRegistry tools = new ToolRegistry();
            BrowserTabHandle handle = new BrowserTabHandle();
            manager.bindTabHandle(s.id, handle);
            tools.register(new BrowserTool(manager, handle));
            AgentLoop loop = new AgentLoop(new FakeLlmClient(), tools, new SystemPromptBuilder(null),
                    new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)), new RecordingUi(), null,
                    new Workspace(home.toString()), s);
            loop.setSessionStore(new SessionStore(home.resolve("sessions")));
            s.taskState.begin("原任务", true);
            loops.add(loop);
            sessions.put(loop, s);
            return loop;
        }

        /** 按真实批次的样子发一次工具调用（在它自己的线程上，和主循环等回执一样） */
        Thread call(AgentLoop loop, String id, String toolName, String arguments) {
            final Session s = sessionOf(loop);
            Thread batch = new Thread(() -> {
                try {
                    ToolCall call = new ToolCall();
                    call.id = id; call.name = toolName; call.arguments = arguments;
                    Method m = AgentLoop.class.getDeclaredMethod("dispatchToolBatch",
                            List.class, String.class, com.minion.core.llm.ModelCapabilityProfile.class,
                            List.class, StopGate.Progress.class, List.class, ToolLoopDetector.class);
                    m.setAccessible(true);
                    m.invoke(loop, Collections.singletonList(call), "tool_calls", null,
                            new ArrayList<StopGate.Receipt>(), new StopGate.Progress(), new ArrayList<String>(), new ToolLoopDetector());
                } catch (Throwable t) { failure[0] = t; }
            }, "browser-steer-batch-" + id);
            batch.setDaemon(true);
            batch.start();
            batches.add(batch);
            return batch;
        }

        /** 用户在运行中发来引导（和 SessionLifecycle.offerSteering 的立即送达那一步一样） */
        void steer(AgentLoop loop) throws Exception {
            Field active = AgentLoop.class.getDeclaredField("rootTurnActive");
            active.setAccessible(true);
            active.setBoolean(loop, true);
            try {
                loop.steerSignal.incrementAndGet();
                Session s = sessionOf(loop);
                synchronized (s.pendingSupplements) { s.pendingSupplements.add(STEER); }
                loop.cutForSteer();
            } finally { active.setBoolean(loop, false); }
        }

        /** 等到某个对话新开的页签上，页面加载的等待已经跑起来了 */
        FakeBrowserCdp.Page loadingPage(int minEvaluates) throws Exception {
            long end = System.currentTimeMillis() + 8000;
            while (System.currentTimeMillis() < end) {
                for (FakeBrowserCdp.Page page : fake.pages.values()) {
                    if ("P1".equals(page.targetId)) continue;
                    if (fake.commandsOn(page.sessionId, "Runtime.evaluate") >= minEvaluates) return page;
                }
                Thread.sleep(10);
            }
            throw new AssertionError("没有页签在等页面加载：" + fake.commands);
        }

        int loadingPages() {
            int n = 0;
            for (FakeBrowserCdp.Page page : fake.pages.values())
                if (!"P1".equals(page.targetId) && fake.commandsOn(page.sessionId, "Runtime.evaluate") >= 2) n++;
            return n;
        }

        String resultOf(AgentLoop loop, String callId) {
            for (Message m : sessionOf(loop).messages)
                if (m != null && m.role == Message.Role.TOOL && callId.equals(m.toolCallId)) return m.content;
            throw new AssertionError("历史里没有这次调用的工具回执: " + callId);
        }

        void join(Thread batch) throws Exception {
            batch.join(TimeUnit.SECONDS.toMillis(15));
            if (failure[0] != null) throw new AssertionError("工具批次自己出错了", failure[0]);
            assertFalse("工具批次没有收尾", batch.isAlive());
        }

        @Override public void close() {
            fake.ungate.countDown();
            for (Thread batch : batches) batch.interrupt();
            for (AgentLoop loop : loops) try { loop.shutdown(); } catch (RuntimeException ignored) { }
            browser.close();
        }
    }

    private static String browserOpen(String url) {
        JsonObject args = new JsonObject();
        args.addProperty("action", "open"); args.addProperty("url", url);
        return args.toString();
    }

    /** 「这个页签上停掉页面加载」在假浏览器里记成的样子 */
    private static String stopLoading(FakeBrowserCdp.Page page) { return page.sessionId + "|Page.stopLoading"; }

    @Test public void steerStopsTheInFlightBrowserCallCooperativelyAndTheModelSeesItsStructuredResult() throws Exception {
        try (Fixture f = new Fixture()) {
            f.fake.newTabReadyState = "loading";
            f.fake.newTabEvaluateDelayMs = 50;
            AgentLoop loop = f.conversation("one");
            Thread batch = f.call(loop, "open-1", "Browser", browserOpen("http://oa.corp/slow"));
            FakeBrowserCdp.Page page = f.loadingPage(2);
            long started = System.nanoTime();
            f.steer(loop);
            f.join(batch);
            long took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            assertTrue("软退出窗口里自己回来了（用了 " + took + " 毫秒）", took < 3000);
            String result = f.resultOf(loop, "open-1");
            assertTrue(result, result.contains("interrupted_loading"));
            assertTrue("导航是发出去了的，如实说：" + result, result.contains("\"dispatched\":true"));
            assertTrue(result, result.contains("http://oa.corp/slow"));
            assertFalse("没有落到「结果未确认」那条兜底上", result.contains(RESULT_UNCONFIRMED));
            assertEquals("先协作停掉页面加载", 1, Collections.frequency(f.fake.notified, stopLoading(page)));
            assertEquals("一下都没重放", 1, f.fake.commandsOn(page.sessionId, "Page.navigate"));
        }
    }

    @Test public void aBrowserCallStuckInASlowCommandIsStillHardCancelledAfterTheGraceWindow() throws Exception {
        try (Fixture f = new Fixture()) {
            f.fake.newTabEvaluateDelayMs = 15000;   // 卡在一条慢命令里：不轮询，协作中止停不下来
            f.manager.config().steerAbortGraceMs = 300;
            AgentLoop loop = f.conversation("one");
            Thread batch = f.call(loop, "open-2", "Browser", browserOpen("http://oa.corp/stuck"));
            f.loadingPage(1);
            long started = System.nanoTime();
            f.steer(loop);
            f.join(batch);
            long took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            assertTrue("窗口到了就硬中断，主循环没有挂在这次调用上（用了 " + took + " 毫秒）", took < 6000);
            String result = f.resultOf(loop, "open-2");
            assertTrue(result, result.contains(RESULT_UNCONFIRMED));
            assertTrue("告诉模型去面板上核对，别自己猜 resumeToken：" + result, result.contains(PANEL_HINT));
        }
    }

    @Test public void withGracefulAbortOffTheOldPathIsTakenImmediately() throws Exception {
        try (Fixture f = new Fixture()) {
            f.fake.newTabEvaluateDelayMs = 15000;
            f.manager.config().steerGracefulAbort = false;
            AgentLoop loop = f.conversation("one");
            Thread batch = f.call(loop, "open-3", "Browser", browserOpen("http://oa.corp/stuck"));
            FakeBrowserCdp.Page page = f.loadingPage(1);
            long started = System.nanoTime();
            f.steer(loop);
            f.join(batch);
            long took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            assertTrue("关着：立刻硬中断（用了 " + took + " 毫秒）", took < 1500);
            String result = f.resultOf(loop, "open-3");
            assertTrue(result, result.contains(RESULT_UNCONFIRMED));
            assertFalse("开关关着不追加面板核对提示", result.contains(PANEL_HINT));
            assertEquals("没有协作中止那一套", 0, Collections.frequency(f.fake.notified, stopLoading(page)));
        }
    }

    @Test public void whileTheUserIsDecidingTheBrowserCallIsNotTouched() throws Exception {
        try (Fixture f = new Fixture()) {
            f.fake.holdEvaluates = true;
            AgentLoop loop = f.conversation("one");
            Session s = f.sessionOf(loop);
            Thread batch = f.call(loop, "open-4", "Browser", browserOpen("http://oa.corp/wait"));
            try {
                assertTrue("调用卡在一条命令上", f.fake.evaluating.await(8, TimeUnit.SECONDS));
                ConfirmWaitRegistry.begin(s.id);   // 正在等用户在确认卡上点头
                f.steer(loop);
                Thread.sleep(500);
                assertTrue("等用户决定的时候在途的浏览器调用不取消", batch.isAlive());
                assertFalse("也没有请求协作中止", f.fake.notified.contains("Page.stopLoading"));
            } finally {
                f.fake.ungate.countDown();
                ConfirmWaitRegistry.end(s.id);
            }
            f.join(batch);
            assertTrue(f.resultOf(loop, "open-4"), f.resultOf(loop, "open-4").contains("\"action\":\"open\"") && f.resultOf(loop, "open-4").contains("\"complete\":true"));
        }
    }

    @Test public void withImmediateDeliveryOffASteerNeverCutsTheBrowserCall() throws Exception {
        try (Fixture f = new Fixture()) {
            f.fake.holdEvaluates = true;
            AgentLoop loop = f.conversation("one");
            loop.confirmGate.config().setTransient("steer.immediateDelivery", "false");
            Thread batch = f.call(loop, "open-5", "Browser", browserOpen("http://oa.corp/queued"));
            try {
                assertTrue(f.fake.evaluating.await(8, TimeUnit.SECONDS));
                assertNotNull("引导照常收下，只是不提前打断", loop.offerSteering(STEER, null));
                Thread.sleep(500);
                assertTrue(batch.isAlive());
                assertFalse(f.fake.notified.contains("Page.stopLoading"));
            } finally { f.fake.ungate.countDown(); }
            f.join(batch);
            assertTrue(f.resultOf(loop, "open-5"), f.resultOf(loop, "open-5").contains("\"action\":\"open\"") && f.resultOf(loop, "open-5").contains("\"complete\":true"));
        }
    }

    @Test public void onlyTheSteeredConversationsBrowserCallIsAborted() throws Exception {
        try (Fixture f = new Fixture()) {
            f.fake.newTabReadyState = "loading";
            f.fake.newTabEvaluateDelayMs = 50;
            AgentLoop one = f.conversation("one"), two = f.conversation("two");
            Thread batchOne = f.call(one, "open-a", "Browser", browserOpen("http://oa.corp/one"));
            Thread batchTwo = f.call(two, "open-b", "Browser", browserOpen("http://oa.corp/two"));
            long end = System.currentTimeMillis() + 8000;
            while (f.loadingPages() < 2 && System.currentTimeMillis() < end) Thread.sleep(10);
            assertEquals("两个对话各在自己的页签上等页面加载", 2, f.loadingPages());
            f.steer(one);
            f.join(batchOne);
            assertTrue(f.resultOf(one, "open-a"), f.resultOf(one, "open-a").contains("interrupted_loading"));
            Thread.sleep(400);
            assertTrue("另一个对话的浏览器调用没有被中止", batchTwo.isAlive());
            for (FakeBrowserCdp.Page page : f.fake.pages.values())
                if (!"P1".equals(page.targetId)) page.readyState = "complete";   // 它自己的页面加载完了
            f.join(batchTwo);
            String kept = f.resultOf(two, "open-b");
            assertTrue(kept, kept.contains("\"action\":\"open\"") && kept.contains("\"complete\":true") && kept.contains("http://oa.corp/two"));
            assertFalse(kept, kept.contains("interrupted") || kept.contains(RESULT_UNCONFIRMED));
        }
    }

    @Test public void theSteerNoteIsOnlyExtendedWhenTheInterruptedBatchHadABrowserCall() throws Exception {
        try (Fixture f = new Fixture()) {
            AgentLoop loop = f.conversation("one");
            LongTool tool = new LongTool();
            loop.registry().register(tool);
            Thread batch = f.call(loop, "build-1", tool.name(), "{}");
            assertTrue(tool.entered.await(5, TimeUnit.SECONDS));
            f.steer(loop);
            f.join(batch);
            String result = f.resultOf(loop, "build-1");
            assertTrue(result, result.contains(RESULT_UNCONFIRMED));
            assertFalse("这一批里没有浏览器调用：不追加面板核对提示", result.contains(PANEL_HINT));
        }
    }

    @Test public void theHubOfBrowserToolsIsRecognisedByName() {
        for (String name : new String[]{"Browser", "BrowserAction", "BrowserEval", "BrowserDebug", "BrowserScreenshot", "BrowserBatch"})
            assertTrue(name, com.minion.core.tools.browser.BrowserSteerAbort.browserTool(name));
        assertFalse(com.minion.core.tools.browser.BrowserSteerAbort.browserTool("Bash"));
        assertFalse(com.minion.core.tools.browser.BrowserSteerAbort.browserTool(null));
    }
}
