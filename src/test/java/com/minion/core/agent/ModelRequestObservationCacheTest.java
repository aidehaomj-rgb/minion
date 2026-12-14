package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.llm.Usage;
import com.minion.core.tools.Workspace;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 请求观测与时间轴里与上下文策略对比有关的几样（能力补齐 WP7）：观测带接口报的缓存 token，接口没报时明说；
 * microcompact 清理在时间轴里留一行条数。
 */
public class ModelRequestObservationCacheTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static Usage usage(String json) {
        return Usage.fromJson(new JsonParser().parseString(json).getAsJsonObject());
    }

    @Test public void cacheTokensComeFromTheApiUsageAndAreMarkedWhenTheApiDidNotReportThem() {
        ModelRequestObservation deepseek = ModelRequestObservation.of("stop",
                usage("{\"prompt_tokens\":1000,\"completion_tokens\":10,\"prompt_cache_hit_tokens\":700,\"prompt_cache_miss_tokens\":300}"),
                null, 500, 80, 0);
        assertTrue(deepseek.cacheReported);
        assertEquals(700, deepseek.cacheHitTokens);
        assertEquals(300, deepseek.cacheMissTokens);
        JsonObject json = deepseek.toJson();
        assertEquals(700, json.get("cache_hit_tokens").getAsInt());
        assertEquals(300, json.get("cache_miss_tokens").getAsInt());
        assertTrue(json.get("cache_reported").getAsBoolean());

        ModelRequestObservation openai = ModelRequestObservation.of("stop",
                usage("{\"prompt_tokens\":1000,\"completion_tokens\":10,\"prompt_tokens_details\":{\"cached_tokens\":250}}"),
                null, 500, 80, 0);
        assertTrue("OpenAI 口径的 cached_tokens 也算报了", openai.cacheReported);
        assertEquals(250, openai.cacheHitTokens);
        assertEquals("只报了命中数，未命中按接口给的记（这里是 0）", 0, openai.cacheMissTokens);

        ModelRequestObservation silent = ModelRequestObservation.of("stop",
                usage("{\"prompt_tokens\":1000,\"completion_tokens\":10}"), null, 500, 80, 0);
        assertFalse("接口没报缓存字段：不能当成“命中为 0”", silent.cacheReported);
        assertEquals(0, silent.cacheHitTokens);
        assertEquals(0, silent.cacheMissTokens);
        assertFalse(silent.toJson().get("cache_reported").getAsBoolean());
        assertFalse("拿不到 usage（请求失败 / 被中断）同样是没报",
                ModelRequestObservation.of(null, null, null, 500, -1, 0).cacheReported);
        assertFalse("不带缓存字段的旧构造器", new ModelRequestObservation("stop", true, "", 1, 1, 0, false, 1, 1, 0).cacheReported);
    }

    @Test public void theTimelineRecordsAMicrocompactLineCarryingOnlyTheCount() throws Exception {
        Path work = tmp.newFolder("ws").toPath();
        TraceRecorder recorder = TraceRecorder.recorder(new Workspace(work.toString()), "s-microcompact", null);
        recorder.onMicrocompact(3);
        Path file = work.resolve(".minion").resolve("traces").resolve("s-microcompact.jsonl");
        assertTrue("时间轴文件要写出来: " + file, Files.isRegularFile(file));
        List<JsonObject> lines = new ArrayList<JsonObject>();
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8))
            if (!line.trim().isEmpty()) lines.add(new JsonParser().parseString(line).getAsJsonObject());
        JsonObject last = lines.get(lines.size() - 1);
        assertEquals("microcompact", last.get("e").getAsString());
        assertEquals(3, last.get("cleaned").getAsInt());
        assertTrue("只有条数，没有被替换的正文: " + last, last.toString().length() < 200);
    }
}
