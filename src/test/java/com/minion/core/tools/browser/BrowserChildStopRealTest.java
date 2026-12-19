package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.AgentLoop;
import com.minion.core.agent.AgentRuntime;
import com.minion.core.agent.AgentUi;
import com.minion.core.agent.RuntimeJobRegistry;
import com.minion.core.agent.Session;
import com.minion.core.agent.SystemPromptBuilder;
import com.minion.core.agent.TaskState;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.LlmException;
import com.minion.core.llm.Message;
import com.minion.core.llm.StopReviewResponse;
import com.minion.core.llm.StreamHandler;
import com.minion.core.llm.ToolCall;
import com.minion.core.tools.ReadTool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * 内网浏览器方案 BR14 / P2-4：「运行」页上按「停止」能不能取消一个 browser 子 Agent。
 * 停止走的是原有的入口（{@code AgentLoop.stopSubAgent}：中断子 Agent 的线程、账本里记成已取消）；这里在本机真实 Chrome 上核对两件事：
 * 子 Agent 卡在浏览器动作里（等一个不会出现的字，最多 60 秒）时被停——等待立刻断、很快结束（不等那 60 秒）、账本记成已取消、
 * 步骤标记清掉、浏览器会话还能接着用；子 Agent 在两步之间（正等着模型回答）被停——照常结束，没有留下正在跑的步骤。
 * 模型是桩；页面只来自本机回环上的夹具服务器；Chrome 是测试自己起的无头实例。
 */
public class BrowserChildStopRealTest {
    static BrowserFixtureServer fixtures;
    static RealChrome chrome;

    @BeforeClass public static void startChrome() throws Exception {
        fixtures = BrowserFixtureServer.start();
        chrome = RealChrome.start();          // 没装 Chrome 的机器上这里整类跳过
    }

    @AfterClass public static void stopChrome() {
        if (chrome != null) chrome.close();
        if (fixtures != null) fixtures.stop();
    }

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    /** 一个主 Agent + 浏览器子 Agent；5 个浏览器工具带着同一个页签句柄（按会话 s1 登记在管理器上），和插件建工具时一样 */
    private final class Rig {
        final BrowserManager manager;
        final BrowserTabHandle handle = new BrowserTabHandle();
        final AgentLoop loop;
        final Workspace ws;
        final Path auditFile;

        Rig(Path work, LlmClient childClient) throws Exception {
            ws = new Workspace(work.toString());
            manager = chrome.manager();
            auditFile = tmp.newFolder("audit").toPath().resolve("audit.jsonl");
            manager.bindAudit(new BrowserAudit(auditFile));   // 审计落在本用例自己的临时目录里
            manager.bindTabHandle("s1", handle);
            ToolRegistry registry = new ToolRegistry();
            registry.register(new BrowserTool(manager, handle));
            registry.register(new BrowserActionTool(manager, ws, handle));
            registry.register(new BrowserEvalTool(manager, handle));
            registry.register(new BrowserScreenshotTool(manager, ws, null, null, null, handle));
            registry.register(new BrowserDebugTool(manager, handle));
            registry.register(new ReadTool(ws));
            ConfirmGate gate = new ConfirmGate(Config.load(work), new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
            gate.setSessionAutoApprove(true);   // 本类验取消，不验 Eval 的逐步确认；生产默认拒绝保持不变
            loop = new AgentLoop(new FakeLlmClient(), registry, new SystemPromptBuilder(null),
                    gate,
                    new AgentUi() { }, null, ws, Session.create(ws.workDir(), "model"));
            // 子 Agent 用单独的模型桩、同一份工具表（和派发时一样：白名单过出来的就是主 Agent 这几个工具对象）
            final LlmClient client = childClient;
            loop.setAgentRuntimeFactory((name, id) -> new AgentRuntime(client, name == null ? "model" : name, 60000, .8, registry, loop.workspace(), true));
        }
    }

    /** 第二问之前卡住（等一个闩锁；被停时线程带着中断标志回来，照样往下交给模型桩）：用来把子 Agent 停在「两步之间」 */
    private static LlmClient blockingSecondAsk(final FakeLlmClient fake, final CountDownLatch secondAsk, final CountDownLatch release) {
        return new LlmClient() {
            final AtomicInteger asks = new AtomicInteger();
            @Override public void streamChat(List<Message> messages, List<JsonObject> tools, StreamHandler handler) throws LlmException {
                if (asks.incrementAndGet() == 2) {
                    secondAsk.countDown();
                    try { release.await(30, TimeUnit.SECONDS); }
                    catch (InterruptedException cut) { Thread.currentThread().interrupt(); }
                }
                fake.streamChat(messages, tools, handler);
            }
            @Override public String completeChat(List<Message> messages, String systemPrompt) throws LlmException { return fake.completeChat(messages, systemPrompt); }
            @Override public StopReviewResponse reviewStop(String input, String systemPrompt) throws LlmException { return fake.reviewStop(input, systemPrompt); }
            @Override public void cancelStopReview(Thread owner) { fake.cancelStopReview(owner); }
            @Override public void cancel() { fake.cancel(); release.countDown(); }
            @Override public void setMaxTokensOverride(int override) { fake.setMaxTokensOverride(override); }
            @Override public void close() { fake.close(); }
        };
    }

    private static JsonObject json(String text) { return JsonParser.parseString(text).getAsJsonObject(); }

    private static ToolCall call(String id, String tool, String arguments) {
        ToolCall c = new ToolCall();
        c.id = id; c.name = tool; c.arguments = arguments;
        return c;
    }

    private static JsonObject args(String... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) o.addProperty(pairs[i], pairs[i + 1]);
        return o;
    }

    private static void eventually(String what, long timeoutMs, Callable<Boolean> condition) throws Exception {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            if (condition.call()) return;
            Thread.sleep(25);
        }
        fail("等不到：" + what);
    }

    private static TaskState.Child onlyChild(AgentLoop loop) {
        List<TaskState.Child> children = loop.session().taskState.childSnapshot();
        return children.isEmpty() ? null : children.get(0);
    }

    private static Callable<Boolean> childNotRunning(final AgentLoop loop) {
        return new Callable<Boolean>() {
            @Override public Boolean call() {
                TaskState.Child child = onlyChild(loop);
                return child != null && !"running".equals(child.status);
            }
        };
    }

    /** 账本里这个子 Agent 的那条记录 */
    private static RuntimeJobRegistry.JobRecord ledgerRecord(AgentLoop loop, String childId) {
        RuntimeJobRegistry jobs = loop.peekRuntimeJobs();
        if (jobs == null) return null;
        for (RuntimeJobRegistry.JobRecord job : jobs.list())
            if (AgentLoop.CHILD_JOB_KIND.equals(job.kind) && childId.equals(job.externalInstanceId)) return job;
        return null;
    }

    private static void launchBrowserChild(Rig r, String description) throws Exception {
        r.loop.session().taskState.begin(description, true);
        String launched = r.loop.runSubAgent(json("{\"description\":\"" + description + "\",\"subagent_type\":\"browser\",\"run_in_background\":true}"));
        assertTrue(launched, launched.contains("childId="));
    }

    /** 卡在 wait_text 上（最多 60 秒）时被停：等待立刻断、子 Agent 很快结束、账本记成已取消、5 个工具的步骤都在、步骤标记清掉、浏览器还能用 */
    @Test public void stoppingABrowserChildCutsTheWaitAndLeavesTheBrowserUsable() throws Exception {
        FakeLlmClient child = new FakeLlmClient();
        Rig r = new Rig(tmp.newFolder("ws").toPath(), child);
        try {
            // 5 个浏览器工具各走一步，最后卡在 wait_text 上
            child.addTurnWithTools(Arrays.asList(call("c1", "Browser",
                    "{\"action\":\"open\",\"url\":\"" + fixtures.url("/plain.html") + "\"}")), "");
            child.addTurnWithTools(Arrays.asList(call("c2", "BrowserEval", "{\"expression\":\"document.title\"}")), "");
            child.addTurnWithTools(Arrays.asList(call("c3", "BrowserScreenshot", "{\"path\":\"browser-downloads/br14.png\"}")), "");
            child.addTurnWithTools(Arrays.asList(call("c4", "BrowserDebug", "{\"action\":\"page\"}")), "");
            child.addTurnWithTools(Arrays.asList(call("c5", "BrowserAction",
                    "{\"action\":\"wait_text\",\"value\":\"__never_appears__\",\"timeoutMs\":60000}")), "");
            child.addTurn("做完了");
            launchBrowserChild(r, "等一个不会出现的字");
            eventually("子 Agent 真的卡在 wait_text 上", 30000, new Callable<Boolean>() {
                @Override public Boolean call() {
                    BrowserTabHandle.Step step = r.manager.inFlightBrowserAction("s1");
                    return step != null && "wait_text".equals(step.label());
                }
            });
            TaskState.Child running = onlyChild(r.loop);
            assertNotNull(running);
            assertEquals("running", running.status);
            assertEquals("browser", running.subagentType);
            RuntimeJobRegistry.JobRecord ledger = ledgerRecord(r.loop, running.id);
            assertNotNull("账本里有这个子任务", ledger);

            long stoppedAt = System.currentTimeMillis();
            assertTrue("子 Agent 在运行：停止请求受理", r.loop.stopSubAgent(running.id));

            eventually("子 Agent 很快结束（不等那 60 秒）", 20000, childNotRunning(r.loop));
            long took = System.currentTimeMillis() - stoppedAt;
            assertTrue("停止在 " + took + " ms 内生效", took < 15000);
            TaskState.Child finished = onlyChild(r.loop);
            assertTrue("子 Agent 记成没做成：" + finished.status, "failed_or_interrupted".equals(finished.status));
            assertTrue("结果里写明是用户手动停的、没有做完：" + finished.result,
                    finished.result.contains("【状态】失败/中断，未完成") && finished.result.contains("用户手动停止子任务")
                            && !finished.result.contains("做完了"));

            RuntimeJobRegistry.JobRecord after = ledgerRecord(r.loop, finished.id);
            assertNotNull(after);
            assertEquals("账本里记成已取消", RuntimeJobRegistry.Status.CANCELLED, after.status);
            assertEquals("只问过模型五次：第五问的工具被打断之后没有再问", 5, child.requests.size());

            eventually("步骤标记清掉", 5000, new Callable<Boolean>() {
                @Override public Boolean call() { return r.manager.inFlightBrowserAction("s1") == null; }
            });
            // 5 个工具各留一步：动作名对得上、前四步成了、被停掉的那一步写明是中断
            List<String> steps = r.manager.recentBrowserSteps("s1");
            String[] labels = {"open", "eval", "screenshot", "debug_page", "wait_text"};
            assertEquals(steps.toString(), labels.length, steps.size());
            for (int i = 0; i < labels.length - 1; i++)
                assertTrue("第 " + (i + 1) + " 步：" + steps.get(i), steps.get(i).startsWith(labels[i] + " ✓ "));
            assertTrue("被停掉的那一步写明是中断：" + steps.get(4), steps.get(4).startsWith("wait_text ✗ 已中断 "));
            assertTrue("步骤里不带参数值：" + steps, !steps.toString().contains("plain.html") && !steps.toString().contains("document.title"));

            ToolResult status = new BrowserTool(r.manager, r.handle).execute(args("action", "status"));
            assertTrue(status.output, status.ok);
            assertEquals("审计文件在本用例的临时目录里", r.auditFile, r.manager.boundAudit().file());
        } finally { r.loop.shutdown(); }
    }

    /** 两步之间（正等着模型回答）被停：照常结束，没有留下正在跑的步骤 */
    @Test public void stoppingBetweenStepsLeavesNoStepInFlight() throws Exception {
        FakeLlmClient child = new FakeLlmClient();
        final CountDownLatch secondAsk = new CountDownLatch(1), release = new CountDownLatch(1);
        Rig r = new Rig(tmp.newFolder("ws").toPath(), blockingSecondAsk(child, secondAsk, release));
        try {
            child.addTurnWithTools(Arrays.asList(call("c1", "Browser",
                    "{\"action\":\"open\",\"url\":\"" + fixtures.url("/plain.html") + "\"}")), "");
            child.addTurn("做完了");
            launchBrowserChild(r, "打开页面");
            assertTrue("子 Agent 停在第二问之前", secondAsk.await(30, TimeUnit.SECONDS));
            TaskState.Child running = onlyChild(r.loop);
            assertNotNull(running);
            assertEquals("running", running.status);
            assertNull("此刻没有正在跑的浏览器动作", r.manager.inFlightBrowserAction("s1"));
            List<String> before = new ArrayList<String>(r.manager.recentBrowserSteps("s1"));
            assertEquals(before.toString(), 1, before.size());

            assertTrue(r.loop.stopSubAgent(running.id));
            eventually("子 Agent 结束", 20000, childNotRunning(r.loop));
            assertNull("没有留下正在跑的步骤", r.manager.inFlightBrowserAction("s1"));
            assertEquals(before, r.manager.recentBrowserSteps("s1"));
            assertEquals("账本里记成已取消", RuntimeJobRegistry.Status.CANCELLED, ledgerRecord(r.loop, running.id).status);
        } finally { release.countDown(); r.loop.shutdown(); }
    }
}
