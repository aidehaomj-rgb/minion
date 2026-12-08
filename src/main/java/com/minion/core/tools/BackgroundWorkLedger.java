package com.minion.core.tools;

/**
 * 后台工作的账本入口：把不属于某个工具的后台工作（子任务、自动化回合、浏览器下载）登记到运行任务账本，
 * 右侧「运行」面板统一查看、一键停止。工具层只认这个接口，不认识 RuntimeJobRegistry；
 * 由 AgentLoop 把它接到会话自己的账本上（{@code AgentLoop.backgroundWorkLedger()}）。
 * 账本不可用时 {@link #started} 返回 null——登记失败只影响「看得到」，不影响工作本身。
 */
public interface BackgroundWorkLedger {
    String RUNNING = "running";
    String WAITING_EXTERNAL = "waiting_external";
    /** 等着核验：执行方说做完了，结果还没被核对 */
    String VERIFYING = "verifying";
    String COMPLETED = "completed";
    String FAILED = "failed";
    String CANCELLED = "cancelled";
    /** 执行状态不明：既不算成功也不算失败，留给人核对 */
    String UNKNOWN = "unknown";

    /**
     * 登记一件后台工作并立即标为 status 所指的状态（进行中用 {@link #RUNNING} / {@link #WAITING_EXTERNAL}）。
     *
     * @param kind 种类，停止时按它分发（child / automation / browser:download …）
     * @param externalId 执行方的标识（子 Agent 的 childId、计划任务 id、下载的 guid），停止时要用
     * @return 票据，之后更新 / 收尾时原样传回；账本不可用时为 null
     */
    Object started(String kind, String description, String externalId, String resultPath, String status, String detail);

    /** 更新进度或收尾：status 是终态（completed / failed / cancelled / unknown）时这件工作就此结束 */
    void update(Object ticket, String status, String resultPath, String detail);
}
