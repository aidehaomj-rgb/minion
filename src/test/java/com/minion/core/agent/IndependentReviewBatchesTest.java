package com.minion.core.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class IndependentReviewBatchesTest {
    @Test public void smallSnapshotDoesNotNeedAnotherGitRead() throws Exception {
        JsonObject initial = snapshot("a", "small");
        AtomicInteger reads = new AtomicInteger();
        List<JsonObject> batches = IndependentReviewBatches.plan(initial, paths -> {
            reads.incrementAndGet();
            throw new AssertionError("小差异不应重新读取");
        });
        assertEquals(1, batches.size());
        assertSame(initial, batches.get(0));
        assertEquals(0, reads.get());
    }

    @Test public void largeDiffIsPartitionedWithoutLosingFiles() throws Exception {
        Map<String, String> contents = new java.util.LinkedHashMap<String, String>();
        contents.put("a", repeat('a', 35_000));
        contents.put("b", repeat('b', 35_000));
        contents.put("c", repeat('c', 20_000));
        JsonObject initial = snapshot(contents, new ArrayList<String>(contents.keySet()));
        List<JsonObject> batches = IndependentReviewBatches.plan(initial, paths -> snapshot(contents, paths));
        assertEquals(2, batches.size());
        assertEquals(1, batches.get(0).getAsJsonArray("files").size());
        assertEquals(2, batches.get(1).getAsJsonArray("files").size());
        for (JsonObject batch : batches) {
            assertFalse(batch.get("truncated").getAsBoolean());
            assertTrue(batch.get("diffText").getAsString().length() <= IndependentReviewBatches.MAX_DIFF_CHARS);
        }
    }

    @Test public void oversizedSingleFileFailsClosed() throws Exception {
        Map<String, String> contents = new HashMap<String, String>();
        contents.put("huge", repeat('x', IndependentReviewBatches.MAX_DIFF_CHARS + 1));
        JsonObject initial = snapshot(contents, new ArrayList<String>(contents.keySet()));
        try {
            IndependentReviewBatches.plan(initial, paths -> snapshot(contents, paths));
            fail("单文件不完整时不能返回审查批次");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("huge"));
            assertTrue(expected.getMessage(), expected.getMessage().contains("不能宣称完整审查"));
        }
    }

    @Test public void incompleteInventoryFailsClosedEvenWhenNoKnownFilesRemain() throws Exception {
        JsonObject initial = snapshot("known", "small");
        initial.remove("files");
        initial.add("files", new JsonArray());
        initial.addProperty("inventoryComplete", false);
        try {
            IndependentReviewBatches.plan(initial, paths -> {
                throw new AssertionError("清单不完整时不能按已知文件分批");
            });
            fail("未知文件不能从审查范围中消失");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("文件清单"));
            assertTrue(expected.getMessage(), expected.getMessage().contains("不能宣称完整审查"));
        }
    }

    private static JsonObject snapshot(Map<String, String> contents, List<String> paths) {
        JsonObject result = new JsonObject();
        JsonArray files = new JsonArray();
        StringBuilder diff = new StringBuilder();
        for (String path : paths) {
            JsonObject file = new JsonObject();
            file.addProperty("path", path);
            file.addProperty("omitted", false);
            files.add(file);
            diff.append(contents.get(path));
        }
        result.add("files", files);
        result.addProperty("diffText", diff.toString());
        result.addProperty("truncated", false);
        return result;
    }

    private static JsonObject snapshot(String path, String text) {
        Map<String, String> contents = new HashMap<String, String>();
        contents.put(path, text);
        List<String> paths = new ArrayList<String>();
        paths.add(path);
        return snapshot(contents, paths);
    }

    private static String repeat(char c, int count) {
        StringBuilder out = new StringBuilder(count);
        for (int i = 0; i < count; i++) out.append(c);
        return out.toString();
    }
}
