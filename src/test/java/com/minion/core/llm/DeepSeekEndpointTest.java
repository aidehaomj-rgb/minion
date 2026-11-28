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
        // 各家以版本段结尾的“基础地址”同样是文档里的写法：火山方舟 / 智谱 / Gemini 的 OpenAI 兼容层 / DeepInfra / 千帆
        assertEquals("https://ark.cn-beijing.volces.com/api/v3/chat/completions", DeepSeekClient.endpoint("https://ark.cn-beijing.volces.com/api/v3", "deepseek"));
        assertEquals("https://open.bigmodel.cn/api/paas/v4/chat/completions", DeepSeekClient.endpoint("https://open.bigmodel.cn/api/paas/v4", "deepseek"));
        assertEquals("https://generativelanguage.googleapis.com/v1beta/openai/chat/completions",
                DeepSeekClient.endpoint("https://generativelanguage.googleapis.com/v1beta/openai", "qwen"));
        assertEquals("https://api.deepinfra.com/v1/openai/chat/completions", DeepSeekClient.endpoint("https://api.deepinfra.com/v1/openai", "deepseek"));
        assertEquals("https://qianfan.baidubce.com/v2/chat/completions", DeepSeekClient.endpoint("https://qianfan.baidubce.com/v2", "deepseek"));
        assertEquals("版本段不分大小写（路径原样保留，只补后半段）", "https://api.deepseek.com/V1/chat/completions",
                DeepSeekClient.endpoint("https://api.deepseek.com/V1/", "deepseek"));
    }

    @Test public void fullCustomAndForeignAddressesAreLeftAlone() {
        assertEquals("https://api.deepseek.com/chat/completions", DeepSeekClient.endpoint("https://api.deepseek.com/chat/completions", "deepseek"));
        assertEquals("不是版本段的自定义路径不猜", "https://gw.example.com/api/gateway", DeepSeekClient.endpoint("https://gw.example.com/api/gateway", "deepseek"));
        assertEquals("另一个动作的完整端点", "https://gw.example.com/v1/responses", DeepSeekClient.endpoint("https://gw.example.com/v1/responses", "deepseek"));
        assertEquals("https://gw.example.com/v1/chat?api-version=2024-01", DeepSeekClient.endpoint("https://gw.example.com/v1/chat?api-version=2024-01", "deepseek"));
        assertEquals("查询串直接跟在域名后面、没有斜杠：同样不猜",
                "https://gw.example.com?api-version=2024-01", DeepSeekClient.endpoint("https://gw.example.com?api-version=2024-01", "deepseek"));
        assertEquals("https://gw.example.com#frag", DeepSeekClient.endpoint("https://gw.example.com#frag", "deepseek"));
        assertEquals("带用户名和端口的完整端点", "https://user:pass@gw.example.com:8443/v1/chat/completions",
                DeepSeekClient.endpoint("https://user:pass@gw.example.com:8443/v1/chat/completions", "deepseek"));
        assertEquals("https://gw.example.com:8443/v1/chat/completions", DeepSeekClient.endpoint("https://gw.example.com:8443", "deepseek"));
        assertEquals("https://sfm.example.com/agent/api/run", DeepSeekClient.endpoint("https://sfm.example.com/agent/api/run", "sfm-agent"));
        assertEquals("SFM 的地址即使是域名也不替用户猜路径", "https://sfm.example.com", DeepSeekClient.endpoint("https://sfm.example.com", "sfm-agent"));
        assertEquals("没有协议头：原样交回，由请求层给中文报错", "api.deepseek.com", DeepSeekClient.endpoint("api.deepseek.com", "deepseek"));
        assertEquals("https://", DeepSeekClient.endpoint("https://", "deepseek"));
        assertEquals("https:///path", DeepSeekClient.endpoint("https:///path", "deepseek"));
        assertEquals("", DeepSeekClient.endpoint("  ", "deepseek"));
        assertNull(DeepSeekClient.endpoint(null, "deepseek"));
    }

    /** 没写协议头的地址：以前是 OkHttp 的英文 IllegalArgumentException 一路抛上去，现在是一句看得懂的中文 */
    @Test public void anAddressWithoutSchemeFailsWithAReadableMessage() throws Exception {
        DeepSeekClient schemeless = new DeepSeekClient("api.deepseek.com/v1", "not-a-real-key", "m", true, "high", "deepseek");
        try {
            schemeless.quickComplete(Collections.singletonList(Message.user("x")), "sys", 128, 3000);
            fail("应当报错");
        } catch (LlmException expected) {
            assertEquals(LlmException.Type.BAD_REQUEST, expected.type);
            assertTrue(expected.getMessage(), expected.getMessage().startsWith("接口地址不完整") && expected.getMessage().contains("http://"));
        } finally { schemeless.close(); }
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
        assertTrue(notFound.getMessage(), notFound.getMessage().startsWith("接口地址或模型名不对(404)") && notFound.getMessage().contains("模型名")
                && notFound.getMessage().contains("chat/completions") && notFound.getMessage().contains("Not Found"));
        assertTrue(LlmException.of(405, null).getMessage().startsWith("接口地址或模型名不对(405)："));
        assertEquals("{\"error\":{\"message\":\"Not Found\"}}", notFound.body);
        assertEquals("API 错误(500)", LlmException.of(500, "").getMessage().substring(0, "API 错误(500)".length()));
    }
}
