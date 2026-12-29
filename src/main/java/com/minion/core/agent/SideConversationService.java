package com.minion.core.agent;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 旁路只读问答（组合 A P0-1）：{@code /btw <问题>} 的独立通道。
 *
 * <p>它只在<b>自己的线程</b>上发一次<b>不带任何工具</b>的纯文本模型请求，不碰主线的消息历史、不碰会话的串行队列、
 * 不取消在途的流与工具、不触发空闲续接（ParentResume），所以主线正在跑的时候也能用。
 *
 * <ul>
 *   <li><b>只读边界</b>：请求里没有 tools 数组（{@link Channel} 的实现只用 {@code completeChat}），
 *       写工具、危险 Bash、审批改动在旁路通道里根本不存在；</li>
 *   <li><b>不写主线</b>：旁路的提问与回答只经 {@link Reply} 回显（界面既有的命令回复行），
 *       不进 {@code session.messages}、不落会话 JSONL 的主对话轮次；</li>
 *   <li><b>自己的超时与清理</b>：到点取消在途请求并给一句可读的话；失败只影响旁路通道。</li>
 * </ul>
 *
 * <p>纯逻辑、无 JavaFX 依赖：通道、背景快照、回显口都是注入的。
 */
public final class SideConversationService {

    /** 空 {@code /btw} 的用法提示（与接线前的文案逐字一致） */
    public static final String USAGE = "用法: /btw <旁支问题>（不打断主线）";
    /** 开关关闭（或未接线）时的占位提示：必须与接线前逐字一致 */
    public static final String NOT_AVAILABLE =
            "旁支提问请使用 task 工具（mode=explore）或 AgentControl side_query：\n/btw 的独立通道随 §8.1 接线";

    /** 旁支问题长度上限（与既有的 side_query 同口径） */
    public static final int MAX_QUESTION_CHARS = 12000;
    /** 主线背景快照的长度上限：只带目标与必要背景，不带整段历史 */
    public static final int MAX_BACKGROUND_CHARS = 6000;
    /** 单次旁路问答的墙钟上限（毫秒） */
    public static final long DEFAULT_TIMEOUT_MS = 120000L;
    /** 同时在途的旁路问答上限：超了直接给一句可读的话，不排队堆积 */
    public static final int MAX_IN_FLIGHT = 2;
    /** 回显正文的长度上限：旁路回答只是参考，不该把聊天区刷满 */
    static final int MAX_ANSWER_CHARS = 4000;
    /** 失败原因的长度上限：只给一句可读的话 */
    static final int MAX_ERROR_CHARS = 200;

    /**
     * 旁路模型通道：一次请求只带文本、<b>不带任何工具</b>。实现方自己持有连接，
     * 不得读写主线消息历史、不得触发续接。
     */
    public interface Channel {
        /** 打开一次旁路请求；{@code background} 是只读的主线目标/必要背景快照 */
        Call open(String question, String background) throws Exception;

        /** 一次在途的旁路请求 */
        interface Call {
            /** 阻塞到有答案；实现方自己负责把连接收干净 */
            String await() throws Exception;

            /** 取消在途请求并释放连接（超时、进程收尾时调用；可重复调用） */
            void cancel();
        }
    }

    /** 主线目标与必要背景的只读快照（不引用主线消息历史） */
    public interface Background {
        String snapshot();
    }

    /** 结果回显口：界面既有的命令回复行（不进 LLM 历史） */
    public interface Reply {
        void show(String text);
    }

    private final Channel channel;
    private final Background background;
    private final Reply reply;
    private final long timeoutMs;
    private final java.util.function.BooleanSupplier enabled;
    private final AtomicInteger inFlight = new AtomicInteger();

    public SideConversationService(Channel channel, Background background, Reply reply) {
        this(channel, background, reply, DEFAULT_TIMEOUT_MS, () -> true);
    }

    public SideConversationService(Channel channel, Background background, Reply reply,
                                   long timeoutMs, java.util.function.BooleanSupplier enabled) {
        if (channel == null) throw new IllegalArgumentException("旁路通道不能为空");
        if (reply == null) throw new IllegalArgumentException("回显口不能为空");
        this.channel = channel;
        this.background = background == null ? () -> "" : background;
        this.reply = reply;
        this.timeoutMs = timeoutMs > 0 ? timeoutMs : DEFAULT_TIMEOUT_MS;
        this.enabled = enabled == null ? () -> true : enabled;
    }

    /** 当前在途的旁路问答数（测试与诊断用） */
    public int inFlight() { return inFlight.get(); }

    /**
     * {@code /btw <问题>} 的命令入口：返回<b>立即</b>回显的那一句。
     *
     * <ul>
     *   <li>没有问题 → 用法；</li>
     *   <li>开关关闭 → 接线前的占位提示（逐字）；</li>
     *   <li>否则在旁路线程上发起请求，立即返回一句「已发出」，结果稍后经 {@link Reply} 回显。</li>
     * </ul>
     */
    public String command(String question) {
        String q = question == null ? "" : question.trim();
        if (q.isEmpty()) return USAGE;
        if (!enabled.getAsBoolean()) return NOT_AVAILABLE;
        if (q.length() > MAX_QUESTION_CHARS)
            return "旁支问题过长（限 " + MAX_QUESTION_CHARS + " 字符），请精简后再问";
        if (inFlight.get() >= MAX_IN_FLIGHT)
            return "已有 " + MAX_IN_FLIGHT + " 个旁支问题在途，请等它们回完再问";
        start(q);
        return "旁支问题已发出（不打断主线）：" + clip(q, 80);
    }

    /** 发起一次旁路问答；结果与失败都只经 {@link Reply} 回显。返回 false = 没能发起（回显已由 {@link #command} 给过）。 */
    private void start(final String question) {
        inFlight.incrementAndGet();
        final AtomicBoolean settled = new AtomicBoolean(false);
        final Channel.Call[] callRef = new Channel.Call[1];
        final Thread[] watchdogRef = new Thread[1];
        final Thread worker = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    String backgroundText = clip(safeBackground(), MAX_BACKGROUND_CHARS);
                    Channel.Call call = channel.open(question, backgroundText);
                    callRef[0] = call;
                    if (settled.get()) return;   // 打开期间已经判超时：交给 finally 收干净
                    String answer = call.await();
                    if (settled.compareAndSet(false, true)) reply.show(renderAnswer(question, answer));
                } catch (Throwable failed) {
                    if (settled.compareAndSet(false, true)) reply.show(renderFailure(question, failed));
                } finally {
                    closeQuietly(callRef[0]);
                    inFlight.decrementAndGet();
                    Thread watchdog = watchdogRef[0];
                    if (watchdog != null) watchdog.interrupt();
                }
            }
        }, "minion-side-conversation");
        worker.setDaemon(true);
        Thread watchdog = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    Thread.sleep(timeoutMs);
                } catch (InterruptedException woken) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (!settled.compareAndSet(false, true)) return;
                Channel.Call call = callRef[0];
                if (call != null) {
                    try { call.cancel(); } catch (RuntimeException ignored) { }
                }
                worker.interrupt();
                reply.show(renderTimeout(question));
            }
        }, "minion-side-conversation-timeout");
        watchdog.setDaemon(true);
        watchdogRef[0] = watchdog;
        watchdog.start();
        worker.start();
    }

    private String safeBackground() {
        try {
            String text = background.snapshot();
            return text == null ? "" : text;
        } catch (RuntimeException unavailable) {
            return "";   // 背景拿不到不影响旁路问答：只当没有背景
        }
    }

    private static void closeQuietly(Channel.Call call) {
        if (call == null) return;
        try { call.cancel(); } catch (RuntimeException ignored) { }
    }

    // ===== 回显文案（都只进命令回复行，不进 LLM 历史） =====

    static String renderAnswer(String question, String answer) {
        String text = answer == null ? "" : answer.trim();
        if (text.isEmpty()) return "【旁支】" + clip(question, 80) + "\n（模型没有给出内容）";
        return "【旁支】" + clip(question, 80) + "\n" + clip(text, MAX_ANSWER_CHARS);
    }

    static String renderFailure(String question, Throwable failed) {
        String reason = failed == null ? "未知错误"
                : (failed.getMessage() == null || failed.getMessage().trim().isEmpty()
                        ? failed.getClass().getSimpleName() : failed.getMessage());
        // 旁路失败只影响旁路通道：先脱敏再截断，给一句可读的话
        return "【旁支】" + clip(question, 80) + "\n旁支提问失败（主线不受影响）："
                + clip(com.minion.core.llm.ModelErrorAdvisor.mask(reason), MAX_ERROR_CHARS);
    }

    static String renderTimeout(String question) {
        return "【旁支】" + clip(question, 80) + "\n旁支提问超时（主线不受影响）：已取消这次请求，请稍后再问或换个问法";
    }

    private static String clip(String text, int max) {
        if (text == null) return "";
        String flat = text.replace("\r\n", "\n");
        return flat.length() <= max ? flat : flat.substring(0, max) + "…（已截断）";
    }
}
