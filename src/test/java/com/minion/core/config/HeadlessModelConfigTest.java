package com.minion.core.config;

import com.minion.core.security.SecretRef;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 无界面模式（-p / eval --run）用哪个模型。以前只认 config.properties 的 model.*，界面里配置的模型
 * （model.json）命令行根本看不到——内网用户在界面里填好密钥再跑冒烟脚本，拿到的仍是空密钥（2026-12-06）。
 */
public class HeadlessModelConfigTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private Path dir(String name) throws Exception { return tmp.newFolder(name).toPath(); }

    private static void modelJson(Path dir, String json) throws Exception {
        Files.write(dir.resolve("model.json"), json.getBytes(StandardCharsets.UTF_8));
    }

    private static final String STORED = "{\"models\":["
            + "{\"displayName\":\"内网模型\",\"url\":\"http://10.0.0.1/v1/chat/completions\",\"apiKey\":\"stored-key\","
            + "\"modelName\":\"intranet-70b\",\"provider\":\"\",\"thinking\":false,\"reasoningEffort\":\"max\","
            + "\"maxOutputTokens\":4096,\"maxContextTokens\":65536,\"compressThreshold\":0.8,\"stableContextTokens\":0,\"keepRecentMessages\":50},"
            + "{\"displayName\":\"备用\",\"url\":\"http://10.0.0.2/v1/chat/completions\",\"apiKey\":\"backup-key\","
            + "\"modelName\":\"backup-7b\",\"provider\":\"\"}],"
            + "\"currentModelName\":\"备用\",\"defaultModelName\":\"内网模型\"}";

    /** 界面把密钥存进密钥库之后的 model.json：密钥一栏只有 secret: 引用。这里密钥库里没有对应条目（换机器、条目丢了、解不开） */
    private static final String REFERENCED = "{\"models\":["
            + "{\"displayName\":\"内网模型\",\"url\":\"http://10.0.0.1/v1/chat/completions\",\"apiKey\":\""
            + SecretRef.PREFIX + SecretRef.name(ModelManager.CREDENTIAL_PREFIX, SecretRef.slug("内网模型")) + "\","
            + "\"modelName\":\"intranet-70b\",\"provider\":\"\",\"thinking\":false,\"reasoningEffort\":\"max\","
            + "\"maxOutputTokens\":4096,\"maxContextTokens\":65536,\"compressThreshold\":0.8,\"stableContextTokens\":0,\"keepRecentMessages\":50}],"
            + "\"currentModelName\":\"内网模型\",\"defaultModelName\":\"内网模型\"}";

    /** 有意不填密钥的模型（内网不校验密钥的本地模型） */
    private static final String KEYLESS = "{\"models\":["
            + "{\"displayName\":\"免密\",\"url\":\"http://10.0.0.3/v1/chat/completions\",\"apiKey\":\"\","
            + "\"modelName\":\"local-7b\",\"provider\":\"\",\"thinking\":false,\"reasoningEffort\":\"max\","
            + "\"maxOutputTokens\":4096,\"maxContextTokens\":65536,\"compressThreshold\":0.8,\"stableContextTokens\":0,\"keepRecentMessages\":50}],"
            + "\"currentModelName\":\"免密\",\"defaultModelName\":\"免密\"}";

    @Test public void withoutAnyModelConfigurationItIsAConfigurationErrorNotARequestToTheFactoryAddress() throws Exception {
        Path dir = dir("plain");
        Config config = Config.load(dir);
        HeadlessModelConfig.Resolved resolved = HeadlessModelConfig.resolve(dir, config, null, null);
        // 模型对象照旧按 config.properties 拼出来（只要配置对象的调用方不受影响）；但这条路没人显式配过地址和密钥，
        // 取到的是出厂公网地址加空密钥——以前就这么发出去（必然 401），现在算配置错误（2026-12-13 审查整改）
        assertEquals("config.properties", resolved.source);
        assertEquals("deepseek-v4-flash", resolved.model.modelName);
        assertEquals("https://api.deepseek.com/v1/chat/completions", resolved.model.url);
        assertEquals("", resolved.model.apiKey);
        assertEquals(8192, resolved.model.maxOutputTokens);
        assertEquals(128000, resolved.model.maxContextTokens);
        assertNotNull(resolved.configurationError);
        assertTrue(resolved.configurationError, resolved.configurationError.contains("没有配置模型"));
        assertNull("文件本来就不存在，不算读不了", resolved.storedProblem);
        assertFalse("命令行不该生成 model.json", Files.exists(dir.resolve("model.json")));
        HeadlessModelConfig.Resolved named = HeadlessModelConfig.resolve(dir, config, "some-model", null);
        assertEquals("不在 model.json 里的 --model 仍按模型名用", "some-model", named.model.modelName);
        assertTrue(named.configurationError, named.configurationError.contains("some-model"));
    }

    @Test public void anExplicitAddressOrKeyInPropertiesIsEnoughToRun() throws Exception {
        Path dir = dir("explicit");
        // config.properties 只写了地址（内网不校验密钥的本地服务）：显式配置，照常往下走
        Files.write(dir.resolve("config.properties"), "model.url=http://127.0.0.1:1/local\n"
                .getBytes(StandardCharsets.UTF_8));
        HeadlessModelConfig.Resolved resolved = HeadlessModelConfig.resolve(dir, Config.load(dir), null, null);
        assertNull(resolved.configurationError);
        assertEquals("http://127.0.0.1:1/local", resolved.model.url);
        // --config 给的地址同理：什么都没配的目录，单靠一条 --config model.url=… 就可以跑（内网不校验密钥的本地服务）
        Path bare = dir("typed");
        HeadlessModelConfig.Resolved typed = HeadlessModelConfig.resolve(bare, Config.load(bare), null,
                Collections.singletonList("model.url=http://127.0.0.1:1/typed"));
        assertNull(typed.configurationError);
        assertEquals("http://127.0.0.1:1/typed", typed.model.url);
    }

    @Test public void theModelConfiguredInTheGuiIsUsedWhenPropertiesHaveNoKey() throws Exception {
        Path dir = dir("gui");
        modelJson(dir, STORED);
        HeadlessModelConfig.Resolved resolved = HeadlessModelConfig.resolve(dir, Config.load(dir), null, null);
        assertEquals("model.json", resolved.source);
        assertEquals("intranet-70b", resolved.model.modelName);
        assertEquals("stored-key", resolved.model.apiKey);
        assertEquals("默认模型（不是上次用的那个）", "内网模型", resolved.model.displayName);
        assertEquals(65536, resolved.model.maxContextTokens);
        assertFalse(Files.exists(dir.resolve("model.json.bak")));
    }

    @Test public void anExplicitPropertiesKeyStillWinsForSdkAndScriptUsers() throws Exception {
        Path dir = dir("sdk");
        modelJson(dir, STORED);
        Files.write(dir.resolve("config.properties"), ("model.key=properties-key\nmodel.name=props-model\n")
                .getBytes(StandardCharsets.UTF_8));
        Config config = Config.load(dir);
        HeadlessModelConfig.Resolved resolved = HeadlessModelConfig.resolve(dir, config, null, null);
        assertEquals("config.properties", resolved.source);
        assertEquals("props-model", resolved.model.modelName);
        assertEquals("properties-key", resolved.model.apiKey);
    }

    @Test public void modelFlagSelectsAGuiModelByDisplayNameOrModelName() throws Exception {
        Path dir = dir("named");
        modelJson(dir, STORED);
        Config config = Config.load(dir);
        assertEquals("backup-7b", HeadlessModelConfig.resolve(dir, config, "备用", null).model.modelName);
        assertEquals("内网模型", HeadlessModelConfig.resolve(dir, config, "intranet-70b", null).model.displayName);
    }

    @Test public void configOverridesLayerOnTopOfTheResolvedModelWithoutChangingItsSource() throws Exception {
        Path dir = dir("overridden");
        modelJson(dir, STORED);
        Config config = Config.load(dir);
        List<String> overrides = Arrays.asList("model.url=http://127.0.0.1:9/v1/chat/completions",
                "model.maxOutputTokens=300", "model.maxContextTokens=8192", "model.thinking=true",
                "model.compressThreshold=0.5", "agent.childConcurrency=1");
        ConfigOverrides.apply(config, overrides);
        HeadlessModelConfig.Resolved resolved = HeadlessModelConfig.resolve(dir, config, null, overrides);
        assertEquals("来源不变：密钥仍取自界面配置的模型", "model.json", resolved.source);
        assertEquals("stored-key", resolved.model.apiKey);
        assertEquals("http://127.0.0.1:9/v1/chat/completions", resolved.model.url);
        assertEquals(300, resolved.model.maxOutputTokens);
        assertEquals(8192, resolved.model.maxContextTokens);
        assertTrue(resolved.model.thinking);
        assertEquals(0.5, resolved.model.compressThreshold, 1e-9);
        assertEquals("intranet-70b", resolved.model.modelName);
        HeadlessModelConfig.Resolved renamed = HeadlessModelConfig.resolve(dir, Config.load(dir), null,
                Collections.singletonList("model.name=other-name"));
        assertEquals("other-name", renamed.model.modelName);
        assertEquals("叠加后的配置有新的指纹：档案要按它归档",
                com.minion.core.agent.ModelProbe.fingerprint(resolved.model),
                com.minion.core.agent.ModelProbe.fingerprint(HeadlessModelConfig.resolve(dir, config, null, overrides).model));
        assertFalse(com.minion.core.agent.ModelProbe.fingerprint(resolved.model)
                .equals(com.minion.core.agent.ModelProbe.fingerprint(ModelManager.load(dir).defaultModel().copy())));
    }

    @Test public void aGuiModelKeepsItsFingerprintSoItsCapabilityProfileIsFound() throws Exception {
        Path dir = dir("fingerprint");
        modelJson(dir, STORED);
        ModelConfig fromGui = ModelManager.load(dir).defaultModel().copy();
        ModelConfig headless = HeadlessModelConfig.resolve(dir, Config.load(dir), null, null).model;
        assertEquals("界面做过的“模型自检”归档在 model.json 默认模型的指纹下，命令行必须算出同一个指纹",
                com.minion.core.agent.ModelProbe.fingerprint(fromGui),
                com.minion.core.agent.ModelProbe.fingerprint(headless));
    }

    @Test public void corruptModelJsonIsLeftAloneAndReportedInsteadOfSilentlyUsingTheFactoryAddress() throws Exception {
        Path dir = dir("corrupt");
        modelJson(dir, "{not json");
        HeadlessModelConfig.Resolved resolved = HeadlessModelConfig.resolve(dir, Config.load(dir), null, null);
        // 以前：一声不响地当作没有 model.json，退回 config.properties 的出厂公网地址（2026-12-13 审查整改）
        assertNotNull(resolved.storedProblem);
        assertTrue(resolved.storedProblem, resolved.storedProblem.contains("JsonSyntaxException"));
        assertNotNull(resolved.configurationError);
        assertTrue(resolved.configurationError, resolved.configurationError.contains("model.json 读不了"));
        assertEquals("只读路径不备份、不重建", "{not json",
                new String(Files.readAllBytes(dir.resolve("model.json")), StandardCharsets.UTF_8));
        assertFalse(Files.exists(dir.resolve("model.json.bak")));
        // config.properties 里显式配了地址：不再依赖 model.json，照常往下走（读不了的原因仍然报出来）
        Files.write(dir.resolve("config.properties"), "model.url=http://127.0.0.1:1/local\n"
                .getBytes(StandardCharsets.UTF_8));
        HeadlessModelConfig.Resolved explicit = HeadlessModelConfig.resolve(dir, Config.load(dir), null, null);
        assertNull(explicit.configurationError);
        assertEquals("http://127.0.0.1:1/local", explicit.model.url);
        assertNotNull(explicit.storedProblem);
        // 内容是合法 JSON、但不是对象；或者里面没有可用的模型条目：同样算读不了，都报配置错误
        Path notObject = dir("array");
        modelJson(notObject, "[1,2]");
        HeadlessModelConfig.Resolved array = HeadlessModelConfig.resolve(notObject, Config.load(notObject), null, null);
        assertTrue(array.storedProblem, array.storedProblem.contains("不是 JSON 对象"));
        assertNotNull(array.configurationError);
        Path noModels = dir("empty");
        modelJson(noModels, "{\"models\":[{\"displayName\":\" \"}]}");
        HeadlessModelConfig.Resolved empty = HeadlessModelConfig.resolve(noModels, Config.load(noModels), null, null);
        assertTrue(empty.storedProblem, empty.storedProblem.contains("没有可用的模型条目"));
        assertNotNull(empty.configurationError);
    }

    @Test public void anUnresolvableKeyReferenceIsAConfigurationErrorNotAFallback() throws Exception {
        Path dir = dir("unresolved");
        modelJson(dir, REFERENCED);
        // config.properties 里另有一个地址：如果退回这条路，来源和地址都会变成这里的
        Files.write(dir.resolve("config.properties"), "model.url=http://127.0.0.1:1/properties-path\n"
                .getBytes(StandardCharsets.UTF_8));
        Config config = Config.load(dir);
        HeadlessModelConfig.Resolved resolved = HeadlessModelConfig.resolve(dir, config, null, null);
        assertEquals("引用字符串不能当密钥", "", resolved.model.apiKey);
        assertEquals("没有退回 config.properties", "model.json", resolved.source);
        assertEquals("http://10.0.0.1/v1/chat/completions", resolved.model.url);
        assertNotNull(resolved.configurationError);
        assertTrue(resolved.configurationError,
                resolved.configurationError.contains("内网模型") && resolved.configurationError.contains("cred.model."));
        // --model 指名它（续跑沿用原会话的模型也走这条）同样是配置错误
        HeadlessModelConfig.Resolved named = HeadlessModelConfig.resolve(dir, config, "内网模型", null);
        assertEquals("model.json", named.source);
        assertNotNull(named.configurationError);
        assertTrue(named.configurationError, named.configurationError.contains("内网模型"));
    }

    @Test public void aKeyGivenSomewhereElseClearsTheConfigurationError() throws Exception {
        Path dir = dir("unresolved-override");
        modelJson(dir, REFERENCED);
        // --config 另给了密钥（命令行的临时覆盖）：照旧按 config.properties 取，不报配置错误
        Config config = Config.load(dir);
        List<String> overrides = Arrays.asList("model.url=http://127.0.0.1:1/typed", "model.key=typed-key");
        ConfigOverrides.apply(config, overrides);
        HeadlessModelConfig.Resolved typed = HeadlessModelConfig.resolve(dir, config, null, overrides);
        assertNull(typed.configurationError);
        assertEquals("typed-key", typed.model.apiKey);
        assertEquals("http://127.0.0.1:1/typed", typed.model.url);
        // --model 指名的模型密钥解不开，但 --config 给了密钥：用这个模型和这个密钥
        HeadlessModelConfig.Resolved named = HeadlessModelConfig.resolve(dir, config, "内网模型", overrides);
        assertNull(named.configurationError);
        assertEquals("密钥来自 --config", "typed-key", named.model.apiKey);
        assertEquals("http://127.0.0.1:1/typed", named.model.url);
        // config.properties 文件里的显式密钥：给 SDK、脚本用的配置照旧优先
        Files.write(dir.resolve("config.properties"), "model.key=properties-key\n".getBytes(StandardCharsets.UTF_8));
        HeadlessModelConfig.Resolved props = HeadlessModelConfig.resolve(dir, Config.load(dir), null, null);
        assertNull(props.configurationError);
        assertEquals("config.properties", props.source);
        assertEquals("properties-key", props.model.apiKey);
    }

    @Test public void aModelThatSimplyHasNoKeyIsNotAConfigurationError() throws Exception {
        Path dir = dir("keyless");
        modelJson(dir, KEYLESS);
        HeadlessModelConfig.Resolved resolved = HeadlessModelConfig.resolve(dir, Config.load(dir), null, null);
        // 内网不校验密钥的本地模型：用户有意没填，不是解不开——用它自己的地址
        // （2026-12-13 审查整改：以前退回 config.properties，那里没写地址时是出厂的公网网关）
        assertNull(resolved.configurationError);
        assertNull(resolved.credentialWarning);
        assertEquals("model.json", resolved.source);
        assertEquals("http://10.0.0.3/v1/chat/completions", resolved.model.url);
        assertEquals("", resolved.model.apiKey);
        HeadlessModelConfig.Resolved named = HeadlessModelConfig.resolve(dir, Config.load(dir), "免密", null);
        assertNull("指名一个没填密钥的模型：原样交给模型那头", named.configurationError);
        assertEquals("model.json", named.source);
        // config.properties 里显式写了地址：仍按 config.properties 取（给 SDK、脚本用的显式配置优先）
        Files.write(dir.resolve("config.properties"), "model.url=http://127.0.0.1:1/properties\n"
                .getBytes(StandardCharsets.UTF_8));
        HeadlessModelConfig.Resolved props = HeadlessModelConfig.resolve(dir, Config.load(dir), null, null);
        assertNull(props.configurationError);
        assertEquals("config.properties", props.source);
        assertEquals("http://127.0.0.1:1/properties", props.model.url);
    }

    @Test public void overridesApplyInOrderAndRejectAnythingThatIsNotKeyValue() throws Exception {
        Config config = Config.load(dir("overrides"));
        List<String> overrides = Arrays.asList("model.maxContextTokens=8192", "note=a=b", " pad.key =value");
        ConfigOverrides.apply(config, overrides);
        assertEquals("8192", config.get("model.maxContextTokens", ""));
        assertEquals("a=b", config.get("note", ""));
        assertEquals("键两头的空白去掉", "value", config.get("pad.key", ""));
        assertEquals(Arrays.asList("a=1", "b=2"), ConfigOverrides.of(new java.util.LinkedHashMap<String, String>() {{
            put("a", "1"); put("b", "2");
        }}));
        try {
            ConfigOverrides.apply(config, Collections.singletonList("model.maxContextTokens:8192"));
            fail("不是 key=value 的写法不能悄悄忽略");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("model.maxContextTokens:8192"));
        }
        assertEquals("上一次失败的覆盖不生效", "8192", config.get("model.maxContextTokens", ""));
    }

    @Test public void overridesNeverTouchTheConfigFile() throws Exception {
        Path dir = dir("untouched");
        byte[] before = ("model.maxOutputTokens=8192\nnote=original\n").getBytes(StandardCharsets.UTF_8);
        Files.write(dir.resolve("config.properties"), before);
        Config config = Config.load(dir);
        ConfigOverrides.apply(config, Arrays.asList("model.maxOutputTokens=300", "agent.childConcurrency=1", "note="));
        assertEquals("300", config.get("model.maxOutputTokens", ""));
        assertEquals("1", config.get("agent.childConcurrency", ""));
        assertEquals("空值的覆盖视同没给，仍读文件", "original", config.get("note", ""));
        assertArrayEquals("命令行的临时覆盖不能重写用户的 config.properties（Config.set 会写回，这里不能走它）",
                before, Files.readAllBytes(dir.resolve("config.properties")));
        config.set("model.maxOutputTokens", "1024");
        assertFalse("对照：set 才是写回配置", Arrays.equals(before, Files.readAllBytes(dir.resolve("config.properties"))));
    }
}
