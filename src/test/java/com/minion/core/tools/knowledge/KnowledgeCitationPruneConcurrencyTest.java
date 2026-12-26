package com.minion.core.tools.knowledge;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/**
 * 总审返工 P2-1：引用缓存（.session/citations）的写入与清理。全部经 execute 生产入口，用临时工作区。
 * 「最旧的 N 条」按清理的淘汰顺序数：修改时间旧的先淘汰，修改时间相同按文件名小的先淘汰。
 */
public class KnowledgeCitationPruneConcurrencyTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    /** 并发检索的线程数（每个线程一个工具实例，像一个会话一个）、每个线程一次检索交出去的引用数、轮数 */
    private static final int THREADS = 8, BATCH = 20, ROUNDS = 5;
    /** 种进缓存、登记为在途的那一批的条数 */
    private static final int IN_FLIGHT = 10;
    private static final String RECORD_SUFFIX = ".json";

    /** 1. 原子写不留残渣：连着几次带引用的检索之后，缓存目录里只有 .json 文件，每个都是完整的 JSON 对象、读得回来 */
    @Test public void searchesLeaveOnlyCompleteRecordsAndNoLeftoverTemporaryFiles() throws Exception {
        Path workspace = project("ws-atomic");
        seedNotes(workspace, 30);
        KnowledgeTool tool = tool(workspace);
        List<String> handedOut = new ArrayList<String>();
        for (int round = 0; round < 3; round++) handedOut.addAll(ids(searchCitations(tool, "华东折扣", 10)));
        assertEquals(30, handedOut.size());
        assertEquals("3 次检索各写 10 条，目录里只有这 30 个文件", 30, entries(workspace).size());
        assertOnlyCompleteRecords(workspace);
        for (String id : handedOut) assertTrue("交出去的引用读得回来: " + id, tool.execute(read(id)).ok);
    }

    /** 2. 满额之后再写一批：缓存已有 200 条时再来一批，结束后还是 200 条，新的一批全部读得回来，被淘汰的是原来最旧的 */
    @Test public void aBatchWrittenIntoAFullCacheEvictsTheOldestAndStaysWithinTheLimit() throws Exception {
        Path workspace = project("ws-full");
        seedNotes(workspace, 30);
        KnowledgeTool tool = tool(workspace);
        for (int round = 0; round < 8; round++) assertEquals(30, searchCitations(tool, "华东折扣", 30).size());
        List<Record> before = recordsOldestFirst(workspace);
        assertEquals("缓存已满", 200, before.size());

        List<String> fresh = ids(searchCitations(tool, "华东折扣", 12));

        assertEquals(12, fresh.size());
        assertEquals("再写一批之后还是 200 条", 200, recordsOldestFirst(workspace).size());
        for (Record gone : before.subList(0, 12)) {
            assertFalse("最旧的 12 条被淘汰: " + gone.id(), Files.exists(gone.file));
            assertTrue(gone.id(), tool.execute(read(gone.id())).output.contains("citation_not_found"));
        }
        for (Record kept : before.subList(12, before.size())) assertTrue(kept.id(), Files.isRegularFile(kept.file));
        for (String id : fresh) assertTrue("新的一批全部可读: " + id, tool.execute(read(id)).ok);
    }

    /** 3. 并发：缓存超过 200 条时多个线程同时带引用检索，每个线程拿到结果立刻逐条按 citationId 读，没有一条报 citation_not_found */
    @Test public void citationsHandedOutByConcurrentSearchesAreAllReadable() throws Exception {
        Path workspace = project("ws-concurrent");
        seedNotes(workspace, 30);
        fillCache(tool(workspace));
        plantNewest(workspace, 30);
        assertEquals("这一轮开始前缓存超过 200 条", 230, recordsOldestFirst(workspace).size());
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        try {
            for (int round = 0; round < ROUNDS; round++) {
                List<Future<List<String>>> sessions = new ArrayList<Future<List<String>>>();
                CountDownLatch go = new CountDownLatch(1);
                for (int t = 0; t < THREADS; t++) sessions.add(pool.submit(() -> searchThenRead(workspace, go)));
                go.countDown();
                List<String> unreadable = new ArrayList<String>();
                for (Future<List<String>> session : sessions) unreadable.addAll(session.get(60, TimeUnit.SECONDS));
                assertTrue("第 " + (round + 1) + " 轮并发检索刚交出去的引用读不回来: " + unreadable, unreadable.isEmpty());
            }
        } finally { pool.shutdownNow(); }
        assertEquals(20, searchCitations(tool(workspace), "华东折扣", 20).size());
        assertEquals("并发之后再来一次检索，缓存回到 200 条", 200, recordsOldestFirst(workspace).size());
        assertOnlyCompleteRecords(workspace);
    }

    /** 4. 在途的一批不会被清理：登记进在途名单的记录哪怕比现有的 200 条都旧，先清理的那一次检索也不动它们、照旧读得回来；
     *  出名单之后它们就是最旧的，下一次检索先清理时被淘汰。 */
    @Test public void recordsInFlightAreSkippedByThePruneAndEvictedOnceHandedOut() throws Exception {
        Path workspace = project("ws-inflight");
        seedNotes(workspace, 30);
        KnowledgeTool tool = tool(workspace);
        fillCache(tool);
        List<Record> before = recordsOldestFirst(workspace);
        assertEquals(200, before.size());
        // 另一个线程刚写完、还没把引用交给模型：记录文件已经在缓存里，修改时间比现有的 200 条都旧
        long olderThanEverything = before.get(0).modified - TimeUnit.HOURS.toMillis(1);
        List<String> batch = new ArrayList<String>();
        for (int i = 0; i < IN_FLIGHT; i++) batch.add(plant(workspace, before.get(0).file, olderThanEverything + i));
        KnowledgeTool.citationsInFlight(batch);
        try {
            assertEquals(30, searchCitations(tool, "华东折扣", 30).size());
            List<Record> after = recordsOldestFirst(workspace);
            assertEquals("在途的 10 条不计入、也不删：200 + 10", 210, after.size());
            for (int i = 0; i < IN_FLIGHT; i++) {
                assertEquals("在途的记录还在，仍是最旧的", batch.get(i), after.get(i).id());
                assertTrue("在途的记录读得回来: " + batch.get(i), tool.execute(read(batch.get(i))).ok);
            }
            // 清理照常进行：其余最旧的 30 条被淘汰
            for (Record gone : before.subList(0, 30)) assertFalse("其余最旧的被淘汰: " + gone.id(), Files.exists(gone.file));
            for (Record kept : before.subList(30, before.size())) assertTrue(kept.id(), Files.isRegularFile(kept.file));
        } finally {
            KnowledgeTool.citationsHandedOut(batch);
        }

        assertEquals(30, searchCitations(tool, "华东折扣", 30).size());
        List<Record> after = recordsOldestFirst(workspace);
        assertEquals(200, after.size());
        for (String id : batch) {
            assertFalse("出名单之后作为最旧的被淘汰: " + id, Files.exists(citations(workspace).resolve(id + RECORD_SUFFIX)));
            assertTrue(id, tool.execute(read(id)).output.contains("citation_not_found"));
        }
        // 这一次一共淘汰 40 条：刚出名单的 10 条，加其余最旧的 30 条
        for (Record gone : before.subList(30, 60)) assertFalse(gone.id(), Files.exists(gone.file));
        for (Record kept : before.subList(60, before.size())) assertTrue(kept.id(), Files.isRegularFile(kept.file));
    }

    // ---- 夹具 ----

    private Path project(String name) throws IOException { return tmp.newFolder(name).toPath(); }

    private static KnowledgeTool tool(Path workspace) { return new KnowledgeTool(new Workspace(workspace.toString())); }

    private static Path citations(Path workspace) { return workspace.resolve(".session").resolve("citations"); }

    private static void seedNotes(Path workspace, int count) throws IOException {
        Path knowledge = workspace.resolve(".minion").resolve("knowledge");
        Files.createDirectories(knowledge);
        for (int i = 0; i < count; i++) {
            String body = "# 规则" + i + "\n\n华东折扣第" + i + "条。\n";
            Files.write(knowledge.resolve(String.format("n%02d.md", i)), body.getBytes(StandardCharsets.UTF_8));
        }
    }

    /** 7 轮 × 30 条，把缓存填到满额 200 条 */
    private static void fillCache(KnowledgeTool tool) throws Exception {
        for (int round = 0; round < 7; round++) assertEquals(30, searchCitations(tool, "华东折扣", 30).size());
    }

    /** 照一份现成的记录种一条新记录（标识和哈希都是真的，读得回来），修改时间由调用方给；返回它的 citationId */
    private static String plant(Path workspace, Path templateFile, long modified) throws IOException {
        String id = UUID.randomUUID().toString();
        JsonObject template = parse(templateFile);
        assertNotNull("照着种的模板记录读不出来: " + templateFile, template);
        JsonObject record = new JsonObject();
        for (String key : new String[]{"kind", "sourceId", "scopeId", "contentHash", "quoteHash", "createdAt"})
            record.add(key, template.get(key));
        record.addProperty("citationId", id);
        Path file = citations(workspace).resolve(id + RECORD_SUFFIX);
        Files.write(file, record.toString().getBytes(StandardCharsets.UTF_8));
        Files.setLastModifiedTime(file, FileTime.fromMillis(modified));
        return id;
    }

    /** 在缓存里再种 count 条，修改时间比已有的都新（缓存因此超过 200 条） */
    private static void plantNewest(Path workspace, int count) throws IOException {
        List<Record> existing = recordsOldestFirst(workspace);
        Path template = existing.get(0).file;
        long newerThanEverything = existing.get(existing.size() - 1).modified + TimeUnit.MINUTES.toMillis(1);
        for (int i = 0; i < count; i++) plant(workspace, template, newerThanEverything + i);
    }

    /** 一个会话：同时起跑，带引用检索，拿到结果立刻逐条按 citationId 读；返回读不回来的（id 和工具原话） */
    private List<String> searchThenRead(Path workspace, CountDownLatch go) throws Exception {
        KnowledgeTool tool = tool(workspace);
        go.await();
        List<String> ids = ids(searchCitations(tool, "华东折扣", BATCH)), unreadable = new ArrayList<String>();
        assertEquals("一次检索交出去的引用数", BATCH, ids.size());
        for (String id : ids) {
            ToolResult read = tool.execute(read(id));
            if (!read.ok) unreadable.add(id + " -> " + read.output);
        }
        return unreadable;
    }

    private static JsonObject args(String action) { JsonObject o = new JsonObject(); o.addProperty("action", action); return o; }

    private static JsonObject search(String query, int limit) {
        JsonObject o = args("search");
        o.addProperty("query", query);
        o.addProperty("limit", limit);
        o.addProperty("withCitation", Boolean.TRUE);
        return o;
    }

    private static JsonObject read(String citationId) { JsonObject o = args("read"); o.addProperty("citationId", citationId); return o; }

    private static List<String> ids(List<JsonObject> citations) {
        List<String> out = new ArrayList<String>();
        for (JsonObject c : citations) out.add(c.get("citationId").getAsString());
        return out;
    }

    private static List<JsonObject> searchCitations(KnowledgeTool tool, String query, int limit) throws Exception {
        ToolResult result = tool.execute(search(query, limit));
        assertTrue(result.output, result.ok);
        List<JsonObject> out = new ArrayList<JsonObject>();
        for (JsonElement e : JsonParser.parseString(result.output).getAsJsonObject().getAsJsonArray("citations"))
            out.add(e.getAsJsonObject());
        return out;
    }

    /** 缓存目录里现在有的全部文件名（不限扩展名），排过序 */
    private static List<String> entries(Path workspace) throws IOException {
        List<String> names = new ArrayList<String>();
        try (DirectoryStream<Path> d = Files.newDirectoryStream(citations(workspace))) {
            for (Path p : d) names.add(p.getFileName().toString());
        }
        Collections.sort(names);
        return names;
    }

    /** 读一份记录文件；读不出来或不是 JSON 对象时返回 null */
    private static JsonObject parse(Path file) throws IOException {
        try {
            JsonElement parsed = JsonParser.parseString(new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
            return parsed.isJsonObject() ? parsed.getAsJsonObject() : null;
        } catch (RuntimeException corrupt) { return null; }
    }

    /** 缓存目录里只有 .json 文件，而且每个都是完整的 JSON 对象、文件名就是它自己的 citationId */
    private static void assertOnlyCompleteRecords(Path workspace) throws IOException {
        List<String> names = entries(workspace);
        for (String name : names) assertTrue("缓存目录里只该有 .json 记录文件: " + names, name.endsWith(RECORD_SUFFIX));
        for (String name : names) {
            JsonObject record = parse(citations(workspace).resolve(name));
            assertNotNull("记录文件不是完整的 JSON 对象: " + name, record);
            assertEquals(name, record.get("citationId").getAsString() + RECORD_SUFFIX);
        }
    }

    /** 缓存里的一份记录文件，按清理的淘汰顺序比大小：修改时间旧的先淘汰，修改时间相同按文件名小的先淘汰 */
    private static final class Record implements Comparable<Record> {
        final Path file;
        final long modified;
        Record(Path file, long modified) { this.file = file; this.modified = modified; }
        String id() { return file.getFileName().toString().substring(0, file.getFileName().toString().length() - RECORD_SUFFIX.length()); }
        @Override public int compareTo(Record other) {
            int byTime = Long.compare(modified, other.modified);
            return byTime != 0 ? byTime : file.getFileName().toString().compareTo(other.file.getFileName().toString());
        }
    }

    /** 缓存里现在的记录文件，最旧的排在最前 */
    private static List<Record> recordsOldestFirst(Path workspace) throws IOException {
        List<Record> records = new ArrayList<Record>();
        try (DirectoryStream<Path> d = Files.newDirectoryStream(citations(workspace), "*" + RECORD_SUFFIX)) {
            for (Path p : d) if (Files.isRegularFile(p)) records.add(new Record(p, Files.getLastModifiedTime(p).toMillis()));
        }
        Collections.sort(records);
        return records;
    }
}
