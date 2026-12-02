package com.minion.core.llm;

import com.minion.core.diagnostics.DiagnosticLog;

import java.util.List;

/**
 * 侧路请求通道（开发说明 v2.4 §1.6）：压缩摘要、标题生成、记忆召回等辅助调用统一入口。
 *
 * <p>约束：最大重试 2 次（辅助请求不放大重试）；限流/过载类错误立即放弃（侧路不值得等）；
 * 任何失败只告警返回 null，<b>绝不中断主循环</b>。usage/成本由底层客户端既有统计路径计入
 * （CostTracker 的 side 标记随 §1.1 批量接线）。
 */
public final class SideQuery {

    public static final int MAX_RETRIES = 2;

    private SideQuery() { }

    /** 一次侧路补全的结果：text 为 null 表示失败；cancelled 表示失败原因是用户中断（停止按钮 / 子 agent 被取消）。 */
    public static final class Outcome {
        public final String text;
        public final boolean cancelled;
        Outcome(String text, boolean cancelled) { this.text = text; this.cancelled = cancelled; }
    }

    /**
     * 执行一次侧路补全；purpose 仅用于诊断日志归因。
     * 返回 null = 侧路失败（调用方按各自降级路径处理，不得抛出）。
     */
    public static String complete(LlmClient llm, List<Message> messages, String systemPrompt, String purpose) {
        return completeTracked(llm, messages, systemPrompt, purpose).text;
    }

    /**
     * 同 {@link #complete}，另把“用户中断”与普通失败分开返回：由多段侧路请求组成的操作（上下文压缩）
     * 据此整项放弃。
     * 2026-12-02 内网实测：停止按钮只取消了当前这一个请求，这里把“已取消”当成普通网络错误又重试一次，
     * 新请求照发；压缩各段的递归也不看停止标志——按了停止还要等整棵压缩树跑完（十几分钟）才停。
     */
    public static Outcome completeTracked(LlmClient llm, List<Message> messages, String systemPrompt, String purpose) {
        for (int attempt = 1; attempt <= MAX_RETRIES; attempt++) {
            try {
                return new Outcome(llm.completeChat(messages, systemPrompt), false);
            } catch (LlmException e) {
                boolean cancelled = isCancelled(e);
                boolean giveUp = cancelled || attempt == MAX_RETRIES || !isWorthRetry(e);
                if (giveUp) {
                    if (cancelled) DiagnosticLog.info("sidequery", purpose + " 侧路请求已被用户中断，不再重试");
                    else DiagnosticLog.warn("sidequery", purpose + " 侧路请求失败（第 " + attempt + " 次，放弃）: "
                            + e.getMessage());
                    return new Outcome(null, cancelled);
                }
            } catch (RuntimeException unexpected) {
                DiagnosticLog.warn("sidequery", purpose + " 侧路请求异常（放弃）: " + unexpected.getMessage());
                return new Outcome(null, Thread.currentThread().isInterrupted());
            }
        }
        return new Outcome(null, false);   // 不可达
    }

    /** 用户中断：底层把取消归为 CANCELLED（不可重试）；执行线程本身被打断（子 agent 被取消）同样算 */
    static boolean isCancelled(LlmException e) {
        return LlmRecovery.classify(e) == LlmRecovery.Category.CANCELLED || Thread.currentThread().isInterrupted();
    }

    /** 限流/过载立即放弃：侧路请求没有等的价值（规格 §1.2 辅助请求不放大重试） */
    private static boolean isWorthRetry(LlmException e) {
        return e.type != LlmException.Type.RATE_LIMIT
                && e.httpCode != 529
                && e.type != LlmException.Type.AUTH;   // 401/403 直接配置错误，重试无意义
    }
}
