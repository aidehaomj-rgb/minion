package com.minion.core.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.minion.core.config.Config;
import com.minion.core.config.FeatureFlags;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import com.minion.core.tools.SchemaGenerator;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import com.minion.core.tools.context.ContextTool;
import org.junit.After;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.junit.Assert.*;

/** P2-2 交付物摘要清单测试（默认关 deliverable.manifest.enabled=false）：工具结果经真实的 SessionLifecycle 进入会话历史之后才采集，
 *  只记哈希与计数，经 ContextTool status 或回合收尾写到工作区 deliverables/。 */
public class DeliverableManifestTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String SWITCH = "deliverable.manifest.enabled";
    private static final String FILE_SHA = repeat('1');
    private static final String SQL_SHA = repeat('2');
    private static final String SCHEMA_SHA = repeat('3');
    private static final String QUOTE_SHA = repeat('4');
    private static final String SQL_BODY = "SELECT_TOP_SECRET_CUSTOMER_NAMES";
    private static final String ROW_SECRET = "SECRET_ROW_PASSWORD_999";
    private static final String SNIPPET_BODY = "BODY_知识片段原文_不入清单";
    private static final String HINT = "交付物哈希摘要清单；带 exportDeliverables=true 立即导出，回合结束也会自动写到工作区 deliverables/ 目录";

    private final List<AgentLoop> loops = new ArrayList<AgentLoop>();

    @After public void tearDown() {
        for (AgentLoop l : loops) try { l.shutdown(); } catch (RuntimeException ignored) { }
    }

    /** 一套夹具：临时工作区、loop 自己的 Config（ConfirmGate 持有同一份，开关直接 set）、真实 AgentLoop。 */
    private static final class Rig {
        final Path root; final Config cfg; final RecordingUi ui = new RecordingUi();
        final FakeLlmClient llm = new FakeLlmClient(); final ToolRegistry registry = new ToolRegistry(); final AgentLoop loop;
        Rig(Path root, boolean manifestOn, boolean ledgerOn) {
            this.root = root;
            Workspace ws = new Workspace(root.toString());
            cfg = Config.load(root.resolve("cfg"));
            if (manifestOn) cfg.set(SWITCH, "true");
            if (ledgerOn) cfg.set("cost.ledger.enabled", "true");
            ConfirmGate gate = new ConfirmGate(cfg, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
            loop = new AgentLoop(llm, registry, new SystemPromptBuilder(null), gate, ui, null, ws, Session.create(ws.workDir(), "fake"));
            loop.roundLimit = 10;
        }
    }

    private static final class RecordingUi implements AgentUi {
        final List<String> warnings = new ArrayList<String>();
        @Override public void onWarning(String message) { warnings.add(message); }
    }

    private Rig newRig(String folder, boolean manifestOn, boolean ledgerOn) throws Exception {
        Rig rig = new Rig(tmp.newFolder(folder).toPath(), manifestOn, ledgerOn);
        loops.add(rig.loop);
        return rig;
    }

    // ==================== 四种真实回执的形状（键名照 BrowserActionTool / FileReceiptSupport / SqliteTool / KnowledgeTool） ====================

    private static String repeat(char c) {
        StringBuilder sb = new StringBuilder(64);
        for (int i = 0; i < 64; i++) sb.append(c);
        return sb.toString();
    }

    private static JsonObject businessTruthResult() {
        JsonObject o = new JsonObject();
        o.addProperty("status", "passed");
        o.addProperty("action", "click");
        o.addProperty("message", "BODY_页面说明文字_不入清单");
        JsonObject t = new JsonObject();
        t.addProperty("truthStatus", "businessConfirmed");
        t.addProperty("actionId", "act-0001");
        t.addProperty("targetId", "tab-0001");
        t.addProperty("action", "click");
        t.addProperty("requestId", "req-0001");
        t.addProperty("businessId", "biz-0001");
        t.addProperty("httpStatus", 200);
        t.addProperty("serverState", "ok");
        t.addProperty("degradeReason", "");
        t.addProperty("capturedAt", 1700000000000L);
        o.add("businessTruth", t);
        return o;
    }

    private static JsonObject fileResult(String path) {
        JsonObject o = new JsonObject();
        o.addProperty("status", "passed");
        o.addProperty("guid", "guid-0001");
        JsonObject progress = new JsonObject();
        progress.addProperty("state", "completed");
        progress.addProperty("filePath", "BODY_回执之外的文字_不入清单");
        o.add("progress", progress);
        JsonObject r = new JsonObject();
        r.addProperty("path", path);
        r.addProperty("guid", "guid-0001");
        r.addProperty("size", 2048L);
        r.addProperty("mtime", 1700000000000L);
        r.addProperty("terminalState", "completed");
        r.addProperty("sizeStable", true);
        r.addProperty("sha256", FILE_SHA);
        r.addProperty("hashSkipped", false);
        r.addProperty("reason", "ok");
        r.addProperty("scope", "download_terminal_and_file");
        r.addProperty("hashInterrupted", false);
        o.add("fileReceipt", r);
        return o;
    }

    private static JsonObject sqlResult() {
        JsonObject row = new JsonObject();
        row.addProperty("id", 7);
        row.addProperty("password", ROW_SECRET);
        JsonArray rows = new JsonArray(); rows.add(row);
        JsonArray columns = new JsonArray(); columns.add("id"); columns.add("password");
        JsonObject o = new JsonObject();
        o.add("rows", rows);
        o.addProperty("returnedRows", 1);
        o.addProperty("truncated", false);
        o.addProperty("limit", 200);
        o.add("columns", columns);
        o.add("sqlHash", new JsonPrimitive(SQL_SHA));
        o.add("schemaHash", new JsonPrimitive(SCHEMA_SHA));
        // 真实回执里没有 sql 原文；这里特意埋一句，证明即便有也不进清单
        o.addProperty("sql", SQL_BODY + " FROM customers");
        o.addProperty("database", "data/app.db");
        o.addProperty("capturedAt", 1700000000000L);
        return o;
    }

    private static JsonObject citation(String citationId, String sourceId) {
        JsonObject c = new JsonObject();
        c.addProperty("citationId", citationId);
        c.addProperty("sourceId", sourceId);
        c.addProperty("name", "季度报表.md");
        c.addProperty("source", "local");
        c.addProperty("contentHash", repeat('5'));
        c.addProperty("quoteHash", QUOTE_SHA);
        c.addProperty("score", 2.5);
        c.addProperty("snippet", SNIPPET_BODY);
        c.addProperty("scopeId", "ws-0001");
        c.addProperty("capturedAt", 1700000000000L);
        return c;
    }

    private static JsonObject citationsResult(JsonArray citations) {
        JsonObject o = new JsonObject();
        o.addProperty("query", "BODY_检索词_不入清单");
        o.addProperty("scopeId", "ws-0001");
        o.addProperty("capturedAt", 1700000000000L);
        o.add("citations", citations);
        return o;
    }

    private static JsonObject oneCitation(String citationId) {
        JsonArray citations = new JsonArray(); citations.add(citation(citationId, "docs/季度报表.md"));
        return citationsResult(citations);
    }

    /** 四种回执各喂一条，经 SessionLifecycle.appendLive 进入会话历史 */
    private static void feedFourRealReceipts(Rig rig) {
        feed(rig.loop, "BrowserAction", businessTruthResult());
        feed(rig.loop, "BrowserAction", fileResult("downloads/季度报表.xlsx"));
        feed(rig.loop, "SQLite", sqlResult());
        feed(rig.loop, "Knowledge", oneCitation("cit-0001"));
    }

    // ==================== 辅助 ====================

    private static void feed(AgentLoop loop, String tool, JsonObject result) {
        feedRaw(loop, tool, result.toString());
    }

    /** 原样的一段工具结果（可以是任何文本或 null）进入会话历史 */
    private static void feedRaw(AgentLoop loop, String tool, String output) {
        loop.appendLive(Message.toolResult("fed-" + System.nanoTime(), tool, output, true));
    }

    private static JsonObject statusArgs(Boolean export) {
        JsonObject o = new JsonObject();
        o.addProperty("action", "status");
        if (export != null) o.addProperty("exportDeliverables", export);
        return o;
    }

    private static ToolResult status(Config cfg, Session session, JsonObject args) throws Exception {
        return new ContextTool(session, 10000, cfg).execute(args);
    }

    private static JsonObject json(ToolResult r) {
        assertTrue(r.output, r.ok);
        return JsonParser.parseString(r.output).getAsJsonObject();
    }

    private static JsonObject manifestOf(Config cfg, Session session) throws Exception {
        return json(status(cfg, session, statusArgs(null))).getAsJsonObject("deliverableManifest");
    }

    private static JsonObject itemsOf(Rig rig) {
        return JsonParser.parseString(rig.loop.session.deliverables().toManifestJson()).getAsJsonObject();
    }

    private static int itemCount(Rig rig) throws Exception {
        return manifestOf(rig.cfg, rig.loop.session).get("itemCount").getAsInt();
    }

    private static Set<String> keys(JsonObject o) {
        Set<String> keys = new LinkedHashSet<String>();
        for (java.util.Map.Entry<String, com.google.gson.JsonElement> e : o.entrySet()) keys.add(e.getKey());
        return keys;
    }

    @SafeVarargs
    private static Set<String> set(String... names) {
        return new LinkedHashSet<String>(Arrays.asList(names));
    }

    private static String read(Path file) throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    /** 工作区 deliverables/ 下的清单文件名（只数普通文件，按文件名升序） */
    private static List<String> listManifests(Path root) throws IOException {
        List<String> names = new ArrayList<String>();
        Path dir = root.resolve("deliverables");
        if (!Files.isDirectory(dir)) return names;
        try (Stream<Path> list = Files.list(dir)) {
            for (Iterator<Path> it = list.iterator(); it.hasNext(); ) {
                Path p = it.next();
                String name = p.getFileName().toString();
                if (name.startsWith("deliverable-manifest-") && name.endsWith(".json") && Files.isRegularFile(p)) names.add(name);
            }
        }
        Collections.sort(names);
        return names;
    }

    private static String sha256Hex(String text) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        for (byte b : digest) sb.append(String.format("%02x", b & 0xFF));
        return sb.toString();
    }

    private static Tool receiptTool(final JsonObject result) {
        return new Tool() {
            @Override public String name() { return "ReceiptTool"; }
            @Override public String description() { return "测试用：返回一份带回执的工具结果"; }
            @Override public JsonObject schema() {
                return SchemaGenerator.objectSchema("带回执的测试工具", new String[0], new String[0]);
            }
            @Override public ToolResult execute(JsonObject args) { return ToolResult.success(result.toString()); }
            @Override public boolean isReadOnly(JsonObject args) { return true; }
            @Override public boolean isDestructive(JsonObject args) { return false; }
        };
    }

    private static ToolCall receiptCall() {
        ToolCall call = new ToolCall();
        call.id = "call-receipt";
        call.name = "ReceiptTool";
        call.arguments = "{}";
        return call;
    }

    // ==================== 用例 ====================

    @Test public void fourRealReceiptShapesAreRecordedWithSummaryKeysOnly() throws Exception {
        Rig rig = newRig("ws-shapes", true, false);
        JsonObject empty = manifestOf(rig.cfg, rig.loop.session);
        assertEquals(set("itemCount", "droppedCount", "latestFile", "hint"), keys(empty));
        assertEquals(0, empty.get("itemCount").getAsInt());
        assertEquals(0, empty.get("droppedCount").getAsInt());
        assertEquals("", empty.get("latestFile").getAsString());
        assertEquals(HINT, empty.get("hint").getAsString());
        assertNull("开关开着但只读 status 时不创建记录器", rig.loop.session.existingDeliverables());

        feedFourRealReceipts(rig);

        JsonObject manifest = itemsOf(rig);
        assertEquals(4, manifest.get("itemCount").getAsInt());
        JsonArray items = manifest.getAsJsonArray("items");
        assertEquals(4, items.size());
        JsonObject truth = items.get(0).getAsJsonObject();
        assertEquals(set("kind", "actionId", "truthStatus", "httpStatus", "serverState"), keys(truth));
        assertEquals("business_truth", truth.get("kind").getAsString());
        assertEquals("act-0001", truth.get("actionId").getAsString());
        assertEquals("businessConfirmed", truth.get("truthStatus").getAsString());
        assertEquals(200, truth.get("httpStatus").getAsInt());
        assertEquals("ok", truth.get("serverState").getAsString());
        JsonObject file = items.get(1).getAsJsonObject();
        assertEquals(set("kind", "path", "size", "sha256", "terminalState"), keys(file));
        assertEquals("file", file.get("kind").getAsString());
        assertEquals("downloads/季度报表.xlsx", file.get("path").getAsString());
        assertEquals(2048L, file.get("size").getAsLong());
        assertEquals(FILE_SHA, file.get("sha256").getAsString());
        assertEquals("completed", file.get("terminalState").getAsString());
        JsonObject sql = items.get(2).getAsJsonObject();
        assertEquals(set("kind", "sqlHash", "schemaHash", "returnedRows", "truncated"), keys(sql));
        assertEquals("sql", sql.get("kind").getAsString());
        assertEquals(SQL_SHA, sql.get("sqlHash").getAsString());
        assertEquals(SCHEMA_SHA, sql.get("schemaHash").getAsString());
        assertEquals(1, sql.get("returnedRows").getAsInt());
        assertFalse(sql.get("truncated").getAsBoolean());
        JsonObject citation = items.get(3).getAsJsonObject();
        assertEquals(set("kind", "citationId", "sourceId", "quoteHash"), keys(citation));
        assertEquals("citation", citation.get("kind").getAsString());
        assertEquals("cit-0001", citation.get("citationId").getAsString());
        assertEquals("docs/季度报表.md", citation.get("sourceId").getAsString());
        assertEquals(QUOTE_SHA, citation.get("quoteHash").getAsString());

        JsonObject reported = manifestOf(rig.cfg, rig.loop.session);
        assertEquals(4, reported.get("itemCount").getAsInt());
        assertEquals(0, reported.get("droppedCount").getAsInt());
        assertEquals("", reported.get("latestFile").getAsString());
    }

    @Test public void exportDeliverablesWritesManifestInsideWorkspace() throws Exception {
        Rig rig = newRig("ws-export", true, false);
        feedFourRealReceipts(rig);
        assertTrue("没要求导出时不写文件", listManifests(rig.root).isEmpty());
        assertEquals("", manifestOf(rig.cfg, rig.loop.session).get("latestFile").getAsString());

        JsonObject reported = json(status(rig.cfg, rig.loop.session, statusArgs(true))).getAsJsonObject("deliverableManifest");
        String latest = reported.get("latestFile").getAsString();
        assertTrue(latest, latest.matches("deliverables/deliverable-manifest-[0-9]{8}-[0-9]{6}-[0-9a-f]{4}\\.json"));
        assertEquals(4, reported.get("itemCount").getAsInt());
        List<String> files = listManifests(rig.root);
        assertEquals(1, files.size());
        assertEquals(files.get(0), latest.substring("deliverables/".length()));
        Path file = rig.root.resolve(latest);
        assertTrue("latestFile 指向工作区里的真实文件", Files.isRegularFile(file));
        assertTrue("清单文件在工作区根目录之内", file.toRealPath().startsWith(rig.root.toRealPath()));
        assertEquals(latest, rig.loop.session.deliverables().latestFile());

        JsonObject manifest = JsonParser.parseString(read(file)).getAsJsonObject();
        assertEquals(set("format", "manifestId", "generatedAt", "session", "scope", "itemCount", "droppedCount", "items"), keys(manifest));
        assertEquals("minion-deliverable-manifest-v1", manifest.get("format").getAsString());
        assertEquals("hashes_and_counts_only_no_bodies", manifest.get("scope").getAsString());
        assertEquals(sha256Hex(rig.loop.session.id).substring(0, 16), manifest.get("session").getAsString());
        assertTrue(manifest.get("manifestId").getAsString().matches("[0-9a-f-]{36}"));
        assertTrue(manifest.get("generatedAt").getAsLong() > 0);
        assertEquals(4, manifest.get("itemCount").getAsInt());
        assertEquals(4, manifest.getAsJsonArray("items").size());
        assertEquals(4, rig.loop.session.deliverables().itemCount());
        assertEquals("导出之后「上次导出以来新记的条数」清零", 0, rig.loop.session.deliverables().freshSinceExport());
        assertNotEquals("每次生成的 manifestId 都是新 UUID", manifest.get("manifestId").getAsString(),
                JsonParser.parseString(rig.loop.session.deliverables().toManifestJson()).getAsJsonObject().get("manifestId").getAsString());
    }

    @Test public void exportedFileContainsHashesAndIdsButNoBodies() throws Exception {
        Rig rig = newRig("ws-bodies", true, false);
        feedFourRealReceipts(rig);
        status(rig.cfg, rig.loop.session, statusArgs(true));
        List<String> files = listManifests(rig.root);
        assertEquals(1, files.size());
        String text = read(rig.root.resolve("deliverables").resolve(files.get(0)));
        for (String must : new String[]{FILE_SHA, SQL_SHA, SCHEMA_SHA, QUOTE_SHA, "act-0001", "cit-0001", "downloads/季度报表.xlsx"})
            assertTrue("清单里应当有 " + must, text.contains(must));
        for (String body : new String[]{SQL_BODY, ROW_SECRET, SNIPPET_BODY, "BODY_页面说明文字", "BODY_检索词", "BODY_回执之外的文字",
                "data/app.db", "degradeReason", "businessId", "requestId", "targetId", "capturedAt",
                "mtime", "hashSkipped", "sizeStable", "contentHash", "scopeId", "snippet",
                "\"sql\":", "\"rows\":", "\"columns\":", "\"message\":", "\"query\":", "\"progress\":", "\"businessTruth\":", "\"fileReceipt\":"})
            assertFalse("清单里不该出现 " + body, text.contains(body));
    }

    @Test public void identicalReceiptsAreDeduplicated() throws Exception {
        Rig rig = newRig("ws-dedupe", true, false);
        feedFourRealReceipts(rig);
        long fresh = rig.loop.session.deliverables().freshSinceExport();
        assertEquals(4, fresh);

        // 同样的摘要再喂一遍：不进摘要的字段（时间戳、说明文字、行数据、片段原文）变了也算同一条
        JsonObject truthAgain = businessTruthResult();
        truthAgain.getAsJsonObject("businessTruth").addProperty("capturedAt", 1800000000000L);
        truthAgain.addProperty("message", "BODY_换了一句页面说明_不入清单");
        feed(rig.loop, "BrowserAction", truthAgain);
        JsonObject fileAgain = fileResult("downloads/季度报表.xlsx");
        fileAgain.getAsJsonObject("fileReceipt").addProperty("mtime", 1800000000000L);
        feed(rig.loop, "BrowserAction", fileAgain);
        JsonObject sqlAgain = sqlResult();
        sqlAgain.getAsJsonArray("rows").get(0).getAsJsonObject().addProperty("password", "换了一行的值");
        sqlAgain.addProperty("capturedAt", 1800000000000L);
        feed(rig.loop, "SQLite", sqlAgain);
        JsonObject citationAgain = oneCitation("cit-0001");
        citationAgain.getAsJsonArray("citations").get(0).getAsJsonObject().addProperty("snippet", "换了一段片段原文");
        feed(rig.loop, "Knowledge", citationAgain);

        assertEquals(4, itemCount(rig));
        assertEquals("去重命中的不算新记", 4, rig.loop.session.deliverables().freshSinceExport());
        assertEquals(0, manifestOf(rig.cfg, rig.loop.session).get("droppedCount").getAsInt());

        // 只差一个摘要字段的值就是另一条
        JsonObject otherStatus = businessTruthResult();
        otherStatus.getAsJsonObject("businessTruth").addProperty("httpStatus", 500);
        feed(rig.loop, "BrowserAction", otherStatus);
        feed(rig.loop, "BrowserAction", fileResult("downloads/第二份.xlsx"));
        feed(rig.loop, "Knowledge", oneCitation("cit-0002"));
        assertEquals(7, itemCount(rig));
        assertEquals(7, rig.loop.session.deliverables().freshSinceExport());
    }

    @Test public void capsAtTwoHundredItemsAndTenCitationsPerResult() throws Exception {
        Rig rig = newRig("ws-caps", true, false);
        JsonArray fifteen = new JsonArray();
        for (int i = 0; i < 15; i++) fifteen.add(citation("cit-first-" + i, "docs/first/" + i + ".md"));
        feed(rig.loop, "Knowledge", citationsResult(fifteen));
        assertEquals("一次结果里超过 10 条引用只记前 10 条", 10, itemCount(rig));
        String first = rig.loop.session.deliverables().toManifestJson();
        assertTrue(first, first.contains("cit-first-9"));
        for (int i = 10; i < 15; i++) assertFalse("第 " + (i + 1) + " 条引用不该记: " + first, first.contains("cit-first-" + i));
        assertEquals("超过 10 条的那部分不算丢弃", 0, manifestOf(rig.cfg, rig.loop.session).get("droppedCount").getAsInt());

        for (int batch = 0; batch < 22; batch++) {
            JsonArray ten = new JsonArray();
            for (int i = 0; i < 10; i++) ten.add(citation("cit-more-" + batch + "-" + i, "docs/more/" + batch + "/" + i + ".md"));
            feed(rig.loop, "Knowledge", citationsResult(ten));
        }
        JsonObject reported = manifestOf(rig.cfg, rig.loop.session);
        assertEquals(200, reported.get("itemCount").getAsInt());
        assertEquals(30, reported.get("droppedCount").getAsInt());
        JsonObject manifest = itemsOf(rig);
        assertEquals(200, manifest.getAsJsonArray("items").size());
        assertTrue("已有的条目不动", manifest.toString().contains("cit-first-0"));
        assertFalse("第 200 条之后的不记", manifest.toString().contains("cit-more-21-"));
    }

    @Test public void exportsKeepNewestTwentyAndLeaveOtherFilesAlone() throws Exception {
        Rig rig = newRig("ws-keep", true, false);
        feed(rig.loop, "SQLite", sqlResult());
        Path dir = rig.root.resolve("deliverables");
        Files.createDirectories(dir);
        Files.write(dir.resolve("keep.txt"), "keep".getBytes(StandardCharsets.UTF_8));
        Files.write(dir.resolve("deliverable-manifest-old.txt"), "old".getBytes(StandardCharsets.UTF_8));
        Files.createDirectories(dir.resolve("deliverable-manifest-00000000-000000-abcd.json").resolve("inner"));

        List<String> exported = new ArrayList<String>();
        for (int i = 0; i < 23; i++) {
            JsonObject reported = json(status(rig.cfg, rig.loop.session, statusArgs(true))).getAsJsonObject("deliverableManifest");
            String latest = reported.get("latestFile").getAsString();
            assertTrue(latest, latest.startsWith("deliverables/deliverable-manifest-"));
            exported.add(latest.substring("deliverables/".length()));
        }
        TreeSet<String> unique = new TreeSet<String>(exported);
        assertEquals(23, exported.size());
        assertEquals("留下最新的 20 个", 20, listManifests(rig.root).size());
        int rank = 0;
        for (String name : unique.descendingSet()) {
            if (rank++ < 20) assertTrue("应当留着 " + name, Files.isRegularFile(dir.resolve(name)));
            else assertFalse("应当删掉 " + name, Files.exists(dir.resolve(name)));
        }
        assertEquals("keep", read(dir.resolve("keep.txt")));
        assertEquals("old", read(dir.resolve("deliverable-manifest-old.txt")));
        assertTrue("名字像清单的子目录不碰", Files.isDirectory(dir.resolve("deliverable-manifest-00000000-000000-abcd.json").resolve("inner")));
    }

    @Test public void switchOffStatusIsBaselineAndNothingIsCreatedOrWritten() throws Exception {
        Rig rig = newRig("ws-off", false, false);
        assertFalse(rig.cfg.deliverableManifestEnabled());
        feedFourRealReceipts(rig);
        assertNull("开关关闭时 appendLive 不得创建记录器", rig.loop.session.existingDeliverables());

        ToolResult plain = status(rig.cfg, rig.loop.session, statusArgs(null));
        assertTrue(plain.output, plain.ok);
        assertFalse(plain.output.contains("deliverableManifest"));
        assertFalse(plain.output.contains("deliverables/"));
        assertFalse(plain.output.trim().startsWith("{"));
        assertTrue(plain.output, plain.output.startsWith("会话: "));
        assertEquals("与不接 Config 的旧构造器逐字相同", status(null, rig.loop.session, statusArgs(null)).output, plain.output);
        assertEquals("与另一份默认 Config 逐字相同", status(Config.load(tmp.newFolder("cfg-other").toPath()), rig.loop.session, statusArgs(null)).output, plain.output);
        assertEquals("传 exportDeliverables=true 也不改变输出", plain.output, status(rig.cfg, rig.loop.session, statusArgs(true)).output);

        // 类型不对的值一律当没传：字符串、数字、数组、对象、null
        JsonArray array = new JsonArray(); array.add(true);
        JsonObject object = new JsonObject(); object.addProperty("exportDeliverables", true);
        JsonObject mixed = new JsonObject();
        mixed.addProperty("action", "status");
        mixed.addProperty("exportDeliverables", "true");
        assertEquals(plain.output, new ContextTool(rig.loop.session, 10000, rig.cfg).execute(mixed).output);
        mixed.addProperty("exportDeliverables", 1);
        assertEquals(plain.output, new ContextTool(rig.loop.session, 10000, rig.cfg).execute(mixed).output);
        mixed.add("exportDeliverables", array);
        assertEquals(plain.output, new ContextTool(rig.loop.session, 10000, rig.cfg).execute(mixed).output);
        mixed.add("exportDeliverables", object);
        assertEquals(plain.output, new ContextTool(rig.loop.session, 10000, rig.cfg).execute(mixed).output);

        assertNull(rig.loop.session.existingDeliverables());
        assertFalse("不建 deliverables/ 目录", Files.exists(rig.root.resolve("deliverables")));

        // 开关关着跑一个带回执工具结果的真实回合：工具结果照常进历史，回合收尾也不创建记录器、不建目录
        rig.registry.register(receiptTool(businessTruthResult()));
        rig.llm.addTurnWithTools(Collections.singletonList(receiptCall()), null);
        rig.llm.addTurn("已提交。");
        rig.llm.stopStatuses.add("completed");
        rig.loop.runUserTurn("提交表单并确认");
        assertTrue(rig.loop.lastTurnSucceeded());
        assertTrue("工具结果确实进了会话历史", loopSawReceiptTool(rig.loop));
        assertNull("开关关闭时回合收尾不得创建记录器", rig.loop.session.existingDeliverables());
        assertFalse("开关关闭时回合收尾不建 deliverables/ 目录", Files.exists(rig.root.resolve("deliverables")));
    }

    private static boolean loopSawReceiptTool(AgentLoop loop) {
        for (Message m : loop.session.messages)
            if (m.role == Message.Role.TOOL && "ReceiptTool".equals(m.name)) return true;
        return false;
    }

    @Test public void statusKeysFollowLedgerAndManifestSwitches() throws Exception {
        Rig manifestOnly = newRig("ws-ledger-off", true, false);
        JsonObject a = json(status(manifestOnly.cfg, manifestOnly.loop.session, statusArgs(null)));
        assertEquals(set("status", "summary", "hint", "deliverableManifest"), keys(a));

        Rig ledgerOnly = newRig("ws-manifest-off", false, true);
        JsonObject b = json(status(ledgerOnly.cfg, ledgerOnly.loop.session, statusArgs(null)));
        assertEquals(set("status", "summary", "hint", "costLedger"), keys(b));

        Rig both = newRig("ws-both", true, true);
        JsonObject c = json(status(both.cfg, both.loop.session, statusArgs(null)));
        assertEquals(set("status", "summary", "hint", "costLedger", "deliverableManifest"), keys(c));

        // 三个键的结构与账本开着时相同
        for (JsonObject o : new JsonObject[]{a, b, c}) {
            assertEquals("ok", o.get("status").getAsString());
            assertTrue(o.get("summary").getAsString(), o.get("summary").getAsString().startsWith("会话: "));
        }
        assertEquals(b.get("hint").getAsString(), a.get("hint").getAsString());
        assertEquals(b.get("hint").getAsString(), c.get("hint").getAsString());

        // 账本开、清单关：同一个会话、同一个时刻，两份只差清单开关的 Config（一份没碰这个键、一份显式 false）
        Session session = ledgerOnly.loop.session;
        Config untouched = Config.load(tmp.newFolder("cfg-untouched").toPath());
        untouched.set("cost.ledger.enabled", "true");
        Config explicitOff = Config.load(tmp.newFolder("cfg-explicit-off").toPath());
        explicitOff.set("cost.ledger.enabled", "true");
        explicitOff.set(SWITCH, "false");
        String left = status(untouched, session, statusArgs(null)).output;
        assertEquals(left, status(explicitOff, session, statusArgs(null)).output);
        assertEquals(left, status(ledgerOnly.cfg, session, statusArgs(null)).output);
        assertFalse(left.contains("deliverableManifest"));

        // 两个都开时，原来那四个键的值与「账本开、清单关」逐字相同
        Session shared = both.loop.session;
        JsonObject withManifest = json(status(both.cfg, shared, statusArgs(null)));
        JsonObject ledgerBaseline = json(status(explicitOff, shared, statusArgs(null)));
        for (String key : new String[]{"status", "summary", "hint", "costLedger"})
            assertEquals(key, ledgerBaseline.get(key).toString(), withManifest.get(key).toString());
    }

    @Test public void sessionsRecordIndependently() throws Exception {
        Rig a = newRig("ws-session-a", true, false);
        Rig b = newRig("ws-session-b", true, false);
        feed(a.loop, "BrowserAction", businessTruthResult());
        feed(b.loop, "SQLite", sqlResult());
        JsonObject ja = itemsOf(a), jb = itemsOf(b);
        assertEquals(1, ja.get("itemCount").getAsInt());
        assertEquals(1, jb.get("itemCount").getAsInt());
        assertEquals("act-0001", ja.getAsJsonArray("items").get(0).getAsJsonObject().get("actionId").getAsString());
        assertFalse(ja.toString().contains(SQL_SHA));
        assertFalse(jb.toString().contains("act-0001"));
        assertEquals(sha256Hex(a.loop.session.id).substring(0, 16), ja.get("session").getAsString());
        assertEquals(sha256Hex(b.loop.session.id).substring(0, 16), jb.get("session").getAsString());
        assertNotEquals(ja.get("session").getAsString(), jb.get("session").getAsString());
        assertEquals(1, manifestOf(a.cfg, a.loop.session).get("itemCount").getAsInt());
        assertEquals(1, manifestOf(b.cfg, b.loop.session).get("itemCount").getAsInt());
        // A 导出之后的文件名只在 A 上
        status(a.cfg, a.loop.session, statusArgs(true));
        assertNotEquals("", manifestOf(a.cfg, a.loop.session).get("latestFile").getAsString());
        assertEquals("", manifestOf(b.cfg, b.loop.session).get("latestFile").getAsString());
    }

    @Test public void turnEndExportsAutomaticallyOnlyWhenThereAreNewItems() throws Exception {
        Rig rig = newRig("ws-turn-end", true, false);
        rig.registry.register(receiptTool(businessTruthResult()));
        rig.llm.addTurnWithTools(Collections.singletonList(receiptCall()), null);
        rig.llm.addTurn("已提交。");
        rig.llm.stopStatuses.add("completed");
        rig.loop.runUserTurn("提交表单并确认");
        assertTrue(rig.loop.lastTurnSucceeded());
        List<String> manifests = listManifests(rig.root);
        assertEquals("回合结束自动导出一份", 1, manifests.size());
        JsonObject manifest = JsonParser.parseString(read(rig.root.resolve("deliverables").resolve(manifests.get(0)))).getAsJsonObject();
        assertTrue(manifest.get("itemCount").getAsInt() > 0);
        assertEquals(1, manifest.get("itemCount").getAsInt());
        assertEquals("act-0001", manifest.getAsJsonArray("items").get(0).getAsJsonObject().get("actionId").getAsString());
        assertEquals(0, rig.loop.session.deliverables().freshSinceExport());
        assertEquals(manifests.get(0), rig.loop.session.deliverables().latestFile().substring("deliverables/".length()));
        assertTrue("导出成功不提醒", rig.ui.warnings.isEmpty());

        // 一个没有任何新条目的回合结束后不导出
        rig.loop.runUserTurn("再说一遍结论");
        assertTrue(rig.loop.lastTurnSucceeded());
        assertEquals("没有新条目不再导出", 1, listManifests(rig.root).size());

        // 开关开着、但这个会话还没采到任何条目：回合收尾不创建记录器，也不建目录
        Rig quiet = newRig("ws-turn-quiet", true, false);
        quiet.llm.addTurn("没有可交付的东西。");
        quiet.loop.runUserTurn("随便聊聊");
        assertTrue(quiet.loop.lastTurnSucceeded());
        assertNull(quiet.loop.session.existingDeliverables());
        assertFalse(Files.exists(quiet.root.resolve("deliverables")));
        assertTrue(quiet.ui.warnings.isEmpty());
    }

    @Test public void nonReceiptOrMalformedToolResultsAreIgnored() throws Exception {
        Rig rig = newRig("ws-ignore", true, false);
        // 不是 JSON、没有这几种回执的 JSON、坏 JSON、顶层不是对象
        feedRaw(rig.loop, "Bash", null);
        feedRaw(rig.loop, "Bash", "");
        feedRaw(rig.loop, "Bash", "   ");
        feedRaw(rig.loop, "Bash", "普通工具输出，不是 JSON");
        feedRaw(rig.loop, "Bash", "{\"status\":\"passed\",\"message\":\"没有这几种回执的 JSON\"}");
        feedRaw(rig.loop, "Bash", "{\"broken\": [1,2");
        feedRaw(rig.loop, "Bash", "{not json at all}");
        feedRaw(rig.loop, "Bash", "[1,2,3]");
        feedRaw(rig.loop, "Bash", "  {\n}  ");
        feedRaw(rig.loop, "Bash", "{}");
        // 顶层键在，但形状不对或缺键
        feedRaw(rig.loop, "Bash", "{\"businessTruth\": \"not-an-object\"}");
        feedRaw(rig.loop, "Bash", "{\"businessTruth\": [\"x\"]}");
        feedRaw(rig.loop, "Bash", "{\"businessTruth\": null}");
        feedRaw(rig.loop, "Bash", "{\"businessTruth\": {}}");
        feedRaw(rig.loop, "Bash", "{\"fileReceipt\": 42}");
        feedRaw(rig.loop, "Bash", "{\"fileReceipt\": null}");
        feedRaw(rig.loop, "Bash", "{\"citations\": {\"citationId\": \"x\"}}");
        feedRaw(rig.loop, "Bash", "{\"citations\": null}");
        feedRaw(rig.loop, "Bash", "{\"citations\": [\"not-an-object\", 7, null]}");
        feedRaw(rig.loop, "Bash", "{\"citations\": []}");
        feedRaw(rig.loop, "Bash", "{\"sqlHash\": \"" + SQL_SHA + "\",\"schemaHash\": \"" + SCHEMA_SHA + "\"}");
        feedRaw(rig.loop, "Bash", "{\"sqlHash\": \"" + SQL_SHA + "\",\"returnedRows\": 1}");
        feedRaw(rig.loop, "Bash", "{\"schemaHash\": \"" + SCHEMA_SHA + "\",\"returnedRows\": 1}");
        // 摘要字段缺失、为 null 或类型不对
        JsonObject wrong = businessTruthResult();
        wrong.getAsJsonObject("businessTruth").addProperty("httpStatus", "200");
        feed(rig.loop, "Bash", wrong);
        wrong = businessTruthResult();
        wrong.getAsJsonObject("businessTruth").addProperty("actionId", 11);
        feed(rig.loop, "Bash", wrong);
        wrong = businessTruthResult();
        wrong.getAsJsonObject("businessTruth").add("serverState", new JsonArray());
        feed(rig.loop, "Bash", wrong);
        wrong = businessTruthResult();
        wrong.getAsJsonObject("businessTruth").add("truthStatus", com.google.gson.JsonNull.INSTANCE);
        feed(rig.loop, "Bash", wrong);
        wrong = businessTruthResult();
        wrong.getAsJsonObject("businessTruth").remove("actionId");
        feed(rig.loop, "Bash", wrong);
        wrong = fileResult("downloads/a.xlsx");
        wrong.getAsJsonObject("fileReceipt").addProperty("sha256", 2048L);
        feed(rig.loop, "Bash", wrong);
        wrong = fileResult("downloads/a.xlsx");
        wrong.getAsJsonObject("fileReceipt").addProperty("size", "2048");
        feed(rig.loop, "Bash", wrong);
        wrong = fileResult("downloads/a.xlsx");
        wrong.getAsJsonObject("fileReceipt").add("path", new JsonArray());
        feed(rig.loop, "Bash", wrong);
        wrong = fileResult("downloads/a.xlsx");
        wrong.getAsJsonObject("fileReceipt").add("terminalState", new JsonObject());
        feed(rig.loop, "Bash", wrong);
        wrong = fileResult("downloads/a.xlsx");
        wrong.getAsJsonObject("fileReceipt").remove("sha256");
        feed(rig.loop, "Bash", wrong);
        wrong = sqlResult();
        wrong.addProperty("returnedRows", "1");
        feed(rig.loop, "Bash", wrong);
        wrong = sqlResult();
        wrong.add("sqlHash", new JsonArray());
        feed(rig.loop, "Bash", wrong);
        wrong = sqlResult();
        wrong.addProperty("schemaHash", 5);
        feed(rig.loop, "Bash", wrong);
        wrong = sqlResult();
        wrong.addProperty("truncated", "false");
        feed(rig.loop, "Bash", wrong);
        wrong = sqlResult();
        wrong.addProperty("returnedRows", 1.5);
        feed(rig.loop, "Bash", wrong);
        wrong = oneCitation("cit-x");
        wrong.getAsJsonArray("citations").get(0).getAsJsonObject().addProperty("citationId", 3);
        feed(rig.loop, "Bash", wrong);
        wrong = oneCitation("cit-x");
        wrong.getAsJsonArray("citations").get(0).getAsJsonObject().add("sourceId", new JsonPrimitive(5));
        feed(rig.loop, "Bash", wrong);
        wrong = oneCitation("cit-x");
        wrong.getAsJsonArray("citations").get(0).getAsJsonObject().add("quoteHash", new JsonObject());
        feed(rig.loop, "Bash", wrong);

        assertEquals(0, itemCount(rig));
        assertEquals(0, manifestOf(rig.cfg, rig.loop.session).get("droppedCount").getAsInt());
        assertEquals(0, rig.loop.session.deliverables().itemCount());
        assertEquals(0, rig.loop.session.deliverables().freshSinceExport());
        assertTrue(rig.loop.session.deliverables().toManifestJson(), rig.loop.session.deliverables().toManifestJson().contains("\"items\":[]"));
    }

    @Test public void filePathsNeverLeakOutsideTheWorkspace() throws Exception {
        Rig rig = newRig("ws-paths", true, false);
        Path inside = rig.root.resolve("out").resolve("季度 报表.xlsx");
        Path outsideDir = rig.root.getParent().resolve("elsewhere-customer-data");
        Path outside = outsideDir.resolve("customer-secret.xlsx");
        feed(rig.loop, "BrowserAction", fileResult(inside.toAbsolutePath().toString()));
        feed(rig.loop, "BrowserAction", fileResult("downloads/a.xlsx"));
        feed(rig.loop, "BrowserAction", fileResult(outside.toAbsolutePath().toString()));
        feed(rig.loop, "BrowserAction", fileResult("../" + outsideDir.getFileName() + "/b.xlsx"));
        JsonArray items = itemsOf(rig).getAsJsonArray("items");
        assertEquals(4, items.size());
        assertEquals("out/季度 报表.xlsx", items.get(0).getAsJsonObject().get("path").getAsString());
        assertEquals("downloads/a.xlsx", items.get(1).getAsJsonObject().get("path").getAsString());
        assertEquals("customer-secret.xlsx", items.get(2).getAsJsonObject().get("path").getAsString());
        assertEquals("b.xlsx", items.get(3).getAsJsonObject().get("path").getAsString());
        String text = items.toString();
        assertFalse(text.contains("elsewhere"));
        assertFalse(text.contains(rig.root.getParent().toAbsolutePath().toString()));
        assertFalse(text.contains(":\\\\"));
        assertFalse(text.contains(":/"));
    }

    @Test public void exportFailureWarnsAndNeverBreaksTheTurn() throws Exception {
        Rig rig = newRig("ws-export-fail", true, false);
        feed(rig.loop, "BrowserAction", businessTruthResult());
        Files.write(rig.root.resolve("deliverables"), "占住这个名字的普通文件".getBytes(StandardCharsets.UTF_8));
        try {
            status(rig.cfg, rig.loop.session, statusArgs(true));
            fail("导出失败时 IOException 应当原样抛出");
        } catch (IOException expected) {
            assertNotNull(expected.getMessage());
        }
        assertEquals("", manifestOf(rig.cfg, rig.loop.session).get("latestFile").getAsString());

        rig.registry.register(receiptTool(sqlResult()));
        rig.llm.addTurnWithTools(Collections.singletonList(receiptCall()), null);
        rig.llm.addTurn("已查完。");
        rig.llm.stopStatuses.add("completed");
        rig.loop.runUserTurn("查询并确认");
        assertTrue("导出失败不影响回合收尾", rig.loop.lastTurnSucceeded());
        boolean warned = false;
        for (String warning : rig.ui.warnings) if (warning.contains("交付物摘要清单")) warned = true;
        assertTrue("导出失败要用 onWarning 提醒", warned);
        assertEquals("没导出去的条目留着下次再导", 2, rig.loop.session.deliverables().freshSinceExport());
        assertFalse(Files.isDirectory(rig.root.resolve("deliverables")));
    }

    @Test public void exportRefusesToWriteThroughALinkLeadingOutsideTheWorkspace() throws Exception {
        Rig rig = newRig("ws-link", true, false);
        feed(rig.loop, "BrowserAction", businessTruthResult());
        Path outside = tmp.newFolder("outside-target").toPath();   // 工作区之外
        Path link = rig.root.resolve("deliverables");
        Assume.assumeTrue("本机建不了符号链接也建不了目录联接", redirect(link, outside));
        try {
            try {
                rig.loop.session.deliverables().exportTo();
                fail("deliverables/ 通到工作区之外时不许写");
            } catch (IOException expected) {
                assertFalse(expected.getMessage(), expected.getMessage().contains("outside-target"));
            }
            try {
                status(rig.cfg, rig.loop.session, statusArgs(true));
                fail("status 带 exportDeliverables=true 时同样不许写");
            } catch (IOException expected) {
                assertNotNull(expected.getMessage());
            }
            assertEquals("", rig.loop.session.deliverables().latestFile());
            try (Stream<Path> list = Files.list(outside)) {
                assertEquals("工作区外的目录里一个文件都没多", 0, list.count());
            }
            assertEquals("没导出去的条目留着", 1, rig.loop.session.deliverables().freshSinceExport());
        } finally {
            removeLink(link);
        }
    }

    /** 把 deliverables/ 指到工作区外：先试符号链接（本机多半没特权），再试目录联接；两种都建不了返回 false */
    private static boolean redirect(Path link, Path target) throws Exception {
        try {
            Files.createSymbolicLink(link, target);
            return true;
        } catch (IOException | RuntimeException noPrivilege) {
            if (!System.getProperty("os.name", "").toLowerCase().contains("win")) return false;
        }
        Process maker = new ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), target.toString())
                .redirectErrorStream(true).start();
        try (java.io.InputStream in = maker.getInputStream()) {
            while (in.read() >= 0) { }
        }
        return maker.waitFor() == 0 && Files.exists(link, java.nio.file.LinkOption.NOFOLLOW_LINKS);
    }

    /** 只删链接本身（不带 /s 的 rmdir 对目录联接正好如此），绝不碰它指向的目录 */
    private static void removeLink(Path link) throws Exception {
        if (!Files.exists(link, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return;
        if (System.getProperty("os.name", "").toLowerCase().contains("win")) {
            Process remover = new ProcessBuilder("cmd", "/c", "rmdir", link.toString()).redirectErrorStream(true).start();
            try (java.io.InputStream in = remover.getInputStream()) {
                while (in.read() >= 0) { }
            }
            remover.waitFor();
        }
        Files.deleteIfExists(link);
    }

    @Test public void defaultsAgreeInAllPlacesAndParameterStaysOutOfSchema() throws Exception {
        Properties tpl = new Properties();
        try (InputStream in = getClass().getResourceAsStream("/config.properties")) { assertNotNull(in); tpl.load(in); }
        Properties preset = new Properties();
        try (InputStream in = getClass().getResourceAsStream("/replica-offline.properties")) { assertNotNull(in); preset.load(in); }
        assertEquals("false", tpl.getProperty(SWITCH));
        assertEquals("false", preset.getProperty(SWITCH));
        Config c = Config.load(tmp.newFolder("fresh-cfg").toPath());
        assertFalse(c.deliverableManifestEnabled());
        c.set(SWITCH, "true");
        assertTrue(c.deliverableManifestEnabled());
        assertTrue(FeatureFlags.known(SWITCH));
        assertTrue(FeatureFlags.wired(SWITCH));
        String catalogDefault = null;
        for (FeatureFlags.Flag flag : FeatureFlags.catalog()) if (SWITCH.equals(flag.key)) catalogDefault = flag.legacyDefault;
        assertEquals("false", catalogDefault);

        Session s = Session.create(tmp.getRoot().toString(), "t");
        ContextTool ct = new ContextTool(s, 10000, c);
        String expectedSchema = SchemaGenerator.objectSchema("上下文统计",
                new String[]{"action", "limit", "outputMode", "readMode"}, new String[]{"action"}).toString();
        assertEquals(expectedSchema, ct.schema().toString());
        assertFalse(ct.schema().toString().contains("exportDeliverables"));
        assertFalse(ct.description().contains("exportDeliverables"));
        assertFalse(ct.description().contains("deliverable"));
    }
}
