package com.minion.core.config;

import com.google.gson.Gson;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class ModelManagerTest {
    @Test public void defaultSelectionPersistsIndependentlyFromCurrent() throws Exception {
        Path dir=jarDir();ModelManager m=ModelManager.load(dir);String original=m.currentName();
        assertTrue(m.setDefault("qwen3-max"));assertEquals(original,m.currentName());
        ModelManager restored=ModelManager.load(dir);assertEquals("qwen3-max",restored.defaultName());assertEquals(original,restored.currentName());
        assertFalse(restored.setDefault("missing"));assertEquals("qwen3-max",restored.defaultName());
    }
    @Test public void legacyDefaultMigratesFromCurrentModel() throws Exception {
        Path dir=jarDir();ModelManager m=ModelManager.load(dir);m.setCurrent("qwen3-max");
        Path file=dir.resolve("model.json");com.google.gson.JsonObject data=com.google.gson.JsonParser.parseString(new String(Files.readAllBytes(file),StandardCharsets.UTF_8)).getAsJsonObject();
        data.remove("defaultModelName");Files.write(file,data.toString().getBytes(StandardCharsets.UTF_8));
        assertEquals("qwen3-max",ModelManager.load(dir).defaultName());
    }
    @Test public void deletedDefaultFallsBackAndSurvivesReload() throws Exception {
        Path dir=jarDir();ModelManager m=ModelManager.load(dir);m.setDefault("qwen3-max");assertTrue(m.remove("qwen3-max"));
        assertEquals("deepseek-v4-flash",m.defaultName());assertEquals(m.defaultName(),ModelManager.load(dir).defaultName());
    }

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private Path jarDir() throws IOException { return tmp.newFolder("jar").toPath(); }

    /** 无文件时生成 deepseek + qwen 双默认并落盘 */
    @Test
    public void load_createsDefaultModels() throws IOException {
        Path dir = jarDir();
        ModelManager m = ModelManager.load(dir);
        assertEquals(2, m.list().size());
        ModelConfig c = m.current();
        assertEquals("deepseek-v4-flash", c.displayName);
        assertEquals(900000, c.maxContextTokens);
        assertEquals("", c.apiKey);
        assertEquals("max", c.reasoningEffort);
        assertEquals(8192, c.maxOutputTokens);
        ModelConfig q = m.get("qwen3-max");
        assertNotNull(q);
        assertEquals("https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions", q.url);
        assertEquals("qwen3-max", q.modelName);
        assertEquals("qwen", q.provider);
        assertTrue(q.thinking);
        assertEquals("xhigh", q.reasoningEffort);
        assertEquals(8192, q.maxOutputTokens);
        assertEquals(131072, q.maxContextTokens);
        assertEquals(0.8, q.compressThreshold, 1e-9);
        assertEquals(50, q.keepRecentMessages);
        assertEquals("", q.apiKey);
        assertTrue(Files.exists(dir.resolve("model.json")));
    }

    /** 新增 + 持久化重载 */
    @Test
    public void addAndReload_restoresModels() throws IOException {
        Path dir = jarDir();
        ModelManager m = ModelManager.load(dir);
        ModelConfig q = new ModelConfig();
        q.displayName = "qwen-test"; q.url = "http://x"; q.modelName = "qwen-max";
        q.thinking = false; q.maxContextTokens = 8192;
        assertTrue(m.add(q));
        m.setCurrent("qwen-test");
        ModelManager m2 = ModelManager.load(dir);
        assertEquals(3, m2.list().size());
        assertEquals("qwen-test", m2.currentName());
        assertEquals(8192, m2.current().maxContextTokens);
        assertEquals("qwen-max", m2.current().modelName);
    }

    /** 修改模型时 SFM sessionId 必须复制并持久化，重新打开表单不能丢失。 */
    @Test
    public void update_persistsSfmSessionId() throws IOException {
        Path dir = jarDir();
        ModelManager m = ModelManager.load(dir);
        ModelConfig c = m.current().copy();
        c.provider = "sfm-agent";
        c.modelName = "";
        c.sessionId = "7b9a3896-c0f6-4148-b2ab-15a82e6fbb75";
        m.update(c);
        assertEquals(c.sessionId, m.current().sessionId);
        assertEquals(c.sessionId, ModelManager.load(dir).current().sessionId);
    }
    @Test public void stableWorksetSurvivesCopyUpdateAndReloadWithoutChangingLegacyDefaults() throws IOException {
        Path dir=jarDir(); ModelManager m=ModelManager.load(dir);
        assertEquals(0,m.current().stableContextTokens);
        ModelConfig edited=m.current().copy(); edited.stableContextTokens=180000;
        assertEquals(0,m.current().stableContextTokens);
        m.update(edited);
        assertEquals(180000,ModelManager.load(dir).current().stableContextTokens);
    }
    /** 旧迁移（v1）把 80K/120K 改成 150K；v2 起「自动压缩点」填多少就是多少，被写进去的 150000 会被当成用户显式填的，
     *  所以归一为留空（0）——留空的规则与改动前逐个相同。迁移只跑一次，之后用户手动填的值不动。 */
    @Test public void legacyWorksetsEndUpBlankAndLaterEditsStayUserOwned() throws IOException {
        Path dir=jarDir(); ModelManager m=ModelManager.load(dir);
        ModelConfig deepseek=m.current().copy(); deepseek.stableContextTokens=120000; deepseek.apiKey="keep-existing-key";
        m.update(deepseek);
        ModelConfig flash=ModelManager.createQwen(); flash.displayName="内网 Qwen3.8 Flash";
        flash.modelName="qwen3.8-flash"; flash.stableContextTokens=80000; m.add(flash);
        ModelConfig custom=ModelManager.createDeepseek(); custom.displayName="自定义 DeepSeek";
        custom.stableContextTokens=180000; m.add(custom);
        ModelConfig unrelated=m.get("qwen3-max").copy(); unrelated.stableContextTokens=80000; m.update(unrelated);

        Path file=dir.resolve("model.json");
        com.google.gson.JsonObject legacy=com.google.gson.JsonParser.parseString(
                new String(Files.readAllBytes(file),StandardCharsets.UTF_8)).getAsJsonObject();
        legacy.remove("contextTriggerMigrationVersion");
        Files.write(file,legacy.toString().getBytes(StandardCharsets.UTF_8));
        ModelManager migrated=ModelManager.load(dir);
        assertEquals("v1 的 150K 随 v2 归一为留空",0,migrated.get(deepseek.displayName).stableContextTokens);
        assertEquals(0,migrated.get(flash.displayName).stableContextTokens);
        assertEquals("keep-existing-key",migrated.get(deepseek.displayName).apiKey);
        assertEquals("不是 150000 的显式值原样保留",180000,migrated.get(custom.displayName).stableContextTokens);
        assertEquals(80000,migrated.get(unrelated.displayName).stableContextTokens);

        ModelConfig laterEdit=migrated.get(flash.displayName).copy(); laterEdit.stableContextTokens=80000;
        migrated.update(laterEdit);
        assertEquals(80000,ModelManager.load(dir).get(flash.displayName).stableContextTokens);
    }

    /** 已经做过 v1 迁移的 model.json（版本号 1，里面存着 150000）：升级后这些 150000 归一为留空。
     *  审查指出：128K 窗口的 Qwen3.8-Flash 上它会让压缩线从 104857 晚到 122880，而用户从没填过这个数。 */
    @Test public void aV1FileWithMigrated150kBecomesBlankSoSmallWindowsKeepTheirOldLine() throws IOException {
        Path dir=jarDir(); ModelManager m=ModelManager.load(dir);
        ModelConfig flash=ModelManager.createQwen(); flash.displayName="内网 Qwen3.8 Flash"; flash.modelName="qwen3.8-flash";
        flash.stableContextTokens=150000; m.add(flash);                          // 窗口 131072：v1 迁移写进去的
        ModelConfig typed=ModelManager.createDeepseek(); typed.displayName="手填 150K"; typed.stableContextTokens=150000; m.add(typed);
        ModelConfig other=ModelManager.createDeepseek(); other.displayName="别的值"; other.stableContextTokens=120000; m.add(other);
        m.update(m.get(m.defaultName()).copy());                                // 落盘，版本号写的是当前值
        Path file=dir.resolve("model.json");
        com.google.gson.JsonObject v1=com.google.gson.JsonParser.parseString(
                new String(Files.readAllBytes(file),StandardCharsets.UTF_8)).getAsJsonObject();
        v1.addProperty("contextTriggerMigrationVersion",1);                     // 模拟升级前的文件
        Files.write(file,v1.toString().getBytes(StandardCharsets.UTF_8));

        ModelManager upgraded=ModelManager.load(dir);
        assertEquals(0,upgraded.get(flash.displayName).stableContextTokens);
        assertEquals(0,upgraded.get(typed.displayName).stableContextTokens);
        assertEquals(120000,upgraded.get(other.displayName).stableContextTokens);
        assertEquals("128K 窗口留空：压缩线回到 104857，而不是显式 150000 时的 122880",
                104857,com.minion.core.config.ContextSettings.lineOf(upgraded.get(flash.displayName)));
        com.google.gson.JsonObject saved=com.google.gson.JsonParser.parseString(
                new String(Files.readAllBytes(file),StandardCharsets.UTF_8)).getAsJsonObject();
        assertEquals(2,saved.get("contextTriggerMigrationVersion").getAsInt());

        // 迁移只跑一次：之后用户在设置里真的填了 150000（窗口足够大时允许），不会被再次抹掉
        ModelConfig explicit=upgraded.get(typed.displayName).copy(); explicit.stableContextTokens=150000; upgraded.update(explicit);
        assertEquals(150000,ModelManager.load(dir).get(typed.displayName).stableContextTokens);
    }

    /** 拒绝删除最后一个模型 */
    @Test
    public void remove_lastModelRejected() throws IOException {
        Path dir = jarDir();
        ModelManager m = ModelManager.load(dir);
        assertTrue(m.remove("deepseek-v4-flash")); // 先删到只剩一个
        assertEquals(1, m.list().size());
        assertFalse(m.remove(m.currentName()));    // 最后一个不可删
        assertEquals(1, m.list().size());
    }

    /** 删除当前模型成功，current 回退到剩余第一个 */
    @Test
    public void remove_otherModelOkAndCurrentFallsBack() throws IOException {
        Path dir = jarDir();
        ModelManager m = ModelManager.load(dir);
        m.setCurrent("qwen3-max");
        assertTrue(m.remove("deepseek-v4-flash"));
        assertEquals(1, m.list().size());
        assertEquals("qwen3-max", m.current().displayName);
    }

    /** 损坏文件：备份 .bak + 重建默认 */
    @Test
    public void load_corruptFileBacksUpAndRebuilds() throws IOException {
        Path dir = jarDir();
        Files.write(dir.resolve("model.json"), "{broken".getBytes(StandardCharsets.UTF_8));
        ModelManager m = ModelManager.load(dir);
        assertEquals(2, m.list().size());
        assertTrue(Files.exists(dir.resolve("model.json.bak")));
    }

    /** 合法 JSON 但结构无效（键名错误）：备份 .bak + 重建默认（区别于文件缺失不备份） */
    @Test
    public void load_structureInvalidJsonBacksUpAndRebuilds() throws IOException {
        Path dir = jarDir();
        Files.write(dir.resolve("model.json"),
                "{\"model\":[{\"displayName\":\"x\"}]}".getBytes(StandardCharsets.UTF_8));
        ModelManager m = ModelManager.load(dir);
        assertEquals(2, m.list().size());
        assertEquals("deepseek-v4-flash", m.current().displayName);
        assertTrue(Files.exists(dir.resolve("model.json.bak")));
    }

    /** displayName 为 null 的条目被过滤，不破坏"至少一个可用模型"不变式 */
    @Test
    public void load_nullDisplayNameEntryFiltered() throws IOException {
        Path dir = jarDir();
        String json = "{\"models\":[{\"displayName\":null,\"url\":\"http://x\"}],\"currentModelName\":\"deepseek-v4-flash\"}";
        Files.write(dir.resolve("model.json"), json.getBytes(StandardCharsets.UTF_8));
        ModelManager m = ModelManager.load(dir);
        assertEquals(2, m.list().size());
        assertNotNull(m.current());
        assertEquals("deepseek-v4-flash", m.current().displayName);
    }

    /** 合法已有配置（仅 deepseek 自定义模型）：重载后原样保留，不追加千问、不备份（零迁移） */
    @Test
    public void load_validExistingFileUntouched() throws IOException {
        Path dir = jarDir();
        String json = "{\"models\":[{\"displayName\":\"custom-deepseek\",\"url\":\"http://custom\",\"apiKey\":\"sk-x\","
                + "\"modelName\":\"deepseek-custom\",\"provider\":\"deepseek\",\"thinking\":false,"
                + "\"maxContextTokens\":64000,\"compressThreshold\":0.6,\"keepRecentMessages\":5}],"
                + "\"currentModelName\":\"custom-deepseek\"}";
        Files.write(dir.resolve("model.json"), json.getBytes(StandardCharsets.UTF_8));
        ModelManager m = ModelManager.load(dir);
        assertEquals(1, m.list().size());
        ModelConfig c = m.current();
        assertEquals("custom-deepseek", c.displayName);
        assertEquals("http://custom", c.url);
        assertEquals("sk-x", c.apiKey);
        assertFalse(c.thinking);
        assertEquals("旧配置缺少 maxOutputTokens 时应自动迁移", 8192, c.maxOutputTokens);
        assertEquals(64000, c.maxContextTokens);
        assertFalse(Files.exists(dir.resolve("model.json.bak")));
    }

    /** 旧 model.json 缺 reasoningEffort：按 provider 归一化（qwen→xhigh，其余→max） */
    @Test
    public void load_missingReasoningEffortNormalized() throws IOException {
        Path dir = jarDir();
        String json = "{\"models\":["
                + "{\"displayName\":\"q\",\"url\":\"http://q\",\"modelName\":\"qwen3-max\",\"provider\":\"qwen\",\"maxContextTokens\":131072},"
                + "{\"displayName\":\"d\",\"url\":\"http://d\",\"modelName\":\"deepseek-v4-flash\",\"provider\":\"deepseek\",\"maxContextTokens\":900000}"
                + "],\"currentModelName\":\"q\"}";
        Files.write(dir.resolve("model.json"), json.getBytes(StandardCharsets.UTF_8));
        ModelManager m = ModelManager.load(dir);
        assertEquals("xhigh", m.get("q").reasoningEffort);
        assertEquals("max", m.get("d").reasoningEffort);
    }

    /** 原子写：save 后无 .tmp 残留，文件内容可被 Gson 重新解析 */
    @Test
    public void save_atomicWriteNoTmpAndReparsable() throws IOException {
        Path dir = jarDir();
        ModelManager m = ModelManager.load(dir); // 首次落盘走原子写
        ModelConfig q = new ModelConfig();
        q.displayName = "qwen-test"; q.url = "http://x"; q.modelName = "qwen-max";
        assertTrue(m.add(q));                    // 再次触发原子写
        assertFalse("原子写不得残留 model.json.tmp", Files.exists(dir.resolve("model.json.tmp")));
        String json = new String(Files.readAllBytes(dir.resolve("model.json")), StandardCharsets.UTF_8);
        Map<String, Object> parsed = new Gson().fromJson(json, Map.class); // 内容可被 Gson 重新解析
        List<?> models = (List<?>) parsed.get("models");
        assertNotNull(models);
        assertEquals(3, models.size());
    }

    @Test public void writeFailureReturnsFalseAndRollsBackEveryMutation() throws Exception {
        Path dir = jarDir();
        ModelManager m = ModelManager.load(dir);
        String original = m.currentName();
        ModelConfig edited = m.current().copy();
        edited.apiKey = "must-not-leak-into-memory-after-failed-save";
        Path moved = dir.resolveSibling(dir.getFileName() + "-moved");
        Files.move(dir, moved);
        Files.write(dir, new byte[]{1}); // 以普通文件阻塞 <jarDir>/model.json 的创建

        ModelConfig added = ModelManager.createQwen();
        added.displayName = "write-failure-probe";
        assertFalse(m.add(added));
        assertEquals(2, m.list().size());
        assertNull(m.get(added.displayName));
        assertFalse(m.update(edited));
        assertEquals(original, m.currentName());
        assertFalse("must-not-leak-into-memory-after-failed-save".equals(m.current().apiKey));
        assertFalse(m.setDefault("qwen3-max"));
        assertEquals(original, m.defaultName());
        assertFalse(m.setCurrent("qwen3-max"));
        assertEquals(original, m.currentName());
        assertFalse(m.remove("qwen3-max"));
        assertNotNull(m.get("qwen3-max"));
        assertFalse(Files.exists(dir.resolve("model.json")));
    }
}
