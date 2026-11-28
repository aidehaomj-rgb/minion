package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.llm.ImagePart;
import com.minion.core.llm.LlmClient;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/**
 * 意图守卫在回合里的接线（路线图 T16）：异步检查的发起与采纳、注入请求的 HINT 文本、GATE 的武装与解除。
 * 默认 OFF；超时、异常、没有结论一律按“无歧义”处理，绝不阻塞主流程。AgentLoop 只在几个安全点各调一行。
 */
final class IntentGate {
    /** 用户明示“直接做”：结论只留提示，不武装闸门。 */
    private static final Pattern GO_AHEAD = Pattern.compile("直接做|直接执行|直接开始|直接动手|不用确认|无需确认|不需要确认|不必确认|别再问|不要问");
    /** 这些工具本身就是澄清或计划流程的一部分：闸门永远放行，它们成功即视为用户已表态。 */
    private static final List<String> CLARIFYING = Arrays.asList("AskUserQuestion", "EnterPlanMode", "ExitPlanMode");
    private static final long DEFAULT_TIMEOUT_MS = 3000;

    private volatile IntentGuard.Mode mode = IntentGuard.Mode.OFF;
    private volatile long timeoutMs = DEFAULT_TIMEOUT_MS;
    private volatile ExecutorService pool;
    private volatile boolean closed;
    /** 本轮输入的异步分类；只有交互式新任务才会用到它的结论（见 adopt） */
    private volatile Future<IntentGuard.Verdict> check;
    private volatile long turnSequence, armedTurn = Long.MIN_VALUE;
    /** 本轮输入附带的图片，随通知带给界面，供“停止并进入计划模式”原样重发 */
    private volatile List<ImagePart> images = Collections.<ImagePart>emptyList();
    /** 本任务持续注入请求的提示（HINT 与 GATE 共用）；用户澄清或新任务开始即清除 */
    private volatile String hint;
    /** GATE：用户澄清或明示“直接做”之前，有副作用的工具在前置检查处返回可操作的错误 */
    private volatile boolean armed;
    private volatile String questions = "";

    /** 三档：OFF / HINT / GATE。换档即解除闸门；切回 OFF 时连同残留的提示一起清掉。 */
    void configure(String modeValue, long timeoutMillis) {
        timeoutMs = timeoutMillis <= 0 ? DEFAULT_TIMEOUT_MS : Math.min(timeoutMillis, DEFAULT_TIMEOUT_MS);
        mode = IntentGuard.mode(modeValue);
        if (mode == IntentGuard.Mode.OFF) reset(); else armed = false;
    }

    boolean armed() { return armed; }
    String hint() { return hint; }
    List<ImagePart> images() { return images; }

    /** 交互式输入到达后异步发起检查（UserPromptSubmit Hook 通过之后）。定时回合、沿用到原任务的续接、
     *  预筛不通过的输入不发请求；闸门武装期间用户的下一条话一律当作澄清——再判只会让闸门反复重新武装。 */
    void beginTurn(String input, List<ImagePart> images, LlmClient llm, boolean scheduledTurn, boolean sameTask) {
        discard();
        turnSequence++;
        this.images = images == null || images.isEmpty() ? Collections.<ImagePart>emptyList() : new ArrayList<ImagePart>(images);
        if (closed || mode == IntentGuard.Mode.OFF || scheduledTurn || sameTask || armed || !IntentGuard.shouldClassify(input)) return;
        final long timeout = timeoutMs;
        try { check = pool().submit(() -> new IntentGuard(llm, timeout).classify(input)); }
        catch (RejectedExecutionException shutdown) { check = null; }
    }

    /** 采纳检查的结论：新任务才用结论，同一任务里用户之后说的任何话都算澄清。返回要通知界面的结论（null=不用通知）。
     *  计划模式回合本来就在只读规划：提示照给模型，但不再给建议条、也不武装闸门（否则会拦住 ExitPlanMode）。 */
    IntentGuard.Verdict adopt(boolean newTask, String input, boolean planTurn) {
        if (!newTask) {
            discard();
            if (armed && armedTurn != turnSequence) clarified();   // 用户在对话里回了话
            return null;
        }
        Future<IntentGuard.Verdict> pending = check; check = null;   // 先取走：reset() 会取消还没被采纳的检查
        reset();
        if (pending == null) return null;
        IntentGuard.Verdict verdict;
        try { verdict = pending.get(timeoutMs, TimeUnit.MILLISECONDS); }   // 分类自身带同样的硬超时，这里只是兜底
        catch (TimeoutException e) { pending.cancel(true); return null; }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); pending.cancel(true); return null; }
        catch (ExecutionException | CancellationException e) { return null; }
        if (verdict == null || !verdict.suggestPlan()) return null;
        hint = "[意图检查] " + hintBody(verdict);
        if (mode == IntentGuard.Mode.GATE && verdict.ambiguous && !planTurn && !GO_AHEAD.matcher(input == null ? "" : input).find()) {
            armed = true; questions = IntentGuard.join(verdict.questions); armedTurn = turnSequence;
        }
        return planTurn ? null : verdict;
    }

    static String hintBody(IntentGuard.Verdict verdict) {
        StringBuilder out = new StringBuilder();
        if (verdict.ambiguous) {
            out.append("这条请求可能有会导致返工的歧义。");
            if (!verdict.missing.isEmpty()) out.append("可能缺失：").append(IntentGuard.join(verdict.missing)).append("。");
            out.append("如确属关键，请先用 AskUserQuestion 向用户确认（每次一问，选择题优先）；否则采用合理默认，并在回复开头用一句话说明所做假设。");
        }
        if (verdict.complex) {
            if (out.length() > 0) out.append(' ');
            out.append("这条任务可能跨多个文件或多个阶段：先给出简短的分步计划再动手，范围不明时先确认。");
        }
        return out.toString();
    }

    /** GATE 武装期间：有副作用的工具在权限门禁之前被拦下——用户不该先被要求确认一个随后会被拒的操作。
     *  只读工具与澄清类工具照常放行；不改 ConfirmGate 的任何分类。 */
    boolean blocks(String tool, JsonObject args) {
        return armed && !CLARIFYING.contains(tool) && !ToolExecutionGuard.readOnly(tool, args);
    }

    /** 拦截时返回给模型的说明：告诉它下一步该做什么，而不是只说“不行”。 */
    String refusal() {
        return "意图守卫：任务开始前检测到未澄清的歧义，有副作用的操作暂不执行。"
                + (questions.isEmpty() ? "" : "可参考的问题：" + questions + "。")
                + "请先调用 AskUserQuestion 向用户确认（每次一问，选择题优先），或由用户明示“直接做”后再执行。本工具未执行。";
    }

    /** 工具成功返回后调用：澄清类工具成功即视为用户已表态（含提问走了问题台账缓存、没经 answerAskUser 的情况）。 */
    void noteResult(String tool, boolean ok) { if (ok && CLARIFYING.contains(tool)) clarified(); }

    /** 用户已澄清：回答了提问、进入或提交了计划、或闸门武装期间发来了任何补充。 */
    void clarified() { armed = false; hint = null; }

    /** 取消还没被采纳的检查（中断、切模式）。 */
    void discard() {
        Future<IntentGuard.Verdict> pending = check; check = null;
        if (pending != null) pending.cancel(true);
    }

    void close() {
        closed = true;
        reset();
        ExecutorService executor = pool; pool = null;
        if (executor != null) executor.shutdownNow();
    }

    private void reset() { discard(); clarified(); questions = ""; }

    private synchronized ExecutorService pool() {
        if (pool == null) {
            pool = Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "minion-intent-guard");
                t.setDaemon(true);
                return t;
            });
        }
        return pool;
    }
}
