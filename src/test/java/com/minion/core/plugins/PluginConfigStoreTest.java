package com.minion.core.plugins;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.security.SecretStore;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

/**
 * 能力补齐 WP16：插件用户配置的存储与解析——敏感值只在密钥库里、配置文件里只留引用；缺必填项按名字报出来；
 * 引用坏了、密钥没了、换了个 Windows 用户解不开，各自说清楚；轮换、清除、抹掉；两个文件没有事务时的先后顺序；
 * 值先核对再落盘；文件版本不认识不当成没配置。
 */
public class PluginConfigStoreTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    /** 按固定字节异或的假 DPAPI：密钥不同的两个实例互相解不开（扮演另一个 Windows 用户） */
    private static final class XorDpapi implements SecretStore.Dpapi {
        private final byte key;
        XorDpapi(int key) { this.key = (byte) key; }
        @Override public byte[] protect(byte[] plain) {
            byte[] out = new byte[plain.length];
            for (int i = 0; i < plain.length; i++) out[i] = (byte) (plain[i] ^ key);
            return out;
        }
        @Override public byte[] unprotect(byte[] blob) { return protect(blob); }
    }

    private static final String SCHEMA = "{\"baseUrl\":{\"type\":\"string\",\"default\":\"http://default/\",\"pattern\":\"^https?://\"},"
            + "\"apiKey\":{\"type\":\"string\",\"required\":true,\"sensitive\":true},"
            + "\"retries\":{\"type\":\"integer\",\"default\":3,\"minimum\":0}}";

    private static PluginUserConfig schema() throws IOException {
        return PluginUserConfig.parse(JsonParser.parseString(SCHEMA));
    }

    /** 同一个程序目录、同一个假 DPAPI 的密钥库（直接看它里面有哪些条目） */
    private static SecretStore secretsOf(Path root, XorDpapi dpapi) {
        return new SecretStore(root, true, dpapi);
    }

    private static PluginConfigStore store(Path root, XorDpapi dpapi) {
        return new PluginConfigStore(root.resolve(".minion/plugins/config"), secretsOf(root, dpapi));
    }

    /** 应当有问题的配置：没问题（返回 null）就直接判失败，而不是等到 .contains 时抛 NullPointerException（能力补齐 WP10） */
    private static String problemOf(PluginConfigStore store, String plugin, PluginUserConfig schema) {
        String problem = store.problem(plugin, schema);
        assertNotNull("插件 " + plugin + " 的配置应当有问题，实际没有问题", problem);
        return problem;
    }

    private static String read(Path file) throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    private static JsonObject configFile(PluginConfigStore store) throws IOException {
        return JsonParser.parseString(read(store.file("demo"))).getAsJsonObject();
    }

    @Test public void sensitiveValuesLiveOnlyInTheSecretStoreAndTheFileKeepsAReference() throws Exception {
        Path root = tmp.newFolder("jar").toPath();
        XorDpapi dpapi = new XorDpapi(0x5A);
        PluginConfigStore store = store(root, dpapi);
        PluginUserConfig schema = schema();
        store.set("demo", schema, "apiKey", "s3cr3t-value-XYZ");
        store.set("demo", schema, "baseUrl", "http://intranet.example/");

        JsonObject file = configFile(store);
        assertEquals("非敏感的值明文存", "http://intranet.example/", file.getAsJsonObject("values").get("baseUrl").getAsString());
        String reference = file.getAsJsonObject("secrets").get("apiKey").getAsString();
        assertTrue(reference, reference.startsWith("secret:cred.plugin."));
        assertFalse("配置文件里没有密钥的值", read(store.file("demo")).contains("s3cr3t-value-XYZ"));
        assertFalse("密钥库的文件里也没有明文", read(root.resolve(".minion/secrets.json")).contains("s3cr3t-value-XYZ"));
        assertTrue("secrets 里只有引用，没有别的；文件版本是 1",
                file.getAsJsonObject("secrets").size() == 1 && file.get("v").getAsInt() == 1);

        PluginConfigStore.Resolved resolved = store.resolve("demo", schema);
        assertEquals("s3cr3t-value-XYZ", resolved.text("apiKey"));
        assertEquals("http://intranet.example/", resolved.text("baseUrl"));
        assertEquals("没存的用默认值", "3", resolved.text("retries"));
        assertNull(store.problem("demo", schema));
        java.util.Map<String, String> status = store.status("demo", schema);
        assertEquals("敏感项只报有没有设置", "已设置", status.get("apiKey"));
        assertEquals("已设置", status.get("baseUrl"));
        assertEquals("默认值: 3", status.get("retries"));
    }

    @Test public void requiredFieldsAreReportedByNameAndNeverByValue() throws Exception {
        Path root = tmp.newFolder("jar").toPath();
        PluginConfigStore store = store(root, new XorDpapi(0x5A));
        PluginUserConfig schema = schema();
        store.set("demo", schema, "baseUrl", "http://intranet.example/");
        String problem = problemOf(store, "demo", schema);
        assertTrue(problem, problem.startsWith("插件 demo 缺少必填配置: apiKey（"));
        assertTrue(problem, problem.contains("/plugin config set demo <配置项> <值>"));
        assertTrue(problem, problem.contains("/plugin disable demo"));
        try {
            store.resolve("demo", schema);
            fail("缺必填项时 resolve 要抛");
        } catch (IOException expected) {
            assertEquals(problem, expected.getMessage());
        }
        // 没有配置文件、必填项也没有默认值：同样是缺，不是“读不出来”
        assertTrue(problemOf(store, "other", schema).contains("缺少必填配置: apiKey"));
    }

    @Test public void aBrokenReferenceIsAnExplicitError() throws Exception {
        Path root = tmp.newFolder("jar").toPath();
        XorDpapi dpapi = new XorDpapi(0x5A);
        PluginConfigStore store = store(root, dpapi);
        PluginUserConfig schema = schema();
        store.set("demo", schema, "apiKey", "s3cr3t-value-XYZ");
        String own = configFile(store).getAsJsonObject("secrets").get("apiKey").getAsString();

        // 引用被改成了别的名字（别的插件的、模型的那一类）
        JsonObject edited = configFile(store);
        edited.getAsJsonObject("secrets").addProperty("apiKey", "secret:cred.plugin.other.apikey");
        Files.write(store.file("demo"), edited.toString().getBytes(StandardCharsets.UTF_8));
        assertTrue(problemOf(store, "demo", schema).contains("敏感配置项 apiKey 的密钥引用无效"));

        // 有人把值直接写进了配置文件：不当成值用
        edited.getAsJsonObject("secrets").addProperty("apiKey", "s3cr3t-value-XYZ");
        Files.write(store.file("demo"), edited.toString().getBytes(StandardCharsets.UTF_8));
        String plain = problemOf(store, "demo", schema);
        assertTrue(plain, plain.contains("密钥引用无效"));
        assertFalse("说明里不回显写进去的值", plain.contains("s3cr3t-value-XYZ"));

        // 引用是对的，但密钥库里的条目没了
        edited.getAsJsonObject("secrets").addProperty("apiKey", own);
        Files.write(store.file("demo"), edited.toString().getBytes(StandardCharsets.UTF_8));
        assertTrue(secretsOf(root, dpapi).delete(com.minion.core.security.SecretRef.parse(own)));
        assertTrue(problemOf(store, "demo", schema).contains("敏感配置项 apiKey 引用的密钥已不存在"));
    }

    @Test public void secretsSavedByAnotherUserCannotBeResolved() throws Exception {
        Path root = tmp.newFolder("jar").toPath();
        PluginConfigStore first = store(root, new XorDpapi(0x5A));
        PluginUserConfig schema = schema();
        first.set("demo", schema, "apiKey", "s3cr3t-value-XYZ");
        assertEquals("s3cr3t-value-XYZ", first.resolve("demo", schema).text("apiKey"));

        // 同一个程序目录拷到了别的用户那里：主密钥是原来那个用户的 DPAPI 包裹的，解不开
        PluginConfigStore other = store(root, new XorDpapi(0x3C));
        String problem = other.problem("demo", schema);
        assertNotNull(problem);
        assertTrue(problem, problem.contains("敏感配置项 apiKey 的密钥解不开"));
        assertFalse(problem, problem.contains("s3cr3t-value-XYZ"));
        // 原来的用户照常
        assertEquals("s3cr3t-value-XYZ", first.resolve("demo", schema).text("apiKey"));
    }

    @Test public void rotatingASecretKeepsTheReferenceAndReplacesTheValue() throws Exception {
        Path root = tmp.newFolder("jar").toPath();
        XorDpapi dpapi = new XorDpapi(0x5A);
        PluginConfigStore store = store(root, dpapi);
        PluginUserConfig schema = schema();
        store.set("demo", schema, "apiKey", "old-value-111");
        String reference = configFile(store).getAsJsonObject("secrets").get("apiKey").getAsString();
        store.set("demo", schema, "apiKey", "new-value-222");
        assertEquals("轮换不改引用", reference, configFile(store).getAsJsonObject("secrets").get("apiKey").getAsString());
        assertEquals("new-value-222", store.resolve("demo", schema).text("apiKey"));
        assertEquals("密钥库里还是只有一条", 1, secretsOf(root, dpapi).list().size());
        assertEquals("cred.plugin." + com.minion.core.security.SecretRef.slug("demo") + "."
                + com.minion.core.security.SecretRef.slug("apiKey"), secretsOf(root, dpapi).list().get(0));
        assertTrue("Secrets 工具不碰这一类条目（cred. 开头）",
                com.minion.core.security.SecretRef.isManaged(secretsOf(root, dpapi).list().get(0)));
    }

    @Test public void unsetDropsTheSecretAndPurgeRemovesEverything() throws Exception {
        Path root = tmp.newFolder("jar").toPath();
        XorDpapi dpapi = new XorDpapi(0x5A);
        PluginConfigStore store = store(root, dpapi);
        PluginUserConfig schema = schema();
        store.set("demo", schema, "apiKey", "s3cr3t-value-XYZ");
        store.set("demo", schema, "baseUrl", "http://intranet.example/");
        assertTrue(store.unset("demo", schema, "apiKey"));
        assertFalse(store.stored("demo").secrets.containsKey("apiKey"));
        assertTrue("密钥条目跟着删了", secretsOf(root, dpapi).list().isEmpty());
        assertTrue("必填的敏感项清掉之后：报缺必填", problemOf(store, "demo", schema).contains("缺少必填配置: apiKey"));
        assertEquals("别的项不动", "http://intranet.example/", store.stored("demo").values.get("baseUrl").getAsString());
        assertFalse("没存过的：返回 false，不建文件", store.unset("demo", schema, "retries"));

        store.set("demo", schema, "apiKey", "s3cr3t-value-XYZ");
        String result = store.purge("demo", schema);
        assertTrue(result, result.contains("密钥 1 条"));
        assertFalse(Files.exists(store.file("demo")));
        assertTrue(secretsOf(root, dpapi).list().isEmpty());
        assertTrue(store.stored("demo").values.isEmpty());
        // 配置文件被改成指向别的插件 / 模型的密钥名：purge 不替它删别人的
        store.set("demo", schema, "apiKey", "v");
        secretsOf(root, dpapi).set("cred.model.somebody", "not-yours");
        JsonObject edited = configFile(store);
        edited.getAsJsonObject("secrets").addProperty("apiKey", "secret:cred.model.somebody");
        Files.write(store.file("demo"), edited.toString().getBytes(StandardCharsets.UTF_8));
        store.purge("demo", schema);
        assertEquals(java.util.Collections.singletonList("cred.model.somebody"), secretsOf(root, dpapi).list());
    }

    @Test public void theSecretIsWrittenBeforeTheReference() throws Exception {
        Path root = tmp.newFolder("jar").toPath();
        // “配置目录”的位置上放了一个文件：配置文件写不了，模拟写到一半失败
        Path plugins = root.resolve(".minion/plugins");
        Files.createDirectories(plugins);
        Files.write(plugins.resolve("config"), new byte[0]);
        XorDpapi dpapi = new XorDpapi(0x5A);
        PluginConfigStore store = store(root, dpapi);
        try {
            store.set("demo", schema(), "apiKey", "s3cr3t-value-XYZ");
            fail("配置文件写不了时要报错");
        } catch (IOException expected) {
            // 留下的是一条没人引用的密钥（无害）；没有出现“引用指向空”的配置文件
        }
        assertEquals(1, secretsOf(root, dpapi).list().size());
        assertTrue(store.stored("demo").secrets.isEmpty());
        assertTrue("没有引用就当没设置：报的是缺必填", problemOf(store, "demo", schema()).contains("缺少必填配置: apiKey"));
    }

    @Test public void clearingASecretDropsTheReferenceBeforeTheSecret() throws Exception {
        Path root = tmp.newFolder("jar").toPath();
        XorDpapi dpapi = new XorDpapi(0x5A);
        PluginConfigStore store = store(root, dpapi);
        PluginUserConfig schema = schema();
        store.set("demo", schema, "apiKey", "s3cr3t-value-XYZ");
        assertTrue("测试前提：把配置文件设成只读", store.file("demo").toFile().setReadOnly());
        try {
            store.unset("demo", schema, "apiKey");
            fail("引用删不掉时要报错");
        } catch (IOException expected) {
            // 引用还在，密钥就一条都不能少：不然下次解析是“引用指向空”
        } finally {
            assertTrue(store.file("demo").toFile().setWritable(true));
        }
        assertEquals(1, secretsOf(root, dpapi).list().size());
        assertTrue(store.stored("demo").secrets.containsKey("apiKey"));
        assertEquals("s3cr3t-value-XYZ", store.resolve("demo", schema).text("apiKey"));
    }

    @Test public void valuesAreValidatedBeforeTheyAreStored() throws Exception {
        Path root = tmp.newFolder("jar").toPath();
        PluginConfigStore store = store(root, new XorDpapi(0x5A));
        PluginUserConfig schema = schema();
        String[] bad = {"ftp://x/", "http://" + repeat('a', 8193)};
        for (String value : bad) {
            try {
                store.set("demo", schema, "baseUrl", value);
                fail("不符合声明的值不能存: " + value.length());
            } catch (IOException expected) {
                assertTrue(expected.getMessage(), expected.getMessage().startsWith("插件 demo 的配置项 baseUrl 的值无效（"));
            }
        }
        try {
            store.set("demo", schema, "retries", "-1");
            fail();
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("不能小于 0"));
        }
        try {
            store.set("demo", schema, "nope", "x");
            fail();
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("没有声明配置项 nope"));
        }
        try {
            store.set("demo", schema, "apiKey", "   ");
            fail();
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("敏感项不能是空的"));
        }
        assertFalse("一样都没存，文件都不建", Files.exists(store.file("demo")));
        store.set("demo", schema, "baseUrl", "  http://intranet.example/  ");
        assertEquals("非敏感项去掉首尾空白", "http://intranet.example/", store.stored("demo").values.get("baseUrl").getAsString());
        store.set("demo", schema, "apiKey", "  padded-secret  ");
        assertEquals("敏感项原样保存", "  padded-secret  ", store.resolve("demo", schema).text("apiKey"));
    }

    @Test public void anUnknownVersionOrABrokenFileIsNotTreatedAsNoConfig() throws Exception {
        Path root = tmp.newFolder("jar").toPath();
        PluginConfigStore store = store(root, new XorDpapi(0x5A));
        PluginUserConfig schema = schema();
        store.set("demo", schema, "baseUrl", "http://intranet.example/");
        store.file("demo").toFile().setWritable(true);

        Files.write(store.file("demo"), "{\"v\":99,\"values\":{},\"secrets\":{}}".getBytes(StandardCharsets.UTF_8));
        assertTrue(problemOf(store, "demo", schema).contains("配置文件版本不认识"));
        Files.write(store.file("demo"), "{not json".getBytes(StandardCharsets.UTF_8));
        assertTrue(problemOf(store, "demo", schema).contains("配置文件读不出来"));
        Files.write(store.file("demo"), "[]".getBytes(StandardCharsets.UTF_8));
        assertTrue(problemOf(store, "demo", schema).contains("配置文件读不出来"));
        Files.write(store.file("demo"), "{\"v\":1,\"values\":[1],\"secrets\":{}}".getBytes(StandardCharsets.UTF_8));
        assertTrue(problemOf(store, "demo", schema).contains("配置文件读不出来"));
        // 存着的值按现在的声明再核一遍（升级后声明收紧了）
        Files.write(store.file("demo"),
                "{\"v\":1,\"values\":{\"retries\":\"three\"},\"secrets\":{}}".getBytes(StandardCharsets.UTF_8));
        String stale = problemOf(store, "demo", schema);
        assertTrue(stale, stale.contains("配置项 retries 的值无效（须是 整数）"));
    }

    @Test public void keysTheNewVersionNoLongerKnowsAreKeptButIgnored() throws Exception {
        Path root = tmp.newFolder("jar").toPath();
        XorDpapi dpapi = new XorDpapi(0x5A);
        PluginConfigStore store = store(root, dpapi);
        PluginUserConfig old = PluginUserConfig.parse(JsonParser.parseString("{\"legacy\":{\"type\":\"string\"},"
                + "\"oldSecret\":{\"type\":\"string\",\"sensitive\":true}}"));
        store.set("demo", old, "legacy", "kept-for-rollback");
        store.set("demo", old, "oldSecret", "old-secret-value");
        PluginUserConfig newer = schema();
        store.set("demo", newer, "apiKey", "s3cr3t-value-XYZ");

        PluginConfigStore.Resolved resolved = store.resolve("demo", newer);
        assertNull("新版本不认识的项不进有效配置", resolved.text("legacy"));
        assertNull(resolved.text("oldSecret"));
        assertEquals("s3cr3t-value-XYZ", resolved.text("apiKey"));
        PluginConfigStore.Stored stored = store.stored("demo");
        assertEquals("但存着的值不动（回退到旧版本还要用）", "kept-for-rollback", stored.values.get("legacy").getAsString());
        assertEquals("旧版本的密钥也还在", 2, secretsOf(root, dpapi).list().size());
        // 回退：旧版本照常读到自己的项
        assertEquals("old-secret-value", store.resolve("demo", old).text("oldSecret"));
    }

    @Test public void pluginNamesThatAreNotSafeSegmentsAreRefused() throws Exception {
        Path root = tmp.newFolder("jar").toPath();
        PluginConfigStore store = store(root, new XorDpapi(0x5A));
        for (String name : new String[]{"../x", "a/b", "", ".", "..", "a:b", null}) {
            try {
                store.file(name);
                fail("不该接受: " + name);
            } catch (IOException expected) {
                assertTrue(expected.getMessage(), expected.getMessage().contains("插件名不合法"));
            }
        }
        assertFalse(Files.exists(root.resolve("x.json")));
    }

    private static String repeat(char c, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) sb.append(c);
        return sb.toString();
    }
}
