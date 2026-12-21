package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.diagnostics.DiagnosticLog;
import com.minion.core.security.permission.PermissionEngine;
import com.minion.core.tools.PathsGuard;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.confirm.ConfirmGate;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;

/**
 * W14：计划任务的扩展授权。计划任务默认只能用只读工具；用户可以在「自动化」窗口里给某一项任务明确多授予几种能力
 * （只读数据库查询、内网站点检索、往指定的交付目录里写文档；内网浏览器方案 BR18 起还有浏览器的「看」和「操作」）。
 * 授予时过一次 {@code ConfirmGate} 确认——创建期一次确认；运行期只对这些能力放行，而且只在代表这项任务执行的那一个回合里有效。
 *
 * <p>模型经 Cron 工具建任务时拿不到扩展授权（没有用户在场确认），账本那层也只认带确认标记的保存。
 */
public final class AutomationGrants {
    /** 只读数据库查询：Database 的 drivers / status / schema / query（execute 改数据、export 往工作区落文件，都不在内） */
    public static final String DATABASE = "db.readonly";
    /** 内网站点检索：SiteSearch 的 search / status */
    public static final String SEARCH = "intranet.search";
    /** 往指定的交付目录（项目之内）里写文档：Document / Excel / OfflineDraft 的产出动作 */
    public static final String DELIVER = "deliver.docs";
    /** 浏览器只读（内网浏览器方案 BR18）：打开 / 前进后退 / 刷新、看状态和快照、读表格和链接、导出表格、等页面、取下载，以及截图。
     *  导出的表格和下载的文件会写进工作区 */
    public static final String BROWSER_READ = "browser.read";
    /** 浏览器操作（内网浏览器方案 BR18）：在只读之上多出点击 / 输入 / 选择 / 按键 / 上传 / 翻页 / 页签切换 / 处理页面弹窗。要先有 browser.read */
    public static final String BROWSER_WRITE = "browser.write";
    public static final List<String> SUPPORTED = Collections.unmodifiableList(Arrays.asList(DATABASE, SEARCH, DELIVER, BROWSER_READ, BROWSER_WRITE));

    private AutomationGrants() { }

    /** 授权的名字会跟着计划任务的指令一起交给模型，而完成契约（{@link CompletionContract}）是按指令里的字样判断这一轮
     *  「要不要改东西」的：名字里不能出现「导出」「下载」这类字样，否则只读的浏览器任务每一轮都被当成要改东西的任务去远程核验 */
    public static String label(String grant) {
        if (DATABASE.equals(grant)) return "只读数据库查询";
        if (SEARCH.equals(grant)) return "内网站点检索";
        if (DELIVER.equals(grant)) return "写交付目录里的文档（Document / Excel / OfflineDraft）";
        if (BROWSER_READ.equals(grant)) return "浏览器只读（打开页面、看快照和表格、取回文件）";
        if (BROWSER_WRITE.equals(grant)) return "浏览器操作（点击、输入、上传）";
        return String.valueOf(grant);
    }

    /** 给人看的授权清单：“只读数据库查询、内网站点检索” */
    public static String describe(List<String> grants) {
        if (grants == null || grants.isEmpty()) return "无";
        StringBuilder out = new StringBuilder();
        for (String grant : grants) {
            if (out.length() > 0) out.append("、");
            out.append(label(grant));
        }
        return out.toString();
    }

    public static boolean has(List<String> grants, String grant) { return grants != null && grants.contains(grant); }

    /** 记录里的授权有没有问题：不认识的名字、重复、交付目录给了或没给得对不上。没问题返回 null */
    public static String problem(List<String> grants, String deliverDir) {
        if (grants == null) return null;
        for (String grant : grants) if (grant == null || !SUPPORTED.contains(grant)) return "不认识的扩展授权: " + grant;
        if (new HashSet<String>(grants).size() != grants.size()) return "扩展授权有重复";
        boolean directory = deliverDir != null && !deliverDir.trim().isEmpty();
        if (grants.contains(DELIVER) && !directory) return "选了“写交付目录”就要填交付目录";
        if (!grants.contains(DELIVER) && directory) return "没有选“写交付目录”，不要填交付目录";
        if (grants.contains(BROWSER_WRITE) && !grants.contains(BROWSER_READ)) return "选了“浏览器操作”就要同时选“浏览器只读”";
        return null;
    }

    /** 授权「只读数据库查询」覆盖的 Database 动作：不看数据以外的任何东西——execute（改数据）不在内，export（往工作区落文件）也不在内 */
    public static final List<String> DATABASE_READ_ACTIONS = Collections.unmodifiableList(Arrays.asList(
            "drivers", "status", "schema", "query"));

    /**
     * 授权「浏览器只读」覆盖的 BrowserAction 动作（内网浏览器方案 BR18）：打开页面、看状态和快照、读表格和链接、导出表格、
     * 等页面、等下载、列 / 切页签、滚动，以及列 / 看站点档案和流程、检查登录态、请用户接管（manual_takeover 只是停下来等人，
     * 不改页面；真停下了这一轮就按失败记）。不在这个清单里的动作以后新加时默认不放行——要放行得明确写进来。
     * Browser 工具的四个动作（open / back / refresh / status）和 BrowserScreenshot 一律算「看」。
     *
     * <p>和执行守卫里计划模式那份「只读」清单口径不完全一样（那份把 paginate 也算只读）：计划任务的浏览器工具只认这一份授权
     */
    public static final List<String> BROWSER_READ_ACTIONS = Collections.unmodifiableList(Arrays.asList(
            "open", "back", "refresh", "status", "snapshot", "ax_snapshot", "ax_find", "table", "table_export", "links",
            "extract_content", "read_all", "help",
            "network_idle", "wait", "wait_selector", "wait_text", "wait_url", "wait_gone", "text",
            "download_setup", "download_status", "download_wait",
            "tabs", "new_tab", "switch_tab", "scroll", "scroll_into_view",
            "site_list", "site_get", "flow_list", "flow_get", "ensure_login", "manual_takeover"));
    /**
     * 授权「浏览器操作」在只读之上多覆盖的 BrowserAction 动作：会改页面状态的那些。关页签也算（附着模式下 Chrome 是用户自己的）。
     * flow_run 本身不算写：只读的作业也能跑流程，流程里写动作的那一步由执行器逐步再判（同一次授权、同一套 covers）
     */
    public static final List<String> BROWSER_WRITE_ACTIONS = Collections.unmodifiableList(Arrays.asList(
            "click", "ax_click", "type", "select", "select_option", "check", "uncheck", "clear", "press_key", "upload",
            "hover", "paginate", "close_tab", "dialog_accept", "dialog_dismiss", "flow_run"));

    /**
     * 运行期：这次调用落在授予的扩展范围之内吗。只管“比只读多出来的”这部分——本来就算只读的动作不经过这里。
     * workspaceRoot 是相对路径的解析基准：模型给的 outputPath 按文档工具自己的算法解析，也就是相对这个对话的当前目录
     * （不是项目根——对话 cd 过、或者切进了 worktree 的时候两者不是一回事）。交付目录本身由调用方从项目根算好了传进来，
     * 和账本里的检查（{@link LocalJobs#deliverDirectory}）用同一个基准，不然“验的是这个目录、写的是那个目录”。
     */
    public static boolean covers(List<String> grants, Path deliverDir, Path workspaceRoot, String tool, JsonObject args) {
        if (grants == null || grants.isEmpty() || tool == null || args == null) return false;
        String action = args.has("action") && !args.get("action").isJsonNull()
                ? args.get("action").getAsString().trim().toLowerCase(Locale.ROOT) : "";
        if ("Database".equals(tool)) return grants.contains(DATABASE) && DATABASE_READ_ACTIONS.contains(action);
        if ("SiteSearch".equals(tool)) return grants.contains(SEARCH) && ("search".equals(action) || "status".equals(action));
        if ("Document".equals(tool) || "Excel".equals(tool) || "OfflineDraft".equals(tool)) {
            if (!grants.contains(DELIVER) || deliverDir == null) return false;
            List<String> outputs = new ArrayList<String>();
            for (String key : new String[] {"outputPath", "exportPath"})
                if (args.has(key) && args.get(key).isJsonPrimitive()) outputs.add(args.get(key).getAsString());
            if (outputs.isEmpty()) return false;                 // 没带产出路径：不是“写交付目录”，按原规则另行判定
            for (String output : outputs) {
                if (output == null || output.trim().isEmpty() || !inside(deliverDir, workspaceRoot, output.trim())) return false;
            }
            return true;
        }
        // 浏览器（内网浏览器方案 BR18）。存档案、存流程、人工接管、resume 这类动作不在任何一个清单里：永远不因为授权放行；
        // 没带 action 的调用（危险点击的确认卡就是工具名 BrowserAction + 空参数）同理——要人点头的还是要人
        if ("Browser".equals(tool)) return (grants.contains(BROWSER_READ) || grants.contains(BROWSER_WRITE)) && BROWSER_READ_ACTIONS.contains(action);
        if ("BrowserAction".equals(tool)) {
            boolean look = grants.contains(BROWSER_READ) || grants.contains(BROWSER_WRITE), touch = grants.contains(BROWSER_WRITE);
            return (look && (BROWSER_READ_ACTIONS.contains(action) || "flow_run".equals(action)))
                    || (touch && BROWSER_WRITE_ACTIONS.contains(action));
        }
        if ("BrowserScreenshot".equals(tool)) return grants.contains(BROWSER_READ) || grants.contains(BROWSER_WRITE);
        return false;
    }

    /**
     * 创建期的一次确认。返回 true = 可以带着这些授权保存。
     *
     * <p>先拿每类授权对应的真实工具（Database / SiteSearch / Document）把权限策略过一遍，只看不弹卡：只读 / 计划模式、
     * deny 规则、敏感路径直接拒绝的不给，也不问用户。没被拒绝的，出一张清单卡，把授了什么、交付目录在哪列清楚，由用户点。
     * 确认门的其它口径照常生效：整项目 / 本对话已是免确认模式的，不出卡。
     *
     * <p>必须在界面线程之外调用：确认卡靠界面线程投递，在界面线程上问一律被拒。
     */
    public static boolean confirmWith(ConfirmGate gate, String jobTitle, List<String> grants, String deliverDir) {
        if (gate == null || grants == null || grants.isEmpty()) return false;
        for (String grant : new ArrayList<String>(grants)) {
            PermissionEngine.Verdict verdict = gate.evaluatePolicy(probe(grant, jobTitle, grants, deliverDir), probeArgs(grant, deliverDir));
            if (verdict.denied()) {
                DiagnosticLog.info("permission", "DENY automation-grant " + grant + " step" + verdict.step + " " + verdict.reason);
                return false;
            }
        }
        final Tool card = probe(null, jobTitle, grants, deliverDir);
        Boolean allowed = ConfirmGate.bubblingFrom("自动化", () -> Boolean.valueOf(gate.check(card, new JsonObject())));
        return allowed != null && allowed.booleanValue();
    }

    /** 清单卡上的文字（确认门的提示就是它）：授了什么、交付目录在哪、允许之后意味着什么 */
    public static String cardText(String jobTitle, List<String> grants, String deliverDir) {
        StringBuilder text = new StringBuilder("自动化「")
                .append(jobTitle == null || jobTitle.trim().isEmpty() ? "未命名" : jobTitle.trim())
                .append("」扩展授权：").append(describe(grants));
        if (has(grants, DELIVER)) text.append("，交付目录：").append(deliverDir == null ? "" : deliverDir.trim());
        text.append("。启用后它无人值守运行，这几类调用不再逐次确认");
        if (has(grants, BROWSER_READ) || has(grants, BROWSER_WRITE)) {
            text.append("。浏览器这一项：导出的表格和下载的文件会写进工作区；计划任务里不替你启动 Chrome——")
                 .append("附着模式下 Chrome 没有在运行，这一轮按失败记、通知你（独立用户数据目录的 Chrome 由程序启动，登录态留在那个目录里）；")
                 .append("碰到登录、验证码或者结果不确定，浏览器会停下来等你处理，这一轮同样按失败记；")
                 .append("命中危险字样的点击没有你点头不执行（要它执行得把会话切到「自动批准 / 完全授权」）");
            if (has(grants, BROWSER_WRITE)) text.append("；点击、输入、上传不再逐次确认");
            else text.append("；点击和输入这类动作不在这个授权里");
        }
        return text.append("；其余工具动作照旧受计划任务限制。").toString();
    }

    /** 清单卡在确认门里的工具名。规则库按名字匹配：各真实工具的 deny 规则在出卡前已逐项查过（见 {@link #confirmWith}），
     *  所以在卡上点“允许并写规则”写下的规则只影响以后的授权卡，不会顺手放行交互对话里的 Document / Database */
    static final String CARD_TOOL = "AutomationGrant";

    private static Tool probe(final String grant, final String jobTitle, final List<String> grants, final String deliverDir) {
        final boolean card = grant == null;
        return new Tool() {
            @Override public String name() { return card ? CARD_TOOL : toolOf(grant); }
            @Override public String description() { return "计划任务的扩展授权（只用于确认）"; }
            @Override public JsonObject schema() { return new JsonObject(); }
            @Override public boolean isHighRisk(JsonObject args) { return true; }
            @Override public String riskDetail(JsonObject args) {
                return card ? cardText(jobTitle, grants, deliverDir) : cardText(jobTitle, java.util.Collections.singletonList(grant), deliverDir);
            }
            @Override public ToolResult execute(JsonObject args) { throw new IllegalStateException("扩展授权只用于确认，不执行"); }
        };
    }

    /** 每类授权对应哪个真实工具去查策略：写文档的几类里 Document 最宽，拿它代表；浏览器只读拿 Browser、操作拿 BrowserAction */
    static String toolOf(String grant) {
        if (DATABASE.equals(grant)) return "Database";
        if (SEARCH.equals(grant)) return "SiteSearch";
        if (BROWSER_READ.equals(grant)) return "Browser";
        if (BROWSER_WRITE.equals(grant)) return "BrowserAction";
        return "Document";
    }

    private static JsonObject probeArgs(String grant, String deliverDir) {
        JsonObject args = new JsonObject();
        if (DATABASE.equals(grant)) args.addProperty("action", "query");
        else if (SEARCH.equals(grant)) args.addProperty("action", "search");
        else if (BROWSER_READ.equals(grant)) args.addProperty("action", "open");
        else if (BROWSER_WRITE.equals(grant)) args.addProperty("action", "click");
        else args.addProperty("outputPath", deliverDir == null ? "" : deliverDir.trim());
        return args;
    }

    private static boolean inside(Path deliverDir, Path workspaceRoot, String output) {
        try {
            Path raw = Paths.get(output);
            Path target = raw.isAbsolute() ? raw.normalize() : (workspaceRoot == null ? raw : workspaceRoot.resolve(raw)).normalize();
            // 交付目录里面也不许经过 .minion / .git：账本里的检查管的是目录本身，这里管模型给的这一条路径
            return !crossesSensitiveDir(deliverDir, target) && PathsGuard.inside(deliverDir.toString(), target);
        } catch (RuntimeException invalid) { return false; }
    }

    /** 从 base 走到 path 的路上有没有经过 .minion / .git（程序自己的状态目录、仓库内部目录）；path 不在 base 里面时看整条路径 */
    public static boolean crossesSensitiveDir(Path base, Path path) {
        if (base == null || path == null) return true;
        Path walk = path.startsWith(base) ? base.relativize(path) : path;
        for (Path part : walk) {
            String name = part.toString();
            if (".minion".equalsIgnoreCase(name) || ".git".equalsIgnoreCase(name)) return true;
        }
        return false;
    }
}
