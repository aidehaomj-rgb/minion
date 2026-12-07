package com.minion.core.tools.computeruse;

/** 物理像素 ↔ 本进程逻辑像素的换算（W12）。纯函数，不碰 Win32：
 *  Win32Gui.screenScale() 取到的系数在这里变成具体的点和矩形；100% / 125% / 150% 的差别只在系数上。 */
final class DpiMapper {
    private DpiMapper() { }

    /** 同一个窗口的两份宽度能否对上。 */
    enum Calibration { CONSISTENT, CONTRADICTED, UNKNOWN }

    /** 物理宽 / 逻辑宽。任一为 0，或比值不在 1.0–8 之间（物理像素不可能比逻辑像素少），都按 1.0（不缩放）。 */
    static double scaleOf(int physicalWidth, int logicalWidth) {
        if (physicalWidth <= 0 || logicalWidth <= 0) return 1.0;
        return safe(physicalWidth / (double) logicalWidth);
    }

    static double safe(double scale) {
        return scale >= 1.0 && scale <= 8 ? scale : 1.0;
    }

    /** 一个点：物理 → 逻辑。 */
    static int toLogical(int physical, double scale) {
        return (int) Math.round(physical / safe(scale));
    }

    /** 一个矩形：四条边各自取整再相减。宽高不会是负数，相邻的两个控件换算后仍然首尾相接。 */
    static int[] rectToLogical(int x, int y, int w, int h, double scale) {
        double s = safe(scale);
        int left = (int) Math.round(x / s), top = (int) Math.round(y / s);
        int right = (int) Math.round((x + (long) w) / s), bottom = (int) Math.round((y + (long) h) / s);
        return new int[] {left, top, Math.max(0, right - left), Math.max(0, bottom - top)};
    }

    /** 两个系数是不是在说同一套坐标系：允许取整带来的 2% 误差。 */
    static boolean consistent(double a, double b) {
        return Math.abs(a - b) <= 0.02 * Math.max(1.0, Math.max(a, b));
    }

    /** 用同一个窗口交叉校验换算是否可信：UIA 给的宽度是物理像素，本进程 GetWindowRect 给的是逻辑像素，
     *  两者之比应当等于 screenScale()。窗口最小化或太小时没法比，交给调用方决定是否放行。 */
    static Calibration calibration(int uiaWidth, int jvmWidth, double scale) {
        if (uiaWidth < 50 || jvmWidth < 50) return Calibration.UNKNOWN;
        return consistent(uiaWidth / (double) jvmWidth, scale) ? Calibration.CONSISTENT : Calibration.CONTRADICTED;
    }
}
