package com.minion.core.config;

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

    @Test public void withoutModelJsonThePropertiesDecideAsBefore() throws Exception {
        Path dir = dir("plain");
        Config config = Config.load(dir);
        HeadlessModelConfig.Resolved resolved = HeadlessModelConfig.resolve(dir, config, null, null);
        assertEquals("config.properties", resolved.source);
        assertEquals("deepseek-v4-flash", resolved.model.modelName);
        assertEquals("", resolved.model.apiKey);
        assertEquals(8192, resolved.model.maxOutputTokens);
        assertEquals(128000, resolved.model.maxContextTokens);
        assertFalse("命令行不该生成 model.json", Files.exists(dir.resolve("model.json")));
        HeadlessModelConfig.Resolved named = HeadlessModelConfig.resolve(dir, config, "some-model", null);
        assertEquals("不在 model.json 里的 --model 仍按模型名用", "some-model", named.model.modelName);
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

    @Test public void corruptModelJsonIsLeftAloneAndFallsBackToProperties() throws Exception {
        Path dir = dir("corrupt");
        modelJson(dir, "{not json");
        HeadlessModelConfig.Resolved resolved = HeadlessModelConfig.resolve(dir, Config.load(dir), null, null);
        assertEquals("config.properties", resolved.source);
        assertEquals("只读路径不备份、不重建", "{not json",
                new String(Files.readAllBytes(dir.resolve("model.json")), StandardCharsets.UTF_8));
        assertFalse(Files.exists(dir.resolve("model.json.bak")));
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
