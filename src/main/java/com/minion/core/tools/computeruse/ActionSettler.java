package com.minion.core.tools.computeruse;

import java.awt.Rectangle;
import java.awt.Robot;
import java.awt.image.BufferedImage;

/** 有界静置检测：窗口和屏幕采样连续稳定才通过，超时和采样失败都不冒充完成。 */
final class ActionSettler {
    interface Probe { String sample() throws Exception; }
    interface WindowHealth { boolean healthy(long hwnd); }
    private final Probe probe;
    private final long stableMs, pollMs;

    ActionSettler(Probe probe) { this(probe, 160, 50); }
    ActionSettler(Probe probe, long stableMs, long pollMs) {
        this.probe = probe; this.stableMs = Math.max(0, stableMs); this.pollMs = Math.max(1, pollMs);
    }

    static ActionSettler desktop() { return new ActionSettler(new DesktopProbe()); }

    /** 后台静默步骤的静置：只确认目标窗口有效、未假死、未最小化，连续稳定一小段即通过；不截前台屏。 */
    static ActionSettler background(final long hwnd, final WindowHealth health) {
        final WindowHealth check = health == null ? defaultWindowHealth() : health;
        return new ActionSettler(new Probe() {
            @Override public String sample() {
                return hwnd > 0 && check.healthy(hwnd) ? "healthy" : null;
            }
        }, 120, 40);
    }

    static ActionSettler background(long hwnd) { return background(hwnd, defaultWindowHealth()); }

    private static WindowHealth defaultWindowHealth() {
        return new WindowHealth() {
            @Override public boolean healthy(long hwnd) {
                if (hwnd <= 0) return false;
                com.sun.jna.Pointer handle = new com.sun.jna.Pointer(hwnd);
                return Win32Gui.isWindow(handle) && !Win32Gui.isHung(handle) && !Win32Gui.isIconic(handle);
            }
        };
    }

    /** 前台静置采样矩形内缩 4px（宽高 > 16）：避免高频采样到桌面操控边框本身造成反复闪动。 */
    static Rectangle samplingArea(Rectangle area) {
        if (area != null && area.width > 16 && area.height > 16)
            return new Rectangle(area.x + 4, area.y + 4, area.width - 8, area.height - 8);
        return area;
    }

    boolean settle(long timeoutMs) {
        if (probe == null) return false;
        long deadline = System.nanoTime() + Math.max(1, Math.min(timeoutMs, 10000)) * 1000000L;
        String previous = null;
        long stableSince = 0;
        try {
            while (System.nanoTime() < deadline) {
                String current = probe.sample();
                long now = System.nanoTime();
                if (current != null && current.equals(previous)) {
                    if (stableSince == 0) stableSince = now;
                    if ((now - stableSince) / 1000000L >= stableMs) return true;
                } else {
                    previous = current; stableSince = current == null ? 0 : now;
                }
                long leftMs = Math.max(1, (deadline - now) / 1000000L);
                Thread.sleep(Math.min(pollMs, leftMs));
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (Exception unavailable) { }
        return false;
    }

    private static final class DesktopProbe implements Probe {
        private Robot robot;
        @Override public String sample() throws Exception {
            if (robot == null) robot = new Robot();
            Win32Gui.WindowInfo foreground = Win32Gui.foregroundWindow();
            Rectangle area = foreground == null ? ScreenArea.bounds(false) : new Rectangle(foreground.x, foreground.y, foreground.w, foreground.h);
            area = samplingArea(area);
            BufferedImage image = robot.createScreenCapture(area);
            long hash = 1125899906842597L;
            int stepX = Math.max(1, image.getWidth() / 48), stepY = Math.max(1, image.getHeight() / 32);
            for (int y = 0; y < image.getHeight(); y += stepY)
                for (int x = 0; x < image.getWidth(); x += stepX) hash = 31 * hash + image.getRGB(x, y);
            return Win32Gui.foregroundFingerprint() + '|' + area + '|' + hash;
        }
    }
}
