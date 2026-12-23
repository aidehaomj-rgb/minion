package com.minion.core.tools.computeruse;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.minion.core.tools.SchemaGenerator;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolArguments;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.system.SleepInhibitor;

import java.util.Map;
import java.util.function.LongPredicate;

/** 桌面短批次：只编排现有工具，整批确认、逐步审计，失败/不确定/中断即停。 */
public final class ComputerBatch implements Tool {
    interface BackgroundSettler { boolean settle(long hwnd, long timeoutMs); }
    static final long DEFAULT_BACKGROUND_SETTLE_MS = 1000;
    private final Map<String, Tool> tools;
    private final ComputerUseSession session;
    private final LongPredicate settler;
    private final BackgroundSettler backgroundSettler;
    private final long settleTimeoutMs;
    private final long backgroundSettleMs;
    private volatile com.minion.core.tools.computeruse.ComputerUseConfig closedLoopConfig = new com.minion.core.tools.computeruse.ComputerUseConfig();
    private volatile java.util.function.Consumer<com.minion.core.action.ActionEvent> actionEventListener;
    private volatile long taskRevision;
    public void setClosedLoopConfig(com.minion.core.tools.computeruse.ComputerUseConfig config) {
        if (config != null) this.closedLoopConfig = config;
    }
    /**
     * 可选 ActionEvent 监听器（默认 null = no-op）。当前供测试与后续显式装配使用，生产默认未挂 listener：
     * 生产 ToolExecutor 的写动作账本已由 RecoverySupport 维护，再挂 listener 写同一账本会产生两套状态机重复记账。
     * setTaskRevision 只在挂了 listener 时随事件带出，生产未挂 listener 时保持默认 0 不影响账本。
     */
    public void setActionEventListener(java.util.function.Consumer<com.minion.core.action.ActionEvent> listener) { this.actionEventListener = listener; }
    /** 当前供测试与后续显式装配使用，生产默认未挂 listener 时未接线（见 setActionEventListener 注释）。 */
    public void setTaskRevision(long revision) { this.taskRevision = revision; }
    private volatile com.minion.core.agent.ActionLedger actionLedger;
    private volatile String ledgerSessionId = "computer-batch";
    private volatile java.util.function.Supplier<Boolean> extendedSchemaSupplier;

    /** 绑定 P0 动作账本（写步骤沿用公开 API 记 actionId / 状态）；不改外层模型调用的账本路径 */
    public void bindActionLedger(com.minion.core.agent.ActionLedger ledger, String sessionId, long taskRevision) {
        this.actionLedger = ledger;
        if (sessionId != null && !sessionId.trim().isEmpty()) this.ledgerSessionId = sessionId;
        this.taskRevision = taskRevision;
    }

    public void setExtendedSchemaEnabled(java.util.function.Supplier<Boolean> supplier) { this.extendedSchemaSupplier = supplier; }

    private boolean extendedSchemaEnabled() {
        try {
            if (extendedSchemaSupplier != null && Boolean.TRUE.equals(extendedSchemaSupplier.get())) return true;
        } catch (RuntimeException ignored) { }
        return com.minion.core.p2.BatchStepSupport.systemExtendedEnabled();
    }

    public ComputerBatch(Map<String, Tool> tools, ComputerUseSession session) {
        this(tools, session, ActionSettler.desktop()::settle, ComputerBatch::defaultBackgroundSettle, 1500,
                DEFAULT_BACKGROUND_SETTLE_MS);
    }
    public ComputerBatch(Map<String, Tool> tools, ComputerUseSession session, LongPredicate settler, long settleTimeoutMs) {
        this(tools, session, settler, ComputerBatch::defaultBackgroundSettle, settleTimeoutMs,
                Math.min(DEFAULT_BACKGROUND_SETTLE_MS, Math.max(1, settleTimeoutMs)));
    }
    ComputerBatch(Map<String, Tool> tools, ComputerUseSession session, LongPredicate settler,
                  BackgroundSettler backgroundSettler, long settleTimeoutMs, long backgroundSettleMs) {
        this.tools = tools; this.session = session; this.settler = settler;
        this.backgroundSettler = backgroundSettler == null ? ComputerBatch::defaultBackgroundSettle : backgroundSettler;
        this.settleTimeoutMs = settleTimeoutMs;
        this.backgroundSettleMs = Math.max(1, Math.min(backgroundSettleMs, 10000));
    }

    private static boolean defaultBackgroundSettle(long hwnd, long timeoutMs) {
        if (hwnd <= 0) return false;
        return ActionSettler.background(hwnd).settle(timeoutMs);
    }

    @Override public String name() { return "ComputerBatch"; }
    @Override public String description() {
        return "桌面短批次（1–20 步）。steps 每项为 {tool:Mouse/Keyboard/Window/Screen,args:{...}}；"
                + "整批按步骤风险确认，复用各工具观察校验和审计，逐步等待桌面静置；首个失败、静置超时、人工接管或中断即停，后续 not_executed。"
                + "坐标用 observationId，$latestObservation/$latestInput 引用执行器当前目标；同前台且 10 秒内的批次观察可复用，切窗、超时或批次结束即失效。"
                + "后台静默步骤（Window 动作带 background=true）按目标窗口有效 / 未假死 / 未最小化做有界短等待，不走前台静默采样。"
                + "returnState=tree：批次停下来之后自动取一次当前前台窗口的 ui_tree，结果放在 state 里带回（returnState=screenshot 取全屏截图，图片一并带回），"
                + "returnState=diff 走最新 ui_tree diff 协议只带回增量；"
                + "省掉每批之后单独再观察一轮；可选 returnHwnd 指定 returnState=tree/diff 的目标窗口；不带或 none 不取（保持既有兼容默认），用户中断的那一批不取。取回的观察照常带 observationId，可以直接接着用。";
    }
    @Override public JsonObject schema() {
        JsonObject out = SchemaGenerator.objectSchema("桌面批处理执行", new String[]{"steps", "returnState", "returnHwnd"}, new String[]{"steps"});
        JsonObject step = new JsonObject(); step.addProperty("type", "object");
        out.getAsJsonObject("properties").getAsJsonObject("steps").add("items", step);
        JsonObject state = new JsonObject(); state.addProperty("type", "string");
        state.addProperty("description", "none（默认，不取，兼容既有语义）| tree（批次结束后取当前前台窗口的 ui_tree）| diff（批次结束后取最新 ui_tree diff 增量）| screenshot（取全屏截图）");
        out.getAsJsonObject("properties").add("returnState", state);
        JsonObject returnHwnd = new JsonObject(); returnHwnd.addProperty("type", "string");
        returnHwnd.addProperty("description", "可选：returnState=tree 时指定目标窗口句柄（十进制或 0x 十六进制），不传就是当前前台窗口");
        out.getAsJsonObject("properties").add("returnHwnd", returnHwnd);
        return out;
    }
    @Override public boolean isReadOnly(JsonObject args) {
        JsonArray steps = steps(args);
        if (steps == null) return false;
        for (JsonElement element : steps) {
            ToolCall call = call(element);
            if (call.tool == null || !call.tool.isReadOnly(call.args)) return false;
        }
        return true;
    }
    @Override public boolean isHighRisk(JsonObject args) {
        JsonArray steps = steps(args);
        if (steps == null) return true;
        for (JsonElement element : steps) {
            ToolCall call = call(element);
            if (call.tool == null || call.tool.isHighRisk(call.args)) return true;
        }
        return false;
    }
    @Override public String riskDetail(JsonObject args) {
        JsonArray steps = steps(args);
        if (steps == null) return "桌面批次参数不完整";
        StringBuilder out = new StringBuilder("按顺序执行桌面批次：");
        for (JsonElement element : steps) {
            ToolCall call = call(element);
            out.append(call.tool == null ? "未知工具" : call.tool.name()).append(' ')
                    .append(ToolArguments.text(call.args, "action", "")).append("；");
        }
        return out.toString();
    }

    @Override public ToolResult execute(JsonObject args) {
        JsonArray steps = steps(args);
        if (steps == null || steps.size() < 1 || steps.size() > 20)
            return ToolResult.errorWithoutSideEffects("ComputerBatch 需要 1–20 个 steps");
        String kind = stateKind(args);
        if (kind == null) return ToolResult.errorWithoutSideEffects("returnState 只能是 none / tree / diff / screenshot");
        if (args != null && args.has("returnHwnd")) {
            JsonElement rawHandle = args.get("returnHwnd");
            if (rawHandle != null && !rawHandle.isJsonNull() && !rawHandle.isJsonPrimitive())
                return ToolResult.errorWithoutSideEffects("returnHwnd 必须是窗口句柄字符串（十进制或 0x 十六进制），不接受数组 / 对象");
        }
        boolean usesWindow = "tree".equals(kind) || "diff".equals(kind);
        if (!kind.isEmpty() && tools.get(usesWindow ? "Window" : "Screen") == null)
            return ToolResult.errorWithoutSideEffects("returnState=" + kind + "：这一组桌面工具里没有 " + (usesWindow ? "Window" : "Screen") + "，带不回最新界面");
        boolean ext = extendedSchemaEnabled();
        if (!ext) {
            for (JsonElement el : steps) {
                JsonObject s = el != null && el.isJsonObject() ? el.getAsJsonObject() : null;
                if (com.minion.core.p2.BatchStepSupport.hasExtField(s)
                        || com.minion.core.p2.BatchStepSupport.containsStepRefs(s == null ? null : s.get("args")))
                    return preflightFailure("BATCH_EXTENSION_DISABLED",
                            "步骤含 id/expect/onError 或 ${step.*} 扩展字段，但 tools.batch.extendedSchema.enabled=false 未启用，本批次一步未执行", steps.size());
            }
        }
        ToolCall[] calls = new ToolCall[steps.size()];
        for (int i = 0; i < calls.length; i++) {
            calls[i] = call(steps.get(i));
            if (calls[i].tool == null) return ToolResult.errorWithoutSideEffects("第 " + (i + 1) + " 步无效：" + calls[i].problem);
        }
        Map<String, Integer> stepOrder = new java.util.HashMap<String, Integer>();
        if (ext) {
            try {
                stepOrder = com.minion.core.p2.BatchStepSupport.validateStepMeta(steps, false);
                for (int i = 0; i < steps.size(); i++) {
                    JsonObject s = steps.get(i).getAsJsonObject();
                    com.minion.core.p2.BatchReferenceResolver.validateReferences(s.get("args"), stepOrder, i);
                    JsonObject problem = probeToolProblem(s);
                    if (problem != null) return preflightFailure("BATCH_SCHEMA_INVALID",
                            problem.get("error").getAsString(), steps.size());
                }
            } catch (com.minion.core.p2.BatchStepException se) {
                return preflightFailure(se.code, se.getMessage(), steps.size());
            }
        }
        SleepInhibitor.Lease sleepLease = SleepInhibitor.shared().lease();
        try {
        JsonArray done = new JsonArray();
        String status = "completed";
        boolean loopClosed = closedLoopConfig.closedLoopDiagnostics;
        long boundHwnd = loopClosed ? batchBoundHwnd(args, calls) : 0;
        String boundObservation = loopClosed ? ToolArguments.text(args, "observationId", "").trim() : "";
        boolean recordMeta = ext;
        com.minion.core.p2.BatchStepLedger ledgerBridge = new com.minion.core.p2.BatchStepLedger(
                com.minion.core.p2.BatchStepSupport.dynamicScope(actionLedger, ledgerSessionId, taskRevision), recordMeta);
        String[] actionIds = new String[calls.length];
        for (int i = 0; i < calls.length; i++)
            actionIds[i] = recordMeta ? ledgerBridge.actionId(i, com.minion.core.p2.BatchStepSupport.stepId(steps.get(i).getAsJsonObject(), false)) : null;
        Map<String, JsonObject> stepResults = new java.util.HashMap<String, JsonObject>();
        boolean degradedAfterFailure = false;
        session.beginBatch();
        try {
            for (int i = 0; i < calls.length; i++) {
                ToolCall call = calls[i];
                JsonObject rawStep = steps.get(i).getAsJsonObject();
                String onError = ext ? com.minion.core.p2.BatchStepSupport.onError(rawStep) : "stop";
                boolean stepReadOnly = safeToolReadOnly(call.tool, call.args);
                String blocked = session.automationProblem();
                if (session.cancelGate().isCancelled()) {
                    String why = session.cancelGate().rejectionReason();
                    rowCancelNotSent(done, i, calls, why);
                    status = "cancelled";
                    emitBatchEvent(i, call, com.minion.core.action.ActionStatus.NOT_SENT, "not_sent", why, "CANCELLED");
                    notExecutedExt(done, i + 1, calls, why, recordMeta, actionIds, ledgerBridge); break;
                }
                if (blocked != null || Thread.currentThread().isInterrupted()) {
                    status = blocked == null ? "cancelled" : "waiting_user";
                    notExecutedExt(done, i, calls, blocked == null ? "用户中断" : blocked, recordMeta, actionIds, ledgerBridge); break;
                }
                JsonObject row = new JsonObject(); row.addProperty("step", i + 1); row.addProperty("tool", call.tool.name());
                if (degradedAfterFailure && !stepReadOnly) {
                    row.addProperty("status", "not_executed"); row.addProperty("ok", false);
                    row.addProperty("reason", "前一步失败（onError=continue_readonly），后续非幂等/写步骤跳过");
                    row.addProperty("output", row.get("reason").getAsString());
                    ledgerBridge.markNotSent(actionIds[i], call.tool.name(), call.args, "onError=continue_readonly 跳过写步骤", true);
                    if (recordMeta) addMeta(row, actionIds[i], "not_sent", "SKIPPED_AFTER_ERROR", "");
                    done.add(row);
                    continue;
                }
                if (ext) {
                    try {
                        JsonObject boundArgs = com.minion.core.p2.BatchReferenceResolver.bindArgs(call.args, stepResults, stepOrder, i);
                        call = new ToolCall(call.tool, boundArgs);
                    } catch (com.minion.core.p2.BatchStepException refErr) {
                        row.addProperty("status", "failed"); row.addProperty("ok", false); row.addProperty("noSideEffect", true);
                        row.addProperty("output", refErr.getMessage()); row.addProperty("failureClass", refErr.code);
                        if (recordMeta) addMeta(row, actionIds[i], "not_sent", refErr.code, "");
                        done.add(row);
                        ledgerBridge.markNotSent(actionIds[i], call.tool.name(), call.args, refErr.getMessage(), !stepReadOnly);
                        status = "failed"; notExecutedExt(done, i + 1, calls, "步骤引用代入失败", recordMeta, actionIds, ledgerBridge); break;
                    }
                }
                String dynamicProblem = resolveDynamic(call.args);
                if (dynamicProblem != null) {
                    row.addProperty("status", "failed"); row.addProperty("ok", false); row.addProperty("output", dynamicProblem); done.add(row);
                    status = "failed"; notExecutedExt(done, i + 1, calls, "动态观察不可用", recordMeta, actionIds, ledgerBridge); break;
                }
                if (loopClosed && !stepReadOnly) {
                    String bindProblem = batchBindingProblem(call, boundHwnd, boundObservation);
                    if (bindProblem != null) {
                        row.addProperty("status", "failed"); row.addProperty("ok", false); row.addProperty("noSideEffect", true);
                        row.addProperty("integrity", "BATCH_BINDING_REJECTED");
                        row.addProperty("output", bindProblem); done.add(row);
                        emitBatchEvent(i, call, com.minion.core.action.ActionStatus.NOT_SENT, "not_sent", bindProblem, "BATCH_BINDING_REJECTED");
                        if (recordMeta) addMeta(row, actionIds[i], "not_sent", "BATCH_BINDING_REJECTED", "");
                        status = "failed"; notExecutedExt(done, i + 1, calls, "批次观察/窗口绑定校验未通过", recordMeta, actionIds, ledgerBridge); break;
                    }
                    if ("Window".equals(call.tool.name()) && call.args.has("ref")) {
                        if (!call.args.has("reobserve")) call.args.addProperty("reobserve", true);
                        if (boundHwnd > 0) call.args.addProperty("batchHwnd", Long.toString(boundHwnd));
                    }
                }
                try {
                    boolean background = backgroundStep(call);
                    long backgroundHwnd = background ? targetHandle(call.args) : 0;
                    if (!stepReadOnly) ledgerBridge.beforeWrite(actionIds[i], call.tool.name(), call.args);
                    ToolResult result = call.tool.execute(call.args);
                    row.addProperty("status", result.ok ? "executed" : "failed");
                    row.addProperty("ok", result.ok); row.addProperty("output", brief(result.output));
                    String integrity = integrityIn(result.output);
                    if (integrity != null) row.addProperty("integrity", integrity);
                    if (!result.ok) row.addProperty("noSideEffect", result.noSideEffect);
                    done.add(row);
                    if (!result.ok) {
                        ledgerBridge.afterResult(actionIds[i], result, true);
                        if (recordMeta) {
                            boolean staleOut = com.minion.core.p2.BatchExpectation.looksStale(result.output);
                            addMeta(row, actionIds[i],
                                    ledgerBridge.actionStatusWire(actionIds[i], result.noSideEffect ? "not_sent" : "unknown"),
                                    staleOut ? "STALE_OBSERVATION" : (result.noSideEffect ? "PRECHECK_REFUSED" : "ACTION_FAILED"),
                                    result.output);
                        }
                        if (ext && "continue_readonly".equals(onError)) { degradedAfterFailure = true; status = "failed"; continue; }
                        status = "failed"; notExecutedExt(done, i + 1, calls, "前一步失败", recordMeta, actionIds, ledgerBridge); break;
                    }
                    boolean settled = true;
                    if (!stepReadOnly) {
                        settled = background ? backgroundSettler.settle(backgroundHwnd, backgroundSettleMs)
                                : settler.test(settleTimeoutMs);
                    }
                    if (!settled) {
                        ledgerBridge.afterResult(actionIds[i], result, false);
                        session.markUncertain(call.tool.name() + ":" + ToolArguments.text(call.args, "action", ""));
                        row.addProperty("status", "uncertain"); row.addProperty("settled", false);
                        if (recordMeta) addMeta(row, actionIds[i], "unknown", "UNCERTAIN", result.output);
                        status = "uncertain"; notExecutedExt(done, i + 1, calls, "上一步静置未确认", recordMeta, actionIds, ledgerBridge); break;
                    }
                    row.addProperty("settled", true);
                    ledgerBridge.afterResult(actionIds[i], result, true);
                    String wire = ledgerBridge.actionStatusWire(actionIds[i], "observed");
                    String readbackSummary = result.output;
                    JsonObject probeJson = null;
                    JsonObject expect = ext && rawStep.has("expect") && !rawStep.get("expect").isJsonNull()
                            ? rawStep.getAsJsonObject("expect") : null;
                    if (expect != null) {
                        ToolResult probe = runProbe(expect);
                        if (probe != null) probeJson = com.minion.core.p2.BatchExpectation.parseObject(probe.output);
                        com.minion.core.p2.BatchExpectation.Result er = com.minion.core.p2.BatchExpectation.check(expect, result, probe);
                        readbackSummary = er.readbackSummary;
                        if (!er.ok) {
                            row.addProperty("status", "failed"); row.addProperty("ok", false);
                            row.addProperty("expectFailure", er.detail); row.addProperty("failureClass", er.failureClass);
                            if (recordMeta) addMeta(row, actionIds[i], wire, er.failureClass, er.readbackSummary);
                            if ("continue_readonly".equals(onError)) { degradedAfterFailure = true; status = "failed"; continue; }
                            status = "failed"; notExecutedExt(done, i + 1, calls, "读回断言未通过（" + er.failureClass + "）",
                                    recordMeta, actionIds, ledgerBridge); break;
                        }
                    }
                    if (recordMeta) addMeta(row, actionIds[i], wire, null, readbackSummary);
                    if (ext) rememberStep(stepResults, rawStep, result, probeJson, actionIds[i], wire, i);
                } catch (Exception problem) {
                    ledgerBridge.afterResult(actionIds[i], null, false);
                    row.addProperty("status", "failed"); row.addProperty("ok", false);
                    row.addProperty("output", brief(problem.getMessage() == null ? problem.toString() : problem.getMessage())); done.add(row);
                    if (recordMeta) addMeta(row, actionIds[i], "unknown", "EXECUTION_EXCEPTION", problem.getMessage());
                    status = "failed"; notExecutedExt(done, i + 1, calls, "前一步异常", recordMeta, actionIds, ledgerBridge); break;
                }
            }
        } finally { session.endBatch(); }
        JsonObject report = new JsonObject(); report.addProperty("status", status); report.add("steps", done);
        report.addProperty("hint", "可选顶层 hwnd 指定批次绑定窗口（显式顶层 observationId 绑定同一观察）；步骤 args.reobserve 默认 true 可显式 false 严格拒写");
        ToolResult state = trailingState(kind, status, args);
        if (state != null) {
            JsonObject carried = new JsonObject(); carried.addProperty("kind", kind); carried.addProperty("ok", state.ok);
            carried.addProperty("output", state.output); report.add("state", carried);
        }
        ToolResult out = "completed".equals(status) ? ToolResult.success(report.toString()) : ToolResult.error(report.toString());
        if (state != null && state.images != null) out.images = state.images;
        return out;
        } finally {
            sleepLease.close();
        }
    }

    /** returnState 的取值：不带 / none = ""（不取，保留既有兼容默认）；tree / diff / screenshot 原样；别的写法 = null（调用之前就拒绝） */
    static String stateKind(JsonObject args) {
        String raw = ToolArguments.text(args, "returnState", "").trim().toLowerCase(java.util.Locale.ROOT);
        if (raw.isEmpty() || "none".equals(raw)) return "";
        return "tree".equals(raw) || "diff".equals(raw) || "screenshot".equals(raw) ? raw : null;
    }

    /**
     * 批次停下来之后取一次最新界面（returnState）。批次里的观察在 endBatch 时已经作废，这一份是之后取的，照常可用。
     * 失败、静置超时、等人处理之后也取——这时正需要看一眼界面；用户中断的那一批不取（线程已经被要求停下了）。
     * 只读，走的是装配进来的那一个工具（生产环境带审计包装）。
     */
    private ToolResult trailingState(String kind, String status, JsonObject args) {
        if (kind.isEmpty() || "cancelled".equals(status)) return null;
        boolean usesWindow = "tree".equals(kind) || "diff".equals(kind);
        JsonObject call = new JsonObject(); call.addProperty("action", usesWindow ? "ui_tree" : "screenshot");
        if ("diff".equals(kind)) call.addProperty("diff", true);
        if (usesWindow) {
            String returnHwnd = ToolArguments.text(args, "returnHwnd", "").trim();
            if (!returnHwnd.isEmpty()) call.addProperty("hwnd", returnHwnd);
        }
        if ("diff".equals(kind) && args != null && args.has("background") && args.get("background").isJsonPrimitive())
            call.add("background", args.get("background"));
        try {
            return tools.get(usesWindow ? "Window" : "Screen").execute(call);
        } catch (Exception problem) {
            return ToolResult.error("取最新界面失败: " + (problem.getMessage() == null ? problem.toString() : problem.getMessage()));
        }
    }

    private ToolCall call(JsonElement element) {
        if (element == null || !element.isJsonObject()) return ToolCall.invalid("每一步必须是对象");
        JsonObject step = element.getAsJsonObject();
        String name = ToolArguments.text(step, "tool", "");
        if (!step.has("args") || !step.get("args").isJsonObject()) return ToolCall.invalid("缺少 args 对象");
        Tool tool = tools.get(name);
        if (tool == null || !("Mouse".equals(name) || "Keyboard".equals(name) || "Window".equals(name) || "Screen".equals(name)))
            return ToolCall.invalid("只允许已装配的 Mouse/Keyboard/Window/Screen");
        return new ToolCall(tool, step.getAsJsonObject("args").deepCopy());
    }

    /** 批次强绑定窗口只认调用方显式传的顶层 hwnd；未传时不拿首步观察推断单窗约束去误拦跨窗步骤（P2-5）。 */
    private long batchBoundHwnd(JsonObject args, ToolCall[] calls) {
        String raw = ToolArguments.text(args, "hwnd", "").trim();
        if (!raw.isEmpty()) {
            try { return raw.startsWith("0x") || raw.startsWith("0X") ? Long.parseUnsignedLong(raw.substring(2), 16) : Long.parseLong(raw); }
            catch (RuntimeException bad) { return -1; }
        }
        return 0;
    }

    private String batchBindingProblem(ToolCall call, long boundHwnd, String boundObservation) {
        if (boundHwnd < 0) return "批次 hwnd 参数非法，未执行";
        if ("Window".equals(call.tool.name())) {
            String stepHwndRaw = ToolArguments.text(call.args, "hwnd", "").trim();
            if (!stepHwndRaw.isEmpty() && boundHwnd > 0) {
                try {
                    long stepHwnd = stepHwndRaw.startsWith("0x") || stepHwndRaw.startsWith("0X")
                            ? Long.parseUnsignedLong(stepHwndRaw.substring(2), 16) : Long.parseLong(stepHwndRaw);
                    if (stepHwnd != boundHwnd) return "批次窗口绑定保护：步骤 hwnd=0x" + Long.toHexString(stepHwnd)
                            + " 与批次绑定 hwnd=0x" + Long.toHexString(boundHwnd) + " 不一致，未发出动作（NOT_SENT）";
                } catch (RuntimeException bad) { return "步骤 hwnd 非法，未执行"; }
            }
            String stepObsId = ToolArguments.text(call.args, "observationId", "").trim();
            if (!stepObsId.isEmpty()) {
                ComputerUseSession.Observation obs = session.observation(stepObsId);
                if (obs != null && obs.targetHandle > 0 && boundHwnd > 0 && obs.targetHandle != boundHwnd)
                    return "批次观察绑定保护：步骤 observationId 属于另一窗口（0x" + Long.toHexString(obs.targetHandle)
                            + " ≠ 0x" + Long.toHexString(boundHwnd) + "），未发出动作（NOT_SENT）";
                if (!boundObservation.isEmpty() && !boundObservation.equals(stepObsId) && call.args.has("ref"))
                    return "批次观察 ID 绑定校验失败：步骤 observationId 与批次绑定观察不一致（观察已过期或跨观察），未执行（NOT_SENT）";
            }
        }
        return null;
    }

    private void rowCancelNotSent(JsonArray done, int index, ToolCall[] calls, String why) {
        ToolCall c = calls[index];
        JsonObject row = new JsonObject();
        row.addProperty("step", index + 1); row.addProperty("tool", c.tool.name());
        row.addProperty("status", "failed"); row.addProperty("ok", false); row.addProperty("noSideEffect", true);
        row.addProperty("output", why); row.addProperty("integrity", "CANCELLED");
        done.add(row);
    }

    private void emitBatchEvent(int index, ToolCall call, com.minion.core.action.ActionStatus status, String readback, String reason, String integrity) {
        if (actionEventListener == null) return;
        try {
            actionEventListener.accept(com.minion.core.action.ActionEvent.builder("batch-" + index + "-" + System.nanoTime())
                    .taskRevision(taskRevision).toolName(call.tool.name()).target(ToolArguments.text(call.args, "action", ""))
                    .status(status).summary(reason)
                    .attribute("readback", readback).attribute("integrity", integrity)
                    .attribute("batchStep", Integer.toString(index + 1)).build());
        } catch (RuntimeException ignored) { }
    }

    private static String integrityIn(String output) {
        if (output == null) return null;
        int i = output.lastIndexOf("integrity=");
        if (i < 0) return null;
        String s = output.substring(i + 10);
        int end = 0;
        while (end < s.length() && (Character.isLetterOrDigit(s.charAt(end)) || s.charAt(end) == '_')) end++;
        return end > 0 ? s.substring(0, end) : null;
    }

    private String resolveDynamic(JsonObject args) {
        if (args.has("observationId") && "$latestObservation".equals(ToolArguments.text(args, "observationId", ""))) {
            String id = session.latestObservationId();
            if (id.isEmpty()) return "缺少执行器刚生成的观察；本步未执行";
            args.addProperty("observationId", id);
        }
        if (args.has("inputTargetId") && "$latestInput".equals(ToolArguments.text(args, "inputTargetId", ""))) {
            String id = session.currentInputTargetId();
            if (id.isEmpty()) return "缺少执行器刚生成的输入目标；本步未执行";
            args.addProperty("inputTargetId", id);
        }
        return null;
    }

    private static boolean backgroundStep(ToolCall call) {
        Boolean background = ComputerUseSession.backgroundFlag(call.args);
        return background != null && background;
    }

    /** 后台静默步骤的目标窗口句柄：从执行前的观察里取（执行成功后观察会被作废）。 */
    private long targetHandle(JsonObject args) {
        String observationId = ToolArguments.text(args, "observationId", "").trim();
        if (observationId.isEmpty()) return 0;
        ComputerUseSession.Observation observation = session.observation(observationId);
        return observation == null ? 0 : observation.targetHandle;
    }

    private static JsonArray steps(JsonObject args) {
        return args != null && args.has("steps") && args.get("steps").isJsonArray() ? args.getAsJsonArray("steps") : null;
    }
    private static void notExecuted(JsonArray done, int from, ToolCall[] calls, String reason) {
        for (int i = from; i < calls.length; i++) {
            JsonObject row = new JsonObject(); row.addProperty("step", i + 1); row.addProperty("tool", calls[i].tool.name());
            row.addProperty("status", "not_executed"); row.addProperty("reason", reason == null ? "" : brief(reason)); done.add(row);
        }
    }

    private static void notExecutedExt(JsonArray done, int from, ToolCall[] calls, String reason, boolean recordMeta,
                                      String[] actionIds, com.minion.core.p2.BatchStepLedger bridge) {
        notExecuted(done, from, calls, reason);
        if (!recordMeta) return;
        for (int i = from; i < calls.length && i < done.size(); i++) {
            JsonObject row = done.get(i).getAsJsonObject();
            boolean write = !safeToolReadOnly(calls[i].tool, calls[i].args);
            bridge.markNotSent(actionIds[i], calls[i].tool.name(), calls[i].args, reason, write);
            addMeta(row, actionIds[i], "not_sent", "NOT_SENT_AFTER_ABORT", "");
        }
    }

    private static void addMeta(JsonObject row, String actionId, String wire, String failureClass, String readback) {
        if (actionId != null) row.addProperty("actionId", actionId);
        row.addProperty("actionStatus", wire == null ? "unknown" : wire);
        row.addProperty("sendStatus", com.minion.core.p2.BatchStepLedger.sendStatusFromWire(wire));
        if (failureClass != null) row.addProperty("failureClass", failureClass);
        row.addProperty("readback", brief(readback == null ? "" : readback));
    }

    private static boolean safeToolReadOnly(Tool t, JsonObject args) {
        try { return t != null && t.isReadOnly(args); } catch (RuntimeException e) { return false; }
    }

    private JsonObject probeToolProblem(JsonObject step) {
        if (!step.has("expect") || step.get("expect").isJsonNull()) return null;
        JsonObject ex = step.getAsJsonObject("expect");
        if (!ex.has("readbackTool")) return null;
        String name = ex.get("readbackTool").getAsString();
        JsonObject args = ex.has("readbackArgs") && ex.get("readbackArgs").isJsonObject()
                ? ex.getAsJsonObject("readbackArgs") : new JsonObject();
        Tool rt = findToolIgnoreCase(name);
        if (rt == null || !safeToolReadOnly(rt, args)) {
            JsonObject p = new JsonObject();
            p.addProperty("error", "expect.readbackTool 必须是已装配且 isReadOnly=true 的只读工具（大小写不敏感），当前支持工具: "
                    + String.join(", ", tools.keySet()) + "；当前名称未通过: " + name);
            return p;
        }
        return null;
    }

    private Tool findToolIgnoreCase(String name) {
        if (name == null) return null;
        Tool exact = tools.get(name);
        if (exact != null) return exact;
        for (Map.Entry<String, Tool> e : tools.entrySet()) {
            if (name.equalsIgnoreCase(e.getKey()) || (e.getValue() != null && name.equalsIgnoreCase(e.getValue().name())))
                return e.getValue();
        }
        return null;
    }

    private ToolResult runProbe(JsonObject expect) {
        if (!expect.has("readbackTool")) return null;
        String name = expect.get("readbackTool").getAsString();
        Tool rt = findToolIgnoreCase(name);
        if (rt == null || !safeToolReadOnly(rt, expect.has("readbackArgs") ? expect.getAsJsonObject("readbackArgs") : new JsonObject()))
            return ToolResult.error("只读探针未通过 isReadOnly 复核，未调用: " + name + "（支持工具: " + String.join(", ", tools.keySet()) + "）");
        try {
            JsonObject ra = expect.has("readbackArgs") && expect.get("readbackArgs").isJsonObject()
                    ? expect.getAsJsonObject("readbackArgs").deepCopy() : new JsonObject();
            return rt.execute(ra);
        } catch (Exception e) {
            return ToolResult.error("只读探针异常: " + (e.getMessage() == null ? e.toString() : e.getMessage()));
        }
    }

    private static void rememberStep(Map<String, JsonObject> stepResults, JsonObject rawStep, ToolResult result,
                                     JsonObject probeJson, String actionId, String wire, int index) {
        JsonObject out = new JsonObject();
        JsonObject parsed = com.minion.core.p2.BatchExpectation.parseObject(result.output);
        if (parsed != null) for (Map.Entry<String, com.google.gson.JsonElement> e : parsed.entrySet()) out.add(e.getKey(), e.getValue());
        out.addProperty("result", result.output == null ? "" : result.output);
        out.addProperty("output", result.output == null ? "" : result.output);
        if (probeJson != null) for (Map.Entry<String, com.google.gson.JsonElement> e : probeJson.entrySet()) out.add(e.getKey(), e.getValue());
        out.addProperty("actionId", actionId);
        out.addProperty("status", "executed");
        out.addProperty("sendStatus", com.minion.core.p2.BatchStepLedger.sendStatusFromWire(wire));
        String id = com.minion.core.p2.BatchStepSupport.stepId(rawStep, false);
        if (!id.isEmpty()) stepResults.put(id, out);
    }

    private static ToolResult preflightFailure(String code, String message, int stepCount) {
        JsonObject report = new JsonObject();
        report.addProperty("status", "failed"); report.addProperty("ok", false); report.addProperty("noSideEffect", true);
        report.addProperty("failureClass", code); report.addProperty("error", message == null ? code : message);
        JsonArray arr = new JsonArray();
        for (int i = 0; i < stepCount; i++) {
            JsonObject r = new JsonObject();
            r.addProperty("step", i + 1); r.addProperty("status", "not_executed"); r.addProperty("ok", false);
            r.addProperty("actionStatus", "not_sent"); r.addProperty("sendStatus", "not_sent"); r.addProperty("failureClass", code);
            arr.add(r);
        }
        report.add("steps", arr);
        return ToolResult.errorWithoutSideEffects(report.toString());
    }
    private static String brief(String text) { return text == null ? "" : text.length() <= 4000 ? text : text.substring(0, 4000) + "…"; }

    private static final class ToolCall {
        final Tool tool; final JsonObject args; final String problem;
        ToolCall(Tool tool, JsonObject args) { this.tool = tool; this.args = args; this.problem = ""; }
        private ToolCall(String problem) { this.tool = null; this.args = new JsonObject(); this.problem = problem; }
        static ToolCall invalid(String problem) { return new ToolCall(problem); }
    }
}
