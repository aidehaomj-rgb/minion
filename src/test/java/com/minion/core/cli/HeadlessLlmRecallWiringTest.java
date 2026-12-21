package com.minion.core.cli;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.AgentLoop;
import com.minion.core.context.MemoryRecallReranker;
import com.minion.core.context.ProjectMemoryStore;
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

/** W16：memory.llmRecall.enabled 在无界面执行（minion -p）里同样生效——开了才发精排的侧路请求，命中按模型给的顺序注入；
 *  WP6：那次请求是非流式短调用（quickComplete，带整次墙钟超时），不是普通侧路请求 */
public class HeadlessLlmRecallWiringTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    /** 精排请求的用户消息开头（正文原样是 UTF-8，可以直接找） */
    private static final String RERANK_PROMPT = MemoryRecallReranker.PROMPT_HEAD;

    /** 非流式短调用的回答（quickComplete 读的是完整的一次性 JSON，不是 SSE） */
    private static MockResponse completion(String content) {
        return new MockResponse().setBody("{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\""
                + content + "\"}}]}");
    }

    private static MockResponse sse(String content) {
        JsonObject delta = new JsonObject();
        delta.addProperty("content", content);
        String body = "data: {\"choices\":[{\"delta\":" + delta + ",\"finish_reason\":\"stop\"}]}\n\n"
                + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":2}}\n\ndata: [DONE]\n\n";
        return new MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body);
    }

    /** 本地假模型：精排请求回编号 [2,1]（非流式），其余请求直接收尾 */
    private static MockWebServer model(List<String> bodies) throws Exception {
        MockWebServer server = new MockWebServer();
        server.setDispatcher(new Dispatcher() {
            @Override public MockResponse dispatch(RecordedRequest request) {
                String body = request.getBody().readUtf8();
                bodies.add(body);
                return body.contains(RERANK_PROMPT) ? completion("[2,1]") : sse("完成。" + AgentLoop.TASK_COMPLETE_MARKER);
            }
        });
        server.start();
        return server;
    }

    private static void prepareHome(Path home, String url, String config) throws Exception {
        Files.write(home.resolve("config.properties"), ("model.thinking=false\n" + config).getBytes(StandardCharsets.UTF_8));
        String modelJson = "{\"models\":[{\"displayName\":\"内网配置\",\"url\":\"" + url
                + "\",\"apiKey\":\"test\",\"modelName\":\"m\",\"provider\":\"\",\"thinking\":false,"
                + "\"maxOutputTokens\":4096,\"maxContextTokens\":65536,\"compressThreshold\":0.8,"
                + "\"stableContextTokens\":0,\"keepRecentMessages\":50}],"
                + "\"currentModelName\":\"内网配置\",\"defaultModelName\":\"内网配置\"}";
        Files.write(home.resolve("model.json"), modelJson.getBytes(StandardCharsets.UTF_8));
    }

    private static int run(Path home) throws Exception {
        String[] argv = {"-p", "部署和周报的约定是什么", "--output-format", "json", "--bare"};
        return new HeadlessRunner(MinionCli.parse(argv), home,
                new StreamJsonProtocol(new PrintStream(new ByteArrayOutputStream(), true, "UTF-8"), true)).run();
    }

    /** 主请求（带记忆提示的那一个）里两条命中的先后 */
    private static List<String> recallOrder(List<String> bodies, List<String> ids) {
        String main = null;
        for (String body : bodies) if (body.contains("[项目记忆 ")) { main = body; break; }
        assertNotNull("主请求里应有项目记忆提示", main);
        List<String> order = new ArrayList<String>();
        for (int at = 0; at >= 0 && order.size() < ids.size(); ) {
            int best = -1, bestAt = Integer.MAX_VALUE;
            for (String id : ids) {
                int found = main.indexOf("[项目记忆 " + id, at);
                if (found >= 0 && found < bestAt) { bestAt = found; best = ids.indexOf(id); }
            }
            if (best < 0) break;
            order.add(ids.get(best));
            at = bestAt + 1;
        }
        return order;
    }

    @Test public void theRerankSwitchReachesTheHeadlessLoop() throws Exception {
        Path work = tmp.newFolder("work").toPath();
        ProjectMemoryStore memory = new ProjectMemoryStore(work);
        List<String> ids = new ArrayList<String>();
        // R2-5 起条目写入即时重建常驻索引 MEMORY.md：通用已核验条目由索引注入，Top-K/精排只处理索引外候选。
        // 两条相关的绑定当前修订（revision=1）：空范围评估判为不适用，不进 MEMORY.md，只能靠召回命中；
        // 6 条不相干的通用条目占满常驻索引（角色同旧版"最近 6 条已核验索引"）。
        for (String text : new String[]{"部署约定：先停服务再替换 jar", "周报约定：周报固定周五下午提交"}) {
            ProjectMemoryStore.Entry e = memory.remember("project", text, "用户明确要求", revisionScoped());
            memory.setVerified(e.id, true);
            ids.add(e.id);
        }
        Thread.sleep(20);
        for (int i = 0; i < 6; i++) {
            ProjectMemoryStore.Entry e = memory.remember("project", "内部说明第 " + i + " 条：关于茶水间的使用规范", "用户明确要求");
            memory.setVerified(e.id, true);
        }
        String previousDir = System.getProperty("user.dir");
        try {
            System.setProperty("user.dir", work.toString());

            List<String> off = new ArrayList<String>();
            MockWebServer offServer = model(off);
            prepareHome(tmp.newFolder("home-off").toPath(), offServer.url("/chat/completions").toString(), "");
            try {
                assertEquals(0, run(tmp.getRoot().toPath().resolve("home-off")));
                assertEquals(2, recallOrder(off, ids).size());
                assertTrue("默认不发精排请求", off.stream().noneMatch(body -> body.contains(RERANK_PROMPT)));
            } finally { offServer.shutdown(); }

            List<String> on = new ArrayList<String>();
            MockWebServer onServer = model(on);
            prepareHome(tmp.newFolder("home-on").toPath(), onServer.url("/chat/completions").toString(), "memory.llmRecall.enabled=true\n");
            try {
                assertEquals(0, run(tmp.getRoot().toPath().resolve("home-on")));
                assertEquals("开了才发精排请求，且只发一次", 1, on.stream().filter(body -> body.contains(RERANK_PROMPT)).count());
                JsonObject rerank = JsonParser.parseString(on.stream().filter(body -> body.contains(RERANK_PROMPT))
                        .findFirst().get()).getAsJsonObject();
                assertFalse("精排是非流式短调用（整次墙钟超时按次设置）", rerank.get("stream").getAsBoolean());
                assertEquals("输出上限是 memory.llmRecall.maxTokens 的出厂值", 256, rerank.get("max_tokens").getAsInt());
                List<String> onOrder = recallOrder(on, ids);
                assertEquals(2, onOrder.size());
                assertNotEquals("按模型回的 [2,1] 重排过", recallOrder(off, ids), onOrder);
            } finally { onServer.shutdown(); }
        } finally {
            System.setProperty("user.dir", previousDir);
        }
    }

    /** 条件绑定 revision=1：索引重建的空范围评估判为不适用（不进 MEMORY.md），本轮任务范围（revision=1）内可召回 */
    private static ProjectMemoryStore.Details revisionScoped() {
        ProjectMemoryStore.Details details = new ProjectMemoryStore.Details();
        details.conditions = new ProjectMemoryStore.Conditions();
        details.conditions.revision = 1L;
        return details;
    }
}
