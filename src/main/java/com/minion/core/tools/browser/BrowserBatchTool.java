package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.ToolExecutionGuard;
import com.minion.core.tools.BackgroundWorkLedger;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.plugin.BrowserManager;
import com.minion.core.tools.PathsGuard;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.UUID;

/**
 * 批量作业（内网浏览器方案 BR17）：拿一份输入表（CSV / XLSX，一行一组参数），按行跑同一个存好的流程，结果写回一张表。
 * 执行在 {@link BrowserBatchRunner}，断点在 {@link BrowserBatchState}；这里只管入口：
 * <ul>
 * <li>{@code start}：读输入表、核对流程 → <b>一次总确认</b>（卡片上写清流程、行数、站点、输入表、结果表放哪；整个批次只问这一次）→ 后台开跑，立刻返回批次 id；</li>
 * <li>{@code status}：进度（第几行、失败 / 超时 / 中断各几行）、没做完的行和原因、结果表在哪；</li>
 * <li>{@code stop}：要它停（手头这一行做到一半就按「中断」记）；{@code list}：最近的批次。</li>
 * </ul>
 *
 * <p>续跑：{@code start} 带 {@code resume=<批次id>}，只跑<b>没跑过</b>的行。做过一部分的行（失败 / 超时 / 中断）不自动重做——
 * 它可能已经提交过一半；要重做就把那几行单独放进一份新的输入表。</p>
 *
 * <p>安全：流程里的每一步都过本会话确认门的规则，并且跑在非交互作用域里（{@link ConfirmGate#nonInteractive}：要用户点头的规则一律按拒绝，
 * 不逐行弹卡）。所以流程里的危险点击默认不放行（{@link BrowserDanger#BATCH_REFUSED}），只有会话处在「自动批准 / 完全授权」时才执行——
 * 总确认卡上写明现在是哪一种。每一步还过执行守卫的浏览器锁（和别的会话排队）。一次只跑一个批次。</p>
 */
public final class BrowserBatchTool implements Tool {
    /** 运行任务账本里的作业种类（面板上停止时按它分发：{@code RuntimeLedger.stopRuntimeJob}；要排在 browser: 前缀那一支前面） */
    public static final String JOB_KIND = "browser:batch";
    /** 执行守卫在浏览器被别的会话占着时给的话（原样比对；守卫改了这句话，这里就退化成「这一步失败」，不会多做任何事） */
    static final String BUSY = "浏览器正在被另一会话使用；本次未执行，请稍后重试或先停止占用浏览器的会话";
    /** 一步为浏览器锁最多排多久 */
    static final long LOCK_WAIT_MS = 120000;
    private static final long LOCK_POLL_MS = 300;
    /** status 里最多列多少条没做完的行（其余的在结果表里） */
    static final int LISTED_ROWS = 20;
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    /** 上限与等待：tools.json 里浏览器插件的 browser.batchMaxRows / browser.batchRowTimeoutMs / browser.batchRetries */
    public static final class Limits {
        /** 一批最多多少行（默认 500） */
        public int maxRows = 500;
        /** 一行最多跑多久（毫秒；默认 10 分钟；0 = 不限） */
        public long rowTimeoutMs = 600000;
        /** 一行失败之后自动再试几次（默认 0：失败的行可能已经提交过一半，重做就是把提交再做一遍） */
        public int retries = 0;
    }

    private final BrowserActionTool action;
    private final BrowserSiteStore sites;
    private final BrowserFlowStore flows;
    private final Workspace workspace;
    private final ConfirmGate gate;
    private Path stateDir;
    private final Limits limits;
    /** 批量自己的执行守卫：只有浏览器锁、工作区边界这些；不挂会话的生命周期钩子，也不进会话的运行台账（批量的断点文件就是它的台账） */
    private final ToolExecutionGuard guard;
    private volatile BackgroundWorkLedger ledger;
    private volatile com.minion.core.agent.ActionLedger batchP2Ledger;
    private volatile String batchP2SessionId = "browser-batch";
    private volatile long batchP2TaskRevision = 1L;
    private volatile java.util.function.Supplier<Boolean> batchP2Extended;

    /** 绑定 P2 批次扩展运行时（P0 动作账本与扩展开关）；不改批量总确认与非交互确认门语义 */
    public void setBatchP2(com.minion.core.agent.ActionLedger ledger, String sessionId, long taskRevision,
                           java.util.function.Supplier<Boolean> extendedSupplier) {
        this.batchP2Ledger = ledger;
        if (sessionId != null && !sessionId.trim().isEmpty()) this.batchP2SessionId = sessionId;
        this.batchP2TaskRevision = taskRevision;
        this.batchP2Extended = extendedSupplier;
    }

    /** 插件建工具时用：action 是本会话那一个 BrowserAction（流程里的步骤调的就是它绑着的几个工具） */
    public BrowserBatchTool(BrowserManager manager, BrowserActionTool action, Workspace workspace, ConfirmGate gate, Limits limits) {
        this(action, manager == null ? null : manager.sites(), manager == null ? null : manager.flows(), workspace, gate,
                BrowserBatchState.defaultDir(), limits, workspace == null ? null : new ToolExecutionGuard(workspace, false));
    }

    BrowserBatchTool(BrowserActionTool action, BrowserSiteStore sites, BrowserFlowStore flows, Workspace workspace, ConfirmGate gate,
                     Path stateDir, Limits limits, ToolExecutionGuard guard) {
        this.action = action;
        this.sites = sites;
        this.flows = flows;
        this.workspace = workspace;
        this.gate = gate;
        this.stateDir = stateDir;
        this.limits = limits == null ? new Limits() : limits;
        this.guard = guard;
    }

    /** 运行任务账本（右侧「运行」面板统一查看、一键停止）；没接上照样能跑，只是面板里看不到 */
    public void bindBackgroundLedger(BackgroundWorkLedger ledger) { this.ledger = ledger; }

    /** 流程里的步骤用的那一个 BrowserAction（同一个页签句柄、同一个确认门）：装配核对用 */
    public BrowserActionTool action() { return action; }

    /** 上限与等待（插件建工具时按 tools.json 的 browser.batchMaxRows / batchRowTimeoutMs / batchRetries 给的） */
    public Limits limits() { return limits; }

    /** 换一个放断点的目录：插件建的那一个默认在 <程序目录>/.minion/browser/batches，测试换成自己的临时目录 */
    BrowserBatchTool stateDir(Path dir) { if (dir != null) this.stateDir = dir; return this; }

    /** 要一个批次停下（面板上停止时经 RuntimeLedger 调过来）。返回 false = 它不在跑 */
    public static boolean stop(String batchId) { return batchId != null && BrowserBatches.stop(batchId); }

    @Override public String name() { return "BrowserBatch"; }

    @Override public String description() {
        return "批量作业：拿一份输入表（CSV / XLSX，第一行列名、每一行一组参数），按行跑同一个存好的流程（flow_save 存的），一行做完再做下一行，"
                + "结果写回 工作区/browser-batch/<流程>-<时间>.csv（原来的列 + 状态 / 原因 / 失败截图 / 每个输出一列）。"
                + "action=start（flow、input 必带；先向用户说清流程、行数、站点、输入表，取得同意后带 userConfirmed=true，会弹一张确认卡——整个批次只确认这一次）；"
                + "status（batchId：进度和没做完的行）；stop（batchId：要它停）；list（最近的批次）。"
                + "续跑：start 带 resume=<批次id>，只跑没跑过的行；失败 / 超时 / 中断的行不自动重做。"
                + "安全：流程里的每一步都过本会话的确认规则，不逐行弹卡——危险点击默认不放行，只有会话处在「自动批准 / 完全授权」才执行。一次只跑一个批次。";
    }

    @Override public JsonObject schema() {
        JsonObject action = new JsonObject();
        action.addProperty("type", "string");
        JsonArray oneOf = new JsonArray();
        for (String a : new String[] {"start", "status", "stop", "list"}) oneOf.add(a);
        action.add("enum", oneOf);
        // schema 是直接发给模型的协议（ToolSchemaContractTest）：每个参数都是带 type / description 的对象，不能是裸字符串
        action.addProperty("description", "start：开跑一批 / status：看进度 / stop：要它停 / list：最近的批次");
        JsonObject p = new JsonObject();
        p.add("action", action);
        p.add("flow", stringProperty("流程 id（start 必带；BrowserAction 的 flow_list 看有哪些）"));
        p.add("input", stringProperty("输入表的路径，相对工作区（start 必带；续跑也要带，内容得和上次一样）"));
        p.add("sheet", stringProperty("XLSX 的工作表名或序号；不带读第一张"));
        p.add("resume", stringProperty("续跑：上一次的批次 id（只跑没跑过的行）"));
        p.add("batchId", stringProperty("批次 id（status / stop 用）"));
        JsonObject confirmed = new JsonObject();
        confirmed.addProperty("type", "boolean");
        confirmed.addProperty("description", "start 必带 true：已经向用户说清这一批要做什么并取得同意（之后还会弹一张确认卡，由用户决定）");
        p.add("userConfirmed", confirmed);
        JsonObject out = new JsonObject();
        out.addProperty("type", "object");
        out.addProperty("description", "批量作业：按行跑同一个存好的流程，结果写回工作区（见工具描述）");
        out.add("properties", p);
        JsonArray required = new JsonArray();
        required.add("action");
        out.add("required", required);
        return out;
    }

    /** schema 里一个字符串参数的写法 */
    private static JsonObject stringProperty(String description) {
        JsonObject prop = new JsonObject();
        prop.addProperty("type", "string");
        prop.addProperty("description", description);
        return prop;
    }

    /** status / list 不改任何东西；start 要开跑、stop 要停下，都算写 */
    @Override public boolean isReadOnly(JsonObject args) {
        String a = text(args, "action");
        return "status".equals(a) || "list".equals(a);
    }

    @Override public String riskDetail(JsonObject args) {
        String a = text(args, "action");
        return a.isEmpty() ? null : "批量作业 " + a + (text(args, "flow").isEmpty() ? "" : "：" + text(args, "flow")) + (text(args, "batchId").isEmpty() ? "" : "：" + text(args, "batchId"));
    }

    @Override public ToolResult execute(JsonObject args) throws Exception {
        String action = text(args, "action");
        if (action.isEmpty()) return ToolResult.error("BrowserBatch 需要 action：start（开跑一批）/ status（看进度）/ stop（停）/ list（最近的批次）");
        switch (action) {
            case "start": return start(args);
            case "status": return status(args);
            case "stop": return stopBatch(args);
            case "list": return list();
            default: return ToolResult.error("未知的 action: " + action + "（start / status / stop / list）");
        }
    }

    // ==================== start ====================

    private ToolResult start(JsonObject args) throws IOException {
        String why = unavailable();
        if (why != null) return ToolResult.error(why);
        String flowId = text(args, "flow");
        if (flowId.isEmpty()) return ToolResult.error("start 需要 flow（流程 id；/flow 看有哪些，还没存的先 flow_save）");
        BrowserFlow flow = flows.get(flowId);
        if (flow == null) return ToolResult.error("没有这个流程：" + flowId + "（/flow 看有哪些；BrowserAction 的 flow_list 也行）");
        String raw = text(args, "input");
        if (raw.isEmpty()) return ToolResult.error("start 需要 input（输入表：CSV / XLSX，第一行列名、每一行一组参数；相对工作区）");
        Path file;
        try { file = PathsGuard.resolve(workspace.cwd().toString(), raw); }
        catch (RuntimeException badPath) { return ToolResult.error("input 路径不对：" + raw + "（" + badPath.getMessage() + "）"); }
        BrowserBatchInput input;
        try { input = BrowserBatchInput.read(file, text(args, "sheet"), flow, limits.maxRows); }
        catch (IOException bad) { return ToolResult.error(bad.getMessage()); }
        String digest = flowDigest(flow);
        String resume = text(args, "resume");
        boolean resuming = !resume.isEmpty();
        Path batchRoot = workspace.cwd().toAbsolutePath().normalize().resolve("browser-batch");
        BrowserBatchState state;
        String stem = flow.id + "-" + STAMP.format(LocalDateTime.now());
        if (resuming) {
            try { state = BrowserBatchState.load(stateDir, resume, true); }
            catch (IOException bad) { return ToolResult.error(bad.getMessage()); }
            if (state == null) return ToolResult.error("没有这个批次：" + resume);
            if (BrowserBatches.get(state.id) != null) return ToolResult.error("这个批次还在跑，不用续：" + resume + "（status 看进度）");
            String problem = state.resumeProblem(flow, digest, input);
            if (problem != null) return ToolResult.error("不能续跑：" + problem);
        } else {
            BrowserBatches.Running elsewhere = BrowserBatches.current();   // 只看一次：看第二眼的时候它可能已经跑完了
            if (elsewhere != null)
                return ToolResult.error("已有一个批量作业在跑（" + elsewhere.id + "）：一次只跑一个。等它跑完（status 看），或者先 stop 它");
            state = BrowserBatchState.create(stateDir, newId(), flow, digest, input, batchRoot.resolve(stem + ".csv").toString());
        }
        String words = cardText(state, input, flow, resuming);
        if (!flag(args, "userConfirmed"))
            return ToolResult.errorWithoutSideEffects("批量作业没有启动。先向用户说清这一批要做什么，取得同意后带 userConfirmed=true 重新调用（会弹一张确认卡，由用户决定）：\n" + words);
        if (!gate.check(card(words), new JsonObject()))
            return ToolResult.errorWithoutSideEffects("批量作业没有启动：用户没有在确认卡上同意（或者当前运行环境没有确认通道）。\n" + words);

        Path out = resuming ? rowsDirOf(state.resultFile) : reserve(batchRoot, stem);
        BrowserBatches.Running running = BrowserBatches.begin(state.id);
        if (running == null) {
            // 没排上：多半是另一个会话刚开跑了一批；也可能它在这两行之间刚好跑完了（那时就说不出是哪一批，不说空指针）
            BrowserBatches.Running elsewhere = BrowserBatches.current();
            return ToolResult.error("刚有另一个批量作业开跑了（" + (elsewhere == null ? "刚结束" : elsewhere.id) + "）：一次只跑一个");
        }
        BrowserBatchState.keepRecent(stateDir, BrowserBatchState.MAX_BATCHES);
        Object ticket = ledger == null ? null : ledger.started(JOB_KIND, "批量作业：" + flow.title() + "，" + state.remaining() + " 行待跑",
                state.id, state.resultFile, BackgroundWorkLedger.RUNNING, state.progress());
        JsonObject report = summary(state, running, true);
        Thread thread = new Thread(() -> drive(state, flow, input, out, running, ticket), "browser-batch");
        thread.setDaemon(true);
        running.thread = thread;
        thread.start();
        report.addProperty("note", "已在后台开跑。看进度：BrowserBatch action=status batchId=" + state.id + "；要停：action=stop。"
                + "跑完的结果表：" + state.resultFile);
        return ToolResult.success(report.toString());
    }

    /** 这个工具现在能不能开跑一批；不能 = 原因 */
    private String unavailable() {
        if (workspace == null) return "功能未配置工作区：批量作业的结果表没地方放";
        if (action == null || flows == null) return "这个会话的浏览器工具不是由插件装配的：批量作业跑不了";
        if (gate == null) return "这个会话没有用户确认通道：批量作业开跑前要用户在确认卡上点一次头，所以不启动";
        return null;
    }

    private void drive(BrowserBatchState state, BrowserFlow flow, BrowserBatchInput input, Path out, BrowserBatches.Running running, Object ticket) {
        try {
            BrowserBatchRunner.Watch watch = new BrowserBatchRunner.Watch() {
                @Override public boolean cancelled() { return running.cancel; }
                @Override public void progressed(BrowserBatchState progressed) { publish(ticket, BackgroundWorkLedger.RUNNING, progressed); }
            };
            new BrowserBatchRunner(action, sites, workspace, limits.rowTimeoutMs, limits.retries)
                    .bindLedger(batchP2Ledger, batchP2SessionId, batchP2TaskRevision)
                    .extendedSchema(batchP2Extended)
                    .steps(this::stepExecuted).outParent(out).haltWhen(this::latchProblem).run(state, flow, input, stepGate(), watch);
            publish(ticket, ledgerStatus(state.status), state);
        } catch (RuntimeException blown) {
            state.status = BrowserBatchState.FAILED;
            state.note = "批量作业自己出了错（没有做完的行没有跑）：" + blown;
            try { state.save(); } catch (IOException | RuntimeException notSaved) { /* 内存里的状态就是全部了 */ }
            publish(ticket, BackgroundWorkLedger.FAILED, state);
        } finally {
            BrowserBatches.end(running);
        }
    }

    /** 一步：跑在非交互作用域里（确认门要用户点头的一律按拒绝），并且过执行守卫的浏览器锁。工具抛的什么都在这里变成这一步的结果 */
    private ToolResult stepExecuted(Tool tool, JsonObject[] args) {
        try {
            if (gate == null) return underBrowserLock(tool, args[0]);
            return scope(() -> {
                try { return underBrowserLock(tool, args[0]); }
                catch (RuntimeException blown) { throw blown; }
                catch (Exception problem) { return failed(problem); }   // Supplier 里带不出检查异常：就地变成这一步的结果
            });
        } catch (Exception problem) { return failed(problem); }
    }

    /** 批量的每一步都跑在非交互作用域里：确认门「问用户」的那一步在这段里一律按拒绝（不弹卡、不冒泡）；会话处在自动批准时照旧直接同意 */
    private static <T> T scope(java.util.function.Supplier<T> body) {
        return ConfirmGate.nonInteractive(body);
    }

    private static ToolResult failed(Exception problem) {
        if (problem instanceof InterruptedException) {
            Thread.currentThread().interrupt();
            return ToolResult.error("这一步被中断：" + problem);
        }
        return ToolResult.error(problem.getMessage() == null ? problem.toString() : problem.getMessage());
    }

    /** 别的会话正占着浏览器时排队（守卫给的是「本次未执行」，没有副作用，可以重试）；排不到就按失败报，不硬闯 */
    private ToolResult underBrowserLock(Tool tool, JsonObject args) throws Exception {
        if (guard == null) return tool.execute(args);
        return whenBrowserFree(() -> guard.execute(tool, args), LOCK_WAIT_MS, LOCK_POLL_MS);
    }

    /**
     * 排队等浏览器的那个循环（包内可见：单独核，不用真的占着浏览器锁）。attempt 每次试一试：成了、或者本来就不是「浏览器被占」的失败，原样返回；
     * 是「被占」就隔 pollMs 再试，waitMs 用完还占着就报「排了多久还没排到；这一步没有执行」
     */
    static ToolResult whenBrowserFree(java.util.concurrent.Callable<ToolResult> attempt, long waitMs, long pollMs) throws Exception {
        long until = System.currentTimeMillis() + waitMs;
        while (true) {
            ToolResult result = attempt.call();
            if (result.ok || !result.noSideEffect || !BUSY.equals(result.output)) return result;
            if (System.currentTimeMillis() >= until)
                return ToolResult.error("浏览器被另一个会话占着，排了 " + waitMs / 1000 + " 秒还没排到；这一步没有执行");
            Thread.sleep(pollMs);
        }
    }

    /** 流程里每一步先过本会话确认门的规则（非交互：deny 拒、ask 也拒、allow 才过） */
    private BrowserFlowStepGate stepGate() {
        return (tool, argsInOut) -> gate == null ? null : scope(() -> gate.check(tool, argsInOut[0]) ? null
                : ToolResult.errorWithoutSideEffects("「" + tool.name() + "」这一步被本会话的确认规则拦下（批量作业不逐行弹确认卡：需要用户点头的规则一律按拒绝）；这一行按失败记"));
    }

    private void publish(Object ticket, String status, BrowserBatchState state) {
        if (ledger == null || ticket == null) return;
        try { ledger.update(ticket, status, state.resultFile, state.progress() + (state.note.isEmpty() ? "" : "；" + firstLine(state.note))); }
        catch (RuntimeException notWritten) { /* 账本写不进去只影响面板上看不看得到，不影响批量本身 */ }
    }

    private static String ledgerStatus(String status) {
        if (BrowserBatchState.COMPLETED.equals(status)) return BackgroundWorkLedger.COMPLETED;
        if (BrowserBatchState.CANCELLED.equals(status)) return BackgroundWorkLedger.CANCELLED;
        if (BrowserBatchState.WAITING.equals(status)) return BackgroundWorkLedger.WAITING_EXTERNAL;   // 等人工处理浏览器
        return BackgroundWorkLedger.FAILED;
    }

    /**
     * 浏览器此刻要不要人（{@link BrowserSession#latchState}：用户接管、登录 / 验证码暂停、上一次动作的结果不确定）：要就返回原因。
     * 这时候再跑任何一步都会被闩锁拦下，所以批次停在下一行之前等人工——不替用户解除、不绕过。
     */
    private String latchProblem() {
        if (action == null) return null;
        BrowserSession session = action.sessionOf();
        if (session == null) return null;
        JsonObject latch = session.latchState();
        if (!"waiting_user".equals(text(latch, "status"))) return null;
        String why = text(latch, "reason"), uncertain = text(latch, "uncertainAction");
        return "浏览器暂停了，要人工处理：" + (why.isEmpty() ? "（没有说明原因）" : why) + (uncertain.isEmpty() ? "" : "；结果不确定的动作：" + uncertain);
    }

    // ==================== status / stop / list ====================

    private ToolResult status(JsonObject args) throws IOException {
        String id = text(args, "batchId");
        if (id.isEmpty()) return ToolResult.error("status 需要 batchId（start 回的那个；list 看最近的）");
        BrowserBatches.Running running = BrowserBatches.get(id);
        BrowserBatchState state = BrowserBatchState.load(stateDir, id, running != null);
        if (state == null) return ToolResult.error("没有这个批次：" + id + "（list 看最近的）");
        JsonObject out = summary(state, running, false);
        return ToolResult.success(out.toString());
    }

    private ToolResult stopBatch(JsonObject args) {
        String id = text(args, "batchId");
        if (id.isEmpty()) return ToolResult.error("stop 需要 batchId");
        if (!BrowserBatches.stop(id)) return ToolResult.error("这个批次不在运行（已经结束，或者没有这个批次）：" + id + "（status 看它的结果）");
        return ToolResult.success("已要批量作业 " + id + " 停下：手头这一行停下之后就结束——做到一半的那一行按「中断」记，没有做完的行不会自动重做；"
                + "没跑过的行可以续跑（start 带 resume=" + id + "）。停在行中途时那一步的结果可能不确定，浏览器会因此暂停："
                + "那样的话续跑会先停在等人工（status 里写着原因），人工核对、在会话里 resume 之后再续跑。稍后用 status 看它的结果。");
    }

    private ToolResult list() {
        JsonArray ones = new JsonArray();
        for (BrowserBatchState state : BrowserBatchState.list(stateDir)) {
            if (ones.size() >= 10) break;
            BrowserBatches.Running running = BrowserBatches.get(state.id);
            JsonObject one = brief(state, running);
            ones.add(one);
        }
        JsonObject out = new JsonObject();
        out.add("batches", ones);
        out.addProperty("note", ones.size() == 0 ? "还没有跑过批量作业" : "最近写过的在前（最多 10 个）；每一批的行和原因在它的结果表里");
        return ToolResult.success(out.toString());
    }

    /** 批次概况（start 的返回、status、list 都是这个样子；start 的那份多一句话） */
    private JsonObject summary(BrowserBatchState state, BrowserBatches.Running running, boolean starting) {
        JsonObject out = new JsonObject();
        out.addProperty("batchId", state.id);
        out.addProperty("flow", state.flowId);
        out.addProperty("flowName", state.flowName);
        out.addProperty("status", starting ? "running" : effectiveStatus(state, running));
        out.addProperty("progress", state.progress());
        out.addProperty("total", state.total);
        out.addProperty("pending", state.remaining());
        out.addProperty("completed", state.count(BrowserBatchState.ROW_COMPLETED));
        out.addProperty("failed", state.count(BrowserBatchState.ROW_FAILED));
        out.addProperty("timeout", state.count(BrowserBatchState.ROW_TIMEOUT));
        out.addProperty("aborted", state.count(BrowserBatchState.ROW_ABORTED));
        out.addProperty("inputFile", state.inputFile);
        out.addProperty("resultFile", state.resultFile);
        out.addProperty("stateFile", state.file() == null ? "" : state.file().toString());
        out.addProperty("startedAt", Instant.ofEpochMilli(state.startedAt).toString());
        String status = starting ? "running" : effectiveStatus(state, running);
        String note = state.note;
        if ("interrupted".equals(status) && note.isEmpty())
            note = "这个批次没有在运行（多半是程序关闭的时候它还在跑）。没跑过的行可以续跑（start 带 resume=" + state.id + "）；做到一半的那一行按「中断」记，不会自动重做。";
        if ("waiting".equals(status) && note.isEmpty())
            note = "浏览器要人工处理，批次停在这里。人工处理（登录 / 验证码 / 核对那一步的结果 / 在面板上点「继续」）之后 start 带 resume=" + state.id + " 续跑没跑过的行。";
        if (running != null && running.cancel && !starting) note = "已经要它停了：手头这一行停下之后就结束" + (note.isEmpty() ? "" : "；" + note);
        out.addProperty("note", note);
        JsonArray rows = new JsonArray();
        int more = 0;
        for (BrowserBatchState.Row row : state.rows) {
            if (BrowserBatchState.ROW_COMPLETED.equals(row.status)) continue;
            if (rows.size() >= LISTED_ROWS) { more++; continue; }
            JsonObject one = new JsonObject();
            one.addProperty("row", row.index + 1);
            one.addProperty("status", BrowserBatchState.rowStatusText(row.status));
            if (row.error != null && !row.error.isEmpty()) one.addProperty("error", clip(row.error, 160));
            if (row.screenshot != null && !row.screenshot.isEmpty()) one.addProperty("screenshot", row.screenshot);
            rows.add(one);
        }
        out.add("notCompleted", rows);
        if (more > 0) out.addProperty("moreInResultFile", more);
        return out;
    }

    private JsonObject brief(BrowserBatchState state, BrowserBatches.Running running) {
        JsonObject one = new JsonObject();
        one.addProperty("batchId", state.id);
        one.addProperty("flow", state.flowId);
        one.addProperty("flowName", state.flowName);
        one.addProperty("status", effectiveStatus(state, running));
        one.addProperty("progress", state.progress());
        one.addProperty("startedAt", Instant.ofEpochMilli(state.startedAt).toString());
        one.addProperty("resultFile", state.resultFile);
        return one;
    }

    /** 现在算什么状态：登记着在跑就是 running；文件上写着 running 却没有在跑 = interrupted（程序关过） */
    private static String effectiveStatus(BrowserBatchState state, BrowserBatches.Running running) {
        if (running != null) return "running";
        return BrowserBatchState.RUNNING.equals(state.status) || !state.finished() ? "interrupted" : state.status;
    }

    // ==================== 总确认卡 ====================

    /** 卡片上的话：流程、行数、站点、输入表、结果表放哪，以及危险点击现在会怎样 */
    private String cardText(BrowserBatchState state, BrowserBatchInput input, BrowserFlow flow, boolean resuming) {
        StringBuilder sb = new StringBuilder();
        sb.append(resuming ? "续跑批量作业 " : "批量作业 ").append(resuming ? state.id + "：" : "").append("流程「").append(flow.name).append("」（").append(flow.id).append("），");
        if (resuming) sb.append(state.remaining()).append(" 行没跑过（做完 ").append(state.count(BrowserBatchState.ROW_COMPLETED)).append("、失败 ")
                .append(state.count(BrowserBatchState.ROW_FAILED)).append("、超时 ").append(state.count(BrowserBatchState.ROW_TIMEOUT)).append("、中断 ")
                .append(state.count(BrowserBatchState.ROW_ABORTED)).append("，这些不重做）");
        else sb.append(input.rows.size()).append(" 行");
        sb.append("，站点 ").append(flow.site.isEmpty() ? "（流程没有关联站点档案）" : "「" + flow.site + "」");
        sb.append("，输入表 ").append(input.fileName).append("，结果表 ").append(state.resultFile);
        sb.append("。").append(dangerLine());
        return sb.toString();
    }

    /** 危险点击那一句（卡上写明现在是哪一种） */
    private String dangerLine() {
        if (dangerAllowed()) return "本会话处在「自动批准 / 完全授权」：流程里写了 userConfirmed=true 的危险点击会直接执行，不逐行再问";
        return "流程里的危险点击默认不放行（所在的行按失败记）；要放行，先把会话切到「自动批准 / 完全授权」再开跑";
    }

    private boolean dangerAllowed() {
        if (gate == null) return false;
        if (gate.sessionAutoApprove()) return true;
        try { return gate.effectiveMode() == com.minion.core.security.permission.PermissionContext.Mode.BYPASS; }
        catch (RuntimeException notKnown) { return false; }
    }

    /** 确认卡上代表这一批的那一件「工具」：只用来问用户，不执行（和危险点击的卡一个做法） */
    private static Tool card(final String what) {
        return new Tool() {
            @Override public String name() { return "BrowserBatch"; }
            @Override public String description() { return "批量作业确认（只用于确认）"; }
            @Override public JsonObject schema() { return new JsonObject(); }
            @Override public boolean isHighRisk(JsonObject args) { return true; }
            @Override public String riskDetail(JsonObject args) { return what; }
            @Override public ToolResult execute(JsonObject args) { throw new IllegalStateException("这次操作只用于确认，不执行"); }
        };
    }

    // ==================== 小件 ====================

    /** 流程内容的指纹：规范化之后的 JSON 去掉更新时间（同一个流程存了两回、只改了更新时间，续跑照样认） */
    static String flowDigest(BrowserFlow flow) {
        JsonObject json = new JsonParser().parse(BrowserJsonStore.PRETTY.toJson(flow)).getAsJsonObject();
        json.remove("updatedAt");
        return BrowserBatchInput.digestOf(json.toString());
    }

    private static String newId() {
        return "b-" + STAMP.format(LocalDateTime.now()) + "-" + UUID.randomUUID().toString().substring(0, 4);
    }

    /** 占一个文件夹名（撞了往后加序号）：这一批每一行的输出和失败截图都放在它里面 */
    private static Path reserve(Path parent, String base) throws IOException {
        Files.createDirectories(parent);
        for (int attempt = 0; ; attempt++) {
            if (attempt > 999) throw new IOException("批量作业的文件夹一直建不出来：" + parent.resolve(base));
            Path candidate = parent.resolve(attempt == 0 ? base : base + "-" + (attempt + 1));
            try { Files.createDirectory(candidate); return candidate; }
            catch (FileAlreadyExistsException taken) { /* 换下一个序号 */ }
        }
    }

    /** 结果表旁边那个同名文件夹（续跑时每一行的输出接着往里放） */
    private static Path rowsDirOf(String resultFile) {
        Path file = Paths.get(resultFile);
        String name = file.getFileName().toString();
        return file.resolveSibling(stripCsv(name));
    }

    private static String stripCsv(String name) { return name.toLowerCase(java.util.Locale.ROOT).endsWith(".csv") ? name.substring(0, name.length() - 4) : name; }

    private static String text(JsonObject o, String key) {
        if (o == null) return "";
        com.google.gson.JsonElement v = o.get(key);
        return v == null || v.isJsonNull() || !v.isJsonPrimitive() ? "" : v.getAsString().trim();
    }

    private static boolean flag(JsonObject o, String key) {
        if (o == null) return false;
        com.google.gson.JsonElement v = o.get(key);
        try { return v != null && v.isJsonPrimitive() && v.getAsBoolean(); }
        catch (RuntimeException notAFlag) { return false; }
    }

    private static String clip(String text, int max) {
        if (text == null) return "";
        return text.length() <= max ? text : text.substring(0, max) + "…";
    }

    private static String firstLine(String text) {
        if (text == null) return "";
        int nl = text.indexOf('\n');
        return clip(nl >= 0 ? text.substring(0, nl) : text, 120);
    }
}
