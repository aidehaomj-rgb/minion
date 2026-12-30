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
    /** P1-4：当前生效 cancelReceipt 开关（供 RuntimeLedger 浏览器取消出口判断）。 */
    public boolean cancelReceiptEnabled(){return closedLoopConfig().cancelReceiptEnabled;}

    /** P1-4：安全读取当前 BrowserSession（manager/fixed/session 任一为 null 或抛异常都返回 null）。 */
    public BrowserSession browserSessionOrNull(){
        try{return manager==null?fixed:manager.session();}catch(RuntimeException e){return null;}
    }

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
    public BrowserActionTool(BrowserManager manager,Workspace workspace,BrowserTabHandle handle,ConfirmGate confirmGate) {
        this.fixed=null;this.manager=manager;this.workspace=workspace;this.handle=handle;this.confirmGate=confirmGate;
        // 内置技能 browser-automation、browser 子 Agent 的提示词、SkillAdmin 拿不到配置实例，读的是各自类里的静态副本：建工具的时候同步一次
        BrowserConfig live=manager==null?null:manager.config();
        if(live!=null)live.publishGlobals();
    }
    /** 这一次调用用的配置（tools.json 的 browser 段；固定 session 的用法和没接管理器的时候是出厂值） */
    private BrowserConfig cfg(){return closedLoopConfig();}
    @Override public String name() { return "BrowserAction"; }
    @Override public String description() {
        // 常驻描述 ≤350 字符（M1SchemaSlimmingTest 守着），R2 的 Schema 预算也只够这么多：这里只留动作分类、安全和「去哪儿看详细的」，
        // ax_find / ax_subtree / xy_* / paginate / help 的完整清单在 HELP_OVERVIEW 和操作纪律里
        return "浏览器语义动作（只读/写按风险确认）。"
                + "读：status/ax_snapshot/extract_content/read_all/wait*；"
                + "动：click/type/upload；"
                + "管：tabs/flow_*/site_*/ensure_login。"
                + "安全：站点清单外不操作，危险动作需 userConfirmed=true 且确认卡同意，登录/验证码由人处理，上传/回车按确认规则，不绕过确认或接管；"
                + "子 Agent 无确认通道，upload、需确认的 site_save 不可用。"
                + "详见 browser-automation、BrowserAction(action=\"help\", topic=\"discipline|form|wait|export|site|flow|visual\")";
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
            + "可选闭环参数：reobserve=true 时旧 ref/观察过期会先做一次受控重观察、同 frame 唯一候选才换绑执行，歧义拒写不盲点；expectTargetId 绑定目标页签、expectedObservationEpoch 绑定观察代数（探测 / 回执里给的 observationEpoch），对不上就不发；回执 closedLoop 块给出 verified/uncertain/not_sent（tools.json browser.postActionReadback / closedLoopDiagnostics 默认开，关掉恢复基线路径）。"
            + "业务回执（tools.json browser.truthReceiptEnabled，默认关）：开着时真正发了出去的写动作，结果里多一个 businessTruth 块，只按这次动作发出之后、本页签上的服务端响应判 businessConfirmed / businessUnconfirmed / unknown（页面回执出来了不等于业务成功）；"
            + "truthUrlContains=响应地址要包含的字样，同地址的请求分不清时必带，候选不止一条判 unknown；truthSuccessText=响应正文必须包含的字样，不带就只看状态码；truthFailText=正文里出现即算业务拒绝。"
            + "truthReceiptStrict=true 时没确认的会让会话暂停（waiting_user），人工核对后带 resumeToken 调 resume，之后同一个目标的点击照常发出。"
            + "坐标兜底（仅当 tools.json browser.coordinateFallbackEnabled=true 且调用传 allowCoordinate=true 时进入）：参数 allowCoordinate=true 表示请求对无 ref/无选择器目标（如 canvas）做坐标兜底；"
            + "必须先经 BrowserScreenshot 观察并提供 observationId、expectedVersion（截图页版本）和图内非负整数 x/y（限制在该截图 imageWidth/imageHeight 像素范围内，非整数/负数/超界一律按 invalid_coordinate 写前拒绝、noSideEffect=true，绝不盲点）；"
            + "可选 expectedObservationEpoch（观察代数）与 expectTargetId（期望页签）对不上则不执行。仍需 userConfirmed=true 且只走一次标准危险确认守卫链（命中危险字样时卡片写明命中危险，未命中时一张坐标兜底确认卡）；"
            + "计划任务无人值守（BrowserUnattended）且会话非自动批准/完全授权时不弹 GUI 卡、问=拒不执行（noSideEffect=true）。坐标兜底不穿透封闭 Shadow DOM，开关关闭时传 allowCoordinate=true 也会明确拒绝。"
            + "定位回执补充（tools.json browser.targetPathEnabled=true，默认关）：有 selector 的定位动作回执附 targetPath（targetId 为实际执行页、frameChain 解析 frameSelector 链、openShadowChain 仅列开放 Shadow 宿主标识、绝不穿透 closed shadow、ref、observationEpoch、matches），"
            + "失败结果附机器可读 errorCode（同时给 code，原中文错误保留在 message/原字段）：ambiguousTarget=多候选歧义未写、crossOriginFrame=frameSelector 找不到目标 frame 或跨域不可访问、not_found=元素未找到（含封闭 shadow 内不可见）、stale=观察过期或版本不符；无定位目标的动作不附加 targetPath。"
            + "页签审计（browser.tabAuditEnabled=true，默认关）：status 返回 tabAudit（tabAuditScope=global_recent，表示全局跨会话最近 50 条页签归属事件而非仅当前会话）与 tabAuditTotal（全局累计事件数），"
            + "releaseReason 常见值 completed/timeout/steer/manual/rebind（改绑切回共享默认页）/destroyed（页签被外部关闭销毁）；审计不记录 type 输入正文。"
            + "取消分级回执（browser.cancelReceiptEnabled=true，默认关）：取消结果附 cancelReceipt（state/localExited/cancelRequested/descendantPossible/serverStoppedConfirmed/detail）——"
            + "state 五档：requested=仅发出取消请求、未确认停止；driverAck=驱动/宿主已执行停止但本地进程仍退出中；localExited=本地已退出或已取消（descendantPossible=true 表示输出管道未关、子进程可能仍在跑）；remoteConfirmed=外部只读核验确认服务端已停止（默认不返回）；unknown=状态未知或取消未送达（sent=false）。"
            + "serverStoppedConfirmed 只在显式外部核验确认时为 true，浏览器下载取消永不表示服务端业务已停止。生产出口：右侧运行任务停止（RuntimeLedger）的浏览器下载分支返回文本保留原前缀、第二行附 {\"cancelReceipt\":{...}} JSON；"
            + "进程停止/状态由 ProcessTool 在开关开时附 cancelReceipt（含 hint 字段解释），关时逐字节同基线。";
    /** 快照（2026-12-20 对标优化）：说明单独放着 */
    static final String SNAPSHOT_HELP = "快照：ax_snapshot 的每一行带 focused（页面焦点在它上）、in-viewport，能滚的节点带 scrollable up/down（还能滚多少 CSS 像素），树后面列出文档和没有引用的滚动容器；"
            + "页面没跳转时带 diff=true 只取相对上一份的增量（+ 新增、~ 变化、- 消失，没变的 @no_change 只报个数），引用和上一份一样、照常可用，省上下文；"
            + "跳转过或没有上一份时仍返回全量并带 diffUnavailable。按关键词找节点用 ax_find（value=文字）。";
    /** 正文直读与批量结构化抽取（2026-12-20 M2 余项）：只读说明，单独放着 */
    static final String CONTENT_HELP = "正文与列表：extract_content 按内置规则把当前页面正文转成紧凑 Markdown（去掉 script/style/nav/aside/footer 等噪音，保留标题/段落/列表/表格），只读；"
            + "within 可以给快照 ref（如 @e12）或唯一 CSS 选择器限定范围，maxChars=截断上限（1–50000，默认 12000，不会切开 emoji 代理对）；"
            + "结果带 title / url / markdown / truncated / chars / empty；没有正文时 markdown 为空并带 empty=true。"
            + "大表分页：extract_content 带 maxRows>0（1–1000）时只按表格行分页输出，rowOffset=跳过前几行（0–1000000，默认 0）——页面里所有表格的行按文档顺序排成一个序列（每张表的第 0 行是它的表头），每段自带表头；"
            + "结果带 totalRows / rowCount / hasMoreRows，hasMoreRows=true 时带 nextRowOffset，下一次带 rowOffset=nextRowOffset 续读，直到 false。"
            + "这种模式下 maxChars 按整行生效（放不下的整行留给下一页，truncated=true），非表格正文不输出。"
            + "read_all 按 selector 一次抽列表页 / 卡片页最多 200 条结构化记录：fields 是 字段名 → {selector, attr}，attr 支持 text（默认，取可见文字）| href | value；"
            + "limit=最多返回多少条（1–200，默认 50），匹配数超过 limit 时 truncated=true 并给出 matched；某条记录缺字段时该字段为空串；"
            + "单个字段值最多 1000 字符；"
            + "有最近一次 ax_snapshot 时每条记录尽量带可操作 ref（来自快照，点击时照常带 expectedVersion；没有快照或页面已变则不带 ref 并说明）。"
            + "两个动作都只读、不排队站锁，查找元素都会穿透开放的 Shadow DOM。"
            + "虚拟滚动列表（tools.json browser.virtualScrollHarvest=true，默认关）：paginate 带 virtualScroll=true、selector=滚动容器本身（必须唯一匹配）、rowSelector=行；"
            + "只滚这个容器、不点任何东西，按 keySelector / keyAttribute 的业务键分批去重（不带键时只按行文字认记录，结论最高是 partial）；"
            + "连续两批没有新记录并且容器到了下界（或 pageSelector 指的结束标记出现）才算 passed，否则是 partial 并在 checkpoint.nextAction 里说明下一步；"
            + "可选 maxBatches / maxRows / maxChars / maxChangedRecords 上限和 expectedRecords 对数，outputPath / format=csv 的落盘规则与翻页相同。"
            + "独立窗口（tools.json browser.multiWindowEnabled=true，默认关）：new_tab 带 newWindow=true 才新建一个独立 Chrome 窗口，回执带 windowId，tabs 每行带 window=窗口号；"
            + "页签归哪个会话仍只看页签租约，知道 windowId 也操作不了别的会话的页签。"
            + "阻断分类（tools.json browser.blockGuideEnabled，默认开）：动作失败时按当前页面和报错在结果里附一句【阻断分类 code=…】"
            + "（login_required / captcha_or_human_check / rate_limited / permission_denied / site_unavailable），automaticRetryAllowed=false 的不要重发同一个动作、不要换路径绕过，"
            + "人工处理后用 status / resume 继续；普通超时和找不到元素不归类。";
    /** 等待类动作（内网浏览器方案 BR6）：同上，单独放着 */
    static final String WAIT_HELP = "等待：wait_text（value=要等的文字，在页面渲染出来的文字里找；gone=true 等它消失）、wait_url（value=地址里要包含的文字，或 regex=true 时的正则；gone=true 等它不再匹配）、"
            + "wait_gone（selector 从页面上消失：不在文档里了，或者不占位置 / 不可见 / 透明；只是滚出视口不算）、wait / wait_selector 可带 state=visible|enabled|gone（带了就不带 interactive）。"
            + "结果带 elapsedMs / url / pageVersion（pageVersion 可以直接当下一个 click 的 expectedVersion）；等不到就明确报超时，报错里带等的是什么、现在是什么样、当前地址。"
            + "等出现的动作（wait_text、state=visible|enabled）碰到可见的登录/验证码控件会立刻暂停会话，和 wait 一样；等消失的动作和 wait_url 只管等到超时。"
            + "整页跳转途中接着等，不当失败。network_idle 只说明观察窗口内没有在途请求，不证明业务数据加载完。";
    /** 下载与导出（内网浏览器方案 BR7）：同上 */
    static final String EXPORT_HELP = "下载与导出：download_setup 不带 path 时目录是 tools.json 的 browser.downloadDir（没配就是工作区下的 browser-downloads/）；download_wait（不带 guid = 最近开始的那个下载；timeoutMs 默认 10000）等到它完成并核验，"
            + "回路径 / 大小 / SHA-256；被取消回 failed，等到超时还没有终态回 unknown（不猜成没成）。paginate 带 format=csv 和 outputPath=*.csv 时，各页按表头合并成一份 CSV"
            + "（列按表头名字对齐、按主键去重、= + - @ 开头的格子前置单引号），原来的 JSON 证据放在同名的 .json 里。"
            + "文件真值回执 fileReceipt（tools.json browser.fileReceiptEnabled=true 时附加，默认关不加）：下载 terminalState 分 completed/partial/in_progress/failed/canceled/unknown，只有浏览器报 completed 且两次读取 size 稳定（sizeStable=true）且无 .crdownload 残留才给 completed；"
            + "sha256 仅在文件大小不超过 fileHashLimitMb（夹 1..200MB）且大小稳定时计算，超限 hashSkipped=true、reason=size_limit（正常预算跳过，不是文件损坏），其它 reason 含 file_missing/hash_unavailable/hashInterrupted/crdownload_present/size_not_stable；"
            + "上传 fileReceipt.scope=page_receipt_not_server_content_hash 只代表本地文件大小/哈希加页面回执，绝不代表服务端内容哈希已验（下载 scope=download_terminal_and_file）。"
            + "多文件上传：每个文件的 path/size/sha256/hashSkipped/reason 逐项放在 files 数组里各自独立过路径边界与大小上限；此时顶层 sha256 留空、hashSkipped=true、reason=see_files_array（单文件时顶层 sha256 仍等于该文件哈希），hashFileCount 为实际完成 SHA-256 的文件数。";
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
    /**
     * 并发（内网浏览器方案 BR10；2026-12-25 对标优化 P0-2 改成和实际一致的说法）：browser.tabMonitorNarrowing 开着时用的是这一份。
     * 不写「读动作不排队」这种绝对化的话——工具外面还有执行守卫那一层，读动作等不等是它决定的
     */
    static final String LOCK_HELP = "并发：读动作（只读快照 / 状态：status / ax_snapshot / ax_find / table / links / 截图 / 等待）默认不占用全局写锁，别的对话在动页面时也照常能看；"
            + "写动作按目标页互斥，同一个页签上一次只跑一个。开了站点锁（browser.siteLockTimeoutMs > 0）时，同一个站点上另一个会话正在操作，"
            + "写动作（click / type / select / upload / paginate / 富表单动作）还会排队等它做完；等到上限还没轮到就报错（说清哪个站点、等了多久、没有执行），"
            + "status 的 siteLock 里看得到。遇到目标页忙就稍后重试或先看 status，不要停止其他会话，也不要换别的办法绕过去。";
    /** browser.tabMonitorNarrowing 关着（tools.json 里写 false，或者浏览器连的是直连页面端点）时的实际行为：整次调用占着会话锁，读动作也要排队 */
    static final String LOCK_HELP_LEGACY = "并发：这个浏览器会话的每次调用排成一队执行，读动作（status / ax_snapshot / table / links / 截图 / 等待）也要等前面的调用做完才轮到；"
            + "写动作（click / type / select / upload / paginate / 富表单动作）之间同样排队。开了站点锁（browser.siteLockTimeoutMs > 0）时，同一个站点上另一个会话正在操作，"
            + "写动作还会排队等它做完；等到上限还没轮到就报错（说清哪个站点、等了多久、没有执行），status 的 siteLock 里看得到。"
            + "报错就稍后重试或先看 status，不要停止其他会话，也不要换别的办法绕过去。";
    /** 站点档案（内网浏览器方案 BR15）：同上 */
    static final String SITE_HELP = "站点档案：每个内网站点可以存一份「怎么走」的说明（源、入口、常用路径 / 选择器、哪些字样不要点、登录方式、备注、默认超时），"
            + "全局共用、跨项目，存在 <程序目录>/.minion/browser/sites/<id>.json。当前页面有档案时 status / ax_snapshot 里带 site（id / name / notes / denyClickText），"
            + "页面信息里也会说一句——动手之前先读它的备注和路径，按档案里记的路走。site_list 列出全部；site_get（siteId）看完整的一份（paths / selectors / timeouts 都在里面）；"
            + "site_save（site=一份档案，可以只带要改的字段 + siteId）新建 / 修改：新站点不带 id / name / origins 时按当前页面取（主机名 / 页面标题 / 当前源）。"
            + "新建档案，或者不带 quickNote 的任何修改（改 name / origins / entryUrl / denyClickText / paths / selectors / login / timeouts / notes），一律要用户在确认卡上同意（先带 userConfirmed=true）——档案里的 denyClickText 会改变以后在这个站点上哪些点击要确认。"
            + "没带的字段保持原值：paths / selectors 按 key 合并（同名的新值覆盖，没提的旧 key 留着；mode=replace 才是整项替换），denyClickText 带了就是整项替换（给空数组 = 清空）。"
            + "备注是追加的：appendNote=\"一句话\"（或者 site.notes）会在 notes 末尾加一行带日期的备注，不覆盖旧的。"
            + "免确认的窄口子 quickNote=true（browser.siteQuickNoteEnabled）：只给已有档案（带 siteId）追加备注，而且当前页面就在这个档案的站点上，才不弹确认卡直接存——后台子 Agent 摸清了走法用它当场记下来；"
            + "请求里夹带别的字段（denyClickText / origins / 路径 / 选择器……）直接拒绝、不写盘；当前页面不在那个站点上时照旧要走确认。"
            + "timeouts 是这个站点的默认超时（毫秒，1000–120000；键是动作名，或者 defaultLocatorMs 给所有定位 / 等待类动作兜底），动作没带 timeoutMs 时优先用它。"
            + "站点能力包（browser.siteManifestEnabled，默认关）：site_save 带 siteManifestPath=工作区里一个 .json 文件，用 browser.siteManifestPublicKey 离线验它的 RSA 签名，验过了才存；"
            + "包的 site 里只认 id / name / entryUrl / notes / origins / paths / selectors / timeouts，其余字段忽略并回在 ignoredFields 里；带 login 或脚本、命令、凭据这类字段的包直接拒绝、不存。"
            + "denyClickText 和 login 永远不从包里读；导入和手写的档案一样要在确认卡上同意（带 userConfirmed=true，卡片上写明是从已验签的能力包导入），不能和 site、quickNote、appendNote 同用。"
            + "新站点的包不带 name 时，名字取 origins 第一项的主机名（不拿当前页面的标题）；修改已有站点而包里不带 name，旧的名字不变。";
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
            "overview", "all", "discipline", "form", "wait", "export", "site", "flow", "visual",
            "snapshot", "content", "policy", "login", "lock"));
    private static final String HELP_TOPIC_LIST = String.join(" / ", HELP_TOPICS);
    /** M1：常驻 Schema 只留精简说明，详细参数规范按需通过 action=help 分主题披露 */
    static final String HELP_OVERVIEW = "BrowserAction 帮助主题：overview（总览）、all（全部）、discipline（操作纪律）、form（表单）、wait（等待）、export（下载与导出）、site（站点档案）、flow（流程）、visual（视觉坐标）、snapshot（快照）、content（正文与列表）、policy（站点策略与危险动作）、login（登录与接管）、lock（并发与锁）。"
            + "topic 省略或 all 返回全部说明；详细参数也见技能 browser-automation。\n"
            + "动作分类：看/读（status/snapshot/ax_snapshot/ax_find/ax_subtree/extract_content/read_all/table/links/wait*/download_*）；写/交互（click/type/select/select_option/check/press_key/upload/paginate/dialog_*/xy_*）；管理（tabs/new_tab/switch_tab/batch/flow_*/site_*/ensure_login/manual_takeover/resume/help）。\n"
            + "安全：站点清单外不操作；危险动作需 userConfirmed=true 且在确认卡同意；登录/验证码由人处理；上传、type(submit=true)、press_key 回车等按确认规则执行；不绕过确认、站点锁或人工接管。";
    /**
     * 操作纪律（2026-12-25 对标优化 P1-1）：action=help topic=discipline、内置技能 browser-automation、browser 子 Agent 的提示词共用这一份。
     * 短超时那句跟着 fastLocatorTimeout（与 reliabilityFastTimeout 配套 AND）说实话：任一个关掉之后默认值是 10000 毫秒
     */
    public static String disciplineHelp(boolean fastLocator) {
        return "【浏览器操作纪律（H2025 / 云擎 / 云享通用）】\n"
                + "1. 专属标签：每个对话只操作本会话绑定的页签。第一次进入任务或者需要隔离时先 new_tab(value=入口URL)（默认 switch=true，新页签归本会话用），"
                + "之后不要 switch_tab 到别的对话正在用的页签，也不要改别的对话的标签地址；多对话共用同一个站点时各开各的标签，登录态共享同一个浏览器 profile，通常不用重登。\n"
                + "2. 快照是唯一事实源：定位元素只看最近一次 ax_snapshot（或者 ax_find / ax_subtree）里的角色、名称、ref 和 in-viewport；"
                + "truncated=true 时用 ax_find(value=关键词) 或者 ax_subtree(ref=容器的 ref) 缩小范围，不要反复全量拉快照；"
                + "更不要用 BrowserEval 去枚举 input、遍历 DOM 或者猜 selector 试探（BrowserEval 是高危动作，只留给语义动作做不到的事）。\n"
                + "3. 定位必须唯一：selector 命中不唯一（matches>1，或者报错说候选不唯一）时，改用快照里的 ref 加对应的 expectedVersion，或者用更完整的 CSS 选择器 / frameSelector 收紧范围；"
                + "绝不默认点第一个，绝不用 nth-child / first / last 这类位置下标掩盖歧义（页面动态排序之后位置一定错）。\n"
                + "4. 短超时预算：普通的定位、输入、等待不带 timeoutMs，用工具的默认值（" + (fastLocator ? "3000 毫秒，找不到很快就报超时" : "10000 毫秒")
                + "）；找不到就停，先看报错里的当前地址再重取快照。"
                + "只有明确的业务异步结果（云擎 SQL 执行完成、慢查询出数、导出文件就绪）才显式传 timeoutMs=15000~45000，并用具体的业务结果文字做 wait_text / wait_selector(state=visible) 的条件，不用 network_idle 冒充查询完成；"
                + "站点档案的 timeouts 里记了这个站点的默认值时，不带 timeoutMs 就按它等。\n"
                + "5. 超时 / 过期不原样重放：遇到 stale_page、stale_ax_snapshot 或者定位超时之后，禁止把刚才的 selector / ref 原封不动再发一遍；"
                + "先重新 ax_snapshot（或者用 status 核对）确认页面没跳走、目标还是同一个，再发。写动作的报错里没有写明「未执行 / 没有执行」的，可能已经发出去了："
                + "绝不盲目重发，先看页面回执或者核对服务端结果；带了 reobserve=true 时，工具只会在写之前已经证明没发出、而且候选唯一的时候自动重试一次。\n"
                + "6. 一个观察周期一个状态变更：每次写动作之后先看回执里的 value / checked / status / 回执，再决定下一步；"
                + "展开下拉、点树节点、切 Tab 这类会改变后续快照结构的操作一步一步做，不要没看回执就连着猜一串 selector。只有同一个页面上已经逐个验证过的字段录入才考虑 batch。\n"
                + "7. canvas / 自绘画布才用视觉坐标：云擎 SQL 画布的连线区、算子卡片如果在 ax_snapshot 里只有外层容器的 ref、内部节点看不到，不要反复猜 DOM selector，也不要用 eval 去点 canvas 内部；"
                + "改用 BrowserScreenshot（可以带 x/y/w/h 局部放大）拿 observationId 和 pageVersion，再用 xy_click / xy_drag / xy_scroll，并带上 observationId 和 expectedVersion；"
                + "坐标动作照常过危险动作确认，别的地方不要拿坐标代替语义动作。\n"
                + "8. 登录与人工接管：遇到登录页 / UKey / 验证码先 ensure_login（或者等页面自动暂停），请用户手工登录，不碰密码框和验证码；"
                + "用户说「我登录了 / 我点了」的时候先用 status 核对锚点和当前地址，再恢复，不凭猜测接着写。";
    }
    /** 操作纪律的默认那一份（fastLocatorTimeout 开着） */
    public static final String DISCIPLINE_HELP = disciplineHelp(true);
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
            "within", "maxChars", "limit", "topic", "reobserve", "expectTargetId", "expectedObservationEpoch",
            "appendNote", "quickNote", "precheckAll"));
    private static final String SCALAR_MESSAGE = "BrowserAction 参数类型错误：" + String.join(" / ", SCALAR_ARGS) + " 必须是标量（字符串 / 数字 / 布尔），不能是数组或对象";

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

    /** 只读动作清单：计划回合 / 意图守卫 / StopGate 用它判断没有副作用（help 是纯静态说明，不碰浏览器）。
     *  2026-12-25：ax_subtree 和 ax_find 一样只读上一份快照（accessibilitySubtree），以前漏了，总览里把它列进「看 / 读」之后要名副其实 */
    static final List<String> READ_ONLY_ACTIONS = Collections.unmodifiableList(Arrays.asList(
            "status", "snapshot", "ax_snapshot", "ax_find", "ax_subtree", "text", "table", "links", "extract_content", "read_all",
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

    /** 纯静态帮助正文（不碰会话、不探测 Chrome、不查页面、不写文件）；并发那一段按出厂的开关说（tabMonitorNarrowing 开着） */
    static String helpText(String topic) { return helpText(topic, true); }
    /** 同上；{@code narrowing} = browser.tabMonitorNarrowing 现在开没开，决定并发那一段用哪种说法 */
    static String helpText(String topic, boolean narrowing) {
        String lock = narrowing ? LOCK_HELP : LOCK_HELP_LEGACY;
        if ("overview".equals(topic)) return HELP_OVERVIEW;
        if ("all".equals(topic)) return HELP_OVERVIEW + "\n\n"
                + DISCIPLINE_HELP + "\n\n"
                + CONTENT_HELP + "\n\n" + SNAPSHOT_HELP + "\n\n" + FORM_HELP + "\n\n" + WAIT_HELP + "\n\n"
                + EXPORT_HELP + "\n\n" + SITE_HELP + "\n\n" + FLOW_HELP + "\n\n" + VISUAL_HELP + "\n\n"
                + POLICY_HELP + "\n\n" + LOGIN_HELP + "\n\n" + lock;
        if ("discipline".equals(topic)) return DISCIPLINE_HELP;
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
        if ("lock".equals(topic)) return lock;
        return "";
    }

    /** action=help 的纯静态返回：只读、不创建 BrowserSession、不触发 ChromeLauncher.detect / CDP / 确认卡 */
    private ToolResult helpResult(JsonObject args) {
        String raw = riskText(args, "topic").trim();
        String topic = raw.isEmpty() ? "all" : raw.toLowerCase(Locale.ROOT);
        if (!knownHelpTopic(topic))
            return ToolResult.errorWithoutSideEffects(helpTopicError(raw.isEmpty() ? "" : raw.toLowerCase(Locale.ROOT)));
        BrowserConfig config = closedLoopConfig();
        String help = "discipline".equals(topic) ? disciplineHelp(config.fastLocatorTimeoutEnabled())
                : helpText(topic, config.tabMonitorNarrowing);
        JsonObject out = new JsonObject();
        out.addProperty("action", "help");
        out.addProperty("topic", topic);
        JsonArray topics = new JsonArray();
        for (String t : HELP_TOPICS) topics.add(t);
        out.add("topics", topics);
        out.addProperty("help", help);
        return ToolResult.success(out.toString());
    }

    /** 输入校验：关键参数不是标量（数组 / 对象）直接拒绝，任何权限判定之前就拦下。 */
    @Override public ValidationResult validateInput(JsonObject args) {
        if (hasNonScalarArgs(args))
            return ValidationResult.invalid(SCALAR_MESSAGE);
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
        String base = baseRiskDetail(args);
        return base == null ? null : base + formPreviewSuffix(args);
    }

    private String baseRiskDetail(JsonObject args) {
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

    // ==================== 表单预演与执行前绑定核对（组合 2 第二批） ====================

    /** 表单预演卡的有效期：过了之后按这份参数来执行一律拒绝（重新提交会生成新的预演卡） */
    static final long FORM_PREVIEW_TTL_MS = 120_000L;
    private static final int FORM_PREVIEW_MAX_PENDING = 16;
    private static final String FORM_PREVIEW_REFUSED_MARK = "表单预演";

    /** 确认卡上展示过的页面状态，绑定那一次的参数内容；执行前取走核对一次，核对过的令牌不再用 */
    private static final class PendingFormPreview {
        final String targetId, pageUrl, pageVersion, pageStateHash;
        final long createdAt;
        PendingFormPreview(String targetId, String pageUrl, String pageVersion, String pageStateHash, long createdAt) {
            this.targetId = targetId; this.pageUrl = pageUrl; this.pageVersion = pageVersion;
            this.pageStateHash = pageStateHash; this.createdAt = createdAt;
        }
    }

    /** 参数内容 → 它的预演令牌。按工具实例存（不跨会话）；最多留 16 份，最旧的先淘汰 */
    private final Map<String, PendingFormPreview> pendingFormPreviews = Collections.synchronizedMap(
            new LinkedHashMap<String, PendingFormPreview>(16, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<String, PendingFormPreview> eldest) {
                    return size() > FORM_PREVIEW_MAX_PENDING;
                }
            });

    /** 这次调用是不是表单预演管的两类提交：type(submit=true)、press_key 回车。其它（含 upload）返回 null */
    private static String formPreviewAction(JsonObject args) {
        if (args == null) return null;
        String action = riskText(args, "action").toLowerCase(Locale.ROOT);
        if ("type".equals(action) && ToolArguments.bool(args, "submit", false)) return "type";
        if ("press_key".equals(action) && BrowserKeys.isEnterKey(riskText(args, "key"))) return "enter";
        return null;
    }

    /** 开关 evidence.formPreview.enabled（默认开）。没有确认通道（没有配置可读）时按默认开 */
    private boolean formPreviewEnabled() {
        return confirmGate == null || confirmGate.config() == null || confirmGate.config().evidenceFormPreviewEnabled();
    }

    /** 这次参数落在哪个页签上：参数里的 targetId → 句柄绑定的页签 → 会话当前页签 */
    private String formPreviewTargetId(BrowserSession session, JsonObject args) {
        String targetId = text(args, "targetId").trim();
        if (targetId.isEmpty() && handle != null && handle.bound()) targetId = handle.targetId();
        return targetId.isEmpty() ? session.currentTabId() : targetId;
    }

    /**
     * 确认卡正文后面追加的表单预演。只在有可用快照（仍是当前页、没导航过）时追加，并把此刻的页面字段状态登记成这份参数的令牌。
     * 只读已有的快照，不发任何 CDP：它在 ConfirmGate 的锁里被调用。任何一项不满足、或中途出错，都返回空串 ——
     * 确认卡照原样弹出，风险判定也不变。
     */
    private String formPreviewSuffix(JsonObject args) {
        try {
            String kind = formPreviewAction(args);
            if (kind == null || !formPreviewEnabled()) return "";
            BrowserSession session = manager == null ? fixed : manager.existingSession();
            if (session == null) return "";
            String targetId = formPreviewTargetId(session, args);
            BrowserSession.EnterContext context = session.enterContext(targetId);
            if (!context.available || context.snapshot == null || context.navigatedSinceSnapshot) return "";
            AccessibilitySnapshot snapshot = context.snapshot;
            if (snapshot.url().isEmpty() || !snapshot.url().equals(context.tabUrl)) return "";
            Map<String, BrowserFormDiff.FieldVal> fields = BrowserFormDiff.extract(snapshot);
            List<String> lines;
            String overflow;
            if ("type".equals(kind)) {
                String key = BrowserFormDiff.targetKey(snapshot, fields, riskText(args, "ref").trim(), riskText(args, "selector"));
                Map<String, BrowserFormDiff.FieldVal> planned = BrowserFormDiff.withPlannedValue(fields, key, text(args, "value"),
                        "append".equalsIgnoreCase(text(args, "mode").trim()));
                lines = BrowserFormDiff.changeLines(fields, planned);
                overflow = " 处变化";
                if (lines.isEmpty()) { lines = Collections.singletonList("表单字段与当前输入计划一致（共 " + fields.size() + " 个字段）"); overflow = ""; }
            } else {
                lines = BrowserFormDiff.currentLines(fields);
                overflow = " 个字段未列出";
                if (lines.isEmpty()) lines = Collections.singletonList("当前表单字段均为空");
            }
            PendingFormPreview pending = new PendingFormPreview(targetId, context.tabUrl, snapshot.pageVersion(),
                    BrowserFormDiff.pageStateHash(fields), System.currentTimeMillis());
            synchronized (pendingFormPreviews) {
                long now = pending.createdAt;
                Iterator<Map.Entry<String, PendingFormPreview>> each = pendingFormPreviews.entrySet().iterator();
                while (each.hasNext()) if (now - each.next().getValue().createdAt > FORM_PREVIEW_TTL_MS) each.remove();
                pendingFormPreviews.put(args.toString(), pending);
            }
            String note = "type".equals(kind) ? "以上是按最近一次 AX 快照预演的输入结果，尚未输入"
                    : "回车提交预演（基于最近一次 AX 快照，执行前将重新核对页面字段未变）";
            return "\n" + BrowserFormDiff.previewText(targetId, snapshot.pageVersion(), note, lines, overflow);
        } catch (RuntimeException previewFailure) {
            return "";
        }
    }

    /**
     * 执行前的一次性绑定核对（在 ConfirmGate 的锁外、任何写动作发出之前）：确认卡上见过的页面，现在还是不是那一份。
     * 返回 null = 放行，照原流程执行；返回结果 = 这次调用到此为止，没有发出任何写动作。
     * 令牌先取走再核对：核对没过或者中途出错，这份令牌都已经用掉了，同一份确认不能再拿来执行第二次。
     * 读不到最新快照、页签换了、文档换了、字段值变了，一律拒绝（不猜、不替用户放行）。
     */
    private ToolResult checkFormPreviewBeforeWrite(BrowserSession session, JsonObject args) {
        if (formPreviewAction(args) == null) return null;
        PendingFormPreview pending;
        synchronized (pendingFormPreviews) { pending = pendingFormPreviews.remove(args.toString()); }
        if (pending == null) return null;   // 这份参数没有弹过预演卡（没有确认通道、开关关着时生成的、或者已被用过）：照原流程
        if (!formPreviewEnabled()) return null;
        if (System.currentTimeMillis() - pending.createdAt > FORM_PREVIEW_TTL_MS)
            return formPreviewRefusal("表单预演确认已超过有效期（120 秒），已拒绝提交且未执行动作；请重新提交以刷新确认");
        String targetId = formPreviewTargetId(session, args);
        if (!pending.targetId.isEmpty() && !targetId.isEmpty() && !pending.targetId.equals(targetId))
            return formPreviewRefusal("确认后目标页签已切换，已拒绝提交且未执行动作");
        final AccessibilitySnapshot[] fresh = new AccessibilitySnapshot[1];
        try {
            session.withHandle(handle, text(args, "targetId"), new BrowserSession.TabCall<Void>() {
                @Override public Void run() throws IOException {
                    if (!pending.targetId.isEmpty() && !session.currentTabId().equals(pending.targetId)) return null;
                    fresh[0] = session.accessibilitySnapshotPeek();
                    return null;
                }
            });
        } catch (Exception unreadable) {
            return formPreviewRefusal("确认后无法读取最新表单快照核对，已拒绝提交且未执行任何动作");
        }
        if (fresh[0] == null) return formPreviewRefusal("确认后目标页签已切换，已拒绝提交且未执行动作");
        String pageUrl = fresh[0].url() == null ? "" : fresh[0].url();
        boolean samePage = pending.pageUrl == null || pending.pageUrl.isEmpty() || pending.pageUrl.equals(pageUrl);
        boolean sameDocument = pending.pageVersion == null || pending.pageVersion.isEmpty()
                || BrowserFormDiff.sameDocument(pending.pageVersion, fresh[0].pageVersion());
        boolean sameFields = pending.pageStateHash.equals(BrowserFormDiff.pageStateHash(BrowserFormDiff.extract(fresh[0])));
        if (!samePage || !sameDocument || !sameFields)
            return formPreviewRefusal("确认后页面文档或表单字段值已变化，已拒绝执行本次提交（未执行任何浏览器写动作）；请重新观察确认后再提交");
        return null;
    }

    /** 预演核对的拒绝：写动作一个都没发出去（noSideEffect），文字里写明没有执行。不带过期观察的标记，所以 reobserve 不会重发 */
    private static ToolResult formPreviewRefusal(String message) {
        return ToolResult.errorWithoutSideEffects(FORM_PREVIEW_REFUSED_MARK + "：" + message);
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

    /**
     * 参数名、类型、默认值见各主题的 help；这里的说明只留一句话（R2 的 Schema 预算很紧，加参数要在同一份里省出来）。
     * 2026-12-25：补上代码一直在读、Schema 里却没声明的 reobserve / expectTargetId / expectedObservationEpoch，和新增的 appendNote / quickNote / precheckAll
     * 业务回执的 truthUrlContains / truthSuccessText / truthFailText 不进常驻 Schema（加进来会顶破 R2 的预算），代码照旧从 args 读，说明在 help topic=form
     */
    @Override public JsonObject schema() {
        JsonObject s=SchemaGenerator.objectSchema("浏览器语义动作",new String[]{"action","selector","within","ref","frameSelector","nextSelector","rowSelector","keySelector","keyAttribute","pageSelector","expectedVersion","receiptSelector","receiptText","value","path","outputPath","targetId","guid","resumeToken","resolution","receiptFrame","promptText","opener","key","modifiers","state","format","siteId","flowId","observationId","x","y","x2","y2","deltaX","deltaY","diff","mode","submit","expectTargetId","appendNote"},new String[]{"action"});
        JsonObject p=s.getAsJsonObject("properties");
        p.getAsJsonObject("action").addProperty("description","动作名；见 help");
        JsonObject helpTopic=new JsonObject();helpTopic.addProperty("type","string");
        JsonArray helpTopicEnum=new JsonArray();for(String t:HELP_TOPICS)helpTopicEnum.add(t);helpTopic.add("enum",helpTopicEnum);
        helpTopic.addProperty("description","help 主题");
        p.add("topic",helpTopic);
        for(String k:Arrays.asList("timeoutMs","pages","expectedPages","expectedRecords","firstPage","index","maxResults","maxChars","limit","x","y","x2","y2","deltaX","deltaY","expectedObservationEpoch")){JsonObject x=new JsonObject();x.addProperty("type","integer");p.add(k,x);}
        for(String k:Arrays.asList("interactive","userConfirmed","switch","follow","custom","regex","gone","diff","submit","reobserve","quickNote","precheckAll")){JsonObject x=new JsonObject();x.addProperty("type","boolean");p.add(k,x);}
        p.getAsJsonObject("diff").addProperty("description","ax_snapshot 增量");
        p.getAsJsonObject("mode").addProperty("description","replace 换掉 | append 追加");
        p.getAsJsonObject("submit").addProperty("description","type：输完按回车");
        p.getAsJsonObject("within").addProperty("description","extract_content：ref / CSS");
        p.getAsJsonObject("reobserve").addProperty("description","过期未发出时重观察一次");
        p.getAsJsonObject("quickNote").addProperty("description","只追加备注时免确认");
        JsonObject fields=new JsonObject();fields.addProperty("type","object");fields.addProperty("description","read_all：名→{selector,attr=text|href|value}");p.add("fields",fields);
        JsonObject site=new JsonObject();site.addProperty("type","object");site.addProperty("description","site_save 档案字段");p.add("site",site);
        JsonObject flow=new JsonObject();flow.addProperty("type","object");flow.addProperty("description","flow_save 流程定义");p.add("flow",flow);
        JsonObject flowInputs=new JsonObject();flowInputs.addProperty("type","object");flowInputs.addProperty("description","flow_run：参数→值");p.add("inputs",flowInputs);
        JsonObject steps=new JsonObject();steps.addProperty("type","array");steps.addProperty("description","batch 步骤");
        JsonObject step=new JsonObject();step.addProperty("type","object");steps.add("items",step);p.add("steps",steps); return s;
    }
    @Override public ToolResult execute(JsonObject args) {
        if (hasNonScalarArgs(args))
            return ToolResult.errorWithoutSideEffects(SCALAR_MESSAGE + "；未执行");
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
            // tabMonitorNarrowing（2026-12-25 对标优化 P0-2）：开着、而且是扁平连接时，这次调用不再整段占着会话的监视器——
            // 会话里每一步自己上是短锁，等的那些轮询（定位、等页面、等回执）之间监视器是空着的：只读的 status / 快照、面板上的接管和继续不用排在长动作后面。
            // 关着、或者浏览器连的是直连页面端点（切页签要断开重连，不能并发）时，照旧整次调用占着会话锁
            if (narrowedMonitor(session)) return underFamilyWriteGate(session, args, earlyAction, false);
            return underFamilyWriteGate(session, args, earlyAction, true);
        } finally {
            if (outerStale != null) STALE_OBSERVATION.set(outerStale);
            else STALE_OBSERVATION.remove();
            if (previous != null) ACTIVE_ENTER.set(previous);
            else ACTIVE_ENTER.remove();
        }
    }

    /** 这次调用要不要放开外层的会话监视器：开关开着，而且浏览器连的是扁平的浏览器级端点 */
    private boolean narrowedMonitor(BrowserSession session) {
        if (!cfg().tabMonitorNarrowing || !cfg().sessionMonitorNarrowing) return false;
        try { return session.isFlatten(); }
        catch (RuntimeException unknown) { return false; }
    }

    /** 闭环收尾认的写动作之外，同页单写者还要拦的写动作（只多不少；读动作、帮助、状态、档案、流程、配置类都不拿写门） */
    private static final java.util.Set<String> EXTRA_FAMILY_WRITE_ACTIONS = java.util.Collections.unmodifiableSet(
            new java.util.HashSet<String>(java.util.Arrays.asList(
                    "press_key", "scroll", "paginate", "upload", "xy_click", "xy_drag", "xy_scroll", "submit")));

    /** 这个动作算不算「写页面」（同页单写者的口径，包内可见便于单测）：闭环收尾认的写动作，加上按键、滚动、翻页、上传、坐标点击与拖动 */
    static boolean isFamilyWriteAction(String action) {
        if (action == null) return false;
        String a = action.trim().toLowerCase(Locale.ROOT);
        return BrowserClosedLoopSupport.isClosedLoopWriteAction(a) || EXTRA_FAMILY_WRITE_ACTIONS.contains(a);
    }

    /**
     * 2.4.46 委托批：同页单写者。有活跃委托的父会话名下（它和它委托的 browser 子 Agent 共用父的页面租约），写动作进页之前先占位：
     * 这一页正被另一个 actor 写着就立刻回「没发出命令」——不排队、不发任何 CDP 命令、不进闭环收尾和审计的成功分支。
     * 没有活跃委托的会话（普通对话、不继承父租约的子 Agent）、读动作、没有句柄的调用：原样执行，行为不变。
     *
     * @param wholeCallMonitor true = 这次调用整段占着会话的监视器（浏览器连的是直连页面端点、或者监视器收窄关着时的老路）
     */
    private ToolResult underFamilyWriteGate(final BrowserSession session, final JsonObject args, final String earlyAction,
                                            final boolean wholeCallMonitor) {
        final String owner = handle == null ? "" : handle.ownerKey();
        if (handle == null || !isFamilyWriteAction(earlyAction) || !BrowserDelegationRegistry.hasActiveDelegationForOwner(owner))
            return wholeCallMonitor ? monitoredCall(session, args, earlyAction) : onSession(session, args, earlyAction);
        final String actor = handle.actorKey();
        final String target = familyWriteTarget(session, args);
        // 只有占到位子才进 try/finally：没占到位子不能去释放别人的
        if (!BrowserFamilyWriteGate.SHARED.tryEnter(owner, actor, target)) return familyBusyResult();
        try {
            return wholeCallMonitor ? monitoredCall(session, args, earlyAction) : onSession(session, args, earlyAction);
        } finally {
            BrowserFamilyWriteGate.SHARED.exit(owner, actor, target);
        }
    }

    /** 这次调用整段占着会话监视器的老路 */
    private ToolResult monitoredCall(BrowserSession session, JsonObject args, String earlyAction) {
        synchronized (session) { return onSession(session, args, earlyAction); }
    }

    /** 写门按哪一页算：这次调用指定的页签，其次句柄绑着的页签，其次这个归属会话的租约页（刚换过句柄、还没绑上时也落到同一页），
     *  最后才是当前页签。查租约页只读内存，不启动 Chrome */
    private String familyWriteTarget(BrowserSession session, JsonObject args) {
        String target = text(args, "targetId").trim();
        if (target.isEmpty() && handle != null && handle.bound()) target = handle.targetId();
        if (target.isEmpty() && handle != null && manager != null && !handle.ownerKey().isEmpty()) {
            String leased = manager.leasedMirrorTargetId(handle.ownerKey());
            if (leased != null) target = leased.trim();
        }
        if (target.isEmpty()) target = session.currentTabId();
        return target == null ? "" : target.trim();
    }

    /** 「另一边正在写同一页签」的结果：没执行、没有副作用，让模型重新观察后再试 */
    private static ToolResult familyBusyResult() {
        JsonObject busy = new JsonObject();
        busy.addProperty("status", "browser_family_busy");
        busy.addProperty("browser_family_busy", true);
        busy.addProperty("message", "另一对话内 Agent 正在写同一页签，本次写命令未发出，请重新观察后再试");
        return ToolResult.errorWithoutSideEffects(busy.toString());
    }

    /**
     * 一次调用在会话上的全部：执行 → 闭环收尾 → 回执补页签 → 审计。外层占不占会话的监视器由 {@link #execute} 决定
     */
    private ToolResult onSession(BrowserSession session, JsonObject args, String earlyAction) {
        String actionTabId=text(args,"targetId").trim();
        if(actionTabId.isEmpty()&&handle!=null&&handle.bound())actionTabId=handle.targetId();
        if(actionTabId.isEmpty())actionTabId=session.currentTabId();
        // 实际拿去执行的那一份参数：模型给的这一份；reobserve 换绑之后换成重绑的那一份（带新 ref / expectedVersion 和重观察标记）
        final JsonObject[] executed={args};
        final boolean truthOn=cfg().truthReceiptEnabled;
        // 业务回执开着才有这个游标：在动作发出前一刻取（站点锁排队、危险点击确认都排在它前面），重观察换绑后重新发出的那一次再取一次；
        // -1 = 还没取到。回执关着时是 null，不为它碰会话，结果与基线一致
        final long[] truthCursor = truthOn ? new long[]{-1L} : null;
        // 动作真正落在哪个页签上、那时那个页签的地址：在页签上下文里记下来（会话切回原来的页签之前）
        final String[] actual={"",""};
        ToolResult out;
        try{out=BrowserTabHandle.around(handle,BrowserTabHandle.safeLabel(text(args,"action")),()->session.asToolOwner(handle==null?"":handle.ownerKey(),()->{
            ToolResult previewProblem=checkFormPreviewBeforeWrite(session,args);
            return previewProblem!=null?previewProblem:run(session,args,actual,truthCursor);
        }));}
        catch(Exception e){out=errorResult(e);}
        if(BrowserClosedLoopSupport.isClosedLoopWriteAction(earlyAction) || truthOn && "upload".equals(earlyAction))
            out=closedLoopAfterRun(session,args,earlyAction,out,actionTabId,executed,truthCursor);
        if(closedLoopConfig().tabAuditEnabled&&(BrowserClosedLoopSupport.isClosedLoopWriteAction(earlyAction)||"upload".equals(earlyAction))){
            String auditOwner=session.auditCallOwner();
            if(auditOwner==null||auditOwner.isEmpty())auditOwner=handle!=null?handle.ownerKey():"";
            TabAuditJournal.shared().record("write_action",auditOwner,auditOwner,actionTabId,earlyAction,"","写动作返回 ok="+out.ok,text(args,"url"));
        }
        boolean actualTarget=cfg().auditActualTargetUrlEnabled();
        if(actualTarget&&!"new_tab".equals(earlyAction))out=withTarget(out,actual[0]);
        // 业务回执开着时，写前被拒的文字结果包成 JSON 对象（开着它的调用方按 JSON 对象读结果）；关着时原样返回，与基线一致
        if (truthOn && out != null && out.noSideEffect && out.output != null && !out.output.trim().startsWith("{")) {
            JsonObject safe = new JsonObject(); safe.addProperty("status", "not_executed"); safe.addProperty("message", out.output);
            out = ToolResult.errorWithoutSideEffects(safe.toString());
        }
        // 审计（内网浏览器方案 BR8）：一次调用一行摘要；被站点策略 / 危险动作挡下的也记（ok=false）。记的是实际执行的那一份参数
        BrowserAudit.note(manager,confirmGate,actualTarget?auditUrl(args,actual,session):auditedUrl(session,args),name(),executed[0],out.ok);
        if(closedLoopConfig().targetPathEnabled){String probeTabId=actual[0]!=null&&!actual[0].isEmpty()?actual[0]:actionTabId;out=augmentTargetPathAndCode(session,args,earlyAction,out,probeTabId);}
        out=withBlockGuide(session,out,actual[0],actionTabId);
        notifyBrowserActivity(earlyAction,out,actual[0],actionTabId);
        return out;
    }

    /** 算「当前对话做了真实的页面动作」的动作：工作区据此自动挂到这个动作实际作用的页签。
     *  open、new_tab、switch_tab 不在其中（它们成功时已经各发过一次 pageOpened）；帮助、状态、档案、流程、配置类和关页签也不在其中 */
    private static final java.util.Set<String> WORKSPACE_AUTO_SHOW_ACTIONS = java.util.Collections.unmodifiableSet(
            new java.util.HashSet<String>(java.util.Arrays.asList(
                    "ax_snapshot", "ax_find", "ax_subtree", "page_text", "table", "table_export", "extract_content", "read_all",
                    "click", "type", "select", "select_option", "check", "uncheck", "clear", "press_key", "scroll", "paginate", "upload",
                    "xy_click", "xy_drag", "xy_scroll")));

    /** 这个动作成功之后要不要告诉界面「当前对话在用浏览器」（包内可见，便于单测） */
    static boolean isWorkspaceAutoShowActivity(String action) {
        return action != null && WORKSPACE_AUTO_SHOW_ACTIONS.contains(action);
    }

    /** 真实页面动作成功之后的收尾通知：只通知界面，不改返回。动作真正落在的页签优先，其次是绑定句柄的页签，再次是这次调用指定的页签；
     *  绝不拿页签列表的第一个顶替（那不是这个动作作用的页签） */
    private void notifyBrowserActivity(String earlyAction, ToolResult out, String actualTargetId, String actionTabId) {
        try {
            if (manager == null || out == null || !out.ok || !isWorkspaceAutoShowActivity(earlyAction)) return;
            String t = actualTargetId != null && !actualTargetId.isEmpty() ? actualTargetId
                    : (handle != null && handle.bound() ? handle.targetId() : "");
            if (t.trim().isEmpty()) t = actionTabId == null ? "" : actionTabId.trim();
            if (t.isEmpty()) return;
            manager.browserActivity(handle, t, earlyAction);
        } catch (RuntimeException notifyFailed) { /* 通知界面失败不能连累工具的返回 */ }
    }

    /**
     * 动作失败后附一句阻断分类（规格 35 的 A2，browser.blockGuideEnabled 默认开）。只读：在动作落下的那个页签上探一次页面，和报错文字一起归类；
     * 不重试、不换路径、不扩权。已经带过分类的文字不动；写前被拒的（noSideEffect：站点策略、已经在等人工）也归类，
     * 这样登录页上被挡回的动作和 NeedsYou 标签都带着类别——页签已经停着时只补类别，不再改暂停原因。
     * 只在调试连接已经通着的时候探页面：分类是只读的附带说明，不为它去连接（可能要启动 Chrome、附着模式下还会开一个页签）；
     * 连接没通、或者失败来自发命令之前的静态预检（一步都没发）时，只按报错文字归类。
     * 认不出类别（unknown）时结果与原来逐字相同。认出人工验证 / 频控 / 权限时把那个页签停住等人，见 {@link BrowserReliability#stopForBlock}
     */
    ToolResult withBlockGuide(BrowserSession session, ToolResult out, String actualTarget, String actionTabId) {
        if (out == null || out.ok || !cfg().blockGuideEnabled || out.output == null) return out;
        if (out.output.contains(BrowserBlockGuide.MARK)) return out;
        if (out.output.contains(BrowserSession.LEASE_REFUSAL_MARK)) return out;   // 页签隔离拒绝：不探那个页签，也不按它的页面去停它
        String tabId = actualTarget != null && !actualTarget.isEmpty() ? actualTarget : actionTabId;
        JsonObject scene = null;
        if (session.browserConnected() && !refusedBeforeDispatch(out.output)) {
            try { scene = session.onTab(tabId, handle == null ? "" : handle.ownerKey(), () -> BrowserReliability.object(session.inspect(BrowserBlockGuide.sceneScript()))); }
            catch (Exception noScene) { scene = null; }   // 页签关了 / 刚断开：只按报错文字归类
        }
        BlockGuidance guidance = BrowserBlockGuide.classify(scene == null ? "" : BrowserReliability.text(scene, "url"), scene, out.output);
        if (BrowserBlockGuide.UNKNOWN.equals(guidance.code)) return out;
        session.reliabilityOn(tabId).stopForBlock(guidance);
        try {
            JsonElement parsed = new JsonParser().parseString(out.output);
            if (parsed.isJsonObject()) {
                JsonObject obj = parsed.getAsJsonObject();
                obj.add("blockGuide", guidance.toJson());
                ToolResult tagged = out.noSideEffect ? ToolResult.errorWithoutSideEffects(obj.toString()) : ToolResult.error(obj.toString());
                tagged.images = out.images;
                tagged.artifacts = out.artifacts;
                return tagged;
            }
        } catch (RuntimeException notJson) { }
        return out.noSideEffect ? ToolResult.errorWithoutSideEffects(out.output + "\n" + guidance.line())
                : ToolResult.error(out.output + "\n" + guidance.line());
    }

    /** batch / flow_run 的静态预检拒绝（报告里 precheck=true）：发命令之前就拒了，和页面当时什么样无关 */
    private static boolean refusedBeforeDispatch(String output) {
        try {
            JsonElement parsed = new JsonParser().parseString(output);
            return parsed.isJsonObject() && parsed.getAsJsonObject().has("precheck") && parsed.getAsJsonObject().get("precheck").getAsBoolean();
        } catch (RuntimeException notJson) { return false; }
    }

    /** 回执是 JSON 对象时补上这次动作真正落在的页签（已经有 targetId 的不动；不是 JSON 对象的文字回执原样） */
    static ToolResult withTarget(ToolResult out, String targetId) {
        if (out == null || out.output == null || targetId == null || targetId.isEmpty()) return out;
        try {
            JsonElement parsed = new JsonParser().parseString(out.output);
            if (!parsed.isJsonObject()) return out;
            JsonObject obj = parsed.getAsJsonObject();
            if (obj.has("targetId")) return out;
            obj.addProperty("targetId", targetId);
            ToolResult tagged = out.ok ? ToolResult.success(obj.toString())
                    : out.noSideEffect ? ToolResult.errorWithoutSideEffects(obj.toString()) : ToolResult.error(obj.toString());
            tagged.images = out.images;
            tagged.artifacts = out.artifacts;
            return tagged;
        } catch (RuntimeException notJson) { return out; }
    }

    /** 页签管理动作（new_tab / switch_tab）记哪个地址：取那个页签自己记下的地址——切换之后会话的「当前页」可能还是别的页签，不能拿它当动作页的地址 */
    private static String tabUrl(BrowserSession s,String targetId){
        String known=s.knownTabUrl(targetId);
        return known.isEmpty()?s.currentPageUrl():known;
    }

    /** 动作真正落在的页签和那时它的地址：在页签上下文里读（onTab 把会话切回原来的页签之前） */
    private static void remember(BrowserSession s, String[] actual) {
        try { actual[0] = s.currentTabId(); actual[1] = s.currentPageUrl(); }
        catch (RuntimeException unknown) { /* 记不到就留着空：审计退回 2.4.40 的取法 */ }
    }

    /** 审计里记哪个地址（actionAuditActualTargetUrl 开着）：动作真正执行的那个页签当时的地址。new_tab 记它去的那个；
     *  没落到页签上的（档案、流程）和 close_tab 退回 2.4.40 的取法 */
    private static String auditUrl(JsonObject a, String[] actual, BrowserSession s) {
        if ("new_tab".equals(text(a, "action"))) {
            String want = text(a, "value").trim();
            if (!want.isEmpty()) return want;
            return actual[1].isEmpty() ? "about:blank" : actual[1];
        }
        return actual[1].isEmpty() ? s.currentPageUrl() : actual[1];
    }

    /**
     * 闭环收尾：失败之后按 reobserve 参数做一次受控重观察（{@link #reobserveOnStale}，只在 closedLoopDiagnostics 开着时），
     * 再交给 {@link BrowserClosedLoopSupport#finish}。
     * {@code executed[0]} 是实际拿去执行的那一份参数，换绑之后由重观察换成重绑的那一份（审计按它记）。
     */
    private ToolResult closedLoopAfterRun(final BrowserSession session, final JsonObject args, final String earlyAction,
                                          ToolResult base, String actionTabId, final JsonObject[] executed, final long[] truthCursor) {
        final BrowserConfig cl=closedLoopConfig();
        if(!cl.closedLoopDiagnostics && !cl.truthReceiptEnabled)return base;
        if(base!=null&&base.output!=null&&base.output.contains(BrowserSession.LEASE_REFUSAL_MARK))return base;   // 页签隔离拒绝：动作没发出去，也不去那个页签上收尾
        final String boundId=actionTabId==null?"":actionTabId;
        final ToolResult[] holder=new ToolResult[]{base};
        final boolean[] reobserved=new boolean[]{false};
        final boolean[] started=new boolean[]{false};
        final int[] candidateCount=new int[]{-1};
        BrowserSession.TabCall<ToolResult> work=new BrowserSession.TabCall<ToolResult>(){
            @Override public ToolResult run()throws IOException{
                started[0]=true;
                ToolResult current=holder[0];
                // 受控重观察归闭环诊断管：closedLoopDiagnostics=false 时不重观察（只开业务回执也一样）
                if(!current.ok&&ToolArguments.bool(args,"reobserve",false)&&cl.closedLoopDiagnostics){
                    try{
                        ToolResult ro=reobserveOnStale(args,session,earlyAction,current,candidateCount,executed,truthCursor);
                        if(ro!=null){current=ro;holder[0]=ro;reobserved[0]=ro.ok;}
                    }catch(Exception re){
                        // 走到这里只做过只读的重观察（拉快照 / 探测），换绑后的那一次动作在受控入口里自己转结果、不往外抛；
                        // 而第一次已经被写前预检证明没发出——所以这一次调用确实什么都没发出去
                        holder[0]=ToolResult.errorWithoutSideEffects("重观察路径异常，未自动重发动作："+re.getMessage());
                        current=holder[0];reobserved[0]=false;
                    }
                }
                ToolResult finished = BrowserClosedLoopSupport.finish(session,earlyAction,args,current,
                        cl.postActionReadback,cl.closedLoopDiagnostics,actionEventListener,
                        "",taskRevision,reobserved[0],candidateCount[0],boundId);
                // 只给真正发了出去的动作核对业务回执：写前被拒的（noSideEffect）和「回执已经满足、没有再点」的（already_satisfied）这一次没有服务端调用，
                // 游标后没有它自己的事件，不挂 businessTruth，严格模式也不为它暂停
                if (cl.truthReceiptEnabled && !finished.noSideEffect && !alreadySatisfied(finished.output)
                        && (BrowserClosedLoopSupport.isClosedLoopWriteAction(earlyAction) || "upload".equals(earlyAction))) {
                    // 只认这次动作发出之后、本页签上的事件（游标是发出前一刻取的那一个；没取到时不拿 0 去读整个缓冲）
                    long truthCursorValue = truthCursor == null ? 0L : truthCursor[0];
                    BusinessTruthReceipt receipt = BusinessTruthReceiptVerifier.verify(session, args,
                            truthCursorValue < 0 ? new ArrayList<JsonObject>() : session.truthEventsSince(truthCursorValue), cl.truthReceiptMaxBodyChars, truthCursorValue);
                    try {
                        // 结果本来就是 JSON 对象的原样带上；不是的（发出之后的文字报错）把原文留在 message 里，不丢
                        JsonObject node = new JsonObject();
                        String raw = finished.output == null ? "" : finished.output.trim();
                        if (raw.startsWith("{")) node = new JsonParser().parse(raw).getAsJsonObject();
                        else if (!raw.isEmpty()) node.addProperty("message", finished.output);
                        node.add("businessTruth", receipt.toJson());
                        finished = finished.ok ? ToolResult.success(node.toString()) : (finished.noSideEffect ? ToolResult.errorWithoutSideEffects(node.toString()) : ToolResult.error(node.toString()));
                    } catch (RuntimeException parseFailure) { throw new IOException("truth receipt result serialization failed", parseFailure); }
                    if (cl.truthReceiptStrict && !receipt.isSuccess()) {
                        // 记下刚发出去的这一下（选择器点击 / ref 点击）：它的业务回执没确认，页面上那条回执不能再挡住人工核对恢复之后的下一下
                        JsonObject done = executed[0] == null ? args : executed[0];
                        String ref = text(done, "ref");
                        session.reliability().failedUncertainOnReceipt("business truth receipt unresolved: " + receipt.truthStatus.name(),
                                text(done, "selector"), ref, ref.isEmpty() ? text(done, "frameSelector") : "", text(done, "receiptSelector"), text(done, "receiptText"));
                    }
                }
                return finished;
            }
        };
        try{
            if(!boundId.isEmpty())return session.onTab(boundId,handle==null?"":handle.ownerKey(),work);
            return work.run();
        }catch(Exception failedOnTab){
            if(started[0])return holder[0];
            return BrowserClosedLoopSupport.finish(session,earlyAction,args,base,false,true,actionEventListener,"",taskRevision,false,-1,boundId);
        }
    }

    /** 结果是不是「回执已经满足、没有执行」（click 的 already_satisfied，actionExecuted=false）；不是 JSON 对象的结果不算 */
    static boolean alreadySatisfied(String output) {
        if (output == null) return false;
        try {
            com.google.gson.JsonElement parsed = new com.google.gson.JsonParser().parseString(output);
            return parsed.isJsonObject() && "already_satisfied".equals(text(parsed.getAsJsonObject(), "status"));
        } catch (RuntimeException notJson) { return false; }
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
                                        JsonObject[] executed,long[] truthCursor)throws Exception{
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
        ToolResult out=pageAction(s,next,action,new String[]{"",""},truthCursor);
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
    private static String safeWindowId(BrowserSession s, String id) {
        try { return s.windowIdOf(id); } catch (IOException | RuntimeException noWindow) { return ""; }
    }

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
    /** 业务回执开着时，在动作发出前一刻记下事件游标（重观察换绑后重新发出的那一次会再记一次，取最后一次）；回执关着时数组是 null，不碰会话。
     *  游标读不出来不算动作的错：留成 -1，收尾时回执按 cursor_not_captured 报 */
    private static void markTruthCursor(BrowserSession s, long[] truthCursor) {
        if (truthCursor == null) return;
        try { truthCursor[0] = s.truthEventCursor(); } catch (RuntimeException unreadable) { truthCursor[0] = -1L; }
    }
    /** 审计里记哪个地址（2.4.40 的取法，actionAuditActualTargetUrl 关着时用）：new_tab 是要去的那个，其余是调用结束时当前页面的 */
    private static String auditedUrl(BrowserSession s,JsonObject a){return "new_tab".equals(text(a,"action"))?text(a,"value"):s.currentPageUrl();}
    /** {@code actual}：动作真正落在的页签和那时它的地址，执行中记进去（审计和回执用，见 {@link #onSession}） */
    private ToolResult run(BrowserSession s,JsonObject a,final String[] actual,final long[] truthCursor)throws Exception {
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
                @Override public ToolResult run()throws IOException{try{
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
                        if(closedLoopConfig().tabAuditEnabled){state.add("tabAudit",TabAuditJournal.shared().recentJson(50));state.addProperty("tabAuditTotal",TabAuditJournal.shared().totalCount());state.addProperty("tabAuditScope","global_recent");}
                        return ok(state);
                    }
                    if("manual_takeover".equals(action))return ok(r.pause(text(a,"value")));
                    // 登录态检查（内网浏览器方案 BR9）：已登录直接回 loggedIn=true；没登录暂停会话并带回原因、resumeToken 和人工接管的提示
                    if("ensure_login".equals(action)){
                        JsonObject out=s.ensureLogin(text(a,"selector"),text(a,"frameSelector"));
                        return BrowserReliability.bool(out,"loggedIn")?ok(out):ToolResult.error(out.toString());
                    }
                    return ok(r.resume(a));
                }finally{remember(s,actual);}}
            });
        }
        if("download_status".equals(action)){JsonObject dOut=s.downloadStatus(text(a,"guid"),downloadPath(s,a),siteOrLegacy(a,action,s,LEGACY_TIMEOUT_MS),this::allowed,backgroundLedger);return result(withDownloadFileReceipt(s,a,dOut));}
        // 等一个下载到终态（内网浏览器方案 BR7）：和 download_status 一样不看暂停状态——等它、核对它都不再碰页面
        if("download_wait".equals(action)){JsonObject dOut=s.downloadWait(text(a,"guid"),downloadPath(s,a),siteOrLegacy(a,action,s,LEGACY_TIMEOUT_MS),this::allowed,backgroundLedger);return result(withDownloadFileReceipt(s,a,dOut));}
        // 页签管理动作按「本会话绑定的那个页签」的暂停状态把关，页面动作在 onBoundTab 里面（切到绑定的页签之后）把关。
        // 这里以前先查一次会话当前页签的闩锁：当前页签是所有会话共用的，会话 A 暂停了它，
        // 会话 B 在自己没暂停的页签上做什么都被挡（2026-12-10 复核：审计 P1 #23 只修了 onBoundTab 里面那一次）
        String latch=handle==null?null:handle.targetId();
        if("tabs".equals(action))return ToolResult.success(s.tabs());
        if("new_tab".equals(action)){
            s.cursorNavStart("新页签");
            boolean newWindow=ToolArguments.bool(a,"newWindow",false);
            // switch 没显式传时按 browser.newTabSwitchDefault（2026-12-25 对标优化 P0-1，出厂 true）：新页签归本会话用，后面的动作都落在它上面
            // （多 Agent 并行时各用各的页签）。显式传了 true / false 以调用方为准
            boolean explicit=a.has("switch")&&!a.get("switch").isJsonNull();
            boolean sw=ToolArguments.bool(a,"switch",cfg().newTabSwitchDefault);
            String before=handle!=null&&handle.bound()?handle.targetId():"";
            // 严格隔离：switch=true 要把这个新页签登记成本对话的专属页签——名额满了先拒绝，不先建出页签再发现登记不上
            if(sw&&s.enforcedHandle(handle)){
                s.sweepDeadLeases();
                if(!s.hasLeaseSlotFor(handle.ownerKey())){
                    s.cursorNavDone("新页签没有创建");
                    return ToolResult.errorWithoutSideEffects(BrowserSession.leaseCapRefusal(s.cfg().maxTabLeasesClamped()));
                }
            }
            String id=newWindow?s.createWindowTab(text(a,"value"),latch):s.createTab(text(a,"value"),latch);
            JsonObject out=new JsonObject();
            out.addProperty("action","new_tab");out.addProperty("targetId",id);out.addProperty("created",!id.isEmpty());
            if(newWindow&&!id.isEmpty())out.addProperty("windowId",safeWindowId(s,id));
            if(id.isEmpty()){
                // 直连页面端点的老路径拿不到新页签的 id：切不过去，也没法绑定
                out.addProperty("switched",false);out.addProperty("bound",false);
                out.addProperty("message","已创建标签页: 完成（这个连接拿不到新页签的 targetId，没有切过去）");
            }else if(sw){
                try{
                    String switched=s.switchTab(id,latch);
                    if(handle!=null)s.bindHandleAndLease(handle,id);
                    actual[0]=id;actual[1]=tabUrl(s,id);
                    out.addProperty("switched",true);out.addProperty("bound",handle!=null&&handle.bound());
                    out.addProperty("message","已创建标签页: "+id+"；"+switched);
                }catch(IOException|RuntimeException refused){
                    // 新页签已经建出来了，只是没切过去 / 没绑上（内核按页签归属拒绝，或者它一开就关了）：说清楚绑定还落在哪，不报成成功
                    s.cursorNavDone("新页签没有切换");
                    boolean discarded=s.enforcedHandle(handle)&&s.discardNewTab(id);   // 严格隔离：没登记成本对话的专属页签就关掉，不留无主空白页
                    out.addProperty("switched",false);out.addProperty("bound",false);
                    out.addProperty("message","新页签已创建（"+id+"），但没有切换过去："+(refused.getMessage()==null?refused.toString():refused.getMessage()));
                    out.addProperty("hint",(handle==null?"会话的当前页签没有变":"本会话的页签绑定没有变"+(before.isEmpty()?"":"（仍是 "+before+"）"))
                            +(discarded?"；新页签没有登记成本对话的专属页签，已经关掉"
                                    :"；后面的动作不落在新页签上。要它归本会话用，先按报错处理，再 switch_tab（targetId="+id+"）"));
                    return ToolResult.error(out.toString());
                }
            }else{
                out.addProperty("switched",false);out.addProperty("bound",false);
                out.addProperty("message","已创建标签页: "+id);
                out.addProperty("hint",(explicit?"switch=false":"browser.newTabSwitchDefault=false")
                        +"：新页签建好了，本会话的页签绑定没有切过去，后面的动作还落在原来的页签上；要在新页签上操作请 switch_tab（targetId="+id+"）"
                        +(explicit?"":"，或者 new_tab 时带 switch=true"));
                actual[0]=id;
            }
            // 模型开了一个新页签：告诉界面（工作区切到「浏览器」页）；放在绑定之后，面板直接拿到新页签 targetId
            if(!id.isEmpty()&&manager!=null)manager.pageOpened(handle);
            s.agentActions().advanceEpoch("新页签");
            s.cursorNavDone("已打开新页签");
            return ToolResult.success(out.toString());
        }
        // switch_tab：targetId 原样；或者 opener = 打开它的页签；或者 index = 页签清单里第几个（内网浏览器方案 BR4）。
        // 内核按页签归属拒绝切换时异常从这里带出去（绑定不动、不报成成功），由 execute 转成结果
        if("switch_tab".equals(action)){
            s.cursorNavStart("切换页签");
            String target=s.resolveTabRef(text(a,"targetId"),integer(a,"index",0),text(a,"opener"));
            String out=s.switchTab(target,latch);
            if(handle!=null)s.bindHandleAndLease(handle,target);
            actual[0]=target;actual[1]=tabUrl(s,target);
            // 切到另一个页签也告诉界面：首次用浏览器/子 Agent 复用已开页签时同样展开工作区并把画面跟过去
            if(!target.isEmpty()&&manager!=null)manager.pageOpened(handle);
            s.agentActions().advanceEpoch("切换页签");
            s.cursorNavDone("已切换页签");
            return ToolResult.success(out);
        }
        if("close_tab".equals(action)){
            String target=text(a,"targetId").trim();
            String out=s.closeTab(target,latch);
            actual[0]=target;
            // 关掉的是本会话自己绑定的那个页签：绑定还指着它，下一次动作会报「标签页不存在」——先说清楚，免得模型以为还在别的页上
            if(handle!=null&&handle.bound()&&handle.targetId().equals(target))
                out+="（这是本会话绑定的页签：后面的动作会报「标签页不存在」，要继续操作请先 new_tab 或 switch_tab）";
            return ToolResult.success(out);
        }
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
        return pageAction(s,args,pageAction,actual,truthCursor);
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
    private ToolResult pageAction(final BrowserSession s, final JsonObject a, final String pageAction, final String[] actual, final long[] truthCursor) {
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
                if(!SiteLockManager.isWrite(pageAction))return onPage(s,a,truthCursor);
                return s.onSiteLock(new BrowserSession.TabCall<ToolResult>(){
                    @Override public ToolResult run()throws IOException{
                        try{return onPage(s,a,truthCursor);}
                        catch(IOException e){throw e;}
                        catch(Exception e){return errorResult(e);}
                    }
                });
            }catch(Exception e){return errorResult(e);}finally{remember(s,actual);}}
        });
    }
    /** 在本会话绑定的页签上跑一次调用（带了 targetId 就落在那个页签上）；异常转成错误结果 */
    private ToolResult onBoundTab(BrowserSession s,JsonObject a,BrowserSession.TabCall<ToolResult> call){
        try{return s.withHandle(handle,text(a,"targetId"),call);}
        catch(Exception e){return errorResult(e);}
    }
    private ToolResult onPage(BrowserSession s,JsonObject a,final long[] truthCursor)throws Exception {
        String action=text(a,"action").toLowerCase(Locale.ROOT),selector=text(a,"selector"),frame=text(a,"frameSelector");
        if("click".equals(action)&&ToolArguments.bool(a,"allowCoordinate",false))return coordinateFallbackClick(s,a);
        BrowserReliability r=s.reliability();
        if("network_idle".equals(action))return ToolResult.success(s.waitForNetworkIdle(siteOrLegacy(a,action,s,15000),800));
        if(action.startsWith("xy_")){
            if(!Arrays.asList("xy_click","xy_doubleclick","xy_rightclick","xy_drag","xy_scroll").contains(action))
                return ToolResult.error("未知视觉动作: "+action);
            JsonObject target=s.visualTarget(a);
            if(!"xy_scroll".equals(action))guardDangerousCoordinate(s,a,target);
            return outcome(s.visualAction(action,a));
        }
        if("download_setup".equals(action)){Path p=downloadPath(s,a);Files.createDirectories(p);return ToolResult.success(s.configureDownloads(p.toString()));}
        if("upload".equals(action))return upload(s,a,truthCursor);
        if("paginate".equals(action))return paginate(s,a);
        if("form".equals(action))return ToolResult.error("form批量副作用已禁用；请逐字段type/select并核对，提交单独click+回执");
        if("snapshot".equals(action))return ok(r.probe(selector,frame,false));
        if("ax_snapshot".equals(action)){JsonObject snap=s.accessibilitySnapshot(ToolArguments.bool(a,"diff",false));JsonObject site=s.siteSummary();if(site!=null)snap.add("site",site);return ok(snap);}   // 站点摘要跟着快照走（内网浏览器方案 BR15）；diff=true 只给增量
        if("ax_find".equals(action))return ok(s.accessibilityFind(text(a,"value"),integer(a,"maxResults",20)));
        if("ax_subtree".equals(action))return ok(s.accessibilitySubtree(text(a,"ref")));
        if("page_text".equals(action))return ok(s.visiblePageText(integer(a,"maxChars",50000)));
        if("extract_content".equals(action))return ok(BrowserContentExtraction.extract(s,a));
        if("read_all".equals(action))return ok(BrowserReadAll.readAll(s,a));
        if("wait_text".equals(action)||"wait_url".equals(action))return ok(r.waitAction(action,timed(a,action,s)));   // 这两个不用 selector（内网浏览器方案 BR6）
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
                markTruthCursor(s,truthCursor);
                return outcome(follow(s,a,s.accessibilityAction(action,a)));
            }
            if(BrowserSession.FORM_ACTIONS.contains(action)){markTruthCursor(s,truthCursor);return outcome(s.accessibilityAction(action,a));}
            return ToolResult.errorWithoutSideEffects("ref 仅支持 click/type/select/hover/scroll_into_view/upload，以及 select_option/check/uncheck/clear/press_key");
        }
        if(selector.isEmpty()){
            if("press_key".equals(action))return outcome(r.formAction(action,a,null,siteOrLegacy(a,action,s,LEGACY_TIMEOUT_MS)));   // 按键发给当前聚焦的元素
            return ToolResult.errorWithoutSideEffects(action+" 需要 selector 参数");
        }
        if(Arrays.asList("wait","wait_selector").contains(action))return ok(BrowserWait.state(a).isEmpty()?r.waitFor(selector,frame,ToolArguments.bool(a,"interactive",true),waitTimeout(a,action,s)):r.waitAction(action,timed(a,action,s)));   // 带 state 走新的（BR6），不带还是原来的
        if("wait_gone".equals(action))return ok(r.waitAction(action,timed(a,action,s)));
        // 定位预算（显式 timeoutMs 在 act 内优先；否则站点 timeouts 优先、再快超时默认）直接传给 act 的定位段，回执仍按 10000ms 等
        int locateBudget=defaultTimeout(action,s.currentSite(),cfg());
        // 业务回执的事件游标在动作发出前一刻才取（act 的 beforeDispatch）：定位等待、写前预检期间页面自己的后台轮询不混进这一次的候选，没发出去就不取；回执关着时传 null，不碰会话
        Runnable beforeDispatch=truthCursor==null?null:()->markTruthCursor(s,truthCursor);
        if(BrowserSession.FORM_ACTIONS.contains(action)){return outcome(r.act(action,a,locateBudget,beforeDispatch));}
        if(Arrays.asList("click","type","select").contains(action)){if("click".equals(action))guardDangerousClick(s,a,false);return outcome(follow(s,a,r.act(action,a,locateBudget,beforeDispatch)));}
        if("text".equals(action))return ok(r.waitFor(selector,frame,false,waitTimeout(a,action,s)));
        if("table".equals(action)||"table_export".equals(action)){
            r.waitFor(selector,frame,false,waitTimeout(a,action,s));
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
    /** 普通定位 / 等待的短超时（browser.fastLocatorTimeout 开着时的默认值）和 2.4.40 的原默认 */
    static final int FAST_TIMEOUT_MS = 3000, LEGACY_TIMEOUT_MS = 10000;

    /**
     * 没带 timeoutMs 的动作用哪个超时（毫秒，2026-12-25 对标优化 P1-1 / P2-3）。站点档案的 timeouts 里记了就用它（以动作名为键的那一项，其次 defaultLocatorMs；
     * browser.siteTimeoutsEnabled 关着就忽略），否则是全局默认：browser.fastLocatorTimeout 与 reliabilityFastTimeout 都开着 3000，任一个关着 10000。纯计算；显式传了 timeoutMs 的不经过这里
     */
    static int defaultTimeout(String action, BrowserSite site, BrowserConfig config) {
        if (config.siteTimeoutsEnabled && site != null) {
            long ms = site.timeoutMs(action);
            if (ms >= BrowserSite.MIN_TIMEOUT_MS && ms <= BrowserSite.MAX_TIMEOUT_MS) return (int) ms;
        }
        return config.fastLocatorTimeoutEnabled() ? FAST_TIMEOUT_MS : LEGACY_TIMEOUT_MS;
    }
    /** 定位 / 等待类动作这次的超时：显式传了 timeoutMs 以它为准，否则 {@link #defaultTimeout}（按这个页签当时的站点档案） */
    private int waitTimeout(JsonObject a, String action, BrowserSession s) {
        return given(a, "timeoutMs") ? integer(a, "timeoutMs", LEGACY_TIMEOUT_MS) : defaultTimeout(action, s.currentSite(), cfg());
    }
    /** 交给 BrowserReliability 的参数：这次的默认超时不是它自己那个 10000 时写进 timeoutMs（它只认参数）。显式传了的、或者就是 10000 的原样给 */
    private JsonObject timed(JsonObject a, String action, BrowserSession s) {
        int ms = waitTimeout(a, action, s);
        if (given(a, "timeoutMs") || ms == LEGACY_TIMEOUT_MS) return a;
        JsonObject copy = a.deepCopy();
        copy.addProperty("timeoutMs", ms);
        return copy;
    }
    /** 站点档案给这个动作记的默认超时（browser.siteTimeoutsEnabled 关着、没记 = 0） */
    private long siteTimeoutOf(String action, BrowserSession s) {
        if (!cfg().siteTimeoutsEnabled) return 0L;
        BrowserSite site = s.currentSite();
        return site == null ? 0L : site.timeoutMs(action);
    }
    /** 不走短超时默认的那些动作（下载、翻页、等网络空闲）：显式传了以它为准，站点档案给这个动作记了合法的默认值就用它，否则是原来的 {@code legacy} */
    private int siteOrLegacy(JsonObject a, String action, BrowserSession s, int legacy) {
        if (given(a, "timeoutMs")) return integer(a, "timeoutMs", legacy);
        long ms = siteTimeoutOf(action, s);
        return ms >= BrowserSite.MIN_TIMEOUT_MS && ms <= BrowserSite.MAX_TIMEOUT_MS ? (int) ms : legacy;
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
        // macroPrecheck（2026-12-25 对标优化 P2-1）：发第一条命令之前先把每一步静态预检一遍（动作合不合法、该带 selector 的带没带、
        // 有没有把确认 / 恢复类的动作写进批里）；有一步不合规就一步都不发。precheckAll=false 只对这一次关掉；开关关着时只做上面那层原有校验
        boolean precheck = cfg().macroPrecheck && ToolArguments.bool(args, "precheckAll", true);
        JsonObject report = new BrowserFlowRunner(this, session.sites(), workspace).precheck(precheck).run(flow, null);
        if ("completed".equals(text(report, "status"))) return ok(report);
        return BrowserReliability.bool(report, "precheck") ? ToolResult.errorWithoutSideEffects(report.toString()) : ToolResult.error(report.toString());
    }
    BrowserConfig configOf() { return cfg(); }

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
    /** 这个工具实际过的是哪扇确认门（只读）。子 Agent 循环的外层检查据此和工具里的门对上：两边是同一扇才换，不是就照旧 */
    public com.minion.core.tools.confirm.ConfirmGate browserConfirmGate(){return confirmGate;}

    /**
     * 此刻所在页面的站点档案（browser 子 Agent 派出去那一刻写进它系统提示词用）：没绑页签、或固定 session 的用法 = 会话当前的页签（工具第一次用时就落在它上面）；
     * 绑了就只在会话正落在那个页签上时才算（别的会话切走了不拿来当这个会话的）。只读内存：不连接、不启动浏览器、不探页面。没有档案 / 没有浏览器会话 = null
     */
    public BrowserSite currentSite() {
        BrowserSession session=manager==null?fixed:manager.session();
        if(session==null)return null;
        if(handle==null||!handle.bound()||handle.targetId().equals(session.currentTabId()))return session.currentSite();
        // 句柄落在专属租约页（共享 current 在别的页）：按句柄那一页的地址匹配档案，不拿共享 current 当句柄页判据
        String url=boundPageUrlQuietly(session,handle.targetId());
        if(url.isEmpty())return null;
        try{BrowserSiteStore store=session.sites();return store==null?null:store.match(url);}
        catch(RuntimeException unreadable){return null;}
    }

    private static String boundPageUrlQuietly(BrowserSession s,String targetId){
        String known=s.knownTabUrl(targetId);
        if(known!=null&&!known.isEmpty())return known;
        try{for(String[] row:s.tabSummaries())if(row.length>2&&targetId.equals(row[0])&&row[2]!=null&&!row[2].isEmpty())return row[2];}
        catch(Exception ignored){}
        return "";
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
     * site_save：新建 / 修改一份档案。不带 quickNote 时一律要 userConfirmed=true + 用户在确认卡上点头——档案里的 denyClickText 会改变以后在这个站点上
     * 哪些点击要确认。先校验，有问题的不问用户、直接把问题逐条报出来。
     * siteId 指向已有的档案 = 修改：没带的字段保持原值；paths / selectors 按 key 合并（同名的新值覆盖，没提的旧 key 留着），notes / appendNote 是带日期追加
     * （2026-12-25 对标优化 P1-2；browser.siteMergeByDefault=false，或者这一次带 mode=replace，才是 2.4.40 的整项替换）；新站点缺的 id / name / origins 按当前页面取。
     * quickNote=true（browser.siteQuickNoteEnabled）是免确认的窄口子：只给已有档案追加备注、而且当前页面就在这个档案的站点上，才不弹确认卡直接存。
     * 它放得开是因为 notes 只是说明文字、不参与任何安全闸口（闸口用的是 denyClickText 和 browser.dangerousPatterns），免确认改它不改变任何拦截规则；
     * origins / denyClickText / 入口这些安全字段永远走确认——请求里夹带了就直接拒绝、不写盘，不悄悄忽略夹带的字段
     */
    private ToolResult siteSave(BrowserSession s,JsonObject a)throws IOException {
        BrowserSiteStore store=s.sites();
        if(store==null)return ToolResult.error(NO_SITE_STORE);
        // P2-1：带了 siteManifestPath = 从带签名的站点能力包导入（browser.siteManifestEnabled，默认关）。验签通过后拿到的补丁当作 site 交给下面原来那一段：
        // 合并、校验、确认卡、写盘都是它——导入没有第二条写盘或确认的路。任何一步没过都在这里返回，档案目录不动
        SiteManifest.Verified[] pack={null};
        if(manifestAsked(a)){
            ToolResult refused=siteManifestImport(a,store,pack);
            if(refused!=null)return refused;
        }
        boolean quick=ToolArguments.bool(a,"quickNote",false)&&cfg().siteQuickNoteEnabled;
        String appendNote=text(a,"appendNote").trim();
        // site 可以不带：只带 appendNote 追加一句备注的时候用不着它（从能力包导入的时候用的是验过签的那份补丁）
        boolean hasSite=a.has("site")&&!a.get("site").isJsonNull();
        if(hasSite&&!a.get("site").isJsonObject()||!hasSite&&pack[0]==null&&appendNote.isEmpty()&&!quick)
            return ToolResult.error("site_save 需要 site（一份档案的 JSON 对象：id / name / origins / entryUrl / notes / denyClickText / paths / selectors / login / timeouts，可以只带要改的字段；只追加一句备注可以不带它、只给 appendNote）");
        JsonObject patch=pack[0]!=null?pack[0].patch:hasSite?a.getAsJsonObject("site"):new JsonObject();
        String siteId=text(a,"siteId").trim(),patchId=str(patch,"id").trim();
        if(!siteId.isEmpty()&&!patchId.isEmpty()&&!siteId.equals(patchId))
            return ToolResult.error("site_save：site 里的 id（"+patchId+"）和 siteId（"+siteId+"）不一致；档案的 id 就是文件名，不能在这里改（要换显示的名字请带 siteId，只改 name）");
        String id=siteId.isEmpty()?patchId:siteId;
        BrowserSite old=id.isEmpty()?null:store.get(id);
        boolean created=old==null;
        if(quick){
            String problem=quickNoteProblem(patch,appendNote,created);
            if(problem!=null)return ToolResult.errorWithoutSideEffects("站点档案没有保存："+problem);
        }
        if(id.isEmpty()){
            // 新站点没给 id：按当前页面主机名的第一段（点分十进制的地址整个算，点换成连字符）
            id=hostLabel(pageForDefaults(s,false));
            if(id.isEmpty())return ToolResult.error("site_save：新站点要带 id（小写字母 / 数字 / 下划线 / 连字符，开头是字母或数字），或者先 open 这个站点再存");
            if(store.get(id)!=null)return ToolResult.error("site_save：按当前页面推出的 id「"+id+"」已经有档案了；要改它请带 siteId="+id+"，要另存一份请在 site 里给一个新的 id");
        }
        boolean merge=quick||mergeMode(a);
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
            // 回退看的第一份源：当前页面推出来的，或者补丁里带的（并进来的那一句在下面按字段顺序走，这时还没轮到）；两处都没有就留着空名字，交给 BrowserSite.problems 报错
            if(merged.name.isEmpty()){
                List<String> first=merged.origins.isEmpty()?stringList(patch,"origins"):merged.origins;
                if(first!=null&&!first.isEmpty())merged.name=hostLabel(first.get(0));
            }
            changed.add("name");
        }
        if(given(patch,"name")){merged.name=str(patch,"name");changed.add("name");}
        if(given(patch,"entryUrl")){merged.entryUrl=str(patch,"entryUrl");changed.add("entryUrl");}
        if(given(patch,"notes")){if(merge)appendNoteLine(merged,str(patch,"notes"));else merged.notes=str(patch,"notes");changed.add("notes");}
        if(!appendNote.isEmpty()){appendNoteLine(merged,appendNote);changed.add("notes");}
        List<String> origins=stringList(patch,"origins");if(origins!=null){merged.origins=origins;changed.add("origins");}
        List<String> deny=stringList(patch,"denyClickText");if(deny!=null){merged.denyClickText=deny;changed.add("denyClickText");}
        Map<String,String> paths=stringMap(patch,"paths");if(paths!=null){if(merge)merged.paths.putAll(paths);else merged.paths=paths;changed.add("paths");}
        Map<String,String> selectors=stringMap(patch,"selectors");if(selectors!=null){if(merge)merged.selectors.putAll(selectors);else merged.selectors=selectors;changed.add("selectors");}
        Map<String,Long> timeouts=longMap(patch,"timeouts");if(timeouts!=null){if(merge)merged.timeouts.putAll(timeouts);else merged.timeouts=timeouts;changed.add("timeouts");}
        if(patch.has("login")){merged.login=patch.get("login").isJsonNull()?null:loginOf(patch.get("login"));changed.add("login");}
        for(Map.Entry<String,JsonElement> e:patch.entrySet())
            if(!SITE_FIELDS.contains(e.getKey()))ignored.add(e.getKey());
        List<String> wrong=BrowserSite.problems(merged);
        if(!wrong.isEmpty())return ToolResult.error("站点档案不合规，没有保存：\n- "+String.join("\n- ",wrong));
        BrowserSite clean=BrowserSite.normalized(merged);   // 卡片上写的是存下去之后的样子（去空白、去重之后的源和字样）
        String what=(pack[0]!=null?"从已验签的能力包导入，":"")+(created?"新建站点档案「":"修改站点档案「")+clean.title()+"」："+String.join("、",clean.origins)
                +(clean.denyClickText.isEmpty()?"":"；不要点的字样："+String.join("、",clean.denyClickText))
                +(created?"":"；改的字段："+String.join("、",changed))+"。存在 "+store.fileOf(merged.id);
        // quickNote 免确认的条件：只追加备注（上面已经保证），而且当前页面就在这个档案的站点上——不把别的站点的经验写到错站的档案里。
        // 页面不在（或者认不出页面）时不当免确认，照旧走下面的确认
        String page=quick?boundPageUrl(s):"";
        boolean free=quick&&clean.covers(page);
        if(!free){
            if(!ToolArguments.bool(a,"userConfirmed",false))
                return ToolResult.error("站点档案没有保存："+what+"。先向用户说明——尤其是 denyClickText，它决定以后在这个站点上哪些点击要用户确认——取得同意后带 userConfirmed=true 重新调用（会弹确认卡，由用户决定）"
                        +(quick?"。quickNote 免确认只用在当前页面就是这个档案的站点的时候；现在的页面不是（"+(page.isEmpty()?"认不出当前页面":page)+"），所以照旧要确认":""));
            if(confirmGate==null)return ToolResult.error("站点档案没有保存："+what+"。这个会话没有用户确认通道");
            if(!confirmGate.check(BrowserDanger.card(what),new JsonObject()))
                return ToolResult.error("站点档案没有保存："+what+"。用户没有确认，或者当前运行环境没有确认通道");
        }
        store.save(merged);
        JsonObject out=new JsonObject();
        out.addProperty("saved",true);out.addProperty("created",created);
        if(quick){out.addProperty("quickNote",true);out.addProperty("confirmed",!free);}
        out.add("changed",strings(changed));out.add("ignored",strings(ignored));
        out.add("site",siteJson(store.get(merged.id),store));
        if(pack[0]!=null){
            out.addProperty("manifestImport","ok");out.addProperty("siteId",merged.id);out.addProperty("verified",true);
            out.add("appliedFields",strings(pack[0].appliedFields));out.add("ignoredFields",strings(pack[0].ignoredFields));
        }
        if(free){
            String source=confirmGate==null?batchP2SessionId():confirmGate.sessionId();
            out.addProperty("sourceSession",source);
            noteQuickSave(source,page,a);
            out.addProperty("hint","免确认追加的备注已经存下，下一次 status / ax_snapshot 就带它的摘要（摘要只取前 600 字，完整的用 site_get）");
        }else out.addProperty("hint","下一次 status / ax_snapshot 就带它的摘要；要改再带 siteId="+merged.id);
        return ok(out);
    }
    /** 能力包文件的上限：档案是说明文字，不是数据 dump */
    private static final long MAX_SITE_MANIFEST_BYTES = 128 * 1024;
    /** 这次 site_save 是不是要求从能力包导入：带了 siteManifestPath（非空白）。数组 / 对象也算要求——那是类型不对，不当成没带 */
    private static boolean manifestAsked(JsonObject a){
        JsonElement v=a.get("siteManifestPath");
        return v!=null&&!v.isJsonNull()&&(!v.isJsonPrimitive()||!v.getAsString().trim().isEmpty());
    }
    /**
     * P2-1：从能力包导入的检查，先查到的先报：开关 → 参数冲突 → 公钥 → 文件 → 包的格式 / 敏感字段 / 验签 / id。
     * @return 拒绝回执；null = 通过，验过签的补丁放进 into[0]（新站点不带 name 的，补丁里补上 origins 第一项的主机名）。开关关着不碰文件，公钥没配也不碰文件
     */
    private ToolResult siteManifestImport(JsonObject a,BrowserSiteStore store,SiteManifest.Verified[] into)throws IOException{
        if(!cfg().siteManifestEnabled)return manifestRejected(SiteManifest.DISABLED,"站点能力包导入没有打开（tools.json 的 browser.siteManifestEnabled）");
        JsonElement asked=a.get("siteManifestPath");
        if(!asked.isJsonPrimitive()||!asked.getAsJsonPrimitive().isString())
            return manifestRejected(SiteManifest.REJECTED,"siteManifestPath 要是字符串（工作区里一个 .json 能力包的路径）");
        if(given(a,"site"))return manifestRejected(SiteManifest.REJECTED,"siteManifestPath 不能和 site 同用：要么从能力包导入，要么直接给 site");
        if(ToolArguments.bool(a,"quickNote",false))return manifestRejected(SiteManifest.REJECTED,"从能力包导入不能带 quickNote：导入一律要在确认卡上同意");
        if(!text(a,"appendNote").trim().isEmpty())return manifestRejected(SiteManifest.REJECTED,"siteManifestPath 不能和 appendNote 同用");
        String publicKey=SiteManifest.publicKeyText(cfg().siteManifestPublicKey);
        if(publicKey.isEmpty())return manifestRejected(SiteManifest.KEY_MISSING,"没有配验签的公钥（tools.json 的 browser.siteManifestPublicKey）");
        SiteManifest.Verified verified;
        try{verified=SiteManifest.load(readSiteManifest(asked.getAsString().trim()),publicKey);}
        catch(SiteManifest.Rejected refused){return manifestRejected(refused.code,refused.getMessage());}
        String siteId=text(a,"siteId").trim();
        if(!siteId.isEmpty()&&!siteId.equals(verified.siteId()))
            return manifestRejected(SiteManifest.REJECTED,"siteId 和能力包里的 id 不一致（档案的 id 就是文件名，导入不能在这里改）");
        if(store.get(verified.siteId())==null&&!verified.patch.has("origins"))
            return manifestRejected(SiteManifest.REJECTED,"新站点（档案库里还没有这个 id）的能力包要带 origins（至少一个 scheme://host[:port]）");
        // 新站点而包里不带 name：名字取 origins 第一项的主机名（上面已经保证新站点的包带 origins），不拿当前页面的标题当站点名——
        // 那可能是不相干的一页，浏览器没连上时还取不到。写进补丁交给下面原来的那一段；appliedFields 不动，仍是包里带了的字段。
        // 主机名推不出合法的名字就不设，照旧走后面的默认规则
        if(store.get(verified.siteId())==null&&!verified.patch.has("name")){
            String label=hostLabel(verified.patch.getAsJsonArray("origins").get(0).getAsString());
            if(!label.isEmpty())verified.patch.addProperty("name",label);
        }
        into[0]=verified;
        return null;
    }
    /** 读工作区里的能力包文件。路径越界、是符号链接、不是普通文件、后缀不是 .json、超过 128KB、读不出来都按拒绝 */
    private byte[] readSiteManifest(String raw)throws IOException,SiteManifest.Rejected{
        if(workspace==null)throw new SiteManifest.Rejected(SiteManifest.REJECTED,"没有配置工作区：能力包要放在工作区里");
        Path file;
        try{file=path(raw);}
        catch(InvalidPathException|IOException outside){throw new SiteManifest.Rejected(SiteManifest.REJECTED,"能力包文件要在工作区里");}
        if(Files.isSymbolicLink(file))throw new SiteManifest.Rejected(SiteManifest.REJECTED,"能力包文件不能是符号链接");
        if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))throw new SiteManifest.Rejected(SiteManifest.REJECTED,"读不到能力包文件（要工作区里已有的普通文件）");
        if(!file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".json"))throw new SiteManifest.Rejected(SiteManifest.REJECTED,"能力包文件的后缀要是 .json");
        byte[] bytes;
        try{
            if(Files.size(file)>MAX_SITE_MANIFEST_BYTES)throw new SiteManifest.Rejected(SiteManifest.REJECTED,"能力包文件超过 128KB");
            bytes=Files.readAllBytes(file);
        }catch(IOException unreadable){throw new SiteManifest.Rejected(SiteManifest.REJECTED,"能力包文件读不出来");}
        if(bytes.length>MAX_SITE_MANIFEST_BYTES)throw new SiteManifest.Rejected(SiteManifest.REJECTED,"能力包文件超过 128KB");
        return bytes;
    }
    /** 能力包导入的拒绝回执：没有副作用；errorCode 和 code 是同一个码 */
    private static ToolResult manifestRejected(String code,String message){
        JsonObject out=new JsonObject();
        out.addProperty("manifestImport","rejected");out.addProperty("errorCode",code);out.addProperty("code",code);
        out.addProperty("message",message);out.addProperty("ok",false);
        return ToolResult.errorWithoutSideEffects(out.toString());
    }
    /** 这次 site_save 按不按 key 合并：带了 mode 就听它的（append = 合并，replace = 2.4.40 的整项替换），没带按 browser.siteMergeByDefault */
    private boolean mergeMode(JsonObject a){
        String mode=text(a,"mode").trim().toLowerCase(Locale.ROOT);
        return "append".equals(mode)||("replace".equals(mode)?false:cfg().siteMergeByDefault);
    }
    /** 在备注末尾加一行带日期的；这一行已经在里面了就不再加（同一句话重复提交不堆叠）；空白的备注不加 */
    private static void appendNoteLine(BrowserSite site,String note){
        String text=note==null?"":note.trim();
        if(text.isEmpty())return;
        String line="["+java.time.LocalDate.now()+"] "+text;
        String notes=site.notes==null?"":site.notes;
        for(String have:notes.split("\n"))if(have.equals(line))return;
        site.notes=(notes.trim().isEmpty()?"":notes.replaceAll("\\s+\\z","")+"\n")+line;
    }
    /** quickNote 免确认只放行备注；这是它不放行的情形（一句说明；没有问题 = null） */
    private static String quickNoteProblem(JsonObject patch,String appendNote,boolean created){
        if(created)return "quickNote 只能给已有的档案追加备注（带 siteId）；新建档案要用户在确认卡上同意——去掉 quickNote、带 userConfirmed=true 重新调用";
        for(Map.Entry<String,JsonElement> e:patch.entrySet()){
            String key=e.getKey();
            if("id".equals(key)||"notes".equals(key)||e.getValue()==null||e.getValue().isJsonNull())continue;
            return "quickNote 只能追加备注，这次还带了「"+key+"」"+(Arrays.asList("origins","denyClickText","entryUrl").contains(key)
                    ?"——它是安全字段，改它一定要用户在确认卡上同意":"")
                    +"；没有保存，也没有忽略它。只追加备注就去掉这个字段；要改它请不带 quickNote、带 userConfirmed=true 走确认";
        }
        if(appendNote.isEmpty()&&!given(patch,"notes"))return "quickNote 要带 appendNote（或者 site 里的 notes）：要追加的那句备注";
        return null;
    }
    /**
     * 这个会话绑定的那个页签现在的地址（给 quickNote 认「当前页面在不在档案的站点上」）：不连接、不启动浏览器、不探页面。
     * 扁平连接下按绑定的 targetId 问调试端点的页签清单；问不到、没绑页签、或者直连连接，退回老的取法（会话正落在绑定的页签上时才算它当时的地址）
     */
    private String boundPageUrl(BrowserSession s){
        if(handle!=null&&handle.bound()&&s.isFlatten()){
            try{for(String[] row:s.tabSummaries())if(row.length>2&&handle.targetId().equals(row[0]))return row[2];}
            catch(IOException|RuntimeException unreachable){/* 端点问不到：按下面的老取法 */}
        }
        return pageForDefaults(s,false);
    }
    /** 没有确认门的那种会话（后台子 Agent）免确认写进去的备注：execute 里照常的那行审计不带会话号，这里另留一行写明是哪个会话写的（地址只记源） */
    private void noteQuickSave(String source,String page,JsonObject a){
        if(confirmGate!=null||manager==null)return;
        BrowserAudit audit=manager.audit();
        if(audit==null)return;
        JsonObject args=new JsonObject();
        args.addProperty("action","site_save");args.addProperty("quickNote",true);
        args.addProperty("siteId",text(a,"siteId"));args.addProperty("targetId",boundTargetId());
        audit.record(source,BrowserPolicy.originOf(page),"BrowserAction.siteNote",args,true);
    }
    /** site 里认得的字段；别的不报错，回在 ignored 里 */
    private static final List<String> SITE_FIELDS=Arrays.asList("id","name","origins","entryUrl","notes","denyClickText","paths","selectors","login","timeouts");
    /** 毫秒数表（timeouts）；没带 = null；不是整数抛 IOException 说清是哪一项（范围由 BrowserSite.problems 判） */
    private static Map<String,Long> longMap(JsonObject o,String k)throws IOException{
        JsonElement v=o.get(k);
        if(v==null||v.isJsonNull())return null;
        if(!v.isJsonObject())throw new IOException("site 里的 "+k+" 要是对象（动作名 → 毫秒数）");
        Map<String,Long> out=new LinkedHashMap<String,Long>();
        for(Map.Entry<String,JsonElement> e:v.getAsJsonObject().entrySet()){
            JsonElement value=e.getValue();
            long ms;
            try{
                if(value==null||!value.isJsonPrimitive()||!value.getAsJsonPrimitive().isNumber())throw new NumberFormatException("不是数字");
                double exact=value.getAsDouble();ms=value.getAsLong();
                if(exact!=ms)throw new NumberFormatException("不是整数");
            }catch(NumberFormatException notWhole){throw new IOException("site 里的 "+k+" 的「"+e.getKey()+"」要是整数毫秒（1000–120000）");}
            out.put(e.getKey(),ms);
        }
        return out;
    }
    /** site_save 按当前页面取默认值时看哪个页面：句柄绑在专属页上就取句柄那一页的地址/标题（扁平连接按 targetId 查页签清单或已知地址），
     *  没绑页签或直连下绑的是会话当前页 = 会话当前的页签。不连接、不启动浏览器 */
    private String pageForDefaults(BrowserSession s,boolean title){
        if(handle!=null&&handle.bound()&&!handle.targetId().equals(s.currentTabId())){
            if(s.isFlatten()){
                String tid=handle.targetId();
                try{for(String[] row:s.tabSummaries())if(row.length>2&&tid.equals(row[0]))return title?(row[1]==null?"":row[1]):(row[2]==null?"":row[2]);}
                catch(IOException|RuntimeException unreachable){}
                String known=s.knownTabUrl(tid);
                return !title&&known!=null?known:"";
            }
            return "";
        }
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
    private ToolResult upload(BrowserSession s,JsonObject a,long[] truthCursor)throws Exception {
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
            markTruthCursor(s,truthCursor);
            s.accessibilityAction("upload",args);
            selected="已选择 "+files.size()+" 个文件（尚未验证上传成功，必须核对服务端页面回执）";
        }else{
            s.reliability().beginUncertain("upload");
            markTruthCursor(s,truthCursor);
            try{selected=s.uploadUnchecked(selector,frame,files);}
            catch(Exception e){s.reliability().failedUncertain("上传结果不确定，人工核对后恢复");throw e;}
        }
        if(receipt.isEmpty()){s.reliability().finishUncertain();return ToolResult.success(selected);}
        JsonObject observed;
        try{observed=s.receiptWait(a,receipt,siteOrLegacy(a,"upload",s,LEGACY_TIMEOUT_MS));}
        catch(IOException|RuntimeException e){
            // 回执没等到：不能让模型当成「没传」再来一遍。挂上暂停，给人工一个 resumeToken
            // （ref 路径的不确定闩锁在 accessibilityAction 里选完文件就解开了，这里不补就一直没有）
            s.reliability().failedUncertain("上传后没有等到页面回执，人工核对后恢复: "+e.getMessage());throw e;
        }
        if(!BrowserReliability.matches(observed,text(a,"receiptText"))){s.reliability().failedUncertain("上传页面回执不匹配，人工核对后恢复");throw new IOException("上传页面回执不匹配");}
        s.reliability().finishUncertain();JsonObject out=new JsonObject();out.addProperty("status","passed");out.addProperty("scope","page_upload_receipt_not_server_content_hash");out.add("receipt",observed);
        if(closedLoopConfig().fileReceiptEnabled){List<Path> fps=new ArrayList<Path>();for(String f:files)fps.add(Paths.get(f));out.add("fileReceipt",FileReceiptSupport.uploadReceipt(fps,workspace!=null?Paths.get(workspace.workDir()):null,closedLoopConfig().fileHashLimitMb,this::allowed));}
        return ok(out);
    }
    private ToolResult paginate(BrowserSession s,JsonObject a)throws Exception {
        String container=text(a,"selector"),row=text(a,"rowSelector"),key=text(a,"keySelector"),attribute=text(a,"keyAttribute"),marker=text(a,"pageSelector"),frame=text(a,"frameSelector"),next=text(a,"nextSelector");
        // 虚拟滚动采集（规格 35 A1）：只认显式请求 + tools.json 的开关；开关关着时明确拒绝，不退回去点「下一页」
        if(ToolArguments.bool(a,"virtualScroll",false)){
            if(!cfg().virtualScrollHarvest)return ToolResult.errorWithoutSideEffects("paginate 未执行：virtualScroll 需要 tools.json 的 browser.virtualScrollHarvest=true（默认关：滚动会触发额外请求，各站点滚动语义不同）；开启后再试，或改用 nextSelector 翻页");
            return paginateVirtual(s,a);
        }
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
        PaginationEvidence evidence=new PaginationEvidence();int max=Math.max(1,Math.min(integer(a,"pages",5),100)),timeout=siteOrLegacy(a,"paginate",s,LEGACY_TIMEOUT_MS),bytes=0;boolean exhausted=false;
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
    /**
     * 虚拟滚动 / 动态列表的证据化采集：selector 必须是滚动容器本身（唯一匹配），只滚它、不点任何东西。结论与翻页采集同一套落盘规则
     * （outputPath / format=csv 只输出按业务键核验过唯一的记录）；可选上限 maxBatches / maxRows / maxChars / maxChangedRecords，
     * pageSelector 可以放站点的「没有更多了」标记，expectedRecords 给了就对数。
     */
    private ToolResult paginateVirtual(BrowserSession s,JsonObject a)throws Exception {
        String container=text(a,"selector"),row=text(a,"rowSelector");
        if(container.isEmpty()||row.isEmpty())return ToolResult.errorWithoutSideEffects("paginate(virtualScroll) 需要 selector（滚动容器本身，必须唯一匹配）和 rowSelector；keySelector / keyAttribute 可选，不带时只按行文字认记录、结论最高是 partial");
        String rawOutput=text(a,"outputPath");
        Path output=rawOutput.isEmpty()?null:path(rawOutput);
        boolean csv="csv".equalsIgnoreCase(text(a,"format"))||(output!=null&&output.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".csv"));
        if(csv&&output==null)return ToolResult.error("format=csv 需要新的 outputPath（.csv）");
        if(csv&&!output.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".csv"))return ToolResult.error("format=csv 的 outputPath 须为 .csv");
        if(output!=null&&Files.exists(output))return ToolResult.error("分页证据输出已存在，不覆盖: "+output);
        if(csv&&Files.exists(evidenceOf(output)))return ToolResult.error("分页证据输出已存在，不覆盖: "+evidenceOf(output));
        int timeout=siteOrLegacy(a,"paginate",s,LEGACY_TIMEOUT_MS),maxBatches=ToolArguments.intInRange(a,"maxBatches",BrowserVirtualHarvest.DEFAULT_MAX_BATCHES,1,BrowserVirtualHarvest.MAX_BATCHES);
        int maxChars=ToolArguments.intInRange(a,"maxChars",0,0,BrowserVirtualHarvest.MAX_CHARS);
        if(maxChars==0)maxChars=BrowserVirtualHarvest.DEFAULT_MAX_CHARS;
        BrowserVirtualHarvest.Params p=new BrowserVirtualHarvest.Params(container,row,text(a,"keySelector"),text(a,"keyAttribute"),text(a,"pageSelector"),text(a,"frameSelector"),
                maxBatches,ToolArguments.intInRange(a,"maxRows",BrowserVirtualHarvest.DEFAULT_MAX_ROWS,1,BrowserVirtualHarvest.MAX_ROWS),maxChars,
                ToolArguments.intInRange(a,"maxChangedRecords",BrowserVirtualHarvest.DEFAULT_MAX_CHANGED,0,100000),integer(a,"expectedRecords",-1),
                Math.max(500,Math.min(timeout,5000)),Math.max(10000L,Math.min(300000L,(long)timeout*Math.max(1,maxBatches))));
        s.reliability().waitFor(container,text(a,"frameSelector"),false,timeout);
        return save(BrowserVirtualHarvest.collect(s,p),output,csv);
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
        try{
            s.switchTab(target,handle==null?null:handle.targetId());
            if(handle!=null)s.bindHandleAndLease(handle,target);
        }
        catch(IOException|RuntimeException gone){
            out.addProperty("followed",false);
            out.addProperty("followError",gone.getMessage()==null?gone.toString():gone.getMessage());
            return out;
        }
        out.addProperty("followed",true);
        return out;
    }
    /** P1-3：targetPathEnabled=true 时给定位/动作 JSON 回执补 targetPath（按实际执行页探测）、给失败回执补 errorCode（保留原中文文本于 message 或原文内）。 */
    private ToolResult augmentTargetPathAndCode(BrowserSession s,JsonObject a,String action,ToolResult out,String targetTabId){
        if(out==null)return null;
        JsonObject obj=null;
        try{if(out.output!=null&&out.output.trim().startsWith("{")){com.google.gson.JsonElement el=JsonParser.parseString(out.output);if(el.isJsonObject())obj=el.getAsJsonObject();}}catch(RuntimeException ignored){}
        JsonObject tp=probeTargetPathOnTab(s,a,targetTabId,handle!=null?handle.ownerKey():"");
        if(!out.ok){
            String code=TargetPathSupport.classifyErrorCode(out.output==null?"":out.output,obj);
            if(code.isEmpty())return out;
            JsonObject body=obj!=null?obj:new JsonObject();
            if(obj==null)body.addProperty("message",out.output==null?"":out.output);
            body.addProperty("errorCode",code);
            if(!body.has("code"))body.addProperty("code",code);
            if(tp!=null)body.add("targetPath",tp);
            return out.noSideEffect?ToolResult.errorWithoutSideEffects(body.toString()):ToolResult.error(body.toString());
        }
        if(obj!=null&&tp!=null){
            obj.add("targetPath",tp);
            return ToolResult.success(obj.toString());
        }
        return out;
    }

    private static JsonObject probeTargetPathOnTab(BrowserSession s,JsonObject a,String targetTabId,String ownerKey){
        String sel=text(a,"selector"),ref=text(a,"ref");
        if(s==null||targetTabId==null||targetTabId.isEmpty()||(sel.isEmpty()&&ref.isEmpty()))return null;
        try{
            return s.callOnTargetTab(targetTabId,ownerKey,()->TargetPathSupport.probeTargetPath(s,text(a,"frameSelector"),sel,ref));
        }catch(Exception goneOrForeign){return null;}
    }

    private static ToolResult invalidCoordinate(String message){
        JsonObject err=new JsonObject();err.addProperty("status","not_executed");err.addProperty("errorCode","invalid_coordinate");err.addProperty("code","invalid_coordinate");
        err.addProperty("message",message==null?"坐标参数无效，未执行点击":message);
        return ToolResult.errorWithoutSideEffects(err.toString());
    }

    /** P1-3 坐标兜底：开关 + allowCoordinate + epoch/页签/整数范围预检 + BrowserDanger 单次标准确认链（含无人值守 nonInteractive）后走既有 xy_click。 */
    private ToolResult coordinateFallbackClick(BrowserSession s,JsonObject a){
        if(!closedLoopConfig().coordinateFallbackEnabled){
            JsonObject err=new JsonObject();err.addProperty("status","not_executed");err.addProperty("errorCode","coordinateFallbackDisabled");
            err.addProperty("message","coordinateFallbackEnabled 开关未开启，坐标兜底已拒绝，未执行任何点击");return ToolResult.errorWithoutSideEffects(err.toString());
        }
        long expectedEpoch=epochArg(a,"expectedObservationEpoch");
        if(expectedEpoch>0&&expectedEpoch!=s.observationEpoch()){
            JsonObject err=new JsonObject();err.addProperty("status","not_executed");err.addProperty("errorCode","stale");
            err.addProperty("message","expectedObservationEpoch 已过期（期望 "+expectedEpoch+"，当前 "+s.observationEpoch()+"），坐标兜底未执行");return ToolResult.errorWithoutSideEffects(err.toString());
        }
        String expectTab=text(a,"expectTargetId").trim();
        if(!expectTab.isEmpty()&&!expectTab.equals(s.currentTabId())){
            JsonObject err=new JsonObject();err.addProperty("status","not_executed");err.addProperty("errorCode","cross_tab_refused");
            err.addProperty("message","页签绑定已变化，坐标兜底未执行");return ToolResult.errorWithoutSideEffects(err.toString());
        }
        Double x=numArg(a,"x"),y=numArg(a,"y");
        if(x==null||y==null||x.doubleValue()!=Math.rint(x.doubleValue())||y.doubleValue()!=Math.rint(y.doubleValue())
                ||x.doubleValue()<0||y.doubleValue()<0){
            return invalidCoordinate("坐标兜底必须提供图内非负整数 x 与 y（当前值无效），未执行任何点击");
        }
        try{
            int[] bounds=s.visualImageBounds();
            if(bounds!=null&&(x.doubleValue()>bounds[0]||y.doubleValue()>bounds[1]))
                return invalidCoordinate("坐标超出观察图像范围（imageWidth="+bounds[0]+", imageHeight="+bounds[1]+"），未执行任何点击");
        }catch(RuntimeException ignored){}
        if(!ToolArguments.bool(a,"userConfirmed",false)){
            JsonObject err=new JsonObject();err.addProperty("status","not_executed");err.addProperty("errorCode","confirmation_required");
            err.addProperty("message","坐标兜底写动作必须用户明确确认（userConfirmed=true 且确认卡同意），禁止未确认盲点");return ToolResult.errorWithoutSideEffects(err.toString());
        }
        if(confirmGate==null){
            JsonObject err=new JsonObject();err.addProperty("status","not_executed");err.addProperty("errorCode","confirmation_unavailable");
            err.addProperty("message","当前会话没有确认通道，坐标兜底不执行");return ToolResult.errorWithoutSideEffects(err.toString());
        }
        // 点击发出前的全部只读校验与唯一一次标准确认链：失败一律 errorWithoutSideEffects（noSideEffect=true），绝不进入 visualAction
        JsonObject target;
        try{
            target=s.visualTarget(a);
        }catch(Exception preCheckFail){return invalidCoordinate(preCheckFail.getMessage());}
        try{
            BrowserPolicy policy=s.dangerPolicy();
            if(policy!=null&&!policy.dangerProblem().isEmpty())throw new BrowserSession.NotDispatched("browser.dangerousPatterns 配置有误，坐标动作未执行："+policy.dangerProblem());
            BrowserDanger.Hit hit=BrowserDanger.hit(s.dangerProbeAt(target.get("x").getAsDouble(),target.get("y").getAsDouble()));
            String source;
            if(hit==null){
                hit=new BrowserDanger.Hit("坐标 ("+x+", "+y+") 兜底点击","坐标兜底需确认",false,false);
                source="coordinateFallback 安全规则";
            }else source=BrowserDanger.sourceOf(hit,s.currentSite());
            BrowserDanger.guard(s.currentOrigin(),hit,a,confirmGate,source);
        }catch(Exception guardFail){
            return ToolResult.errorWithoutSideEffects(guardFail.getMessage()==null?guardFail.toString():guardFail.getMessage());
        }
        try{
            JsonObject result=s.visualAction("xy_click",a);
            JsonObject body=result!=null?result:new JsonObject();
            JsonObject evidence=new JsonObject();
            evidence.addProperty("x",x);evidence.addProperty("y",y);
            evidence.addProperty("observationEpoch",s.observationEpoch());
            evidence.addProperty("expectedObservationEpoch",expectedEpoch);
            if(target!=null){for(String k:new String[]{"observationId","pageVersion","snapshotVersion"})if(target.has(k))evidence.add(k,target.get(k));}
            evidence.addProperty("basis","allowCoordinate + coordinateFallbackEnabled + BrowserDanger单次确认链 + epoch/tab binding");
            body.add("coordinateEvidence",evidence);
            if(closedLoopConfig().targetPathEnabled){
                JsonObject tp=probeTargetPathOnTab(s,a,s.currentTabId(),handle!=null?handle.ownerKey():"");
                if(tp!=null)body.add("targetPath",tp);
            }
            return outcome(body);
        }catch(Exception e){return errorResult(e);}
    }

    private static Double numArg(JsonObject a,String key){
        if(!a.has(key)||!a.get(key).isJsonPrimitive())return null;
        try{double v=a.get(key).getAsDouble();return Double.isNaN(v)||Double.isInfinite(v)?null:Double.valueOf(v);}catch(RuntimeException e){return null;}
    }

    /** P1-2：开关关闭时原样返回原 JSON（不增删任何键），开启时附加与 guid 绑定的 fileReceipt 子对象。 */
    private JsonObject withDownloadFileReceipt(BrowserSession s,JsonObject a,JsonObject dOut){
        if(!closedLoopConfig().fileReceiptEnabled||dOut==null)return dOut;
        try{
            String guid=text(dOut,"guid");if(guid.isEmpty())guid=text(a,"guid");
            JsonObject progress=dOut.has("progress")&&dOut.get("progress").isJsonObject()?dOut.getAsJsonObject("progress"):null;
            String state=progress!=null?text(progress,"state"):"";
            if(state.isEmpty()){String st=text(dOut,"status");state="passed".equals(st)?"completed":("failed".equals(st)?"failed":("inProgress".equals(st)?"inProgress":"unknown"));}
            Path dir=downloadPath(s,a).toAbsolutePath().normalize();
            Path file=null;
            if(dOut.has("file")&&dOut.get("file").isJsonObject()){
                String fp=text(dOut.getAsJsonObject("file"),"path");if(!fp.isEmpty())file=Paths.get(fp);
            }
            if(file==null&&progress!=null){String fp=text(progress,"filePath");if(!fp.isEmpty())file=Paths.get(fp);}
            if(file==null&&dOut.has("download")&&dOut.get("download").isJsonObject()){
                String fn=BrowserDownloadGuard.safeFilename(text(dOut.getAsJsonObject("download"),"suggestedFilename"));
                if(fn!=null&&!fn.isEmpty())file=dir.resolve(fn);
            }
            if(file!=null)file=file.toAbsolutePath().normalize();
            final Path targetFile=file;
            java.util.function.Predicate<Path> guard=p->p!=null&&targetFile!=null&&p.equals(targetFile)&&allowed(p);
            Path wsRoot=workspace!=null?Paths.get(workspace.workDir()):null;
            JsonObject receipt=FileReceiptSupport.downloadReceipt(file,state,guid,wsRoot,closedLoopConfig().fileHashLimitMb,closedLoopConfig().fileStableWindowMs,guard);
            if(file==null&&receipt.get("reason").getAsString().startsWith("browser_")){receipt.addProperty("reason","guid_or_file_missing");receipt.addProperty("hashSkipped",true);}
            dOut.add("fileReceipt",receipt);
        }catch(RuntimeException|IOException fallback){
            JsonObject safe=new JsonObject();safe.addProperty("scope",FileReceiptSupport.DOWNLOAD_SCOPE);safe.addProperty("reason","hash_unavailable");safe.addProperty("terminalState","unknown");safe.addProperty("size",0);safe.addProperty("mtime",0);safe.addProperty("sizeStable",false);safe.addProperty("sha256","");safe.addProperty("hashSkipped",true);safe.addProperty("path","");
            dOut.add("fileReceipt",safe);
        }
        return dOut;
    }

    private static ToolResult result(JsonObject o){return "passed".equals(text(o,"status"))?ok(o):ToolResult.error(o.toString());}
    private static ToolResult ok(JsonObject o){return ToolResult.success(o.toString());}
    private static String js(String s){return BrowserReliability.js(s);}
    private static String text(JsonObject o,String k){return BrowserReliability.text(o,k);}
    private static int integer(JsonObject o,String k,int d){return ToolArguments.integer(o,k,d);}
}
