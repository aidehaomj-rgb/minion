package com.minion.core.plugins;

import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import org.junit.Test;

import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.*;

/**
 * 能力补齐 WP16：plugin.json 里 userConfig 的声明解析——支持的每一项属性、不认识的键、写错类型的属性、
 * 和声明对不上的默认值、必填 / 敏感项带默认值、非 user 的作用域，各自要么解析对、要么带着位置拒绝。
 */
public class PluginUserConfigTest {
    private static String problem(String json) {
        try {
            PluginUserConfig.parse(JsonParser.parseString(json));
            return null;
        } catch (IOException invalid) {
            return invalid.getMessage();
        }
    }

    /** 应当被拒绝的写法：没被拒绝就直接判失败，而不是等到 .contains 时抛 NullPointerException（能力补齐 WP10） */
    private static String rejected(String json) {
        String message = problem(json);
        assertNotNull("应当被拒绝，实际解析通过: " + json, message);
        return message;
    }

    private static PluginUserConfig parse(String json) throws IOException {
        PluginUserConfig out = PluginUserConfig.parse(JsonParser.parseString(json));
        assertNotNull(out);
        return out;
    }

    @Test public void notDeclaredIsNull() throws IOException {
        assertNull(PluginUserConfig.parse(null));
        assertNull(PluginUserConfig.parse(JsonParser.parseString("null")));
    }

    @Test public void everySupportedAttributeParses() throws IOException {
        PluginUserConfig schema = parse("{\"baseUrl\":{\"type\":\"string\",\"title\":\"服务地址\",\"description\":\"内网地址\","
                + "\"default\":\"http://intranet.example/\",\"pattern\":\"^https?://\",\"maxLength\":200},"
                + "\"apiKey\":{\"type\":\"string\",\"title\":\"访问令牌\",\"required\":true,\"sensitive\":true,\"minLength\":8},"
                + "\"retries\":{\"type\":\"integer\",\"default\":3,\"minimum\":0,\"maximum\":10},"
                + "\"timeout\":{\"type\":\"number\",\"minimum\":0.5},"
                + "\"mode\":{\"type\":\"string\",\"enum\":[\"fast\",\"deep\"],\"default\":\"deep\"},"
                + "\"verbose\":{\"type\":\"boolean\",\"default\":false}}");
        assertEquals("按声明里的顺序", Arrays.asList("baseUrl", "apiKey", "retries", "timeout", "mode", "verbose"),
                new java.util.ArrayList<String>(schema.fields.keySet()));
        PluginUserConfig.Field base = schema.fields.get("baseUrl");
        assertEquals("服务地址", base.title);
        assertEquals("http://intranet.example/", base.defaultValue.getAsString());
        assertEquals("^https?://", base.pattern);
        assertEquals(Integer.valueOf(200), base.maxLength);
        assertFalse(base.required);
        PluginUserConfig.Field apiKey = schema.fields.get("apiKey");
        assertTrue(apiKey.required);
        assertTrue(apiKey.sensitive);
        assertNull("敏感项没有默认值", apiKey.defaultValue);
        assertEquals(Integer.valueOf(8), apiKey.minLength);
        assertEquals("user", apiKey.scope);
        PluginUserConfig.Field retries = schema.fields.get("retries");
        assertEquals(PluginUserConfig.INTEGER, retries.type);
        assertEquals(Double.valueOf(0), retries.minimum);
        assertEquals(Double.valueOf(10), retries.maximum);
        assertEquals(Arrays.asList("fast", "deep"), schema.fields.get("mode").options);
        assertEquals("没写 title 时用配置项名", "verbose", schema.fields.get("verbose").title);
        assertEquals(Collections.singletonList("apiKey"), schema.missing(Arrays.asList("baseUrl", "retries")));
        assertTrue(schema.missing(Arrays.asList("apiKey")).isEmpty());

        // 给人和设置页看的说明：类型、必填、敏感、默认值、限制都在
        assertTrue(base.summary(), base.summary().equals("字符串，可选，须符合 ^https?://，不超过 200 个字符，默认值 http://intranet.example/"));
        assertTrue(apiKey.summary(), apiKey.summary().equals("字符串，必填，敏感（值只存密钥库，不显示），至少 8 个字符"));
        assertTrue(retries.summary(), retries.summary().equals("整数，可选，范围 0..10，默认值 3"));
    }

    @Test public void unknownKeysAndWrongTypesAreRejected() {
        assertTrue(rejected("{\"a\":{\"type\":\"string\",\"lable\":\"x\"}}").contains("userConfig.a 不认识的键 lable"));
        assertTrue(rejected("{\"a\":{\"default\":\"x\"}}").contains("userConfig.a type 须是 string / integer / number / boolean"));
        assertTrue(rejected("{\"a\":{\"type\":\"array\"}}").contains("userConfig.a type 须是"));
        assertTrue(rejected("{\"a\":\"string\"}").contains("userConfig.a 须是 JSON 对象"));
        assertTrue(rejected("[]").contains("userConfig 须是 JSON 对象"));
        assertTrue(rejected("{\"a\":{\"type\":\"string\",\"required\":\"yes\"}}").contains("userConfig.a required 须是 true 或 false"));
        assertTrue(rejected("{\"a\":{\"type\":\"string\",\"sensitive\":1}}").contains("userConfig.a sensitive 须是 true 或 false"));
        assertTrue(rejected("{\"a\":{\"type\":\"string\",\"title\":5}}").contains("userConfig.a title 须是字符串"));
        assertTrue(rejected("{\"a\":{\"type\":\"string\",\"title\":\"  \"}}").contains("userConfig.a title 不能是空的"));
        assertTrue(rejected("{\"a\":{\"type\":\"string\",\"pattern\":\"[\"}}").contains("userConfig.a pattern 不是合法的正则"));
        assertTrue(rejected("{\"a\":{\"type\":\"string\",\"enum\":[1,2]}}").contains("userConfig.a enum 里须都是字符串"));
        assertTrue(rejected("{\"a\":{\"type\":\"string\",\"enum\":[\"x\",\"x\"]}}").contains("userConfig.a enum 里的取值重复: x"));
        assertTrue(rejected("{\"a\":{\"type\":\"string\",\"enum\":[]}}").contains("userConfig.a enum 不能是空数组"));
        assertTrue(rejected("{\"a\":{\"type\":\"string\",\"minLength\":5,\"maxLength\":2}}").contains("userConfig.a minLength 不能大于 maxLength"));
        assertTrue(rejected("{\"a\":{\"type\":\"string\",\"minLength\":-1}}").contains("userConfig.a minLength"));
        assertTrue(rejected("{\"a\":{\"type\":\"integer\",\"minimum\":10,\"maximum\":1}}").contains("userConfig.a minimum 不能大于 maximum"));
        // 用错了类型的属性
        assertTrue(rejected("{\"a\":{\"type\":\"integer\",\"pattern\":\"x\"}}").contains("userConfig.a 只有字符串能写 pattern"));
        assertTrue(rejected("{\"a\":{\"type\":\"integer\",\"enum\":[\"x\"]}}").contains("userConfig.a 只有字符串能写 enum"));
        assertTrue(rejected("{\"a\":{\"type\":\"integer\",\"maxLength\":3}}").contains("userConfig.a 只有字符串能写 minLength / maxLength"));
        assertTrue(rejected("{\"a\":{\"type\":\"string\",\"minimum\":1}}").contains("userConfig.a 只有 integer / number 能写 minimum / maximum"));
        assertTrue(rejected("{\"a\":{\"type\":\"boolean\",\"sensitive\":true}}").contains("userConfig.a 只有字符串能声明成敏感"));
        // 配置项名
        assertTrue(rejected("{\"1abc\":{\"type\":\"string\"}}").contains("配置项名 1abc 不合法"));
        assertTrue(rejected("{\"a-b\":{\"type\":\"string\"}}").contains("配置项名 a-b 不合法"));
        // 太多项
        StringBuilder many = new StringBuilder("{");
        for (int i = 0; i < 33; i++) many.append(i > 0 ? "," : "").append("\"k").append(i).append("\":{\"type\":\"string\"}");
        assertTrue(rejected(many.append("}").toString()).contains("userConfig 最多声明 32 个配置项"));
    }

    @Test public void invalidDefaultsAreRejected() {
        assertTrue(rejected("{\"a\":{\"type\":\"string\",\"default\":3}}").contains("userConfig.a default 无效: 须是字符串"));
        assertTrue(rejected("{\"a\":{\"type\":\"integer\",\"default\":1.5}}").contains("userConfig.a default 无效: 须是整数"));
        assertTrue(rejected("{\"a\":{\"type\":\"boolean\",\"default\":\"true\"}}").contains("userConfig.a default 无效"));
        assertTrue(rejected("{\"a\":{\"type\":\"string\",\"enum\":[\"x\",\"y\"],\"default\":\"z\"}}")
                .contains("userConfig.a default 无效: 取值须在 x / y 之内"));
        assertTrue(rejected("{\"a\":{\"type\":\"string\",\"pattern\":\"^a\",\"default\":\"b\"}}")
                .contains("userConfig.a default 无效: 须符合 ^a"));
        assertTrue(rejected("{\"a\":{\"type\":\"string\",\"maxLength\":2,\"default\":\"abc\"}}")
                .contains("userConfig.a default 无效: 超过 2 个字符"));
        assertTrue(rejected("{\"a\":{\"type\":\"integer\",\"maximum\":5,\"default\":6}}")
                .contains("userConfig.a default 无效: 不能大于 5"));
        assertTrue(rejected("{\"a\":{\"type\":\"string\",\"required\":true,\"default\":\"x\"}}").contains("必填项不能再写 default"));
        assertTrue(rejected("{\"a\":{\"type\":\"string\",\"sensitive\":true,\"default\":\"x\"}}").contains("敏感项不能带 default"));
        assertTrue(rejected("{\"a\":{\"type\":\"string\",\"default\":[1]}}").contains("userConfig.a default 须是 字符串"));
    }

    @Test public void onlyUserScopeIsAccepted() {
        assertNull("不写作用域 = user", problem("{\"a\":{\"type\":\"string\"}}"));
        assertNull(problem("{\"a\":{\"type\":\"string\",\"scope\":\"user\"}}"));
        assertNull("写了 null 也按 user", problem("{\"a\":{\"type\":\"string\",\"scope\":null}}"));
        assertTrue(rejected("{\"a\":{\"type\":\"string\",\"scope\":\"project\"}}").contains("userConfig.a scope 只支持 user（项目级配置没做）；写的是 project"));
        assertTrue(rejected("{\"a\":{\"type\":\"string\",\"scope\":1}}").contains("userConfig.a scope 须是字符串"));
    }

    @Test public void valuesAreCheckedAgainstTheDeclaration() throws IOException {
        PluginUserConfig schema = parse("{\"s\":{\"type\":\"string\",\"minLength\":2,\"maxLength\":4,\"pattern\":\"^[a-z]+$\"},"
                + "\"f\":{\"type\":\"string\",\"pattern\":\"[a-z]\"},"
                + "\"e\":{\"type\":\"string\",\"enum\":[\"x\",\"y\"]},\"i\":{\"type\":\"integer\",\"minimum\":1,\"maximum\":3},"
                + "\"n\":{\"type\":\"number\"},\"b\":{\"type\":\"boolean\"}}");
        PluginUserConfig.Field s = schema.fields.get("s");
        assertNull(s.problem(new JsonPrimitive("abc")));
        assertEquals("须是字符串", s.problem(new JsonPrimitive(3)));
        assertEquals("不足 2 个字符", s.problem(new JsonPrimitive("a")));
        assertEquals("超过 4 个字符", s.problem(new JsonPrimitive("abcde")));
        assertEquals("整体匹配要自己写 ^ 和 $（与 JSON Schema 的 pattern 一个口径）", "须符合 ^[a-z]+$", s.problem(new JsonPrimitive("ab1")));
        assertEquals("须符合 ^[a-z]+$", s.problem(new JsonPrimitive("AB")));
        // 不带锚点的 pattern：值里找得到就算符合（JSON Schema 的语义）
        assertNull("ab1 里有字母", schema.fields.get("f").problem(new JsonPrimitive("ab1")));
        assertEquals("须符合 [a-z]", schema.fields.get("f").problem(new JsonPrimitive("123")));
        assertEquals("须是 字符串", s.problem(JsonParser.parseString("[]")));
        assertEquals("须是 字符串", s.problem(null));
        assertEquals("取值须在 x / y 之内", schema.fields.get("e").problem(new JsonPrimitive("z")));
        assertNull(schema.fields.get("e").problem(new JsonPrimitive("y")));
        PluginUserConfig.Field i = schema.fields.get("i");
        assertEquals("须是整数", i.problem(new JsonPrimitive(1.5)));
        assertEquals("写成字符串的数字不算", "须是 整数", i.problem(new JsonPrimitive("1")));
        assertEquals("不能小于 1", i.problem(new JsonPrimitive(0)));
        assertEquals("不能大于 3", i.problem(new JsonPrimitive(4)));
        assertNull("写成 2.0 也算整数", i.problem(new JsonPrimitive(2.0)));
        assertEquals("须是 数字", schema.fields.get("n").problem(new JsonPrimitive("1.5")));
        assertEquals("须是 true 或 false", schema.fields.get("b").problem(new JsonPrimitive("true")));
        assertNull(schema.fields.get("b").problem(new JsonPrimitive(true)));
    }

    @Test public void typedInputIsParsedStrictly() throws IOException {
        PluginUserConfig schema = parse("{\"i\":{\"type\":\"integer\"},\"n\":{\"type\":\"number\"},\"b\":{\"type\":\"boolean\"},"
                + "\"s\":{\"type\":\"string\"}}");
        assertEquals(new JsonPrimitive(Long.valueOf(7)), PluginUserConfig.parse(schema.fields.get("i"), " 7 "));
        assertEquals(new JsonPrimitive(Double.valueOf(1.5)), PluginUserConfig.parse(schema.fields.get("n"), "1.5"));
        assertEquals(new JsonPrimitive(Boolean.TRUE), PluginUserConfig.parse(schema.fields.get("b"), "TRUE"));
        assertEquals(new JsonPrimitive(Boolean.FALSE), PluginUserConfig.parse(schema.fields.get("b"), "false"));
        assertEquals(new JsonPrimitive(" 原样 "), PluginUserConfig.parse(schema.fields.get("s"), " 原样 "));
        String[] bad = {"1.5", "x", "", "99999999999999999999"};
        for (String text : bad) {
            try {
                PluginUserConfig.parse(schema.fields.get("i"), text);
                fail("整数项不接受: " + text);
            } catch (IOException expected) {
                assertTrue(expected.getMessage(), expected.getMessage().contains("须是整数"));
            }
        }
        try {
            PluginUserConfig.parse(schema.fields.get("n"), "NaN");
            fail("数字项不接受 NaN");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("须是有限的数"));
        }
        try {
            PluginUserConfig.parse(schema.fields.get("b"), "yes");
            fail("布尔项不接受 yes");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("须写 true 或 false"));
        }
    }
}
