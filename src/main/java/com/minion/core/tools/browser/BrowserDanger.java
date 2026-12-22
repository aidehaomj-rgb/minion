package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.ToolArguments;
import com.minion.core.tools.confirm.ConfirmGate;

import java.io.IOException;

/**
 * 危险动作把关（内网浏览器方案 BR8，2026-12-15）：点击之前先探一下目标（{@link BrowserSession#dangerProbeSelector} /
 * {@link BrowserSession#dangerProbeRef}，只读），命中 browser.dangerousPatterns 的点击要两样都齐才执行：
 * 模型带 userConfirmed=true，并且用户在确认卡上点了同意（{@link ConfirmGate}，按会话的那一扇门——所以放在工具层，不放在各会话共用的 BrowserSession 里）。
 * 没有确认通道（后台子 Agent、命令行无界面）时确认门自己会拒绝，这里把话说清楚。
 */
final class BrowserDanger {
    private BrowserDanger() { }

    /** 命中的危险动作：控件上的文字、命中的是哪个字样 / 选择器 */
    static final class Hit {
        final String text, pattern;
        /** true = 命中的是 css= 选择器；false = 命中的是可见文字里的字样 */
        final boolean selector;
        final boolean submission;
        Hit(String text, String pattern, boolean selector) { this(text, pattern, selector, false); }
        Hit(String text, String pattern, boolean selector, boolean submission) {
            this.text = text; this.pattern = pattern; this.selector = selector; this.submission = submission;
        }
    }

    /** 探测结果里有没有命中；没命中 = null。清单里的选择器不合法抛 IOException（明确未执行，不猜） */
    static Hit hit(JsonObject probe) throws IOException {
        if (probe == null) return null;
        if (!BrowserReliability.bool(probe, "executed")) {
            String error = BrowserReliability.text(probe, "error");
            if (error.startsWith("selector:"))
                throw new BrowserSession.NotDispatched("browser.dangerousPatterns 里的选择器「" + error.substring("selector:".length())
                        + "」不合法；未执行。请改成合法的 CSS 选择器（css= 开头的那一项）");
            return null;   // 没选到元素：后面的动作自己会报它的问题
        }
        String word = BrowserReliability.text(probe, "hitText"), selector = BrowserReliability.text(probe, "hitSelector");
        boolean submission = BrowserReliability.bool(probe, "submission");
        if (word.isEmpty() && selector.isEmpty() && !submission) return null;
        String text = BrowserReliability.text(probe, "text");
        if (submission && word.isEmpty() && selector.isEmpty())
            return new Hit(text.isEmpty() ? "提交表单" : text, "原生表单提交", false, true);
        return new Hit(text, word.isEmpty() ? selector : word, word.isEmpty(), submission);
    }

    /**
     * 把关。url = 当前页面的地址（卡片上说明在哪里点）；args = 这次调用的参数（看 userConfirmed）；gate = 本会话的确认门（没有就 null）
     */
    static void guard(String url, Hit hit, JsonObject args, ConfirmGate gate) throws IOException {
        guard(url, hit, args, gate, "browser.dangerousPatterns");
    }

    /**
     * 同上，说清命中的是哪一份清单：{@code source} 是「browser.dangerousPatterns」或者「站点档案「办公OA（oa）」的 denyClickText」
     * （内网浏览器方案 BR15：站点档案里的不要点的字样走同一道确认，卡片上写明是这个站点的规矩）。
     */
    static void guard(String url, Hit hit, JsonObject args, ConfirmGate gate, String source) throws IOException {
        String what = "在 " + (url.isEmpty() ? "当前页面" : url) + " 点击「" + hit.text + "」（命中 " + source + " 的"
                + (hit.selector ? "选择器「" : "字样「") + hit.pattern + "」）";
        String batch = BrowserBatchScope.current();   // 批量作业的一行（内网浏览器方案 BR17）：话说清是批量，判定不变
        boolean unattended = BrowserUnattended.on();  // 计划任务回合里（内网浏览器方案 BR18）：没有人可问，不弹卡
        if (!ToolArguments.bool(args, "userConfirmed", false))
            throw new BrowserSession.NotDispatched("危险动作未执行：" + what + "。" + (unattended ? UNATTENDED_STEP_HINT : batch == null
                    ? "先向用户说明并取得同意，再带 userConfirmed=true 重新调用（会弹确认卡，由用户决定）" : BATCH_STEP_HINT));
        if (gate == null)
            throw new BrowserSession.NotDispatched("危险动作未执行：" + what + "。这个会话没有用户确认通道");
        // 无人值守的那一次在「问 = 拒」的作用域里问：规则本来就放行的（会话处在自动批准 / 完全授权）照旧放行，要问用户的不弹卡
        boolean allowed = unattended
                ? ConfirmGate.<Boolean>nonInteractive(() -> Boolean.valueOf(gate.check(card(what), new JsonObject())))
                : gate.check(card(what), new JsonObject());
        if (!allowed)
            throw new BrowserSession.NotDispatched("危险动作被拒绝：" + what + "。" + (unattended ? UNATTENDED_REFUSED : batch == null
                    ? "用户没有确认，或者当前运行环境没有确认通道（后台子 Agent 的危险点击一律不执行）" : BATCH_REFUSED));
    }

    /** 计划任务回合里、这一步没写 userConfirmed 时的话 */
    static final String UNATTENDED_STEP_HINT = "计划任务里没有人可问：这个点击不执行（流程里写上 userConfirmed=true、并且会话处在「自动批准 / 完全授权」才会执行；"
            + "否则这一轮按失败记）";
    /** 计划任务回合里、确认门没放行时的话 */
    static final String UNATTENDED_REFUSED = "计划任务无人值守、不弹确认卡：危险点击不执行（这一轮按失败记）。"
            + "确有需要：把会话切到「自动批准 / 完全授权」，或者到会话里手动做这一步";

    /** 批量作业里、流程这一步没写 userConfirmed 时的话 */
    static final String BATCH_STEP_HINT = "批量作业不逐行停下来问：流程里这个点击要先经用户同意写上 userConfirmed=true（flow_save 时用户在确认卡上看过），"
            + "会话还要处在「自动批准 / 完全授权」，才会执行；否则所在的行按失败记";
    /** 批量作业里、确认门没放行时的话 */
    static final String BATCH_REFUSED = "批量作业不逐行弹确认卡：危险点击默认不放行（这一行按失败记）。"
            + "确有需要：把会话切到「自动批准 / 完全授权」再跑，或者把这一行拿出来单独处理";

    /** 这一次命中的字样是哪一份清单上的：字样（不是选择器）在当前站点的 denyClickText 里就算站点档案的，其余算 browser.dangerousPatterns 的 */
    static String sourceOf(Hit hit, BrowserSite site) {
        if (hit != null && hit.submission && "原生表单提交".equals(hit.pattern)) return "原生表单提交";
        if (hit != null && !hit.selector && site != null)
            for (String word : site.denyClickText) if (word != null && word.equalsIgnoreCase(hit.pattern))
                return "站点档案「" + site.title() + "」的 denyClickText";
        return "browser.dangerousPatterns";
    }

    /** 确认卡上代表这次操作的那一件「工具」：只用来问用户，不执行（和计划任务扩展授权的清单卡一个做法）。
     *  站点档案的 site_save 也用它问（内网浏览器方案 BR15）——都是「改了以后哪些点击要确认」的事 */
    static Tool card(final String what) {
        return new Tool() {
            @Override public String name() { return "BrowserAction"; }
            @Override public String description() { return "浏览器操作确认（只用于确认）"; }
            @Override public JsonObject schema() { return new JsonObject(); }
            @Override public boolean isHighRisk(JsonObject args) { return true; }
            @Override public String riskDetail(JsonObject args) { return what; }
            @Override public ToolResult execute(JsonObject args) { throw new IllegalStateException("这次操作只用于确认，不执行"); }
        };
    }
}
