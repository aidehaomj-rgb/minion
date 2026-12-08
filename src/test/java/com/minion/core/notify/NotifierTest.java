package com.minion.core.notify;

import com.minion.core.config.Config;
import org.junit.Rule;
import org.junit.Assume;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;

import static org.junit.Assert.*;

/**
 * v2.4 §10.8 通知通道验收（headless）：Notification hook 先行、channel 路由
 * （tray/sound/disabled）、通知失败不影响主任务（全路径吞异常）。
 * 真实托盘/声音归 Win7 实机 POC 与人工验收批。
 */
public class NotifierTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private Config config(String kv) throws Exception {
        Path dir = tmp.newFolder().toPath();
        Config c = Config.load(dir);
        if (kv != null) {
            String[] pair = kv.split("=", 2);
            c.set(pair[0], pair[1]);
        }
        return c;
    }

    /** disabled：不发送、不抛异常 */
    @Test public void disabledChannelSilent() throws Exception {
        Notifier n = new Notifier(config("notify.channel=disabled"));
        assertEquals("disabled", n.channel());
        n.notify(null, "标题", "内容");   // 无异常即通过（AWT 路径完全跳过）
    }

    /** sound 通道：beep 发送（无音频环境 Toolkit 自吞，不抛异常） */
    @Test public void soundChannelBeeps() throws Exception {
        Notifier n = new Notifier(config("notify.channel=sound"));
        assertEquals("sound", n.channel());
        n.notify(null, "标题", "完成");
    }

    /** 默认 tray：headless 测试环境自动降级为 beep，不抛异常（通知失败不影响主任务） */
    @Test public void trayChannelDegradesSafely() throws Exception {
        Notifier n = new Notifier(null);   // null config → 默认 tray
        assertEquals("tray", n.channel());
        n.notify(null, "标题", "完成");
        n.close();
    }

    @Test public void closeStopsSenderAndIsIdempotent() {
        final int[] sent = {0};
        final int[] closed = {0};
        class CountingSender implements Notifier.Sender, AutoCloseable {
            @Override public boolean send(String title, String message) {
                sent[0]++;
                return true;
            }
            @Override public void close() { closed[0]++; }
        }
        CountingSender sender = new CountingSender();
        Notifier n = new Notifier("tray", sender);
        n.notify(null, "标题", "一次");
        assertEquals(1, sent[0]);
        n.close();
        n.close();
        assertEquals(1, closed[0]);
        n.notify(null, "标题", "退出后不应发送");
        assertEquals(1, sent[0]);
    }

    @Test public void realTrayIconIsRemovedOnClose() {
        Assume.assumeFalse(java.awt.GraphicsEnvironment.isHeadless());
        Assume.assumeTrue(java.awt.SystemTray.isSupported());
        int before = minionTrayIconCount();
        Notifier n = new Notifier(null);
        try {
            n.notify(null, "标题", "托盘清理测试");
            int created = minionTrayIconCount();
            Assume.assumeTrue("当前桌面会话未能创建 AWT 托盘图标", created > before);
            assertEquals(before + 1, created);
            n.close();
            assertEquals(before, minionTrayIconCount());
        } finally {
            n.close();
        }
    }

    private static int minionTrayIconCount() {
        int count = 0;
        for (java.awt.TrayIcon icon : java.awt.SystemTray.getSystemTray().getTrayIcons()) {
            if ("Minion".equals(icon.getToolTip())) count++;
        }
        return count;
    }

    /** Notification hook 先行：hook 收到事件且 message 字段正确（hook 异常也不拦发送） */
    @Test public void notificationHookRunsFirst() throws Exception {
        boolean win = System.getProperty("os.name", "").toLowerCase().contains("win");
        if (!win) { System.out.println("[skip] 非 Windows：hook 内容断言跳过"); return; }
        java.nio.file.Path root = tmp.newFolder().toPath();
        java.nio.file.Path cfg = root.resolve(".minion").resolve("cc-hooks.json");
        java.nio.file.Files.createDirectories(cfg.getParent());
        // hook：把 stdin JSON 原样落盘（收到即证明先行于通道）
        java.nio.file.Path hookOut = root.resolve("hook-received.json");
        String command = "cmd /c findstr . > \"" + hookOut + "\"";
        String json = "{\"hooks\":{\"Notification\":[{\"matcher\":\"\",\"hooks\":[{\"type\":\"command\",\"command\":"
                + new com.google.gson.Gson().toJson(command) + ",\"timeout\":10000}]}]}}";
        java.nio.file.Files.write(cfg, json.getBytes("UTF-8"));
        com.minion.core.hooks.HookSystem hooks = new com.minion.core.hooks.HookSystem(root);
        String hash = com.minion.core.security.TrustedExecutable.sha256Hex(
                java.nio.file.Files.readAllBytes(cfg));
        hooks.approve(hash);
        assertTrue(hooks.enabled());

        Notifier n = new Notifier(config("notify.channel=sound"));
        n.notify(hooks, "标题", "hello-notify");
        long deadline = System.currentTimeMillis() + 8000;
        while (System.currentTimeMillis() < deadline && !java.nio.file.Files.exists(hookOut))
            Thread.sleep(200);
        assertTrue("Notification hook 应先于通道执行（stdin 落盘）", java.nio.file.Files.exists(hookOut));
        String received = new String(java.nio.file.Files.readAllBytes(hookOut), "GBK");
        assertTrue(received.contains("hello-notify"));
        assertTrue(received.contains("Notification"));
    }

    // ==================== W14：点一下通知回到对应的对话 ====================

    /** 点击动作原样交给发送通道；发的时候不执行，用户点了才执行。老调用方（不带点击动作）传下去的是 null */
    @Test public void clickHandlerReachesTheSenderAndRunsOnlyWhenClicked() {
        final java.util.List<Runnable> clicks = new java.util.ArrayList<Runnable>();
        final int[] sent = {0};
        Notifier.Sender clickable = new Notifier.Sender() {
            @Override public boolean send(String title, String message) { throw new AssertionError("带点击动作的发送应走三参数的 send"); }
            @Override public boolean send(String title, String message, Runnable onClick) { sent[0]++; clicks.add(onClick); return true; }
        };
        Notifier n = new Notifier("tray", clickable);
        final int[] ran = {0};
        n.notify(null, "Minion 任务结束", "日报 — 已完成", () -> ran[0]++);
        assertEquals(1, sent[0]);
        assertEquals("发送时不执行点击动作", 0, ran[0]);
        assertNotNull(clicks.get(0));
        clicks.get(0).run();
        assertEquals("点了气泡才执行", 1, ran[0]);
        n.notify(null, "标题", "内容");
        assertEquals("不带点击动作的老调用方：传下去的是 null", 2, clicks.size());
        assertNull(clicks.get(1));
    }

    /** 只实现了两参数 send 的通道（以及声音）：带不带点击动作都照常发送，不出错，也不执行点击 */
    @Test public void aSenderWithoutClickSupportStillSends() {
        final int[] sent = {0};
        Notifier.Sender legacy = (title, message) -> { sent[0]++; return true; };
        Notifier n = new Notifier("tray", legacy);
        n.notify(null, "标题", "内容", () -> { throw new AssertionError("没有可点的东西，不应执行点击"); });
        assertEquals(1, sent[0]);
    }

    /** 通道不可用降级为声音：点击动作不会落到别的通道上去执行，也不抛异常 */
    @Test public void fallingBackToSoundNeverRunsTheClickHandler() {
        Notifier n = new Notifier("tray", (title, message) -> false);   // 托盘建不起来
        n.notify(null, "标题", "内容", () -> { throw new AssertionError("声音通道没有可点的东西"); });
        Notifier sound = new Notifier("sound", (title, message) -> { throw new AssertionError("声音通道不走注入的发送器"); });
        sound.notify(null, "标题", "内容", () -> { throw new AssertionError("声音通道没有可点的东西"); });
    }
}
