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
 * 下一次调用回到默认页签。</p>
 *
 * <p>运行面板上的步骤标记（内网浏览器方案 BR14）：这个会话的 5 个浏览器工具每次调用都经 {@link #around} 进出——
 * 进来记一步、出去不管成败都结束它。主 Agent 和它派出的 browser 子 Agent 共用同一个句柄，所以两边做过的步骤面板上都看得到。
 * 只记动作名、成败、用时，不记参数值；都在内存里，minion 重启就没有了。</p>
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
    }

    // ==================== 步骤标记（内网浏览器方案 BR14） ====================

    /** 最近保留多少步 */
    static final int RECENT_STEPS = 20;
    private static final int MAX_LABEL = 24;

    /** 正在跑的一步：工具进来时开始、出去时结束（不管成败） */
    public static final class Step {
        private final String label;
        private final long startedAt = System.currentTimeMillis();
        Step(String label) { this.label = label; }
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

    private synchronized Step begin(String label) {
        Step step = new Step(label);
        inFlight = step;
        return step;
    }

    private synchronized void end(Step step, boolean ok) {
        if (inFlight == step) inFlight = null;
        recent.add(step.label + (ok ? " ✓ " : Thread.currentThread().isInterrupted() ? " ✗ 已中断 " : " ✗ ")
                + String.format(Locale.ROOT, "%.1f", (System.currentTimeMillis() - step.startedAt) / 1000.0) + "s");
        if (recent.size() > RECENT_STEPS) recent.remove(0);
    }

    /** 这个会话此刻正在跑的浏览器动作；没有就 null（只读一个字段，界面线程上调也不卡） */
    public Step inFlight() { return inFlight; }

    /** 最近 20 步的摘要「动作 ✓ 用时」，新的在后；给的是一份拷贝 */
    public synchronized List<String> recentSteps() { return new ArrayList<String>(recent); }
}
