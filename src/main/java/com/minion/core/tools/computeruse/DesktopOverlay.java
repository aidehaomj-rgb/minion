package com.minion.core.tools.computeruse;

import java.awt.Rectangle;
import java.io.Closeable;

/**
 * 桌面操控边框提示（P2-2）。实现必须做到零抢焦、不挡键鼠、尽量不被截屏采集，任何异常静默降级为 NOOP。
 * 颜色约定（D6）：前台物理操控琥珀橙 #F59E0B；后台静默操控青蓝 #0EA5E9。
 */
public interface DesktopOverlay {
    /** 降级 / 未启用 / Headless / 非 Windows 时使用的空实现。 */
    DesktopOverlay NOOP = new DesktopOverlay() {
        @Override public void show(long hwnd, Rectangle bounds, boolean background) { }
        @Override public void hide() { }
        @Override public boolean visible() { return false; }
        @Override public boolean background() { return false; }
        @Override public boolean captureExcluded() { return true; }
        @Override public Closeable suspendForCapture() { return NOOP_CLOSE; }
    };
    Closeable NOOP_CLOSE = new Closeable() {
        @Override public void close() { }
    };

    /** 在目标窗口四周显示 4 条 4px 细边 + 顶部居中非抢焦标签条（background=true 用青蓝，前台用琥珀橙）。 */
    void show(long hwnd, Rectangle bounds, boolean background);

    /** 幂等销毁：隐藏并释放窗口句柄、注销内部浮窗登记、停止跟踪。 */
    void hide();

    boolean visible();

    boolean background();

    /** 当前是否已用 WDA_EXCLUDEFROMCAPTURE 从系统截屏中排除（Win7 / 旧 Win10 为 false，绝不回退 WDA_MONITOR）。 */
    boolean captureExcluded();

    /** 截屏前短暂隐藏（仅 captureExcluded=false 时真的 SW_HIDE），关闭返回值时恢复；可嵌套、重复关闭安全。 */
    Closeable suspendForCapture();

    /** 真实实现（Headless / 非 Windows / -Dminion.overlay.disabled=true / 任一异常自动降级 NOOP）。 */
    static DesktopOverlay create() {
        return Win32BorderOverlay.create();
    }
}
