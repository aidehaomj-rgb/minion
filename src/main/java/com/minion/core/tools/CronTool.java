package com.minion.core.tools;

import com.google.gson.JsonObject;
import com.minion.core.agent.AutomationGrants;
import com.minion.core.agent.AutomationText;
import com.minion.core.agent.CronExpr;
import com.minion.core.agent.LocalJobs;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Cron 工具（v2.4 §3.x 定时任务面）：定时 prompt 任务的 add/list/remove——包装既有
 * {@link LocalJobs} 账本（唯一真源：jobs.json 校验/安全工具白名单/启用门控不自动开）。
 * 定时器由宿主 jobClock 驱动（V68 既有 tick 通道），本工具只做登记面。
 * W14：add 可以给标准 5 字段 Cron 时间表（{@code cron}，分 时 日 月 周）；只读数据库查询、内网站点检索、
 * 写交付目录这类扩展授权模型给不了——只能由用户在「自动化」窗口里逐项授予、在确认卡上点过“允许”。
 * WP14：多了 status / history（看状态、下一次触发、最近几次的结局和原因分类）和 cancel（高风险：停当前这一次运行，
 * 要用户确认；只停这一次运行，不停用计划任务）。runNow 不给模型：立即运行只能由用户在「自动化」窗口里点——
 * 要不要允许模型触发已启用的任务得单独评审。cancel 要动调度器：这个运行面没装配调度器时明确回 scheduler_unavailable，不假成功。
 */
public final class CronTool implements Tool {

    /** WP14：停掉一项任务当前的那一次运行（要经调度器：它会去停正在跑的那一轮）。宿主装配了调度器才接得上 */
    public interface Control {
        /** @return 被取消的那条运行；这项任务没有在跑的运行时为 null */
        com.minion.core.agent.AutomationRun cancel(String jobId, String reason) throws Exception;
    }

    /** 未装配调度器的运行面上，要动调度器的动作一律带这个码回来（不假成功） */
    public static final String SCHEDULER_UNAVAILABLE = "scheduler_unavailable";
    static final String RUN_NOW_USER_ONLY = "run_now_user_only";

    private final LocalJobs jobs;
    private final Control control;

    public CronTool(LocalJobs jobs) { this(jobs, null); }

    /** @param control 这个运行面的调度器入口；null = 没装配调度器（一次性的运行面）——cancel 会明确回 scheduler_unavailable */
    public CronTool(LocalJobs jobs, Control control) { this.jobs = jobs;this.control = control; }

    /** 同包测试/宿主访问底层账本（唯一真源） */
    LocalJobs jobs() { return jobs; }

    @Override public String name() { return "Cron"; }

    @Override public String description() {
        return "定时任务登记：add（prompt + intervalMinutes 每隔 N 分钟，或 cron 标准 5 字段时间表「分 时 日 月 周」，如 0 9 * * 1-5）"
                + "/list/status/history/remove/cancel。由本地调度器触发，回合内只能用只读工具；登记后默认停用，要用户在「自动化」窗口启用。"
                + "status / history 看一项任务的状态、下一次触发和最近几次的结局；cancel 停当前这一次运行（要用户确认，不停用任务本身）。"
                + "没有 runNow：立即运行只能由用户操作。只读数据库查询、内网站点检索、写交付目录等扩展能力模型不能自行登记，只能由用户在该窗口里授予";
    }

    @Override public JsonObject schema() {
        return SchemaGenerator.objectSchema("管理定时 prompt 任务",
                new String[]{"action", "id", "title", "prompt", "intervalMinutes", "cron"}, new String[]{"action"});
    }

    @Override public boolean isHighRisk(JsonObject args) {
        String action = text(args, "action").toLowerCase(java.util.Locale.ROOT);
        return "add".equals(action) || "remove".equals(action) || "cancel".equals(action);
    }

    @Override public ToolResult execute(JsonObject args) throws Exception {
        String action = text(args, "action").toLowerCase(java.util.Locale.ROOT);
        if ("add".equals(action)) return add(args);
        if ("list".equals(action)) return list();
        if ("remove".equals(action)) return remove(text(args, "id"));
        if ("status".equals(action)) return status(text(args, "id"));
        if ("history".equals(action)) return history(text(args, "id"));
        if ("cancel".equals(action)) return cancel(text(args, "id"));
        if ("runnow".equals(action))
            return ToolResult.errorWithoutSideEffects(RUN_NOW_USER_ONLY + ": 立即运行只能由用户在「自动化」窗口里操作，模型不能自己触发已启用的任务");
        return ToolResult.errorWithoutSideEffects("action 只支持 add/list/status/history/remove/cancel: " + action);
    }

    private ToolResult add(JsonObject args) throws Exception {
        String prompt = text(args, "prompt");
        if (prompt.trim().isEmpty()) return ToolResult.errorWithoutSideEffects("缺少 prompt（定时执行的任务提示词）");
        if (wantsGrants(args))
            return ToolResult.errorWithoutSideEffects("扩展授权（只读数据库查询、内网站点检索、写交付目录、浏览器只读、浏览器操作）只能由用户在「自动化」窗口里逐项授予"
                    + "并在确认卡上确认，模型不能登记；请去掉 grants / deliverDir 后只登记只读任务");
        String cron = text(args, "cron");
        if (!cron.isEmpty()) {
            try { CronExpr.parse(cron); }
            catch (IllegalArgumentException bad) { return ToolResult.errorWithoutSideEffects("cron 不是有效的 5 字段时间表: " + bad.getMessage()); }
            if (CronExpr.nextAfter(cron, System.currentTimeMillis()) < 0)
                return ToolResult.errorWithoutSideEffects("这个 cron 时间表等不到触发日期（如 2 月 30 日）: " + cron);
        } else {
            int interval = 60;
            try {
                if (args.has("intervalMinutes") && !args.get("intervalMinutes").isJsonNull())
                    interval = args.get("intervalMinutes").getAsInt();
            } catch (NumberFormatException e) {
                return ToolResult.errorWithoutSideEffects("intervalMinutes 格式错误");
            }
            if (interval < 1) return ToolResult.errorWithoutSideEffects("intervalMinutes 必须 ≥1");
        }
        LocalJobs.Job job = new LocalJobs.Job();
        job.title = text(args, "title").isEmpty() ? prompt.substring(0, Math.min(30, prompt.length())) : text(args, "title");
        job.prompt = prompt.trim();
        job.kind = cron.isEmpty() ? "timer" : "cron";
        job.cron = cron;
        job.intervalMinutes = cron.isEmpty() ? intervalMinutes(args) : 60;
        job.status = "registered: 待用户在工作台启用（登记不自动执行）";
        // 新任务默认不启用：LocalJobs 的启用门控是用户动作（V68 语义，防模型自启定时器）
        job.enabled = false;
        job.lastRun = 0;
        try {
            jobs.saveJob(null, job, null);   // id=null=新增（saveJob 内部生成 id）
        } catch (Exception denied) {
            return ToolResult.errorWithoutSideEffects("登记被拒（提示词/间隔/数量上限校验）: " + denied.getMessage());
        }
        return ToolResult.success("已登记定时任务「" + job.title + "」" + schedule(job) + "（id=" + job.id
                + "，默认未启用；请在工作台启用后生效）");
    }

    /** 模型有没有试着给自己要扩展授权：带了非空的 grants，或者填了交付目录 */
    static boolean wantsGrants(JsonObject args) {
        if (args == null) return false;
        if (args.has("grants") && !args.get("grants").isJsonNull()
                && !(args.get("grants").isJsonArray() && args.getAsJsonArray("grants").size() == 0)) return true;
        return !text(args, "deliverDir").isEmpty();
    }

    /** 间隔分钟数（前面已校验过 ≥1） */
    private static int intervalMinutes(JsonObject args) {
        return args.has("intervalMinutes") && !args.get("intervalMinutes").isJsonNull() ? args.get("intervalMinutes").getAsInt() : 60;
    }

    private ToolResult list() {
        List<LocalJobs.Job> snapshot = jobs.snapshot();
        if (snapshot.isEmpty()) return ToolResult.success("无定时任务");
        StringBuilder sb = new StringBuilder();
        for (LocalJobs.Job j : snapshot) {
            sb.append(j.id).append(" [").append(j.enabled ? "enabled" : "disabled").append("] ").append(schedule(j))
              .append(" 「").append(j.title).append("」 上次: ")
              .append(j.lastRun == 0 ? "从未" : new java.text.SimpleDateFormat("MM-dd HH:mm")
                      .format(new java.util.Date(j.lastRun)));
            if (j.grants != null && !j.grants.isEmpty()) sb.append(" 授权: ").append(AutomationGrants.describe(j.grants));
            sb.append('\n');
        }
        return ToolResult.success(sb.toString().trim());
    }

    /** 这项任务怎么触发（给人看的一句话） */
    static String schedule(LocalJobs.Job j) {
        if ("cron".equals(j.kind)) return "按 Cron「" + j.cron + "」";
        if ("file".equals(j.kind)) return "目录 " + j.watchDir + " 变化时";
        return "每 " + j.intervalMinutes + " 分钟";
    }

    private ToolResult remove(String id) throws Exception {
        if (id.trim().isEmpty()) return ToolResult.errorWithoutSideEffects("缺少 id");
        try {
            jobs.deleteJob(id.trim());
        } catch (Exception denied) {
            return ToolResult.errorWithoutSideEffects("删除失败: " + denied.getMessage());
        }
        return ToolResult.success("已删除定时任务 " + id);
    }

    /** WP14：一项任务的现状——状态、下一次触发、当前运行；说法和「自动化」窗口是同一份（{@link AutomationText}） */
    private ToolResult status(String id) {
        LocalJobs.Job job = find(id);
        if (job == null) return ToolResult.errorWithoutSideEffects("未找到定时任务: " + id);
        StringBuilder out = new StringBuilder(job.id).append(" 「").append(job.title).append("」 ").append(schedule(job))
                .append("\n状态：").append(AutomationText.status(job))
                .append("\n下一次触发：").append(AutomationText.nextFire(job))
                .append("\n当前运行：").append(AutomationText.currentRun(job));
        if (AutomationText.runCount(job) > 0) out.append("\n最近运行记录 ").append(AutomationText.runCount(job)).append(" 条（action=history 查看）");
        return ToolResult.success(out.toString());
    }

    /** WP14：最近若干次运行，新的在前——状态、原因分类、一句摘要和结果引用；没有正文 */
    private ToolResult history(String id) {
        LocalJobs.Job job = find(id);
        if (job == null) return ToolResult.errorWithoutSideEffects("未找到定时任务: " + id);
        String text = AutomationText.history(job, 20);
        return ToolResult.success(text.isEmpty() ? "「" + job.title + "」还没有运行记录" : text);
    }

    /** WP14：停当前这一次运行（高风险，用户确认过才到得了这里）。没装配调度器的运行面明确说做不到 */
    private ToolResult cancel(String id) {
        LocalJobs.Job job = find(id);
        if (job == null) return ToolResult.errorWithoutSideEffects("缺少 id 或未找到定时任务: " + id);
        if (control == null)
            return ToolResult.errorWithoutSideEffects(SCHEDULER_UNAVAILABLE + ": 这个运行面没有装配自动化调度器，停不了正在跑的运行；请到「自动化」窗口里操作");
        try {
            com.minion.core.agent.AutomationRun cancelled = control.cancel(job.id, "模型经 Cron 工具请求停止（用户已确认）");
            if (cancelled == null) return ToolResult.success("这项任务当前没有在跑的运行");
            return ToolResult.success("已停止「" + job.title + "」当前这一次运行（" + cancelled.label() + "）；计划任务本身没有停用，下一次到点照常");
        } catch (Exception unavailable) {
            return ToolResult.errorWithoutSideEffects("没能停止: " + unavailable.getMessage());
        }
    }

    private LocalJobs.Job find(String id) {
        if (id == null || id.trim().isEmpty()) return null;
        for (LocalJobs.Job job : jobs.snapshot()) if (job.id.equals(id.trim())) return job;
        return null;
    }

    /** 文本参数：不是字符串 / 数字这类标量的一律当没填（数组、对象不在这里抛异常） */
    private static String text(JsonObject o, String key) {
        return o != null && o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString().trim() : "";
    }
}
