package com.minion.core.tools.computeruse;

import java.awt.Rectangle;

/**
 * 桌面操控边框的纯几何计算：4 条 4px 细边 + 顶部居中标签条。
 * 普通窗口向外扩 4px 包裹（与客户区零重叠）；最大化 / 全屏（窗口覆盖整个屏幕）向内钳制到屏幕边界；
 * 支持多屏负坐标；极小窗口与最小化（-32000）返回空布局隐藏。不碰任何窗口 / 图形系统。
 */
final class DesktopOverlayGeometry {
    private DesktopOverlayGeometry() { }

    static final int BORDER = 4;
    /** 小于这个尺寸（宽或高）的窗口不画边框，避免极小 / 最小化的窗口只剩一个框 */
    static final int MIN_SIZE = 16;
    static final int LABEL_WIDTH = 300;
    static final int LABEL_HEIGHT = 22;
    static final int MINIMIZED_COORD = -30000;

    static final class Layout {
        final boolean visible;
        final boolean fullscreen;
        final Rectangle top, bottom, left, right, label;

        Layout(boolean visible, boolean fullscreen, Rectangle top, Rectangle bottom, Rectangle left, Rectangle right,
               Rectangle label) {
            this.visible = visible;
            this.fullscreen = fullscreen;
            this.top = top; this.bottom = bottom; this.left = left; this.right = right; this.label = label;
        }

        Rectangle[] windows() {
            return new Rectangle[] {top, bottom, left, right, label};
        }
    }

    private static final Layout NONE = new Layout(false, false, null, null, null, null, null);

    static Layout none() { return NONE; }

    /**
     * @param target 目标窗口的逻辑坐标矩形（GetWindowRect；多屏可能为负）
     * @param screen 目标所在屏幕 / 虚拟屏幕的逻辑坐标矩形（可能为负、宽高 > 0）；null 表示不做屏幕钳制
     */
    static Layout compute(Rectangle target, Rectangle screen) {
        if (target == null) return none();
        if (target.width < MIN_SIZE || target.height < MIN_SIZE) return none();
        if (target.x <= MINIMIZED_COORD || target.y <= MINIMIZED_COORD) return none();
        Rectangle s = screen == null || screen.width <= 0 || screen.height <= 0 ? null : new Rectangle(screen);
        long tx2 = (long) target.x + target.width, ty2 = (long) target.y + target.height;
        boolean full = s != null && target.x <= s.x && target.y <= s.y
                && tx2 >= (long) s.x + s.width && ty2 >= (long) s.y + s.height;
        Rectangle top, bottom, left, right;
        if (full) {
            // 最大化 / 全屏：向内钳制到屏幕边界，避免外扩部分被屏幕裁掉或越界
            top = new Rectangle(s.x, s.y, s.width, BORDER);
            bottom = new Rectangle(s.x, s.y + s.height - BORDER, s.width, BORDER);
            left = new Rectangle(s.x, s.y, BORDER, s.height);
            right = new Rectangle(s.x + s.width - BORDER, s.y, BORDER, s.height);
        } else {
            int x = target.x - BORDER, y = target.y - BORDER;
            int w = target.width + BORDER * 2, h = target.height + BORDER * 2;
            top = new Rectangle(x, y, w, BORDER);
            bottom = new Rectangle(x, y + h - BORDER, w, BORDER);
            left = new Rectangle(x, y + BORDER, BORDER, h - BORDER * 2);
            right = new Rectangle(x + w - BORDER, y + BORDER, BORDER, h - BORDER * 2);
            if (s != null) {
                top = clamp(top, s); bottom = clamp(bottom, s);
                left = clamp(left, s); right = clamp(right, s);
            }
        }
        Rectangle anchor = full ? s : target;
        int lw = Math.min(LABEL_WIDTH, Math.max(MIN_SIZE, anchor.width + (full ? 0 : BORDER * 2)));
        int lx = anchor.x + (anchor.width - lw) / 2;
        int ly = top.y - LABEL_HEIGHT;
        if (s != null) {
            if (lw > s.width) lw = s.width;
            if (lx < s.x) lx = s.x;
            if (lx + lw > s.x + s.width) lx = s.x + s.width - lw;
            if (ly < s.y) ly = full ? s.y : top.y;   // 窗口贴着屏幕顶部：标签条放到顶边内侧
            if (ly < s.y) ly = s.y;
            if (ly + LABEL_HEIGHT > s.y + s.height) ly = Math.max(s.y, s.y + s.height - LABEL_HEIGHT);
        }
        Rectangle label = new Rectangle(lx, ly, lw, LABEL_HEIGHT);
        if (empty(top) && empty(bottom) && empty(left) && empty(right)) return none();
        return new Layout(true, full, top, bottom, left, right, label);
    }

    private static Rectangle clamp(Rectangle r, Rectangle bounds) {
        Rectangle out = r.intersection(bounds);
        return out.width <= 0 || out.height <= 0 ? new Rectangle(r.x, r.y, 0, 0) : out;
    }

    private static boolean empty(Rectangle r) {
        return r == null || r.width <= 0 || r.height <= 0;
    }
}
