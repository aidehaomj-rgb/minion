package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 流程的执行（内网浏览器方案 BR16，2026-12-16）：代入参数 → 一步一动，**每一步调的就是原来那几个浏览器工具**——回执、闩锁、站点策略、
 * 危险动作确认、审计、运行面板上的步骤，全是原有的那一套，这里没有另写一条执行路径；每一步执行之前还先过执行器给的门禁
 * （{@link BrowserFlowStepGate}：模型直接调这一步时要过的那一串，流程里一步不少）。
 *
 * <p>一步失败就停在那一步：报告里写清第几步、做了什么、报了什么，再截一张图；不重试、不跳过、不接着往下做。所有问题都写进报告
 * （{@code status=failed}），不往外抛。输出目录在工作区的 {@code browser-flows/<流程id>-<时间>/} 下（用到 {@code ${out}} 或失败截图时才建）。</p>
 */
final class BrowserFlowRunner {
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private final BrowserActionTool action;
    private final BrowserSiteStore sites;
    private final Workspace workspace;
    /** 这一轮的输出目录；用到时才建 */
    private Path out;
    /** 输出目录放在哪一层下面（默认 <工作区>/browser-flows）；批量作业换成它自己的那一层（内网浏览器方案 BR17） */
    private Path outParent;
    /** 一步怎么执行；默认直接调工具。批量作业换成「先过执行守卫的浏览器锁」（内网浏览器方案 BR17） */
    private StepCall stepCall;
    private volatile com.minion.core.agent.ActionLedger actionLedger;
    private volatile String ledgerSessionId;
    private volatile long ledgerTaskRevision = -1L;
    private volatile java.util.function.Supplier<Boolean> extendedSchemaSupplier;

    /**
     * 发第一条命令之前先把每一步静态预检一遍（2026-12-25 对标优化 P2-1）。缺省不开：直接建这个执行器的调用方（批量作业、测试）行为不变，
     * 由 batch / flow_run 两个入口按 browser.macroPrecheck 和 precheckAll 参数打开
     */
    private boolean precheck;
    BrowserFlowRunner precheck(boolean on) { this.precheck = on; return this; }

    /** 不该写进批里的动作：存档案 / 存流程要用户在确认卡上同意（quickNote 的免确认也只给对话里用），接管和恢复是停下来等人的事，批里再套一层批也不行 */
    private static final Set<String> NOT_IN_A_BATCH = new HashSet<String>(Arrays.asList(
            "site_save", "site_list", "site_get", "flow_save", "flow_list", "flow_get", "flow_run", "manual_takeover", "resume", "batch"));
    /** BrowserAction 这一步能写的动作（富表单动作另见 {@link BrowserSession#FORM_ACTIONS}）；不在这张表里的一律当写错了 */
    static final Set<String> KNOWN_ACTIONS = new HashSet<String>(Arrays.asList(
            "status", "ensure_login", "download_status", "download_wait", "tabs", "new_tab", "switch_tab", "close_tab",
            "dialog_accept", "dialog_dismiss", "network_idle", "xy_click", "xy_doubleclick", "xy_rightclick", "xy_drag", "xy_scroll",
            "download_setup", "upload", "paginate", "snapshot", "ax_snapshot", "ax_find", "ax_subtree", "page_text", "extract_content", "read_all",
            "wait_text", "wait_url", "scroll", "links", "click", "type", "select", "hover", "scroll_into_view",
            "wait", "wait_selector", "wait_gone", "text", "table", "table_export"));
    private static final Set<String> NAVIGATION = new HashSet<String>(Arrays.asList("open", "refresh", "back"));
    /** 必须指到具体元素的动作：selector 和 ref 至少要有一个（press_key 不带 selector 是发给当前焦点，不算） */
    private static final Set<String> NEEDS_TARGET = new HashSet<String>(Arrays.asList(
            "click", "type", "select", "hover", "scroll_into_view", "upload", "wait", "wait_selector", "wait_gone", "text", "table", "table_export",
            "select_option", "check", "uncheck", "clear"));

    /**
     * 静态预检：每一步的动作存不存在、是不是批里不该有的动作、该带 selector / ref 的带没带、写死的 selector 明显合不合法。
     * 只看参数，不碰浏览器；带 {@code ${}} 的值要跑的时候才代入，这里不判。返回「第几步（1 起）」「问题」的清单，空 = 都合规
     */
    static List<String[]> precheckProblems(BrowserFlow flow) {
        List<String[]> out = new ArrayList<String[]>();
        for (int i = 0; i < flow.steps.size(); i++) {
            JsonElement e = flow.steps.get(i);
            if (!e.isJsonObject()) continue;   // 形状不对的，BrowserFlow.problems 已经报过
            JsonObject step = e.getAsJsonObject();
            String tool = literal(step, "tool"), action = literal(step, "action");
            // Browser（导航）/ 截图 / 调试这几类由 BrowserFlow.problems 把关；不带 tool 的 open / refresh / back 也是 Browser 的
            if ((!tool.isEmpty() && !"BrowserAction".equals(tool)) || NAVIGATION.contains(action)) continue;
            if (action.isEmpty()) continue;
            String where = "第 " + (i + 1) + " 步";
            if (NOT_IN_A_BATCH.contains(action))
                out.add(new String[]{String.valueOf(i + 1), where + "的 action「" + action + "」不能写进批：存档案 / 存流程要用户在确认卡上同意，接管和恢复是停下来等人的事；留给对话里做"});
            else if (!KNOWN_ACTIONS.contains(action) && !BrowserSession.FORM_ACTIONS.contains(action))
                out.add(new String[]{String.valueOf(i + 1), where + "的 action「" + action + "」不存在（能写的动作见 BrowserAction(action=\"help\")）"});
            else {
                String selector = literal(step, "selector");
                if (NEEDS_TARGET.contains(action) && selector.isEmpty() && literal(step, "ref").isEmpty())
                    out.add(new String[]{String.valueOf(i + 1), where + "的 " + action + " 缺 selector（或者快照给的 ref）：没有目标，发出去也只会报错"});
                // 虚拟滚动采集（规格 35 A1）：同样是 paginate、同样按写动作对待，只是不点「下一页」，改滚 selector 指的容器，所以必须有 rowSelector
                else if ("paginate".equals(action) && flagOn(step, "virtualScroll") && !selector.isEmpty() && literal(step, "rowSelector").isEmpty())
                    out.add(new String[]{String.valueOf(i + 1), where + "的 paginate(virtualScroll) 缺 rowSelector：虚拟滚动按行采集，没有行选择器采不出记录"});
                else if (obviouslyInvalidSelector(selector))
                    out.add(new String[]{String.valueOf(i + 1), where + "的 selector「" + clip(selector) + "」不是合法的 CSS 选择器（括号 / 引号没闭合，或者组合符两边是空的）"});
            }
        }
        return out;
    }

    /**
     * 写死的 selector 一眼就不是合法 CSS 的样子：XPath、括号 / 中括号 / 引号没闭上、以组合符或逗号开头结尾、组合符 / 逗号两边有空的。
     * 只拦这些一眼错的，不做完整的 CSS 解析；带 {@code ${}} 的等代入后再说
     */
    static boolean obviouslyInvalidSelector(String selector) {
        String s = selector == null ? "" : selector.trim();
        if (s.isEmpty() || s.contains("${")) return false;
        if (s.startsWith("/") || s.startsWith("xpath:") || s.startsWith("xpath=")) return true;
        int round = 0, square = 0, curly = 0;
        char quote = 0;
        StringBuilder segment = new StringBuilder();
        List<String> parts = new ArrayList<String>();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (quote != 0) {
                if (c == quote) quote = 0;
                segment.append(c);
                continue;
            }
            if (c == '"' || c == '\'') { quote = c; segment.append(c); continue; }
            if (c == '(') round++; else if (c == ')') { if (--round < 0) return true; }
            else if (c == '[') square++; else if (c == ']') { if (--square < 0) return true; }
            else if (c == '{') curly++; else if (c == '}') { if (--curly < 0) return true; }
            if (round == 0 && square == 0 && curly == 0 && (c == ',' || c == '>' || c == '+' || c == '~')) {
                parts.add(segment.toString()); segment.setLength(0);
            } else segment.append(c);
        }
        if (round != 0 || square != 0 || curly != 0 || quote != 0) return true;
        parts.add(segment.toString());
        for (String part : parts) if (part.trim().isEmpty()) return true;
        return false;
    }

    /** P2 扩展字段开关（测试或批量运行注入；缺省读 BrowserActionTool 绑定或系统属性） */
    BrowserFlowRunner extendedSchema(java.util.function.Supplier<Boolean> supplier) {
        this.extendedSchemaSupplier = supplier; return this;
    }

    BrowserFlowRunner bindLedger(com.minion.core.agent.ActionLedger ledger, String sessionId, long taskRevision) {
        this.actionLedger = ledger; this.ledgerSessionId = sessionId; this.ledgerTaskRevision = taskRevision; return this;
    }

    private boolean extendedEnabled() {
        try {
            if (extendedSchemaSupplier != null) return Boolean.TRUE.equals(extendedSchemaSupplier.get());
            if (action != null && action.batchP2Extended() != null) return Boolean.TRUE.equals(action.batchP2Extended().get());
        } catch (RuntimeException ignored) { }
        return com.minion.core.p2.BatchStepSupport.systemExtendedEnabled();
    }

    private com.minion.core.agent.ActionLedger effectiveLedger() {
        return actionLedger != null ? actionLedger : (action != null ? action.batchP2Ledger() : null);
    }

    /** 一步怎么执行（流程里的每个步骤、失败之后的截图都走这里）；参数是过完门禁的 */
    interface StepCall {
        ToolResult call(Tool tool, JsonObject[] args) throws Exception;
    }

    BrowserFlowRunner(BrowserActionTool action, BrowserSiteStore sites, Workspace workspace) {
        this.action = action;
        this.sites = sites;
        this.workspace = workspace;
    }

    /** 换一种执行方式（批量作业：每一步先过执行守卫的浏览器锁，和别的会话排队） */
    BrowserFlowRunner steps(StepCall call) {
        this.stepCall = call;
        return this;
    }

    /** 输出目录改放在这个目录下面（批量作业：每一行的输出和失败截图都落在这一批自己的文件夹里） */
    BrowserFlowRunner outParent(Path parent) {
        this.outParent = parent;
        return this;
    }

    /** 跑一遍。flow 应当是存放处读出来的（已经规范化过）；rawInputs = 调用里带的 inputs（可以没有）。参数的问题都写进报告，不往外抛 */
    JsonObject run(BrowserFlow flow, JsonElement rawInputs) {
        JsonObject report = new JsonObject();
        report.addProperty("flow", flow.id);
        report.addProperty("name", flow.name);
        if (!flow.site.isEmpty()) report.addProperty("site", flow.site);
        JsonArray done = new JsonArray();
        report.add("steps", done);
        long started = System.currentTimeMillis();
        boolean ext = extendedEnabled();
        Map<String, Integer> stepOrder = new LinkedHashMap<String, Integer>();
        if (!ext) {
            for (JsonElement el : flow.steps) {
                if (!el.isJsonObject()) continue;
                JsonObject s = el.getAsJsonObject();
                if (com.minion.core.p2.BatchStepSupport.hasExtField(s) || com.minion.core.p2.BatchStepSupport.containsStepRefs(s)) {
                    report.addProperty("status", "failed"); report.addProperty("failureClass", "BATCH_EXTENSION_DISABLED");
                    report.addProperty("noSideEffect", true);
                    report.addProperty("error", "流程含 id/expect/onError 或 ${step.*} 扩展字段，但 tools.batch.extendedSchema.enabled=false，未执行任何步骤");
                    report.addProperty("step", 0);
                    return report;
                }
            }
        } else {
            try {
                stepOrder = com.minion.core.p2.BatchStepSupport.validateStepMeta(flow.steps, true);
                for (int i = 0; i < flow.steps.size(); i++) {
                    JsonObject s = flow.steps.get(i).getAsJsonObject();
                    com.minion.core.p2.BatchReferenceResolver.validateReferences(callArgs(s), stepOrder, i);
                    JsonObject expect = s.has("expect") && !s.get("expect").isJsonNull() ? s.getAsJsonObject("expect") : null;
                    if (expect != null && expect.has("readbackTool")) {
                        String rtName = expect.get("readbackTool").getAsString();
                        JsonObject ra = expect.has("readbackArgs") && expect.get("readbackArgs").isJsonObject()
                                ? expect.getAsJsonObject("readbackArgs") : new JsonObject();
                        Tool rt = boundForExpect(rtName);
                        if (rt == null || !safeReadOnly(rt, ra))
                            throw new com.minion.core.p2.BatchStepException("BATCH_SCHEMA_INVALID",
                                    "第 " + (i + 1) + " 步 expect.readbackTool 必须是已绑定且 isReadOnly=true 的只读工具"
                                            + "（大小写不敏感，支持 Browser / BrowserScreenshot / BrowserDebug / BrowserAction）: " + rtName);
                    }
                }
            } catch (com.minion.core.p2.BatchStepException bad) {
                report.addProperty("status", "failed"); report.addProperty("failureClass", bad.code);
                report.addProperty("noSideEffect", true); report.addProperty("error", bad.getMessage()); report.addProperty("step", 0);
                return report;
            } catch (IOException ioBad) {
                report.addProperty("status", "failed"); report.addProperty("failureClass", "BATCH_SCHEMA_INVALID");
                report.addProperty("noSideEffect", true); report.addProperty("error", ioBad.getMessage()); report.addProperty("step", 0);
                return report;
            }
        }
        if (precheck) {
            List<String[]> refused = precheckProblems(flow);
            if (!refused.isEmpty()) return precheckRefused(report, flow, refused);
        }
        Map<String, JsonElement> roots = new LinkedHashMap<String, JsonElement>();
        try {
            inputs(flow, rawInputs, roots);
            if (!flow.site.isEmpty()) {
                BrowserSite site = sites == null ? null : sites.get(flow.site);
                if (site == null) throw new IOException("流程关联的站点档案「" + flow.site + "」不存在（/sites list 看有哪些；把流程的 site 去掉请 /flow edit）");
                roots.put("site", BrowserFlowTemplates.siteJson(site));
            }
            if (workspace == null && BrowserFlowTemplates.usesRoot(flow, "out")) throw new IOException("功能未配置工作区：这个流程用到了 ${out}");
            if (BrowserFlowTemplates.usesRoot(flow, "out")) {
                roots.put("out", new JsonPrimitive(outDir(flow).toString()));
                report.addProperty("out", out.toString());
            }
            JsonObject stepRoot = new JsonObject();
            roots.put("step", stepRoot);
            com.minion.core.agent.ActionLedger ledger = effectiveLedger();
            boolean useLedgerFields = ext;
            String fallbackSid = ledgerSessionId != null ? ledgerSessionId
                    : (action != null ? action.batchP2SessionId() : "browser-flow");
            long fallbackRev = ledgerTaskRevision >= 0L ? ledgerTaskRevision
                    : (action != null ? action.batchP2TaskRevision() : 1L);
            com.minion.core.p2.BatchStepLedger bridge = new com.minion.core.p2.BatchStepLedger(
                    com.minion.core.p2.BatchStepSupport.dynamicScope(ledger, fallbackSid, fallbackRev), useLedgerFields);
            String[] actionIds = new String[flow.steps.size()];
            for (int i = 0; i < flow.steps.size(); i++)
                actionIds[i] = useLedgerFields ? bridge.actionId(i, com.minion.core.p2.BatchStepSupport.stepId(flow.steps.get(i).getAsJsonObject(), true)) : null;
            boolean degradedAfterFailure = false;
            String firstDegradedFailureClass = null;
            for (int i = 0; i < flow.steps.size(); i++) {
                JsonObject step = flow.steps.get(i).getAsJsonObject();
                String where = "第 " + (i + 1) + " 步";
                String name = literal(step, "name");
                JsonObject one = new JsonObject();
                one.addProperty("index", i + 1);
                done.add(one);
                long t0 = System.currentTimeMillis();
                String tool = literal(step, "tool").isEmpty() ? "BrowserAction" : literal(step, "tool");
                one.addProperty("tool", tool);
                if (!name.isEmpty()) one.addProperty("name", name);
                String onError = ext ? com.minion.core.p2.BatchStepSupport.onError(step) : "stop";
                Tool boundTool = safeBound(tool);
                boolean stepReadOnly = boundTool != null && safeReadOnly(boundTool, callArgs(step));
                if (degradedAfterFailure && !stepReadOnly) {
                    one.addProperty("ok", false); one.addProperty("status", "not_executed");
                    String why = "前一步失败（onError=continue_readonly），后续非幂等/写步骤跳过";
                    one.addProperty("output", why); one.addProperty("ms", 0L);
                    if (useLedgerFields) {
                        one.addProperty("actionId", actionIds[i]); one.addProperty("sendStatus", "not_sent");
                        one.addProperty("actionStatus", "not_sent"); one.addProperty("failureClass", "SKIPPED_AFTER_ERROR");
                    }
                    bridge.markNotSent(actionIds[i], tool, callArgs(step), why, true);
                    continue;
                }
                ToolResult result;
                try {
                    JsonObject[] args = { (JsonObject) BrowserFlowTemplates.fill(callArgs(step), roots, where) };
                    checkFilledSize(args[0]);
                    String stepAction = literal(args[0], "action");
                    one.addProperty("action", stepAction.isEmpty() ? ("BrowserScreenshot".equals(tool) ? "screenshot" : "") : stepAction);
                    if (!stepReadOnly) bridge.beforeWrite(actionIds[i], tool, args[0]);
                    try { result = call(tool, args); }
                    catch (RuntimeException blown) { result = ToolResult.error(blown.toString()); }
                } catch (Exception substitute) {
                    String msg = substitute.getMessage() == null ? substitute.toString() : substitute.getMessage();
                    one.addProperty("ok", false); one.addProperty("ms", System.currentTimeMillis() - t0);
                    one.addProperty("output", clip(msg));
                    String code = classifyFillError(substitute, msg);
                    if (useLedgerFields) {
                        one.addProperty("actionId", actionIds[i]); one.addProperty("sendStatus", "not_sent");
                        one.addProperty("actionStatus", "not_sent"); one.addProperty("failureClass", code);
                    }
                    bridge.markNotSent(actionIds[i], tool, null, msg, !stepReadOnly);
                    if (ext) return extendedFailed(report, flow, i, msg, code, started, actionIds, bridge);
                    return failed(report, flow, i, msg, started);
                }
                one.addProperty("ok", result.ok);
                one.addProperty("ms", System.currentTimeMillis() - t0);
                one.addProperty("output", clip(result.output));
                if (!stepReadOnly) bridge.afterResult(actionIds[i], result, result.ok);
                String wire = stepReadOnly ? (result.ok ? "observed" : (result.noSideEffect ? "not_sent" : "unknown"))
                        : bridge.actionStatusWire(actionIds[i], result.ok ? "observed" : "unknown");
                if (useLedgerFields) {
                    one.addProperty("actionId", actionIds[i]);
                    one.addProperty("actionStatus", wire);
                    one.addProperty("sendStatus", com.minion.core.p2.BatchStepLedger.sendStatusFromWire(wire));
                    one.addProperty("readback", clip(result.output));
                }
                if (result.ok && alreadySatisfied(result.output)) one.addProperty("alreadySatisfied", true);
                JsonObject probeJson = null;
                JsonObject expect = ext && step.has("expect") && !step.get("expect").isJsonNull() ? step.getAsJsonObject("expect") : null;
                if (!result.ok) {
                    String code = result.noSideEffect ? "PRECHECK_REFUSED" : "ACTION_FAILED";
                    if (useLedgerFields) one.addProperty("failureClass", code);
                    if (ext && "continue_readonly".equals(onError)) {
                        degradedAfterFailure = true;
                        if (firstDegradedFailureClass == null) firstDegradedFailureClass = code;
                        continue;
                    }
                    if (ext) return extendedFailed(report, flow, i, result.output, code, started, actionIds, bridge);
                    return failed(report, flow, i, result.output, started);
                }
                if (expect != null) {
                    ToolResult probe = runExpectProbe(expect);
                    if (probe != null) probeJson = com.minion.core.p2.BatchExpectation.parseObject(probe.output);
                    com.minion.core.p2.BatchExpectation.Result er = com.minion.core.p2.BatchExpectation.check(expect, result, probe);
                    one.addProperty("readback", clip(er.readbackSummary));
                    if (!er.ok) {
                        one.addProperty("ok", false); one.addProperty("status", "failed");
                        one.addProperty("failureClass", er.failureClass); one.addProperty("expectFailure", er.detail);
                        rememberFlowStep(stepRoot, step, result, probeJson, actionIds[i], wire);
                        if ("continue_readonly".equals(onError)) {
                            degradedAfterFailure = true;
                            if (firstDegradedFailureClass == null) firstDegradedFailureClass = er.failureClass;
                            continue;
                        }
                        return extendedFailed(report, flow, i, er.detail, er.failureClass, started, actionIds, bridge);
                    }
                }
                if (ext) rememberFlowStep(stepRoot, step, result, probeJson, actionIds[i], wire);
                if (!name.isEmpty()) roots.put(name, BrowserFlowTemplates.captured(result.output));
            }
            JsonObject outputs = new JsonObject();
            for (Map.Entry<String, String> e : flow.outputs.entrySet())
                outputs.addProperty(e.getKey(), BrowserFlowTemplates.fill(e.getValue(), roots, "outputs「" + e.getKey() + "」"));
            report.add("outputs", outputs);
            if (degradedAfterFailure) {
                report.addProperty("status", "failed");
                report.addProperty("failureClass", firstDegradedFailureClass == null ? "ASSERTION_FAILED" : firstDegradedFailureClass);
                report.addProperty("partial", true);
            } else report.addProperty("status", "completed");
            report.addProperty("step", flow.steps.size());
        } catch (IOException | RuntimeException problem) {
            return failed(report, flow, -1, problem.getMessage() == null ? problem.toString() : problem.getMessage(), started);
        }
        report.addProperty("elapsedMs", System.currentTimeMillis() - started);
        report.addProperty("completedSteps", completedSteps(report));
        return report;
    }

    /** 预检没过：一条命令都没发。报告里写清是哪几步、为什么，completedSteps=0，后面的步骤全部记成没发出 */
    private JsonObject precheckRefused(JsonObject report, BrowserFlow flow, List<String[]> refused) {
        JsonArray bad = new JsonArray();
        List<String> lines = new ArrayList<String>();
        for (String[] one : refused) {
            bad.add(new JsonPrimitive(Integer.parseInt(one[0])));
            lines.add(one[1]);
        }
        report.addProperty("status", "failed");
        report.addProperty("failureClass", "PRECHECK_REFUSED");
        report.addProperty("noSideEffect", true);
        report.addProperty("precheck", true);
        report.add("precheckFailedSteps", bad);
        report.addProperty("error", "预检没有通过，一步都没有发出：\n- " + String.join("\n- ", lines));
        int first = Integer.parseInt(refused.get(0)[0]);
        report.addProperty("step", first);
        if (flow.steps.get(first - 1).isJsonObject()) report.add("failedStep", flow.steps.get(first - 1));
        report.addProperty("completedSteps", 0);
        JsonArray notExecuted = new JsonArray();
        for (int i = 0; i < flow.steps.size(); i++) {
            JsonObject skipped = new JsonObject();
            skipped.addProperty("index", i + 1);
            skipped.addProperty("status", "not_executed");
            skipped.addProperty("reason", "预检没有通过，本步骤未发出");
            skipped.addProperty("ok", false);
            notExecuted.add(skipped);
        }
        report.add("notExecuted", notExecuted);
        return report;
    }

    /** 真正做完且成功的步数（报告的 steps 里 ok=true 的那些；没发出的、跳过的都不算） */
    private static int completedSteps(JsonObject report) {
        int n = 0;
        for (JsonElement e : report.getAsJsonArray("steps"))
            if (e.isJsonObject() && e.getAsJsonObject().has("ok") && !e.getAsJsonObject().get("ok").isJsonNull()
                    && e.getAsJsonObject().get("ok").getAsBoolean()) n++;
        return n;
    }

    /**
     * expect.readbackTool 支持的只读探针工具名单（大小写不敏感）：Browser、BrowserScreenshot、BrowserDebug、BrowserAction。
     * 名单之外的工具一律 fail-closed 返回 null（由调用方在预检拒绝）。
     */
    Tool boundForExpect(String name) throws IOException {
        if (name == null) return null;
        for (String supported : new String[]{"Browser", "BrowserScreenshot", "BrowserDebug", "BrowserAction"}) {
            if (supported.equalsIgnoreCase(name.trim())) {
                return "BrowserAction".equals(supported) ? action : bound(supported);
            }
        }
        return null;
    }

    private Tool safeBound(String name) {
        try { return bound(name); } catch (Exception e) { return null; }
    }

    private static boolean safeReadOnly(Tool t, JsonObject args) {
        try { return t != null && t.isReadOnly(args); } catch (RuntimeException e) { return false; }
    }

    private static void checkFilledSize(JsonObject args) {
        if (args == null) return;
        for (Map.Entry<String, JsonElement> e : args.entrySet()) {
            if (e.getValue() != null && e.getValue().isJsonPrimitive() && e.getValue().getAsJsonPrimitive().isString()
                    && e.getValue().getAsString().length() > com.minion.core.p2.BatchReferenceResolver.MAX_RESOLVED_CHARS)
                throw new com.minion.core.p2.BatchStepException("REFERENCE_TOO_LARGE",
                        "引用代入后参数「" + e.getKey() + "」超过长度上限");
        }
    }

    private static String classifyFillError(Exception e, String msg) {
        if (e instanceof com.minion.core.p2.BatchStepException) return ((com.minion.core.p2.BatchStepException) e).code;
        if (msg.contains("超过") || msg.contains("长度上限")) return "REFERENCE_TOO_LARGE";
        if (msg.contains("写法不对") || msg.contains("未写完") || msg.contains("模板写法")) return "REFERENCE_INVALID";
        return "REFERENCE_NOT_FOUND";
    }

    private ToolResult runExpectProbe(JsonObject expect) {
        if (!expect.has("readbackTool")) return null;
        String name = expect.get("readbackTool").getAsString();
        JsonObject ra = expect.has("readbackArgs") && expect.get("readbackArgs").isJsonObject()
                ? expect.getAsJsonObject("readbackArgs").deepCopy() : new JsonObject();
        try {
            Tool t = boundForExpect(name);
            if (t == null || !safeReadOnly(t, ra)) return ToolResult.error("只读探针未通过 isReadOnly 复核，未调用: " + name);
            JsonObject[] arr = { ra };
            return gated(t, arr);
        } catch (Exception e) { return ToolResult.error("只读探针失败: " + (e.getMessage() == null ? e.toString() : e.getMessage())); }
    }

    private static void rememberFlowStep(JsonObject stepRoot, JsonObject step, ToolResult result, JsonObject probeJson,
                                         String actionId, String wire) {
        JsonObject cap = BrowserFlowTemplates.captured(result.output);
        if (probeJson != null) for (Map.Entry<String, JsonElement> e : probeJson.entrySet()) cap.add(e.getKey(), e.getValue());
        if (actionId != null) cap.addProperty("actionId", actionId);
        cap.addProperty("sendStatus", com.minion.core.p2.BatchStepLedger.sendStatusFromWire(wire));
        String id = com.minion.core.p2.BatchStepSupport.stepId(step, false);
        if (!id.isEmpty()) stepRoot.add(id, cap);
        String name = literal(step, "name");
        if (!name.isEmpty()) stepRoot.add(name, cap);
    }

    /** 扩展路径失败报告：不额外触发截图调用，notExecuted 逐步带 actionId 与 not_sent 状态，写步在账本落 NOT_SENT。 */
    private JsonObject extendedFailed(JsonObject report, BrowserFlow flow, int index, String error, String failureClass,
                                     long started, String[] actionIds, com.minion.core.p2.BatchStepLedger bridge) {
        report.addProperty("status", "failed"); report.addProperty("failureClass", failureClass);
        report.addProperty("error", clip(error)); report.addProperty("elapsedMs", System.currentTimeMillis() - started);
        report.addProperty("step", index + 1);
        report.addProperty("completedSteps", completedSteps(report));
        if (index >= 0 && flow.steps.get(index).isJsonObject()) report.add("failedStep", flow.steps.get(index));
        JsonArray notExecuted = new JsonArray();
        for (int i = Math.max(0, index + 1); i < flow.steps.size(); i++) {
            JsonObject skipped = new JsonObject();
            skipped.addProperty("index", i + 1); skipped.addProperty("status", "not_executed");
            skipped.addProperty("reason", "前一步未通过，本步骤未发出"); skipped.addProperty("ok", false);
            skipped.addProperty("actionId", actionIds[i]); skipped.addProperty("sendStatus", "not_sent");
            skipped.addProperty("actionStatus", "not_sent"); skipped.addProperty("failureClass", "NOT_SENT_AFTER_ABORT");
            notExecuted.add(skipped);
            report.getAsJsonArray("steps").add(skipped.deepCopy());
            bridge.markNotSent(actionIds[i], literal(flow.steps.get(i).getAsJsonObject(), "tool"), null, "前一步未通过，未发出", true);
        }
        report.add("notExecuted", notExecuted);
        return report;
    }

    /** 一次工具调用 = 先过门禁（执行器给的；没有就直接调）再执行。拦下的话这就是这一次的结果（没有副作用），参数可能被门禁改写过 */
    private ToolResult gated(Tool tool, JsonObject[] args) throws IOException {
        BrowserFlowStepGate gate = BrowserFlowStepGate.current();
        if (gate != null) {
            ToolResult refused = gate.review(tool, args);
            if (refused != null) return refused;
        }
        try {
            return stepCall == null ? tool.execute(args[0]) : stepCall.call(tool, args);
        }
        catch (RuntimeException | IOException failure) { throw failure; }   // 原样交给流程（IOException 落进失败报告）
        catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return ToolResult.error("这一步被中断：" + interrupted);
        }
        catch (Exception unexpected) { return ToolResult.error(unexpected.toString()); }   // Tool.execute 允许抛，浏览器这几个工具不抛
    }

    /** 一步 = 一次原来那个工具的调用。工具是插件建工具时绑上的本会话那几个（同一个页签句柄、同一个确认门）；没绑的那一步直接报错 */
    private ToolResult call(String tool, JsonObject[] args) throws IOException {
        return gated(bound(tool), args);
    }

    private Tool bound(String tool) throws IOException {
        if ("Browser".equals(tool)) {
            if (action.flowBrowser() == null) throw new IOException("这一步要调 Browser，可这个会话没有把 Browser 工具接给 BrowserAction（流程里的步骤只能调本会话已注册的浏览器工具）");
            return action.flowBrowser();
        }
        if ("BrowserScreenshot".equals(tool)) {
            if (action.flowScreenshot() == null) throw new IOException("这一步要调 BrowserScreenshot，可这个会话没有把 BrowserScreenshot 工具接给 BrowserAction（流程里的步骤只能调本会话已注册的浏览器工具）");
            return action.flowScreenshot();
        }
        if ("BrowserDebug".equals(tool)) {
            if (action.flowDebug() == null) throw new IOException("这一步要调 BrowserDebug，可这个会话没有把 BrowserDebug 工具接给 BrowserAction（流程里的步骤只能调本会话已注册的浏览器工具）");
            return action.flowDebug();
        }
        return action;
    }

    /** 参数：给了的都得是流程里声明过的；必填的要有、不能是空白；只能是字符串（数字按它写的样子当字符串），对象 / 数组是类型错 */
    private static void inputs(BrowserFlow flow, JsonElement rawValue, Map<String, JsonElement> roots) throws IOException {
        JsonObject raw = new JsonObject();
        if (rawValue != null && !rawValue.isJsonNull()) {
            if (!rawValue.isJsonObject()) throw new IOException("flow_run 的 inputs 要是对象（参数名 → 值）");
            raw = rawValue.getAsJsonObject();
        }
        for (String key : raw.keySet()) {
            boolean known = false;
            for (BrowserFlow.Input in : flow.inputs) if (in.name.equals(key)) known = true;
            if (!known) throw new IOException("流程「" + flow.title() + "」没有叫「" + key + "」的参数（它要的是：" + inputList(flow) + "）");
        }
        for (BrowserFlow.Input in : flow.inputs) {
            JsonElement v = raw.get(in.name);
            boolean blank = v == null || v.isJsonNull() || (v.isJsonPrimitive() && v.getAsString().trim().isEmpty());
            if (blank) {
                if (in.required) throw new IOException("缺少必填参数「" + in.name + "」" + (in.description.isEmpty() ? "" : "（" + in.description + "）"));
                continue;
            }
            if (!v.isJsonPrimitive()) throw new IOException("参数「" + in.name + "」要是字符串，现在给的是" + (v.isJsonArray() ? "一个数组" : "一个对象"));
            roots.put(in.name, new JsonPrimitive(v.getAsString()));
        }
    }

    private static String inputList(BrowserFlow flow) {
        StringBuilder sb = new StringBuilder();
        for (BrowserFlow.Input in : flow.inputs) {
            if (sb.length() > 0) sb.append("、");
            sb.append(in.name).append(in.required ? "（必填）" : "");
        }
        return sb.length() == 0 ? "（没有参数）" : sb.toString();
    }

    /** 失败的报告：停在第几步（1 起；0 = 还没开始跑就出错）、那一步是什么、报了什么，再截一张图 */
    private JsonObject failed(JsonObject report, BrowserFlow flow, int index, String error, long started) {
        report.addProperty("status", "failed");
        report.addProperty("error", clip(error));
        report.addProperty("elapsedMs", System.currentTimeMillis() - started);
        report.addProperty("step", index + 1);
        report.addProperty("completedSteps", completedSteps(report));
        JsonArray notExecuted = new JsonArray();
        for (int i = Math.max(0, index + 1); i < flow.steps.size(); i++) {
            JsonObject skipped = new JsonObject(); skipped.addProperty("index", i + 1);
            skipped.addProperty("status", "not_executed");
            skipped.addProperty("reason", "Not executed: an earlier browser action in this batch failed.");
            skipped.add("step", flow.steps.get(i)); notExecuted.add(skipped);
        }
        report.add("notExecuted", notExecuted);
        boolean interrupted = Thread.currentThread().isInterrupted();
        if (interrupted) report.addProperty("interrupted", true);
        if (index < 0) return report;
        JsonElement step = flow.steps.get(index);
        if (step.isJsonObject()) report.add("failedStep", step);
        if (interrupted) return report;   // 被「停止」打断的不再去碰浏览器
        if (action.flowScreenshot() == null) {
            report.addProperty("screenshotProblem", "没有接 BrowserScreenshot 工具，失败处没有截图");
            return report;
        }
        try {
            Path dir = outDir(flow);
            String file = "失败-第" + (index + 1) + "步-" + stepName(step) + ".png";
            ToolResult shot = call("BrowserScreenshot", new JsonObject[] { args("path", relativeToWorkspace(dir) + "/" + file) });
            if (shot.ok) report.addProperty("screenshot", dir.resolve(file).toString());
            else {
                report.addProperty("screenshotProblem", clip(shot.output));
                removeIfEmpty(dir);   // 截图没成（门禁拦下、或者工具报错）：这一轮刚建的输出目录还空着就收走，不留一个空壳
            }
        } catch (IOException | RuntimeException noShot) {
            report.addProperty("screenshotProblem", noShot.getMessage() == null ? noShot.toString() : noShot.getMessage());
        }
        return report;
    }

    /** 目录里一个东西都没有就删掉（删不成就算了，留着不影响什么） */
    private static void removeIfEmpty(Path dir) {
        try (DirectoryStream<Path> kids = Files.newDirectoryStream(dir)) {
            if (kids.iterator().hasNext()) return;
        } catch (IOException | RuntimeException notReadable) { return; }
        try { Files.deleteIfExists(dir); } catch (IOException | RuntimeException left) { /* 留着就留着 */ }
    }

    /**
     * 这一轮的输出目录：默认 <工作区>/browser-flows/<流程id>-<时间>（批量作业换成它给的那一层，见 {@link #outParent}）；第一次要的时候建出来。
     * 同一秒里再跑一遍（或者别的会话正好也在跑）名字会撞：撞了就往后加序号（-2、-3…），用「建目录」抢位，谁先建成归谁——
     * 每跑一遍一定是自己的目录，上一遍的文件不会被这一遍的「已存在、不覆盖」挡住
     */
    private Path outDir(BrowserFlow flow) throws IOException {
        if (out == null) {
            if (workspace == null) throw new IOException("功能未配置工作区");
            Path parent = outParent != null ? outParent : Paths.get(workspace.cwd().toString()).resolve("browser-flows");
            Files.createDirectories(parent);
            String base = flow.id + "-" + STAMP.format(LocalDateTime.now());
            for (int attempt = 0; out == null; attempt++) {
                if (attempt > 999) throw new IOException("输出目录一直建不出来：" + parent.resolve(base));
                Path candidate = parent.resolve(attempt == 0 ? base : base + "-" + (attempt + 1));
                try {
                    Files.createDirectory(candidate);
                    out = candidate;
                } catch (java.nio.file.FileAlreadyExistsException taken) { /* 换下一个序号 */ }
            }
        }
        return out;
    }

    /** 目录相对工作区怎么写（截图工具收的是相对工作区的路径）；工作区之外的原样给绝对路径 */
    private String relativeToWorkspace(Path dir) {
        try {
            Path base = Paths.get(workspace.cwd().toString()).toAbsolutePath().normalize();
            Path target = dir.toAbsolutePath().normalize();
            if (target.startsWith(base) && !target.equals(base)) return base.relativize(target).toString().replace('\\', '/');
        } catch (RuntimeException notRelatable) { /* 非同一个盘符之类：给绝对路径 */ }
        return dir.toString().replace('\\', '/');
    }

    private static String stepName(JsonElement step) {
        if (!step.isJsonObject()) return "step";
        JsonElement action = step.getAsJsonObject().get("action");
        String name = action == null || action.isJsonNull() || !action.isJsonPrimitive() ? "screenshot" : action.getAsString();
        return name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]", "");
    }

    /** 步骤的参数：去掉 name（流程自己的标记）和 tool（调哪个工具是路由信息）——这两个都不是工具的参数，不该拿去过门禁、传给工具 */
    private static JsonObject callArgs(JsonObject step) {
        JsonObject out = step.deepCopy();
        out.remove("name");
        out.remove("tool");
        out.remove("id");
        out.remove("expect");
        out.remove("onError");
        return out;
    }

    private static String literal(JsonObject o, String key) {
        JsonElement v = o.get(key);
        return v == null || v.isJsonNull() || !v.isJsonPrimitive() || !v.getAsJsonPrimitive().isString() ? "" : v.getAsString().trim();
    }

    /** 写死的布尔开关是不是 true（只认真布尔 true 和字符串 "true"） */
    private static boolean flagOn(JsonObject o, String key) {
        JsonElement v = o.get(key);
        if (v == null || v.isJsonNull() || !v.isJsonPrimitive()) return false;
        com.google.gson.JsonPrimitive p = v.getAsJsonPrimitive();
        return p.isBoolean() ? p.getAsBoolean() : p.isString() && "true".equalsIgnoreCase(p.getAsString().trim());
    }

    private static JsonObject args(String... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) o.addProperty(pairs[i], pairs[i + 1]);
        return o;
    }

    /** 工具的结果是不是「回执已经满足、没有执行」（click / 勾选这类动作的 already_satisfied）；不是 JSON 的结果不算 */
    private static boolean alreadySatisfied(String output) {
        try {
            JsonElement parsed = new com.google.gson.JsonParser().parse(output);
            return parsed.isJsonObject() && parsed.getAsJsonObject().has("status") && parsed.getAsJsonObject().get("status").isJsonPrimitive()
                    && "already_satisfied".equals(parsed.getAsJsonObject().get("status").getAsString());
        } catch (RuntimeException notJson) { return false; }
    }

    private static String clip(String text) {
        if (text == null) return "";
        String one = text.trim();
        return one.length() <= 2000 ? one : one.substring(0, 2000) + "…";
    }
}
