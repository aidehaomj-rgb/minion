package com.minion.core.tools.knowledge;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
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
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.*;

/** P0-2 功能 A：知识库引用溯源。全部经 execute 生产入口；不带新参数时输出与基线逐字一致。 */
public class KnowledgeCitationTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String PLAIN = "# 折扣规则\n\n华东折扣上限是百分之十。\n";
    private static final String BODY = "# 折扣规则\n\n来源: 制度.docx\n\n华东折扣上限是百分之十。\n";
    private static final String BODY_SNIPPET = "# 折扣规则  来源: 制度.docx  华东折扣上限是百分之十。 ";
    private static final String SNIPPET = "# 折扣规则  华东折扣上限是百分之十。 ";
    private static final Pattern LINE = Pattern.compile("\\[([^\\]]+)\\] score=(\\S+)");

    @Test public void defaultSearchKeepsBaselineTextFormat() throws Exception {
        Path workspace = project("ws-baseline");
        note(workspace, "short.md", PLAIN);
        note(workspace, "other.md", "# 无关\n\n完全不相干的内容。\n");
        ToolResult indexed = tool(workspace, null).execute(search("华东折扣", 10, null));
        assertTrue(indexed.output, indexed.ok);
        assertTrue(indexed.output, indexed.output.startsWith("[short.md] score="));
        Matcher m = Pattern.compile("^\\[short\\.md\\] score=(\\d+\\.\\d{2})\\n" + Pattern.quote(SNIPPET) + "$")
                .matcher(indexed.output);
        assertTrue(indexed.output, m.matches());
        assertTrue(indexed.output, Double.parseDouble(m.group(1)) >= 20);
        assertFalse(indexed.output, indexed.output.contains("citations"));
        assertEquals(indexed.output, tool(workspace, null).execute(search("华东折扣", 10, Boolean.FALSE)).output);
        ToolResult scanned = tool(workspace, config("cfg-baseline", false)).execute(search("华东折扣", 10, null));
        assertEquals("[short.md] score=32\n" + SNIPPET, scanned.output);
    }

    @Test public void indexedSearchWithCitationReturnsEveryAgreedField() throws Exception {
        Path workspace = project("ws-indexed");
        Path file = note(workspace, "discount.md", BODY);
        ToolResult result = tool(workspace, null).execute(search("华东折扣", 10, Boolean.TRUE));
        JsonObject json = json(result);
        assertEquals(new HashSet<String>(Arrays.asList("query", "scopeId", "capturedAt", "citations")), json.keySet());
        assertEquals("华东折扣", json.get("query").getAsString());
        String scope = sha256(Paths.get(workspace.toString()).toAbsolutePath().normalize().toString());
        assertTrue(scope, scope.matches("[0-9a-f]{64}"));
        assertEquals(scope, json.get("scopeId").getAsString());
        long capturedAt = json.get("capturedAt").getAsLong();
        assertTrue(capturedAt > 0);
        List<JsonObject> citations = citations(result);
        assertEquals(1, citations.size());
        JsonObject c = citations.get(0);
        assertEquals(new HashSet<String>(Arrays.asList("citationId", "sourceId", "name", "source", "canonicalUrl",
                "contentHash", "quoteHash", "score", "snippet", "scopeId", "capturedAt")), c.keySet());
        assertTrue(c.get("citationId").getAsString(), c.get("citationId").getAsString().matches("[A-Za-z0-9-]+"));
        assertEquals("discount.md", c.get("sourceId").getAsString());
        assertEquals("discount.md", c.get("name").getAsString());
        assertEquals("制度.docx", c.get("source").getAsString());
        assertEquals("", c.get("canonicalUrl").getAsString());
        assertEquals(sha256(Files.readAllBytes(file)), c.get("contentHash").getAsString());
        assertTrue(c.get("contentHash").getAsString(), c.get("contentHash").getAsString().matches("[0-9a-f]{64}"));
        assertEquals(BODY_SNIPPET, c.get("snippet").getAsString());
        assertEquals(sha256(BODY_SNIPPET), c.get("quoteHash").getAsString());
        assertTrue(c.get("quoteHash").getAsString(), c.get("quoteHash").getAsString().matches("[0-9a-f]{64}"));
        assertTrue(c.get("score").getAsJsonPrimitive().isNumber());
        assertTrue(c.get("score").getAsDouble() >= 20);
        assertEquals(scope, c.get("scopeId").getAsString());
        assertEquals(capturedAt, c.get("capturedAt").getAsLong());
        assertTrue("中文应直接写出", result.output.contains("百分之十"));
        assertFalse(result.output, result.output.contains("\\u"));
    }

    @Test public void scanSearchWithCitationMatchesPlainSearch() throws Exception {
        Path workspace = project("ws-scan");
        note(workspace, "b-second.md", "# 说明\n\n华东折扣第二条。\n");
        note(workspace, "a-first.md", "# 规则\n\n华东折扣规则正文。\n");
        note(workspace, "c-third.md", "# 其他\n\n华东折扣其他。\n");
        note(workspace, "noise.md", "# 无关\n\n完全不相干。\n");
        KnowledgeTool tool = tool(workspace, config("cfg-scan", false));
        List<JsonObject> all = searchCitations(tool, "华东折扣", 10);
        assertEquals(Arrays.asList("a-first.md", "b-second.md", "c-third.md"), names(all));
        for (JsonObject c : all) assertEquals(c.get("name").getAsString(), 32.0, c.get("score").getAsDouble(), 0.0);
        List<JsonObject> top = searchCitations(tool, "华东折扣", 2);
        assertEquals(2, top.size());
        List<String[]> lines = lines(tool.execute(search("华东折扣", 2, null)));
        assertEquals(2, lines.size());
        for (int i = 0; i < top.size(); i++) {
            assertEquals(lines.get(i)[0], top.get(i).get("name").getAsString());
            assertEquals(lines.get(i)[1], String.valueOf((int) top.get(i).get("score").getAsDouble()));
        }
    }

    @Test public void sameNameInDifferentDirectoriesGetDistinctSourceIds() throws Exception {
        Path workspace = project("ws-samename");
        Path shared = tmp.newFolder("shared").toPath();
        note(workspace, "foo.md", "# 本地\n\n华东折扣本地条目。\n");
        write(shared.resolve("a/foo.md"), "# 甲\n\n华东折扣甲目录。\n");
        write(shared.resolve("b/foo.md"), "# 乙\n\n华东折扣乙目录。\n");
        KnowledgeTool tool = tool(workspace, config("cfg-samename", true));
        JsonObject connect = args("connect");
        connect.addProperty("path", shared.toString());
        ToolResult connected = tool.execute(connect);
        assertTrue(connected.output, connected.ok);
        List<JsonObject> citations = searchCitations(tool, "华东折扣", 10);
        assertEquals(3, citations.size());
        Set<String> sourceIds = new HashSet<String>(), citationIds = new HashSet<String>();
        Map<String, String> names = new HashMap<String, String>();
        for (JsonObject c : citations) {
            String sourceId = c.get("sourceId").getAsString();
            sourceIds.add(sourceId);
            citationIds.add(c.get("citationId").getAsString());
            names.put(sourceId, c.get("name").getAsString());
        }
        assertEquals(new HashSet<String>(Arrays.asList("foo.md", "shared/a/foo.md", "shared/b/foo.md")), sourceIds);
        assertEquals("foo.md", names.get("foo.md"));
        assertEquals("shared/a/foo.md", names.get("shared/a/foo.md"));
        assertEquals("shared/b/foo.md", names.get("shared/b/foo.md"));
        assertEquals("同名文件的 citationId 不能撞", 3, citationIds.size());
        List<String> plain = new ArrayList<String>();
        for (String[] line : lines(tool.execute(search("华东折扣", 10, null)))) plain.add(line[0]);
        assertEquals(names(citations), plain);
    }

    @Test public void readByCitationIdVerifiesUnchangedFile() throws Exception {
        Path workspace = project("ws-verify");
        Path shared = tmp.newFolder("shared").toPath();
        note(workspace, "discount.md", BODY);
        write(shared.resolve("政策/tax.md"), "# 税则\n\n进口税则第一版。\n");
        Config config = config("cfg-verify", true);
        config.set("knowledge.shared.dir", shared.toString());
        KnowledgeTool tool = tool(workspace, config);
        JsonObject citation = bySource(searchCitations(tool, "华东折扣", 10), "discount.md");
        String id = citation.get("citationId").getAsString();
        JsonObject withName = read(id);
        withName.addProperty("name", "不存在的条目.md");
        JsonObject verified = json(tool.execute(withName));
        assertTrue(verified.get("verified").getAsBoolean());
        assertEquals(id, verified.get("citationId").getAsString());
        assertEquals("discount.md", verified.get("sourceId").getAsString());
        assertEquals(citation.get("contentHash").getAsString(), verified.get("contentHash").getAsString());
        assertEquals(citation.get("quoteHash").getAsString(), verified.get("quoteHash").getAsString());
        assertEquals(BODY, verified.get("content").getAsString());
        String sharedId = bySource(searchCitations(tool, "税则", 10), "shared/政策/tax.md").get("citationId").getAsString();
        JsonObject sharedVerified = json(tool.execute(read(sharedId)));
        assertTrue(sharedVerified.get("verified").getAsBoolean());
        assertEquals("shared/政策/tax.md", sharedVerified.get("sourceId").getAsString());
        assertEquals("# 税则\n\n进口税则第一版。\n", sharedVerified.get("content").getAsString());
    }

    @Test public void readAfterFileChangedReportsStaleCitation() throws Exception {
        Path workspace = project("ws-stale");
        Path shared = tmp.newFolder("shared").toPath();
        Path file = note(workspace, "discount.md", PLAIN);
        Path sharedFile = shared.resolve("tax.md");
        write(sharedFile, "进口税则第一版。\n");
        Config config = config("cfg-stale", true);
        config.set("knowledge.shared.dir", shared.toString());
        KnowledgeTool tool = tool(workspace, config);
        String id = bySource(searchCitations(tool, "华东折扣", 10), "discount.md").get("citationId").getAsString();
        String sharedId = bySource(searchCitations(tool, "税则", 10), "shared/tax.md").get("citationId").getAsString();
        Files.write(file, "# 折扣规则\n\n华东折扣上限是百分之二十。\n".getBytes(StandardCharsets.UTF_8));
        Files.write(sharedFile, "进口税则第二版。\n".getBytes(StandardCharsets.UTF_8));
        ToolResult local = tool.execute(read(id));
        ToolResult sharedStale = tool.execute(read(sharedId));
        for (ToolResult stale : new ToolResult[]{local, sharedStale}) {
            assertFalse(stale.output, stale.ok);
            assertTrue(stale.output, stale.output.contains("staleCitation"));
            assertFalse(stale.output, stale.output.contains("verified"));
        }
        assertFalse(local.output, local.output.contains("百分之十"));
        assertFalse(local.output, local.output.contains("百分之二十"));
        assertFalse(sharedStale.output, sharedStale.output.contains("第一版"));
        assertFalse(sharedStale.output, sharedStale.output.contains("第二版"));
        Files.delete(file);
        ToolResult gone = tool.execute(read(id));
        assertFalse(gone.output, gone.ok);
        assertTrue(gone.output, gone.output.contains("staleCitation"));
    }

    @Test public void crossWorkspaceCitationIsRejected() throws Exception {
        Path projectA = project("ws-a"), projectB = project("ws-b");
        note(projectA, "discount.md", PLAIN);
        note(projectB, "discount.md", PLAIN);
        KnowledgeTool a = tool(projectA, null), b = tool(projectB, null);
        JsonObject citationA = bySource(searchCitations(a, "华东折扣", 10), "discount.md");
        String id = citationA.get("citationId").getAsString();
        String scopeB = bySource(searchCitations(b, "华东折扣", 10), "discount.md").get("scopeId").getAsString();
        assertFalse(citationA.get("scopeId").getAsString(), citationA.get("scopeId").getAsString().equals(scopeB));
        ToolResult foreign = b.execute(read(id));
        assertFalse(foreign.output, foreign.ok);
        assertTrue(foreign.output, foreign.output.contains("citation_not_found"));
        assertFalse(foreign.output, foreign.output.contains("verified"));
        Path record = projectA.resolve(".session").resolve("citations").resolve(id + ".json");
        assertTrue(Files.isRegularFile(record));
        Path cacheB = projectB.resolve(".session").resolve("citations");
        Files.createDirectories(cacheB);
        Files.copy(record, cacheB.resolve(id + ".json"));
        ToolResult copied = b.execute(read(id));
        assertFalse(copied.output, copied.ok);
        assertTrue(copied.output, copied.output.contains("scopeMismatch"));
        assertFalse(copied.output, copied.output.contains("verified"));
        assertFalse(copied.output, copied.output.contains("百分之十"));
        assertFalse(copied.output, copied.output.contains("staleCitation"));
        assertTrue(json(a.execute(read(id))).get("verified").getAsBoolean());
    }

    @Test public void forgedCitationIdIsRejectedSafely() throws Exception {
        Path workspace = project("ws-forge");
        note(workspace, "discount.md", PLAIN);
        KnowledgeTool tool = tool(workspace, null);
        String realId = bySource(searchCitations(tool, "华东折扣", 10), "discount.md").get("citationId").getAsString();
        // 越界目标放一份内容完全合法的引用记录：只要路径校验失守，这里就会读成 verified
        String scope = sha256(Paths.get(workspace.toString()).toAbsolutePath().normalize().toString());
        Files.write(workspace.resolve("outside.json"), ("{\"citationId\":\"../../outside\",\"kind\":\"local\",\"sourceId\":\"discount.md\","
                + "\"scopeId\":\"" + scope + "\",\"contentHash\":\"" + sha256(PLAIN) + "\",\"quoteHash\":\"" + sha256(SNIPPET) + "\"}")
                .getBytes(StandardCharsets.UTF_8));
        for (String forged : new String[]{"../../outside", "..\\..\\outside", "a/b", "a\\b", "x.json", "./" + realId,
                "../citations/" + realId, " " + realId}) {
            ToolResult result = tool.execute(read(forged));
            assertFalse(forged, result.ok);
            assertTrue(forged + " -> " + result.output, result.output.contains("invalidCitationId"));
            assertFalse(forged, result.output.contains("verified"));
        }
        ToolResult missing = tool.execute(read(UUID.randomUUID().toString()));
        assertFalse(missing.output, missing.ok);
        assertTrue(missing.output, missing.output.contains("citation_not_found"));
        assertTrue(json(tool.execute(read(realId))).get("verified").getAsBoolean());
        // 手改的引用记录：工作区归属对得上，但相对路径想越出知识库，或字段被换成别的类型
        Path outside = tmp.newFolder("outside-kb").toPath().resolve("secret.md");
        write(outside, PLAIN);
        String[] tampered = {
                plant(workspace, record("local", "../../../outside-kb/secret.md", scope)),
                plant(workspace, record("local", "C:\\Windows\\win.ini", scope)),
                plant(workspace, record("other", "discount.md", scope)),
                plant(workspace, "{\"kind\":\"local\",\"sourceId\":[\"discount.md\"],\"scopeId\":\"" + scope
                        + "\",\"contentHash\":\"" + sha256(PLAIN) + "\",\"quoteHash\":\"" + sha256(SNIPPET) + "\"}"),
                plant(workspace, "{不是 JSON")};
        for (String id : tampered) {
            ToolResult result = tool.execute(read(id));
            assertFalse(id, result.ok);
            assertFalse(id, result.output.contains("verified"));
            assertFalse(id, result.output.contains("百分之十"));
        }
        assertTrue(tool.execute(read(tampered[0])).output.contains("citation_not_found"));
        assertTrue(tool.execute(read(tampered[1])).output.contains("citation_not_found"));
    }

    @Test public void citationCacheKeepsMostRecentEntries() throws Exception {
        Path workspace = project("ws-cache");
        for (int i = 0; i < 30; i++) note(workspace, String.format("n%02d.md", i), "# 规则" + i + "\n\n华东折扣第" + i + "条。\n");
        KnowledgeTool tool = tool(workspace, null);
        List<String> oldest = new ArrayList<String>(), newest = new ArrayList<String>();
        for (int round = 0; round < 8; round++) {
            List<String> ids = ids(searchCitations(tool, "华东折扣", 30));
            assertEquals(30, ids.size());
            if (round == 0) oldest.addAll(ids);
            if (round == 7) newest.addAll(ids);
        }
        assertEquals("缓存只保留最近 200 条", 200, cachedRecords(workspace));
        for (String id : newest) assertTrue(id, tool.execute(read(id)).ok);
        for (String id : oldest) assertTrue(id, tool.execute(read(id)).output.contains("citation_not_found"));
    }

    @Test public void canonicalUrlOnlyForHttpSource() throws Exception {
        Path workspace = project("ws-url");
        note(workspace, "https.md", "# 甲\n\n来源: https://example.com/a?b=1\n\n华东折扣甲。\n");
        note(workspace, "http.md", "# 乙\n\n来源: http://example.org/x\n\n华东折扣乙。\n");
        note(workspace, "doc.md", "# 丙\n\n来源: 制度.docx\n\n华东折扣丙。\n");
        note(workspace, "late.md", "# 丁\n\n来源: 见 https://example.com/not-first\n\n华东折扣丁。\n");
        note(workspace, "noscheme.md", "# 戊\n\n来源: www.example.com/x\n\n华东折扣戊。\n");
        Map<String, String> url = new HashMap<String, String>();
        for (JsonObject c : searchCitations(tool(workspace, null), "华东折扣", 10)) {
            url.put(c.get("name").getAsString(), c.get("canonicalUrl").getAsString());
        }
        assertEquals(5, url.size());
        assertEquals("https://example.com/a?b=1", url.get("https.md"));
        assertEquals("http://example.org/x", url.get("http.md"));
        assertEquals("", url.get("doc.md"));
        assertEquals("", url.get("late.md"));
        assertEquals("", url.get("noscheme.md"));
    }

    @Test public void indexFailureFallbackStillProducesCitations() throws Exception {
        Path workspace = project("ws-fallback");
        note(workspace, "b.md", "# 乙\n\n华东折扣乙。\n");
        note(workspace, "a.md", "# 甲\n\n华东折扣甲。\n");
        Config config = config("cfg-fallback", true);
        assertEquals(2, searchCitations(tool(workspace, config), "华东折扣", 10).size());
        Path indexFile = workspace.resolve(".session").resolve("kb-index.json");
        assertTrue(Files.isRegularFile(indexFile));
        Files.write(indexFile, "{损坏的JSON!!!".getBytes(StandardCharsets.UTF_8));
        ToolResult result = tool(workspace, config).execute(search("华东折扣", 10, Boolean.TRUE));
        assertTrue("损坏索引应备份 .bak，证明这次走的是回退扫描", Files.exists(indexFile.resolveSibling("kb-index.json.bak")));
        List<JsonObject> citations = citations(result);
        assertEquals(Arrays.asList("a.md", "b.md"), names(citations));
        for (JsonObject c : citations) assertEquals(c.get("name").getAsString(), 32.0, c.get("score").getAsDouble(), 0.0);
        assertTrue("没有命中时仍是 JSON，citations 为空数组", searchCitations(tool(workspace, config), "毫不相干", 10).isEmpty());
        config.set("knowledge.search.index.enabled", "false");
        String legacy = tool(workspace, config).execute(search("华东折扣", 10, null)).output;
        assertEquals("[a.md] score=32\n# 甲  华东折扣甲。 \n\n[b.md] score=32\n# 乙  华东折扣乙。 ", legacy);
    }

    @Test public void citationCacheStaysOutsideKnowledgeAndStoresNoBody() throws Exception {
        Path workspace = project("ws-cache-shape");
        String sentence = "华东折扣上限是百分之十，这一整句是正文，不应该出现在引用记录里。";
        note(workspace, "discount.md", "# 折扣规则\n\n来源: 制度.docx\n\n" + sentence + "\n");
        KnowledgeTool tool = tool(workspace, null);
        String before = tool.execute(args("list")).output;
        JsonObject citation = bySource(searchCitations(tool, "华东折扣", 10), "discount.md");
        String after = tool.execute(args("list")).output;
        assertEquals(before, after);
        assertTrue(after, after.contains("- discount.md ("));
        assertFalse(after, after.contains(".session"));
        Path record = workspace.resolve(".session").resolve("citations").resolve(citation.get("citationId").getAsString() + ".json");
        String stored = new String(Files.readAllBytes(record), StandardCharsets.UTF_8);
        assertFalse(stored, stored.contains("不应该出现"));
        JsonObject saved = new JsonParser().parseString(stored).getAsJsonObject();
        assertEquals(new HashSet<String>(Arrays.asList("citationId", "kind", "sourceId", "scopeId", "contentHash",
                "quoteHash", "createdAt")), saved.keySet());
        assertEquals("local", saved.get("kind").getAsString());
        assertEquals("discount.md", saved.get("sourceId").getAsString());
        assertEquals(citation.get("scopeId").getAsString(), saved.get("scopeId").getAsString());
        assertEquals(citation.get("contentHash").getAsString(), saved.get("contentHash").getAsString());
        assertEquals(citation.get("quoteHash").getAsString(), saved.get("quoteHash").getAsString());
    }

    // ---- 夹具 ----

    private Path project(String name) throws IOException { return tmp.newFolder(name).toPath(); }

    private Config config(String name, boolean indexEnabled) throws IOException {
        Config config = Config.load(tmp.newFolder(name).toPath());
        config.set("knowledge.search.index.enabled", String.valueOf(indexEnabled));
        return config;
    }

    private static Path kb(Path workspace) { return workspace.resolve(".minion").resolve("knowledge"); }

    private static void write(Path file, String body) throws IOException {
        Files.createDirectories(file.getParent());
        Files.write(file, body.getBytes(StandardCharsets.UTF_8));
    }

    /** 往引用缓存目录里放一份手改的记录，返回它的 citationId */
    private static String plant(Path workspace, String recordJson) throws IOException {
        String id = UUID.randomUUID().toString();
        write(workspace.resolve(".session").resolve("citations").resolve(id + ".json"), recordJson);
        return id;
    }

    private static String record(String kind, String sourceId, String scope) {
        return "{\"kind\":\"" + kind + "\",\"sourceId\":\"" + sourceId + "\",\"scopeId\":\"" + scope
                + "\",\"contentHash\":\"" + sha256(PLAIN) + "\",\"quoteHash\":\"" + sha256(SNIPPET) + "\"}";
    }

    private static Path note(Path workspace, String name, String body) throws IOException {
        Path file = kb(workspace).resolve(name);
        write(file, body);
        return file;
    }

    private static KnowledgeTool tool(Path workspace, Config config) {
        return new KnowledgeTool(new Workspace(workspace.toString()), config);
    }

    private static JsonObject args(String action) { JsonObject o = new JsonObject(); o.addProperty("action", action); return o; }

    private static JsonObject search(String query, int limit, Boolean withCitation) {
        JsonObject o = args("search");
        o.addProperty("query", query);
        o.addProperty("limit", limit);
        if (withCitation != null) o.addProperty("withCitation", withCitation);
        return o;
    }

    private static JsonObject read(String citationId) { JsonObject o = args("read"); o.addProperty("citationId", citationId); return o; }

    private static JsonObject json(ToolResult result) {
        assertTrue(result.output, result.ok);
        assertTrue("应返回 JSON 对象: " + result.output, result.output.trim().startsWith("{"));
        return JsonParser.parseString(result.output).getAsJsonObject();
    }

    private static List<JsonObject> citations(ToolResult result) {
        List<JsonObject> out = new ArrayList<JsonObject>();
        for (JsonElement e : json(result).getAsJsonArray("citations")) out.add(e.getAsJsonObject());
        return out;
    }

    private static List<JsonObject> searchCitations(KnowledgeTool tool, String query, int limit) throws Exception {
        return citations(tool.execute(search(query, limit, Boolean.TRUE)));
    }

    private static JsonObject bySource(List<JsonObject> citations, String sourceId) {
        for (JsonObject c : citations) if (sourceId.equals(c.get("sourceId").getAsString())) return c;
        fail("没有 sourceId=" + sourceId + " 的引用: " + citations);
        return null;
    }

    private static List<String> names(List<JsonObject> citations) {
        List<String> out = new ArrayList<String>();
        for (JsonObject c : citations) out.add(c.get("name").getAsString());
        return out;
    }

    private static List<String> ids(List<JsonObject> citations) {
        List<String> out = new ArrayList<String>();
        for (JsonObject c : citations) out.add(c.get("citationId").getAsString());
        return out;
    }

    private static List<String[]> lines(ToolResult plain) {
        assertTrue(plain.output, plain.ok);
        List<String[]> out = new ArrayList<String[]>();
        Matcher m = LINE.matcher(plain.output);
        while (m.find()) out.add(new String[]{m.group(1), m.group(2)});
        return out;
    }

    private static int cachedRecords(Path workspace) throws IOException {
        int count = 0;
        try (DirectoryStream<Path> d = Files.newDirectoryStream(workspace.resolve(".session").resolve("citations"), "*.json")) {
            for (Path ignored : d) count++;
        }
        return count;
    }

    private static String sha256(String text) { return sha256(text.getBytes(StandardCharsets.UTF_8)); }

    private static String sha256(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder out = new StringBuilder();
            for (byte b : digest) out.append(String.format("%02x", b & 0xff));
            return out.toString();
        } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
