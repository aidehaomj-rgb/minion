package com.minion.core.llm;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.Collections;

import static org.junit.Assert.*;

/** 接口地址的补全：用户按 OpenAI 兼容服务的习惯只填到“基础地址”（域名、/v1、compatible-mode/v1）时自动补成 chat/completions 端点；
 *  完整端点、自定义路径、带查询串、SFM 远程 Agent 的地址原样保留。起因：实测有人只填 https://api.deepseek.com，请求打到站点根路径得到 404。 */
public class DeepSeekEndpointTest {
    private MockWebServer server;
    private DeepSeekClient client;
    @Before public void setup() throws Exception {
        server = new MockWebServer(); server.start();
        client = new DeepSeekClient(server.url("/").toString(), "not-a-real-key", "synthetic-model", true, "high", "deepseek");
    }
    @After public void cleanup() throws Exception { client.close(); server.shutdown(); }

    @Test public void baseAddressesAreCompletedIntoTheChatEndpoint() {
        String deepseek = "https://api.deepseek.com/v1/chat/completions";
        assertEquals(deepseek, DeepSeekClient.endpoint("https://api.deepseek.com", "deepseek"));
        assertEquals("结尾的斜杠与首尾空白不影响", deepseek, DeepSeekClient.endpoint(" https://api.deepseek.com/ ", "deepseek"));
        assertEquals(deepseek, DeepSeekClient.endpoint("https://api.deepseek.com/v1", "deepseek"));
        assertEquals(deepseek, DeepSeekClient.endpoint(deepseek + "/", "deepseek"));
        assertEquals("https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions",
                DeepSeekClient.endpoint("https://dashscope.aliyuncs.com/compatible-mode/v1/", "qwen"));
        assertEquals("https://gw.example.com/openai/v1/chat/completions", DeepSeekClient.endpoint("https://gw.example.com/openai/v1", "deepseek"));
        assertEquals("http://127.0.0.1:1234/v1/chat/completions", DeepSeekClient.endpoint("http://127.0.0.1:1234", "deepseek"));
    }

    @Test public void fullCustomAndForeignAddressesAreLeftAlone() {
        assertEquals("https://api.deepseek.com/chat/completions", DeepSeekClient.endpoint("https://api.deepseek.com/chat/completions", "deepseek"));
        assertEquals("https://gw.example.com/api/v4", DeepSeekClient.endpoint("https://gw.example.com/api/v4", "deepseek"));
        assertEquals("https://gw.example.com/v1/chat?api-version=2024-01", DeepSeekClient.endpoint("https://gw.example.com/v1/chat?api-version=2024-01", "deepseek"));
        assertEquals("https://sfm.example.com/agent/api/run", DeepSeekClient.endpoint("https://sfm.example.com/agent/api/run", "sfm-agent"));
        assertEquals("SFM 的地址即使是域名也不替用户猜路径", "https://sfm.example.com", DeepSeekClient.endpoint("https://sfm.example.com", "sfm-agent"));
        assertEquals("没有协议头：原样交回，由请求层报错", "api.deepseek.com", DeepSeekClient.endpoint("api.deepseek.com", "deepseek"));
        assertEquals("https://", DeepSeekClient.endpoint("https://", "deepseek"));
        assertNull(DeepSeekClient.endpoint(null, "deepseek"));
    }

    @Test public void aBareHostStillReachesTheChatEndpoint() throws Exception {
        server.enqueue(new MockResponse().setBody("{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\"ok\"}}]}"));
        assertEquals("ok", client.quickComplete(Collections.singletonList(Message.user("x")), "sys", 128, 3000));
        RecordedRequest request = server.takeRequest();
        assertEquals("/v1/chat/completions", request.getPath());
    }

    @Test public void authAndNotFoundErrorsSayWhereToLook() {
        LlmException auth = LlmException.of(401, "");
        assertEquals(LlmException.Type.AUTH, auth.type);
        assertTrue(auth.getMessage(), auth.getMessage().contains("API Key") && auth.getMessage().contains("模型配置"));
        LlmException notFound = LlmException.of(404, "{\"error\":{\"message\":\"Not Found\"}}");
        assertEquals(LlmException.Type.OTHER, notFound.type);
        assertFalse(notFound.retryable);
        assertEquals(404, notFound.httpCode);
        assertTrue(notFound.getMessage(), notFound.getMessage().startsWith("接口地址不对(404)") && notFound.getMessage().contains("chat/completions")
                && notFound.getMessage().contains("Not Found"));
        assertTrue(LlmException.of(405, null).getMessage().startsWith("接口地址不对(405)："));
        assertEquals("{\"error\":{\"message\":\"Not Found\"}}", notFound.body);
        assertEquals("API 错误(500)", LlmException.of(500, "").getMessage().substring(0, "API 错误(500)".length()));
    }
}
