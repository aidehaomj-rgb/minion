package com.minion.gui.session;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.AgentLoop;
import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.llm.DeepSeekClient;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.LlmException;
import com.minion.core.llm.Message;
import com.minion.core.llm.StopReviewResponse;
import com.minion.core.llm.StreamHandler;
import com.minion.core.llm.Usage;
import com.minion.core.skills.Skill;
import com.minion.core.tools.confirm.ConfirmUi;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * 组合 A P0-1：{@code /btw} 旁路只读问答的<b>生产入口</b>接线（真实 SessionManager / CommandDispatcher /
 * SessionSideChannel，旁路请求打到本机 MockWebServer）。
 *
 * <p>证明四件事：① 主线正在跑时旁支问题也能答完，主线的流不被切断、主线工具不被取消；
 * ② 旁路的提问与回答只进命令回复行，不进 {@code session.messages}、不触发空闲续接；
 * ③ 旁路请求体里<b>没有 tools</b>（写工具、危险 Bash、审批改动在旁路通道里不存在）；
 * ④ 开关关掉时逐字回到接线前的占位提示，且一次请求都不发。
 *
 * <p>不 sleep 计时：主线靠闸门卡住、旁支答案靠回显行出现、回合结束靠运行状态监听器。
 */
public class BtwSideConversationWiringTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final ConfirmUi FAKE_UI = new ConfirmUi() {
        @Override public Decision ask(String message) { return Decision.REJECT; }
    };

    private static final String PLACEHOLDER =
            "旁支提问请使用 task 工具（mode=explore）或 AgentControl side_query：\n/btw 的独立通道随 §8.1 接线";
    private static final String USAGE = "用法: /btw <旁支问题>（不打断主线）";

    /** 主线模型桩：第一轮请求卡在闸门上，直到测试放行；结束核验一律说「回答已完成」 */
    private static final class MainClient implements LlmClient {
        final FakeLlmClient peer = new FakeLlmClient();
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger requests = new AtomicInteger();
        volatile boolean cancelled;
        volatile boolean interrupted;
        volatile List<JsonObject> lastTools;

        @Override public void streamChat(List<Message> messages, List<JsonObject> tools,
                                         StreamHandler handler) throws LlmException {
            requests.incrementAndGet();
            lastTools = tools;
            started.countDown();
            try {
                release.await();
            } catch (InterruptedException woken) {
                interrupted = true;
                Thread.currentThread().interrupt();
                handler.onError(new LlmException(LlmException.Type.OTHER, "主线被中断", false));
                return;
            }
            handler.onContent("主线回答");
            handler.onFinish("stop", new Usage(), null);
        }

        @Override public String completeChat(List<Message> messages, String systemPrompt) throws LlmException {
            return peer.completeChat(messages, systemPrompt);
        }

        @Override public StopReviewResponse reviewStop(String input, String systemPrompt) throws LlmException {
            peer.stopKind = "answer";
            peer.stopStatuses.add("completed");
            return peer.reviewStop(input, systemPrompt);
        }

        @Override public void cancel() { cancelled = true; }

        @Override public void cancelStreamOf(Thread owner) { cancelled = true; }
    }

    /** 会话管理器：主线用闸门桩；旁路线程上的 newLlm 给一个指向本机 MockWebServer 的真实客户端 */
    private static final class Manager extends SessionManager {
        final MainClient main = new MainClient();
        final MockWebServer side = new MockWebServer();

        Manager(Config config, Path jar, WorkspaceManager ws, ModelManager models) throws Exception {
            super(FAKE_UI, config, jar, ws, models, new ArrayList<Skill>(), null, null);
            side.start();
        }

        @Override public LlmClient newLlm(ModelConfig mc) {
            if (Thread.currentThread().getName().startsWith("minion-side-conversation"))
                return new DeepSeekClient(side.url("/").toString(), "side-key", "side-model", false, null, "deepseek");
            return main;
        }
    }

    /** 记运行状态的变化：等回合结束靠它，不靠计时 */
    private static final class RunningLog implements SessionManager.Listener {
        final CountDownLatch idle = new CountDownLatch(1);
        final List<String> errors = new ArrayList<String>();
        private boolean running;
        @Override public void onSessionRunningChanged(SessionHandle h, boolean value) {
            if (value) running = true;
            else if (running) idle.countDown();
        }
        @Override public void onSessionTitleChanged(SessionHandle h) { }
        @Override public void onSessionActivated(SessionHandle h) { }
        @Override public void onWorkspaceChanged() { }
        @Override public void onError(String message) { errors.add(message); }
    }

    private Manager manager;

    @After public void cleanup() throws Exception {
        if (manager != null) {
            manager.main.release.countDown();
            manager.shutdown();
            manager.side.shutdown();
        }
    }

    private SessionHandle open(String configOverrides) throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config.load(jar);                                   // 生成外部配置
        if (configOverrides != null) {
            Path file = jar.resolve("config.properties");
            Files.write(file, (new String(Files.readAllBytes(file), StandardCharsets.UTF_8) + "\n" + configOverrides)
                    .getBytes(StandardCharsets.UTF_8));
        }
        WorkspaceManager ws = WorkspaceManager.load(jar);
        Path workDir = tmp.newFolder("work").toPath();
        Files.createDirectories(workDir.resolve(".minion").resolve("skills"));
        assertTrue(ws.add("ws", workDir.toString(), null, ".minion/skills"));
        assertTrue(ws.setCurrent("ws"));
        manager = new Manager(Config.load(jar), jar, ws, ModelManager.load(jar));
        return manager.createSession("旁支问答");
    }

    private static String sse(String content) {
        return "data: {\"choices\":[{\"delta\":{\"content\":\"" + content + "\"}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: [DONE]\n\n";
    }

    private static MockResponse sseResponse(String content) {
        return new MockResponse().setHeader("Content-Type", "text/event-stream").setBody(sse(content));
    }

    private static List<String> systemLines(SessionHandle h) {
        List<String> out = new ArrayList<String>();
        for (EventList.Ev e : h.controller.eventList().snapshot())
            if (e.kind == EventList.Kind.SYSTEM && e.text != null) out.add(e.text);
        return out;
    }

    private static boolean containsLine(List<String> lines, String fragment) {
        for (String line : lines) if (line.contains(fragment)) return true;
        return false;
    }

    /** 主线消息历史的可比较快照（角色 + 正文） */
    private static List<String> transcript(SessionHandle h) {
        List<String> out = new ArrayList<String>();
        for (Message m : h.session.messages) out.add(m.role + "|" + m.content);
        return out;
    }

    private static void await(java.util.function.BooleanSupplier condition, String what) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(10);
        }
        fail("超时：" + what + "；系统行=" + (what));
    }

    /** 旁路请求体的只读边界：没有 tools / tool_choice，消息只有 system + user 两条。返回请求体原文 */
    private static String assertReadOnlyRequest(RecordedRequest request) {
        assertNotNull("旁路请求真的发出去了", request);
        String raw = request.getBody().readUtf8();
        JsonObject body = JsonParser.parseString(raw).getAsJsonObject();
        assertFalse("旁路请求不带任何工具 schema：" + raw, body.has("tools"));
        assertFalse("旁路请求不指定工具选择：" + raw, body.has("tool_choice"));
        assertFalse("旁路请求不使用结构化探针", body.has("response_format"));
        JsonArray messages = body.getAsJsonArray("messages");
        assertNotNull("旁路请求带消息", messages);
        assertEquals("旁路只带系统提示 + 一条提问，不带主线历史", 2, messages.size());
        for (JsonElement element : messages) {
            String role = element.getAsJsonObject().get("role").getAsString();
            assertTrue("旁路消息只有 system / user：" + role, "system".equals(role) || "user".equals(role));
        }
        assertTrue("系统提示写明不提供任何工具", raw.contains("本次请求不提供任何工具"));
        assertTrue("只给主线的目标与必要背景", raw.contains("当前任务背景"));
        return raw;
    }

    @Test public void sideQuestionAnswersWhileTheMainTurnRunsAndStaysOutOfTheMainHistory() throws Exception {
        SessionHandle h = open(null);
        final AtomicInteger resumeRequests = new AtomicInteger();
        h.loop.setParentResumeRequester(new AgentLoop.ParentResumeRequester() {
            @Override public boolean requestParentResume(String sessionId, long executionGeneration) {
                resumeRequests.incrementAndGet();
                return false;
            }
        });
        RunningLog log = new RunningLog();
        manager.addListener(log);

        manager.send(h, "主线任务");
        assertTrue("主线回合已经发出第一个请求", manager.main.started.await(20, TimeUnit.SECONDS));
        assertTrue("主线正在跑", h.running);
        assertNotNull("主线请求带工具 schema（对照：旁路不带）", manager.main.lastTools);
        assertFalse("主线请求确实带工具", manager.main.lastTools.isEmpty());

        List<String> before = transcript(h);
        manager.side.enqueue(sseResponse("旁支答案"));

        manager.dispatchCommand(h, "/btw 旁支问题是什么");
        assertTrue("命令立刻回一句已发出", containsLine(systemLines(h), "旁支问题已发出（不打断主线）"));
        await(() -> containsLine(systemLines(h), "【旁支】旁支问题是什么"), "旁支答案回显");
        assertTrue("答案走既有的命令回复行", containsLine(systemLines(h), "旁支答案"));

        // 主线不受影响：没被取消、没被中断、还在跑、请求数没变
        assertEquals("旁路不额外发主线请求", 1, manager.main.requests.get());
        assertFalse("旁路不取消主线的流", manager.main.cancelled);
        assertFalse("旁路不中断主线线程", manager.main.interrupted);
        assertTrue("主线仍在跑", h.running);
        assertEquals("旁路不写主线消息历史", before, transcript(h));
        assertEquals("旁路不触发空闲续接", 0, resumeRequests.get());

        // 只读边界：旁路请求体里没有 tools
        String sideBody = assertReadOnlyRequest(manager.side.takeRequest(10, TimeUnit.SECONDS));
        assertTrue("旁路请求带着这个问题", sideBody.contains("旁支问题是什么"));
        assertEquals("只发了一次旁路请求", 1, manager.side.getRequestCount());

        // 放行主线：主线正常跑完，旁路内容始终不在历史里
        manager.main.release.countDown();
        assertTrue("主线回合跑完", log.idle.await(20, TimeUnit.SECONDS));
        assertFalse(h.running);
        String history = String.join("\n", transcript(h));
        assertTrue("主线内容进了历史", history.contains("主线任务"));
        assertFalse("旁路提问不进主线历史", history.contains("旁支问题是什么"));
        assertFalse("旁路回答不进主线历史", history.contains("旁支答案"));
        assertEquals("旁路全程不触发空闲续接", 0, resumeRequests.get());
        assertTrue("主线没有报错", log.errors.isEmpty());
    }

    @Test public void sideFailureOnlyTouchesTheCommandLineAndMasksTheSecret() throws Exception {
        SessionHandle h = open(null);
        List<String> before = transcript(h);
        manager.side.enqueue(new MockResponse().setResponseCode(401)
                .setBody("{\"error\":{\"message\":\"invalid api_key: sk-side-secret-value-1234567890\"}}"));

        manager.dispatchCommand(h, "/btw 会失败的问题");
        await(() -> containsLine(systemLines(h), "旁支提问失败（主线不受影响）"), "旁路失败回显");
        String line = "";
        for (String candidate : systemLines(h))
            if (candidate.contains("旁支提问失败（主线不受影响）")) line = candidate;
        assertTrue("失败挂在这个问题下面", line.startsWith("【旁支】会失败的问题"));
        assertFalse("失败原因里的凭据不外泄：" + line, line.contains("sk-side-secret-value-1234567890"));
        assertEquals("失败不写主线消息历史", before, transcript(h));
        assertEquals("失败只发一次请求", 1, manager.side.getRequestCount());
        assertReadOnlyRequest(manager.side.takeRequest(10, TimeUnit.SECONDS));
    }

    @Test public void switchOffRestoresTheVerbatimPlaceholderAndSendsNothing() throws Exception {
        SessionHandle h = open("agent.sideConversation.enabled=false");
        manager.dispatchCommand(h, "/btw 旁支问题是什么");
        List<String> lines = systemLines(h);
        assertTrue("逐字回到接线前的占位提示：" + lines, lines.contains(PLACEHOLDER));
        assertEquals("开关关掉时一次请求都不发", 0, manager.side.getRequestCount());

        manager.dispatchCommand(h, "/btw");
        assertTrue("没有问题时给用法", systemLines(h).contains(USAGE));
        assertEquals(0, manager.side.getRequestCount());
    }

    @Test public void emptyQuestionGivesTheUsageAndSendsNothing() throws Exception {
        SessionHandle h = open(null);
        manager.dispatchCommand(h, "/btw");
        assertTrue("没有问题时给用法", systemLines(h).contains(USAGE));
        assertEquals(0, manager.side.getRequestCount());
    }

    // ===== 会话删除 / 应用退出：旁路服务随会话关闭 =====

    /** 旁路请求挂在服务端不回（在途），返回旁路服务 */
    private com.minion.core.agent.SideConversationService startHangingSideQuestion(SessionHandle h) throws Exception {
        manager.side.enqueue(new MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.NO_RESPONSE));
        manager.dispatchCommand(h, "/btw 卡住的旁支问题");
        assertNotNull("旁路请求已经发出、服务端不回", manager.side.takeRequest(10, TimeUnit.SECONDS));
        com.minion.core.agent.SideConversationService side = h.sideConversation;
        assertNotNull(side);
        await(() -> side.inFlight() == 1, "旁路请求进入在途");
        return side;
    }

    @Test public void deletingTheSessionClosesTheSideConversationAndCancelsItsInFlightRequest() throws Exception {
        SessionHandle h = open(null);
        com.minion.core.agent.SideConversationService side = startHangingSideQuestion(h);
        assertFalse(side.isClosed());

        manager.deleteSession(h);

        assertTrue("删除会话时关闭了旁路服务", side.isClosed());
        await(() -> side.inFlight() == 0, "在途的旁路请求收掉（不等 120 秒超时）");
        assertFalse("因关闭而中断的请求不回显", containsLine(systemLines(h), "旁支提问超时"));
        assertFalse(containsLine(systemLines(h), "旁支提问失败"));
        assertEquals(com.minion.core.agent.SideConversationService.CLOSED, side.command("删除之后的问题"));
        assertEquals("关闭后不再发旁路请求", 1, manager.side.getRequestCount());
    }

    @Test public void shutdownClosesTheSideConversationOfEverySession() throws Exception {
        SessionHandle h = open(null);
        com.minion.core.agent.SideConversationService side = startHangingSideQuestion(h);

        manager.shutdown();

        assertTrue("应用退出时关闭了旁路服务", side.isClosed());
        await(() -> side.inFlight() == 0, "在途的旁路请求收掉（不等 120 秒超时）");
        assertFalse("因关闭而中断的请求不回显", containsLine(systemLines(h), "旁支提问超时"));
        assertEquals(com.minion.core.agent.SideConversationService.CLOSED, side.command("退出之后的问题"));
        assertEquals(1, manager.side.getRequestCount());
    }
}
