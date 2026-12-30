package com.minion.gui.session;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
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
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/**
 * 2.4.46 组合 1：{@code agent.sideConversation.readTools} 的<b>生产入口</b>接线（真实 SessionManager /
 * CommandDispatcher / SessionSideChannel，旁路请求打到本机 MockWebServer，文件只建在临时目录里）。
 *
 * <p>证明：① 开关不写时旁路请求与 2.4.45 逐字相同——没有 tools、系统提示是原来那一句；
 * ② 开关打开后旁路请求只带四类只读工具的 schema，模型调用 Read 后拿到的结果里有工作区文件的内容；
 * ③ 旁路里出现的工具调用与结果都不进 {@code session.messages}；
 * ④ 旁路没提供的工具（写文件）绝不执行，工作区之外的文件读不到。
 */
public class SideConversationReadToolsWiringTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final ConfirmUi FAKE_UI = new ConfirmUi() {
        @Override public Decision ask(String message) { return Decision.REJECT; }
    };

    /** 主线模型桩：请求一发出就给出最终回答 */
    private static final class MainClient implements LlmClient {
        final FakeLlmClient peer = new FakeLlmClient();

        @Override public void streamChat(List<Message> messages, List<JsonObject> tools,
                                         StreamHandler handler) throws LlmException {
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
    }

    /** 会话管理器：主线用桩；旁路线程上的 newLlm 给一个指向本机 MockWebServer 的真实客户端 */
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

    private Manager manager;
    private Path workDir;

    @After public void cleanup() throws Exception {
        if (manager != null) {
            manager.shutdown();
            manager.side.shutdown();
        }
    }

    private SessionHandle open(String configOverrides) throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config.load(jar);
        if (configOverrides != null) {
            Path file = jar.resolve("config.properties");
            Files.write(file, (new String(Files.readAllBytes(file), StandardCharsets.UTF_8) + "\n" + configOverrides)
                    .getBytes(StandardCharsets.UTF_8));
        }
        WorkspaceManager ws = WorkspaceManager.load(jar);
        workDir = tmp.newFolder("work").toPath();
        Files.createDirectories(workDir.resolve(".minion").resolve("skills"));
        assertTrue(ws.add("ws", workDir.toString(), null, ".minion/skills"));
        assertTrue(ws.setCurrent("ws"));
        manager = new Manager(Config.load(jar), jar, ws, ModelManager.load(jar));
        return manager.createSession("旁支只读工具");
    }

    private static String sse(String content) {
        return "data: {\"choices\":[{\"delta\":{\"content\":\"" + content + "\"}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: [DONE]\n\n";
    }

    private static MockResponse textResponse(String content) {
        return new MockResponse().setHeader("Content-Type", "text/event-stream").setBody(sse(content));
    }

    /** 一帧带 tool_calls 的流（DeepSeek 形态：工具名与参数在 delta.tool_calls[0].function 里） */
    private static MockResponse toolCallResponse(String id, String name, JsonObject arguments) {
        JsonObject function = new JsonObject();
        function.addProperty("name", name);
        function.addProperty("arguments", arguments.toString());
        JsonObject call = new JsonObject();
        call.addProperty("index", 0);
        call.addProperty("id", id);
        call.addProperty("type", "function");
        call.add("function", function);
        JsonArray calls = new JsonArray();
        calls.add(call);
        JsonObject delta = new JsonObject();
        delta.add("tool_calls", calls);
        JsonObject choice = new JsonObject();
        choice.add("delta", delta);
        JsonArray choices = new JsonArray();
        choices.add(choice);
        JsonObject frame = new JsonObject();
        frame.add("choices", choices);
        return new MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                "data: " + frame + "\n\n"
                        + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\n"
                        + "data: [DONE]\n\n");
    }

    private static JsonObject args(String name, String value) {
        JsonObject args = new JsonObject();
        args.addProperty(name, value);
        return args;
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
        fail("超时：" + what);
    }

    private static JsonObject body(RecordedRequest request) {
        assertNotNull("旁路请求真的发出去了", request);
        return JsonParser.parseString(request.getBody().readUtf8()).getAsJsonObject();
    }

    private static List<String> toolNames(JsonObject body) {
        List<String> names = new ArrayList<String>();
        for (JsonElement tool : body.getAsJsonArray("tools"))
            names.add(tool.getAsJsonObject().getAsJsonObject("function").get("name").getAsString());
        return names;
    }

    private static JsonObject message(JsonObject body, int index) {
        return body.getAsJsonArray("messages").get(index).getAsJsonObject();
    }

    @Test public void switchUnsetKeepsTheToolFreeRequestExactlyAsBefore() throws Exception {
        SessionHandle h = open(null);
        manager.side.enqueue(textResponse("旁支答案"));

        manager.dispatchCommand(h, "/btw note.txt 里写了什么");
        await(() -> containsLine(systemLines(h), "【旁支】note.txt 里写了什么"), "旁支答案回显");
        assertTrue("答案来自模型自己的回答", containsLine(systemLines(h), "旁支答案"));

        JsonObject body = body(manager.side.takeRequest(10, TimeUnit.SECONDS));
        assertEquals("只发了一次旁路请求", 1, manager.side.getRequestCount());
        assertFalse("请求体里没有 tools", body.has("tools"));
        assertFalse("请求体里没有 tool_choice", body.has("tool_choice"));
        assertEquals("系统提示 + 一条提问", 2, body.getAsJsonArray("messages").size());
        assertEquals("系统提示仍是原来那一句", SessionSideChannel.SYSTEM_PROMPT,
                message(body, 0).get("content").getAsString());
        assertTrue("写明不提供任何工具", message(body, 0).get("content").getAsString().contains("本次请求不提供任何工具"));
        assertFalse("没有换成带工具的那句提示", message(body, 0).get("content").getAsString().contains("本次请求提供只读工具"));
    }

    @Test public void switchOnOffersOnlyTheFourReadToolsAndFeedsTheFileContentBack() throws Exception {
        SessionHandle h = open("agent.sideConversation.readTools=true");
        Path note = workDir.resolve("note.txt");
        Files.write(note, "旁支标记: SIDE-CONTENT-42\n".getBytes(StandardCharsets.UTF_8));
        manager.side.enqueue(toolCallResponse("call_read_1", "Read", args("path", "note.txt")));
        manager.side.enqueue(textResponse("note.txt 里写着 SIDE-CONTENT-42"));
        List<String> before = transcript(h);

        manager.dispatchCommand(h, "/btw note.txt 里写了什么");
        await(() -> containsLine(systemLines(h), "【旁支】note.txt 里写了什么"), "旁支答案回显");
        assertTrue("答案带着文件里的内容", containsLine(systemLines(h), "SIDE-CONTENT-42"));
        assertEquals("旁路不写主线消息历史", before, transcript(h));

        assertEquals("一次工具调用 + 一次最终回答", 2, manager.side.getRequestCount());
        JsonObject first = body(manager.side.takeRequest(10, TimeUnit.SECONDS));
        assertTrue("请求带上了工具 schema", first.has("tools"));
        List<String> offered = toolNames(first);
        for (String name : new String[]{"Read", "Glob", "Grep", "Knowledge"})
            assertTrue("四类只读工具都在：" + offered, offered.contains(name));
        for (String name : offered)
            assertTrue("只有四类只读工具：" + offered,
                    "Read".equals(name) || "Glob".equals(name) || "Grep".equals(name) || "Knowledge".equals(name));
        assertFalse("不指定工具选择（由模型决定要不要用）", first.has("tool_choice"));
        assertEquals("系统提示 + 一条提问，不带主线历史", 2, first.getAsJsonArray("messages").size());
        assertEquals("带工具时用另一句系统提示", com.minion.core.agent.SideConversationReadTools.SYSTEM_PROMPT,
                message(first, 0).get("content").getAsString());
        assertFalse("原提示里的「不提供任何工具」没有带过来",
                message(first, 0).get("content").getAsString().contains("本次请求不提供任何工具"));

        JsonObject second = body(manager.side.takeRequest(10, TimeUnit.SECONDS));
        assertEquals("系统提示 + 提问 + 工具调用 + 工具结果", 4, second.getAsJsonArray("messages").size());
        JsonObject call = message(second, 2);
        assertEquals("assistant", call.get("role").getAsString());
        JsonObject sent = call.getAsJsonArray("tool_calls").get(0).getAsJsonObject();
        assertEquals("call_read_1", sent.get("id").getAsString());
        assertEquals("Read", sent.getAsJsonObject("function").get("name").getAsString());
        JsonObject result = message(second, 3);
        assertEquals("tool", result.get("role").getAsString());
        assertEquals("call_read_1", result.get("tool_call_id").getAsString());
        assertTrue("工具结果里是文件内容：" + result.get("content").getAsString(),
                result.get("content").getAsString().contains("SIDE-CONTENT-42"));
    }

    @Test public void aToolTheSideChannelDoesNotOfferIsNeverExecuted() throws Exception {
        SessionHandle h = open("agent.sideConversation.readTools=true");
        manager.side.enqueue(toolCallResponse("call_write_1", "Write", args("path", "written-by-btw.txt")));
        manager.side.enqueue(textResponse("我无法写入文件"));

        manager.dispatchCommand(h, "/btw 帮我写一个文件");
        await(() -> containsLine(systemLines(h), "【旁支】帮我写一个文件"), "旁支答案回显");

        assertEquals(2, manager.side.getRequestCount());
        JsonObject first = body(manager.side.takeRequest(10, TimeUnit.SECONDS));
        assertFalse("写工具的 schema 不在请求里", toolNames(first).contains("Write"));
        JsonObject second = body(manager.side.takeRequest(10, TimeUnit.SECONDS));
        JsonObject result = message(second, 3);
        assertEquals("call_write_1", result.get("tool_call_id").getAsString());
        assertTrue("模型只得到一句拒绝：" + result.get("content").getAsString(),
                result.get("content").getAsString().contains("旁路不提供工具 Write"));
        assertFalse("工作区里没有多出文件", Files.exists(workDir.resolve("written-by-btw.txt")));
    }

    @Test public void aFileOutsideTheWorkspaceCannotBeReadThroughTheSideChannel() throws Exception {
        SessionHandle h = open("agent.sideConversation.readTools=true");
        Path outside = tmp.newFolder("outside").toPath().resolve("secret-marker.txt");
        Files.write(outside, "OUTSIDE-MARKER".getBytes(StandardCharsets.UTF_8));
        manager.side.enqueue(toolCallResponse("call_read_1", "Read", args("path", outside.toString())));
        manager.side.enqueue(textResponse("我读不到这个文件"));

        manager.dispatchCommand(h, "/btw 临时目录外的文件写了什么");
        await(() -> containsLine(systemLines(h), "【旁支】临时目录外的文件写了什么"), "旁支答案回显");

        assertEquals(2, manager.side.getRequestCount());
        body(manager.side.takeRequest(10, TimeUnit.SECONDS));
        JsonObject second = body(manager.side.takeRequest(10, TimeUnit.SECONDS));
        JsonObject result = message(second, 3);
        assertEquals("call_read_1", result.get("tool_call_id").getAsString());
        assertFalse("工作区之外的文件内容没有交给模型：" + result.get("content").getAsString(),
                result.get("content").getAsString().contains("OUTSIDE-MARKER"));
        assertFalse("回答里也没有它的内容", containsLine(systemLines(h), "OUTSIDE-MARKER"));
    }
}
