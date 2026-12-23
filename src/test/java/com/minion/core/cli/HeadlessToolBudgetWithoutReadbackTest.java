package com.minion.core.cli;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.AgentLoop;
import com.minion.core.context.ToolBudgetPolicy;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 预算开着、但没有模型可调用的读回入口（无界面路径的工具清单里没有 Memory）时不外置：
 * 结果仍截到预算内，回执不带句柄、写明读不回，外置目录没有新文件。走真实的 HeadlessRunner 装配。
 */
public class HeadlessToolBudgetWithoutReadbackTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    /** 第 0 轮读大文件，之后作答；记下带工具结果的那次请求里的工具消息正文，以及发给模型的工具清单里有没有 Memory。 */
    private static final class Reader extends Dispatcher {
        String toolWireContent;
        boolean memoryListed;

        @Override public MockResponse dispatch(RecordedRequest request) {
            JsonObject body = JsonParser.parseString(request.getBody().readUtf8()).getAsJsonObject();
            JsonArray messages = body.getAsJsonArray("messages");
            if (text(messages.get(0).getAsJsonObject()).startsWith(com.minion.core.agent.StopGate.SYSTEM)) {
                JsonObject data = JsonParser.parseString(text(messages.get(1).getAsJsonObject())).getAsJsonObject();
                JsonObject answer = new JsonObject();
                for (String key : new String[]{"taskId", "ticket", "version"}) answer.add(key, data.get(key));
                answer.addProperty("status", "completed");
                answer.addProperty("kind", "task");
                answer.addProperty("reason", "脚本核验");
                answer.addProperty("nextStep", "");
                JsonArray refs = new JsonArray();
                refs.add("reply");
                for (JsonElement item : data.getAsJsonArray("receipts")) {
                    JsonObject receipt = item.getAsJsonObject();
                    if (receipt.get("ok").getAsBoolean()) { refs.add(receipt.get("ref")); break; }
                }
                answer.add("evidence", refs);
                JsonObject message = new JsonObject();
                message.addProperty("role", "assistant");
                message.addProperty("content", answer.toString());
                JsonObject choice = new JsonObject();
                choice.addProperty("index", 0);
                choice.add("message", message);
                choice.addProperty("finish_reason", "stop");
                JsonArray choices = new JsonArray();
                choices.add(choice);
                JsonObject envelope = new JsonObject();
                envelope.add("choices", choices);
                return new MockResponse().setHeader("Content-Type", "application/json").setBody(envelope.toString());
            }
            int assistantTurns = 0;
            for (JsonElement element : messages) if ("assistant".equals(role(element.getAsJsonObject()))) assistantTurns++;
            JsonObject delta = new JsonObject();
            String finish = "stop";
            if (assistantTurns == 0) {
                JsonObject call = new JsonObject();
                call.addProperty("index", 0);
                call.addProperty("id", "call-1");
                call.addProperty("type", "function");
                JsonObject function = new JsonObject();
                function.addProperty("name", "Read");
                function.addProperty("arguments", "{\"path\":\"big.txt\"}");
                call.add("function", function);
                JsonArray calls = new JsonArray();
                calls.add(call);
                delta.add("tool_calls", calls);
                finish = "tool_calls";
            } else {
                memoryListed = false;
                if (body.has("tools") && body.get("tools").isJsonArray())
                    for (JsonElement tool : body.getAsJsonArray("tools"))
                        if ("Memory".equals(tool.getAsJsonObject().getAsJsonObject("function").get("name").getAsString()))
                            memoryListed = true;
                for (JsonElement element : messages)
                    if ("tool".equals(role(element.getAsJsonObject()))) toolWireContent = text(element.getAsJsonObject());
                delta.addProperty("content", "完成。" + AgentLoop.TASK_COMPLETE_MARKER);
            }
            String stream = "data: {\"choices\":[{\"delta\":" + delta + ",\"finish_reason\":\"" + finish + "\"}]}\n\n"
                    + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":1000,\"completion_tokens\":10}}\n\ndata: [DONE]\n\n";
            return new MockResponse().setHeader("Content-Type", "text/event-stream").setBody(stream);
        }

        private static String text(JsonObject message) {
            return message.has("content") && message.get("content").isJsonPrimitive() ? message.get("content").getAsString() : "";
        }

        private static String role(JsonObject message) {
            return message.has("role") && message.get("role").isJsonPrimitive() ? message.get("role").getAsString() : "";
        }
    }

    @Test public void budgetWithoutReadbackEntryTruncatesWithoutExternalizing() throws Exception {
        MockWebServer server = new MockWebServer();
        Reader scripted = new Reader();
        server.setDispatcher(scripted);
        server.start();
        Path home = tmp.newFolder("home").toPath();
        Path work = tmp.newFolder("work").toPath();
        String previous = System.getProperty("user.dir");
        System.setProperty("user.dir", work.toString());
        try {
            Files.write(home.resolve("config.properties"), ("model.url=" + server.url("/chat/completions") + "\n"
                    + "model.key=test-key\nmodel.name=test-model\nmodel.thinking=false\n"
                    // 开关默认关，这里显式打开预算（单次上限取最小值）
                    + "context.toolBudget.enabled=true\ncontext.toolBudget.singleMaxChars=512\n"
                    + "context.toolBudget.batchMaxChars=2000\n").getBytes(StandardCharsets.UTF_8));
            StringBuilder big = new StringBuilder();
            for (int i = 0; i < 400; i++) big.append("第 ").append(i).append(" 行：工具结果原文 BIG_HEAD_TAIL_TOKEN\n");
            Files.write(work.resolve("big.txt"), big.toString().getBytes(StandardCharsets.UTF_8));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            int exit = new HeadlessRunner(MinionCli.parse(new String[]{"-p", "读 big.txt", "--output-format", "stream-json",
                    "--permission-mode", "bypassPermissions"}), home,
                    new StreamJsonProtocol(new PrintStream(out, true, "UTF-8"), true)).run();
            String output = out.toString("UTF-8");
            assertEquals("回合应以 0 退出；输出：\n" + output, 0, exit);

            assertNotNull("应观察到带工具结果的那次请求；输出：\n" + output, scripted.toolWireContent);
            assertFalse("无界面路径发给模型的工具清单里没有读回入口", scripted.memoryListed);
            // 发给模型的是「证据信封 + 预算回执 + 尾部动态控制块」，预算只约束回执这一段
            String content = scripted.toolWireContent;
            int receiptAt = content.indexOf(ToolBudgetPolicy.META_BEGIN);
            assertTrue("大结果仍要有截断回执: " + content, receiptAt >= 0);
            String receiptText = content.substring(receiptAt);
            int contextTail = receiptText.indexOf("<minion_context>");
            if (contextTail >= 0) receiptText = receiptText.substring(0, contextTail);
            receiptText = receiptText.trim();
            JsonObject meta = ToolBudgetPolicy.parseReceipt(receiptText);
            assertNotNull(receiptText, meta);
            assertEquals("没有读回入口就不给句柄", "", meta.get("handle").getAsString());
            assertTrue("回执要写明读不回: " + receiptText, receiptText.contains("读不回"));
            assertTrue("结果仍截到预算内，实际 " + receiptText.length(), receiptText.length() <= 512);
            // .minion/tool-results 顶层下还有一套早就有的通用大输出存档（ToolOutputStore：超过 8000 字符整份存盘、回给模型
            // 可用 Read 读的指针），与本用例无关。预算外置的文件名固定是 <32 位十六进制>.txt / .meta.json，一个都不该有
            Path external = work.resolve(".minion").resolve("tool-results");
            List<String> externalized = externalizedFiles(external);
            assertTrue("没有读回入口就不写预算外置文件: " + externalized, externalized.isEmpty());
        } finally {
            System.setProperty("user.dir", previous);
            server.shutdown();
        }
    }

    /** 目录树下所有预算外置文件（<32 位十六进制>.txt / .meta.json）的相对路径。 */
    private static List<String> externalizedFiles(Path root) throws Exception {
        List<String> out = new ArrayList<String>();
        if (!Files.exists(root)) return out;
        try (java.util.stream.Stream<Path> walk = Files.walk(root)) {
            walk.filter(Files::isRegularFile).forEach(path -> {
                String name = path.getFileName().toString();
                if (name.matches("[0-9a-f]{32}\\.(txt|meta\\.json)")) out.add(root.relativize(path).toString());
            });
        }
        return out;
    }
}
