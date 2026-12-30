package com.minion.core.tools.browser;

import com.minion.core.tools.ToolResult;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 一个 minion 会话绑定的页签。同一会话的 5 个浏览器工具共用一个 handle（每次建工具注册表时新建），
 * 所以两个 Agent 各自 switch_tab 时互不抢页签：谁切的页签归谁，另一个仍停在原来的页签上。
 *
 * <p>没有显式切换过时，第一次调用会绑定当时的默认页签；绑定的页签被关掉后自动解绑，
 * 下一次调用回到默认页签。开着专属页签（tools.json 的 browser.tabLeaseAutoCreate）时第一次要改页面的调用拿到的是
 * 这个对话自己的专属页签（登记在页签租约表里），解绑之后下一次调用也是另建专属页签，不回共用的默认页签
 * （浏览器对标优化 P0-1，2026-12-25）。</p>
 *
 * <p>运行面板上的步骤标记（内网浏览器方案 BR14）：这个会话的 5 个浏览器工具每次调用都经 {@link #around} 进出——
 * 进来记一步、出去不管成败都结束它。主 Agent 和它派出的 browser 子 Agent 共用同一个句柄，所以两边做过的步骤面板上都看得到。
 * 只记动作名、成败、用时，不记参数值；都在内存里，minion 重启就没有了。</p>
 *
 * <p>嵌套（内网浏览器方案 BR16）：{@code flow_run} 里面每一步调的还是这几个工具，所以一步会套在一步里面。里面那一步的名字带上外面的
 * （「flow_run &gt; click」），它结束之后「正在跑的」回到包着它的那一步——流程还在跑，面板上不能显示成空闲。</p>
 */
public final class BrowserTabHandle {
    private volatile String targetId = "";
    private volatile boolean bound;

    /** 已绑定的页签；没绑定为空串 */
    public String targetId() { return targetId; }

    public boolean bound() { return bound; }

    public void bind(String id) {
        targetId = id == null ? "" : id;
        bound = !targetId.isEmpty();
    }

    public void reset() {
        targetId = "";
        bound = false;
        provisional = false;
        provisionalTarget = "";
    }

    // ==================== 归属与临时绑定（浏览器对标优化 P0-1，2026-12-25） ====================

    /** 这个句柄登记给了哪个 minion 会话（BrowserManager.bindTabHandle 写；没有会话号的是空串）：页签租约、用户接管的作用域都按它算 */
    private volatile String ownerKey = "";
    /** 现在的绑定只是临时落在共用的默认页签上（这个对话还没动过页面）：第一次要改页面时换成它自己的专属页签 */
    private volatile boolean provisional;
    private volatile String provisionalTarget = "";

    /** 这个句柄属于哪个会话；没登记过是空串 */
    public String ownerKey() { return ownerKey; }

    /** 登记这个句柄属于哪个 minion 会话（BrowserManager 建工具时调） */
    public void own(String sessionId) { ownerKey = sessionId == null ? "" : sessionId.trim(); }

    /** 2.4.46 委托批：实际拿这个句柄下命令的是谁。内置 browser 子 Agent 继承父页面租约时归属是父会话、actor 是子会话；
     *  没设过是空串，这时 actor 就是归属自己（主会话的句柄、普通子 Agent 的句柄都这样） */
    private volatile String actorKey = "";

    /** 实际下命令的是谁：没单独设过就是归属会话本身 */
    public String actorKey() { return actorKey.isEmpty() ? ownerKey : actorKey; }

    /** 登记实际下命令的是谁（BrowserPlugin 给委托子的句柄设；传 null 清掉，回到「actor 就是归属」） */
    public void actor(String id) { actorKey = id == null ? "" : id.trim(); }

    /** 现在是不是临时绑在共用的默认页签上 */
    public boolean provisional() { return provisional; }

    /** 临时绑定时的那个页签 */
    public String provisionalTarget() { return provisionalTarget; }

    /** 临时绑在共用的默认页签上 */
    void provisional(String targetId) { provisional = true; provisionalTarget = targetId == null ? "" : targetId; }

    /** 取消临时绑定标记（换到专属页签、或者显式切到别的页签之后） */
    void provisional(boolean value) { if (!value) { provisional = false; provisionalTarget = ""; } }

    // ==================== 步骤标记（内网浏览器方案 BR14） ====================

    /** 最近保留多少步 */
    static final int RECENT_STEPS = 20;
    private static final int MAX_LABEL = 24;

    /** 正在跑的一步：工具进来时开始、出去时结束（不管成败） */
    public static final class Step {
        private final String label;
        private final long startedAt = System.currentTimeMillis();
        /** 这一步开始时正在跑的那一步（流程里的步骤套在 flow_run 里面）；不嵌套 = null */
        private final Step outer;
        Step(String label, Step outer) { this.label = label; this.outer = outer; }
        public String label() { return label; }
        public long startedAt() { return startedAt; }
    }

    private volatile Step inFlight;
    private final List<String> recent = new ArrayList<String>();

    /** 工具调用的入口：记一步 → 跑 → 不管成败都结束这一步。没有句柄（测试里的固定用法、旧的构造）就原样调，什么都不记 */
    public static ToolResult around(BrowserTabHandle handle, String label, java.util.concurrent.Callable<ToolResult> action) throws Exception {
        if (handle == null) return action.call();
        Step step = handle.begin(label);
        boolean ok = false;
        try {
            ToolResult out = action.call();
            ok = out != null && out.ok;
            return out;
        } finally { handle.end(step, ok); }
    }

    /** 动作名是模型给的一串字：只留小写字母、数字、下划线，最长 24 个字符，别的字符都扔掉，扔空了叫 other */
    public static String safeLabel(String raw) {
        if (raw == null) return "other";
        StringBuilder sb = new StringBuilder();
        for (char c : raw.toLowerCase(Locale.ROOT).toCharArray()) {
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_') sb.append(c);
            if (sb.length() >= MAX_LABEL) break;
        }
        return sb.length() == 0 ? "other" : sb.toString();
    }

    /** 开始一步。已经有一步在跑（流程里的步骤套在 flow_run 里面）时，这一步的名字写成「外面的 > 里面的」，并记下包着它的那一步 */
    private synchronized Step begin(String label) {
        Step step = new Step(inFlight == null ? label : inFlight.label + " > " + label, inFlight);
        inFlight = step;
        return step;
    }

    private synchronized void end(Step step, boolean ok) {
        // 嵌套的一步结束了，回到包着它的那一步（流程里的一步做完，flow_run 还在跑）；最外面的一步结束才是没有在跑的
        if (inFlight == step) inFlight = step.outer;
        recent.add(step.label + (ok ? " ✓ " : Thread.currentThread().isInterrupted() ? " ✗ 已中断 " : " ✗ ")
                + String.format(Locale.ROOT, "%.1f", (System.currentTimeMillis() - step.startedAt) / 1000.0) + "s");
        if (recent.size() > RECENT_STEPS) recent.remove(0);
    }

    /** 这个会话此刻正在跑的浏览器动作；没有就 null（只读一个字段，界面线程上调也不卡） */
    public Step inFlight() { return inFlight; }

    /** 最近 20 步的摘要「动作 ✓ 用时」，新的在后；给的是一份拷贝 */
    public synchronized List<String> recentSteps() { return new ArrayList<String>(recent); }
}
