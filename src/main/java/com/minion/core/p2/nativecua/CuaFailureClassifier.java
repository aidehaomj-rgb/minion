package com.minion.core.p2.nativecua;

/**
 * 桌面 CUA 失败谱系分类（P2-E）：区分「桥能力/窗口状态/控件表面问题」与「OS 会话或权限硬边界」。
 * 核心事实：换一个普通用户态 C++ 进程仍然处于同一完整性级别、同一 Window Station / Session，
 * 不能靠换语言绕过 UIPI、安全桌面（锁屏/UAC）、Session 0 隔离或 RDP 断连。
 */
public final class CuaFailureClassifier {

    public static final String OS_SESSION_PERMISSION = "OS_SESSION_PERMISSION_BOUNDARY";
    public static final String WINDOW_OR_CONTROL = "WINDOW_OR_CONTROL_CONDITION";
    public static final String BRIDGE_CAPABILITY = "BRIDGE_CAPABILITY_GAP";

    public static final int IL_LOW = 0x1000, IL_MEDIUM = 0x2000, IL_HIGH = 0x3000, IL_SYSTEM = 0x4000;

    public static final class Facts {
        public int callerIntegrityRid = IL_MEDIUM, targetIntegrityRid = IL_MEDIUM;
        public boolean secureDesktop, rdpDisconnected, minimized, occluded, hung;
        public boolean customDrawnWithoutUia, uiaPatternMissing, dpiScaleMismatch, foregroundLocked;
        public boolean coordinateFallbackUsed, bridgeRoundTripTimedOut, bridgeSerializationFieldMissing;
        public int callerSessionId = 1, targetSessionId = 1;
    }

    public static final class Assessment {
        public final String code, boundaryType, recommendedAction, codeEvidence;
        /** 仅把普通 C++ 进程换掉本身就能消除失败（不含需管理员/服务/会话架构或恢复窗口的） */
        public final boolean cppProcessAloneSolves;
        public final boolean osHardBoundary;

        Assessment(String code, String boundaryType, boolean cppAloneSolves, boolean osHard,
                   String action, String evidence) {
            this.code = code; this.boundaryType = boundaryType;
            this.cppProcessAloneSolves = cppAloneSolves; this.osHardBoundary = osHard;
            this.recommendedAction = action; this.codeEvidence = evidence;
        }
    }

    private CuaFailureClassifier() { }

    /** 按 OS 硬边界优先 → 假死/窗口状态 → 桥能力 → DPI 的顺序判定（防把跨权限问题误诊为桥问题）。 */
    public static Assessment classify(Facts f) {
        if (f.secureDesktop) return os("OS_SECURE_DESKTOP_LOCKSCREEN", "锁屏/UAC 安全桌面属于 Winlogon 安全桌面边界",
                "保持人工解锁/接管并返回明确不可自动化分类；普通 C++ 进程同样看不到安全桌面", "Session/WindowStation 隔离");
        if (f.targetSessionId == 0 && f.callerSessionId != 0) return os("OS_SESSION0_ISOLATION", "目标在 Session 0 服务会话",
                "需要专门服务架构/会话代理（并重新做权限审批），普通 C++ 进程换壳无效", "Session 0 隔离");
        if (f.rdpDisconnected) return os("OS_RDP_SESSION_DISCONNECTED", "RDP 会话已断开/无交互桌面",
                "保持 RDP 会话唤醒/重连策略或人工接管；普通 C++ 进程拿不到断开会话的输入桌面", "RDP 会话桌面状态");
        if (f.targetIntegrityRid > f.callerIntegrityRid)
            return os("OS_UIPI_CROSS_INTEGRITY", "调用方完整性等级低于目标（UIPI 拦截跨级窗口消息/注入）",
                    "同完整性目标才进首批范围；跨级须提升宿主权限或由同等级受控代理执行并审批，绝不静默换 C++ 绕过",
                    "UiaBridge / Win32Gui 同进程同 IL；WindowTool 明确拒绝策略边界");

        if (f.hung) return win("TARGET_PROCESS_HUNG", "目标进程假死（IsHungAppWindow=true）",
                "UiaBridge 已在调桥前快速拒绝假死窗；C++ 桥同样不能从不响应进程取得有效 UIA 回执", "UiaBridge.java:164 IsHungAppWindow 预检");
        if (f.minimized) return win("WINDOW_MINIMIZED_BACKGROUND_LIMIT", "窗口最小化",
                "遵循 Minion 后台静默白名单：最小化拒绝自动还原写动作；C++ 不自动恢复桌面视图", "ActionSettler.java:36 后台健康检查含 !isIconic；CLAUDE 规约 21");
        if (f.occluded && f.coordinateFallbackUsed)
            return new Assessment("OCCLUSION_COORDINATE_FALLBACK", BRIDGE_CAPABILITY, true, false,
                    "优先走 UIA Pattern 后台通道而非坐标点击；C++ 坐标点击同样会被遮挡窗挡住",
                    "WindowTool 后台白名单只允许 ui_invoke/ui_set_value 等 Pattern 动作");
        if (f.customDrawnWithoutUia || f.uiaPatternMissing)
            return new Assessment("CONTROL_NO_UIA_PATTERN", WINDOW_OR_CONTROL, false, false,
                    "自绘控件缺 UIA provider/Pattern：换 C++ UIA 同样拿不到该 Pattern；只能在审批后显式评估 Win32/坐标受控路径",
                    "WindowTool 检查 Pattern 缺失即拒绝，不盲目回退 clickControl");
        if (f.dpiScaleMismatch)
            return new Assessment("DPI_COORDINATE_SCALE_MISMATCH", BRIDGE_CAPABILITY, true, false,
                    "修正 DPI 感知声明与物理/逻辑像素换算即可，属 JNA 桥配置/坐标映射改进而非必须 C++ 重写",
                    "CLAUDE 规约 19：窗口矩形逻辑像素与截图物理像素差异已有记录");
        if (f.foregroundLocked)
            return new Assessment("OS_FOREGROUND_LOCK", WINDOW_OR_CONTROL, false, false,
                    "Windows 前台锁（SetForegroundWindow 限制）对 C++ 同样生效；已有 ActivateStatus.FOREGROUND_LOCKED 分类",
                    "Win32Gui.ActivateStatus FOREGROUND_LOCKED（CLAUDE 规约 20）");
        if (f.bridgeSerializationFieldMissing)
            return new Assessment("BRIDGE_FIELD_OR_SCRIPT_GAP", BRIDGE_CAPABILITY, true, false,
                    "优先补 UiaBridge 脚本字段/Pattern 封装（既有路线如 RangeValue/ScrollPattern 增量）；确证为协议瓶颈再评估原生桥",
                    "UiaBridge.java:28 DEFAULT_TIMEOUT_MS=30000；UiaDaemon 单行协议");
        if (f.bridgeRoundTripTimedOut)
            return new Assessment("BRIDGE_ROUNDTRIP_TIMEOUT", BRIDGE_CAPABILITY, false, false,
                    "超时已明确标「动作结果未知，不自动重发」；C++ 可降低进程内通信开销但不能消除目标应用慢响应；先按目标假死/慢响应分层",
                    "UiaDaemon.java:91 超时即终止并标结果未知");
        return new Assessment("NO_FAILURE_OR_WITHIN_BRIDGE_SCOPE", BRIDGE_CAPABILITY, true, false,
                "同权限常规台保持 JNA/UIA 常驻桥路线", "UiaBridge + UiaDaemon 常驻桥");
    }

    private static Assessment os(String code, String what, String action, String evidence) {
        return new Assessment(code, OS_SESSION_PERMISSION, false, true, what + "：" + action, evidence);
    }

    private static Assessment win(String code, String what, String action, String evidence) {
        return new Assessment(code, WINDOW_OR_CONTROL, false, false, what + "：" + action, evidence);
    }
}
