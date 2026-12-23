package com.minion.core.tools.mcp.trust;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.mcp.McpServer;
import com.minion.core.mcp.McpToolInfo;
import com.minion.core.security.permission.PermissionContext;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import com.minion.core.tools.mcp.McpProxyTool;
import com.minion.core.config.Config;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.*;

/** P1-D MCP 只读/并行信任目录：能力位独立、身份/版本/schema 指纹强绑定、绝不自动免审、失败全保守。 */
public class McpReadOnlyTrustCatalogTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static JsonObject schemaV1() {
        JsonObject props = new JsonObject();
        props.addProperty("q", "string");
        JsonObject p2 = new JsonObject(); p2.addProperty("type", "string"); props.add("q", p2);
        props.remove("q"); props.add("q", p2);
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object"); schema.add("properties", props);
        return schema;
    }

    private static McpToolInfo info(String name, JsonObject schema) {
        return new McpToolInfo(name, "d", schema, true, false, true); // readOnlyHint=true 也不自证
    }

    private static McpServer server(String name, String url) {
        McpServer s = new McpServer();
        s.name = name; s.url = url; s.transport = McpServer.STREAMABLE; s.enabled = true;
        return s;
    }

    private static String entryJson(String server, String url, String tool, String hash, boolean ro, boolean parallel) {
        JsonObject e = new JsonObject();
        if (server != null) e.addProperty("server", server);
        if (url != null) e.addProperty("url", url);
        if (tool != null) e.addProperty("tool", tool);
        e.addProperty("schemaSha256", hash);
        e.addProperty("readOnly", ro); e.addProperty("parallelSafe", parallel);
        return e.toString();
    }

    private static final AtomicLong MTIME = new AtomicLong(System.currentTimeMillis());

    private static void writeCatalog(Path file, String... entryObjects) throws Exception {
        String body = "{\"version\":1,\"entries\":[" + String.join(",", entryObjects) + "]}";
        Files.write(file, body.getBytes(StandardCharsets.UTF_8));
        Files.setLastModifiedTime(file, FileTime.fromMillis(MTIME.addAndGet(10_000L)));
    }

    private static McpProxyTool tool(Path trustFile, McpServer srv, McpToolInfo info) {
        return new McpProxyTool(null, srv.name, info, true, null, trustFile, srv, () -> "");
    }

    @Test public void canonicalSha256StableAcrossWhitespaceAndKeyOrderAndDriftsOnStructure() {
        JsonObject a = JsonParser.parseString("{ \"b\": 2, \"a\": { \"y\": [1, true], \"x\": \"v\" } }").getAsJsonObject();
        JsonObject b = JsonParser.parseString("{\"a\":{\"x\":\"v\",\"y\":[1,true]},\"b\":2}").getAsJsonObject();
        assertEquals(McpSchemaFingerprint.canonical(a), McpSchemaFingerprint.canonical(b));
        assertEquals(McpSchemaFingerprint.of(a), McpSchemaFingerprint.of(b));
        JsonObject c = JsonParser.parseString("{\"b\":2,\"a\":{\"y\":[1,false],\"x\":\"v\"}}").getAsJsonObject();
        assertNotEquals(McpSchemaFingerprint.of(a), McpSchemaFingerprint.of(c));
        JsonObject d = a.deepCopy(); d.addProperty("extra", 1);
        assertNotEquals(McpSchemaFingerprint.of(a), McpSchemaFingerprint.of(d));
    }

    @Test public void missingOrUnregisteredFileKeepsAllFalseDespiteServerHints() {
        Path missing = tmp.getRoot().toPath().resolve("no-trust.json");
        McpServer s = server("kb", "https://kb.internal/mcp?token=topsecret");
        McpProxyTool t = tool(missing, s, info("kb_search", schemaV1()));
        assertFalse(t.isReadOnly(new JsonObject()));
        assertFalse(t.isConcurrencySafe(new JsonObject()));
        assertTrue(t.isHighRisk(new JsonObject()));

        try {
            Path file = tmp.getRoot().toPath().resolve("other.json");
            writeCatalog(file, entryJson("other-server", null, "kb_search", McpSchemaFingerprint.of(schemaV1()), true, true));
            assertFalse("连接 server 名不符不能授予", t.isReadOnly(null));
        } catch (Exception e) { fail(e.toString()); }
    }

    @Test public void readOnlyAndParallelSafeAreIndependentAndNeverAutoApprove() throws Exception {
        Path file = tmp.getRoot().toPath().resolve("mcp-readonly-trust.json");
        String h = McpSchemaFingerprint.of(schemaV1());
        writeCatalog(file,
                entryJson("kb", null, "ro_only", h, true, false),
                entryJson("kb", null, "par_only", h, false, true),
                entryJson("kb", null, "both", h, true, true));

        McpProxyTool roOnly = tool(file, server("kb", null), info("ro_only", schemaV1()));
        assertTrue(roOnly.isReadOnly(null));
        assertFalse(roOnly.isConcurrencySafe(null));
        assertTrue(roOnly.isHighRisk(null));

        McpProxyTool parOnly = tool(file, server("kb", null), info("par_only", schemaV1()));
        assertFalse(parOnly.isReadOnly(null));
        assertTrue(parOnly.isConcurrencySafe(null));

        McpProxyTool both = tool(file, server("kb", null), info("both", schemaV1()));
        assertTrue(both.isReadOnly(null));
        assertTrue(both.isConcurrencySafe(null));

        // 权限引擎/ConfirmGate：非 Plan 模式 readOnly=true 仍 ASK 且 ConfirmUi 被问；PLAN 模式 readOnly=true 放行，par_only 拒绝
        Path cfgDir = tmp.newFolder("cfg").toPath();
        Config cfg = Config.load(cfgDir);
        FakeConfirmUi rejectUi = new FakeConfirmUi(ConfirmUi.Decision.REJECT);
        ConfirmGate normalGate = new ConfirmGate(cfg, rejectUi);
        assertTrue(normalGate.effectiveMode() != PermissionContext.Mode.PLAN);
        assertTrue("非 Plan 模式信任只读也必须走审批 ASK", normalGate.evaluatePolicy(both, new JsonObject()).needsAsk());
        assertFalse(normalGate.check(both, new JsonObject()));
        assertFalse(rejectUi.asked.isEmpty());
        assertTrue(both.isHighRisk(new JsonObject()));

        cfg.set("permission.mode", "read-only");
        ConfirmGate planGate = new ConfirmGate(cfg, rejectUi);
        assertEquals(PermissionContext.Mode.PLAN, planGate.effectiveMode());
        assertTrue(planGate.evaluatePolicy(both, new JsonObject()).allowed());
        assertTrue(planGate.check(both, new JsonObject()));
        assertTrue("par_only 不是 readOnly 不进 Plan 只读放行", planGate.evaluatePolicy(parOnly, new JsonObject()).denied());
        assertFalse(planGate.check(parOnly, new JsonObject()));

        // 执行守卫 readOnlyTurn（计划/审查只读回合）：par_only 被挡，ro_only 放行进入执行（manager=null 转为 MCP 错误而非守卫拦截文案）
        com.minion.core.agent.ToolExecutionGuard guard =
                new com.minion.core.agent.ToolExecutionGuard(new Workspace(tmp.getRoot().toString()), false);
        guard.setReadOnlyTurn(true);
        ToolResult guardPar = guard.execute(parOnly, new JsonObject());
        assertFalse(guardPar.ok);
        assertTrue(guardPar.output.contains("只读回合"));
        ToolResult guardRo = guard.execute(roOnly, new JsonObject());
        assertFalse(guardRo.output.contains("只读回合"));
    }

    @Test public void schemaDriftRevokesExistingCacheAndKeyOrderStillMatches() throws Exception {
        Path file = tmp.getRoot().toPath().resolve("trust.json");
        writeCatalog(file, entryJson("kb", null, "search", McpSchemaFingerprint.of(schemaV1()), true, true));
        JsonObject schema = schemaV1();
        McpProxyTool t = tool(file, server("kb", null), info("search", schema));
        assertTrue(t.isReadOnly(null)); // 预热缓存

        // 同结构换 key 顺序 → 仍授予
        JsonObject reordered = JsonParser.parseString("{\"properties\":{\"q\":{\"type\":\"string\"}},\"type\":\"object\"}").getAsJsonObject();
        info("search", reordered);
        McpProxyTool t2 = tool(file, server("kb", null), info("search", reordered));
        assertTrue(t2.isReadOnly(null));

        // 原地给同一 schema 对象改一个嵌套字段类型 → 缓存键含 schema 指纹，立刻失效
        schema.getAsJsonObject("properties").getAsJsonObject("q").addProperty("type", "number");
        assertFalse(t.isReadOnly(null));
        assertFalse(t.isConcurrencySafe(null));
    }

    @Test public void toolVersionCheckedWhenDeclaredAndIdentityHashNeverUsesSecrets() throws Exception {
        JsonObject schema = schemaV1();
        String h = McpSchemaFingerprint.of(schema);
        JsonObject e = JsonParser.parseString(entryJson("kb", null, "ver_tool", h, true, false)).getAsJsonObject();
        e.addProperty("toolVersion", "2.1.0");
        e.addProperty("connectionHash", McpTrustCatalog.connectionIdentityHash("streamable", "https://kb.internal/mcp", "", "prod"));
        e.addProperty("profile", "prod");
        Path file = tmp.getRoot().toPath().resolve("ver.json");
        writeCatalog(file, e.toString());

        McpServer srv = server("kb", "https://kb.internal/mcp?token=secret-a");
        srv.profile = "prod";
        McpToolInfo info = info("ver_tool", schema);
        info.version = "2.1.0";
        assertTrue(tool(file, srv, info).isReadOnly(null));

        info.version = "2.0.0";
        assertFalse("工具版本不符拒绝", tool(file, srv, info).isReadOnly(null));
        info.version = null;
        assertFalse("登记了版本而服务端没给版本也拒绝", tool(file, srv, info).isReadOnly(null));

        McpToolInfo noVer = info("ver_tool", schema); noVer.version = null;
        McpProxyTool verAgnostic = tool(writeCatalogReturn(file, entryJson("kb", null, "ver_tool", h, true, false)), srv, noVer);
        assertTrue(verAgnostic.isReadOnly(null));

        srv.profile = "other-profile";
        writeCatalog(file, e.toString()); // 恢复带 profile/connectionHash 的条目
        info.version = "2.1.0";
        assertFalse("profile 身份不符拒绝", tool(file, srv, info).isReadOnly(null));
        // URL query 里的 token 不进规范化 URL，也不在哈希中泄露：换 token 后 connectionHash 不变
        assertEquals(McpTrustCatalog.connectionIdentityHash("streamable", "https://kb.internal/mcp?token=secret-a", "", "prod"),
                McpTrustCatalog.connectionIdentityHash("streamable", "https://kb.internal/mcp?token=secret-b", "", "prod"));
        assertFalse(McpTrustCatalog.normalizeUrl("https://KB.internal:443/mcp/?token=abc").contains("abc"));
    }

    private Path writeCatalogReturn(Path file, String... entries) throws Exception {
        writeCatalog(file, entries); return file;
    }

    @Test public void exactToolShadowsPrefixAndPrefixSpecificityAndExpiryWork() throws Exception {
        JsonObject schema = schemaV1();
        String h = McpSchemaFingerprint.of(schema);
        String expired = "{\"server\":\"kb\",\"toolPrefix\":\"kb_\",\"schemaSha256\":\"" + h
                + "\",\"readOnly\":true,\"parallelSafe\":true,\"expiresAt\":\"2000-01-01T00:00:00Z\"}";
        JsonObject exactWrongSchema = JsonParser.parseString(entryJson("kb", null, "kb_get", h, false, false)).getAsJsonObject();
        exactWrongSchema.addProperty("schemaSha256", McpSchemaFingerprint.sha256Hex("different"));
        Path file = tmp.getRoot().toPath().resolve("p.json");
        JsonObject prefix = new JsonObject();
        prefix.addProperty("server", "kb"); prefix.addProperty("toolPrefix", "kb_");
        prefix.addProperty("schemaSha256", h); prefix.addProperty("readOnly", true); prefix.addProperty("parallelSafe", true);
        writeCatalog(file, expired, exactWrongSchema.toString(), prefix.toString());

        assertTrue("未过期前缀条目对 kb_other 生效", tool(file, server("kb", null), info("kb_other", schema)).isReadOnly(null));
        assertFalse("精确条目即使指纹不符也遮蔽前缀兜底（绝不降级授予）", tool(file, server("kb", null), info("kb_get", schema)).isReadOnly(null));

        JsonObject exp = JsonParser.parseString(entryJson("kb", null, "exp_tool", h, true, false)).getAsJsonObject();
        exp.addProperty("expiresAt", "2026-12-23T00:00:00Z");
        McpTrustCatalog cat = McpTrustCatalog.parse("{\"version\":1,\"entries\":[" + exp.toString() + "]}");
        McpTrustCatalog.Query q = McpTrustCatalog.queryOf(server("kb", null), "kb", "exp_tool", null, schema);
        assertTrue(cat.decide(q, 1_700_000_000_000L).readOnly);
        assertFalse("过期后不授予", cat.decide(q, 1_800_000_000_000L).readOnly);
    }

    @Test public void mtimeHotReloadAppliesRemovalAndCorruptFallbackEmpty() throws Exception {
        Path file = tmp.getRoot().toPath().resolve("hot.json");
        McpServer srv = server("kb", null);
        McpToolInfo info = info("t", schemaV1());
        writeCatalog(file, entryJson("kb", null, "t", McpSchemaFingerprint.of(schemaV1()), true, true));
        McpProxyTool tool = tool(file, srv, info);
        assertTrue(tool.isReadOnly(null));

        writeCatalog(file); // 移除条目但 mtime/size 变化
        assertFalse("热加载移除登记后不再授予", tool.isReadOnly(null));

        writeCatalog(file, entryJson("kb", null, "t", McpSchemaFingerprint.of(schemaV1()), true, true));
        assertTrue(tool.isReadOnly(null));
        Files.write(file, "{not-valid-json".getBytes(StandardCharsets.UTF_8));
        Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis() + 900000L));
        assertFalse("损坏 JSON 安全回退空目录", tool.isReadOnly(null));

        assertEquals(0, McpTrustCatalog.parse("{\"version\":2,\"entries\":[]}").size());
        assertEquals(0, McpTrustCatalog.parse("{\"version\":1,\"entries\":{}}").size());
        assertEquals(0, McpTrustCatalog.parse("not json").size());
    }

    @Test public void secretBearingEntryRejectedAndCliHelperPrintsFingerprint() throws Exception {
        String h = McpSchemaFingerprint.of(schemaV1());
        String badEntry = entryJson("kb", null, "t", h, true, true).replace("\"tool\":", "\"token\":\"plaintext-secret\",\"tool\":");
        McpTrustCatalog cat = McpTrustCatalog.parse("{\"version\":1,\"entries\":[" + badEntry + "]}");
        assertEquals("含 token 字段的条目整条作废", 0, cat.size());
        assertEquals(1, cat.skippedEntries());

        Path schemaFile = tmp.getRoot().toPath().resolve("schema.json");
        Files.write(schemaFile, "{ \"properties\": {\"q\":{\"type\":\"string\"}}, \"type\":\"object\" }".getBytes(StandardCharsets.UTF_8));
        assertEquals(h, McpTrustFingerprintCli.fingerprintOfFile(schemaFile));
        JsonObject sample = McpTrustFingerprintCli.sampleEntry("kb", "https://kb.internal/mcp?token=xyz", "t", h);
        assertFalse(sample.toString().contains("xyz"));
    }

    @Test public void trustedConcurrencyServersWhitelistOnlyNarrowsParallelAndNeverOverridesTrust() throws Exception {
        Path file = tmp.getRoot().toPath().resolve("tw.json");
        McpToolInfo info = info("par", schemaV1());
        info.schema.addProperty("x", "y");
        String h = McpSchemaFingerprint.of(info.schema);
        writeCatalog(file, entryJson("kb", null, "par", h, true, true));

        final Config cfg = Config.load(tmp.newFolder("cfg2").toPath());
        cfg.set("mcp.trustedConcurrencyServers", "other-server");
        McpProxyTool t = new McpProxyTool(null, "kb", info, true, null, file, server("kb", null),
                () -> cfg.mcpTrustedConcurrencyServers());
        assertTrue("白名单只收窄 parallelSafe，不影响 readOnly", t.isReadOnly(null));
        assertFalse("server 不在白名单不授予并发", t.isConcurrencySafe(null));

        cfg.set("mcp.trustedConcurrencyServers", "kb, another");
        assertTrue("在白名单且信任目录授予 parallelSafe 才给并发", t.isConcurrencySafe(null));

        cfg.set("mcp.trustedConcurrencyServers", "kb");
        info.schema.addProperty("drift", true); // schema 漂移
        assertFalse("白名单包含 server 但指纹变化仍不授予并发", t.isConcurrencySafe(null));
        assertFalse(t.isReadOnly(null));

        // 白名单只配 server 但信任文件未登记：绝不授予并发
        writeCatalog(file);
        info.schema.remove("drift");
        assertFalse("仅在 mcp.trustedConcurrencyServers 里写 server 而未登记信任目录不授予并发", t.isConcurrencySafe(null));
    }
}
