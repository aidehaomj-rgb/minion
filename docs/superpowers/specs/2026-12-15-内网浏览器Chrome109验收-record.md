# 内网浏览器 Chrome 109 验收记录（内网浏览器方案 P0-1，2026-12-15）

> 依据：`docs/superpowers/plans/2026-12-15-内网浏览器操作与内置Chrome体验开发方案.md` 的 P0-1 与 §6.2。
> 实施记录见《2026-12-13-能力补齐WP1-WP4-实施记录.md》第二十六节起。
> **浏览器工具仍默认关**（`tools.json` 的 `browser.enabled=false`）；本方案不改这个默认值。

**先把没有做的说清楚**

- **这份记录里的内网步骤一步都没有执行过。** 开发机是 Win11 + Zulu 8u514 + Chrome **159.0.8154.58**，没有内网，没有 OA，没有 Chrome 109。
- **Chrome 109 上的表现全部未实测。** 开发机上能验的只有：单测、本机回环上的夹具页、本机 Chrome 159 的无头实例。
- **真实 OA / 业务页面一次都没有打开过。** 弹窗、新窗口、登录过期、UKey / SSO、自定义控件这些「内网页面上最常见的卡点」在真实页面上的表现，只有内网跑了才知道。

## 一、现在到了哪一步

（随开发更新；「未开始」的不要提前改）

| 改动集 | 内容 | 开发机上 | 内网 Chrome 109 |
|---|---|---|---|
| BR0 | 方案并入、这份记录的空表 | 完成 | — |
| BR1 | Chrome 路径与版本探测 | 完成（单测 + 本机 Chrome 159 实测；弹窗那一行没有人工点开看过） | 未开始 |
| BR2 | 离线夹具服务器与夹具页 | 完成（只有测试代码；本机 Chrome 159 无头实例上冒烟 7 项） | — |
| BR3 | JS 弹窗 | 完成（本机 Chrome 159：alert / confirm / prompt 不再卡住，`dialog_accept` / `dialog_dismiss` 之后接着核对回执；离开确认挡住导航时同样立刻回来，处理后导航继续 / 留在原页） | 未开始 |
| BR4 | 新窗口 / popup 跟踪 | 完成（本机 Chrome 159：新页签在点击结果里带出来、`follow` / `switch_tab` 能跟过去、被拦的 `window.open` 报出来、自己关掉的页签会解绑） | 未开始 |
| BR5 | 富表单控件 | 完成（本机 Chrome 159：原生 select 按值 / 文字 / 序号选、自定义下拉点开等选项点中回读、复选框 / 单选框幂等勾选、清空、回车 / Tab / 方向键、contenteditable 整段替换、日期框按类型校验格式；每个动作都回读） | 未开始 |
| BR6 | 等待与页面就绪 | 完成（本机 Chrome 159：`wait_text` 等到 / 等消失、`wait_url` 等地址变化（含正则、SPA 自己换路由、点链接整页跳走）、`wait_gone`（移除 / 隐藏 / 透明都算，滚出视口不算）、`wait_selector` 的 `state`；命中和超时两个分支都验了） | 未开始 |
| BR7 | 下载与导出 | 完成（本机 Chrome 159：点下载链接后 `download_wait` 等到完成、文件逐字节一致、SHA-256 对得上；默认目录 `browser-downloads`；三页表格合并成一份 CSV（列对齐、去重、公式注入转义、证据不覆盖）） | 未开始 |
| BR8 | 站点策略 / 危险动作确认 / 审计 | 完成（单测 + 本机 Chrome 159：允许 / 拒绝清单、重定向和页面自己跳到清单之外之后动作冻结、危险点击的确认卡、审计打码；真实 OA 的站点清单、危险按钮和审计没有验过；配置弹窗新增的输入框没有人工点开看过） | 未开始 |
| BR9 | 登录态与人工接管 | 完成（单测 + 本机 Chrome 159：登录页上动作自动暂停、302 到 SSO 页也接得住、`ensure_login`、用户手工登录之后 `resume` 接着做、登录态留给同一浏览器上的新会话、按弹窗那条路径真启动一个无头实例并附着；「启动浏览器」那一次有界面的启动、真实 OA 的 SSO / UKey 登录没有验过） | 未开始 |
| BR10 | 站点锁 | 完成（单测 + 本机 Chrome 159：别的线程拿着当前站点的锁时写动作等到上限报错、读动作不走这把锁、放锁后照常、没开时什么都不等；键默认 0 = 不加锁；**今天的工具层里所有浏览器调用本来就共用一把会话锁，站点锁不会真的产生排队**；真实 OA 上两个会话同时操作没有验过） | 未开始 |
| BR11 | 零配置启用与配置面板重做 | 完成（单测 + 本机 Chrome 159：「启用」时自动探测（注入的探测函数）、探不到提示、高级配置折叠的判定、端口监听状态行的文字、`downloadDir` 往返和实际下载目录；**设置页和配置弹窗的改动没有人工点开看过**，真实探测在内网机上探到的是哪个 Chrome 没有验） | 未开始 |
| BR12 | browser 子 Agent + 自动派发 + `/browser` | 完成（离线、模型是桩：`subagent_type=browser` 派出的子 Agent 只拿到 6 个工具、带 browser 的角色要求、结论回到主对话；插件没启用时明确拒绝；固定按 worker 跑；`run_in_background` 可用；`/browser <任务>` 展开成一条交给主 Agent 的指令；**真实模型上「主 Agent 会不会照着规则派发」「子 Agent 的结论质量」没有验过**） | 未开始 |
| BR13 | 浏览器面板 + 实时镜像 | 完成（单测 + 本机 Chrome 159 无头实例：另开一条连接真的收得到带页面尺寸的推流帧、停了就不再有帧、关掉实时画面就没有帧、端口上没有 Chrome 时只报「未启动」且不去起进程；「接管」之后模型的动作在哪个页签上都停、模型的 resume 解除不了、用户亲手点的照做，「继续」在登录页 / 还有可见密码框时拒绝；「前进」回到后一页；**面板本身没有在真窗口里点开看过**，界面是在 JFXPanel 里验的接线） | 未开始 |
| BR14 | 运行面板 | 未开始 | 未开始 |
| BR15–BR19 | 站点档案、流程、批量、定时、夹具集 | 未开始 | 未开始 |
| BR20 | 文档 | 未开始 | — |

## 二、开发机上的结果（Win11 + Chrome 159，不是内网、不是 109）

| 项目 | 结果 | 证据 |
|---|---|---|
| 浏览器相关既有测试（BR1 之前：14 个类 114 项 + `BrowserConfigDialogTest` 3 项） | 阶段 0 结束（BR1 + BR2）全量回归两遍都是 731 类 / 5451 项、1 失败 / 40 跳过（`SkillToolTest`，基线上就红）；浏览器包 16 个类都在里面 | 实施记录第二十七、二十八节 |
| BR1：Chrome 路径与版本探测 | 本机真探测：路径 `C:\Program Files\Google\Chrome\Application\chrome.exe`（来自 HKLM `App Paths`）、版本 `159.0.8154.58`（来自 `BLBeacon`）、不算老；系统属性指向不存在的文件时退回自动探测。A/B 27 个开关全部转红 | 同上 |
| BR2：夹具服务器与夹具页 | `BrowserFixtureServerTest` 6 项（不要 Chrome）、`BrowserFixtureSmokeTest` 7 项（本机 Chrome 159 无头实例：页面打得开、原生点击 `isTrusted=true` 并回传、`plain` / `dialog` / `form-controls` / `popup` 四页在 AX 快照里的样子、BR1 的状态文案带真实版本）全过。本机探明：新版无头模式在 `/json/version` 里报 `Chrome/…`；`contenteditable` 的 div 不进 AX 快照 | 实施记录第二十八节 |
| BR3：JS 弹窗 | 动手前的探针：没有这一包时点下会弹 alert 的按钮，`Input.dispatchMouseEvent` 卡到 20 秒超时，清理命令再各卡 20 秒（60 秒后进入「结果不确定」暂停）。`BrowserDialogTest` 10 项在本机 Chrome 159 上全过：点击约 1 秒内带回弹窗内容、弹窗开着时别的动作被挡、`dialog_accept` 之后页面拿到 `confirm|true` 且回执核对通过、`dialog_dismiss` 之后是 `confirm|false`、prompt 的文字到了页面、`accept` / `dismiss` 两种策略各走各的、挂了离开确认的页面导航时 `open` 立刻带回 `beforeunload` 弹窗——`dialog_accept` 之后到了新页面、`dialog_dismiss` 之后留在原页且页面照常可用。**没有验**：Chrome 109；真实 OA 的确认弹窗；跨进程 iframe 里的弹窗 | 实施记录第二十九节 |
| BR4：新窗口 / popup 跟踪 | 动手前的探针（独立小程序 + 自己起的无头实例）：原生点击里开的 target=_blank 链接和 `window.open` 都报 `Target.targetCreated` 且带 `openerId`（新页签的地址一开始是空的）；同一次点击里第二个 `window.open` 被拦，被拦时 CDP 没有任何事件或日志；点击后延迟 1 秒的 `window.open` **不**被拦（无头模式下定时器还会被延后）；脚本点击带不动 target=_blank 链接、`window.open` 一律被拦；`Target.setDiscoverTargets` 会把所有类型的 target 都报出来。`BrowserPopupTest` 7 项在本机 Chrome 159 上全过：链接和 `window.open` 开的新页签在点击结果里带出来、`follow` 跟过去、第二个被拦的报 `popupBlocked`、定时器里更晚开的挂到 `status`、选择器路径的拒绝和被拦提示、`switch_tab` 的 `index` / `opener`、绑定的页签自己关掉后解绑回落。**没有验**：Chrome 109；真实 OA 的「详情 / 打印」新窗口；跨进程 iframe 里调用的 `window.open`（只装得到顶层文档的观察器） | 实施记录第三十节 |
| 本机 Chrome 159 无头实例上的真实 CDP 链路（弹窗、新窗口、富控件……） | 既有 10 项（iframe、原生输入、上传、页签隔离、附着）通过；弹窗、新窗口、富控件等 BR3 起才有 | BR2 起 |
| BR5：富表单控件 | 动手前的探针（独立小程序 + 自己起的无头实例）：AX 树里原生 `<select>` 是 combobox 带 option 子节点、`<input type=date>` 是一个角色为 `Date` 的节点加一个按钮和三个数字框、contenteditable 的 div 是 `generic` 且带 `editable=richtext`（不进快照）；选择器路径原来的 `type` 打到 contenteditable 上只挂了一个 `value` 展示属性、页面文字没变、还向页面派发了带旧文字的 input 事件；日期框写 `2026/12/15` 被浏览器静默清空、键盘和 `Input.insertText` 都打不进日期框、数字框所在内部 shadow root 的 host 就是那个 input；`Input.dispatchKeyEvent` 的 Enter / Tab / Escape / 方向键 / 空格页面都收到 isTrusted 的 keydown、Shift+Tab 退到上一个输入框、单个字符能打进去；全选后 `Input.insertText("")` 能清空输入框和 contenteditable；原生点击复选框 / 单选框、`li[role=option]` 都生效；`role=combobox` 的元素在 AX 快照里没有名字（Chrome 不从内容给它算名字），没有 role 的 div 不进快照。`BrowserFormControlsTest` 30 项在本机 Chrome 159 上全过（下拉 13、复选框 / 单选框 3、清空 / 按键 7、type 3、版本 / 失败后状态 / 密码 3，另有日期框引用 1）。**没有验**：Chrome 109（`Date` 这个角色名、`editable` 属性、shadow root 的 host 在 109 上是不是一样）；真实 OA 的自定义下拉（layui / Element / Ant Design 这类只在夹具的两种写法上验过）；跨进程 iframe 里的表单控件；级联、树选择、多选标签 | 实施记录第三十一节 |
| BR6：等待与页面就绪 | 本机 Chrome 159 无头实例上的用例（`delayed.html` 默认 2 秒后才渲染、`spa.html` 用 pushState 换路由）量的：页面版本（`pageVersion`）里本来就带地址，只 `pushState`、DOM 不动也会变；探针的「可见」看视口，滚出去就算不可见（所以「消失」另定了不看视口的口径）；`innerText` 不含 `display:none` 里的文字。`BrowserWaitActionsTest` 15 项在本机 Chrome 159 上全过。导航中途的具体报错只在假浏览器上确定性地验过（真实 Chrome 上导航太快，碰不稳定）。**没有验**：Chrome 109；真实 OA 的跳转（菜单整页跳转、SPA 路由）；iframe 里的等待；大页面每 100 ms 取一次 `innerText` 的开销 | 实施记录第三十二节 |
| BR7：下载与导出 | 本机 Chrome 159 无头实例上的用例量的：点带 `download` 属性的同源链接，文件落在 `Browser.setDownloadBehavior` 配置的目录、`download_wait` 等到了 completed 并核验通过；**Chrome 对同一次下载报了两次 `downloadWillBegin`**（guid 相同，`download_status` 的清单里一次下载两条——既有行为，没有改）；ref 路径的 `click` 必须带回执，下载链接也一样（夹具里点了之后改一句话当回执）。`BrowserDownloadExportTest` 6 项在本机 Chrome 159 上全过。**没有验**：Chrome 109；真实 OA 的下载（大文件、超过 60 秒的、点了之后页面没有任何变化的「导出」按钮）；列表页的表头跨行、合并单元格；整页跳转式的翻页 | 实施记录第三十三节 |
| BR8：站点策略 / 危险动作确认 / 审计 | 本机 Chrome 159 无头实例上量的：`Page.frameNavigated` 在主框架和子框架上是同一个事件（子框架带 `parentId`），跨进程 iframe 有自己的会话、它自己的「主框架」导航在它自己的会话上报；302 到另一个源的页面照样打开（请求拦不住），落地之后按页签的新地址判；页面脚本自己 `location.href` 跳到清单之外由导航事件接住；`display:none` 的按钮 `innerText` 拿得到文字，所以「不显示的按钮不按文字匹配」是特意判的。`BrowserSitePolicyTest` 9 项、`BrowserDangerConfirmTest` 11 项、`BrowserAuditFlowTest` 7 项在本机 Chrome 159 上全过（确认卡是替身，不弹真窗口；两个源是 `127.0.0.1` 和 `localhost` 上的两个夹具服务器）。**没有验**：Chrome 109；真实 OA 的站点清单（内网系统之间、SSO 门户的跳转算不算清单之外——按「源」判，门户是另一个源，要写进允许清单）；真实页面上的「删除 / 作废 / 审批」按钮能不能被文字清单认出来（纯图标按钮认不出，「删除」会命中「恢复删除」）；真实 OA 上审计文件一天长多大（2 MB 滚动、只留一份旧的，更早的会丢） | 实施记录第三十四节 |
| BR9：登录态与人工接管 | 本机 Chrome 159 无头实例上量的：打开登录页（`/login.html`，带密码框）、被 302 到 SSO 页（`/sso.html`，没有密码框）时 `open` 的结果就是暂停状态；页面脚本在加载时就跳到登录页（`app.html` → `login.html`，登录过期的样子）时 `open` 的结果也是暂停状态；不是 `open` 来到登录页的（「用户」在窗口里点了页面上的按钮跳到 SSO 页，不经过 minion 的动作层）下一个动作在动手之前停下；模型点了业务页上的按钮被带到 SSO 页（选择器路径、引用路径各试一次）不等回执超时、直接报「动作后页面跳到了登录页」，那一下按结果不确定处理；地址里带着 login 的业务页（`/login-log.html`）不误伤；用户登录之后带锚点 `resume`，会话恢复、接着点击；同一个 Chrome 实例上新建的会话直接看得到登录态。`BrowserLoginFlowTest` 11 项在本机 Chrome 159 上全过（「用户」由测试直接在页面上点，不经过 minion 的动作层）；`ChromeLauncherLaunchRealTest` 1 项：按 `launchAttach()` 起一个无头实例、等到端口就绪、连得上、第二次不重复启动。**没有验**：Chrome 109（有界面的那个实例在这台机器上一次也没启动过——`launchAttach()` 的无头分支有用例，有界面分支只有参数和提示有用例）；真实 OA 的 SSO 门户地址是不是落在规则里（路径段 login / logon / signin / sign-in / sso / cas，或主机名第一段 sso / cas / passport / idp / login）；UKey 登录页、验证码、登录页在 iframe 里的系统；登录页上点了「登录」之后真实的跳转链；用户正在用的 Chrome 版本对 `--remote-debugging-port` + 独立 `--user-data-dir` 的行为 | 实施记录第三十五节 |
| BR10：站点并发锁 | 本机 Chrome 159 无头实例上量的：会话的 `siteLockTimeoutMs` 设成 400、别的线程拿着当前站点（`http://127.0.0.1:<端口>`）的锁时——`status` 照常并带 `siteLock{timeoutMs: 400, site, heldByAnother: true, queued: 0}`，`ax_snapshot` / `wait_selector` 照常；选择器路径和引用路径的点击都等到 400 ms 报「站点 … 上另一个会话正在操作 … 等了 400 ms 没等到；未执行」，页面没被动、会话没有被暂停；放锁之后两条路径都照常。没开（0）时即使有人拿着锁也不等。按 tools.json 建出来的两个管理器用的是同一份锁、时长就是配置里的。「另一个会话」是别的线程直接拿着同一份锁扮演的，不是两个真实会话同时点。`BrowserSiteLockFlowTest` 3 项全过。**没有验**：Chrome 109；真实 OA 上两个会话 / 子 Agent 同时操作；109 上的排队和超时——今天的工具层里所有浏览器调用本来就共用一把会话锁，站点锁不会真的产生排队，要等 BR17 / P4-3 | 实施记录第三十六节 |
| BR11：零配置启用与配置面板重做 | 本机量的：工具页浏览器行路径空着时「启用」不置灰、悬停说明讲了会自动探测；点下去之后探测函数（注入的）回答探到 `C:\Chrome\chrome.exe` 就启用并落盘、状态变成「端口 …」，回答没探到就保持没启用并提示；探测出错按没探到处理。配置弹窗：高级配置全是默认值时判定为收起、任何一项改过判定为展开；下载目录的校验（留空放行、含 `..` 拒、NUL 拒）；「端口上有没有 Chrome 在监听」两种文字。`browser.downloadDir` 默认空、往返、手改成 null 按空；会话上设成 `downloads/oa` 之后不带 `path` 的下载动作真的落在工作区的 `downloads/oa` 里（本机 Chrome 159）。**没有验**：Chrome 109；内网 Win7；设置页和配置弹窗没有人工点开看过（折叠块开合、监听状态行在真窗口里的样子、保存时自动展开）；真实探测在内网机上探到的是哪个 Chrome（`App Paths` / `BLBeacon` / 候选目录） | 实施记录第三十八节 |
| BR12：browser 子 Agent + 自动派发 + `/browser` | 本机量的（模型是桩 `FakeLlmClient`，不连 Chrome）：浏览器插件启用着（工具表里有浏览器工具）时，`subagent_type=browser` 派出的子 Agent 第一次请求里工具表恰好是 `Browser` / `BrowserAction` / `BrowserEval` / `BrowserScreenshot` / `BrowserDebug` / `Read`（登记了的 `Write`、`Bash` 和 task 都不在），系统提示词最前面是 browser 的角色要求（先 `status` / `ax_snapshot` 再操作、动作带 `expectedVersion`、登录 / 验证码 / 弹窗转 `manual_takeover`、返回 status / conclusion / evidence / next），它的结论回到主对话；记录里 `subagentType=browser`、`mode=worker`、白名单落盘。插件没启用时报「要先启用浏览器插件」、不起子 Agent；会话默认子 Agent 模式是 explore 也按 worker 跑，显式给 explore 被拒；`run_in_background=true` 返回 childId、后台子 Agent 同样只有那 6 个工具；项目里自己写的 `.minion/agents/browser.md` 优先于内置的；`stepId/scope` 结构化分工和协调器入口带上 `subagent_type=browser` 被拒、什么都不派。主 Agent 的系统提示词在「开关开着 + 浏览器工具 + task 工具」时多出「浏览器任务」一段，同一会话每轮字节一样，插件停用或开关关掉就没有；browser 子 Agent 自己的提示词里没有这一段。`/browser <任务>`（别名 `/浏览器`）：不带任务给用法、插件没启用不发送、启用后展开成一条「用 browser 子 Agent 完成」的指令走正常发送路径；`/help`、命令面板、`/agents` 都带上它。`browser.subagent.auto` 出厂 `true`，`Config` / 开关目录 / 模板三处一致，经 `RuntimeFeatureSettings` 写到会话。**没有验**：真实模型——主 Agent 看到那一段之后会不会真的派发、会不会滥用（一页的小事也派），browser 子 Agent 按 role 提示词能不能完成 OA 查询、结论格式合不合要求、token 和时延；Chrome 109、内网 Win7；`/browser` 在真窗口里的回显 | 实施记录第三十九节 |
| BR13：浏览器面板 + 实时镜像 | 本机 Chrome 159 无头实例上量的：页面一直重画时镜像另开的一条连接真的收到推流帧——带视口尺寸（`deviceWidth` > 0，说明是推流帧不是兜底截图；本机大约每秒 5 帧，`everyNthFrame=2`），是 JPEG、有分量；镜像的就是会话当前的页签、会话绑过页签之后跟的是它自己绑的那个；停了之后不再有帧。tools.json 里关掉实时画面：照常附着、报「已连接（实时画面已关）」，没有任何帧。端口上没有 Chrome 时 `browserEndpointIfRunning` 是 null、**没有去起进程**（探测用的启动器换成了会记一笔的替身）；没配置也是 null。「接管」：模型的 `click` / `new_tab` / `switch_tab`、带着句柄的工具（走 `assertAutomaticAllowedOn` 那条路）都带着「用户正在接管」被拒，模型的 `resume` 也解除不了，`status` 里是 `waiting_user` + `userTakeover`；用户亲手点的（`asUser`）刷新照做；「继续」之后 `status` 里留着 `user_takeover` 回执、模型的动作又能做了。停在登录页上、页面上还有可见密码框时「继续」被拒，接管标记不丢；这个页签原来的登录暂停原因不被接管盖掉。没有打开着的页面时「接管」报错、不去连接。面板的三个入口按 minion 会话落到它绑定的页签上（不是浏览器会话此刻的当前页签），没绑页签的句柄用当前页签、不替它绑。「前进」在后退之后回到后一页，已经在最后时说没有可前进的。界面（`BrowserDockPaneFxTest`，JFXPanel，不开窗口、不连 Chrome）：看不见不建镜像、看得见才建、再看不见就断；镜像问「看哪个页签」时按当前会话回答、换会话跟着换、帧率上限照配置传下去；帧进到画面里、看不见了清掉；状态行按「按钮的结果（8 秒内）→ 等待用户 → 连接状态」的优先级，连上时带版本号；页签下拉里用户挑一个就把句柄绑过去、程序改选中项不绑；「接管 / 继续」按会话走管理器、在面板的后台线程上调；打开 / 后退 / 前进 / 刷新 / 截图经 `asUser`，没有打开着的页面时只说一声；底部是审计里最后 20 条。**没有验**：Chrome 109（方案里提过 109 上推流可能和 159 不一样，兜底截图就是为它备的，但 109 上到底怎样没有量过）；内网 Win7 上的 CPU / 内存和帧率；真窗口里的面板——布局、窄的时候按钮换行、画面清不清楚、帧率和手感，一次都没有被人点开看过；窗口最小化时镜像不停（没有接窗口事件，兜底截图会一直跑）；真实 OA；用户点「接管」之后真实模型的反应 | 实施记录第四十节 |

## 三、内网验收表（Win7 SP1 x64 + Chrome 109 + 真实 OA / 一个业务页）

> 怎么做见第四节。每一行填：结果（通过 / 失败 / 阻塞 / 不适用）、证据（截图文件名或日志行）、问题归属（哪个改动集）。
> 拿不到证据的写「未验」，不要凭印象填「通过」。

| # | 项目 | 结果 | 证据 | 问题归属 |
|---|---|---|---|---|
| 1 | 启用浏览器：自动探测到 Chrome 109，状态显示版本；「启动浏览器」「测试连接」可用 | 未验 | | BR1 / BR11 |
| 2 | 打开 OA 首页：ax_snapshot 正常，iframe 内控件可定位 | 未验 | | 既有（W11） |
| 3 | 登录（SSO / UKey，人工接管后继续）；登录态留在 userDataDir，重启后仍在 | 未验 | | BR9 |
| 4 | 提交一个表单（带 confirm 弹窗）：弹窗被识别、accept 后回执校验通过 | 未验 | | BR3 |
| 5 | 上传附件：上传回执验证 | 未验 | | 既有（W11） |
| 6 | 下载导出：`download_wait` 校验文件完成、SHA 一致 | 未验 | | BR7 |
| 7 | 列表 3 页导出：合并 CSV 行数正确、去重 | 未验 | | BR7 |
| 8 | `target=_blank` 详情页：click 返回新页签、switch_tab 后操作 | 未验 | | BR4 |
| 9 | 自定义下拉 / 日期控件 / 复选框：`select_option` / `check` / `press_key` 生效且回读一致 | 未验 | | BR5 |
| 10 | 提交之后等提示出现、等地址跳转、等遮罩消失：`wait_text` / `wait_url` / `wait_gone` 等到；等不到时报超时并带当前地址 | 未验 | | BR6 |
| 11 | 点「导出 / 下载」之后 `download_wait` 等到完成，文件大小和 SHA-256 对得上；多页列表 `paginate` 带 `format=csv` 合成一份 CSV，行数和页面上一致 | 未验 | | BR7 |
| 10 | 会话过期 / 登录页跳转：暂停并提示接管，登录后继续 | 未验 | | BR9 |
| 11 | 第二个业务系统：站点档案能命中、流程可保存复用；批量 5 行（含 1 失败行）；定时一次 | 未验 | | BR15–BR18 |
| 12 | 面板：实时画面、切页签、接管 / 继续、截图；关闭面板停止推流 | 未验 | | BR13 |
| 13 | 浏览器子 Agent：主对话只收摘要；运行面板可见步骤；停止按钮有效 | 未验 | | BR12 / BR14 |
| 14 | 安全：denied origin 被拒、危险按钮确认、审计日志脱敏 | 未验 | | BR8 |
| 15 | 性能记录：ax_snapshot 耗时、screencast CPU / 内存（Win7 机器） | 未验 | | 第五节 |

## 四、怎么在内网跑（待做）

1. **准备**：内网机上装好 Chrome 109（或便携版，记下 `chrome.exe` 的完整路径和版本号）；准备一个独立的用户数据目录（不要用日常 Chrome 的 profile）；`tools.json` 里启用浏览器（或在设置页「插件与工具 → 浏览器操作」里启用，看能不能自动探测到路径和版本）。
2. **先跑一遍既有的**：启动 / 附着 → `open` OA 首页 → `ax_snapshot` → `click` / `type` → 提交 → 下载 → `tabs`。每一项记结果和证据。
3. **按第三节的顺序逐项做**：需要弹窗 / 新窗口 / 富控件的，用 OA 里真实的页面（不要拿测试页代替）；拿不到对应页面的行写「不适用」并说明。
4. **证据**：截图放在验收目录下、文件名写行号（如 `04-confirm.png`）；日志用 `[browser]` 开头的行；审计在 `<程序目录>/.minion/browser/audit.jsonl`。
5. **性能**：任务管理器看 Chrome 与 Minion 的内存；`ax_snapshot` 的耗时从工具结果里的时间或时间轴（`trace.enabled=true`）取；面板开着和关着各量一次。
6. **测试夹具（可选，给开发用）**：`-Dminion.browser.chrome=<chrome.exe 路径>` 可以让仓库里的真实浏览器用例指向 Chrome 109 便携版，在内网机上跑 `mvn -o -Dtest='Browser*Test' test`。
7. **浏览器子 Agent（BR12，第三节第 13 行）**：浏览器插件启用后，在输入框输入 `/browser 打开 <OA 地址> 查我本周的待办`——任务会交给主 Agent，由它派 browser 子 Agent；`/agents` 里能看到 `[内置] browser`，`/task` 里能看到子 Agent 的记录。再在普通对话里说一句多步的网页任务，看主 Agent 会不会自己派发（受 `browser.subagent.auto` 控制，出厂开）。主对话里应该只有结论和证据，没有整页内容。
8. **浏览器面板（BR13，第三节第 12 行）**：右侧工作区切到「浏览器」页（或点「运行」页上的「打开浏览器」）。Chrome 还没起来时状态行写「未启动」、**任务管理器里不应该多出 Chrome 进程**；让模型打开 OA 的一个页面之后，状态行变成「Chrome 109.0.… · 已连接」，面板里能看到页面在动（让页面自己重画一下，或者点一下页面上的东西）。在页签下拉里挑另一个页签，画面跟过去，模型的下一个浏览器动作也落在这个页签上（可以 `status` 看 `tab`）。把主窗口最小化再恢复，看画面会不会变成每 1.5 秒一张的截图（兜底）。点「接管」：状态行写「你正在接管」，自己点两下页面，这期间让模型做一步浏览器操作——应该被拒、原因里写「用户正在接管浏览器」；点「继续」，状态行写「已继续」，模型能接着做。停在登录页上时点「继续」应该被拒。点「截图」，工作区的 `browser-downloads/` 下多一张 `面板截图-….png`。切到别的页：任务管理器里 minion 到 Chrome 的调试连接应该断开（Chrome 的 `chrome://inspect` 或 `netstat` 看 9222 端口的连接数）。配置弹窗 → 高级配置 → 取消「实时画面」再打开面板：只有状态、没有画面。记下帧率（面板开着时 CPU 和内存，第五节）。

## 五、资源与性能怎么量

| 场景 | 内存（Chrome + Minion） | CPU | 备注 |
|---|---|---|---|
| 只开 OA 一个页签，不画面板 | 待填 | 待填 | |
| 面板开着（实时画面） | 待填 | 待填 | JPEG 质量 50–65、宽度上限 1000–1200、2–5 fps |
| 面板关着 | 待填 | 待填 | 应与第一行接近 |
| 一次 `ax_snapshot`（大页面） | — | — | 耗时待填 |

## 六、已知限制（Chrome 109 相关，开发机上确认不了的）

- `--headless=new` 从 109 才引入（`ChromeLauncher.buildCommand` 已在用）；109 上无头模式的实际表现未实测。
- 109 没有新版 Chrome（136+）「默认 profile 不接受 remote-debugging-port」的限制，直接附着可靠；仍用独立 `user-data-dir`。
- `Page.javascriptDialogOpening` 期间 `Runtime.evaluate` 会阻塞到命令超时——实现里先查事件再报错；109 上的事件时序未实测。
- UKey / 证书 / SSO 插件：CDP 只驱动页面 DOM，不解决证书与驱动安装；由用户先登录好（附着模式）或人工接管。
- `DOMSnapshot.captureSnapshot` 不返回 layout，不依赖它算可见性（沿用 `noLayout` 降级）。
- **既有行为、BR5 没改、要你定**：页面上一旦有可见的密码框，登录检测（`BrowserReliability.core` 的 `authRequired`）就把所有页面动作挡下来（`waiting_user`，提示「检测到可见登录/验证码控件」）。带密码字段的业务表单（改密码、用印密码之类）因此填不了；内网验收第 9 行如果碰上这种表单会卡在这里。
- 富表单动作（BR5）只在本机 Chrome 159 上验过；109 上日期框的角色名、contenteditable 的 `editable` 属性、内部字段的 shadow root 是不是一样，都不知道。角色名对不上只是日期框自己没有引用（里面的数字框照样有，`type` 时 ref 给「年」字段也能写）。
- 等待类动作（BR6）只在本机 Chrome 159 上验过。整页跳转途中浏览器会报哪些话（「执行上下文已销毁」之类），是按 159 上碰到的和 CDP 文档列的；109 上如果有别的写法，那种报错还是会被当成失败抛出（不会误当成功，只是等不到）。
- 下载与导出（BR7）只在本机 Chrome 159 上验过。`download_wait` 的 `timeoutMs` 夹在 100–60000，内网的大文件下载要分几次等；Chrome 109 的下载事件是不是也报两次、带不带 `filePath`，都不知道（两种都处理了）。
- 站点策略 / 危险动作确认 / 审计（BR8）只在本机 Chrome 159 上验过，两个源都是本机回环。内网系统之间、SSO 门户的跳转会不会落到清单之外不知道；按「源」（`scheme://host[:port]`）判，门户是另一个源，要用就写进允许清单。**重定向拦不住请求本身**：清单之外的页面会打开（地址里的参数已经发出去），拦的是之后在那个页面上的动作。危险动作按可见文字做子串匹配（`css=` 开头是选择器）：纯图标、没有 `aria-label` / `title` 的按钮认不出，「删除」会命中「恢复删除」，清单要按站点调；表单提交、上传和 `BrowserEval` 里的脚本点击不在确认范围里。审计**默认开**（方案要求），路径里的个人信息（比如 `/employee/张三`）不打码。
- 登录态与人工接管（BR9）只在本机 Chrome 159 上验过，而且夹具里的「登录」只是往 localStorage 写一个用户名。登录页只按地址认（路径段 login / logon / signin / sign-in / sso / cas，或主机名第一段 sso / cas / passport / idp / login；`login-log` 这类不算），内网 SSO 的地址不落在规则里就认不出来——那种页面只有「可见的密码框 / 验证码控件」那一条老规矩管，`ensure_login` 得带锚点才判得出没登录。**登录过期暂停之后 `open` 到别的页面也不行**（和别的暂停一样），要么用户在浏览器里自己走，要么先 `resume`。`resume` 要用户确认（`userConfirmed=true`）+ `resumeToken` + 一个登录成功后才可见的锚点；锚点选得不对（登录页上也有同名元素、或者登录后异步才渲染）会 `resume` 不了。「启动浏览器」起的是有界面的实例，109 上独立 `--user-data-dir` 加调试端口的表现要在内网确认；Chrome 136+ 不允许默认 profile 带调试端口，这里用的是独立目录，不受影响。「动作后落到登录页就直接报」只做在两条点击路径上：弹窗打断之后续做的那条回执等待、富表单动作、上传、`paginate` 落到登录页时还是原来的报错（下一个动作照样在闸口停下）。「启动浏览器」连点两下时不起第二个实例——标记本身有用例，接进按钮的那几行和按钮的其余部分一样没有自动化用例。
- 站点并发锁（BR10）只在本机 Chrome 159 上验过，而且「另一个会话」是别的线程直接拿着锁扮演的。键默认 0 = 不加锁。今天的工具层里所有会话的浏览器调用共用一个会话对象、本来就排成一队，所以站点锁不会真的产生排队或超时，不同站点之间也照样互相等；它现在是给 BR17（批量作业）和 P4-3（不同站点并行）备着的一层。`BrowserEval`、`open` / `refresh` / `back`、页签管理不拿锁。真实 OA 上两个会话同时操作、109 上的表现都没有验过。
- 零配置启用与配置面板重做（BR11）只在本机验过逻辑：探测函数是注入的，没有在内网机上真的点一次「启用」看它探到的是哪个 Chrome；配置弹窗的折叠块、监听状态行、保存时自动展开都没有人工点开看过。点「启用」会替用户把探测到的路径写进 tools.json（第 33 条第 ① 点）。
- 浏览器专用子 Agent（BR12）只在模型桩上验过派发、工具白名单、角色提示词和 `/browser` 的展开。真实模型上主 Agent 会不会照着提示派发、browser 子 Agent 能不能把 OA 查询做完、结论的 JSON 合不合规，都没有验过；内网弱模型（qwen flash 这类）可能根本不派，或者派了之后在浏览器工具上来回空转。子 Agent 遇到登录 / 验证码只能停下转人工（`manual_takeover`），登录必须由人做。`stepId/scope` 的结构化分工和协调器入口不支持它（会明确拒绝），`assignments` 批量分工里也没有它。自定义子代理定义（`.minion/agents/*.md`）在结构化分工里本来就会被悄悄忽略角色和工具白名单——这是既有行为，这次没有改。
- 浏览器面板 + 实时镜像（BR13）的画面收发只在本机 Chrome 159 的无头实例上验过。**面板本身没有在真窗口里被人点开看过**：布局（三行工具条，窄的时候按钮行自动换行）、画面清不清楚、`browser.screencast.fps=2` 的手感，都要在真窗口里看。Chrome 109 上 `Page.startScreencast` 的表现不知道——方案里提过 109 可能和 159 不一样；2 秒没有帧就退成每 1.5 秒一张截图，最差也是幻灯片。**窗口最小化不会停镜像**（没有接窗口事件）：面板这一页还选着的话，最小化期间兜底截图会一直跑。底部操作记录取的是审计文件的最后 20 条（所有会话的），审计没挂上（不是插件建出来的工具）时是一句提示。「接管」的闸门只在内存里，minion 重启就没了；用户接管期间页签原来就有的登录暂停不会被「继续」清掉，模型还要按规矩 `resume`。`browser.screencast` 默认 `true`、`browser.screencast.fps` 默认 `2`，都是方案原稿的值。开发中出过一次事故（界面测试的假会话起了一个真的有界面 Chrome），见实施记录第四十节。

## 七、回滚

按相反顺序 `git apply -R` 各改动集的补丁，或 `git revert` 对应提交。数据在 `<程序目录>/.minion/browser/`（站点档案、流程、批量断点、审计）和 `<程序目录>/.minion/browser-profile/`（登录态），回退代码不影响它们；不想要了手工删。
