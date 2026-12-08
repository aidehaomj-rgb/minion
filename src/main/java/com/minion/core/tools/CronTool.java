package com.minion.core.tools;

import com.google.gson.JsonObject;
import com.minion.core.agent.AutomationGrants;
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
 */
public final class CronTool implements Tool {

    private final LocalJobs jobs;

    public CronTool(LocalJobs jobs) { this.jobs = jobs; }

    /** 同包测试/宿主访问底层账本（唯一真源） */
    LocalJobs jobs() { return jobs; }

    @Override public String name() { return "Cron"; }

    @Override public String description() {
        return "定时任务登记：add（prompt + intervalMinutes 每隔 N 分钟，或 cron 标准 5 字段时间表「分 时 日 月 周」，如 0 9 * * 1-5）/list/remove。"
                + "由本地调度器触发，回合内只能用只读工具；登记后默认停用，要用户在「自动化」窗口启用。"
                + "只读数据库查询、内网站点检索、写交付目录等扩展能力模型不能自行登记，只能由用户在该窗口里授予";
    }

    @Override public JsonObject schema() {
        return SchemaGenerator.objectSchema("管理定时 prompt 任务",
                new String[]{"action", "id", "title", "prompt", "intervalMinutes", "cron"}, new String[]{"action"});
    }

    @Override public boolean isHighRisk(JsonObject args) {
        String action = text(args, "action").toLowerCase(java.util.Locale.ROOT);
        return "add".equals(action) || "remove".equals(action);
    }

    @Override public ToolResult execute(JsonObject args) throws Exception {
        String action = text(args, "action").toLowerCase(java.util.Locale.ROOT);
        if ("add".equals(action)) return add(args);
        if ("list".equals(action)) return list();
        if ("remove".equals(action)) return remove(text(args, "id"));
        return ToolResult.errorWithoutSideEffects("action 只支持 add/list/remove: " + action);
    }

    private ToolResult add(JsonObject args) throws Exception {
        String prompt = text(args, "prompt");
        if (prompt.trim().isEmpty()) return ToolResult.errorWithoutSideEffects("缺少 prompt（定时执行的任务提示词）");
        if (wantsGrants(args))
            return ToolResult.errorWithoutSideEffects("扩展授权（只读数据库查询、内网站点检索、写交付目录）只能由用户在「自动化」窗口里逐项授予"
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

    /** 文本参数：不是字符串 / 数字这类标量的一律当没填（数组、对象不在这里抛异常） */
    private static String text(JsonObject o, String key) {
        return o != null && o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString().trim() : "";
    }
}
