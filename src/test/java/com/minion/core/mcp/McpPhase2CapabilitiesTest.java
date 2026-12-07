package com.minion.core.mcp;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Test;

import static org.junit.Assert.*;

/**
 * v2.4 §3.7 P1（切片 37b 补遗）验收：elicitation 字段模型与限制、progress 通知解析、
 * notifications/cancelled 载荷、能力协商解析。JavaFX 表单渲染归人工验收批
 * （方向稿 UI 逻辑层 headless 可测原则）。
 */
public class McpPhase2CapabilitiesTest {

    private static final String SCHEMA = "{\"message\":\"连哪个主机\",\"requestedSchema\":{\"type\":\"object\","
            + "\"properties\":{"
            + "\"host\":{\"type\":\"string\",\"title\":\"主机\",\"description\":\"内网地址\"},"
            + "\"secret\":{\"type\":\"string\",\"format\":\"password\",\"title\":\"密钥\"},"
            + "\"port\":{\"type\":\"integer\",\"title\":\"端口\"},"
            + "\"verbose\":{\"type\":\"boolean\"},"
            + "\"level\":{\"title\":\"级别\",\"enum\":[\"low\",\"high\"]},"
            + "\"token\":{\"type\":\"string\",\"writeOnly\":true,\"title\":\"令牌\"}"
            + "},\"required\":[\"host\"]}}";

    private static McpElicitation.Field field(McpElicitation.Field[] fields, String name) {
        for (McpElicitation.Field f : fields) if (f.name.equals(name)) return f;
        return null;
    }

    /** elicitation（2026-12-07 W10 按 2025-06-18 标准的 requestedSchema）：五种字段类型 + 上限（≤8 字段）+ 看不懂的回绝 */
    @Test public void elicitationFieldParsing() {
        McpElicitation.Field[] fields = McpElicitation.parseRequestedSchema(JsonParser.parseString(SCHEMA).getAsJsonObject());
        assertEquals(6, fields.length);
        McpElicitation.Field host = field(fields, "host");
        assertEquals("text", host.type);
        assertTrue(host.required);
        assertEquals("主机", host.label);
        assertEquals("内网地址", host.placeholder);
        assertTrue("password 格式按密码处理", field(fields, "secret").isSecret());
        assertEquals("password", field(fields, "secret").type);
        assertFalse(field(fields, "secret").required);
        assertEquals("integer", field(fields, "port").type);
        assertEquals("boolean", field(fields, "verbose").type);
        assertEquals("enum", field(fields, "level").type);
        assertEquals(java.util.Arrays.asList("low", "high"), field(fields, "level").options);
        assertEquals("writeOnly 也按密码处理", "password", field(fields, "token").type);

        // 没有requestedSchema / 空对象 / 超过 8 个字段 / 缺类型 / 嵌套对象 → null（整份回绝）
        assertNull(McpElicitation.parseRequestedSchema(null));
        assertNull(McpElicitation.parseRequestedSchema(new JsonObject()));
        StringBuilder tooMany = new StringBuilder("{\"requestedSchema\":{\"type\":\"object\",\"properties\":{");
        for (int i = 0; i < 9; i++) {
            if (i > 0) tooMany.append(',');
            tooMany.append("\"f").append(i).append("\":{\"type\":\"string\"}");
        }
        tooMany.append("}}}");
        assertNull("超过 8 个字段须拒绝", McpElicitation.parseRequestedSchema(
                JsonParser.parseString(tooMany.toString()).getAsJsonObject()));
        assertNull("缺类型须拒绝", McpElicitation.parseRequestedSchema(JsonParser.parseString(
                "{\"requestedSchema\":{\"properties\":{\"x\":{\"title\":\"没类型\"}}}}").getAsJsonObject()));
        assertNull("嵌套对象看不懂须拒绝", McpElicitation.parseRequestedSchema(JsonParser.parseString(
                "{\"requestedSchema\":{\"properties\":{\"x\":{\"type\":\"object\",\"properties\":{}}}}}").getAsJsonObject()));
        assertNull("以前自造的 fields 写法不是标准，不再认", McpElicitation.parseRequestedSchema(JsonParser.parseString(
                "{\"fields\":[{\"name\":\"host\",\"label\":\"主机\",\"type\":\"text\"}]}").getAsJsonObject()));
    }

    /** elicitation：按类型校验（必填 / 长度 / 整数 / 布尔 / 枚举）+ accept / decline / cancel 响应结构 */
    @Test public void elicitationValidationAndResponse() {
        McpElicitation.Field[] fields = McpElicitation.parseRequestedSchema(JsonParser.parseString(SCHEMA).getAsJsonObject());

        // 正常输入：字符串按原样、整数收成数字、枚举必须在候选里、布尔收成布尔
        JsonObject input = new JsonObject();
        input.addProperty("host", "192.168.1.1");
        input.addProperty("port", 8080);
        input.addProperty("level", "high");
        input.addProperty("verbose", true);
        JsonObject content = McpElicitation.validate(fields, input);
        assertNotNull(content);
        assertEquals("192.168.1.1", content.get("host").getAsString());
        assertTrue(content.get("port").getAsJsonPrimitive().isNumber());
        assertEquals(8080L, content.get("port").getAsLong());
        assertTrue(content.get("verbose").getAsBoolean());
        assertEquals("high", content.get("level").getAsString());

        // 必填缺失 → null
        JsonObject missing = new JsonObject();
        missing.addProperty("port", 8080);
        assertNull("必填缺失须拒绝", McpElicitation.validate(fields, missing));

        // 超长值 → null
        JsonObject tooLong = new JsonObject();
        tooLong.addProperty("host", new String(new char[501]).replace('\0', 'x'));
        assertNull("超 500 字符须拒绝", McpElicitation.validate(fields, tooLong));

        // 类型不对 → null
        JsonObject notInteger = new JsonObject();
        notInteger.addProperty("host", "h");
        notInteger.addProperty("port", 80.5);
        assertNull("整数给了小数须拒绝", McpElicitation.validate(fields, notInteger));
        JsonObject notNumber = new JsonObject();
        notNumber.addProperty("host", "h");
        notNumber.addProperty("port", "abc");
        assertNull("整数给了字符串须拒绝", McpElicitation.validate(fields, notNumber));
        JsonObject notBoolean = new JsonObject();
        notBoolean.addProperty("host", "h");
        notBoolean.addProperty("verbose", "yes");
        assertNull("布尔给了字符串须拒绝", McpElicitation.validate(fields, notBoolean));
        JsonObject notInEnum = new JsonObject();
        notInEnum.addProperty("host", "h");
        notInEnum.addProperty("level", "medium");
        assertNull("枚举给了候选之外的值须拒绝", McpElicitation.validate(fields, notInEnum));

        // 响应结构（标准：只带 action 与 content，decline 不带多余字段）
        McpElicitation.Response declined = McpElicitation.Response.decline();
        assertFalse(declined.accepted());
        assertEquals("decline", declined.toResult().get("action").getAsString());
        assertEquals("decline 只有 action", 1, declined.toResult().entrySet().size());
        McpElicitation.Response cancelled = McpElicitation.Response.cancel();
        assertEquals("cancel", cancelled.toResult().get("action").getAsString());
        McpElicitation.Response accepted = McpElicitation.Response.accept(content);
        assertTrue(accepted.accepted());
        assertEquals("accept", accepted.toResult().get("action").getAsString());
        assertTrue(accepted.toResult().has("content"));
    }

    /** progress 通知解析：token/progress/message/complete */
    @Test public void progressNotificationParsing() {
        JsonObject mid = JsonParser.parseString(
                "{\"method\":\"notifications/progress\",\"params\":"
                        + "{\"progressToken\":\"tok-1\",\"progress\":0.5,\"message\":\"下载中\"}}")
                .getAsJsonObject();
        McpProgressAndCancel.ProgressNotification midP =
                McpProgressAndCancel.ProgressNotification.parse(mid);
        assertNotNull(midP);
        assertEquals("tok-1", midP.progressToken);
        assertEquals(0.5, midP.progress, 0.001);
        assertEquals("下载中", midP.message);
        assertFalse(midP.isComplete);

        JsonObject done = JsonParser.parseString(
                "{\"params\":{\"progressToken\":\"tok-1\",\"progress\":1.0}}").getAsJsonObject();
        assertTrue(McpProgressAndCancel.ProgressNotification.parse(done).isComplete);
        assertNull("无 token 须忽略", McpProgressAndCancel.ProgressNotification.parse(
                JsonParser.parseString("{\"params\":{\"progress\":0.5}}").getAsJsonObject()));
        assertNull(McpProgressAndCancel.ProgressNotification.parse(null));
    }

    /** notifications/cancelled 载荷 */
    @Test public void cancelledNotificationPayload() {
        JsonObject n = McpProgressAndCancel.cancelledNotification("req-42", "用户停止");
        assertEquals("notifications/cancelled", n.get("method").getAsString());
        JsonObject params = n.getAsJsonObject("params");
        assertEquals("req-42", params.get("requestId").getAsString());
        assertEquals("用户停止", params.get("reason").getAsString());
        // 无 reason 时不带 reason 键
        JsonObject bare = McpProgressAndCancel.cancelledNotification("x", null);
        assertFalse(bare.getAsJsonObject("params").has("reason"));
    }

    /** 能力协商：serverCapabilities 解析与默认 */
    @Test public void capabilitiesNegotiation() {
        JsonObject init = JsonParser.parseString(
                "{\"capabilities\":{\"tools\":{},\"prompts\":{},\"resources\":{},"
                        + "\"elicitation\":true}}").getAsJsonObject();
        McpProgressAndCancel.Capabilities caps =
                McpProgressAndCancel.Capabilities.parse(init);
        assertTrue(caps.tools);
        assertTrue(caps.prompts);
        assertTrue(caps.resources);
        assertTrue(caps.elicitation);
        assertFalse(caps.logging);

        // 无 capabilities 段 → 全 false
        McpProgressAndCancel.Capabilities none =
                McpProgressAndCancel.Capabilities.parse(new JsonObject());
        assertFalse(none.tools);
        assertFalse(none.elicitation);

        // 只声明 tools（常见 server）→ prompts/resources/elicitation false
        JsonObject toolsOnly = JsonParser.parseString(
                "{\"capabilities\":{\"tools\":{}}}").getAsJsonObject();
        McpProgressAndCancel.Capabilities partial =
                McpProgressAndCancel.Capabilities.parse(toolsOnly);
        assertTrue(partial.tools);
        assertFalse(partial.prompts);
        assertFalse(partial.elicitation);

        // 标准写法是 {}（2026-12-07 W10 修：以前当成布尔取值会抛 ClassCastException）
        McpProgressAndCancel.Capabilities objectForm = McpProgressAndCancel.Capabilities.parse(JsonParser.parseString(
                "{\"capabilities\":{\"tools\":{},\"elicitation\":{},\"logging\":{},\"prompts\":true}}").getAsJsonObject());
        assertTrue(objectForm.elicitation);
        assertTrue(objectForm.logging);
        assertTrue(objectForm.prompts);
    }
}
