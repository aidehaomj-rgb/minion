# 浏览器与 Computer Use 主流能力补齐设计

日期：2026-12-18
基线：`fcf76614`
目标运行环境：Windows 7 x64、JDK 8u222+、Windows PowerShell 2.0、内网 Chrome 109、真实内网模型；构建与运行不新增联网依赖。

## 1. 目标

在保留现有浏览器回执、页签隔离、人工接管、下载核验、站点档案与流程能力的基础上，补齐与主流 Browser/Computer Use Agent 的关键差距：

1. 所有页面副作用通道统一受权限和确认策略约束，不能经任意 JavaScript 绕过。
2. 桌面鼠标、键盘输入绑定最新观察与目标窗口；非法坐标不得被改成另一个可执行坐标。
3. 桌面动作部分执行后结果不确定时禁止自动重放，提供人工接管、核对与恢复协议。
4. 浏览器同时具备 AX 语义引用和截图坐标两条路径；截图直接进入模型视觉上下文，支持局部放大与坐标动作。
5. 大页面支持局部观察、查找和纯文本读取，减少无效截图与整页快照。
6. Computer Use 提供专用子 Agent 和常用 UIA Pattern，形成观察、动作、回读、停止的完整闭环。
7. 浏览器默认启用，首次使用自动探测本机 Chrome；模型打开页面后立即展示到当前工作区的「浏览器」面板。
8. 配置、审计、诊断和测试口径与实现同步，真实环境未验证的项目不得写成已通过。

## 2. 非目标与边界

- 不自动下载或升级 Chrome，不引入 Playwright/Node 运行时，不修改系统浏览器。
- 不自动登录 SSO、不识别验证码、不模拟 UKey，不读取或导出用户日常浏览器 profile。
- 不把 `allowedOrigins` 描述成 OS/网络沙箱；请求级网络隔离和虚拟机隔离属于部署边界。
- 不实现跨平台桌面控制；本轮 Computer Use 明确面向 Windows 7/Windows 桌面。
- 不为了追平工具数量加入设备模拟、网络 Mock、Firefox/WebKit 等与内网目标无关的能力。
- 不承诺真实模型、Chrome 109、Win7 与真实 OA 在开发机上已经验收。

## 3. 工作包

### WP-A 安全执行链

- `BrowserEval` 作为任意脚本副作用通道纳入高危确认；配置关闭时不注入工具，开启后仍须通过权限门。
- 上传等数据外发动作声明高风险；既有危险点击、`ConfirmGate`、计划任务授权和人工接管边界不变。
- 鼠标点击类动作严格检查所有必需坐标及观察范围，缺失、非数值、负数和越界均在创建 `Robot` 前拒绝。
- 键盘动作要求由 `Screen`、`Mouse` 或 `Window` 返回的目标令牌；确认后、输入前重新核对前台窗口，目标变化即拒绝。
- 非 ASCII 输入优先走 Win32 `SendInput` Unicode，不覆盖剪贴板；不支持时保留明确可辨认的回退路径。

### WP-B Computer Use 状态机

- 会话状态包括 `ready`、`waiting_user` 和 `uncertain`；不确定动作带恢复令牌。
- 新增计算机控制入口：状态、人工接管、恢复。恢复要求真实用户确认；不确定动作必须明确 `applied/not_applied`，不得自动重放。
- 只读截图和窗口/控件观察在暂停时仍可使用，鼠标、键盘、剪贴板写入和窗口写动作受闩锁约束。
- 动作失败时区分执行前拒绝与结果不确定；审计不记录输入正文。

### WP-C 浏览器双模观察与动作

- `BrowserScreenshot` 保存工作区证据，同时把有界图片直接附入模型上下文。
- 截图返回观察号、图像尺寸、CSS 视口尺寸与页面版本；坐标动作必须引用当前页签的有效观察并复核页面版本。
- 坐标动作至少覆盖单击、双击、右键、拖拽、横纵滚动；优先复用 CDP 原生输入，不经过桌面 `Robot`。
- 支持基于最新观察的局部放大；缩放后的坐标仍映射到原视口，不把放大图片坐标直接当屏幕坐标。
- AX 快照支持按文字查找和按引用读取子树；增加有界页面正文读取。旧引用、跨页签引用和页面变化均失败关闭。

### WP-D UIA 与桌面 Agent

- UIA 在 Invoke/Value 之外增加 Toggle、SelectionItem、ExpandCollapse 等常用语义动作，执行前复核控件身份，执行后回读状态。
- 保留 PowerShell 2.0 单进程桥作为兼容回退；若实现常驻桥，必须有请求编号、输出边界、整棵进程树清理和超时后重建，不能靠并行共享标准输出。
- 新增内置 `computer` 子 Agent，仅授予 Screen/Window/Mouse/Keyboard/Clipboard/ComputerControl 等必要工具。
- 角色提示明确：先观察后动作、短批次首个失败即停、动作后回读、登录/验证码/UAC/锁屏交人、无进展停止、完成必须有业务证据。

### WP-E 默认浏览器与工作区

- `browser.enabled` 出厂值为 `true`；路径为空时首次浏览器调用在后台探测 Chrome，不在 GUI 线程探测。
- 探测失败只返回可操作错误，不改回系统默认浏览器，不联网下载。
- `Browser open` 和受控 `new_tab` 成功后继续通过 `BrowserManager.Listener` 通知当前 GUI 会话，自动展开并切换到工作区「浏览器」页。
- 后台任务、其他会话及用户本轮主动收起工作区的情况沿用现有抑制规则，不抢前台。
- 更新项目规约中「BrowserPlugin 默认不启用」的旧描述。

## 4. 安全与兼容性不变量

- 不绕过 `ToolExecutionGuard`、`ConfirmGate`、浏览器现有人工接管与不确定闩锁。
- 新页面动作优先落在 `BrowserAction`，避免新增工具名导致计划任务和权限清单出现旁路。
- 所有图片、网络详情和控件树输出有大小上限；输入正文、令牌和敏感请求头不进入审计明文。
- 新代码只使用 JDK 8 语法与现有 Gson/JNA；原生结构显式处理 32/64 位布局和 StdCall。
- 所有新测试使用临时目录；真实 Chrome 测试只用无头、空闲端口、临时 profile 和本机回环页面。
- 不在开发机操作真实桌面窗口或用户 Chrome；需要人工 GUI/真实 OA 的项目保留为内网验收入口。

## 5. 验收

1. 安全负例：Eval 绕点击、缺坐标、越界坐标、确认后前台变化、非文本剪贴板、旧观察、旧页面版本均不得执行。
2. 恢复：部分动作失败后后续写动作被闩锁拦截；错误令牌/无 resolution 不得恢复；人工核对后可以恢复且不重放旧动作。
3. 浏览器双模：截图直接入视觉上下文；单击/拖拽/滚动及 zoom 坐标在本机夹具上落到正确 CSS 位置；页面改变后旧观察失效。
4. 观察：AX 查找/子树只返回当前快照范围；正文与网络诊断输出有界并脱敏。
5. UIA：Pattern 正向、禁用/只读、控件变化、桥超时与进程清理均有测试。
6. 默认体验：新配置默认启用；无路径时首次调用自动探测；打开页面事件只通知正确会话并触发工作区展示。
7. 构建：JDK 8 离线定向测试、全量 `mvn test`、`-DskipTests package`；检查 `git diff --check`、新增文件和残留 Java/Chrome/PowerShell 进程。
8. 内网实机：Win7 + 8u222、PowerShell 2.0、Chrome 109、100/125/150% DPI、多显示器、真实 OA、真实模型与 GUI 人工接管另行验收，未执行前保持未验证状态。

## 6. 2026-12-19 增量实施

在 WP-A 至 WP-E 已实现的基线上继续保留 Java CDP/JNA/UIA，不重写 C++ Helper，新增：

- 双向镜像：`BrowserInput` 负责坐标与 CDP 事件转换，`BrowserMirror` 按页签串行投递用户输入，`BrowserDockPane` 处理鼠标、滚轮、导航键和中文文本；模型动作仍走原会话与门禁。
- 物理 Esc：`PhysicalEscHook` 排除注入事件，经 `SessionManager.emergencyStopAll` 停止活动执行代际；`ComputerControl.emergencyStop` 撤销窗口授权、作废旧观察并轮换恢复令牌。
- 桌面闭环：`ActionSettler` 有界静置，`ComputerBatch` 只编排已审计的原工具，`$latestObservation` / `$latestInput` 只绑定执行器当前目标，失败、超时、接管和中断均停止后续步骤。
- 接管与证据：接管 15 分钟后必须重新接管核对；下载危险后缀在开始事件即异步取消，动作/页签归属保留 60 秒；`HostFacts` 由宿主附加真实浏览器和桌面状态，不采用模型伪造的同类正文。
- 应用与桌面深度：`approvedApps/deniedApps` 默认空；`LaunchApp` 仅启动明确批准的 exe；`Screen.regions` 支持同组多区域观察；UIA `prune=true`、`diff=true` 为可选项，默认保留完整树和既有引用。
- 入口与文件边界：`/computer` 复用 `ComputerControl`；上传要求工作区内真实普通文件并禁止登录保护页上传。

验收仍以第 5 节为准。真实模型、Win7、PowerShell 2.0、Chrome 109、真实 OA、真实 GUI 人工操作未因单元测试或无头 Chrome 通过而自动转为已验证。

最终验证（冻结代码，JDK 8 离线）：全量 854 类 / 6421 项，0 失败、0 错误、41 跳过，Maven 退出码 0；`git diff --check` 通过。真实无头 Chrome 的镜像点击、中文/emoji、拖拽和滚轮通过；真实桌面多区域截图、既有 UIA/Unicode 测试通过；物理 Esc 的原生钩子安装/卸载和注入事件排除通过。另一次全量恰逢整分钟，既有 `BrowserSiteStoreTest` 的秒字段断言失败，单独复跑及最终全量均通过，未修改该无关测试。

未验证：真实内网模型、Win7 + JDK 8u222、PowerShell 2.0、Chrome 109、真实 OA、真实 GUI 的 IME 和人工接管、`LaunchApp` 真实应用、连续业务成功率。未提交、未推送、未打包。

## 7. 2026-12-19 交互与连续执行收口

- 修复镜像清理死循环、键名映射、非等比坐标偏移、Enter 文本事件与 Ctrl+V 文本输入；坐标使用 `ImageView.boundsInLocal`，经 JavaFX 实测。
- JPEG 增加 SOF0–2 尺寸/完整性、时间戳和视口比例检查；`--disable-blink-features=AutomationControlled` 仅作兼容配置，不作为风控绕过保证。
- `ComputerControl.authorize` 保留 `window` 旧语义，新增 `application`：按 exe 身份覆盖同应用子弹窗，普通回车可用，高危组合键、剪贴板和身份不明不放行。
- 观察复用只在同一 `ComputerBatch`、同前台且 10 秒内生效；`ComputerUseAuditor` 与 `MouseTool.consume` 共用同一判定，批次结束立即作废。
- `Screen(hwnd)` 使用 `PrintWindow`，黑帧/失败回退 `Robot`；`activate=true` 不再享有只读和接管豁免。

本节最终验证：全量 859 类 / 6434 项，0 失败、0 错误、41 跳过，Maven 退出码 0；`git diff --check` 通过。真实无头 Chrome 已验证镜像点击、中文/emoji、退格、Enter 换行、拖拽和滚轮；真实记事本已验证中文/emoji 写入、保存并读回文件，以及 `PrintWindow`/兜底截图；合成 Esc 不触发急停。无残留 Java、PowerShell 测试进程。

真实 Win7、Chrome 109、内网模型和真实 OA 仍须实机验收。未提交、未推送、未打包。
