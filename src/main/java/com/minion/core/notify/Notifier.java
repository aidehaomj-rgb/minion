package com.minion.core.notify;

import com.minion.core.config.Config;
import com.minion.core.diagnostics.DiagnosticLog;
import com.minion.core.hooks.HookSystem;

/**
 * v2.4 §10.8 通知通道：先执行 Notification hooks（阻断/异常不拦通知本身），再按
 * notify.channel 发送——tray（java.awt.SystemTray，Win7 JDK8 支持；默认）/ sound /
 * disabled。<b>通知失败不得影响主任务</b>：全部路径吞异常（AWT headless/无托盘安全降级）。
 * Sender 可注入（headless 测试）。
 */
public final class Notifier implements AutoCloseable {

    /** 实际发送通道（tray/sound 实现方；返回 false=通道不可用）。 */
    public interface Sender {
        boolean send(String title, String message);
        /** W14：带点击动作的发送。onClick 是用户点了这条通知之后要做的事；通道没有可点的东西（声音）就忽略它 */
        default boolean send(String title, String message, Runnable onClick) { return send(title, message); }
    }

    /** 声音通道：Toolkit.beep（Win7 可用；无音频设备时系统自吞）；没有可点的东西（点击动作按默认实现忽略） */
    static final Sender SOUND = new Sender() {
        @Override public boolean send(String title, String message) {
            java.awt.Toolkit.getDefaultToolkit().beep();
            return true;
        }
    };

    private final String channel;
    private volatile Sender sender; // tray 实现（延迟建 TrayIcon；失败置 null 禁用）
    private final boolean soundAlso;
    private volatile boolean closed;

    public Notifier(Config config) {
        String raw = config == null ? "tray" : config.get("notify.channel", "tray");
        this.channel = raw == null || raw.trim().isEmpty() ? "tray" : raw.trim().toLowerCase();
        this.soundAlso = "tray".equals(channel)
                && Boolean.parseBoolean(config == null ? "false" : config.get("notify.traySound", "false"));
    }

    /** 测试注入：不创建真实托盘。 */
    Notifier(String channel, Sender sender) {
        this.channel = channel == null ? "tray" : channel.trim().toLowerCase();
        this.soundAlso = false;
        this.sender = sender;
    }

    /** 通知入口：hook 先行（可带 payload 字段），再按通道发送 */
    public void notify(HookSystem hooks, String title, String message) {
        notify(hooks, title, message, null);
    }

    /** W14：带点击动作的通知。用户点了气泡就在 JavaFX 线程上执行 onClick（比如打开对应的对话）；通知失败不影响主任务 */
    public void notify(HookSystem hooks, String title, String message, Runnable onClick) {
        if (closed) return;
        try {
            if (hooks != null && hooks.enabled()
                    && hooks.matches(HookSystem.NOTIFICATION, "")) {
                com.google.gson.JsonObject payload = new com.google.gson.JsonObject();
                payload.addProperty("message", message);
                hooks.run(HookSystem.NOTIFICATION, "", payload);   // 阻断=hook 决策，不拦通知
            }
        } catch (Exception hookFailure) {
            DiagnosticLog.warn("notify", "Notification hook 异常（继续发送）: " + hookFailure.getMessage());
        }
        if ("disabled".equals(channel)) return;
        try {
            if ("sound".equals(channel)) {
                SOUND.send(title, message, onClick);
                return;
            }
            Sender current = sender;
            if (current == null && !closed) {
                synchronized (this) {
                    if (!closed && sender == null) sender = buildTraySender();
                    current = sender;
                }
            }
            if (closed) return;
            if (current == null || !current.send(title, message, onClick)) {
                SOUND.send(title, message, onClick);              // 无托盘降级为声音
                return;
            }
            if (soundAlso) SOUND.send(title, message, onClick);
        } catch (Exception failed) {
            DiagnosticLog.warn("notify", "通知发送失败（不影响主任务）: " + failed.getMessage());
        }
    }

    public String channel() { return channel; }

    /** 退出时移除托盘图标并停止继续发送；幂等。 */
    @Override public void close() {
        Sender current;
        synchronized (this) {
            if (closed) return;
            closed = true;
            current = sender;
            sender = null;
        }
        if (current instanceof AutoCloseable) {
            try {
                ((AutoCloseable) current).close();
            } catch (Exception failed) {
                DiagnosticLog.warn("notify", "托盘图标清理失败: " + failed.getMessage());
            }
        }
    }

    /** AWT 托盘发送器：TrayIcon 延迟创建一次；headless/不支持托盘返回 null */
    private static TraySender buildTraySender() {
        if (java.awt.GraphicsEnvironment.isHeadless()) return null;
        if (!java.awt.SystemTray.isSupported()) return null;
        try {
            final java.awt.SystemTray tray = java.awt.SystemTray.getSystemTray();
            // 16x16 纯色占位图标（无资源依赖；气泡消息不受图标内容影响）
            java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(16, 16,
                    java.awt.image.BufferedImage.TYPE_INT_ARGB);
            java.awt.Graphics2D g = img.createGraphics();
            try {
                g.setColor(new java.awt.Color(0x2E, 0x86, 0xDE));
                g.fillRect(0, 0, 16, 16);
            } finally {
                g.dispose();
            }
            final java.awt.TrayIcon icon = new java.awt.TrayIcon(img, "Minion");
            icon.setImageAutoSize(true);
            tray.add(icon);
            return new TraySender(tray, icon);
        } catch (Exception noTray) {
            return null;
        }
    }

    private static final class TraySender implements Sender, AutoCloseable {
        private final java.awt.SystemTray tray;
        private volatile java.awt.TrayIcon icon;
        private volatile boolean closed;
        /** 最近一条通知的点击动作（AWT 事件线程读写） */
        private volatile Runnable pendingClick;

        TraySender(java.awt.SystemTray tray, java.awt.TrayIcon icon) {
            this.tray = tray;
            this.icon = icon;
            // Windows 上点气泡会触发 TrayIcon 的 ActionEvent：把点击转到 JavaFX 线程，交给发通知的人去处理
            icon.addActionListener(event -> {
                Runnable click = pendingClick;
                if (click == null || closed) return;
                try {
                    javafx.application.Platform.runLater(click);
                } catch (RuntimeException noFxToolkit) {          // 没有 JavaFX 界面（无界面模式）：就地执行
                    click.run();
                } catch (Throwable failed) {
                    DiagnosticLog.warn("notify", "通知的点击动作执行失败（不影响主任务）: " + failed.getMessage());
                }
            });
        }

        @Override public boolean send(String title, String message) { return send(title, message, null); }

        @Override public boolean send(String title, String message, Runnable onClick) {
            java.awt.TrayIcon current = icon;
            if (closed || current == null) return false;
            pendingClick = onClick;
            current.displayMessage(title, message, java.awt.TrayIcon.MessageType.INFO);
            return true;
        }

        @Override public void close() {
            java.awt.TrayIcon current;
            synchronized (this) {
                if (closed) return;
                closed = true;
                current = icon;
                icon = null;
            }
            pendingClick = null;
            if (current != null) tray.remove(current);
        }
    }
}
