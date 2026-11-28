package com.minion.core.tools.chart;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.AtomicFiles;
import com.minion.core.tools.PathsGuard;
import com.minion.core.tools.SchemaGenerator;
import com.minion.core.tools.TextFiles;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolArguments;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** 真实数据的统计图（路线图 T21）：柱状 / 折线 / 饼图，Java2D 渲染成高分辨率 PNG + SVG，零依赖。
 *  数据只来自用户给出的数字（行对象数组或 CSV/TSV），不编造、不补全；缺失值在图上如实断开或留空，报告里点名。 */
public final class ChartTool implements Tool {
    private static final String DESCRIPTION = "用真实数据画统计图并导出高清PNG+SVG（无需Python/JavaFX）：action=render。"
            + "数据用 data（行对象JSON数组，第一个键是分类，其余键里能当数值的列是序列）或 path（工作区内的CSV/TSV，第一行表头、第一列分类）；"
            + "type=bar/line/pie，缺省按数据形状自动选；series 逗号分隔指定最多4个数值列；title；outputPath（工作区内的.png，另出同名.svg与.chart-report.json）；"
            + "scale=1–4（默认2）；width/height 逻辑像素（默认1200×675）。缺失值断开或留空，不插值。生成的图可用 Document docx_report / pptx_report 的 images 嵌入报告。";
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private final Workspace workspace;
    private final String tmp;

    public ChartTool(Workspace workspace, String tmp) { this.workspace = workspace; this.tmp = tmp; }

    @Override public String name() { return "Chart"; }
    @Override public String description() { return DESCRIPTION; }
    @Override public JsonObject schema() {
        JsonObject schema = SchemaGenerator.objectSchema(DESCRIPTION,
                new String[] {"action", "data", "path", "type", "series", "title", "outputPath", "scale", "width", "height"}, new String[] {"action"});
        JsonObject props = schema.getAsJsonObject("properties");
        for (String k : new String[] {"scale", "width", "height"}) props.getAsJsonObject(k).addProperty("type", "integer");
        return schema;
    }

    @Override public boolean isReadOnly(JsonObject args) { return readOnlyAction(text(args, "action")); }
    @Override public boolean isDestructive(JsonObject args) { return !readOnlyAction(text(args, "action")); }
    public static boolean readOnlyAction(String action) { return "help".equals(action) || "status".equals(action); }

    @Override public ToolResult execute(JsonObject args) {
        boolean writing = false;
        try {
            String action = text(args, "action").isEmpty() ? "render" : text(args, "action");
            if ("help".equals(action) || "status".equals(action)) return ToolResult.success(help());
            if (!"render".equals(action)) throw new IllegalArgumentException("支持 help/render");
            ChartData data = read(args);
            int width = ToolArguments.integer(args, "width", ChartRenderer.DEFAULT_WIDTH), height = ToolArguments.integer(args, "height", ChartRenderer.DEFAULT_HEIGHT);
            ChartRenderer.Result rendered = new ChartRenderer().render(data, width, height, ToolArguments.integer(args, "scale", 2));
            Path output = resolve(text(args, "outputPath"));
            if (!output.toString().toLowerCase(Locale.ROOT).endsWith(".png")) throw new IllegalArgumentException("outputPath 须以 .png 结尾");
            String base = output.getFileName().toString();
            Path svg = output.resolveSibling(base.substring(0, base.length() - 4) + ".svg");
            Path report = output.resolveSibling(base.substring(0, base.length() - 4) + ".chart-report.json");
            for (Path dest : new Path[] {output, svg, report}) {
                guard(dest);
                if (Files.exists(dest, LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("输出已存在，不覆盖，请用 -v2 等新文件名: " + dest);
            }
            rendered.report.addProperty("pngPath", output.toString());
            rendered.report.addProperty("svgPath", svg.toString());
            writing = true;
            AtomicFiles.writeBytes(output, rendered.png);
            AtomicFiles.writeText(svg, rendered.svg, StandardCharsets.UTF_8);
            AtomicFiles.writeText(report, GSON.toJson(rendered.report), StandardCharsets.UTF_8);
            return ToolResult.success("图表已生成（数据原样绘制，未做视觉复核）\n类型: " + data.type + "；行数: " + data.rows() + "；序列: " + data.seriesNames
                    + "；缺失值: " + data.missing + "（图上断开或留空）\nPNG: " + output + "\nSVG: " + svg + "\n报告: " + report
                    + "\n像素: " + rendered.report.get("pixelWidth").getAsInt() + "×" + rendered.report.get("pixelHeight").getAsInt()
                    + "\n报告章节需要配图时，把 PNG 路径填进 Document docx_report / pptx_report 的 images。只在当前模型支持看图时用 ViewImage 自查，不自动换模型。");
        } catch (Exception e) {
            return writing ? ToolResult.error("图表导出未全部完成，请检查目标文件后用新文件名重试: " + e.getMessage())
                    : ToolResult.errorWithoutSideEffects("图表生成失败，未写输出: " + e.getMessage());
        }
    }

    /** data 优先；没有 data 就读 path 指向的 CSV/TSV（5MB 以内，UTF-8 / GBK 自动识别，制表符多就按 TSV 解析）。 */
    private ChartData read(JsonObject args) throws IOException {
        String type = text(args, "type"), series = text(args, "series"), title = text(args, "title");
        String raw = text(args, "data");
        if (!raw.trim().isEmpty()) {
            JsonElement element = new JsonParser().parse(raw);
            if (!element.isJsonArray() && element.isJsonObject()) element = wrap(element.getAsJsonObject());
            return ChartData.fromRows(element, type, title, series);
        }
        String pathText = text(args, "path");
        if (pathText.trim().isEmpty()) throw new IllegalArgumentException("需要 data（行对象数组）或 path（CSV/TSV 文件）");
        Path path = resolve(pathText);
        guard(path);
        if (!Files.isRegularFile(path) || Files.size(path) > 5 * 1024 * 1024) throw new IllegalArgumentException("数据文件不存在或超过 5MB: " + pathText);
        String text = TextFiles.decode(Files.readAllBytes(path)).text;
        List<List<String>> table = new ArrayList<List<String>>();
        char delimiter = 0;
        for (String line : text.split("\\r?\\n")) {
            if (line.trim().isEmpty()) continue;
            if (delimiter == 0) {
                int tabs = 0, commas = 0;
                for (char c : line.toCharArray()) { if (c == '\t') tabs++; else if (c == ',') commas++; }
                delimiter = tabs > commas ? '\t' : ',';
            }
            table.add(ChartData.splitLine(line, delimiter));
        }
        return ChartData.fromTable(table, type, title, series);
    }

    /** 只有一个键、值是数组的对象（{"rows": [...]}）：把数组取出来 */
    private static JsonElement wrap(JsonObject object) {
        if (object.size() == 1) {
            JsonElement only = object.entrySet().iterator().next().getValue();
            if (only.isJsonArray()) return only;
        }
        JsonArray rows = new JsonArray();
        rows.add(object);
        return rows;
    }

    private Path resolve(String raw) {
        if (raw.trim().isEmpty()) throw new IllegalArgumentException("缺少 outputPath 或 path");
        return PathsGuard.resolve(workspace.cwd().toString(), raw).toAbsolutePath().normalize();
    }

    private void guard(Path p) {
        ToolResult result = PathsGuard.errorIfOutside(workspace, null, tmp, p);
        if (result != null) throw new IllegalArgumentException(result.output);
    }

    private static String help() {
        return DESCRIPTION + "\n数据示例: data=[{\"月份\":\"1月\",\"销售额\":120.5,\"成本\":80},{\"月份\":\"2月\",\"销售额\":135,\"成本\":null}]"
                + "\n数值列的千分位逗号、百分号、货币符号、括号负数都认；空值与 - — null N/A 记为缺失，图上断开或留空。"
                + "\n自动选型: 单序列且 3–8 个分类 → 饼图；≥20 行 → 折线；其余柱状。饼图只能一个序列、最多 20 个分类、不能有负数。"
                + "\n不要用它画示意或占位数据；数字必须来自用户或核验过的文件。";
    }

    private static String text(JsonObject o, String k) {
        return o != null && o.has(k) && !o.get(k).isJsonNull() ? o.get(k).getAsString().trim() : "";
    }
}
