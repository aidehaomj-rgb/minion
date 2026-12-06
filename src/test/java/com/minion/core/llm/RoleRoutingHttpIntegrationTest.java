package com.minion.core.llm;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.Test;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/** Verifies routing at the HTTP contract boundary, not just at the configuration layer. */
public class RoleRoutingHttpIntegrationTest {
    private static DeepSeekClient client(MockWebServer server, String model) {
        return new DeepSeekClient(server.url("/").toString(), "offline-test-key", model,
                true, "high", "deepseek");
    }

    private static MockResponse completion(String content) {
        JsonObject root = new JsonObject();
        JsonObject message = new JsonObject();
        message.addProperty("role", "assistant");
        message.addProperty("content", content);
        JsonObject choice = new JsonObject();
        choice.addProperty("finish_reason", "stop");
        choice.add("message", message);
        root.add("choices", new com.google.gson.JsonArray());
        root.getAsJsonArray("choices").add(choice);
        return new MockResponse().setHeader("Content-Type", "application/json").setBody(root.toString());
    }

    private static String modelOf(MockWebServer server) throws Exception {
        okhttp3.mockwebserver.RecordedRequest request = server.takeRequest();
        assertNotNull("expected an HTTP request", request);
        JsonObject body = JsonParser.parseString(request.getBody().readUtf8()).getAsJsonObject();
        return body.get("model").getAsString();
    }

    @Test public void primaryTitleCompactionAndReviewUseDifferentWireModels() throws Exception {
        MockWebServer server = new MockWebServer();
        server.start();
        DeepSeekClient primary = client(server, "primary-model");
        RoleRoutedLlmClient router = null;
        try {
            final Map<String, RoleRoutedLlmClient.RoleFactory> factories =
                    new LinkedHashMap<String, RoleRoutedLlmClient.RoleFactory>();
            for (final String role : new String[]{RoleRoutedLlmClient.TITLE,
                    RoleRoutedLlmClient.COMPACTION, RoleRoutedLlmClient.REVIEW}) {
                factories.put(role, new RoleRoutedLlmClient.RoleFactory() {
                    @Override public LlmClient create() { return client(server, role + "-model"); }
                });
            }
            router = new RoleRoutedLlmClient(primary, factories);

            server.enqueue(new MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                    "data: {\"choices\":[{\"delta\":{\"content\":\"main\"},\"finish_reason\":\"stop\"}]}\n\n"
                            + "data: [DONE]\n\n"));
            final StringBuilder answer = new StringBuilder();
            router.streamChat(Collections.singletonList(Message.user("main request")), null,
                    new StreamHandler() {
                        @Override public void onContent(String delta) { answer.append(delta); }
                        @Override public void onFinish(String reason, Usage usage, List<ToolCall> calls) { }
                    });
            assertEquals("main", answer.toString());
            assertEquals("primary-model", modelOf(server));

            server.enqueue(completion("a concise title"));
            router.forRole(RoleRoutedLlmClient.TITLE).quickComplete(
                    Collections.singletonList(Message.user("title source")), "title", 64, 3000);
            assertEquals("title-model", modelOf(server));

            server.enqueue(new MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                    "data: {\"choices\":[{\"delta\":{\"content\":\"compressed history\"},\"finish_reason\":\"stop\"}]}\n\n"
                            + "data: [DONE]\n\n"));
            router.forRole(RoleRoutedLlmClient.COMPACTION).completeChat(
                    Collections.singletonList(Message.user("history")), "compact");
            assertEquals("compaction-model", modelOf(server));

            server.enqueue(completion("{\"status\":\"completed\"}"));
            router.forRole(RoleRoutedLlmClient.REVIEW).reviewStop("snapshot", "review");
            assertEquals("review-model", modelOf(server));
            assertEquals(3, router.instantiatedRoleCount());
            assertEquals(4, server.getRequestCount());
        } finally {
            if (router != null) router.close(); else primary.close();
            server.shutdown();
        }
    }
}
