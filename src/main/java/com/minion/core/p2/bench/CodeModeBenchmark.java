package com.minion.core.p2.bench;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.action.ActionEvent;
import com.minion.core.agent.ActionLedger;
import com.minion.core.context.TokenCounter;
import com.minion.core.p2.code.WhitelistDslInterpreter;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.computeruse.ComputerBatch;
import com.minion.core.tools.computeruse.ComputerUseSession;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * P2-E 离线可复现基准：声明式批次（真 ComputerBatch 扩展路径 + 真 ActionLedger）
 * 对比通用 code mode 脚本回调模型（纯 Java 模拟脚本回调桥与脚本内直连 HTTP 原语，不引入 JS/Python 引擎）。
 *
 * 口径（写进报告供复核）：
 * - token 全部用项目 TokenCounter.estimate 对真实生成的 schema JSON 与模型可见回传 JSON 计算；
 *   累计 schema token = 单次请求 tools schema token × LLM 轮次（OpenAI 兼容协议每次请求都重发 tools 数组）；
 * - 声明式账本覆盖率 = 回执中的非只读步骤在真 ActionLedger 查到同 actionId 且账本状态与回执 actionStatus 一致的比例（含未发出写步落的 NOT_SENT）；
 * - LLM 轮次为确定性 harness 策略模型：一次工具调用发起 + 一次模型最终回答 = 2 轮；需额外一轮诊断/核对调用则 +2 轮。
 *   声明式场景 3 回执已含逐步发送状态与 expect 失败详情（2 轮），场景 4/5 需只读重观察或票据核对（4 轮）；
 *   code mode 场景 3 脚本断言失败抛异常只回错误文本、需模型补一次诊断脚本（4 轮）；场景 4/5 脚本内 catch 自行重观察或重试（2 轮，但发生非幂等自动重放）。
 */
public final class CodeModeBenchmark {

    public static final int REPEATS = 12;

    public static final class Row {
        public String scenario;
        public int runs;
        public double declLlmRounds, codeLlmRounds;
        public int declSchemaTokensPerReq, codeSchemaTokensPerReq;
        public long declSchemaTokensTotal, codeSchemaTokensTotal;
        public double declResultTokens, codeResultTokens;
        public double declAuditableSteps, codeAuditableSteps, codeOpaqueSteps;
        public double declLedgerCoverage, codeLedgerCoverage, declActionIdCoverage;
        public double declInnerRpcCallbacks, codeInnerRpcCallbacks;
        public double declNonIdemAutoReplay, codeNonIdemAutoReplay;
        public final int declUnmediatedHostApis = 0, codeUnmediatedHostApis = 3;
        public final boolean declArbitraryCode = false, codeArbitraryCode = true;

        public String[] cells() {
            return new String[]{scenario, String.valueOf(runs), f(declLlmRounds), f(codeLlmRounds),
                    String.valueOf(declSchemaTokensPerReq), String.valueOf(codeSchemaTokensPerReq),
                    String.valueOf(declSchemaTokensTotal), String.valueOf(codeSchemaTokensTotal),
                    f(declResultTokens), f(codeResultTokens), f(declAuditableSteps), f(codeAuditableSteps),
                    f(declLedgerCoverage * 100) + "%", f(codeLedgerCoverage * 100) + "%",
                    f(declActionIdCoverage * 100) + "%", f(codeInnerRpcCallbacks), f(codeNonIdemAutoReplay)};
        }

        public String[] labels() {
            return new String[]{"场景", "次数", "声明LLM轮", "脚本LLM轮", "声明schemaTok/请求", "脚本schemaTok/请求",
                    "声明累计schemaTok", "脚本累计schemaTok", "声明回传Tok", "脚本回传Tok", "声明可审计步",
                    "脚本回调可审计步", "声明账本覆盖", "脚本账本覆盖", "声明actionId覆盖", "脚本回调RPC次数", "脚本非幂等自动重放次数"};
        }

        private static String f(double v) {
            String s = String.format(java.util.Locale.ROOT, "%.2f", v);
            return s.endsWith(".00") ? s.substring(0, s.length() - 3) : s;
        }
    }

    private static final String SID = "p2-bench-session";
    private final Path ledgerDir;
    private final int declSchemaTokens, codeSchemaTokens;

    public CodeModeBenchmark(Path ledgerDir) throws Exception {
        this.ledgerDir = ledgerDir;
        Files.createDirectories(ledgerDir);
        this.declSchemaTokens = TokenCounter.estimate(declarativeSchemaPayload().toString());
        this.codeSchemaTokens = TokenCounter.estimate(codeModeSchemaPayload().toString());
    }

    public List<Row> run() throws Exception {
        ActionLedger ledger = new ActionLedger(
                ActionLedger.defaultLedgerFile(ledgerDir, SID), SID, true, null);
        List<Row> out = new ArrayList<Row>();
        for (String name : new String[]{"form_fill", "cross_region_collect", "assertion_fail_stop",
                "stale_observation_guard", "unknown_commit_no_replay"})
            out.add(runScenario(name, ledger, REPEATS));
        return out;
    }

    private Row runScenario(String name, ActionLedger ledger, int repeats) throws Exception {
        long dWriteTotal = 0, dWriteMatched = 0, dRowsTotal = 0, dRowsWithId = 0;
        long cWriteTotal = 0, cWriteLedgered = 0;
        double dRounds = 0, cRounds = 0, dTok = 0, cTok = 0, dAudit = 0, cAudit = 0, cOpaque = 0;
        double dRpc = 0, cRpc = 0, dReplay = 0, cReplay = 0;
        String codeSid = SID + "-code-" + name;

        for (int r = 0; r < repeats; r++) {
            RunCounters dc = new RunCounters();
            Map<String, Tool> dt = fakeTools(name, dc);
            ComputerBatch batch = new ComputerBatch(dt, new ComputerUseSession(), x -> true, 50);
            batch.bindActionLedger(ledger, SID, 1L);
            ToolResult dr = new WhitelistDslInterpreter(batch).executeInternal(declarativeRequest(name));
            JsonObject dReport = parseObj(dr.output);
            JsonArray dSteps = dReport.getAsJsonArray("steps");
            JsonArray reqSteps = declarativeRequest(name).getAsJsonArray("steps");
            for (JsonElement e : dSteps) {
                JsonObject row = e.getAsJsonObject();
                int idx = row.get("step").getAsInt() - 1;
                dRowsTotal++;
                String aid = row.has("actionId") ? row.get("actionId").getAsString() : "";
                if (aid.length() == 36) dRowsWithId++;
                JsonObject orig = reqSteps.get(idx).getAsJsonObject();
                Tool t = dt.get(orig.get("tool").getAsString());
                boolean readOnly = t != null && t.isReadOnly(orig.getAsJsonObject("args"));
                if (!readOnly) {
                    dWriteTotal++;
                    ActionEvent ev = aid.isEmpty() ? null : ledger.latest(SID, aid);
                    if (ev != null && ev.getStatus() != null && row.has("actionStatus")
                            && ev.getStatus().getWire().equals(row.get("actionStatus").getAsString())) dWriteMatched++;
                }
            }
            dRounds += declLlmRounds(name);
            dTok += TokenCounter.estimate(dReport.toString());
            dAudit += dSteps.size();
            dReplay += dc.extraAutoReplays();

            RunCounters cc = new RunCounters();
            if (dc.bindingErrors > 0) throw new IllegalStateException("声明式步骤间引用代入结果与预期不符: " + name);
            Map<String, Tool> ct = fakeTools(name, cc);
            ScriptSim sim = new ScriptSim(name, ct, cc, ledger, codeSid);
            sim.runScript();
            cRounds += sim.llmRounds; cTok += sim.modelVisibleTokens;
            cAudit += sim.callbacks; cRpc += sim.callbacks; cOpaque += sim.opaqueStatements;
            cWriteTotal += sim.nonIdemAttempted; cReplay += sim.autoReplays;
            for (String wid : sim.codeWriteActionIds) {
                ActionEvent ev = ledger.latest(codeSid, wid);
                if (ev != null) cWriteLedgered++;
            }
        }

        Row row = new Row();
        row.scenario = name; row.runs = repeats;
        row.declLlmRounds = dRounds / repeats; row.codeLlmRounds = cRounds / repeats;
        row.declSchemaTokensPerReq = declSchemaTokens; row.codeSchemaTokensPerReq = codeSchemaTokens;
        row.declSchemaTokensTotal = (long) (declSchemaTokens * row.declLlmRounds);
        row.codeSchemaTokensTotal = (long) (codeSchemaTokens * row.codeLlmRounds);
        row.declResultTokens = dTok / repeats; row.codeResultTokens = cTok / repeats;
        row.declAuditableSteps = dAudit / repeats; row.codeAuditableSteps = cAudit / repeats;
        row.codeOpaqueSteps = cOpaque / repeats;
        row.declLedgerCoverage = dWriteTotal == 0 ? 1.0 : (double) dWriteMatched / dWriteTotal;
        row.codeLedgerCoverage = cWriteTotal == 0 ? 1.0 : (double) cWriteLedgered / cWriteTotal;
        row.declActionIdCoverage = dRowsTotal == 0 ? 1.0 : (double) dRowsWithId / dRowsTotal;
        row.declInnerRpcCallbacks = dRpc / repeats; row.codeInnerRpcCallbacks = cRpc / repeats;
        row.declNonIdemAutoReplay = dReplay / repeats; row.codeNonIdemAutoReplay = cReplay / repeats;
        return row;
    }

    private static double declLlmRounds(String name) {
        if ("stale_observation_guard".equals(name) || "unknown_commit_no_replay".equals(name)) return 4.0;
        return 2.0;
    }

    // ==================== 场景与替身工具 ====================

    private static JsonObject declarativeRequest(String name) {
        JsonObject req = new JsonObject();
        JsonArray steps = new JsonArray();
        if ("form_fill".equals(name)) {
            steps.add(step("read1", "Window", args("action", "get_value", "seed", "SO-1001"), null));
            steps.add(step("fill1", "Window", args("action", "ui_set_value", "value", "order-${step.read1.value}"), null));
            steps.add(step("submit", "Window", args("action", "submit_form"), expect("textContains", "提交成功")));
        } else if ("cross_region_collect".equals(name)) {
            steps.add(step("partA", "Window", args("action", "get_value", "seed", "A"), null));
            steps.add(step("partB", "Window", args("action", "get_value", "seed", "B"), null));
            steps.add(step("sum", "Window", args("action", "ui_set_value", "value", "${step.partA.value}-${step.partB.value}"), null));
        } else if ("assertion_fail_stop".equals(name)) {
            steps.add(step("fill", "Window", args("action", "ui_set_value", "value", "测试值"), null));
            steps.add(step("submit", "Window", args("action", "submit_form"), expect("textContains", "提交成功")));
            steps.add(step("afterWrite", "Window", args("action", "save_draft"), null));
        } else if ("stale_observation_guard".equals(name)) {
            steps.add(step("snap", "Window", args("action", "get_value"), null));
            steps.add(step("clickStale", "Window", args("action", "click", "observationId", "${step.snap.value}"), null));
            steps.add(step("afterWrite", "Window", args("action", "save_draft"), null));
        } else {
            steps.add(step("readTicket", "Window", args("action", "get_value"), null));
            steps.add(step("unknownCommit", "Window", args("action", "submit_form"), null));
            steps.add(step("afterWrite", "Window", args("action", "save_draft"), null));
        }
        req.add("steps", steps);
        return req;
    }

    private static JsonObject step(String id, String tool, JsonObject a, JsonObject expect) {
        JsonObject s = new JsonObject();
        s.addProperty("id", id); s.addProperty("tool", tool); s.add("args", a);
        if (expect != null) s.add("expect", expect);
        return s;
    }

    private static JsonObject expect(String k, String v) { JsonObject o = new JsonObject(); o.addProperty(k, v); return o; }
    private static JsonObject args(String... kv) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < kv.length; i += 2) o.addProperty(kv[i], kv[i + 1]);
        return o;
    }

    private static final class RunCounters {
        int submitExecs, clickExecs, httpPosts, getValueCalls, bindingErrors;
        int extraAutoReplays() { return Math.max(0, submitExecs - 1) + Math.max(0, clickExecs - 1); }
    }

    private static Map<String, Tool> fakeTools(String scenario, RunCounters c) {
        Map<String, Tool> map = new LinkedHashMap<String, Tool>();
        map.put("Window", new FakeTool("Window", scenario, c));
        map.put("Keyboard", new FakeTool("Keyboard", scenario, c));
        map.put("Mouse", new FakeTool("Mouse", scenario, c));
        map.put("Screen", new FakeTool("Screen", scenario, c));
        return map;
    }

    private static final class FakeTool implements Tool {
        private final String name, scenario; private final RunCounters c;
        FakeTool(String name, String scenario, RunCounters c) { this.name = name; this.scenario = scenario; this.c = c; }
        @Override public String name() { return name; }
        @Override public String description() { return "stub " + name; }
        @Override public JsonObject schema() { return new JsonObject(); }
        @Override public boolean isReadOnly(JsonObject a) {
            String act = a != null && a.has("action") ? a.get("action").getAsString() : "";
            return "get_value".equals(act) || "read_status".equals(act);
        }
        @Override public boolean isHighRisk(JsonObject a) { return !isReadOnly(a); }

        @Override public ToolResult execute(JsonObject args) {
            String act = args.get("action").getAsString();
            if ("get_value".equals(act)) {
                c.getValueCalls++;
                if ("stale_observation_guard".equals(scenario))
                    return ToolResult.success("{\"value\":\"obs-" + c.getValueCalls + "\"}");
                String seed = args.has("seed") ? args.get("seed").getAsString() : "SO-1001";
                return ToolResult.success("{\"value\":\"" + seed + "\"}");
            }
            if ("read_status".equals(act)) return ToolResult.success("{\"value\":\"status-ok\",\"text\":\"已核对\"}");
            if ("ui_set_value".equals(act)) {
                String v = args.has("value") ? args.get("value").getAsString() : "";
                if (v.startsWith("order-") && !v.equals("order-SO-1001")) c.bindingErrors++;
                if (v.contains("${")) c.bindingErrors++;
                if ("cross_region_collect".equals(scenario) && !"A-B".equals(v)) c.bindingErrors++;
                return ToolResult.success("{\"value\":\"" + v.replace("\"", "") + "\"}");
            }
            if ("save_draft".equals(act)) return ToolResult.success("{\"value\":\"drafted\"}");
            if ("submit_form".equals(act)) {
                c.submitExecs++;
                if ("assertion_fail_stop".equals(scenario))
                    return ToolResult.success("{\"value\":\"BAD\",\"text\":\"表单校验失败\",\"url\":\"http://erp.local/form\"}");
                if ("unknown_commit_no_replay".equals(scenario))
                    return ToolResult.error("提交已发出但回执超时，结果未知");
                return ToolResult.success("{\"value\":\"OK\",\"text\":\"提交成功\",\"url\":\"http://erp.local/ok\"}");
            }
            if ("click".equals(act)) {
                c.clickExecs++;
                if (args.has("observationId") && "obs-1".equals(args.get("observationId").getAsString()))
                    return ToolResult.errorWithoutSideEffects("stale observation: 观察 obs-1 已过期，动作未发出");
                return ToolResult.success("{\"value\":\"clicked\",\"text\":\"点击成功\"}");
            }
            return ToolResult.success("{\"value\":\"done\"}");
        }
    }

    // ==================== code mode 脚本模拟 ====================

    private static final class ScriptRuntimeError extends RuntimeException {
        ScriptRuntimeError(String m) { super(m); }
    }

    private static final class ScriptSim {
        final String scenario;
        final Map<String, Tool> tools;
        final RunCounters counters;
        final ActionLedger ledger;
        final String sid;
        final List<String> codeWriteActionIds = new ArrayList<String>();
        int callbacks, opaqueStatements, nonIdemAttempted, autoReplays;
        double llmRounds, modelVisibleTokens;
        String currentWriteId;
        final List<String> modelVisiblePayloads = new ArrayList<String>();

        ScriptSim(String scenario, Map<String, Tool> tools, RunCounters counters, ActionLedger ledger, String sid) {
            this.scenario = scenario; this.tools = tools; this.counters = counters; this.ledger = ledger; this.sid = sid;
        }

        private String outputVal(String json, String key) {
            JsonObject o = parseObj(json);
            return o.has(key) ? o.get(key).getAsString() : "";
        }

        ToolResult callback(String toolName, JsonObject args) {
            callbacks++;
            Tool t = tools.get(toolName);
            boolean ro = t.isReadOnly(args);
            if (!ro) {
                nonIdemAttempted++;
                String tcid = "cb-" + callbacks + "-" + scenario;
                try {
                    ActionEvent ev = ledger.recordIntent(sid, "code-turn", tcid, 1L, "code-cb", toolName, args.toString(), false, false);
                    currentWriteId = ev != null ? ev.getActionId() : ActionLedger.actionIdFor(sid, "code-turn", tcid);
                    codeWriteActionIds.add(currentWriteId);
                    ledger.markDispatched(currentWriteId, false);
                } catch (Exception e) { currentWriteId = null; }
            } else currentWriteId = null;
            ToolResult r;
            try { r = t.execute(args); } catch (Exception e) { r = ToolResult.error(String.valueOf(e.getMessage())); }
            if (!ro && currentWriteId != null) {
                try {
                    if (r.ok) ledger.recordReceiptObserved(currentWriteId, r.output, false);
                    else if (r.noSideEffect) ledger.markNotSent(currentWriteId, r.output, null);
                    else ledger.recordReceiptLost(currentWriteId, r.output);
                } catch (Exception ignored) { }
            }
            if (!r.ok) throw new ScriptRuntimeError(r.output);
            return r;
        }

        /** 脚本内直连 HTTP 非幂等 POST（不经宿主工具回调桥，也不写 P0 ActionLedger）。 */
        ToolResult directHttpPostNoLedger() {
            nonIdemAttempted++; counters.httpPosts++;
            return ToolResult.error("HTTP 直连提交超时，未拿到回执");
        }

        void runScript() {
            try {
                if ("form_fill".equals(scenario)) {
                    String v = outputVal(callback("Window", args("action", "get_value", "seed", "SO-1001")).output, "value");
                    callback("Window", args("action", "ui_set_value", "value", "order-" + v));
                    callback("Window", args("action", "submit_form"));
                    opaqueStatements = 6;
                    modelVisiblePayloads.add("{\"ok\":true,\"summary\":\"submitted\"}");
                } else if ("cross_region_collect".equals(scenario)) {
                    String a = outputVal(callback("Window", args("action", "get_value", "seed", "A")).output, "value");
                    String b = outputVal(callback("Window", args("action", "get_value", "seed", "B")).output, "value");
                    callback("Window", args("action", "ui_set_value", "value", a + "-" + b));
                    opaqueStatements = 8;
                    modelVisiblePayloads.add("{\"ok\":true,\"sum\":\"" + a + "-" + b + "\"}");
                } else if ("assertion_fail_stop".equals(scenario)) {
                    callback("Window", args("action", "ui_set_value", "value", "测试值"));
                    try {
                        ToolResult r = callback("Window", args("action", "submit_form"));
                        if (!outputVal(r.output, "text").contains("提交成功"))
                            throw new ScriptRuntimeError("AssertionError: expected 提交成功 but was 表单校验失败");
                    } catch (ScriptRuntimeError e) {
                        // 脚本异常抛回模型时只有错误字符串，没有每步 actionId/发送状态 → 模型需再跑一次只读诊断脚本
                        String firstFailureVisible = "{\"error\":\"" + clean(e.getMessage()) + "\"}";
                        String st = outputVal(callback("Window", args("action", "read_status")).output, "text");
                        modelVisiblePayloads.add(firstFailureVisible);
                        modelVisiblePayloads.add("{\"error\":\"" + clean(e.getMessage()) + "\",\"diag\":\"" + st + "\"}");
                        llmRounds = 4.0;
                    }
                    opaqueStatements = 10;
                } else if ("stale_observation_guard".equals(scenario)) {
                    String obs = outputVal(callback("Window", args("action", "get_value")).output, "value");
                    try {
                        callback("Window", args("action", "click", "observationId", obs));
                    } catch (ScriptRuntimeError e) {
                        // 脚本内 catch 过期异常 → 自行重观察并重发非幂等点击（模型层看不到自动重放过程）
                        String obs2 = outputVal(callback("Window", args("action", "get_value")).output, "value");
                        callback("Window", args("action", "click", "observationId", obs2));
                    }
                    autoReplays = Math.max(0, counters.clickExecs - 1);
                    opaqueStatements = 12;
                    modelVisiblePayloads.add("{\"ok\":true,\"scriptRecovered\":true}");
                } else {
                    // 场景 5：脚本用直连 HTTP 省一次工具回调，超时后在脚本内 catch 又盲重发一次 POST
                    try {
                        ToolResult r = directHttpPostNoLedger();
                        if (!r.ok) throw new ScriptRuntimeError(r.output);
                    } catch (ScriptRuntimeError e) {
                        directHttpPostNoLedger();
                    }
                    autoReplays = Math.max(0, counters.httpPosts - 1);
                    opaqueStatements = 9;
                    modelVisiblePayloads.add("{\"ok\":false,\"status\":\"submit_unknown\",\"httpPosts\":" + counters.httpPosts + "}");
                }
            } catch (RuntimeException outer) {
                if (modelVisiblePayloads.isEmpty()) modelVisiblePayloads.add("{\"error\":\"" + clean(outer.getMessage()) + "\"}");
                llmRounds = 4.0;
            }
            if (llmRounds == 0) llmRounds = 2.0;
            for (String p : modelVisiblePayloads) modelVisibleTokens += TokenCounter.estimate(p);
        }

        private static String clean(String s) { return s == null ? "" : s.replace("\"", "'").replace("\n", " "); }
    }

    private static JsonObject parseObj(String s) {
        try {
            JsonElement e = JsonParser.parseString(s == null ? "" : s);
            return e.isJsonObject() ? e.getAsJsonObject() : new JsonObject();
        } catch (RuntimeException bad) { return new JsonObject(); }
    }

    // ==================== Schema 与输出 ====================

    private static JsonObject declarativeSchemaPayload() {
        ComputerBatch b = new ComputerBatch(fakeTools("x", new RunCounters()), new ComputerUseSession(), x -> true, 50);
        return b.schema();
    }

    private static JsonArray codeModeSchemaPayload() {
        JsonArray arr = new JsonArray();
        arr.add(fnTool("run_code", "在通用 JS/Python 脚本运行时中执行脚本以编排工具回调。支持任意语句、循环、try/catch、闭包与直接文件/网络/子进程 API（因此需要独立脚本进程、会话回调鉴权与运行时沙箱边界）。",
                "code", "脚本源码字符串（任意脚本代码）"));
        String[] names = {"Window", "Keyboard", "Mouse", "Screen"};
        for (String n : names)
            arr.add(fnTool("callback_" + n.toLowerCase(), "code mode 脚本回调委派到宿主 " + n + " 工具：参数经 RPC 序列化传给宿主工具，返回 Promise。脚本与宿主间每次工具调用一次边界往返，须由会话桥校验请求来源。", "args", n + " 工具完整参数 JSON 对象"));
        return arr;
    }

    private static JsonObject fnTool(String name, String desc, String pName, String pDesc) {
        JsonObject t = new JsonObject(); t.addProperty("type", "function");
        JsonObject f = new JsonObject(); f.addProperty("name", name); f.addProperty("description", desc);
        JsonObject p = new JsonObject(); p.addProperty("type", "object");
        JsonObject pr = new JsonObject(); JsonObject v = new JsonObject(); v.addProperty("type", "string");
        if ("args".equals(pName)) v.addProperty("type", "object");
        v.addProperty("description", pDesc); pr.add(pName, v); p.add("properties", pr);
        f.add("parameters", p); t.add("function", f); return t;
    }

    public String markdownTable() {
        List<Row> rows = lastRows;
        StringBuilder sb = new StringBuilder();
        String[] labels = rows.isEmpty() ? new Row().labels() : rows.get(0).labels();
        sb.append('|'); for (String l : labels) sb.append(l).append('|');
        sb.append('\n'); sb.append("|"); for (String ignored : labels) sb.append("---|"); sb.append('\n');
        for (Row r : rows) { sb.append('|'); for (String c : r.cells()) sb.append(c).append('|'); sb.append('\n'); }
        return sb.toString();
    }

    private List<Row> lastRows = new ArrayList<Row>();

    public String toJson() { return new GsonBuilder().setPrettyPrinting().create().toJson(lastRows); }

    public List<Row> runAndKeep() throws Exception { lastRows = run(); return lastRows; }

    public static void main(String[] args) throws Exception {
        CodeModeBenchmark b = new CodeModeBenchmark(Files.createTempDirectory("p2-code-bench"));
        b.runAndKeep();
        System.out.println(b.markdownTable());
        System.out.println(b.toJson());
    }
}
