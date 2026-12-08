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

    // ==================== W13：单文件过大按 hunk / 行块切分，生成物默认不送审 ====================

    /** 一份带 hunk 头的统一差异：hunks 个 hunk，每个 hunkLines 行 */
    private static String diffWithHunks(int hunks, int hunkLines) {
        StringBuilder diff = new StringBuilder("\n### unstaged\ndiff --git a/src/App.java b/src/App.java\n")
                .append("index 1111111..2222222 100644\n--- a/src/App.java\n+++ b/src/App.java\n");
        for (int h = 1; h <= hunks; h++) {
            diff.append("@@ -").append(h * 100).append(",10 +").append(h * 100).append(",12 @@ class H").append(h).append('\n');
            for (int i = 0; i < hunkLines; i++) diff.append("+line ").append(h).append('.').append(i).append(' ').append(repeat('x', 1000)).append('\n');
        }
        return diff.toString();
    }

    @Test public void oversizedSingleFileDiffIsSplitByHunkInsteadOfThrowing() throws Exception {
        String diff = diffWithHunks(8, 20);   // 约 16 万字符
        Map<String, String> contents = new HashMap<String, String>();
        contents.put("src/App.java", diff);
        JsonObject initial = snapshot(contents, new ArrayList<String>(contents.keySet()));
        IndependentReviewBatches.Plan plan = IndependentReviewBatches.planWithSkips(initial, paths -> snapshot(contents, paths));

        assertTrue("要切成的份数不少于 3，实际 " + plan.batches.size(), plan.batches.size() >= 3);
        assertTrue("没有跳过任何文件", plan.skipped.isEmpty());
        String header = "\n### unstaged\ndiff --git a/src/App.java b/src/App.java\nindex 1111111..2222222 100644\n--- a/src/App.java\n+++ b/src/App.java\n";
        StringBuilder rebuilt = new StringBuilder();
        int hunksSeen = 0;
        for (int i = 0; i < plan.batches.size(); i++) {
            JsonObject part = plan.batches.get(i);
            String text = part.get("diffText").getAsString();
            assertTrue("第 " + (i + 1) + " 份 " + text.length() + " 字符", text.length() <= IndependentReviewBatches.MAX_DIFF_CHARS);
            assertFalse(part.get("truncated").getAsBoolean());
            assertTrue("每份都带文件头", text.startsWith(header));
            JsonObject split = part.getAsJsonObject("split");
            assertEquals("hunk", split.get("by").getAsString());
            assertEquals("src/App.java", split.get("path").getAsString());
            assertEquals(i + 1, split.get("part").getAsInt());
            assertEquals(plan.batches.size(), split.get("parts").getAsInt());
            assertEquals(com.minion.core.tools.dev.GitTool.snapshotHash(text), part.get("diffHash").getAsString());
            JsonObject file = part.getAsJsonArray("files").get(0).getAsJsonObject();
            assertEquals("src/App.java", file.get("path").getAsString());
            String body = text.substring(header.length());
            int hunksHere = 0, linesHere = 0;
            for (String line : body.split("\n", -1))
                if (!line.isEmpty()) { if (line.startsWith("@@ -")) { hunksHere++; hunksSeen++; } else linesHere++; }
            assertEquals("这一份里的 hunk 条数", hunksHere, file.get("hunks").getAsInt());
            assertEquals("这一份里的正文行数", linesHere, file.get("lines").getAsInt());
            assertTrue(part.get("guidance").getAsString(), part.get("guidance").getAsString().contains("切成多份送审"));
            rebuilt.append(body);
        }
        assertEquals("每个 hunk 恰好出现在一份里", 8, hunksSeen);
        assertEquals("各份正文按顺序拼回来就是原来的 hunk 部分", diff.substring(header.length()), rebuilt.toString());
    }

    @Test public void oneGiantHunkIsSplitByLinesWithItsHeaderRepeated() throws Exception {
        String diff = diffWithHunks(1, 120);   // 一个约 12 万字符的 hunk
        Map<String, String> contents = new HashMap<String, String>();
        contents.put("src/App.java", diff);
        JsonObject initial = snapshot(contents, new ArrayList<String>(contents.keySet()));
        IndependentReviewBatches.Plan plan = IndependentReviewBatches.planWithSkips(initial, paths -> snapshot(contents, paths));
        String hunkHeader = "@@ -100,10 +100,12 @@ class H1\n";
        assertTrue(plan.batches.size() >= 3);
        StringBuilder rebuilt = new StringBuilder();
        for (JsonObject part : plan.batches) {
            String text = part.get("diffText").getAsString();
            assertTrue(text.length() <= IndependentReviewBatches.MAX_DIFF_CHARS);
            String body = text.substring(text.indexOf("@@ -"));
            assertTrue("续块以同一个 hunk 行头开头", body.startsWith(hunkHeader));
            rebuilt.append(body.substring(hunkHeader.length()));
        }
        assertEquals("去掉重复的 hunk 行头后，正文一行不多一行不少",
                diff.substring(diff.indexOf(hunkHeader) + hunkHeader.length()), rebuilt.toString());
    }

    @Test public void untrackedContentWithoutHunksIsSplitByLineBlocks() throws Exception {
        StringBuilder content = new StringBuilder();
        for (int i = 0; i < 12000; i++) content.append("第 ").append(i).append(" 行 ").append(repeat('数', 10)).append('\n');
        Map<String, String> contents = new HashMap<String, String>();
        contents.put("docs/report.md", "\n### untracked docs/report.md\n" + content);
        JsonObject initial = snapshot(contents, new ArrayList<String>(contents.keySet()));
        IndependentReviewBatches.Plan plan = IndependentReviewBatches.planWithSkips(initial, paths -> snapshot(contents, paths));
        String header = "\n### untracked docs/report.md\n";
        assertTrue(plan.batches.size() >= 3);
        StringBuilder rebuilt = new StringBuilder();
        for (JsonObject part : plan.batches) {
            String text = part.get("diffText").getAsString();
            assertTrue(text.length() <= IndependentReviewBatches.MAX_DIFF_CHARS);
            assertEquals("lines", part.getAsJsonObject("split").get("by").getAsString());
            assertTrue("每份都带节标题", text.startsWith(header));
            rebuilt.append(text.substring(header.length()));
        }
        assertEquals("各份拼回来就是原来的内容", content.toString(), rebuilt.toString());
    }

    @Test public void aLineTooLongToSplitStillFailsClosed() throws Exception {
        Map<String, String> contents = new HashMap<String, String>();
        contents.put("src/Data.java", diffWithHunks(2, 2) + "@@ -900,1 +900,2 @@\n+" + repeat('y', IndependentReviewBatches.MAX_DIFF_CHARS) + "\n");
        JsonObject initial = snapshot(contents, new ArrayList<String>(contents.keySet()));
        try {
            IndependentReviewBatches.plan(initial, paths -> snapshot(contents, paths));
            fail("单行超过上限时不能悄悄丢掉后半截");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("src/Data.java"));
            assertTrue(expected.getMessage(), expected.getMessage().contains("不能宣称完整审查"));
        }
    }

    @Test public void generatedFilesAreSkippedAndReportedWhenTheyDoNotFit() throws Exception {
        Map<String, String> contents = new java.util.LinkedHashMap<String, String>();
        contents.put("package-lock.json", repeat('{', 70_000));
        contents.put("app.min.js", repeat(';', 70_000));
        contents.put("src/a.js", "console.log(1);\n");
        JsonObject initial = snapshot(contents, new ArrayList<String>(contents.keySet()));
        List<String> loadedWith = new ArrayList<String>();
        IndependentReviewBatches.Plan plan = IndependentReviewBatches.planWithSkips(initial, paths -> { loadedWith.addAll(paths); return snapshot(contents, paths); });
        assertEquals(1, plan.batches.size());
        JsonArray files = plan.batches.get(0).getAsJsonArray("files");
        assertEquals(1, files.size());
        assertEquals("src/a.js", files.get(0).getAsJsonObject().get("path").getAsString());
        assertEquals("只带着剩下的文件重新读了一次", java.util.Collections.singletonList("src/a.js"), loadedWith);
        assertEquals(2, plan.skipped.size());
        assertEquals("package-lock.json", plan.skipped.get(0).path);
        assertEquals("app.min.js", plan.skipped.get(1).path);
        assertTrue(plan.skipped.get(0).reason, plan.skipped.get(0).reason.contains("生成物"));
    }

    @Test public void generatedFilesAreReviewedLikeAnyOtherFileWhenEverythingFits() throws Exception {
        Map<String, String> contents = new java.util.LinkedHashMap<String, String>();
        contents.put("package-lock.json", "{\"name\":\"x\"}\n");
        contents.put("src/a.js", "console.log(1);\n");
        JsonObject initial = snapshot(contents, new ArrayList<String>(contents.keySet()));
        IndependentReviewBatches.Plan plan = IndependentReviewBatches.planWithSkips(initial, paths -> {
            throw new AssertionError("整体放得下就不该再读");
        });
        assertEquals(1, plan.batches.size());
        assertSame(initial, plan.batches.get(0));
        assertTrue(plan.skipped.isEmpty());
    }

    @Test public void generatedFilesDoNotHideAnUnreviewableRealFile() throws Exception {
        // 两个文件：锁文件（生成物）+ 一个真实文件；真实文件单独读时被截断
        Map<String, String> contents = new java.util.LinkedHashMap<String, String>();
        contents.put("package-lock.json", repeat('{', 70_000));
        contents.put("src/core.java", repeat('z', 80_000));
        JsonObject initial = snapshot(contents, new ArrayList<String>(contents.keySet()));
        try {
            IndependentReviewBatches.plan(initial, paths -> {
                JsonObject loaded = snapshot(contents, paths);
                if (paths.contains("src/core.java")) loaded.addProperty("truncated", true);
                return loaded;
            });
            fail("生成物可以跳过，真实文件拿不到完整内容就不能宣称审过");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("src/core.java"));
            assertTrue(expected.getMessage(), expected.getMessage().contains("拿不到完整内容"));
        }
    }

    @Test public void truncatedOrOmittedOversizedFileStillFailsClosed() throws Exception {
        String[] flags = {"truncated", "omitted"};
        for (String flag : flags) {
            Map<String, String> contents = new HashMap<String, String>();
            contents.put("src/Big.java", diffWithHunks(4, 20));
            JsonObject initial = snapshot(contents, new ArrayList<String>(contents.keySet()));
            try {
                IndependentReviewBatches.plan(initial, paths -> {
                    JsonObject loaded = snapshot(contents, paths);
                    if (flag.equals("omitted")) loaded.getAsJsonArray("files").get(0).getAsJsonObject().addProperty("omitted", true);
                    else loaded.addProperty("truncated", true);
                    return loaded;
                });
                fail(flag + " 的文件不能切分");
            } catch (IllegalArgumentException expected) {
                assertTrue(expected.getMessage(), expected.getMessage().contains("src/Big.java"));
                assertTrue(expected.getMessage(), expected.getMessage().contains("拿不到完整内容"));
            }
        }
    }

    @Test public void generatedFileDetection() {
        for (String generated : new String[]{"package-lock.json", "yarn.lock", "pnpm-lock.yaml", "app/bundle.min.js", "theme.min.css",
                "app.js.map", "style.css.map", "Cargo.lock", "composer.lock", "go.sum", "bun.lockb"})
            assertTrue(generated, IndependentReviewBatches.isGenerated(generated));
        for (String source : new String[]{"src/Lock.java", "docs/locking.md", "data/lookup.js", "app.js", "app.map.txt", "web.config"})
            assertFalse(source, IndependentReviewBatches.isGenerated(source));
    }

    @Test public void aGeneratedFileNamedInPathsIsReviewedInsteadOfSkipped() throws Exception {
        Map<String, String> contents = new HashMap<String, String>();
        String lock = "vendor/package-lock.json";
        contents.put(lock, "\n### untracked vendor/package-lock.json\n" + longLines(700, 100));
        contents.put("src/a.js", "\n### unstaged\n+a\n");
        List<String> all = new ArrayList<String>(contents.keySet());
        // 没点名，或点名的只是整个仓库 / 别的目录：照旧跳过
        for (String[] request : new String[][]{{}, {"."}, {"./"}, {""}, {"src"}, {"vendor/other"}}) {
            JsonObject unnamed = withRequested(snapshot(contents, all), request);
            IndependentReviewBatches.Plan skipped = IndependentReviewBatches.planWithSkips(unnamed, paths -> snapshot(contents, paths));
            assertTrue("点名 " + java.util.Arrays.toString(request) + " 时跳过锁文件", skipped.skipped.size() >= 1);
            assertEquals(lock, skipped.skipped.get(0).path);
            assertTrue(skipped.skipped.get(0).reason, skipped.skipped.get(0).reason.contains("paths"));
        }
        // 点名了它本身，或点名了它所在的目录：不跳，放不下就按份切
        for (String[] request : new String[][]{{lock}, {"./" + lock}, {"vendor"}, {"vendor/"}, {"./vendor"}}) {
            JsonObject named = withRequested(snapshot(contents, all), request);
            IndependentReviewBatches.Plan plan = IndependentReviewBatches.planWithSkips(named, paths -> snapshot(contents, paths));
            assertTrue("点名 " + java.util.Arrays.toString(request) + " 后不跳过", plan.skipped.isEmpty());
            assertTrue("按行块切成了多份，实际 " + plan.batches.size(), plan.batches.size() >= 2);
            for (JsonObject part : plan.batches)
                if (part.has("split")) assertEquals(lock, part.getAsJsonObject("split").get("path").getAsString());
        }
    }

    private static JsonObject withRequested(JsonObject snapshot, String... paths) {
        JsonObject scope = new JsonObject();
        JsonArray list = new JsonArray();
        for (String path : paths) list.add(path);
        scope.add("paths", list);
        snapshot.add("scope", scope);
        return snapshot;
    }

    /** count 行、每行约 width 个字符的文本（每行都以换行结尾） */
    private static String longLines(int count, int width) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < count; i++) {
            text.append(i).append(' ').append(repeat('l', width - 6)).append('\n');
        }
        return text.toString();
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
