package com.minion.core.tools.computeruse;

/** 计算机使用插件配置（tools.json 的 computerUse 段）。 */
public class ComputerUseConfig {
    /** 启用开关 = 工具描述注入开关（ToolRegistry gate 拉模式），默认关闭 */
    public boolean enabled;
    /** 截图长边上限（等比缩放，控制视觉 token；0/非法回退 1280） */
    public int maxScreenshotEdge = 1280;
    /** 鼠标移动到点击的间隔毫秒（给应用 hover 反应时间） */
    public int clickDelayMs = 150;
    /** 三批 C2：粘贴后恢复剪贴板前的缓冲毫秒（Robot Ctrl+V 异步投递，立即写回会让目标读到旧值） */
    public int clipboardRestoreDelayMs = 120;
    /** 三批 C5：computeruse 动作上限（全部工具共享计数）；默认 0=不限（旧行为不变） */
    public int maxActionsPerSession = 0;
    /** 三批 C3（路线图 T20）：多显示器——开启后截图与鼠标用虚拟屏幕范围（副屏可达）；默认 false，单屏路径逐字不变。
     *  启用前置：Win7 100% / 125% / 150% 缩放下窗口 bounds、点击、截图三方坐标一致的实机矩阵。 */
    public boolean multiMonitorEnabled;
    /** 可选应用身份清单：规范化 exe 真实路径；空 = 不启用应用级限制。 */
    public java.util.List<String> approvedApps = new java.util.ArrayList<String>();
    public java.util.List<String> deniedApps = new java.util.ArrayList<String>();
    /** P2-2 桌面操控边框提示开关（tools.json，不进 config.properties）；出厂默认开，可随时关闭。
     *  仅在 computerUse.enabled=true 且非 Headless Windows 生效；-Dminion.overlay.disabled=true 可整体关闭。 */
    public boolean borderOverlayEnabled = true;
    /** 写动作后业务读回与三态回执（tools.json computerUse 段，默认开）：false 关闭新读回后缀恢复基线动作路径，审批与接管保护不变 */
    public boolean postActionReadback = true;
    /** 桌面闭环诊断、CancelGate/观察绑定与 UIPI 分类（默认开）：false 关闭新诊断，审批、后台白名单与接管门禁照常生效 */
    public boolean closedLoopDiagnostics = true;
    /** 共享计数器；transient 不落盘，Gson 反序列化后为 null → actionCounter() 惰性重建 */
    public transient java.util.concurrent.atomic.AtomicInteger actionCount;

    public int maxScreenshotEdgeSafe() { return maxScreenshotEdge >= 400 && maxScreenshotEdge <= 4000 ? maxScreenshotEdge : 1280; }
    public int clickDelayMsSafe() { return clickDelayMs >= 0 && clickDelayMs <= 2000 ? clickDelayMs : 150; }
    /** 合法区间 80–150ms，越界回退默认 120 */
    public int clipboardRestoreDelayMsSafe() { return clipboardRestoreDelayMs >= 80 && clipboardRestoreDelayMs <= 150 ? clipboardRestoreDelayMs : 120; }
    /** 负数按 0（不限）处理 */
    public int maxActionsPerSessionSafe() { return Math.max(0, maxActionsPerSession); }
    public synchronized java.util.concurrent.atomic.AtomicInteger actionCounter() {
        if (actionCount == null) actionCount = new java.util.concurrent.atomic.AtomicInteger();
        return actionCount;
    }
}
