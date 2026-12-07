package com.minion.core.tools.computeruse;

import com.google.gson.JsonObject;
import com.minion.core.llm.ImagePart;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolArguments;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.data.OcrBridge;

import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.Robot;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

import javax.imageio.ImageIO;

/** 计算机使用·屏幕：全屏/区域截图（附入模型视觉上下文）、可见窗口清单、屏幕 OCR（按文字给出可点击坐标）。
 *  只读工具，无高危确认。坐标规范：返回截图的实际像素尺寸与 scale；
 *  Mouse 操作按截图坐标换算屏幕坐标（scale 见 ScreenTool 输出，Mouse 传同值）。
 *  multiMonitorEnabled=true 时“全屏”是虚拟屏幕（多显示器外接矩形），否则是主屏——与 Mouse 的钳制范围一致。 */
public final class ScreenTool implements Tool {
    private final ComputerUseConfig config;
    private final ComputerUseSession session;
    private final String ocrExe, ocrLanguage;
    /** 临时 PNG 的存放目录（会话临时目录；null = 系统临时目录）。用完立即删除，不做周期清理。 */
    private final Path tempDir;
    /** 三批 C4：最近一次全屏截图基线（软引用 1 张，缩 ≤640 边）；实例随会话注册，会话结束可回收 */
    private volatile java.lang.ref.SoftReference<BufferedImage> lastFullShot;

    public ScreenTool(ComputerUseConfig config) { this(config, "tesseract", "chi_sim+eng", null); }

    public ScreenTool(ComputerUseConfig config, String ocrExe, String ocrLanguage, Path tempDir) {
        this(config, ocrExe, ocrLanguage, tempDir, new ComputerUseSession());
    }

    public ScreenTool(ComputerUseConfig config, String ocrExe, String ocrLanguage, Path tempDir,
            ComputerUseSession session) {
        this.config = config;
        this.session = session;
        this.ocrExe = ocrExe == null || ocrExe.trim().isEmpty() ? "tesseract" : ocrExe.trim();
        this.ocrLanguage = ocrLanguage == null || ocrLanguage.trim().isEmpty() ? "chi_sim+eng" : ocrLanguage.trim();
        this.tempDir = tempDir;
    }

    @Override public String name() { return "Screen"; }

    @Override public String description() {
        return "计算机使用-屏幕（只读）。action=screenshot：全屏或区域截图，图像自动附入你的视觉上下文；"
                + "返回屏幕实际尺寸、截图尺寸、scale 与 observationId。Mouse 点击/拖拽必须传 observationId，自动换算缩放与区域原点。"
                + "action=windows：列出当前可见顶层窗口（标题/PID/位置，按前台到后台排序）。"
                + "action=ocr：对全屏或区域截图做本地文字识别，每行文字给出可直接点击的屏幕坐标（老客户端按钮没有视觉模型也能定位；psm 3–13）。"
                + "action=diff：与上次全屏截图逐像素对比，输出变化占比与区域，验证操作是否生效（需先有一次全屏 screenshot）。"
                + "截图坐标规范：左上角为原点，x 向右 y 向下，单位像素。";
    }

    @Override public JsonObject schema() {
        JsonObject schema = com.minion.core.tools.SchemaGenerator.objectSchema(description(),
                new String[]{"action", "x", "y", "w", "h", "psm"}, new String[]{"action"});
        JsonObject props = schema.getAsJsonObject("properties");
        for (String k : new String[]{"x", "y", "w", "h", "psm"}) props.getAsJsonObject(k).addProperty("type", "integer");
        return schema;
    }

    /** 截图、窗口清单、OCR、diff 都只读：计划回合与意图守卫放行，也不去拿主目录的写锁（W12 以前没声明，被当成写操作拦下）。 */
    @Override public boolean isReadOnly(JsonObject args) { return true; }

    @Override public ToolResult execute(JsonObject args) {
        String action = text(args, "action");
        if ("windows".equals(action)) {
            List<Win32Gui.WindowInfo> windows = Win32Gui.visibleWindows();
            StringBuilder sb = new StringBuilder("可见窗口（前台在前）：\n");
            int i = 1;
            for (Win32Gui.WindowInfo w : windows) {
                if (sb.length() > 6000) { sb.append("…（共 ").append(windows.size()).append(" 个，已截断）"); break; }
                sb.append(i++).append(". ").append(w.title).append(" | pid=").append(w.pid)
                        .append(" | 矩形=").append(w.x).append(',').append(w.y).append(' ').append(w.w).append('x').append(w.h).append('\n');
            }
            return ToolResult.success(sb.toString());
        }
        if ("diff".equals(action)) {
            if (lastFullShot == null || lastFullShot.get() == null) {
                return ToolResult.error("没有上次全屏截图基线：先调用 Screen(action=screenshot) 全屏截图，操作后再用 diff 验证");
            }
            try {
                return diffAgainst(new Robot().createScreenCapture(ScreenArea.bounds(config.multiMonitorEnabled)));
            } catch (Exception e) {
                return ToolResult.error("diff 截图失败: " + e.getClass().getSimpleName() + ": " + e.getMessage()
                        + "（无头/无桌面会话或远程场景不可用）");
            }
        }
        if ("ocr".equals(action)) return ocr(args);
        if (!"screenshot".equals(action)) return ToolResult.error("action 必须是 screenshot 或 windows（亦支持 diff、ocr）");
        try {
            Rectangle region = region(args);
            BufferedImage full = new Robot().createScreenCapture(region);
            Shot shot = shrink(full);
            if (region.equals(ScreenArea.bounds(config.multiMonitorEnabled))) rememberBaseline(shot.image); // C4：仅全屏截图建立/刷新 diff 基线
            ComputerUseSession.Observation observation = session.observe(region, shot.scale);
            String caption = "屏幕截图。屏幕区域=" + region.width + "x" + region.height + "（原点 " + region.x + "," + region.y + "）；"
                    + shot.caption() + " observationId=" + observation.id + "；Mouse 点击/拖拽必须携带此 ID。";
            return ToolResult.image(caption, png(shot.image));
        } catch (Exception e) {
            return ToolResult.error("截图失败: " + e.getClass().getSimpleName() + ": " + e.getMessage()
                    + "（无头/无桌面会话或远程场景不可用）");
        }
    }

    /** 三批 C1（路线图 T20）：全分辨率截图 → 临时 PNG → 本地 tesseract 的 TSV → 按行聚合，给出屏幕坐标与截图像素坐标。
     *  临时 PNG 在 finally 里立即删除（屏幕常含公文、密码）；OCR 文本只进工具输出，不落盘。
     *  DPI：截图、点击、Toolkit 都在本进程的逻辑坐标里，本来就一致；dpiScale（W12 起是真实缩放）只印出来作说明。 */
    private ToolResult ocr(JsonObject args) {
        try {
            int psm = ToolArguments.integer(args, "psm", 3);
            if (psm < 3 || psm > 13) return ToolResult.error("psm 须为 3 到 13（整页版面分析用 3，单行文字用 7）");
            Rectangle region = region(args);
            BufferedImage full = new Robot().createScreenCapture(region);
            Shot shot = shrink(full);
            ToolResult tsv = withTempPng(full, png -> OcrBridge.tsv(ocrExe, ocrLanguage, png, psm));
            ComputerUseSession.Observation observation = session.observe(region, shot.scale);
            StringBuilder caption = new StringBuilder("屏幕 OCR。屏幕区域=").append(region.width).append('x').append(region.height)
                    .append("（原点 ").append(region.x).append(',').append(region.y).append("）；").append(shot.caption())
                    .append(" observationId=").append(observation.id).append("；Mouse 点击/拖拽必须携带此 ID。\n");
            List<OcrBoxes.Line> lines = tsv.ok ? OcrBoxes.lines(OcrBoxes.parse(tsv.output)) : null;
            if (lines == null) caption.append("OCR 不可用（").append(tsv.output).append("）；下面仍是截图，可改用视觉定位。\n");
            else if (lines.isEmpty()) caption.append("OCR 没有识别到文字（可能是图片界面或语言包不匹配）。\n");
            else caption.append(OcrBoxes.render(lines, region.x, region.y, shot.scale, Win32Gui.dpiScale()));
            return ToolResult.image(caption.append("识别结果需对照截图复核后再点击。").toString(), png(shot.image));
        } catch (Exception e) {
            return ToolResult.error("OCR 失败: " + e.getClass().getSimpleName() + ": " + e.getMessage()
                    + "（无头/无桌面会话或远程场景不可用）");
        }
    }

    /** 把一张图写成临时 PNG 交给 step，无论 step 正常返回还是抛异常都立即删除。 */
    ToolResult withTempPng(BufferedImage image, java.util.function.Function<Path, ToolResult> step) throws Exception {
        Path png = Files.createTempFile(tempDir, "minion-screen-ocr-", ".png");
        try {
            ImageIO.write(image, "png", png.toFile());
            return step.apply(png);
        } finally {
            Files.deleteIfExists(png);
        }
    }

    /** 本次的截图区域：缺省为整个“屏幕”（主屏或虚拟屏幕），给了 x/y/w/h 就取交集。 */
    private Rectangle region(JsonObject args) {
        Rectangle screen = ScreenArea.bounds(config.multiMonitorEnabled);
        int x = ToolArguments.intInRange(args, "x", screen.x, Integer.MIN_VALUE, Integer.MAX_VALUE);
        int y = ToolArguments.intInRange(args, "y", screen.y, Integer.MIN_VALUE, Integer.MAX_VALUE);
        int w = ToolArguments.intInRange(args, "w", screen.width, 1, screen.width);
        int h = ToolArguments.intInRange(args, "h", screen.height, 1, screen.height);
        Rectangle region = new Rectangle(x, y, w, h).intersection(screen);
        if (region.width <= 0 || region.height <= 0) throw new IllegalArgumentException("区域超出屏幕：屏幕=" + screen.width + "x" + screen.height);
        return region;
    }

    private static final class Shot {
        final BufferedImage image;
        final double scale;
        Shot(BufferedImage image, double scale) { this.image = image; this.scale = scale; }
        String caption() {
            return "本图=" + image.getWidth() + "x" + image.getHeight() + "；scale=" + String.format(Locale.ROOT, "%.4f", scale)
                    + "。本图左上角为 (0,0)；Mouse 使用 observationId 自动换算缩放与区域原点。";
        }
    }

    /** 长边超过 maxEdge 才等比缩小；scale = 原始长边 / 缩后长边 */
    private Shot shrink(BufferedImage full) {
        int maxEdge = config.maxScreenshotEdgeSafe();
        double scale = 1.0;
        BufferedImage image = full;
        if (Math.max(full.getWidth(), full.getHeight()) > maxEdge) {
            scale = Math.max(full.getWidth(), full.getHeight()) / (double) maxEdge;
            image = scale(full, (int) Math.round(full.getWidth() / scale), (int) Math.round(full.getHeight() / scale));
        }
        return new Shot(image, scale);
    }

    private static ImagePart png(BufferedImage image) throws java.io.IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        ImagePart part = new ImagePart();
        part.mime = "image/png";
        part.base64 = java.util.Base64.getEncoder().encodeToString(out.toByteArray());
        part.name = "screen.png";
        return part;
    }

    /** C4：记录全屏基线（缩 ≤640 边，软引用内存护栏） */
    void rememberBaseline(BufferedImage fullShot) {
        lastFullShot = new java.lang.ref.SoftReference<BufferedImage>(ScreenDiff.baseline(fullShot));
    }

    /** C4：当前全屏截图对比基线；对比后基线刷新为当前帧（连续 diff 对比相邻状态） */
    ToolResult diffAgainst(BufferedImage currentFullShot) {
        BufferedImage prev = lastFullShot == null ? null : lastFullShot.get();
        if (prev == null) {
            return ToolResult.error("没有上次全屏截图基线：先调用 Screen(action=screenshot) 全屏截图，操作后再用 diff 验证");
        }
        BufferedImage cur = ScreenDiff.baseline(currentFullShot);
        ScreenDiff.Result r = ScreenDiff.compare(prev, cur);
        lastFullShot = new java.lang.ref.SoftReference<BufferedImage>(cur);
        return ToolResult.success(ScreenDiff.describe(r));
    }

    static BufferedImage scale(BufferedImage src, int w, int h) {
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.drawImage(src, 0, 0, w, h, null);
        g.dispose();
        return out;
    }

    private static String text(JsonObject o, String k) {
        return o != null && o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString().trim() : "";
    }
}
