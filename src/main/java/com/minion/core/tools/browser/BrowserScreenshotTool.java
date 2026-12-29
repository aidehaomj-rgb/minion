package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.minion.core.tools.PathsGuard;
import com.minion.core.tools.SchemaGenerator;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolArguments;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.plugin.BrowserManager;

import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;

/** 页面截图保存到工作区(模型可随后用 Read 查看) */
public class BrowserScreenshotTool implements Tool {

    private final BrowserManager browser;
    private final Workspace workspace;
    private final String skillsDir;
    private final String tmpDir;
    private final ConfirmGate confirm;
    /** 本会话绑定的页签；没有它（测试里的固定用法）就用会话的默认页签 */
    private final BrowserTabHandle handle;

    public BrowserScreenshotTool(BrowserManager browser, Workspace workspace, String skillsDir) {
        this(browser, workspace, skillsDir, null, null);
    }

    public BrowserScreenshotTool(BrowserManager browser, Workspace workspace, String skillsDir,
                                 ConfirmGate confirm) {
        this(browser, workspace, skillsDir, null, confirm);
    }

    public BrowserScreenshotTool(BrowserManager browser, Workspace workspace, String skillsDir,
                                 String tmpDir, ConfirmGate confirm) {
        this(browser, workspace, skillsDir, tmpDir, confirm, null);
    }

    public BrowserScreenshotTool(BrowserManager browser, Workspace workspace, String skillsDir,
                                 String tmpDir, ConfirmGate confirm, BrowserTabHandle handle) {
        this.browser = browser;
        this.workspace = workspace;
        this.skillsDir = skillsDir;
        this.tmpDir = tmpDir;
        this.confirm = confirm;
        this.handle = handle;
    }

    @Override
    public String name() { return "BrowserScreenshot"; }

    @Override
    public String description() {
        return "当前页签截图存 PNG 或 jpeg（format，quality 1–100）。回 observationId/pageVersion；"
                + "observationId+expectedVersion+x/y/w/h 局部放大；selector 或 ref+expectedVersion 可按 frameSelector 元素截图（clip≤4000），"
                + "与 fullPage/坐标放大互斥且不生成坐标观察。";
    }

    @Override
    public JsonObject schema() {
        JsonObject schema = SchemaGenerator.objectSchema("页面截图与局部放大",
                new String[]{"path", "fullPage", "observationId", "expectedVersion", "x", "y", "w", "h", "selector", "ref", "frameSelector"},
                new String[]{"path"});
        JsonObject properties = schema.getAsJsonObject("properties");
        for (String key : new String[]{"x", "y", "w", "h"}) {
            JsonObject number = new JsonObject(); number.addProperty("type", "integer"); properties.add(key, number);
        }
        JsonObject format = new JsonObject(); format.addProperty("type", "string");
        JsonArray formats = new JsonArray(); formats.add("png"); formats.add("jpeg"); format.add("enum", formats);
        properties.add("format", format);
        JsonObject quality = new JsonObject(); quality.addProperty("type", "integer");
        properties.add("quality", quality);
        return schema;
    }

    /** format / quality 的写法有问题时的一句话（没有问题 = null）：不是标量、format 不是 png / jpeg、quality 不是 1–100 的整数 */
    static String formatProblem(JsonObject args) {
        for (String key : new String[]{"format", "quality"})
            if (args.has(key) && !args.get(key).isJsonNull() && !args.get(key).isJsonPrimitive()) return key + " 必须是标量";
        String format = BrowserReliability.text(args, "format").trim().toLowerCase(Locale.ROOT);
        if (!format.isEmpty() && !"png".equals(format) && !"jpeg".equals(format)) return "format 只能是 png 或 jpeg（现在是「" + format + "」）";
        if (args.has("quality") && !args.get("quality").isJsonNull()) {
            com.google.gson.JsonPrimitive quality = args.get("quality").getAsJsonPrimitive();
            double value;
            try {
                if (!quality.isNumber()) throw new NumberFormatException("不是数字");
                value = quality.getAsDouble();
            } catch (NumberFormatException notANumber) { return "quality 必须是 1–100 的整数"; }
            if (value != Math.rint(value) || value < 1 || value > 100) return "quality 必须是 1–100 的整数（现在是 " + quality.getAsString() + "）";
        }
        return null;
    }

    /**
     * 这一张存不存成 JPEG（2026-12-25 对标优化 P1-5）：显式传了 format 以它为准，jpeg 和以 .png 结尾的 path 冲突时按 path 存 PNG；
     * 没传 format 默认 PNG，只有 browser.screenshotJpegDefault 开着、而且 path 不是 .png 结尾才是 JPEG
     */
    static boolean jpeg(JsonObject args, String fileName, boolean jpegDefault) {
        String format = BrowserReliability.text(args, "format").trim().toLowerCase(Locale.ROOT);
        String name = fileName == null ? "" : fileName.toLowerCase(Locale.ROOT);
        if ("png".equals(format)) return false;
        if ("jpeg".equals(format)) return !name.endsWith(".png");
        return jpegDefault && !name.endsWith(".png");
    }

    static int qualityOf(JsonObject args) {
        return args.has("quality") && !args.get("quality").isJsonNull() ? (int) args.get("quality").getAsDouble() : DEFAULT_JPEG_QUALITY;
    }

    /** jpeg 的默认质量（和镜像推流用的那一档一样） */
    static final int DEFAULT_JPEG_QUALITY = 80;

    static String validateElementArgs(JsonObject args) {
        for(String key:new String[]{"path","selector","ref","frameSelector","expectedVersion"})
            if(args.has(key)&&!args.get(key).isJsonNull()&&!args.get(key).isJsonPrimitive())return key+" 必须是标量";
        String selector=BrowserReliability.text(args,"selector"),ref=BrowserReliability.text(args,"ref");
        if(selector.isEmpty()&&ref.isEmpty())return null;
        if(!selector.isEmpty()&&!ref.isEmpty())return "selector 与 ref 只能选一个";
        boolean zoom=args.has("x")||args.has("y")||args.has("w")||args.has("h");
        if(ToolArguments.bool(args,"fullPage",false)||zoom)return "元素截图与 fullPage/坐标放大互斥";
        if(!ref.isEmpty()&&BrowserReliability.text(args,"expectedVersion").isEmpty())return "ref 元素截图需要 expectedVersion";
        return null;
    }
    @Override
    public ToolResult execute(JsonObject args) {
        String invalid=validateElementArgs(args);if(invalid!=null)return ToolResult.errorWithoutSideEffects(invalid);
        String badFormat=formatProblem(args);if(badFormat!=null)return ToolResult.errorWithoutSideEffects(badFormat);
        if (!args.has("path")) return ToolResult.error("缺少 path 参数");
        boolean fullPage = ToolArguments.bool(args, "fullPage", false);
        Path p = PathsGuard.resolve(workspace.cwd().toString(), BrowserReliability.text(args, "path"));
        ToolResult guard = PathsGuard.errorIfOutside(workspace, skillsDir, tmpDir, p);
        if (guard != null) {
            // 同 Read 工具：越界不静默拒绝，弹确认框让用户选（Y 放行本次 / N 拒绝 / W 会话放行）
            if (confirm == null || !confirm.checkWriteOutside(this, args, p.toString())) return guard;
        }
        BrowserSession session = browser.session();
        if (session == null) return ToolResult.error(BrowserManager.NOT_READY);
        boolean jpeg = jpeg(args, p.getFileName() == null ? "" : p.getFileName().toString(),
                browser.config() == null ? false : browser.config().screenshotJpegDefault);
        final int quality = qualityOf(args);
        // 内核（BrowserSession.visualScreenshot）现在只出 PNG。format / quality 一并交给它：它认这两个键就直接出 JPEG，不认就是 PNG，
        // 落盘之后由这里转成 JPEG。给模型看的那张图不受影响（照旧是有界缩放后的 PNG）
        final JsonObject shotArgs = args.deepCopy();
        if (jpeg) { shotArgs.addProperty("format", "jpeg"); shotArgs.addProperty("quality", quality); }
        ToolResult out;
        try {
            // 运行面板上看得到这一步（内网浏览器方案 BR14）：进来记一步、出去不管成败都结束它
            out = BrowserTabHandle.around(handle, "screenshot", () -> session.withHandle(handle, new BrowserSession.TabCall<ToolResult>() {
                @Override public ToolResult run() throws IOException {
                    BrowserVisual.Capture capture = session.visualScreenshot(p.toString(), fullPage, shotArgs);
                    return ToolResult.image(jpeg ? capture.caption + toJpeg(p, quality) : capture.caption, capture.image);
                }
            }));
        } catch (IOException e) {
            // 严格隔离挡回去的：没有执行，也没有页面副作用
            out = e instanceof BrowserSession.LeaseRefusal ? ToolResult.errorWithoutSideEffects(e.getMessage()) : ToolResult.error(e.getMessage());
        } catch (RuntimeException e) { throw e; }
        catch (Exception e) { out = ToolResult.error(e.toString()); }   // 上面那一段只抛 IOException，到不了这里
        BrowserAudit.note(browser, confirm, session.currentPageUrl(), name(), args, out.ok);   // 审计（内网浏览器方案 BR8）
        return out;
    }

    /**
     * 落盘的那张图换成 JPEG（内核直接出的就是 JPEG 时不用换）。只动这个文件：先写同目录的临时文件，写成了再原子地换过去，
     * 中途出错原图还在。回一句给说明用的话
     */
    static String toJpeg(Path file, int quality) throws IOException {
        byte[] bytes = Files.readAllBytes(file);
        if (bytes.length > 2 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8)
            return "\n已按 JPEG 保存（质量 " + quality + "）";
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(bytes));
        if (image == null) throw new IOException("截图数据不是能识别的图片，没有换成 JPEG；文件还是原来的样子");
        // JPEG 不带透明通道：透明的地方铺白底，不然会变黑
        BufferedImage rgb = new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = rgb.createGraphics();
        try {
            graphics.setColor(java.awt.Color.WHITE);
            graphics.fillRect(0, 0, image.getWidth(), image.getHeight());
            graphics.drawImage(image, 0, 0, null);
        } finally { graphics.dispose(); }
        Path stage = Files.createTempFile(file.getParent(), ".minion-shot-", ".jpg");
        boolean replaced = false;
        try {
            writeJpeg(rgb, stage, quality);
            try { Files.move(stage, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
            catch (AtomicMoveNotSupportedException noAtomic) { Files.move(stage, file, StandardCopyOption.REPLACE_EXISTING); }
            replaced = true;
        } finally { if (!replaced) Files.deleteIfExists(stage); }
        return "\n已按 JPEG 保存（质量 " + quality + "）";
    }

    private static void writeJpeg(BufferedImage image, Path target, int quality) throws IOException {
        java.util.Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
        if (!writers.hasNext()) throw new IOException("这个 Java 运行环境没有 JPEG 编码器，截图没有换成 JPEG；文件还是原来的样子");
        ImageWriter writer = writers.next();
        // 输出流要自己关：writer.dispose() 不保证关它，Windows 上文件还占着就挪不动
        ImageOutputStream stream = ImageIO.createImageOutputStream(target.toFile());
        try {
            writer.setOutput(stream);
            ImageWriteParam param = writer.getDefaultWriteParam();
            if (param.canWriteCompressed()) {
                param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                param.setCompressionQuality(quality / 100f);
            }
            writer.write(null, new IIOImage(image, null, null), param);
        } finally {
            writer.dispose();
            stream.close();
        }
    }
}
