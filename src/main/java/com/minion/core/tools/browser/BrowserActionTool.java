package com.minion.core.tools.browser;

import com.minion.core.tools.ToolArguments;

import com.google.gson.*;
import com.minion.core.tools.*;
import com.minion.core.tools.plugin.BrowserManager;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.browser.cursor.BrowserAgentActionEvent;
import com.minion.core.tools.browser.cursor.BrowserAgentActionHub;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.dev.ArtifactVerifier;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** 语义动作、人工接管、下载/分页可核验回执。不得把配置成功冒充业务完成。 */
public class BrowserActionTool implements Tool {
    private final BrowserSession fixed;
    private final BrowserManager manager;
    private final Workspace workspace;
    /** 本会话绑定的页签（注册表里 5 个浏览器工具共用）；固定 session 的旧构造没有它，用会话默认页签 */
    private final BrowserTabHandle handle;
    /** 本会话的确认门（内网浏览器方案 BR8：危险点击要用户在确认卡上点头）；固定 session 的用法和测试里可以为 null——那就没有确认通道，危险点击一律拒绝 */
    private final ConfirmGate confirmGate;
    /** W13：运行任务账本入口（下载登记进去，右侧「运行」面板统一查看、一键停止）；没接上时为 null，下载照常核验 */
    private volatile com.minion.core.tools.BackgroundWorkLedger backgroundLedger;
    public void bindBackgroundLedger(com.minion.core.tools.BackgroundWorkLedger ledger){backgroundLedger=ledger;}
    /** P0-B 闭环：可选 ActionEvent 监听器（默认 null=no-op）与配置来源；不改 AgentLoop */
    private volatile java.util.function.Consumer<com.minion.core.action.ActionEvent> actionEventListener;
    private volatile BrowserConfig closedLoopConfigOverride;
    private volatile long taskRevision;
    private final BrowserConfig fallbackClosedLoopConfig = new BrowserConfig();
    /**
     * 可选 ActionEvent 监听器（默认 null = no-op）。当前供测试与后续显式装配使用，生产默认未挂 listener：
     * 生产 ToolExecutor 的写动作账本已由 RecoverySupport 维护，再挂 listener 写同一账本会产生两套状态机重复记账。
     * setTaskRevision 只在挂了 listener 时随事件带出，生产未挂 listener 时保持默认 0 不影响账本。
     */
    public void setActionEventListener(java.util.function.Consumer<com.minion.core.action.ActionEvent> listener){this.actionEventListener=listener;}
    public java.util.function.Consumer<com.minion.core.action.ActionEvent> actionEventListener(){return actionEventListener;}
    public void setClosedLoopConfig(BrowserConfig config){this.closedLoopConfigOverride=config;}
    /** 当前供测试与后续显式装配使用，生产默认未挂 listener 时未接线（见 setActionEventListener 注释）。 */
    public void setTaskRevision(long revision){this.taskRevision=revision;}
    public long taskRevision(){return taskRevision;}
    BrowserConfig closedLoopConfig(){BrowserConfig c=closedLoopConfigOverride!=null?closedLoopConfigOverride:(manager==null?null:manager.config());return c!=null?c:fallbackClosedLoopConfig;}
    /** 请求浏览器取消某个下载；不占会话锁，面板线程可以直接调。浏览器没连上 / 请求没送达返回 false */
    public boolean requestDownloadCancel(String guid){
        BrowserSession session=manager==null?fixed:manager.session();
        return session!=null&&session.requestDownloadCancel(guid);
    }
    public BrowserActionTool(BrowserSession session) { this(session,null); }
    public BrowserActionTool(BrowserSession session,Workspace workspace) { this.fixed=session;this.manager=null;this.workspace=workspace;this.handle=null;this.confirmGate=null; }
    /** 注册应使用 manager，保留插件启用 gate；不要捕获旧的 session。 */
    public BrowserActionTool(BrowserManager manager,Workspace workspace) { this(manager,workspace,null,null); }
    public BrowserActionTool(BrowserManager manager,Workspace workspace,BrowserTabHandle handle) { this(manager,workspace,handle,null); }
    /** 带上本会话的确认门：危险点击（browser.dangerousPatterns）靠它问用户（内网浏览器方案 BR8） */
    public BrowserActionTool(BrowserManager manager,Workspace workspace,BrowserTabHandle handle,ConfirmGate confirmGate) { this.fixed=null;this.manager=manager;this.workspace=workspace;this.handle=handle;this.confirmGate=confirmGate; }
    @Override public String name() { return "BrowserAction"; }
    @Override public String description() {
        return "浏览器语义动作（只读/写按风险确认）。"
                + "看/读：status/snapshot/ax_snapshot/extract_content/read_all/table/links/wait*；"
                + "动：click/type(submit)/upload/paginate/xy_*；"
                + "管：tabs/flow_*/site_*/ensure_login/help。"
                + "安全：站点清单外不操作，危险动作需 userConfirmed=true 且确认卡同意，登录/验证码由人处理，上传/回车按确认规则，不绕过确认或接管。"
                + "详细见技能 browser-automation 或 BrowserAction(action=\"help\", topic=\"form|wait|export|site|flow|visual\")。";
    }
    /** 表单动作（内网浏览器方案 BR5）：说明单独放着，改的时候不至于动到上面那一大段 */
    static final String FORM_HELP = "表单：select_option 选下拉（原生 select 按 value=选项的值或文字，或 index=第几个；带 aria-haspopup / role=combobox 这类下拉语义的自定义下拉会自动点开、等选项（role=option，或展开后才出现的 li/dd）、点中、回读显示文字；一点语义都没有的自定义下拉要带 custom=true；都不是就明确拒绝、不点）；"
            + "check / uncheck 勾 / 取消复选框和单选框（已经是目标状态就不再点，返回 already_satisfied；单选框不能 uncheck）；clear 清空输入框 / 多行框 / contenteditable；"
            + "press_key 按键（key=Enter / Return / Tab / Escape / Backspace / Delete / ArrowUp / ArrowDown / F1–F12 / 单个字符，modifiers=shift,ctrl,alt,meta；不带 selector / ref 就发给当前聚焦的元素）；"
            + "回车（Enter / Return 等别名）默认要确认，只有同时满足：不带 Ctrl/Alt/Meta（可带 shift）、快照后没跨页导航、目标来自有效快照（带 ref 要匹配 expectedVersion；不带 ref 时焦点没在快照后变过且唯一焦点在安全控件上）、"
            + "控件是 role=textbox 且 multiline=true、未禁用未只读、名称不含提交/发送/删除等危险词——才只当作换行免确认，发键前还会按实时焦点再复核一次；单行输入框、搜索框、按钮/链接上、带提交组合键或焦点已变一律要确认。"
            + "type 对 contenteditable 是整段替换，日期框只认 yyyy-mm-dd（datetime-local 是 yyyy-mm-ddThh:mm），别的写法会被拒绝；"
            + "mode=append 接在已有内容后面（光标放到末尾，日期框不支持）；submit=true 始终算高危（输完按一次回车，可能提交表单或发送内容，必须确认）。"
            + "这些动作都回读 value / checked / 显示文字，和预期对不上就明确报错，不会报成成功。级联、树选择、多选标签这类复合控件不在这里硬编码：click 展开 → ax_snapshot 取选项 → click 目标。"
            + "可选闭环参数（不改 schema 键集）：reobserve=true 时旧 ref/观察过期会先做一次受控重观察、同 frame 唯一候选才换绑执行，歧义拒写不盲点；expectTargetId 绑定目标页签防跨页签误写；回执 closedLoop 块给出 verified/uncertain/not_sent（tools.json browser.postActionReadback / closedLoopDiagnostics 默认开，关掉恢复基线路径）。";
    /** 快照（2026-12-20 对标优化）：说明单独放着 */
    static final String SNAPSHOT_HELP = "快照：ax_snapshot 的每一行带 focused（页面焦点在它上）、in-viewport，能滚的节点带 scrollable up/down（还能滚多少 CSS 像素），树后面列出文档和没有引用的滚动容器；"
            + "页面没跳转时带 diff=true 只取相对上一份的增量（+ 新增、~ 变化、- 消失，没变的 @no_change 只报个数），引用和上一份一样、照常可用，省上下文；"
            + "跳转过或没有上一份时仍返回全量并带 diffUnavailable。按关键词找节点用 ax_find（value=文字）。";
    /** 正文直读与批量结构化抽取（2026-12-20 M2 余项）：只读说明，单独放着 */
    static final String CONTENT_HELP = "正文与列表：extract_content 按内置规则把当前页面正文转成紧凑 Markdown（去掉 script/style/nav/aside/footer 等噪音，保留标题/段落/列表/表格），只读；"
            + "within 可以给快照 ref（如 @e12）或唯一 CSS 选择器限定范围，maxChars=截断上限（1–50000，默认 12000，不会切开 emoji 代理对）；"
            + "结果带 title / url / markdown / truncated / chars / empty；没有正文时 markdown 为空并带 empty=true。"
            + "read_all 按 selector 一次抽列表页 / 卡片页最多 200 条结构化记录：fields 是 字段名 → {selector, attr}，attr 支持 text（默认，取可见文字）| href | value；"
            + "limit=最多返回多少条（1–200，默认 50），匹配数超过 limit 时 truncated=true 并给出 matched；某条记录缺字段时该字段为空串；"
            + "单个字段值最多 1000 字符；"
            + "有最近一次 ax_snapshot 时每条记录尽量带可操作 ref（来自快照，点击时照常带 expectedVersion；没有快照或页面已变则不带 ref 并说明）。"
            + "两个动作都只读、不排队站锁，查找元素都会穿透开放的 Shadow DOM。";
    /** 等待类动作（内网浏览器方案 BR6）：同上，单独放着 */
    static final String WAIT_HELP = "等待：wait_text（value=要等的文字，在页面渲染出来的文字里找；gone=true 等它消失）、wait_url（value=地址里要包含的文字，或 regex=true 时的正则；gone=true 等它不再匹配）、"
            + "wait_gone（selector 从页面上消失：不在文档里了，或者不占位置 / 不可见 / 透明；只是滚出视口不算）、wait / wait_selector 可带 state=visible|enabled|gone（带了就不带 interactive）。"
            + "结果带 elapsedMs / url / pageVersion（pageVersion 可以直接当下一个 click 的 expectedVersion）；等不到就明确报超时，报错里带等的是什么、现在是什么样、当前地址。"
            + "等出现的动作（wait_text、state=visible|enabled）碰到可见的登录/验证码控件会立刻暂停会话，和 wait 一样；等消失的动作和 wait_url 只管等到超时。"
            + "整页跳转途中接着等，不当失败。network_idle 只说明观察窗口内没有在途请求，不证明业务数据加载完。";
    /** 下载与导出（内网浏览器方案 BR7）：同上 */
    static final String EXPORT_HELP = "下载与导出：download_setup 不带 path 时目录是 tools.json 的 browser.downloadDir（没配就是工作区下的 browser-downloads/）；download_wait（不带 guid = 最近开始的那个下载；timeoutMs 默认 10000）等到它完成并核验，"
            + "回路径 / 大小 / SHA-256；被取消回 failed，等到超时还没有终态回 unknown（不猜成没成）。paginate 带 format=csv 和 outputPath=*.csv 时，各页按表头合并成一份 CSV"
            + "（列按表头名字对齐、按主键去重、= + - @ 开头的格子前置单引号），原来的 JSON 证据放在同名的 .json 里。";
    /** 站点策略 / 危险动作 / 审计（内网浏览器方案 BR8）：同上 */
    static final String POLICY_HELP = "安全：配了 browser.allowedOrigins / deniedOrigins 时只操作清单里的站点——去不了的地址 open 会直接拒绝，"
            + "重定向到清单之外的页面之后所有动作都不执行（status 里带 policy 和原因；用 open 回到允许的站点）。"
            + "点击的按钮 / 链接文字命中 browser.dangerousPatterns（或 css= 选择器命中）时是危险动作：要先向用户说明并取得同意，带 userConfirmed=true 重新调用，"
            + "由用户在确认卡上决定；没有 userConfirmed、用户不确认、或者当前环境没有确认通道（后台子 Agent）都不执行。每次调用都在审计里留一行摘要。";
    /** 登录态与人工接管（内网浏览器方案 BR9）：同上 */
    static final String LOGIN_HELP = "登录：在需要登录的站点上，动手之前先 ensure_login（selector=登录成功后才有的唯一可见元素，比如顶栏的用户名）。已登录直接回 loggedIn=true；"
            + "没登录就暂停会话，带回原因、resumeToken 和 manualTakeover 提示——告诉用户需要登录，由用户在这个 Chrome 里手工登录（UKey / 验证码 / 账号密码都由人来），"
            + "登录后带 userConfirmed=true、resumeToken（selector 可以不带，用 ensure_login 给过的锚点）调 resume 继续。"
            + "地址看着像登录页时（路径里有 login / sso / cas 这类一段，或主机名以 sso / cas / passport / idp 开头），所有页面动作都会这样停下来；"
            + "status 里的 loginRequired / loginProblem 说明原因。不要替用户填账号密码、不要处理验证码、不要在登录页上想办法绕。";
    /** 站点并发锁（内网浏览器方案 BR10）：同上 */
    static final String LOCK_HELP = "并发：开了站点锁（browser.siteLockTimeoutMs > 0）时，同一个站点上另一个会话正在操作，写动作（click / type / select / upload / paginate / 富表单动作）会排队等它做完；"
            + "等到上限还没轮到就报错（说清哪个站点、等了多久、没有执行），status 的 siteLock 里看得到。报错就稍后重试或先看 status，不要换别的办法绕过去；"
            + "读动作（status / ax_snapshot / table / links / 截图 / 等待）不排队。";
    /** 站点档案（内网浏览器方案 BR15）：同上 */
    static final String SITE_HELP = "站点档案：每个内网站点可以存一份「怎么走」的说明（源、入口、常用路径 / 选择器、哪些字样不要点、登录方式、备注），"
            + "全局共用、跨项目，存在 <程序目录>/.minion/browser/sites/<id>.json。当前页面有档案时 status / ax_snapshot 里带 site（id / name / notes / denyClickText），"
            + "页面信息里也会说一句——动手之前先读它的备注和路径，按档案里记的路走。site_list 列出全部；site_get（siteId）看完整的一份（paths / selectors 都在里面）；"
            + "site_save（site=一份档案，可以只带要改的字段 + siteId）新建 / 修改：新站点不带 id / name / origins 时按当前页面取（主机名 / 页面标题 / 当前源）。"
            + "site_save 一律要用户在确认卡上同意（先带 userConfirmed=true）——档案里的 denyClickText 会改变以后在这个站点上哪些点击要确认。"
            + "没带的字段保持原值，带了的整项替换（denyClickText 给空数组 = 清空）。";
    /** 可复用流程（内网浏览器方案 BR16）：同上 */
    static final String FLOW_HELP = "流程：在一个站点上反复要做的同一串步骤，可以存成流程再跑。flow_list 列出；flow_get（flowId）看完整的一份；"
            + "flow_save（flow=一份流程：id / name / site / inputs / steps / outputs / notes，可以只带要改的字段 + flowId）新建 / 修改，一律要用户在确认卡上同意（先带 userConfirmed=true）。"
            + "steps 的每一步就是一次工具调用的参数：open / refresh / back 不写 tool，其余是 BrowserAction 的动作，也可以写 tool=BrowserScreenshot / BrowserDebug；"
            + "字符串里可以写 ${变量}——输入参数、${site.origin}${site.paths.名字}（拼完整地址）、${site.entryUrl} / ${site.selectors.名字}、前面带 name 的步骤的结果"
            + "（ref 动作的 expectedVersion 用 ${snap.snapshotVersion}，选择器动作用 ${snap.pageVersion}；${snap.ref.button.查询} 按角色和名字取引用）、${out}（这一轮的输出目录）。"
            + "flow_run（flowId + inputs）跑存进去的流程：一步失败就停在那一步，报告里带失败的那一步、原因和截图，不重试；"
            + "流程里的危险点击、登录、人工接管照旧每次跑都要用户点头，流程里不写 site_save / flow_* / manual_takeover / resume 这类动作。";
    static final String VISUAL_HELP = "视觉坐标：先 BrowserScreenshot 取得 observationId/pageVersion；xy_click / xy_doubleclick / xy_rightclick 传 x,y，"
            + "xy_drag 传起点 x,y 和终点 x2,y2，xy_scroll 传 x,y 与 deltaX/deltaY。都带 observationId 和 expectedVersion；坐标是返回图片的像素，工具自动还原 CSS 视口。"
            + "点击可带 receiptSelector/receiptText；没有回执只说明事件已发送，不代表业务完成。页面变化、旧观察、越界坐标均拒绝，危险字样和原生表单提交照常确认。";
    /** action=help 的主题目录（省略/空白=all；overview 是目录总览） */
    static final List<String> HELP_TOPICS = Collections.unmodifiableList(Arrays.asList(
            "overview", "all", "form", "wait", "export", "site", "flow", "visual",
            "snapshot", "content", "policy", "login", "lock"));
    private static final String HELP_TOPIC_LIST = String.join(" / ", HELP_TOPICS);
    /** M1：常驻 Schema 只留精简说明，详细参数规范按需通过 action=help 分主题披露 */
    static final String HELP_OVERVIEW = "BrowserAction 帮助主题：overview（总览）、all（全部）、form（表单）、wait（等待）、export（下载与导出）、site（站点档案）、flow（流程）、visual（视觉坐标）、snapshot（快照）、content（正文与列表）、policy（站点策略与危险动作）、login（登录与接管）、lock（站点并发锁）。"
            + "topic 省略或 all 返回全部说明；详细参数也见技能 browser-automation。\n"
            + "动作分类：看/读（status/snapshot/ax_snapshot/extract_content/read_all/table/links/wait*/download_*）；写/交互（click/ax_click/type/select_option/check/press_key/upload/paginate/dialog_*/xy_*）；管理（tabs/new_tab/switch_tab/batch/flow_*/site_*/ensure_login/manual_takeover/resume/help）。\n"
            + "安全：站点清单外不操作；危险动作需 userConfirmed=true 且在确认卡同意；登录/验证码由人处理；上传、type(submit=true)、press_key 回车等按确认规则执行；不绕过确认、站点锁或人工接管。";
    /**
     * 上传会把本机文件发送给站点（always high risk）；type 带 submit=true 会在输完之后按回车（提交/发送语义，always high risk）。
     * press_key 的回车（Enter / Return / NumpadEnter / \r / \n 等所有别名，见 BrowserKeys.isEnterKey）默认高危：
     * 只有严格白名单同时满足——无修饰或仅 shift、有效且未跨页导航的 AX 快照、目标（ref + 匹配 expectedVersion，或无 ref 时
     * !focusStale 下唯一的 enabled 焦点）是未禁用/未只读的 role=textbox 且 multiline=true、名称未命中危险/提交词——
     * 才在阶段一免确认，并签发一次性 ThreadLocal 令牌交给阶段二活 DOM 复核（dispatchKey 之前再校验真实焦点）。
     * 其余一律 fail-closed 返回 true。判定纯内存只读（existingSession / 快照状态），绝不触发 ChromeLauncher.detect。
    */
    @Override public boolean isHighRisk(JsonObject args) {
        if (args == null) return false;
        // 与执行层同一口径：关键参数出现数组 / 对象（含单元素数组）一律 fail-closed 按高危处理，
        // 防止 Gson 对单元素 JsonArray 的 getAsString()/getAsBoolean() 静默解包造成判定层与执行层解析差。
        if (hasNonScalarArgs(args)) return true;
        String action = riskText(args, "action").toLowerCase(Locale.ROOT);
        if ("upload".equals(action)) return true;
        if ("type".equals(action) && ToolArguments.bool(args, "submit", false)) return true;
        if (!"press_key".equals(action)) return false;
        if (!BrowserKeys.isEnterKey(riskText(args, "key"))) return false;
        return !enterExemptionAllowed(args);
    }

    /** 判定 / 执行统一要求是标量的关键参数（存在且非 null 时必须是 JsonPrimitive） */
    private static final List<String> SCALAR_ARGS = Collections.unmodifiableList(Arrays.asList(
            "action", "key", "submit", "modifiers", "selector", "ref", "expectedVersion", "targetId",
            "within", "maxChars", "limit", "topic"));

    private static boolean hasNonScalarArgs(JsonObject args) {
        if (args == null) return false;
        for (String key : SCALAR_ARGS) {
            if (!args.has(key)) continue;
            JsonElement value = args.get(key);
            if (value == null || value.isJsonNull()) continue;
            if (!value.isJsonPrimitive()) return true;
        }
        // read_all 的 fields 是对象参数：里面每一项也必须是 {selector, attr} 标量，单元素数组等非标量不能混进来
        if ("read_all".equalsIgnoreCase(riskText(args, "action").trim()) && args.has("fields")) {
            JsonElement fields = args.get("fields");
            if (fields == null || fields.isJsonNull()) return false;
            if (!fields.isJsonObject()) return true;
            for (Map.Entry<String, JsonElement> field : fields.getAsJsonObject().entrySet()) {
                JsonElement spec = field.getValue();
                if (spec == null || !spec.isJsonObject()) return true;
                for (String key : new String[]{"selector", "attr"}) {
                    if (!spec.getAsJsonObject().has(key)) continue;
                    JsonElement value = spec.getAsJsonObject().get(key);
                    if (value == null || value.isJsonNull()) continue;
                    if (!value.isJsonPrimitive()) return true;
                }
            }
        }
        return false;
    }

    /** 只读动作清单：计划回合 / 意图守卫 / StopGate 用它判断没有副作用（help 是纯静态说明，不碰浏览器） */
    static final List<String> READ_ONLY_ACTIONS = Collections.unmodifiableList(Arrays.asList(
            "status", "snapshot", "ax_snapshot", "ax_find", "text", "table", "links", "extract_content", "read_all",
            "scroll", "scroll_into_view", "wait", "wait_selector", "wait_text", "wait_url", "wait_gone",
            "network_idle", "paginate", "tabs", "site_list", "site_get", "flow_list", "flow_get", "download_status",
            "manual_takeover", "help"));

    public static boolean readOnlyAction(String action) {
        return action != null && READ_ONLY_ACTIONS.contains(action.trim().toLowerCase(Locale.ROOT));
    }

    @Override public boolean isReadOnly(JsonObject args) {
        return readOnlyAction(riskText(args, "action"));
    }

    private static boolean knownHelpTopic(String topic) {
        return HELP_TOPICS.contains(topic);
    }

    private static String helpTopicError(String raw) {
        String shown = raw == null ? "" : raw;
        if (shown.length() > 40) shown = shown.substring(0, 40);
        return "未知 help topic「" + shown + "」；可选值：" + HELP_TOPIC_LIST + "（省略或 all 返回全部说明）";
    }

    /** 纯静态帮助正文（不碰会话、不探测 Chrome、不查页面、不写文件） */
    static String helpText(String topic) {
        if ("overview".equals(topic)) return HELP_OVERVIEW;
        if ("all".equals(topic)) return HELP_OVERVIEW + "\n\n"
                + CONTENT_HELP + "\n\n" + SNAPSHOT_HELP + "\n\n" + FORM_HELP + "\n\n" + WAIT_HELP + "\n\n"
                + EXPORT_HELP + "\n\n" + SITE_HELP + "\n\n" + FLOW_HELP + "\n\n" + VISUAL_HELP + "\n\n"
                + POLICY_HELP + "\n\n" + LOGIN_HELP + "\n\n" + LOCK_HELP;
        if ("form".equals(topic)) return FORM_HELP;
        if ("wait".equals(topic)) return WAIT_HELP;
        if ("export".equals(topic)) return EXPORT_HELP;
        if ("site".equals(topic)) return SITE_HELP;
        if ("flow".equals(topic)) return FLOW_HELP;
        if ("visual".equals(topic)) return VISUAL_HELP;
        if ("snapshot".equals(topic)) return SNAPSHOT_HELP;
        if ("content".equals(topic)) return CONTENT_HELP;
        if ("policy".equals(topic)) return POLICY_HELP;
        if ("login".equals(topic)) return LOGIN_HELP;
        if ("lock".equals(topic)) return LOCK_HELP;
        return "";
    }

    /** action=help 的纯静态返回：只读、不创建 BrowserSession、不触发 ChromeLauncher.detect / CDP / 确认卡 */
    private static ToolResult helpResult(JsonObject args) {
        String raw = riskText(args, "topic").trim();
        String topic = raw.isEmpty() ? "all" : raw.toLowerCase(Locale.ROOT);
        if (!knownHelpTopic(topic))
            return ToolResult.errorWithoutSideEffects(helpTopicError(raw.isEmpty() ? "" : raw.toLowerCase(Locale.ROOT)));
        JsonObject out = new JsonObject();
        out.addProperty("action", "help");
        out.addProperty("topic", topic);
        JsonArray topics = new JsonArray();
        for (String t : HELP_TOPICS) topics.add(t);
        out.add("topics", topics);
        out.addProperty("help", helpText(topic));
        return ToolResult.success(out.toString());
    }

    /** 输入校验：关键参数不是标量（数组 / 对象）直接拒绝，任何权限判定之前就拦下。 */
    @Override public ValidationResult validateInput(JsonObject args) {
        if (hasNonScalarArgs(args))
            return ValidationResult.invalid("BrowserAction 参数类型错误：action / key / submit / modifiers / selector / ref / expectedVersion / targetId / within / maxChars / limit / topic 必须是标量（字符串 / 数字 / 布尔），不能是数组或对象");
        String action = riskText(args, "action").trim().toLowerCase(Locale.ROOT);
        if ("help".equals(action)) {
            String raw = riskText(args, "topic").trim();
            String topic = raw.isEmpty() ? "all" : raw.toLowerCase(Locale.ROOT);
            if (!knownHelpTopic(topic))
                return ValidationResult.invalid(helpTopicError(raw.isEmpty() ? "" : raw.toLowerCase(Locale.ROOT)));
        }
        try {
            if ("extract_content".equals(action)) BrowserContentExtraction.validate(args);
            else if ("read_all".equals(action)) BrowserReadAll.validate(args);
        } catch (IOException bad) {
            return ValidationResult.invalid(bad.getMessage());
        }
        return ValidationResult.ok();
    }

    /** 确认卡上说明这次调用要做什么（D5：为上传、type(submit=true)、press_key(Enter) 补可读中文文案） */
    @Override public String riskDetail(JsonObject args) {
        if (args == null) return null;
        if (hasNonScalarArgs(args)) return "浏览器动作参数类型异常（关键字段不是标量），按高危处理";
        String action = riskText(args, "action").toLowerCase(Locale.ROOT);
        if ("upload".equals(action)) return "上传本机文件到当前网页（可能把本地文件内容发送给站点）";
        if ("type".equals(action) && ToolArguments.bool(args, "submit", false))
            return "在网页里输入文字后按回车（可能提交表单或发送内容）";
        if ("press_key".equals(action) && BrowserKeys.isEnterKey(riskText(args, "key")))
            return "在网页上按回车（可能提交表单或激活按钮）";
        return null;
    }

    /** 阶段一白名单放行时记录的一次性令牌：绑定本次 args 对象，供阶段二活 DOM 复核识别「这次回车是免确认进来的」 */
    private static final class EnterExemption {
        final JsonObject args;
        EnterExemption(JsonObject args) { this.args = args; }
    }

    private static final ThreadLocal<EnterExemption> PENDING_ENTER = new ThreadLocal<EnterExemption>();
    private static final ThreadLocal<EnterExemption> ACTIVE_ENTER = new ThreadLocal<EnterExemption>();

    /** 内置的提交/发送/高危意图词：即使控件是多行文本域（聊天发送框、审批意见并发送框），命中也不能免确认 */
    static final List<String> ENTER_DANGER_WORDS = Collections.unmodifiableList(Arrays.asList(
            "发送", "提交", "确认", "删除", "作废", "审批", "支付", "付款", "转账", "登录", "密码", "验证码",
            "send", "submit", "delete", "pay", "approve", "login", "password"));

    /** 当前线程、当前这次参数是不是阶段一放行出来的 press_key 回车（阶段二据此决定要不要做活 DOM 复核） */
    static boolean enterExemptionFor(JsonObject args) {
        EnterExemption active = ACTIVE_ENTER.get();
        return active != null && active.args == args;
    }

    /** 控件名称是否命中危险动作清单（站点 dangerPolicy / 配置 dangerousPatterns / 离线无法确认的 css 选择器）或内置高危词 */
    static boolean dangerousEnterName(String name, BrowserPolicy policy) {
        if (policy != null) {
            if (!policy.dangerProblem().isEmpty()) return true;
            if (!policy.dangerousSelectors().isEmpty()) return true;   // 离线无法确认选择器不命中：fail-closed
            if (policy.textMatches(name)) return true;
        }
        String lower = name == null ? "" : name.toLowerCase(Locale.ROOT);
        for (String word : ENTER_DANGER_WORDS) if (lower.contains(word)) return true;
        return false;
    }

    /**
     * 阶段二活 DOM 复核：发键之前检查页面 activeElement 的真实属性（BrowserForm active 探针）是不是安全的多行编辑框；
     * 不满足抛 {@link BrowserSession.EnterReviewFailure}（明确未执行、noSideEffect、不挂不确定闩锁），dispatchKey 不会被调用。
     */
    static void verifyLiveEnter(JsonObject active, BrowserPolicy policy) throws BrowserSession.EnterReviewFailure {
        JsonObject target = active != null && active.has("target") && active.get("target").isJsonObject()
                ? active.getAsJsonObject("target") : null;
        String tag = target == null ? "" : BrowserReliability.text(target, "tag");
        String role = target == null ? "" : BrowserReliability.text(target, "role");
        String name = target == null ? "" : BrowserReliability.text(target, "name");
        boolean contentEditable = target != null && BrowserReliability.bool(target, "contentEditable");
        boolean multiline = target != null && BrowserReliability.bool(target, "multiline");
        boolean disabled = target != null && BrowserReliability.bool(target, "disabled");
        boolean readOnly = target != null && BrowserReliability.bool(target, "readOnly");
        boolean textarea = "TEXTAREA".equalsIgnoreCase(tag);
        boolean blocked = "INPUT".equalsIgnoreCase(tag) || "BUTTON".equalsIgnoreCase(tag) || "A".equalsIgnoreCase(tag)
                || "SELECT".equalsIgnoreCase(tag) || "OPTION".equalsIgnoreCase(tag);
        boolean roleOk = role.isEmpty() || "textbox".equalsIgnoreCase(role);
        boolean safe = target != null && !disabled && !readOnly && !blocked
                && (textarea || (contentEditable && multiline)) && roleOk
                && !dangerousEnterName(name, policy);
        if (safe) return;
        String actual = target == null ? "无焦点元素" : tag
                + (role.isEmpty() ? "" : " role=" + role) + (name.isEmpty() ? "" : "「" + name + "」")
                + (multiline ? "" : "（非多行）");
        throw new BrowserSession.EnterReviewFailure("当前实时焦点已变化或不是安全多行编辑框（实际：" + actual
                + "），已阻止免确认回车；请重新 ax_snapshot 或经用户确认后执行");
    }

    /** 阶段一白名单判定：全部满足才返回 true 并写入一次性令牌；任何一项未知/不满足都返回 false（转高危确认） */
    private boolean enterExemptionAllowed(JsonObject args) {
        if (BrowserKeys.hasSubmitModifier(riskText(args, "modifiers"))) return false;
        String ref = riskText(args, "ref").trim();
        String selector = riskText(args, "selector").trim();
        if (ref.isEmpty() && !selector.isEmpty()) return false;   // CSS 选择器离线无法确认控件类型
        BrowserSession session = manager == null ? fixed : manager.existingSession();
        if (session == null) return false;
        String targetId = riskText(args, "targetId").trim();
        if (targetId.isEmpty() && handle != null && handle.bound()) targetId = handle.targetId();
        BrowserSession.EnterContext context = session.enterContext(targetId);
        if (!context.available || context.snapshot == null) return false;
        AccessibilitySnapshot snapshot = context.snapshot;
        if (context.navigatedSinceSnapshot) return false;
        if (snapshot.url().isEmpty() || !snapshot.url().equals(context.tabUrl)) return false;   // 地址未知或快照后页签地址已变：旧快照节点/焦点失效
        AccessibilitySnapshot.Ref target;
        if (!ref.isEmpty()) {
            target = snapshot.resolve(ref);
            if (target == null) return false;
            String expected = riskText(args, "expectedVersion").trim();
            if (expected.isEmpty()) return false;
            if (!expected.equals("ax-" + snapshot.version()) && !expected.equals(String.valueOf(snapshot.version())))
                return false;
        } else {
            if (context.focusStale || context.focusOutside || snapshot.focusOutside()) return false;
            target = snapshot.focusedNode();
            if (target == null) return false;
        }
        if (!"textbox".equalsIgnoreCase(target.role)) return false;
        if (!target.multiline || target.disabled || target.readonly) return false;
        if (dangerousEnterName(target.name, context.dangerPolicy)) return false;
        PENDING_ENTER.set(new EnterExemption(args));
        return true;
    }

    private static String riskText(JsonObject o, String k) {
        if (o == null || !o.has(k) || o.get(k).isJsonNull() || !o.get(k).isJsonPrimitive()) return "";
        try { return o.get(k).getAsString(); }
        catch (RuntimeException invalid) { return ""; }
    }

    @Override public JsonObject schema() {
        JsonObject s=SchemaGenerator.objectSchema("浏览器语义动作",new String[]{"action","selector","within","ref","frameSelector","nextSelector","rowSelector","keySelector","keyAttribute","pageSelector","expectedVersion","receiptSelector","receiptText","value","path","outputPath","targetId","guid","resumeToken","resolution","receiptFrame","promptText","opener","key","modifiers","state","format","siteId","flowId","observationId","x","y","x2","y2","deltaX","deltaY","diff","mode","submit"},new String[]{"action"});
        JsonObject p=s.getAsJsonObject("properties");
        p.getAsJsonObject("action").addProperty("description","动作名；完整动作分类与参数见 action=help（只读静态说明）");
        JsonObject helpTopic=new JsonObject();helpTopic.addProperty("type","string");
        JsonArray helpTopicEnum=new JsonArray();for(String t:HELP_TOPICS)helpTopicEnum.add(t);helpTopic.add("enum",helpTopicEnum);
        helpTopic.addProperty("description","help 主题；省略/all 返回全部");
        p.add("topic",helpTopic);
        for(String k:Arrays.asList("timeoutMs","pages","expectedPages","expectedRecords","firstPage","index","maxResults","maxChars","limit","x","y","x2","y2","deltaX","deltaY")){JsonObject x=new JsonObject();x.addProperty("type","integer");p.add(k,x);}
        for(String k:Arrays.asList("interactive","userConfirmed","switch","follow","custom","regex","gone","diff","submit")){JsonObject x=new JsonObject();x.addProperty("type","boolean");p.add(k,x);}
        p.getAsJsonObject("diff").addProperty("description","ax_snapshot 增量；无基线/导航后回全量并注明");
        p.getAsJsonObject("mode").addProperty("description","type 用：replace（默认，整段换掉）| append（接在已有内容后面）");
        p.getAsJsonObject("submit").addProperty("description","type 用：true = 输完按一次回车（可能提交表单，要确认）");
        p.getAsJsonObject("within").addProperty("description","extract_content 的快照 ref 或唯一 CSS 范围");
        p.getAsJsonObject("maxChars").addProperty("description","extract_content 截断上限，默认 12000");
        p.getAsJsonObject("limit").addProperty("description","read_all 用：最多返回多少条记录（1–200，默认 50）");
        JsonObject fields=new JsonObject();fields.addProperty("type","object");fields.addProperty("description","read_all：字段名→{selector,attr=text|href|value}");p.add("fields",fields);
        JsonObject site=new JsonObject();site.addProperty("type","object");site.addProperty("description","site_save 的站点档案字段，可局部提供");p.add("site",site);
        JsonObject flow=new JsonObject();flow.addProperty("type","object");flow.addProperty("description","flow_save 的流程定义，可局部提供");p.add("flow",flow);
        JsonObject flowInputs=new JsonObject();flowInputs.addProperty("type","object");flowInputs.addProperty("description","flow_run 的参数：参数名 → 值（都是字符串）");p.add("inputs",flowInputs);
        JsonObject steps=new JsonObject();steps.addProperty("type","array");steps.addProperty("description","batch 的 1–20 个顺序步骤；失败即停");
        JsonObject step=new JsonObject();step.addProperty("type","object");steps.add("items",step);p.add("steps",steps); return s;
    }
    @Override public ToolResult execute(JsonObject args) {
        if (hasNonScalarArgs(args))
            return ToolResult.errorWithoutSideEffects("BrowserAction 参数类型错误：action / key / submit / modifiers / selector / ref / expectedVersion / targetId / within / maxChars / limit / topic 必须是标量（字符串 / 数字 / 布尔），不能是数组或对象；未执行");
        String earlyAction = riskText(args, "action").trim().toLowerCase(Locale.ROOT);
        if ("extract_content".equals(earlyAction) || "read_all".equals(earlyAction)) {
            try {
                if ("extract_content".equals(earlyAction)) BrowserContentExtraction.validate(args);
                else BrowserReadAll.validate(args);
            } catch (IOException bad) {
                return ToolResult.errorWithoutSideEffects(bad.getMessage() + "；未执行");
            }
        }
        // 阶段一白名单放行时写入的一次性令牌：只有绑定到本次 args 对象才激活，供阶段二活 DOM 复核识别；
        // 无论成败都在 finally 清理，避免跨调用残留污染。
        EnterExemption pending = PENDING_ENTER.get();
        PENDING_ENTER.remove();
        EnterExemption previous = ACTIVE_ENTER.get();
        if (pending != null && pending.args == args) ACTIVE_ENTER.set(pending);
        else ACTIVE_ENTER.remove();
        boolean[] outerStale = STALE_OBSERVATION.get();
        STALE_OBSERVATION.set(new boolean[1]);
        try {
            // M1 渐进式文档披露：help 在任何会话 / 浏览器探测之前纯静态返回，不建 BrowserSession、不触发 detect / CDP / 确认卡
            if ("help".equals(earlyAction)) return helpResult(args);
            BrowserSession session=manager==null?fixed:manager.session();
            if(session==null)return ToolResult.error(BrowserManager.NOT_READY);
            ToolResult out;
            synchronized(session){
                String actionTabId=text(args,"targetId").trim();
                if(actionTabId.isEmpty()&&handle!=null&&handle.bound())actionTabId=handle.targetId();
                if(actionTabId.isEmpty())actionTabId=session.currentTabId();
                // 实际拿去执行的那一份参数：模型给的这一份；reobserve 换绑之后换成重绑的那一份（带新 ref / expectedVersion 和重观察标记）
                final JsonObject[] executed={args};
                try{out=BrowserTabHandle.around(handle,BrowserTabHandle.safeLabel(text(args,"action")),()->run(session,args));}
                catch(Exception e){out=errorResult(e);}
                if(BrowserClosedLoopSupport.isClosedLoopWriteAction(earlyAction))
                    out=closedLoopAfterRun(session,args,earlyAction,out,actionTabId,executed);
                // 审计（内网浏览器方案 BR8）：一次调用一行摘要；被站点策略 / 危险动作挡下的也记（ok=false）。记的是实际执行的那一份参数
                BrowserAudit.note(manager,confirmGate,auditedUrl(session,args),name(),executed[0],out.ok);
            }
            return out;
        } finally {
            if (outerStale != null) STALE_OBSERVATION.set(outerStale);
            else STALE_OBSERVATION.remove();
            if (previous != null) ACTIVE_ENTER.set(previous);
            else ACTIVE_ENTER.remove();
        }
    }

    /**
     * 闭环收尾：失败之后按 reobserve 参数做一次受控重观察（{@link #reobserveOnStale}），再交给 {@link BrowserClosedLoopSupport#finish}。
     * {@code executed[0]} 是实际拿去执行的那一份参数，换绑之后由重观察换成重绑的那一份（审计按它记）。
     */
    private ToolResult closedLoopAfterRun(final BrowserSession session, final JsonObject args, final String earlyAction,
                                          ToolResult base, String actionTabId, final JsonObject[] executed) {
        final BrowserConfig cl=closedLoopConfig();
        if(!cl.closedLoopDiagnostics)return base;
        final String boundId=actionTabId==null?"":actionTabId;
        final ToolResult[] holder=new ToolResult[]{base};
        final boolean[] reobserved=new boolean[]{false};
        final boolean[] started=new boolean[]{false};
        final int[] candidateCount=new int[]{-1};
        BrowserSession.TabCall<ToolResult> work=new BrowserSession.TabCall<ToolResult>(){
            @Override public ToolResult run()throws IOException{
                started[0]=true;
                ToolResult current=holder[0];
                if(!current.ok&&ToolArguments.bool(args,"reobserve",false)){
                    try{
                        ToolResult ro=reobserveOnStale(args,session,earlyAction,current,candidateCount,executed);
                        if(ro!=null){current=ro;holder[0]=ro;reobserved[0]=ro.ok;}
                    }catch(Exception re){
                        // 走到这里只做过只读的重观察（拉快照 / 探测），换绑后的那一次动作在受控入口里自己转结果、不往外抛；
                        // 而第一次已经被写前预检证明没发出——所以这一次调用确实什么都没发出去
                        holder[0]=ToolResult.errorWithoutSideEffects("重观察路径异常，未自动重发动作："+re.getMessage());
                        current=holder[0];reobserved[0]=false;
                    }
                }
                return BrowserClosedLoopSupport.finish(session,earlyAction,args,current,
                        cl.postActionReadback,cl.closedLoopDiagnostics,actionEventListener,
                        "",taskRevision,reobserved[0],candidateCount[0],boundId);
            }
        };
        try{
            if(!boundId.isEmpty())return session.onTab(boundId,work);
            return work.run();
        }catch(Exception failedOnTab){
            if(started[0])return holder[0];
            return BrowserClosedLoopSupport.finish(session,earlyAction,args,base,false,true,actionEventListener,"",taskRevision,false,-1,boundId);
        }
    }

    private static long epochArg(JsonObject a,String key){
        if(a==null||!a.has(key)||a.get(key).isJsonNull()||!a.get(key).isJsonPrimitive())return 0;
        try{return a.get(key).getAsLong();}catch(RuntimeException bad){return 0;}
    }

    /**
     * reobserve=true 且旧 ref/expectedVersion/epoch 过期时：只做一次受控重观察，唯一命中才换绑执行一次，绝不盲点第一个。
     * 只对「写前预检证明没发出、而且拒因就是绑定的是过期观察」的那一次做（按结构化的拒绝类型认，不看报错文字）；
     * 可能已经发出去的失败（结果不带 noSideEffect）绝不自动再来一次。
     * 换绑后的那一次经 {@link #pageAction} 发出——和第一次执行同一个受控入口：挂起弹窗检查、自动动作闸口、跨页签 / 观察代数守卫、
     * 站点写锁、危险点击确认、下载动作跟踪一个不少（2026-12-22 审查返工 P1-2）；{@code executed[0]} 换成实际执行的那一份参数（审计用）。
     */
    private ToolResult reobserveOnStale(JsonObject a,BrowserSession s,String action,ToolResult first,int[] candidates,
                                        JsonObject[] executed)throws Exception{
        if(first==null||first.ok)return null;
        if(!first.noSideEffect||!staleObservationRefused())return null;
        s.assertAutomaticAllowed();
        String refusal=s.policyRefusal();
        if(refusal!=null&&!refusal.isEmpty())
            return ToolResult.errorWithoutSideEffects("重观察拒绝：站点策略不允许（"+refusal+"），未发出动作");
        String ref=text(a,"ref").trim(),selector=text(a,"selector").trim(),frame=text(a,"frameSelector").trim();
        JsonObject next=a.deepCopy();next.remove("reobserve");
        long epoch=0;
        String target=selector;   // 回执里 reobservedTarget 写的是哪一个（和原来一样：不带 @）
        if(!ref.isEmpty()){
            JsonObject ro=s.reobserveRef(ref);
            int cc=ro.has("candidateCount")?ro.get("candidateCount").getAsInt():0;
            candidates[0]=cc;
            if(!BrowserReliability.bool(ro,"ok"))
                return ToolResult.errorWithoutSideEffects("重观察后拒写（候选数="+cc+"）："+text(ro,"reason")+"；未发出动作，绝不盲点第一个或退化坐标点");
            target=text(ro,"ref");
            // 新引用照模型原来给的写法（带不带 @ 都行，resolve 两种都认）：审计里看到的和拿去执行的是同一份
            next.addProperty("ref",ref.startsWith("@")?"@"+target:target);
            next.addProperty("expectedVersion",text(ro,"expectedVersion"));
            epoch=epochArg(ro,"observationEpoch");
        }else if(!selector.isEmpty()){
            JsonObject p=s.reliability().probe(selector,frame,false);
            int matches=p.has("matches")&&p.get("matches").isJsonPrimitive()?p.get("matches").getAsInt():0;
            candidates[0]=matches;
            if(matches!=1||!BrowserReliability.bool(p,"interactive")||BrowserReliability.bool(p,"disabled")||BrowserReliability.bool(p,"authRequired"))
                return ToolResult.errorWithoutSideEffects("重观察后目标不唯一或不可交互（候选数="+matches+"），未发出动作");
            next.addProperty("expectedVersion",text(p,"pageVersion"));
            epoch=s.observationEpoch();
        }else return null;
        // 模型绑了观察代数：重观察就是换了新的观察，换绑后的那一次绑到这一次重观察的代数上（不带的老行为不变）
        if(epochArg(a,"expectedObservationEpoch")>0&&epoch>0)next.addProperty("expectedObservationEpoch",epoch);
        JsonObject audited=a.deepCopy();
        for(Map.Entry<String,JsonElement> rebound:next.entrySet())
            if(!"reobserve".equals(rebound.getKey()))audited.add(rebound.getKey(),rebound.getValue());
        audited.addProperty("reobserved",true);
        executed[0]=audited;
        ToolResult out=pageAction(s,next,action);
        if(out.ok)out=markReobserved(out,target);
        return out;
    }
    private static ToolResult markReobserved(ToolResult result,String what){
        try{
            JsonObject obj=new JsonParser().parseString(result.output).getAsJsonObject();
            obj.addProperty("reobserved",true);obj.addProperty("reobservedTarget",what);
            return ToolResult.success(obj.toString());
        }catch(RuntimeException notJson){return result;}
    }

    /**
     * 异常转结果。只有写前预检拒绝（{@link BrowserSession.NotDispatched}：动作确定还没发到页面上）带 noSideEffect；
     * 别的异常一律是普通失败——报错文字里写没写「未执行」、动作之后会话停没停下都不看（2026-12-22 审查返工 P1-1）。
     * 过期观察顺手记在本线程上：reobserve=true 只对它做受控重观察。
     */
    private static ToolResult errorResult(Exception e) {
        if (e instanceof BrowserSession.NotDispatched) {
            if (e instanceof BrowserSession.StaleObservation) markStaleObservation();
            return ToolResult.errorWithoutSideEffects(e.getMessage());
        }
        return ToolResult.error(e.getMessage()==null?e.toString():e.getMessage());
    }

    /** 这一次执行里有没有遇到「绑定的是过期观察」的写前拒绝；嵌套执行（流程里的每一步）各记各的 */
    private static final ThreadLocal<boolean[]> STALE_OBSERVATION = new ThreadLocal<boolean[]>();
    private static void markStaleObservation() {
        boolean[] seen = STALE_OBSERVATION.get();
        if (seen != null) seen[0] = true;
    }
    private static boolean staleObservationRefused() {
        boolean[] seen = STALE_OBSERVATION.get();
        return seen != null && seen[0];
    }
    /** 审计里记哪个地址：new_tab 是要去的那个，其余是当前页面的 */
    private static String auditedUrl(BrowserSession s,JsonObject a){return "new_tab".equals(text(a,"action"))?text(a,"value"):s.currentPageUrl();}
    private ToolResult run(BrowserSession s,JsonObject a)throws Exception {
        String action=text(a,"action").toLowerCase(Locale.ROOT),selector=text(a,"selector"),frame=text(a,"frameSelector");
        // 一次性短批次与持久流程共用同一个逐步执行器；里面每一步仍过原工具与嵌套门禁。
        if("batch".equals(action))return batch(s,a);
        // 站点档案（内网浏览器方案 BR15）：列 / 看 / 存。不碰页面、不看暂停状态（人工接管之后正好由用户说「把这个站点记下来」）；
        // 也不走 withHandle——那个会去连浏览器、甚至把它起来，档案不需要
        if("site_list".equals(action))return siteList(s);
        if("site_get".equals(action))return siteGet(s,text(a,"siteId"));
        if("site_save".equals(action))return siteSave(s,a);
        // 可复用流程（内网浏览器方案 BR16）：列 / 看 / 存 / 跑。前三个和站点档案一样不碰页面、不走 withHandle；
        // flow_run 转给 BrowserFlowActions，里面的每一步调的还是本会话这几个工具（回执、确认、审计都是原来那一套）
        if("flow_list".equals(action))return BrowserFlowActions.list(this);
        if("flow_get".equals(action))return BrowserFlowActions.get(this,a);
        if("flow_save".equals(action))return BrowserFlowActions.save(this,a);
        if("flow_run".equals(action))return BrowserFlowActions.run(this,s,a);
        // 这几个动作不看暂停状态（暂停了正是要用它们），但和别的动作一样落在本会话绑定的页签上：
        // 暂停是按页签记的，页面探测更不能探到别的页签上（2026-12-09 审计 P1 #23）
        if("status".equals(action)||"manual_takeover".equals(action)||"resume".equals(action)||"ensure_login".equals(action)){
            return onBoundTab(s,a,new BrowserSession.TabCall<ToolResult>(){
                @Override public ToolResult run()throws IOException{
                    BrowserReliability r=s.reliability();
                    if("status".equals(action)){
                        s.forgetSettledInterrupted();   // 弹窗被用户自己关了：被打断的动作转成带 resumeToken 的暂停，这里才看得到
                        JsonObject state=s.latchState();   // 这个页签自己的暂停 / 不确定，加上整个浏览器的「用户接管」（内网浏览器方案 BR13）
                        state.addProperty("tab",s.currentTabId());   // 现在落在哪个页签上（新窗口跟过去之后靠它确认）
                        // 站点并发锁（内网浏览器方案 BR10）：开没开、等多久、这个页签的站点上有没有别的会话正在操作（取不到页签地址时只报开没开）
                        JsonObject siteLock;
                        try{siteLock=s.siteLockStatus();}catch(IOException unknownSite){siteLock=new JsonObject();siteLock.addProperty("timeoutMs",s.siteLockTimeoutMs());}
                        state.add("siteLock",siteLock);
                        // 当前页面属于哪个站点档案（内网浏览器方案 BR15）：有就带摘要（备注截到 600 字）；完整的一份用 site_get
                        JsonObject site=s.siteSummary();
                        if(site!=null)state.add("site",site);
                        // 上一次动作之后这个页签又开了新窗口（比如定时器里的 window.open）：在这里补报，报过一次就不再报
                        JsonArray newTabs=s.pendingPopups();
                        if(newTabs.size()>0){state.add("newTabs",newTabs);state.addProperty("newTabHint","这个页签在上一次动作之后又开了新窗口；要操作用 switch_tab（传它的 targetId）");}
                        JsonObject dialog=s.pendingDialog();
                        // 页面停在弹窗上时不探页面（探测本身会被弹窗挡住），把弹窗带回去
                        if(dialog==null){
                            JsonObject page=r.probe(selector,frame,false);state.add("page",page);
                            // 是不是没登录（内网浏览器方案 BR9）：地址像登录页、或者页面有可见的登录 / 验证码控件；是的话带原因，模型知道该请用户登录
                            String login=BrowserLogin.problem(text(page,"url"),page);
                            state.addProperty("loginRequired",login!=null);
                            if(login!=null)state.addProperty("loginProblem",login);
                        }else state.add("dialog",dialog);
                        // 配了站点策略时带上放不放行（内网浏览器方案 BR8）：被拒的页面上动作都执行不了，模型在这里看到原因；清单写错了也在这里说
                        if(s.policy().restricted()){JsonObject p=new JsonObject();String refusal=s.policyRefusal();p.addProperty("allowed",refusal==null);p.addProperty("reason",refusal==null?"":refusal);if(!s.policy().problem().isEmpty())p.addProperty("problem",s.policy().problem());state.add("policy",p);}
                        return ok(state);
                    }
                    if("manual_takeover".equals(action))return ok(r.pause(text(a,"value")));
                    // 登录态检查（内网浏览器方案 BR9）：已登录直接回 loggedIn=true；没登录暂停会话并带回原因、resumeToken 和人工接管的提示
                    if("ensure_login".equals(action)){
                        JsonObject out=s.ensureLogin(text(a,"selector"),text(a,"frameSelector"));
                        return BrowserReliability.bool(out,"loggedIn")?ok(out):ToolResult.error(out.toString());
                    }
                    return ok(r.resume(a));
                }
            });
        }
        if("download_status".equals(action))return result(s.downloadStatus(text(a,"guid"),downloadPath(s,a),integer(a,"timeoutMs",10000),this::allowed,backgroundLedger));
        // 等一个下载到终态（内网浏览器方案 BR7）：和 download_status 一样不看暂停状态——等它、核对它都不再碰页面
        if("download_wait".equals(action))return result(s.downloadWait(text(a,"guid"),downloadPath(s,a),integer(a,"timeoutMs",10000),this::allowed,backgroundLedger));
        // 页签管理动作按「本会话绑定的那个页签」的暂停状态把关，页面动作在 onBoundTab 里面（切到绑定的页签之后）把关。
        // 这里以前先查一次会话当前页签的闩锁：当前页签是所有会话共用的，会话 A 暂停了它，
        // 会话 B 在自己没暂停的页签上做什么都被挡（2026-12-10 复核：审计 P1 #23 只修了 onBoundTab 里面那一次）
        String latch=handle==null?null:handle.targetId();
        if("tabs".equals(action))return ToolResult.success(s.tabs());
        if("new_tab".equals(action)){
            s.cursorNavStart("新页签");
            String id=s.createTab(text(a,"value"),latch);
            String out=id.isEmpty()?"已创建标签页: 完成":"已创建标签页: "+id;
            // switch=true：新页签直接归本会话用，后面的动作都落在它上面（多 Agent 并行时各用各的页签）
            if(!id.isEmpty()&&ToolArguments.bool(a,"switch",false)){out+="；"+s.switchTab(id,latch);if(handle!=null)handle.bind(id);}
            // 模型开了一个新页签：告诉界面（工作区切到「浏览器」页）；放在绑定之后，面板直接拿到新页签 targetId
            if(!id.isEmpty()&&manager!=null)manager.pageOpened(handle);
            s.agentActions().advanceEpoch("新页签");
            s.cursorNavDone("已打开新页签");
            return ToolResult.success(out);
        }
        // switch_tab：targetId 原样；或者 opener = 打开它的页签；或者 index = 页签清单里第几个（内网浏览器方案 BR4）
        if("switch_tab".equals(action)){
            s.cursorNavStart("切换页签");
            String target=s.resolveTabRef(text(a,"targetId"),integer(a,"index",0),text(a,"opener"));
            String out=s.switchTab(target,latch);
            if(handle!=null)handle.bind(target);
            // 切到另一个页签也告诉界面：首次用浏览器/子 Agent 复用已开页签时同样展开工作区并把画面跟过去
            if(!target.isEmpty()&&manager!=null)manager.pageOpened(handle);
            s.agentActions().advanceEpoch("切换页签");
            s.cursorNavDone("已切换页签");
            return ToolResult.success(out);
        }
        if("close_tab".equals(action))return ToolResult.success(s.closeTab(text(a,"targetId"),latch));
        final JsonObject args=a;
        // 页面弹出的 alert / confirm / prompt：处理它（prompt 可带 promptText；被它打断的动作在这里接着做完）。
        // 不看暂停 / 不确定状态——被弹窗打断的点击正留着不确定闩锁，要的就是先处理弹窗
        final String pageAction=text(a,"action").toLowerCase(Locale.ROOT);
        if("dialog_accept".equals(pageAction)||"dialog_dismiss".equals(pageAction)){
            return onBoundTab(s,args,new BrowserSession.TabCall<ToolResult>(){
                @Override public ToolResult run()throws IOException{
                    JsonObject out=s.handleDialog("dialog_accept".equals(pageAction),text(a,"promptText"));
                    JsonObject resumed=out.getAsJsonObject("action");
                    return resumed!=null&&"uncertain".equals(text(resumed,"status"))?ToolResult.error(out.toString()):ok(out);
                }
            });
        }
        // 其余动作都落在本会话绑定的页签上；别的会话切页签不会把这里带走。
        // 带了 targetId 时先确认那个页签还在，才把绑定改过去；不存在就报错，原来的绑定不动
        return pageAction(s,args,pageAction);
    }

    /**
     * 受控的页面动作执行入口（2026-12-22 审查返工 P1-2）：页面动作的第一次执行和 {@code reobserve=true} 重观察换绑之后的那一次
     * 都从这里发出，顺序固定、一步不少——
     * ① 下载动作跟踪（{@code noteDownloadAction}：点击 / 按键可能带出下载）→ ② 页面停在弹窗上就带回弹窗，不做页面动作
     * → ③ 自动动作闸口（暂停 / 不确定 / 用户接管 / 站点策略 / 登录页）→ ④ 跨页签 / 观察代数守卫
     * → ⑤ 站点写锁（{@link SiteLockManager#isWrite} 的动作在 {@code onSiteLock} 里做：同一个站点上别的会话正在操作就排队）
     * → ⑥ {@link #onPage}（危险点击确认在它里面）。
     * 这里的任何异常都转成结果往外回（不抛）：写前预检拒绝带 noSideEffect，发出去了之后的失败不带。
     */
    private ToolResult pageAction(final BrowserSession s, final JsonObject a, final String pageAction) {
        if (pageAction.contains("click") || "press_key".equals(pageAction))
            s.noteDownloadAction(pageAction, text(a, "targetId").isEmpty() && handle != null && handle.bound() ? handle.targetId() : text(a, "targetId"));
        return onBoundTab(s,a,new BrowserSession.TabCall<ToolResult>(){
            @Override public ToolResult run()throws IOException{try{
                // 页面停在弹窗上：什么页面动作都做不了，直接把弹窗带回去（不去等命令超时，也不重试）。
                // 这是写前预检：动作还没发出去，结果自带 noSideEffect
                JsonObject dialog=s.pendingDialog();
                if(dialog!=null)return ToolResult.errorWithoutSideEffects(BrowserSession.waitingForDialog(dialog,null).toString());
                // 到这里页签已经切成本会话绑定的那个：按它的状态把关（上面那次查的是会话当时的当前页签，可能是别的会话的）。
                // 走会话的那一个：弹窗被用户自己关了的时候，被打断的动作要先收尾成带 resumeToken 的暂停，模型才有路可走
                s.assertAutomaticAllowed();
                BrowserConfig clGuard=closedLoopConfig();
                if(clGuard.closedLoopDiagnostics&&BrowserClosedLoopSupport.isClosedLoopWriteAction(pageAction)){
                    String expectedTab=text(a,"expectTargetId").trim();
                    String tabProblem=BrowserClosedLoopSupport.crossTabProblem(expectedTab,s.currentTabId());
                    if(tabProblem==null&&!expectedTab.isEmpty()&&!text(a,"targetId").trim().isEmpty()&&!expectedTab.equals(text(a,"targetId").trim()))
                        tabProblem=BrowserClosedLoopSupport.crossTabProblem(expectedTab,text(a,"targetId").trim());
                    if(tabProblem!=null)return ToolResult.errorWithoutSideEffects(tabProblem);
                    long expectedEpoch=epochArg(a,"expectedObservationEpoch");
                    if(expectedEpoch>0&&expectedEpoch!=s.observationEpoch()){
                        markStaleObservation();   // 也是「绑定的是过期观察」：reobserve=true 只对这一类做受控重观察
                        return ToolResult.errorWithoutSideEffects(BrowserClosedLoopSupport.staleEpochProblem(expectedEpoch,s.observationEpoch()));
                    }
                }
                // 写动作在站点并发锁里做（内网浏览器方案 BR10）：同一个站点上别的会话正在操作就排队，等到上限还没轮到就报错（没有执行）；读动作不排队
                if(!SiteLockManager.isWrite(pageAction))return onPage(s,a);
                return s.onSiteLock(new BrowserSession.TabCall<ToolResult>(){
                    @Override public ToolResult run()throws IOException{
                        try{return onPage(s,a);}
                        catch(IOException e){throw e;}
                        catch(Exception e){return errorResult(e);}
                    }
                });
            }catch(Exception e){return errorResult(e);}}
        });
    }
    /** 在本会话绑定的页签上跑一次调用（带了 targetId 就落在那个页签上）；异常转成错误结果 */
    private ToolResult onBoundTab(BrowserSession s,JsonObject a,BrowserSession.TabCall<ToolResult> call){
        try{return s.withHandle(handle,text(a,"targetId"),call);}
        catch(Exception e){return errorResult(e);}
    }
    private ToolResult onPage(BrowserSession s,JsonObject a)throws Exception {
        String action=text(a,"action").toLowerCase(Locale.ROOT),selector=text(a,"selector"),frame=text(a,"frameSelector");
        BrowserReliability r=s.reliability();
        if("network_idle".equals(action))return ToolResult.success(s.waitForNetworkIdle(integer(a,"timeoutMs",15000),800));
        if(action.startsWith("xy_")){
            if(!Arrays.asList("xy_click","xy_doubleclick","xy_rightclick","xy_drag","xy_scroll").contains(action))
                return ToolResult.error("未知视觉动作: "+action);
            JsonObject target=s.visualTarget(a);
            if(!"xy_scroll".equals(action))guardDangerousCoordinate(s,a,target);
            return outcome(s.visualAction(action,a));
        }
        if("download_setup".equals(action)){Path p=downloadPath(s,a);Files.createDirectories(p);return ToolResult.success(s.configureDownloads(p.toString()));}
        if("upload".equals(action))return upload(s,a);
        if("paginate".equals(action))return paginate(s,a);
        if("form".equals(action))return ToolResult.error("form批量副作用已禁用；请逐字段type/select并核对，提交单独click+回执");
        if("snapshot".equals(action))return ok(r.probe(selector,frame,false));
        if("ax_snapshot".equals(action)){JsonObject snap=s.accessibilitySnapshot(ToolArguments.bool(a,"diff",false));JsonObject site=s.siteSummary();if(site!=null)snap.add("site",site);return ok(snap);}   // 站点摘要跟着快照走（内网浏览器方案 BR15）；diff=true 只给增量
        if("ax_find".equals(action))return ok(s.accessibilityFind(text(a,"value"),integer(a,"maxResults",20)));
        if("ax_subtree".equals(action))return ok(s.accessibilitySubtree(text(a,"ref")));
        if("page_text".equals(action))return ok(s.visiblePageText(integer(a,"maxChars",50000)));
        if("extract_content".equals(action))return ok(BrowserContentExtraction.extract(s,a));
        if("read_all".equals(action))return ok(BrowserReadAll.readAll(s,a));
        if("wait_text".equals(action)||"wait_url".equals(action))return ok(r.waitAction(action,a));   // 这两个不用 selector（内网浏览器方案 BR6）
        if("scroll".equals(action)){
            int amount=Math.max(-10000,Math.min(integer(a,"value",600),10000));
            // 普通 scroll 以前直接 evaluate 后返回、没有任何光标事件：补上锚点 AIM + SCROLL 事件（锚点优先最近指针位置，否则视口中心）
            BrowserAgentActionHub.Action cursorWas=s.cursorBegin("scroll");
            boolean emitCursor=!s.cursor().isNone();   // 无订阅者时完全不碰锚点/布局视口，CDP 序列与旧行为一字不差
            try{
                double[] anchor=emitCursor?s.cursorAnchorCss():null;
                if(emitCursor){
                    s.noteCursorCss(anchor[0],anchor[1]);
                    s.cursor().aim(anchor[0],anchor[1],BrowserAgentActionEvent.PLAN_POINT);
                    s.cursor().scroll(anchor[0],anchor[1],BrowserAgentActionEvent.PLAN_POINT,0,amount);
                }
                String scrolled=s.evaluate("(function(){"+BrowserReliability.documentScript(frame)+"d.defaultView.scrollBy(0,"+amount+");return '已滚动，尚未证明新数据加载';})()");
                s.broadcastActivity(BrowserActivity.page("scroll","页面",s.currentTabId()));
                if(emitCursor)s.cursor().result(false,false,BrowserSession.CURSOR_UNVERIFIED);
                return ToolResult.success(scrolled);
            }catch(Exception failed){
                if(emitCursor)s.cursor().result(false,false,BrowserSession.CURSOR_UNCERTAIN);
                throw failed;
            }finally{
                s.cursorEnd(cursorWas);
            }
        }
        if("links".equals(action))return ToolResult.success(s.evaluate("(function(){"+BrowserReliability.documentScript(frame)+"return Array.prototype.map.call(deepQueryAll(d,'a[href]'),function(e){return {text:(e.innerText||'').slice(0,1000),href:e.href}}).slice(0,200)})()"));
        if(!text(a,"ref").isEmpty()) {
            if(Arrays.asList("click","type","select","hover","scroll_into_view").contains(action)) {
                if("click".equals(action))guardDangerousClick(s,a,true);   // 内网浏览器方案 BR8：命中危险动作的要用户确认
                return outcome(follow(s,a,s.accessibilityAction(action,a)));
            }
            if(BrowserSession.FORM_ACTIONS.contains(action))return outcome(s.accessibilityAction(action,a));
            return ToolResult.errorWithoutSideEffects("ref 仅支持 click/type/select/hover/scroll_into_view/upload，以及 select_option/check/uncheck/clear/press_key");
        }
        if(selector.isEmpty()){
            if("press_key".equals(action))return outcome(r.formAction(action,a,null,integer(a,"timeoutMs",10000)));   // 按键发给当前聚焦的元素
            return ToolResult.errorWithoutSideEffects(action+" 需要 selector 参数");
        }
        if(Arrays.asList("wait","wait_selector").contains(action))return ok(BrowserWait.state(a).isEmpty()?r.waitFor(selector,frame,ToolArguments.bool(a,"interactive",true),integer(a,"timeoutMs",10000)):r.waitAction(action,a));   // 带 state 走新的（BR6），不带还是原来的
        if("wait_gone".equals(action))return ok(r.waitAction(action,a));
        if(BrowserSession.FORM_ACTIONS.contains(action))return outcome(r.act(action,a));
        if(Arrays.asList("click","type","select").contains(action)){if("click".equals(action))guardDangerousClick(s,a,false);return outcome(follow(s,a,r.act(action,a)));}
        if("text".equals(action))return ok(r.waitFor(selector,frame,false,integer(a,"timeoutMs",10000)));
        if("table".equals(action)||"table_export".equals(action)){
            r.waitFor(selector,frame,false,integer(a,"timeoutMs",10000));
            String raw=s.evaluate("(function(){"+BrowserReliability.documentScript(frame)+"var list=deepQueryAll(d,"+js(selector)+");if(list.length!==1)throw Error('表格必须唯一');return Array.prototype.map.call(deepQueryAll(list[0],'tr'),function(r){return Array.prototype.map.call(deepQueryAll(r,'th,td'),function(c){return (c.innerText||'').trim()})})})()");
            if("table".equals(action))return ToolResult.success(raw);
            return exportTable(raw,a);
        }
        return ToolResult.error("未知 action: "+action);
    }
    /**
     * 点击之前的危险动作把关（内网浏览器方案 BR8）：没配、没命中直接过；命中了要 userConfirmed=true + 用户在确认卡上点头（{@link BrowserDanger}）。
     * refPath = 引用路径（在快照里那个节点上探），否则是选择器路径。探测只读，动作还没发出去
     */
    private void guardDangerousClick(BrowserSession s,JsonObject a,boolean refPath)throws IOException {
        BrowserPolicy policy=s.dangerPolicy();   // 配置的字样 + 当前站点的 denyClickText（内网浏览器方案 BR15）
        if(!policy.dangerProblem().isEmpty())throw new BrowserSession.NotDispatched("browser.dangerousPatterns 配置有误，点击未执行："+policy.dangerProblem());
        BrowserDanger.Hit hit=BrowserDanger.hit(refPath?s.dangerProbeRef(text(a,"ref")):s.dangerProbeSelector(text(a,"selector"),text(a,"frameSelector")));
        if(hit!=null)BrowserDanger.guard(s.currentOrigin(),hit,a,confirmGate,BrowserDanger.sourceOf(hit,s.currentSite()));
    }
    private void guardDangerousCoordinate(BrowserSession s, JsonObject a, JsonObject target) throws IOException {
        BrowserPolicy policy = s.dangerPolicy();
        if (!policy.dangerProblem().isEmpty())
            throw new IOException("browser.dangerousPatterns 配置有误，坐标动作未执行：" + policy.dangerProblem());
        BrowserDanger.Hit hit = BrowserDanger.hit(s.dangerProbeAt(target.get("x").getAsDouble(), target.get("y").getAsDouble()));
        if (hit != null) BrowserDanger.guard(s.currentOrigin(), hit, a, confirmGate, BrowserDanger.sourceOf(hit, s.currentSite()));
    }

    /** paginate 不做危险确认：翻页按钮命中危险动作（配置的字样，或当前站点档案里的 denyClickText）就在动页面之前拒绝 */
    private void guardPaginateNext(BrowserSession s,String next,String frame)throws IOException {
        BrowserPolicy danger=s.dangerPolicy();
        if(!danger.dangerProblem().isEmpty())throw new IOException("browser.dangerousPatterns 配置有误，paginate 未执行："+danger.dangerProblem());
        BrowserDanger.Hit hit=BrowserDanger.hit(s.dangerProbeSelector(next,frame));
        if(hit!=null)throw new IOException("paginate 未执行：翻页按钮 "+next+" 命中 "+BrowserDanger.sourceOf(hit,s.currentSite())+"（"+hit.pattern+"）；paginate 不做危险确认，请换一个 nextSelector，或从清单里去掉它");
    }
    private ToolResult batch(BrowserSession session, JsonObject args) {
        if (!args.has("steps") || !args.get("steps").isJsonArray())
            return ToolResult.errorWithoutSideEffects("batch 需要 steps 数组（1–20 步）");
        JsonArray steps = args.getAsJsonArray("steps");
        if (steps.size() < 1 || steps.size() > 20) return ToolResult.errorWithoutSideEffects("batch 一次执行 1–20 步");
        BrowserFlow flow = new BrowserFlow(); flow.id = "batch"; flow.name = "一次性浏览器短批次";
        for (JsonElement step : steps) {
            if (!step.isJsonObject()) return ToolResult.errorWithoutSideEffects("batch 的每一步都必须是对象");
            flow.steps.add(step.deepCopy());
        }
        flow = BrowserFlow.normalized(flow);
        List<String> problems = BrowserFlow.problems(flow);
        if (!problems.isEmpty()) return ToolResult.errorWithoutSideEffects("batch 未执行：\n- " + String.join("\n- ", problems));
        JsonObject report = new BrowserFlowRunner(this, session.sites(), workspace).run(flow, null);
        return "completed".equals(text(report, "status")) ? ok(report) : ToolResult.error(report.toString());
    }

    // ==================== 站点档案（内网浏览器方案 BR15） ====================

    private static final String NO_SITE_STORE="没有站点档案目录：这个浏览器会话不是由插件建出来的，或者没挂档案目录";

    // ==================== 可复用流程（内网浏览器方案 BR16） ====================

    /** 本会话的另外几个浏览器工具：流程里的步骤调的就是它们（插件建工具时绑上；同一个页签句柄、同一个确认门）。没绑的，流程里用到那一步时报错 */
    private volatile com.minion.core.agent.ActionLedger batchP2Ledger;
    private volatile String batchP2SessionId = "browser-flow";
    private volatile long batchP2TaskRevision = 1L;
    private volatile java.util.function.Supplier<Boolean> batchP2Extended;
    public void bindBatchP2(com.minion.core.agent.ActionLedger ledger, String sessionId, long taskRevision,
                            java.util.function.Supplier<Boolean> extendedSupplier) {
        this.batchP2Ledger = ledger;
        if (sessionId != null && !sessionId.trim().isEmpty()) this.batchP2SessionId = sessionId;
        this.batchP2TaskRevision = taskRevision;
        this.batchP2Extended = extendedSupplier;
    }
    com.minion.core.agent.ActionLedger batchP2Ledger() { return batchP2Ledger; }
    String batchP2SessionId() { return batchP2SessionId; }
    long batchP2TaskRevision() { return batchP2TaskRevision; }
    java.util.function.Supplier<Boolean> batchP2Extended() { return batchP2Extended; }

    private volatile BrowserTool flowBrowser;
    private volatile BrowserScreenshotTool flowScreenshot;
    private volatile BrowserDebugTool flowDebug;
    public void bindFlowTools(BrowserTool browser,BrowserScreenshotTool screenshot,BrowserDebugTool debug) {
        this.flowBrowser=browser;this.flowScreenshot=screenshot;this.flowDebug=debug;
    }
    // 给 BrowserFlowActions / BrowserFlowRunner 用的几个入口（同一个包里）
    BrowserTool flowBrowser(){return flowBrowser;}
    BrowserScreenshotTool flowScreenshot(){return flowScreenshot;}
    BrowserDebugTool flowDebug(){return flowDebug;}
    /** 本会话的浏览器会话（插件装配的是管理器那一个，固定注入的就是那一个）；没配置 = null。批量作业每行之前看它要不要人 */
    BrowserSession sessionOf(){return manager==null?fixed:manager.session();}
    /** 只读、纯内存：给面板 / 回复卡的浏览器回执缩略图用，绝不触发 Chrome 探测或启动 */
    public BrowserSession existingSessionForUi(){return manager==null?fixed:manager.existingSession();}
    public String boundTargetId(){return handle==null||!handle.bound()?"":handle.targetId();}
    /**
     * 计划任务回合结束时（内网浏览器方案 BR18）：浏览器此刻是不是停在「等人」上——用户接管、登录 / 验证码暂停、上一次动作的结果不确定
     * （{@link BrowserSession#latchState}）。是就返回原因；只看内存里的状态，不连浏览器、不探页面。没人看着的回合里它还停着，
     * 就算模型只调了 status 什么都没做，这一轮也按失败记
     */
    public String latchProblem() {
        BrowserSession session = sessionOf();
        if (session == null) return null;
        JsonObject latch = session.latchState();
        if (!"waiting_user".equals(text(latch, "status"))) return null;
        String why = text(latch, "reason"), uncertain = text(latch, "uncertainAction");
        return "浏览器停下来等人处理：" + (why.isEmpty() ? "（没有说明原因）" : why) + (uncertain.isEmpty() ? "" : "；结果不确定的动作：" + uncertain);
    }
    BrowserManager managerOf(){return manager;}
    public JsonObject hostFacts() {
        BrowserSession current = sessionOf();
        return current == null ? new JsonObject() : current.hostFacts();
    }
    Workspace workspaceOf(){return workspace;}
    ConfirmGate gateOf(){return confirmGate;}

    /**
     * 此刻所在页面的站点档案（browser 子 Agent 派出去那一刻写进它系统提示词用）：没绑页签、或固定 session 的用法 = 会话当前的页签（工具第一次用时就落在它上面）；
     * 绑了就只在会话正落在那个页签上时才算（别的会话切走了不拿来当这个会话的）。只读内存：不连接、不启动浏览器、不探页面。没有档案 / 没有浏览器会话 = null
     */
    public BrowserSite currentSite() {
        BrowserSession session=manager==null?fixed:manager.session();
        if(session==null)return null;
        return handle!=null&&handle.bound()&&!handle.targetId().equals(session.currentTabId())?null:session.currentSite();
    }
    /** 给 browser 子 Agent 系统提示词的那一段「当前站点档案」；没有档案 = 空串 */
    public String currentSiteNotice() {
        BrowserSite site=currentSite();
        if(site==null)return "";
        StringBuilder sb=new StringBuilder("\n\n[当前站点档案（派出去那一刻所在页面的；换了页面以 status / ax_snapshot 里的 site 为准）]\n");
        sb.append("站点：").append(site.title()).append('\n');
        if(!site.briefNotes(600).isEmpty())sb.append("备注：").append(site.briefNotes(600)).append('\n');
        if(!site.denyClickText.isEmpty())sb.append("不要点: ").append(String.join("、",site.denyClickText)).append("（这个站点的规矩，点了要用户确认）\n");
        if(!site.paths.isEmpty())sb.append("常用路径: ").append(entries(site.paths)).append('\n');
        if(!site.selectors.isEmpty())sb.append("常用选择器: ").append(entries(site.selectors)).append('\n');
        return sb.toString();
    }
    private static String entries(Map<String,String> map){
        StringBuilder sb=new StringBuilder();
        for(Map.Entry<String,String> e:map.entrySet()){if(sb.length()>0)sb.append("，");sb.append(e.getKey()).append('=').append(e.getValue());}
        return sb.toString();
    }
    /** site_list：每个档案一行摘要 + 档案目录 + 读不出来的文件 */
    private ToolResult siteList(BrowserSession s) {
        BrowserSiteStore store=s.sites();
        if(store==null)return ToolResult.error(NO_SITE_STORE);
        JsonArray list=new JsonArray();
        for(BrowserSite site:store.list()){
            JsonObject one=new JsonObject();
            one.addProperty("id",site.id);one.addProperty("name",site.name);
            one.add("origins",strings(site.origins));
            one.addProperty("entryUrl",site.entryUrl);one.addProperty("updatedAt",site.updatedAt);
            one.addProperty("denyClickCount",site.denyClickText.size());
            list.add(one);
        }
        JsonObject out=new JsonObject();
        out.addProperty("dir",store.dir()==null?"":store.dir().toString());
        out.add("sites",list);out.add("problems",strings(store.problems()));
        out.addProperty("hint","完整的用 site_get；当前页面还没有的在它上面用 site_save 新建");
        return ok(out);
    }
    private ToolResult siteGet(BrowserSession s,String id)throws IOException {
        BrowserSiteStore store=s.sites();
        if(store==null)return ToolResult.error(NO_SITE_STORE);
        if(id.trim().isEmpty())return ToolResult.error("site_get 需要 siteId（先 site_list 看有哪些）");
        BrowserSite site=store.get(id.trim());
        if(site==null)return ToolResult.error("没有这个站点档案："+id.trim()+"（site_list 看有哪些）");
        return ok(siteJson(site,store));
    }
    /** 一份档案的 JSON（字段原样）+ 文件在哪 */
    private static JsonObject siteJson(BrowserSite site,BrowserSiteStore store){
        JsonObject out=new JsonParser().parse(BrowserSiteStore.jsonOf(site)).getAsJsonObject();
        Path file=store.fileOf(site.id);
        out.addProperty("file",file==null?"":file.toString());
        return out;
    }
    /**
     * site_save：新建 / 修改一份档案。一律要 userConfirmed=true + 用户在确认卡上点头——档案里的 denyClickText 会改变以后在这个站点上
     * 哪些点击要确认（方案里只要求改源和 denyClickText 时确认，这里一律确认，更严）。先校验，有问题的不问用户、直接把问题逐条报出来。
     * siteId 指向已有的档案 = 修改：site 里带了的字段整项替换，没带的保持原值；新站点缺的 id / name / origins 按当前页面取
     */
    private ToolResult siteSave(BrowserSession s,JsonObject a)throws IOException {
        BrowserSiteStore store=s.sites();
        if(store==null)return ToolResult.error(NO_SITE_STORE);
        if(!a.has("site")||!a.get("site").isJsonObject())
            return ToolResult.error("site_save 需要 site（一份档案的 JSON 对象：id / name / origins / entryUrl / notes / denyClickText / paths / selectors / login，可以只带要改的字段）");
        JsonObject patch=a.getAsJsonObject("site");
        String siteId=text(a,"siteId").trim(),patchId=str(patch,"id").trim();
        if(!siteId.isEmpty()&&!patchId.isEmpty()&&!siteId.equals(patchId))
            return ToolResult.error("site_save：site 里的 id（"+patchId+"）和 siteId（"+siteId+"）不一致；档案的 id 就是文件名，不能在这里改（要换显示的名字请带 siteId，只改 name）");
        String id=siteId.isEmpty()?patchId:siteId;
        BrowserSite old=id.isEmpty()?null:store.get(id);
        boolean created=old==null;
        if(id.isEmpty()){
            // 新站点没给 id：按当前页面主机名的第一段（点分十进制的地址整个算，点换成连字符）
            id=hostLabel(pageForDefaults(s,false));
            if(id.isEmpty())return ToolResult.error("site_save：新站点要带 id（小写字母 / 数字 / 下划线 / 连字符，开头是字母或数字），或者先 open 这个站点再存");
            if(store.get(id)!=null)return ToolResult.error("site_save：按当前页面推出的 id「"+id+"」已经有档案了；要改它请带 siteId="+id+"，要另存一份请在 site 里给一个新的 id");
        }
        List<String> changed=new ArrayList<String>(),ignored=new ArrayList<String>();
        BrowserSite merged=created?new BrowserSite():old.copy();
        merged.id=id;
        if(patch.get("origins")==null&&created){
            String origin=BrowserPolicy.originOf(pageForDefaults(s,false));
            if(origin.isEmpty())return ToolResult.error("site_save：新站点要带 origins（至少一个 scheme://host[:port]），或者先 open 这个站点再存");
            merged.origins=new ArrayList<String>();merged.origins.add(origin);changed.add("origins");
        }
        if(patch.get("name")==null&&created){
            merged.name=pageForDefaults(s,true).trim();
            if(merged.name.isEmpty())merged.name=hostLabel(merged.origins.get(0));
            changed.add("name");
        }
        if(given(patch,"name")){merged.name=str(patch,"name");changed.add("name");}
        if(given(patch,"entryUrl")){merged.entryUrl=str(patch,"entryUrl");changed.add("entryUrl");}
        if(given(patch,"notes")){merged.notes=str(patch,"notes");changed.add("notes");}
        List<String> origins=stringList(patch,"origins");if(origins!=null){merged.origins=origins;changed.add("origins");}
        List<String> deny=stringList(patch,"denyClickText");if(deny!=null){merged.denyClickText=deny;changed.add("denyClickText");}
        Map<String,String> paths=stringMap(patch,"paths");if(paths!=null){merged.paths=paths;changed.add("paths");}
        Map<String,String> selectors=stringMap(patch,"selectors");if(selectors!=null){merged.selectors=selectors;changed.add("selectors");}
        if(patch.has("login")){merged.login=patch.get("login").isJsonNull()?null:loginOf(patch.get("login"));changed.add("login");}
        for(Map.Entry<String,JsonElement> e:patch.entrySet())
            if(!SITE_FIELDS.contains(e.getKey()))ignored.add(e.getKey());
        List<String> wrong=BrowserSite.problems(merged);
        if(!wrong.isEmpty())return ToolResult.error("站点档案不合规，没有保存：\n- "+String.join("\n- ",wrong));
        BrowserSite clean=BrowserSite.normalized(merged);   // 卡片上写的是存下去之后的样子（去空白、去重之后的源和字样）
        String what=(created?"新建站点档案「":"修改站点档案「")+clean.title()+"」："+String.join("、",clean.origins)
                +(clean.denyClickText.isEmpty()?"":"；不要点的字样："+String.join("、",clean.denyClickText))
                +(created?"":"；改的字段："+String.join("、",changed))+"。存在 "+store.fileOf(merged.id);
        if(!ToolArguments.bool(a,"userConfirmed",false))
            return ToolResult.error("站点档案没有保存："+what+"。先向用户说明——尤其是 denyClickText，它决定以后在这个站点上哪些点击要用户确认——取得同意后带 userConfirmed=true 重新调用（会弹确认卡，由用户决定）");
        if(confirmGate==null)return ToolResult.error("站点档案没有保存："+what+"。这个会话没有用户确认通道");
        if(!confirmGate.check(BrowserDanger.card(what),new JsonObject()))
            return ToolResult.error("站点档案没有保存："+what+"。用户没有确认，或者当前运行环境没有确认通道");
        store.save(merged);
        JsonObject out=new JsonObject();
        out.addProperty("saved",true);out.addProperty("created",created);
        out.add("changed",strings(changed));out.add("ignored",strings(ignored));
        out.add("site",siteJson(store.get(merged.id),store));
        out.addProperty("hint","下一次 status / ax_snapshot 就带它的摘要；要改再带 siteId="+merged.id);
        return ok(out);
    }
    /** site 里认得的字段；别的不报错，回在 ignored 里 */
    private static final List<String> SITE_FIELDS=Arrays.asList("id","name","origins","entryUrl","notes","denyClickText","paths","selectors","login");
    /** site_save 按当前页面取默认值时看哪个页面：没绑页签、或固定 session 的用法 = 会话当前的页签（工具第一次用时就落在它上面）；绑了就只在会话正落在那个页签上时才算。不连接、不启动浏览器 */
    private String pageForDefaults(BrowserSession s,boolean title){
        if(handle!=null&&handle.bound()&&!handle.targetId().equals(s.currentTabId()))return "";
        return title?s.currentPageTitle():s.currentPageUrl();
    }
    /** 主机名的第一段当档案 id（oa.corp.local → oa）；点分十进制的地址整个算（127.0.0.1 → 127-0-0-1）；拼不出合法 id = 空串
     *  （IPv6 字面量不推：去掉括号之后会剩下一段像 id 的数字，如 [2001:db8::1] → 2001；空白页没有主机名） */
    static String hostLabel(String url){
        String origin=BrowserPolicy.originOf(url);
        if(origin.isEmpty())return "";
        String host=origin.substring(origin.indexOf("//")+2);
        if(host.startsWith("["))return "";
        int colon=host.indexOf(':');
        if(colon>=0)host=host.substring(0,colon);
        if(host.matches("\\d{1,3}(\\.\\d{1,3}){3}"))host=host.replace('.','-');
        else if(host.indexOf('.')>=0)host=host.substring(0,host.indexOf('.'));
        host=host.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]","");
        return BrowserSite.ID.matcher(host).matches()?host:"";
    }
    private static boolean given(JsonObject o,String k){JsonElement v=o.get(k);return v!=null&&!v.isJsonNull();}
    private static String str(JsonObject o,String k)throws IOException{
        JsonElement v=o.get(k);
        if(v==null||v.isJsonNull())return "";
        if(!isString(v))throw new IOException("site 里的 "+k+" 要是字符串");
        return v.getAsString();
    }
    /** JSON 字符串（数字、true/false 都不算：档案里没有哪个字段是该写成数字的，写错了要说清） */
    private static boolean isString(JsonElement v){return v.isJsonPrimitive()&&v.getAsJsonPrimitive().isString();}
    /** 字符串数组；没带 = null；类型不对抛 IOException 说清是哪个字段 */
    private static List<String> stringList(JsonObject o,String k)throws IOException{
        JsonElement v=o.get(k);
        if(v==null||v.isJsonNull())return null;
        if(!v.isJsonArray())throw new IOException("site 里的 "+k+" 要是数组");
        List<String> out=new ArrayList<String>();
        for(JsonElement e:v.getAsJsonArray()){
            if(!isString(e))throw new IOException("site 里的 "+k+" 每一项要是字符串");
            out.add(e.getAsString());
        }
        return out;
    }
    private static Map<String,String> stringMap(JsonObject o,String k)throws IOException{
        JsonElement v=o.get(k);
        if(v==null||v.isJsonNull())return null;
        if(!v.isJsonObject())throw new IOException("site 里的 "+k+" 要是对象");
        Map<String,String> out=new LinkedHashMap<String,String>();
        for(Map.Entry<String,JsonElement> e:v.getAsJsonObject().entrySet()){
            if(!isString(e.getValue()))throw new IOException("site 里的 "+k+" 的值要是字符串");
            out.put(e.getKey(),e.getValue().getAsString());
        }
        return out;
    }
    private static BrowserSite.Login loginOf(JsonElement value)throws IOException{
        if(!value.isJsonObject())throw new IOException("site 里的 login 要是对象（mode / urlPatterns / successHints）");
        JsonObject o=value.getAsJsonObject();
        BrowserSite.Login login=new BrowserSite.Login();
        login.mode=str(o,"mode");
        login.urlPatterns=stringList(o,"urlPatterns");if(login.urlPatterns==null)login.urlPatterns=new ArrayList<String>();
        login.successHints=stringList(o,"successHints");if(login.successHints==null)login.successHints=new ArrayList<String>();
        return login;
    }
    private static JsonArray strings(List<String> items){
        JsonArray out=new JsonArray();
        for(String item:items)out.add(item);
        return out;
    }
    private ToolResult exportTable(String raw,JsonObject a)throws Exception {
        JsonElement parsed=new JsonParser().parse(raw);
        if(!parsed.isJsonArray())return ToolResult.error("页面表格结果不是二维数组，未导出");
        JsonArray rows=parsed.getAsJsonArray();int expected=integer(a,"expectedRecords",-1);
        if(expected>=0&&rows.size()!=expected)return ToolResult.error("表格行数验收失败：期望 "+expected+"，实际 "+rows.size()+"（含表头）；未导出");
        String rawOutput=text(a,"outputPath");if(rawOutput.isEmpty())return ToolResult.error("table_export需要新outputPath .csv");
        Path output=path(rawOutput);if(!output.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".csv"))
            return ToolResult.error("table_export的outputPath须为.csv");
        if(Files.exists(output))return ToolResult.error("表格CSV已存在，不覆盖: "+output);
        if(output.getParent()!=null)Files.createDirectories(output.getParent());
        String csv=tableCsv(rows);Path stage=Files.createTempFile(output.getParent(),".minion-table-",".csv");
        try{
            Files.write(stage,csv.getBytes(StandardCharsets.UTF_8));
            try{Files.move(stage,output,StandardCopyOption.ATOMIC_MOVE);}
            catch(AtomicMoveNotSupportedException unsupported){Files.move(stage,output);}
        }finally{Files.deleteIfExists(stage);}
        return ToolResult.success("网页表格已导出："+rows.size()+" 行（含表头）\n"+output
                +"\nSHA-256="+ArtifactVerifier.sha256(output)+"\n已按CSV规则转义，并对= + - @开头的单元格前置单引号，降低表格公式注入风险。");
    }
    static String tableCsv(JsonArray rows) {
        StringBuilder csv=new StringBuilder("﻿");int cells=0;
        for(JsonElement rowValue:rows){
            if(!rowValue.isJsonArray())throw new IllegalArgumentException("表格行不是数组");
            JsonArray row=rowValue.getAsJsonArray();
            for(int c=0;c<row.size();c++){
                if(++cells>100000)throw new IllegalArgumentException("表格超过100000单元格，请分页导出");
                String value=row.get(c).isJsonNull()?"":row.get(c).getAsString();
                if(value.length()>100000)throw new IllegalArgumentException("单元格超过100000字符");
                if(value.startsWith("=")||value.startsWith("+")||value.startsWith("-")||value.startsWith("@"))value="'"+value;
                if(c>0)csv.append(',');csv.append('"').append(value.replace("\"","\"\"")).append('"');
            }
            csv.append("\r\n");
        }
        return csv.toString();
    }
    /** 上传：selector（可配 frameSelector 指明控件在同源 frame 里）或 ax_snapshot 给的 ref（跨进程 iframe 也行）。 */
    private ToolResult upload(BrowserSession s,JsonObject a)throws Exception {
        String selector=text(a,"selector"),ref=text(a,"ref");
        if(selector.isEmpty()&&ref.isEmpty())return ToolResult.error("upload需要selector或ref");
        if(text(a,"path").isEmpty())return ToolResult.error("upload需要path");
        if(BrowserLogin.loginPageReason(s.currentPageUrl())!=null)return ToolResult.error("登录保护页禁止上传文件");
        List<String> files=new ArrayList<String>();for(String raw:text(a,"path").split("[,\\n]")){if(raw.trim().isEmpty())continue;Path p=path(raw.trim()).toRealPath();if(!allowed(p))throw new IOException("上传文件的真实路径越出工作区（符号链接也不能绕过）");if(!Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS))throw new IOException("上传文件不存在或不是普通文件");files.add(p.toString());}
        if(files.isEmpty())return ToolResult.error("没有可上传文件");
        String receipt=text(a,"receiptSelector"),frame=text(a,"frameSelector");
        if(!receipt.isEmpty()&&BrowserReliability.matches(s.receiptProbe(a,receipt,false),text(a,"receiptText")))return ToolResult.error("上传回执在选择文件前已存在，不能将旧回执当本次上传成功；未执行");
        String selected;
        if(!ref.isEmpty()){
            // 版本/登录/页面版本校验与不确定闩锁都在 accessibilityAction 里
            JsonObject args=a.deepCopy();JsonArray list=new JsonArray();for(String file:files)list.add(file);args.add("files",list);
            s.accessibilityAction("upload",args);
            selected="已选择 "+files.size()+" 个文件（尚未验证上传成功，必须核对服务端页面回执）";
        }else{
            s.reliability().beginUncertain("upload");
            try{selected=s.uploadUnchecked(selector,frame,files);}
            catch(Exception e){s.reliability().failedUncertain("上传结果不确定，人工核对后恢复");throw e;}
        }
        if(receipt.isEmpty()){s.reliability().finishUncertain();return ToolResult.success(selected);}
        JsonObject observed;
        try{observed=s.receiptWait(a,receipt,integer(a,"timeoutMs",10000));}
        catch(IOException|RuntimeException e){
            // 回执没等到：不能让模型当成「没传」再来一遍。挂上暂停，给人工一个 resumeToken
            // （ref 路径的不确定闩锁在 accessibilityAction 里选完文件就解开了，这里不补就一直没有）
            s.reliability().failedUncertain("上传后没有等到页面回执，人工核对后恢复: "+e.getMessage());throw e;
        }
        if(!BrowserReliability.matches(observed,text(a,"receiptText"))){s.reliability().failedUncertain("上传页面回执不匹配，人工核对后恢复");throw new IOException("上传页面回执不匹配");}
        s.reliability().finishUncertain();JsonObject out=new JsonObject();out.addProperty("status","passed");out.addProperty("scope","page_upload_receipt_not_server_content_hash");out.add("receipt",observed);return ok(out);
    }
    private ToolResult paginate(BrowserSession s,JsonObject a)throws Exception {
        String container=text(a,"selector"),row=text(a,"rowSelector"),key=text(a,"keySelector"),attribute=text(a,"keyAttribute"),marker=text(a,"pageSelector"),frame=text(a,"frameSelector"),next=text(a,"nextSelector");
        if(container.isEmpty()||row.isEmpty()||(key.isEmpty()&&attribute.isEmpty())||next.isEmpty())return ToolResult.error("paginate需要selector/rowSelector、keySelector或keyAttribute、nextSelector；禁止无唯一键盲抓取");
        String rawOutput=text(a,"outputPath");
        Path output=rawOutput.isEmpty()?null:path(rawOutput);
        // format=csv：各页按表头合并成一份 CSV，原来的 JSON 证据放在旁边（内网浏览器方案 BR7）
        boolean csv="csv".equalsIgnoreCase(text(a,"format"))||(output!=null&&output.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".csv"));
        if(csv&&output==null)return ToolResult.error("format=csv 需要新的 outputPath（.csv）");
        if(csv&&!output.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".csv"))return ToolResult.error("format=csv 的 outputPath 须为 .csv");
        if(output!=null&&Files.exists(output))return ToolResult.error("分页证据输出已存在，不覆盖: "+output);
        if(csv&&Files.exists(evidenceOf(output)))return ToolResult.error("分页证据输出已存在，不覆盖: "+evidenceOf(output));
        guardPaginateNext(s,next,frame);   // 翻页按钮命中危险动作：动页面之前就拒绝（内网浏览器方案 BR8）
        String capture="(function(){"+BrowserReliability.documentScript(frame)
            +"var cs=deepQueryAll(d,"+js(container)+");if(cs.length!==1)throw Error('容器必须唯一');var rr=deepQueryAll(cs[0],"+js(row)+");if(rr.length>10000)throw Error('单页超过10000行');var rows=Array.prototype.map.call(rr,function(r){var kk="+(key.isEmpty()?"[r]":"deepQueryAll(r,"+js(key)+")")+";if(kk.length!==1)throw Error('行主键必须唯一匹配');return {key:String("+(attribute.isEmpty()?"kk[0].innerText||kk[0].textContent||''":"kk[0].getAttribute("+js(attribute)+")||''")+").trim(),text:String(r.innerText||r.textContent||'').trim(),cells:Array.prototype.map.call(deepQueryAll(r,'th,td'),function(c){return (c.innerText||'').trim()})}});var hh=Array.prototype.map.call(deepQueryAll(cs[0],'tr th'),function(c){return (c.innerText||'').trim()});var mm="+(marker.isEmpty()?"[]":"deepQueryAll(d,"+js(marker)+")")+";if(mm.length>1)throw Error('页标识必须唯一');return {url:d.location.href,marker:mm.length?String(mm[0].innerText||mm[0].textContent||'').trim():'',header:hh,rows:rows};})()";
        PaginationEvidence evidence=new PaginationEvidence();int max=Math.max(1,Math.min(integer(a,"pages",5),100)),timeout=integer(a,"timeoutMs",10000),bytes=0;boolean exhausted=false;
        for(int i=0;i<max;i++){
            s.reliability().waitFor(container,frame,false,timeout);
            JsonObject page=BrowserReliability.object(s.inspect(capture));bytes+=page.toString().length();if(bytes>8*1024*1024)throw new IOException("分页证据超过8MB上限");
            page.add("page",s.reliability().probe(container,frame,false));
            if(!evidence.add(page))break;
            JsonObject n=s.reliability().probe(next,frame,true);
            if(n.get("matches").getAsInt()==0||BrowserReliability.bool(n,"disabled")){exhausted=true;break;}
            if(i+1==max)break;
            if(!BrowserReliability.bool(n,"interactive"))throw new IOException("下一页不可交互；未点击");
            String old=PaginationEvidence.fingerprint(page);
            s.reliability().beginUncertain("paginate_next");
            try{
                JsonObject clicked=BrowserReliability.object(s.inspect(BrowserReliability.script(frame,next,true,"if(!info.interactive||info.authRequired||info.pageVersion!=="+js(text(n,"pageVersion"))+")throw Error('下一页状态改变');e.click();return {executed:true};")));
                s.markFocusStale();   // 翻页点击可能移焦（AJAX 无刷新翻页 URL 不变）：置 focusStale，无 ref 回车需重新快照
                if(!BrowserReliability.bool(clicked,"executed"))throw new IOException("翻页没有执行回执");
                long end=BrowserReliability.deadline(timeout);boolean changed=false;String candidate="";int consistent=0;
                do{JsonObject current=BrowserReliability.object(s.inspect(capture));String fingerprint=PaginationEvidence.fingerprint(current);
                    if(current.getAsJsonArray("rows").size()>0&&!old.equals(fingerprint)){consistent=fingerprint.equals(candidate)?consistent+1:1;candidate=fingerprint;if(consistent>=2){changed=true;break;}}else{consistent=0;candidate="";}
                    ArtifactVerifier.pause(100);
                }while(System.nanoTime()<end);
                if(!changed){s.reliability().failedUncertain("下一页数据未变化；不计新页、不再次点击");JsonObject report=evidence.report(false,integer(a,"expectedPages",-1),integer(a,"expectedRecords",-1),integer(a,"firstPage",-1));report.addProperty("status","failed");report.addProperty("reason","duplicate_or_unchanged_page");return save(report,output,csv);}
                s.reliability().finishUncertain();
            }catch(Exception e){s.reliability().failedUncertain("翻页回执不确定，禁止再次点击");JsonObject report=evidence.report(false,integer(a,"expectedPages",-1),integer(a,"expectedRecords",-1),integer(a,"firstPage",-1));report.addProperty("status","unknown");report.addProperty("reason",e.getMessage());report.add("automation",s.automationState());return save(report,output,csv);}
        }
        return save(evidence.report(exhausted,integer(a,"expectedPages",-1),integer(a,"expectedRecords",-1),integer(a,"firstPage",-1)),output,csv);
    }
    private ToolResult save(JsonObject report,Path output,boolean csv)throws Exception {
        if(csv)return saveCsv(report,output);
        String json=report.toString();
        if(output!=null){ArtifactVerifier.checkPath(output,this::allowed);if(output.getParent()!=null)Files.createDirectories(output.getParent());Files.write(output,json.getBytes(StandardCharsets.UTF_8),StandardOpenOption.CREATE_NEW);JsonObject summary=report.deepCopy();summary.remove("records");summary.addProperty("evidencePath",output.toString());summary.addProperty("sha256",ArtifactVerifier.sha256(output));return result(summary);}
        if(json.length()>60000){JsonObject summary=report.deepCopy();summary.remove("records");summary.addProperty("recordsOmitted",true);summary.addProperty("reason","输出过大，需指定新outputPath保存完整记录；不可按省略结果认定已交付");summary.addProperty("status","partial");return result(summary);}return result(report);
    }
    /** download_setup / download_status / download_wait 不带 path、也没配 browser.downloadDir 时用的目录（工作区下；内网浏览器方案 BR7 说默认限 browser-downloads/）。
     *  换目录：tools.json 的 browser.downloadDir（BR11，默认空）或调用时带 path，都仍须在工作区内 */
    static final String DEFAULT_DOWNLOAD_DIR=BrowserSession.DEFAULT_DOWNLOAD_DIR;
    /** 不带 path 时用 tools.json 配的下载目录（内网浏览器方案 BR11；没配就是 browser-downloads），和 path 一样只能在工作区内 */
    private Path downloadPath(BrowserSession s,JsonObject a)throws IOException{return path(text(a,"path").isEmpty()?s.defaultDownloadDir():text(a,"path"));}
    /** format=csv 时原来的 JSON 证据放哪：同名，扩展名换成 .json */
    private static Path evidenceOf(Path csv){return csv.resolveSibling(csv.getFileName().toString().replaceAll("\\.[Cc][Ss][Vv]$",".json"));}
    /** format=csv 的收尾：有记录就写 CSV（不覆盖已有的），JSON 证据写在旁边；回的是证据的结论 + CSV 的路径 / 行数 / 列 / SHA-256 */
    private ToolResult saveCsv(JsonObject report,Path csv)throws Exception {
        Path evidencePath=evidenceOf(csv);
        if(Files.exists(evidencePath))return ToolResult.error("分页证据输出已存在，不覆盖: "+evidencePath);
        JsonArray records=report.getAsJsonArray("records");
        JsonObject merged=new JsonObject();merged.addProperty("path",csv.toString());merged.addProperty("written",false);
        if(records.size()>0){
            if(Files.exists(csv))return ToolResult.error("CSV已存在，不覆盖: "+csv);
            JsonArray table=PaginationEvidence.csvTable(records);
            writeNew(csv,tableCsv(table).getBytes(StandardCharsets.UTF_8));
            merged.addProperty("written",true);merged.addProperty("rows",records.size());
            JsonArray columns=new JsonArray();for(JsonElement c:table.get(0).getAsJsonArray())columns.add(c);
            merged.add("columns",columns);merged.addProperty("sha256",ArtifactVerifier.sha256(csv));
        }
        report.add("csv",merged);
        writeNew(evidencePath,report.toString().getBytes(StandardCharsets.UTF_8));
        JsonObject summary=report.deepCopy();summary.remove("records");summary.addProperty("evidencePath",evidencePath.toString());
        summary.addProperty("sha256",ArtifactVerifier.sha256(evidencePath));return result(summary);
    }
    /** 只新建、不覆盖：先写同目录的临时文件，再原子地挪到目标名 */
    private static void writeNew(Path target,byte[] bytes)throws IOException {
        if(Files.exists(target))throw new IOException("文件已存在，不覆盖: "+target);
        if(target.getParent()!=null)Files.createDirectories(target.getParent());
        Path stage=Files.createTempFile(target.getParent(),".minion-write-",".tmp");
        try{
            Files.write(stage,bytes);
            try{Files.move(stage,target,StandardCopyOption.ATOMIC_MOVE);}
            catch(AtomicMoveNotSupportedException unsupported){Files.move(stage,target);}
        }finally{Files.deleteIfExists(stage);}
    }
    private Path path(String raw)throws IOException {if(workspace==null)throw new IOException("功能未配置工作区");Path p=PathsGuard.resolve(workspace.cwd().toString(),raw).toAbsolutePath().normalize();ArtifactVerifier.checkPath(p,this::allowed);return p;}
    private boolean allowed(Path p){return workspace!=null&&PathsGuard.inside(workspace.workDir(),p);}
    /** 动作的结果：被页面弹窗打断（waiting_user）不算成功——模型得先去处理弹窗，不能当成「点过了」 */
    private static ToolResult outcome(JsonObject o){return "waiting_user".equals(text(o,"status"))?ToolResult.error(o.toString()):ok(o);}
    /** click 带 follow=true 且真的开了新页签：切过去，本会话的页签绑定也改过去（内网浏览器方案 BR4）。没开新页签时 follow 不起作用 */
    private JsonObject follow(BrowserSession s,JsonObject a,JsonObject out)throws IOException{
        if(out==null||!ToolArguments.bool(a,"follow",false)||!out.has("newTab"))return out;
        String target=text(out.getAsJsonObject("newTab"),"targetId");
        if(target.isEmpty())return out;
        // 点击本身已经成功了：新页签刚开就自己关掉之类的情况，跟不过去就如实说跟不过去，不能把这次点击报成失败
        try{s.switchTab(target,handle==null?null:handle.targetId());}
        catch(IOException|RuntimeException gone){
            out.addProperty("followed",false);
            out.addProperty("followError",gone.getMessage()==null?gone.toString():gone.getMessage());
            return out;
        }
        if(handle!=null)handle.bind(target);
        out.addProperty("followed",true);
        return out;
    }
    private static ToolResult result(JsonObject o){return "passed".equals(text(o,"status"))?ok(o):ToolResult.error(o.toString());}
    private static ToolResult ok(JsonObject o){return ToolResult.success(o.toString());}
    private static String js(String s){return BrowserReliability.js(s);}
    private static String text(JsonObject o,String k){return BrowserReliability.text(o,k);}
    private static int integer(JsonObject o,String k,int d){return ToolArguments.integer(o,k,d);}
}
