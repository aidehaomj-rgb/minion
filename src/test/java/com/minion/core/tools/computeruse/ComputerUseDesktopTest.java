package com.minion.core.tools.computeruse;

import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/** 路线图 T20 / 三批 C1、C3：OCR 词框解析与坐标、临时 PNG 即用即删、窗口动作的高危分类、多屏默认关与钳制。不碰真实桌面与 tesseract。 */
public class ComputerUseDesktopTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String TSV = "level\tpage_num\tblock_num\tpar_num\tline_num\tword_num\tleft\ttop\twidth\theight\tconf\ttext\n"
            + "5\t1\t1\t1\t1\t1\t100\t50\t40\t20\t95.5\t登录\n"
            + "5\t1\t1\t1\t1\t2\t140\t50\t40\t20\t93.0\t按钮\n"
            + "5\t1\t1\t1\t1\t3\t400\t50\t30\t20\t90.0\tOK\n"
            + "4\t1\t1\t1\t2\t1\t0\t200\t100\t20\t-1\t\n"
            + "5\t1\t1\t1\t2\t1\t100\t200\t60\t20\t88.0\t用户名\n"
            + "5\t1\t1\t1\t2\t2\t200\t200\t50\t20\t-1\t\n"
            + "5\t1\t2\t1\t1\t1\tseven\t900\t10\t10\t50.0\t坏行\n"
            + "garbage\n";

    @Test public void parsesWordBoxesAndGroupsThemIntoLinesWithCenters() {
        List<OcrBoxes.Word> words = OcrBoxes.parse(TSV);
        assertEquals("只取 level=5 且文字非空的行；坏行跳过", 4, words.size());
        List<OcrBoxes.Line> lines = OcrBoxes.lines(words);
        assertEquals("同一 block/par/line 聚成一行", 2, lines.size());
        OcrBoxes.Line first = lines.get(0);
        assertEquals("紧挨着的中文之间不留空格，间距大的词之间补空格", "登录按钮 OK", first.text);
        assertEquals(100, first.left);
        assertEquals(50, first.top);
        assertEquals(330, first.width);
        assertEquals(265, first.cx);
        assertEquals(60, first.cy);
        assertEquals("用户名", lines.get(1).text);
        assertTrue("没有表头的输出不崩", OcrBoxes.parse("whatever").isEmpty());
        assertTrue(OcrBoxes.parse(null).isEmpty());
    }

    @Test public void cjkWordsWithoutAGapAreJoinedAndLatinWordsGetSpaces() {
        String tsv = "level\tpage_num\tblock_num\tpar_num\tline_num\tword_num\tleft\ttop\twidth\theight\tconf\ttext\n"
                + "5\t1\t1\t1\t1\t1\t10\t10\t20\t20\t90\t用\n"
                + "5\t1\t1\t1\t1\t2\t30\t10\t20\t20\t90\t户\n"
                + "5\t1\t1\t1\t1\t3\t50\t10\t20\t20\t90\t名\n"
                + "5\t1\t1\t1\t1\t4\t200\t10\t40\t20\t90\tUser\n"
                + "5\t1\t1\t1\t1\t5\t250\t10\t40\t20\t90\tName\n";
        assertEquals("用户名 User Name", OcrBoxes.lines(OcrBoxes.parse(tsv)).get(0).text);
    }

    @Test public void renderedLinesCarryBothScreenAndScreenshotCoordinates() {
        List<OcrBoxes.Line> lines = OcrBoxes.lines(OcrBoxes.parse(TSV));
        String text = OcrBoxes.render(lines, 1920, 0, 2.0, 1.25);
        assertTrue(text, text.startsWith("OCR 识别到 2 行文字"));
        assertTrue("屏幕坐标 = 区域原点 + 原图像素坐标", text.contains("屏幕=2185,60"));
        assertTrue("截图坐标 = 原图像素坐标 / scale", text.contains("截图=133,30"));
        assertTrue(text.contains("dpiScale=1.25") && text.contains("「登录按钮 OK」") && text.contains("框=100,50 330x20"));
    }

    @Test public void theTemporaryPngIsDeletedOnBothPaths() throws Exception {
        ScreenTool tool = new ScreenTool(new ComputerUseConfig(), "tesseract", "chi_sim+eng", tmp.getRoot().toPath());
        BufferedImage image = new BufferedImage(30, 20, BufferedImage.TYPE_INT_RGB);
        final AtomicReference<Path> seen = new AtomicReference<Path>();
        ToolResult ok = tool.withTempPng(image, png -> {
            seen.set(png);
            try { return ToolResult.success(Files.size(png) > 0 ? "png" : "empty"); }
            catch (java.io.IOException e) { return ToolResult.error(e.toString()); }
        });
        assertEquals("png", ok.output);
        assertTrue("临时 PNG 放在指定目录", seen.get().startsWith(tmp.getRoot().toPath()));
        assertEquals("正常路径用完即删", 0, Files.list(tmp.getRoot().toPath()).count());
        final AtomicReference<Path> failing = new AtomicReference<Path>();
        try {
            tool.withTempPng(image, png -> { failing.set(png); throw new IllegalStateException("ocr crashed"); });
            fail("step 抛的异常要原样冒出来");
        } catch (IllegalStateException expected) {
            assertEquals("ocr crashed", expected.getMessage());
        }
        assertFalse("异常路径也删", Files.exists(failing.get()));
    }

    @Test public void windowActionsAreClassifiedAndValidated() {
        WindowTool tool = new WindowTool();
        for (String risky : new String[] {"close", "move", "resize", "alwaysOnTop"})
            assertTrue(risky, tool.isHighRisk(args(risky, null)));
        for (String safe : new String[] {"list", "activate", "maximize", "restore", "minimize"})
            assertFalse(safe, tool.isHighRisk(args(safe, null)));
        assertTrue(tool.execute(args("minimize", null)).output.contains("title"));
        assertTrue(tool.execute(args("teleport", "记事本")).output.contains("list/activate/maximize/restore/minimize/move/resize/alwaysOnTop/close"));
        assertTrue("list 不需要 title", tool.execute(args("list", null)).ok);
        JsonObject resize = args("resize", "绝不存在的窗口标题-" + System.nanoTime());
        resize.addProperty("w", 10);
        assertTrue("找不到窗口时报可操作的错", tool.execute(resize).output.contains("未找到标题包含"));
    }

    @Test public void multiMonitorIsOffByDefaultAndThePrimaryClampIsUnchanged() {
        ComputerUseConfig config = new ComputerUseConfig();
        assertFalse(config.multiMonitorEnabled);
        ComputerUseConfig round = new com.google.gson.Gson().fromJson("{\"maxScreenshotEdge\":1000}", ComputerUseConfig.class);
        assertFalse("旧 tools.json 没有这个字段：反序列化后仍是关", round.multiMonitorEnabled);
        assertEquals("多屏关：就是主屏", new Rectangle(java.awt.Toolkit.getDefaultToolkit().getScreenSize()), ScreenArea.bounds(false));
        Rectangle virtualScreen = new Rectangle(-1920, -1080, 1920 + 1920, 1080 + 1080);   // 左边一块、上边一块的副屏
        int[] virtual = ScreenArea.clamp(1000, -40, virtualScreen);
        assertEquals("多屏开：副屏上的负坐标不再被夹到 0", 1000, virtual[0]);
        assertEquals(-40, virtual[1]);
        assertEquals("超出虚拟屏幕右边界仍被夹住", 1919, ScreenArea.clamp(5000, 0, virtualScreen)[0]);
        assertEquals(-1080, ScreenArea.clamp(0, -99999, virtualScreen)[1]);
        int[] primary = ScreenArea.clamp(5000, -40, ScreenArea.bounds(false));
        assertEquals("主屏钳制与改动前一致", 0, primary[1]);
        assertEquals(java.awt.Toolkit.getDefaultToolkit().getScreenSize().width - 1, primary[0]);
    }

    @Test public void ocrIsValidatedBeforeTouchingTheDesktop() {
        ScreenTool tool = new ScreenTool(new ComputerUseConfig());
        JsonObject bad = new JsonObject();
        bad.addProperty("action", "ocr");
        bad.addProperty("psm", 99);
        ToolResult r = tool.execute(bad);
        assertFalse(r.ok);
        assertTrue("psm 超出 3–13 在截图之前就被拒绝", r.output.contains("psm 须为 3 到 13"));
        assertTrue(tool.description().contains("action=ocr") && tool.description().contains("action=screenshot"));
        assertTrue("旧文案锚点保留", tool.execute(args("nope", null)).output.contains("screenshot 或 windows"));
    }

    private static JsonObject args(String action, String title) {
        JsonObject o = new JsonObject();
        o.addProperty("action", action);
        if (title != null) o.addProperty("title", title);
        return o;
    }
}
