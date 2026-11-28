package com.minion.core.tools.computeruse;

import java.awt.Rectangle;

/** 截图与鼠标钳制用的屏幕范围（路线图 T20 / 三批 C3）。multiMonitor=false 时就是主屏——与改动前逐字相同；
 *  开启后用虚拟屏幕（多显示器的外接矩形，副屏可以有负的坐标原点），取不到退回主屏。 */
final class ScreenArea {
    private ScreenArea() { }

    static Rectangle bounds(boolean multiMonitor) {
        Rectangle primary = new Rectangle(java.awt.Toolkit.getDefaultToolkit().getScreenSize());
        if (!multiMonitor) return primary;
        int[] virtual = Win32Gui.virtualScreen();
        return virtual == null ? primary : new Rectangle(virtual[0], virtual[1], virtual[2], virtual[3]);
    }

    /** 把一个点夹进 bounds（主屏时等价于原来的 [0, width-1] / [0, height-1] 钳制）。 */
    static int[] clamp(int x, int y, Rectangle bounds) {
        return new int[] {
                Math.max(bounds.x, Math.min(x, bounds.x + bounds.width - 1)),
                Math.max(bounds.y, Math.min(y, bounds.y + bounds.height - 1))};
    }
}
