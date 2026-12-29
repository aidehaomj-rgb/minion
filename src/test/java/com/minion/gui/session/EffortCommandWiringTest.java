package com.minion.gui.session;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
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
import com.minion.core.skills.Skill;
import com.minion.core.tools.confirm.ConfirmUi;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * 组合 A P0-2：{@code /effort} 的<b>生产入口</b>接线（真实 SessionManager / CommandDispatcher / AgentLoop，
 * 主线请求由真实 {@link DeepSeekClient} 打到本机 MockWebServer）。
 *
 * <p>证明：① 覆盖只写当前会话（会话字段），下一轮请求体里的 {@code reasoning_effort} 才变，在途的流不被打断；
 * ② {@code inherit} 恢复成模型配置的档位；未知参数只给用法、原覆盖不变；③ 不写全局 model.json / config.properties；
 * ④ 当前模型本来就不发力度字段时（没开深度思考），覆盖只记录在会话里并如实说明。
 *
 * <p>不 sleep 计时：主线第一轮靠闸门卡住，等回合结束靠「请求数到了 + 不在运行」。
 */
public class EffortCommandWiringTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final ConfirmUi FAKE_UI = new ConfirmUi() {
        @Override public Decision ask(String message) { return Decision.REJECT; }
    };

    private static final String USAGE =
            "用法: /effort [low|medium|high|xhigh|max|inherit]（不带参数 = 查看当前生效档位）";
    private static final String NOTICE =
            "注意: 当前模型未开启深度思考或按 OpenAI 标准发送，力度参数不会随请求发出，这里只记录本会话的档位";

    /**
     * 主线客户端：流式请求走真实 DeepSeekClient（请求体是真的），结束核验 / 标题等旁路走脚本化桩。
     * 记录「在途的流是否被取消」：只有流还在飞的时候被 cancel / cancelStreamOf 才算数。
     */
    private static final class StreamingClient implements LlmClient {
        final DeepSeekClient real;
        final FakeLlmClient peer = new FakeLlmClient();
        volatile boolean inFlight;
        volatile boolean cancelledWhileInFlight;

        StreamingClient(LlmClient real) {
            this.real = (DeepSeekClient) real;
        }

        @Override public void streamChat(List<Message> messages, List<JsonObject> tools,
                                         StreamHandler handler) throws LlmException {
            inFlight = true;
            try {
                real.streamChat(messages, tools, handler);
            } finally {
                inFlight = false;
            }
        }

        @Override public void streamChatWithoutThinking(List<Message> messages, List<JsonObject> tools,
                                                        StreamHandler handler) throws LlmException {
            inFlight = true;
            try {
                real.streamChatWithoutThinking(messages, tools, handler);
            } finally {
                inFlight = false;
            }
        }

        @Override public String completeChat(List<Message> messages, String systemPrompt) throws LlmException {
            return peer.completeChat(messages, systemPrompt);
        }

        @Override public StopReviewResponse reviewStop(String input, String systemPrompt) throws LlmException {
            peer.stopKind = "answer";
            peer.stopStatuses.add("completed");
            return peer.reviewStop(input, systemPrompt);
        }

        @Override public String providerName() { return real.providerName(); }

        @Override public void cancel() {
            if (inFlight) cancelledWhileInFlight = true;
            real.cancel();
        }

        @Override public void cancelStreamOf(Thread owner) {
            if (inFlight) cancelledWhileInFlight = true;
            real.cancelStreamOf(owner);
        }

        @Override public void setMaxTokensOverride(int override) { real.setMaxTokensOverride(override); }

        @Override public void setSuppressImages(boolean suppress) { real.setSuppressImages(suppress); }

        @Override public void setReasoningEffortOverride(String effort) { real.setReasoningEffortOverride(effort); }

        @Override public void close() { real.close(); }
    }

    private static final class Manager extends SessionManager {
        final MockWebServer server = new MockWebServer();
        final CountDownLatch firstArrived = new CountDownLatch(1);
        final CountDownLatch releaseFirst = new CountDownLatch(1);
        final AtomicInteger requests = new AtomicInteger();
        final List<String> bodies = java.util.Collections.synchronizedList(new ArrayList<String>());
        volatile StreamingClient client;

        Manager(Config config, Path jar, WorkspaceManager ws, ModelManager models) throws Exception {
            super(FAKE_UI, config, jar, ws, models, new ArrayList<Skill>(), null, null);
            server.start();
            server.setDispatcher(new Dispatcher() {
                @Override public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
                    int n = requests.incrementAndGet();
                    bodies.add(request.getBody().readUtf8());   // 先记请求体：闸门卡着的时候测试要看的就是这份
                    if (n == 1) {
                        firstArrived.countDown();
                        releaseFirst.await(30, TimeUnit.SECONDS);
                    }
                    return new MockResponse().setHeader("Content-Type", "text/event-stream")
                            .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"回答" + n + "\"}}]}\n\n"
                                    + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                                    + "data: [DONE]\n\n");
                }
            });
        }

        @Override public LlmClient newLlm(ModelConfig mc) {
            // 整个会话共用一个客户端实例（生产里同一模型也只建一次）：断言「在途的流没被取消」看的就是它。
            // 客户端由生产工厂按会话的模型配置建（只把地址和密钥指到本机）：thinking 与力度档位都来自 mc
            if (client == null) {
                ModelConfig toServer = mc.copy();
                toServer.url = server.url("/").toString();
                toServer.apiKey = "test-key";
                client = new StreamingClient(super.newLlm(toServer));
            }
            return client;
        }
    }

    private static final class ErrorLog implements SessionManager.Listener {
        final List<String> errors = new ArrayList<String>();
        @Override public void onSessionRunningChanged(SessionHandle h, boolean running) { }
        @Override public void onSessionTitleChanged(SessionHandle h) { }
        @Override public void onSessionActivated(SessionHandle h) { }
        @Override public void onWorkspaceChanged() { }
        @Override public void onError(String message) { errors.add(message); }
    }

    private Manager manager;
    private Path jar;
    private ErrorLog log;

    @After public void cleanup() throws Exception {
        if (manager != null) {
            manager.releaseFirst.countDown();
            manager.shutdown();
            manager.server.shutdown();
        }
    }

    private SessionHandle open(boolean thinking) throws Exception {
        jar = tmp.newFolder("jar").toPath();
        Config.load(jar);
        WorkspaceManager ws = WorkspaceManager.load(jar);
        Path workDir = tmp.newFolder("work").toPath();
        Files.createDirectories(workDir.resolve(".minion").resolve("skills"));
        assertTrue(ws.add("ws", workDir.toString(), null, ".minion/skills"));
        assertTrue(ws.setCurrent("ws"));
        ModelManager models = ModelManager.load(jar);
        ModelConfig mc = models.current();
        assertNotNull("生成了默认模型", mc);
        // 内存里的模型配置改成已知的档位（不落盘：/effort 不许写 model.json，测试结尾会比对文件字节）
        mc.modelName = "main-model";
        mc.provider = "deepseek";
        mc.thinking = thinking;
        mc.reasoningEffort = "max";
        manager = new Manager(Config.load(jar), jar, ws, models);
        log = new ErrorLog();
        manager.addListener(log);
        return manager.createSession("推理力度");
    }

    private static List<String> systemLines(SessionHandle h) {
        List<String> out = new ArrayList<String>();
        for (EventList.Ev e : h.controller.eventList().snapshot())
            if (e.kind == EventList.Kind.SYSTEM && e.text != null) out.add(e.text);
        return out;
    }

    private static String lastSystemLineContaining(SessionHandle h, String fragment) {
        String found = null;
        for (String line : systemLines(h)) if (line.contains(fragment)) found = line;
        assertNotNull("系统行里应有「" + fragment + "」：" + systemLines(h), found);
        return found;
    }

    private static void await(java.util.function.BooleanSupplier condition, String what) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(10);
        }
        fail("超时：" + what);
    }

    /** 发一轮并等它跑完：先等请求到了服务器，再等会话不在运行 */
    private void sendAndAwait(SessionHandle h, String text, int expectedRequests) throws Exception {
        manager.send(h, text);
        await(() -> manager.server.getRequestCount() >= expectedRequests, "第 " + expectedRequests + " 个请求到达");
        await(() -> !h.running, "回合结束");
    }

    /** 某个用户问题对应的主线请求体（流式）；expectedRequests = 到这一步为止服务器应收到的请求总数 */
    private JsonObject streamRequestFor(String userText, int expectedRequests) throws Exception {
        await(() -> manager.bodies.size() >= expectedRequests, "已收到 " + expectedRequests + " 个请求");
        List<JsonObject> bodies = new ArrayList<JsonObject>();
        synchronized (manager.bodies) {
            for (String raw : manager.bodies) {
                JsonObject body = JsonParser.parseString(raw).getAsJsonObject();
                if (raw.contains(userText) && body.has("stream") && body.get("stream").getAsBoolean()) bodies.add(body);
            }
        }
        assertEquals("「" + userText + "」只发了一次主线请求", 1, bodies.size());
        return bodies.get(0);
    }

    private static String effortOf(JsonObject body) {
        return body.has("reasoning_effort") ? body.get("reasoning_effort").getAsString() : null;
    }

    private static boolean historyHas(SessionHandle h, String text) {
        for (Message m : h.session.messages) if (text.equals(m.content)) return true;
        return false;
    }

    @Test public void overrideAppliesToTheNextRoundOnlyAndNeverInterruptsTheInFlightStream() throws Exception {
        SessionHandle h = open(true);
        byte[] modelJsonBefore = Files.readAllBytes(jar.resolve("model.json"));
        byte[] configBefore = Files.readAllBytes(jar.resolve("config.properties"));

        // 第一轮卡在闸门上：请求已发出、回合正在跑
        manager.send(h, "第一条");
        assertTrue("第一轮请求已发出", manager.firstArrived.await(20, TimeUnit.SECONDS));
        assertTrue("回合正在跑", h.running);

        // 不带参数：看当前生效档位（inherit + 当前模型 + 有效档位用法）
        manager.dispatchCommand(h, "/effort");
        String status = lastSystemLineContaining(h, "当前生效档位");
        assertEquals("当前模型: main-model\n当前生效档位: max（inherit：沿用模型配置）\n" + USAGE, status);
        assertNull("查看不改覆盖", h.session.reasoningEffortOverride);

        // 带档位：只写会话字段，在途的流不受影响
        manager.dispatchCommand(h, "/effort low");
        assertEquals("本会话推理力度已设为 low（下一轮请求生效；不打断在途的流，不改全局模型配置）",
                lastSystemLineContaining(h, "本会话推理力度已设为 low"));
        assertEquals("low", h.session.reasoningEffortOverride);
        assertFalse("在途的流没有被取消", manager.client.cancelledWhileInFlight);
        assertEquals("命令本身不发请求", 1, manager.server.getRequestCount());
        assertTrue("主线仍在跑", h.running);
        assertEquals("第一条请求仍按模型配置的档位发出（在途的流不受 /effort 影响）", "max",
                effortOf(streamRequestFor("第一条", 1)));

        // 放行：第一轮正常跑完
        manager.releaseFirst.countDown();
        await(() -> !h.running, "第一轮结束");
        assertTrue("第一轮的回答完整进了历史（流没被切断）", historyHas(h, "回答1"));
        assertFalse(manager.client.cancelledWhileInFlight);
        assertEquals("回合结束不丢覆盖", "low", h.session.reasoningEffortOverride);

        // 第二轮：请求体里才带上覆盖
        sendAndAwait(h, "第二条", 2);
        assertEquals("下一轮请求带上覆盖", "low", effortOf(streamRequestFor("第二条", 2)));

        // 未知参数：只给用法，原覆盖不变，也不发请求
        manager.dispatchCommand(h, "/effort turbo");
        assertEquals("未知档位「turbo」，本会话的推理力度覆盖未改动\n" + USAGE,
                lastSystemLineContaining(h, "未知档位「turbo」"));
        assertEquals("low", h.session.reasoningEffortOverride);
        manager.dispatchCommand(h, "/effort");
        assertEquals("当前模型: main-model\n当前生效档位: low（本会话覆盖；模型配置为 max）\n" + USAGE,
                lastSystemLineContaining(h, "本会话覆盖"));
        assertEquals("命令不发请求", 2, manager.server.getRequestCount());

        // inherit：恢复成模型配置的档位
        manager.dispatchCommand(h, "/effort inherit");
        assertEquals("已恢复为模型配置的默认档位: max（下一轮请求生效；不改全局模型配置）",
                lastSystemLineContaining(h, "已恢复为模型配置的默认档位"));
        assertNull(h.session.reasoningEffortOverride);
        sendAndAwait(h, "第三条", 3);
        assertEquals("inherit 之后回到模型配置", "max", effortOf(streamRequestFor("第三条", 3)));

        // 全程不写全局配置
        assertArrayEquals("model.json 没被改", modelJsonBefore, Files.readAllBytes(jar.resolve("model.json")));
        assertArrayEquals("config.properties 没被改", configBefore, Files.readAllBytes(jar.resolve("config.properties")));
        assertTrue("没有报错：" + log.errors, log.errors.isEmpty());
    }

    @Test public void thinkingOffRecordsTheOverrideButSendsNothingAndSaysSo() throws Exception {
        SessionHandle h = open(false);
        manager.dispatchCommand(h, "/effort high");
        assertEquals("本会话推理力度已设为 high（下一轮请求生效；不打断在途的流，不改全局模型配置）\n" + NOTICE,
                lastSystemLineContaining(h, "本会话推理力度已设为 high"));
        assertEquals("覆盖照样记在会话里", "high", h.session.reasoningEffortOverride);

        // 第一条请求被闸门卡住：等它到了再放行
        manager.send(h, "第一条");
        assertTrue("第一轮请求已发出", manager.firstArrived.await(20, TimeUnit.SECONDS));
        manager.releaseFirst.countDown();
        await(() -> !h.running, "回合结束");
        JsonObject body = streamRequestFor("第一条", 1);
        assertNull("没开深度思考：请求里没有力度字段", effortOf(body));
        assertFalse(body.has("thinking"));

        manager.dispatchCommand(h, "/effort");
        assertEquals("当前模型: main-model\n当前生效档位: high（本会话覆盖；模型配置为 max）\n" + NOTICE + "\n" + USAGE,
                lastSystemLineContaining(h, "本会话覆盖"));
        assertEquals("命令不发请求", 1, manager.server.getRequestCount());
        assertTrue("没有报错：" + log.errors, log.errors.isEmpty());
    }
}
