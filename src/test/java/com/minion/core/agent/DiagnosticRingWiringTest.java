package com.minion.core.agent;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.diagnostics.DiagnosticLog;
import com.minion.core.diagnostics.DiagnosticRingBuffer;
import com.minion.core.diagnostics.LocalMetrics;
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
import com.minion.core.tools.system.LogsTool;
import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TreeSet;
import java.util.regex.Pattern;

import static org.junit.Assert.*;

/** P2-3 诊断 ring buffer 的接线：Logs 的 metrics-export 入口、真实回合里的采集挂点（默认关 diagnostic.ring.enabled=false），
 *  以及生产装配的源码断言。缓冲本身在 DiagnosticRingBufferTest。 */
public class DiagnosticRingWiringTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String ON = "diagnostic.ring.enabled";
    private static final String PROBE = "RingProbe";
    private static final String PROBE_OK = "RingOk";
    private static final String NOTE = "（已含最近工具调用诊断 ring）";
    private static final String BODY_SECRET = "RESULT_BODY_PASSWORD_987";
    private static final String METRICS_EXPORTED = "脱敏指标已导出: ";
    private static final List<String> EVENT_KEYS = Arrays.asList("seq", "at", "tool", "ms", "ok", "errCode", "session");
    private static final List<String> LEGACY_REPORT_KEYS = Arrays.asList(
            "excluded_fields", "generated_at_ms", "schema_version", "scope", "summary");
    private static final Pattern HEX8 = Pattern.compile("[0-9a-f]{8}");

    private final List<AgentLoop> loops = new ArrayList<AgentLoop>();

    @Before public void resetBefore() { DiagnosticRingBuffer.clearForTests(); }

    @After public void tearDown() {
        for (AgentLoop l : loops) try { l.shutdown(); } catch (RuntimeException ignored) { }
        DiagnosticRingBuffer.clearForTests();
    }

    // ==================== Logs 的 metrics-export 入口 ====================

    @Test public void metricsExportCarriesTheRingAndSaysSoWhenTheSwitchIsOn() throws Exception {
        DiagnosticLog.initialize(tmp.newFolder("app-on").toPath());
        LocalMetrics.initialize(tmp.newFolder("metrics-on").toPath());
        String sessionKey = "session-key-原文-不进导出";
        DiagnosticRingBuffer.global().record("RingProbe", 12, false, "{\"errorCode\":\"ambiguousTarget\"}", sessionKey);
        DiagnosticRingBuffer.global().record("Read", 3, true, "{\"content\":\"BODY_NOT_IN_RING\"}", sessionKey);
        JsonObject recorded = DiagnosticRingBuffer.global().snapshotJson();
        assertEquals(2, recorded.get("size").getAsInt());
        assertEquals("RingProbe", recorded.getAsJsonArray("events").get(0).getAsJsonObject().get("tool").getAsString());
        Config on = Config.load(tmp.newFolder("cfg-on").toPath());
        on.set(ON, "true");

        Path work = tmp.newFolder("work-on").toPath();
        Path target = work.resolve("reports").resolve("metrics.json");
        ToolResult exported = new LogsTool(new Workspace(work.toString()), on)
                .execute(action("metrics-export", "reports/metrics.json"));
        assertTrue(exported.output, exported.ok);
        assertEquals(METRICS_EXPORTED + target + NOTE, exported.output);
        assertTrue(Files.exists(target));
        String raw = read(target);
        JsonObject report = JsonParser.parseString(raw).getAsJsonObject();
        assertEquals("文件里的 toolRing 与缓冲里的一致", recorded, report.get("toolRing"));
        assertEquals("process_recent_tools", report.getAsJsonObject("toolRing").get("scope").getAsString());
        assertEquals(new TreeSet<String>(LEGACY_REPORT_KEYS).size() + 1, report.keySet().size());
        assertFalse(raw, raw.contains(sessionKey));
        assertFalse(raw, raw.contains("不进导出"));
        assertFalse(raw, raw.contains("BODY_NOT_IN_RING"));

        // 不带 path（导到默认文件名）也一样带上
        Path byDefault = work.resolve("minion-metrics.json");
        ToolResult second = new LogsTool(new Workspace(work.toString()), on).execute(action("metrics-export", null));
        assertTrue(second.output, second.ok);
        assertEquals(METRICS_EXPORTED + byDefault + NOTE, second.output);
        assertTrue(JsonParser.parseString(read(byDefault)).getAsJsonObject().has("toolRing"));
    }

    @Test public void metricsExportIsTheOldOneWordForWordWhenTheSwitchIsOff() throws Exception {
        DiagnosticLog.initialize(tmp.newFolder("app-off").toPath());
        LocalMetrics.initialize(tmp.newFolder("metrics-off").toPath());
        // 缓冲里有东西也不带出去
        DiagnosticRingBuffer.global().record("RingProbe", 5, true, "{}", "s");
        Config off = Config.load(tmp.newFolder("cfg-off").toPath());
        assertFalse(off.diagnosticRingEnabled());
        Config explicitOff = Config.load(tmp.newFolder("cfg-explicit").toPath());
        explicitOff.set(ON, "false");
        assertFalse(explicitOff.diagnosticRingEnabled());

        String[] bodies = new String[3];
        for (int i = 0; i < 3; i++) {
            Path work = tmp.newFolder("work-off-" + i).toPath();
            Workspace ws = new Workspace(work.toString());
            // 0 = 默认配置，1 = 不带 Config 的旧构造器，2 = 显式 false
            LogsTool tool;
            if (i == 0) tool = new LogsTool(ws, off);
            else if (i == 1) tool = new LogsTool(ws);
            else tool = new LogsTool(ws, explicitOff);
            Path target = work.resolve("reports").resolve("metrics.json");
            ToolResult exported = tool.execute(action("metrics-export", "reports/metrics.json"));
            assertTrue(exported.output, exported.ok);
            assertEquals("返回文字与旧版逐字相同", METRICS_EXPORTED + target, exported.output);
            assertFalse(exported.output, exported.output.contains("ring"));
            String raw = read(target);
            assertFalse("文件里没有 toolRing 键", raw.contains("toolRing"));
            JsonObject report = JsonParser.parseString(raw).getAsJsonObject();
            assertEquals(LEGACY_REPORT_KEYS, new ArrayList<String>(new TreeSet<String>(report.keySet())));
            bodies[i] = withoutTimestamp(raw);
        }
        assertEquals(bodies[1], bodies[0]);
        assertEquals(bodies[1], bodies[2]);
    }

    @Test public void exportStillRefusesToLeaveTheWorkspaceWhateverTheSwitchSays() throws Exception {
        DiagnosticLog.initialize(tmp.newFolder("app-guard").toPath());
        LocalMetrics.initialize(tmp.newFolder("metrics-guard").toPath());
        for (int i = 0; i < 3; i++) {
            Path work = tmp.newFolder("work-guard-" + i).toPath();
            Config cfg = null;
            if (i > 0) {
                cfg = Config.load(tmp.newFolder("cfg-guard-" + i).toPath());
                if (i == 2) cfg.set(ON, "true");
            }
            LogsTool tool = new LogsTool(new Workspace(work.toString()), cfg);
            ToolResult rejected = tool.execute(action("metrics-export", "../escape.json"));
            assertFalse("越界路径必须被拒绝（第 " + i + " 种构造）", rejected.ok);
            assertEquals("日志与指标只能导出到当前工作区", rejected.output);
            assertFalse(Files.exists(work.resolveSibling("escape.json")));
        }
    }

    @Test public void plainLogExportIsNotTouchedEvenWhenTheSwitchIsOn() throws Exception {
        DiagnosticLog.initialize(tmp.newFolder("app-log").toPath());
        DiagnosticLog.warn("ring-test", "probe line");
        DiagnosticRingBuffer.global().record("RingProbe", 1, true, "{}", "s");
        Config on = Config.load(tmp.newFolder("cfg-log").toPath());
        on.set(ON, "true");
        Path work = tmp.newFolder("work-log").toPath();
        Path target = work.resolve("support.log");
        ToolResult exported = new LogsTool(new Workspace(work.toString()), on).execute(action("export", "support.log"));
        assertTrue(exported.output, exported.ok);
        assertEquals("日志已导出: " + target, exported.output);
        assertTrue(Files.exists(target));
        assertFalse(read(target).contains("toolRing"));
    }

    // ==================== 真实回合里的采集挂点 ====================

    @Test public void aRealTurnRecordsToolMetadataWhenTheSwitchIsOn() throws Exception {
        Rig rig = newRig("ws-on", "true");
        long before = System.currentTimeMillis();
        runProbeTurn(rig);
        long after = System.currentTimeMillis();

        assertTrue("两个工具都确实执行了", loopSaw(rig.loop, PROBE) && loopSaw(rig.loop, PROBE_OK));
        JsonObject snapshot = DiagnosticRingBuffer.global().snapshotJson();
        assertEquals("process_recent_tools", snapshot.get("scope").getAsString());
        String session = sha8(rig.loop.session.id);
        assertTrue(session, HEX8.matcher(session).matches());
        List<JsonObject> events = eventsOf(snapshot);
        assertTrue("缓冲里的条目不够: " + snapshot + "；历史里的工具消息: " + toolMessages(rig.loop), events.size() >= 2);
        List<JsonObject> failed = toolEvents(events, PROBE), passed = toolEvents(events, PROBE_OK);
        assertEquals("失败的那次只记一条", 1, failed.size());
        assertEquals("成功的那次只记一条", 1, passed.size());
        assertMetadata(failed.get(0), PROBE, false, "ambiguousTarget", session, before, after);
        assertMetadata(passed.get(0), PROBE_OK, true, "", session, before, after);
        long previous = 0;
        for (JsonObject event : events) {
            long seq = event.get("seq").getAsLong();
            assertTrue("seq 严格递增", seq > previous);
            previous = seq;
        }
        assertEquals(events.size(), snapshot.get("size").getAsInt());
        assertEquals(0, snapshot.get("droppedCount").getAsLong());
        // 缓冲里只有元数据：结果正文和会话号原文都不在
        String text = snapshot.toString();
        assertFalse(text, text.contains(BODY_SECRET));
        assertFalse(text, text.contains(rig.loop.session.id));
    }

    @Test public void aRealTurnRecordsNothingWhileTheSwitchIsOff() throws Exception {
        Rig byDefault = newRig("ws-default", null);
        runProbeTurn(byDefault);
        assertTrue("工具确实执行了（采集挂点走到了）", loopSaw(byDefault.loop, PROBE) && loopSaw(byDefault.loop, PROBE_OK));
        assertNothingRecorded();

        Rig explicitOff = newRig("ws-explicit-off", "false");
        runProbeTurn(explicitOff);
        assertTrue(loopSaw(explicitOff.loop, PROBE) && loopSaw(explicitOff.loop, PROBE_OK));
        assertNothingRecorded();
    }

    // ==================== 生产装配（读源码） ====================

    @Test public void toolAssemblerHandsTheConfigToLogsToolAndAppliesTheCapacityOnlyWhileOn() throws Exception {
        String src = source("gui", "session", "ToolAssembler.java");
        String register = "registry.register(new LogsTool(workspace, manager.config));";
        int at = src.indexOf(register);
        assertTrue("ToolAssembler 要把 manager.config 传给 LogsTool", at >= 0);
        assertEquals("旧的不带 Config 的写法不再出现", -1, src.indexOf("new LogsTool(workspace)"));
        // manager 就是 SessionManager，它的 config 字段是那一份 Config
        assertTrue(src.contains("private final SessionManager manager;"));
        String manager = source("gui", "session", "SessionManager.java");
        assertTrue(manager.contains("final Config config;"));
        assertTrue(manager.contains("import com.minion.core.config.Config;"));

        // 紧接着注册 LogsTool 之前：开关开着才按配置调整容量
        String before = src.substring(Math.max(0, at - 400), at).replaceAll("\\s+", "");
        String guard = "if(manager.config!=null&&manager.config.diagnosticRingEnabled())";
        int g = before.lastIndexOf(guard);
        assertTrue("注册 LogsTool 之前要有受开关保护的容量配置: " + before, g >= 0);
        String call = before.substring(g + guard.length());
        assertTrue(before, call.matches(
                "(com\\.minion\\.core\\.diagnostics\\.)?DiagnosticRingBuffer\\.configure\\(manager\\.config\\.diagnosticRingCapacity\\(\\)\\);.*"));
        assertEquals(1, count(src, "DiagnosticRingBuffer.configure("));
    }

    @Test public void toolExecutorRecordsThroughOneGuardedLineBesideTheDiagnosticLogCall() throws Exception {
        String src = source("core", "agent", "ToolExecutor.java");
        int hook = src.indexOf("DiagnosticRingBuffer.global().record(");
        assertTrue("ToolExecutor 里要有采集挂点", hook >= 0);
        int lineStart = src.lastIndexOf('\n', hook) + 1, lineEnd = src.indexOf('\n', hook);
        String line = src.substring(lineStart, lineEnd);
        String previous = src.substring(src.lastIndexOf('\n', lineStart - 2) + 1, lineStart).trim();
        // 紧跟在 DiagnosticLog.tool(...) 之后：同一次工具执行的同一段收尾
        assertEquals("DiagnosticLog.tool(call.name, elapsedMs(started), result.ok, result.output);", previous);
        // 整句只有一行：开关判断在前（关着时短路，不会去碰缓冲），传的只有工具名、耗时、成败、结果 JSON、会话号
        assertEquals("if(agentLoop.confirmGate!=null&&agentLoop.confirmGate.config()!=null"
                        + "&&agentLoop.confirmGate.config().diagnosticRingEnabled())"
                        + "com.minion.core.diagnostics.DiagnosticRingBuffer.global()"
                        + ".record(call.name,elapsedMs(started),result.ok,result.output,agentLoop.session.id);",
                line.replaceAll("\\s+", ""));
        // 整个文件只有这一处碰 ring
        assertEquals(1, count(src, "DiagnosticRingBuffer"));
    }

    @Test public void localMetricsOnlyAddsTheRingWhenAskedAndNeverReadsTheSwitchItself() throws Exception {
        DiagnosticRingBuffer.global().record("RingProbe", 3, true, "{}", "s");
        JsonObject recorded = DiagnosticRingBuffer.global().snapshotJson();
        assertEquals(1, recorded.get("size").getAsInt());
        Path legacy = tmp.newFolder("m-legacy").toPath().resolve("c.json");
        Path plain = tmp.newFolder("m-plain").toPath().resolve("a.json");
        Path flagged = tmp.newFolder("m-flag").toPath().resolve("b.json");
        assertSame(legacy, LocalMetrics.exportTo(legacy));
        assertSame(plain, LocalMetrics.exportTo(plain, false));
        assertSame(flagged, LocalMetrics.exportTo(flagged, true));
        assertFalse(read(legacy).contains("toolRing"));
        assertFalse(read(plain).contains("toolRing"));
        // 老入口与 includeToolRing=false 写出的内容一致（时间戳除外）
        assertEquals(withoutTimestamp(read(legacy)), withoutTimestamp(read(plain)));
        assertEquals(recorded, JsonParser.parseString(read(flagged)).getAsJsonObject().get("toolRing"));

        String src = source("core", "diagnostics", "LocalMetrics.java");
        assertTrue("老入口原样委托", src.contains("return exportTo(target, false);"));
        assertFalse("LocalMetrics 自己不读配置", src.contains("diagnosticRingEnabled"));
        int ring = src.indexOf("report.add(\"toolRing\", DiagnosticRingBuffer.global().snapshotJson());");
        assertTrue("includeToolRing 为 true 时加上 toolRing", ring >= 0);
        assertTrue("加在序列化和脱敏之前", src.indexOf("new GsonBuilder().setPrettyPrinting().create().toJson(report)") > ring);
        assertTrue(src.indexOf("SecretRedactor.redact(json)") > ring);
    }

    // ==================== 夹具 ====================

    private static final class RecordingUi implements AgentUi {
        @Override public void onWarning(String message) { }
    }

    /** 照 DeliverableManifestTest 的搭法：临时工作区、loop 自己的 Config（ConfirmGate 持有同一份）、真实 AgentLoop。 */
    private static final class Rig {
        final FakeLlmClient llm = new FakeLlmClient();
        final ToolRegistry registry = new ToolRegistry();
        final AgentLoop loop;
        Rig(Path root, String switchValue) {
            Workspace ws = new Workspace(root.toString());
            Config cfg = Config.load(root.resolve("cfg"));
            if (switchValue != null) cfg.set(ON, switchValue);
            ConfirmGate gate = new ConfirmGate(cfg, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
            loop = new AgentLoop(llm, registry, new SystemPromptBuilder(null), gate, new RecordingUi(), null, ws,
                    Session.create(ws.workDir(), "fake"));
            loop.roundLimit = 10;
        }
    }

    private Rig newRig(String folder, String switchValue) throws Exception {
        Rig rig = new Rig(tmp.newFolder(folder).toPath(), switchValue);
        loops.add(rig.loop);
        return rig;
    }

    /** 一个真实回合：模型在同一批里调两个工具（一个成功、一个失败带 errorCode），再回一句话。
     *  成功的排在前面：主循环里同一批前面的工具失败后，后面的不再执行。 */
    private static void runProbeTurn(Rig rig) {
        rig.registry.register(probeTool(PROBE, false));
        rig.registry.register(probeTool(PROBE_OK, true));
        rig.llm.addTurnWithTools(Arrays.asList(probeCall("call-ok", PROBE_OK), probeCall("call-fail", PROBE)), null);
        rig.llm.addTurn("查完了。");
        rig.llm.stopStatuses.add("completed");
        rig.loop.runUserTurn("查一下那个目标");
    }

    private static Tool probeTool(final String name, final boolean ok) {
        return new Tool() {
            @Override public String name() { return name; }
            @Override public String description() { return "测试用：返回一份带 errorCode 的工具结果"; }
            @Override public JsonObject schema() {
                return SchemaGenerator.objectSchema("带回执的测试工具", new String[0], new String[0]);
            }
            @Override public ToolResult execute(JsonObject args) {
                JsonObject o = new JsonObject();
                if (!ok) o.addProperty("errorCode", "ambiguousTarget");
                o.addProperty("message", BODY_SECRET);
                return ok ? ToolResult.success(o.toString()) : ToolResult.error(o.toString());
            }
            @Override public boolean isReadOnly(JsonObject args) { return true; }
            @Override public boolean isDestructive(JsonObject args) { return false; }
        };
    }

    private static ToolCall probeCall(String id, String tool) {
        ToolCall call = new ToolCall();
        call.id = id;
        call.name = tool;
        call.arguments = "{}";
        return call;
    }

    // ==================== 辅助 ====================

    private static JsonObject action(String action, String path) {
        JsonObject args = new JsonObject();
        args.addProperty("action", action);
        if (path != null) args.addProperty("path", path);
        return args;
    }

    private static void assertNothingRecorded() {
        assertEquals(0, DiagnosticRingBuffer.global().size());
        assertEquals(0, DiagnosticRingBuffer.global().droppedCount());
        assertEquals("[]", DiagnosticRingBuffer.global().snapshotJson().get("events").toString());
        assertEquals(256, DiagnosticRingBuffer.global().capacity());
    }

    private static void assertMetadata(JsonObject event, String tool, boolean ok, String errCode, String session,
                                       long from, long to) {
        assertEquals(EVENT_KEYS, new ArrayList<String>(event.keySet()));
        assertEquals(tool, event.get("tool").getAsString());
        assertEquals(ok, event.get("ok").getAsBoolean());
        assertEquals("errCode", errCode, event.get("errCode").getAsString());
        assertEquals("session", session, event.get("session").getAsString());
        assertTrue("耗时记的是非负毫秒: " + event.get("ms"), event.get("ms").getAsJsonPrimitive().isNumber());
        assertTrue(event.get("ms").getAsLong() >= 0);
        assertTrue("时间戳落在这一回合里", event.get("at").getAsLong() >= from && event.get("at").getAsLong() <= to);
    }

    private static boolean loopSaw(AgentLoop loop, String tool) {
        for (Message m : loop.session.messages)
            if (m.role == Message.Role.TOOL && tool.equals(m.name)) return true;
        return false;
    }

    /** 失败时看得见：历史里每条工具消息的名字和正文开头 */
    private static List<String> toolMessages(AgentLoop loop) {
        List<String> out = new ArrayList<String>();
        for (Message m : loop.session.messages)
            if (m.role == Message.Role.TOOL) out.add(m.name + " => " + m.content);
        return out;
    }

    private static List<JsonObject> eventsOf(JsonObject snapshot) {
        List<JsonObject> out = new ArrayList<JsonObject>();
        for (JsonElement e : snapshot.getAsJsonArray("events")) out.add(e.getAsJsonObject());
        return out;
    }

    private static List<JsonObject> toolEvents(List<JsonObject> events, String tool) {
        List<JsonObject> out = new ArrayList<JsonObject>();
        for (JsonObject event : events) if (tool.equals(event.get("tool").getAsString())) out.add(event);
        return out;
    }

    private static String withoutTimestamp(String json) {
        return json.replaceAll("\"generated_at_ms\"\\s*:\\s*\\d+", "\"generated_at_ms\":<ts>");
    }

    private static int count(String text, String needle) {
        int n = 0;
        for (int at = text.indexOf(needle); at >= 0; at = text.indexOf(needle, at + needle.length())) n++;
        return n;
    }

    private static String read(Path file) throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    /** 照 BrowserMirrorByteBudgetTest 的写法：从仓库根读生产源码；不在仓库里跑时这一项跳过 */
    private static String source(String... path) throws IOException {
        String basedir = System.getProperty("basedir");
        Path root = Paths.get(basedir != null && !basedir.trim().isEmpty() ? basedir.trim() : System.getProperty("user.dir", "."));
        Path file = root.resolve(Paths.get("src", "main", "java", "com", "minion"));
        for (String part : path) file = file.resolve(part);
        Assume.assumeTrue("不在仓库里跑（找不到 " + file + "），这一项跳过", Files.isRegularFile(file));
        return read(file);
    }

    private static String sha8(String text) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        for (byte b : digest) sb.append(String.format("%02x", b & 0xFF));
        return sb.toString().substring(0, 8);
    }
}
