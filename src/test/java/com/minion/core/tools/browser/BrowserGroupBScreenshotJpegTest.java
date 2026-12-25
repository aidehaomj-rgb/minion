package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Random;

import javax.imageio.ImageIO;

import static org.junit.Assert.*;

/**
 * 2026-12-25 对标优化 B 组 P1-5：截图可以存成 JPEG（format=jpeg，quality 1–100，默认 80）；默认还是 PNG；
 * path 以 .png 结尾、或者显式 format=png，一律 PNG；browser.screenshotJpegDefault 只在没有冲突时才让默认变成 JPEG。
 * 给模型看的那张图不受影响。另外守住：浏览器动作的回执不带图。不连 Chrome：截图数据是测试喂的。
 */
public class BrowserGroupBScreenshotJpegTest {
    private static final String PNG_1PX = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=";

    /** 走直连页面端点的老路径：只答截图，别的命令都回空 */
    private static class FakeLauncher extends ChromeLauncher {
        FakeLauncher() { super("", 1, Paths.get("."), false, 100); }
        @Override public String browserEndpoint() { return null; }
        @Override public String pageEndpoint() { return "ws://127.0.0.1:1/devtools/page/1"; }
    }

    /** 模拟 CDP 客户端：记下命令；Page.captureScreenshot 回喂给它的那张图 */
    private static class ShotCdp extends CdpClient {
        final List<String> commands = new ArrayList<String>();
        boolean connected;
        String screenshotData;
        ShotCdp() { super(100, 100); }
        @Override public void connect(String wsUrl) { connected = true; }
        @Override public boolean isConnected() { return connected; }
        @Override public JsonObject command(String method, JsonObject params) {
            commands.add(method);
            if ("Page.captureScreenshot".equals(method) && screenshotData != null) {
                JsonObject r = new JsonObject();
                r.addProperty("data", screenshotData);
                return r;
            }
            return new JsonObject();
        }
    }

    /** 把交给内核的截图参数记下来（看工具有没有把 format / quality 递下去） */
    private static class RecordingSession extends BrowserSession {
        volatile JsonObject shotArgs;
        RecordingSession(CdpClient client) { super(new FakeLauncher(), client); }
        @Override public synchronized BrowserVisual.Capture visualScreenshot(String absPath, boolean fullPage, JsonObject args) throws IOException {
            shotArgs = args.deepCopy();
            return super.visualScreenshot(absPath, fullPage, args);
        }
    }

    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private Path workspaceDir;
    private ShotCdp cdp;
    private BrowserSession session;
    private BrowserManager manager;

    @Before public void setUp() throws Exception {
        workspaceDir = tmp.newFolder("ws").toPath();
        cdp = new ShotCdp();
        cdp.screenshotData = PNG_1PX;
        session = new BrowserSession(new FakeLauncher(), cdp);
        manager = BrowserManager.ofSession(session);
    }

    private BrowserScreenshotTool tool() { return new BrowserScreenshotTool(manager, new Workspace(workspaceDir.toString()), null); }

    private ToolResult shoot(String path, JsonObject extra) {
        JsonObject args = extra == null ? new JsonObject() : extra.deepCopy();
        args.addProperty("path", path);
        return tool().execute(args);
    }

    private static JsonObject json(Object... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) {
            Object value = pairs[i + 1];
            if (value instanceof com.google.gson.JsonElement) o.add(String.valueOf(pairs[i]), (com.google.gson.JsonElement) value);
            else if (value instanceof Number) o.addProperty(String.valueOf(pairs[i]), (Number) value);
            else o.addProperty(String.valueOf(pairs[i]), String.valueOf(value));
        }
        return o;
    }

    private static void assertPng(Path file) throws IOException {
        byte[] bytes = Files.readAllBytes(file);
        assertArrayEquals(java.util.Base64.getDecoder().decode(PNG_1PX), bytes);
    }

    private static void assertJpeg(Path file, int width, int height) throws IOException {
        byte[] bytes = Files.readAllBytes(file);
        assertEquals("JPEG 文件头", 0xFF, bytes[0] & 0xFF);
        assertEquals(0xD8, bytes[1] & 0xFF);
        assertEquals(0xFF, bytes[2] & 0xFF);
        BufferedImage image = ImageIO.read(new java.io.ByteArrayInputStream(bytes));
        assertNotNull("是能解码的 JPEG", image);
        assertEquals(width, image.getWidth());
        assertEquals(height, image.getHeight());
    }

    /** 不带 format：还是 PNG（2.4.40 的行为） */
    @Test public void byDefaultTheFileIsStillPng() throws Exception {
        ToolResult out = shoot("shot.png", null);
        assertTrue(out.output, out.ok);
        assertPng(workspaceDir.resolve("shot.png"));
        assertFalse(out.output, out.output.contains("JPEG"));
        assertEquals("给模型的那张图照旧有", 1, out.images.size());
        assertEquals("只截了一次", 1, count(cdp.commands, "Page.captureScreenshot"));
    }

    /** format=jpeg：文件是 JPEG，说明里写明 */
    @Test public void formatJpegSavesAJpegAndSaysSo() throws Exception {
        ToolResult out = shoot("shot.jpg", json("format", "jpeg"));
        assertTrue(out.output, out.ok);
        assertJpeg(workspaceDir.resolve("shot.jpg"), 1, 1);
        assertTrue(out.output, out.output.contains("已按 JPEG 保存（质量 80）"));
        assertEquals("给模型看的那张图不受影响", 1, out.images.size());
        try (java.util.stream.Stream<Path> left = Files.list(workspaceDir)) { assertEquals("目录里没留临时文件", 1, left.count()); }
    }

    /** path 以 .png 结尾，或者显式 format=png：一律 PNG */
    @Test public void aPngPathOrAnExplicitPngWins() throws Exception {
        assertTrue(shoot("shot.png", json("format", "jpeg")).ok);
        assertPng(workspaceDir.resolve("shot.png"));
        assertTrue(shoot("upper.PNG", json("format", "jpeg")).ok);
        assertPng(workspaceDir.resolve("upper.PNG"));
        assertTrue(shoot("explicit.jpg", json("format", "png")).ok);
        assertPng(workspaceDir.resolve("explicit.jpg"));
        assertTrue(shoot("noext", json("format", "PNG")).ok);
        assertPng(workspaceDir.resolve("noext"));
    }

    /** browser.screenshotJpegDefault=true：没传 format、而且 path 不是 .png 结尾，才是 JPEG */
    @Test public void theDefaultFormatSwitchOnlyAppliesWhenNothingConflicts() throws Exception {
        manager.config().screenshotJpegDefault = true;
        assertTrue(shoot("default.jpg", null).ok);
        assertJpeg(workspaceDir.resolve("default.jpg"), 1, 1);
        assertTrue(shoot("default.png", null).ok);
        assertPng(workspaceDir.resolve("default.png"));
        assertTrue(shoot("explicit.png", json("format", "jpeg")).ok);
        assertPng(workspaceDir.resolve("explicit.png"));   // path 以 .png 结尾：冲突时按 path，存 PNG
        assertTrue(shoot("explicit.jpg", json("format", "jpeg", "quality", 60)).ok);
        assertJpeg(workspaceDir.resolve("explicit.jpg"), 1, 1);   // 显式 format=jpeg 照样是 JPEG，说明里带着质量
        manager.config().screenshotJpegDefault = false;
        assertTrue(shoot("back.jpg", null).ok);
        assertPng(workspaceDir.resolve("back.jpg"));
    }

    /** quality 真的起作用：同一张图，质量 5 的文件比质量 95 的小 */
    @Test public void qualityIsHonoured() throws Exception {
        cdp.screenshotData = noisyPng();
        assertTrue(shoot("q5.jpg", json("format", "jpeg", "quality", 5)).ok);
        assertTrue(shoot("q95.jpg", json("format", "jpeg", "quality", 95)).ok);
        assertJpeg(workspaceDir.resolve("q5.jpg"), 96, 96);
        assertJpeg(workspaceDir.resolve("q95.jpg"), 96, 96);
        assertTrue("质量 5 的文件更小", Files.size(workspaceDir.resolve("q5.jpg")) < Files.size(workspaceDir.resolve("q95.jpg")));
        assertTrue(shoot("q35.jpg", json("format", "jpeg", "quality", 35)).output.contains("已按 JPEG 保存（质量 35）"));
    }

    /** format 不是 png / jpeg、quality 不是 1–100 的整数、参数是数组 / 对象：截图之前就拒绝，不落文件 */
    @Test public void aBadFormatOrQualityIsRefusedBeforeAnyScreenshot() throws Exception {
        Object[][] bad = {{"format", "gif"}, {"format", "jpgx"}, {"quality", 0}, {"quality", 101}, {"quality", -1},
                {"quality", "abc"}, {"quality", 12.5}, {"quality", json2("[80]")}, {"format", json2("[\"jpeg\"]")}};
        for (Object[] one : bad) {
            cdp.commands.clear();
            ToolResult out = shoot("bad.jpg", json(one[0], one[1]));
            assertFalse(one[0] + "=" + one[1], out.ok);
            assertTrue("明确未执行", out.noSideEffect);
            assertEquals("没有发截图命令: " + one[0], 0, count(cdp.commands, "Page.captureScreenshot"));
            assertFalse("没有落文件", Files.exists(workspaceDir.resolve("bad.jpg")));
        }
    }

    /** 工具把 format / quality 递给内核（它认这两个键就直接出 JPEG；基线内核只出 PNG，落盘后由工具转）；默认 PNG 时不多递 */
    @Test public void theKernelIsHandedTheFormatAndQuality() throws Exception {
        RecordingSession recording = new RecordingSession(cdp);
        BrowserScreenshotTool tool = new BrowserScreenshotTool(BrowserManager.ofSession(recording), new Workspace(workspaceDir.toString()), null);
        assertTrue(tool.execute(json("path", "a.jpg", "format", "jpeg")).ok);
        assertEquals("jpeg", recording.shotArgs.get("format").getAsString());
        assertEquals(80, recording.shotArgs.get("quality").getAsInt());
        assertTrue(tool.execute(json("path", "b.jpg", "format", "jpeg", "quality", 35)).ok);
        assertEquals(35, recording.shotArgs.get("quality").getAsInt());
        assertTrue(tool.execute(json("path", "c.png")).ok);
        assertFalse("默认 PNG：不递 format", recording.shotArgs.has("format"));
        assertFalse(recording.shotArgs.has("quality"));
        // 内核要是自己就出了 JPEG，工具原样留着，不转第二遍
        cdp.screenshotData = Base64.getEncoder().encodeToString(jpegBytes(8, 8));
        assertTrue(shoot("from-kernel.jpg", json("format", "jpeg")).ok);
        assertJpeg(workspaceDir.resolve("from-kernel.jpg"), 8, 8);
    }

    /** 浏览器动作的回执绝不自动带图（要图只能显式调 BrowserScreenshot） */
    @Test public void browserActionReceiptsNeverCarryImages() {
        BrowserActionTool tool = new BrowserActionTool(manager, new Workspace(workspaceDir.toString()), null, null);
        cdp.commands.clear();
        for (String action : new String[]{"help", "status", "ax_snapshot", "ax_find", "snapshot", "links", "page_text", "wait_text", "tabs", "new_tab",
                "switch_tab", "close_tab", "site_list", "site_get", "site_save", "flow_list", "download_status", "network_idle", "unknown_action"}) {
            JsonObject args = new JsonObject();
            args.addProperty("action", action);
            if ("ax_find".equals(action)) args.addProperty("value", "查询");
            if ("wait_text".equals(action)) { args.addProperty("value", "不出现"); args.addProperty("timeoutMs", 200); }
            if ("site_save".equals(action)) args.add("site", new JsonObject());
            if ("network_idle".equals(action)) args.addProperty("timeoutMs", 300);
            ToolResult out = tool.execute(args);
            assertNotNull(action, out);
            assertNull("BrowserAction(" + action + ") 的回执不带图", out.images);
        }
    }

    private static com.google.gson.JsonElement json2(String text) { return new com.google.gson.JsonParser().parseString(text); }

    private static int count(List<String> list, String method) {
        int n = 0;
        for (String one : list) if (method.equals(one)) n++;
        return n;
    }

    /** 一张 96×96 的噪点图：JPEG 压不下去，质量高低在文件大小上看得出来 */
    private static String noisyPng() throws IOException {
        BufferedImage image = new BufferedImage(96, 96, BufferedImage.TYPE_INT_RGB);
        Random random = new Random(7);
        for (int y = 0; y < 96; y++) for (int x = 0; x < 96; x++) image.setRGB(x, y, random.nextInt(0x1000000));
        return Base64.getEncoder().encodeToString(pngBytes(image));
    }

    private static byte[] pngBytes(BufferedImage image) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        return out.toByteArray();
    }

    private static byte[] jpegBytes(int width, int height) throws IOException {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "jpg", out);
        return out.toByteArray();
    }
}
