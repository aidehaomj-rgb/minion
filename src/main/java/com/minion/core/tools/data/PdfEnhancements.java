package com.minion.core.tools.data;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.graphics.PDXObject;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageDestination;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDDocumentOutline;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;

import java.awt.Graphics2D;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import javax.imageio.ImageIO;

/** PDF bookmark, image extraction and destructive-rasterization redaction primitives. */
final class PdfEnhancements {
    private PdfEnhancements() { }

    static int bookmarks(Path input, Path output, JsonObject data) throws Exception {
        JsonArray items = requiredArray(data, "items");
        if (items.size() == 0 || items.size() > 1000) throw new IllegalArgumentException("书签须为1到1000项");
        Path stage = Files.createTempFile(output.getParent(), ".pdf-bookmarks-", ".pdf");
        try (PDDocument doc = PDDocument.load(input.toFile())) {
            if (doc.isEncrypted()) throw new IllegalArgumentException("加密PDF须先由用户解密");
            PDDocumentOutline outline = doc.getDocumentCatalog().getDocumentOutline();
            if (outline == null) {
                outline = new PDDocumentOutline();
                doc.getDocumentCatalog().setDocumentOutline(outline);
            }
            if (data.has("replaceExisting") && data.get("replaceExisting").getAsBoolean()) {
                outline = new PDDocumentOutline();
                doc.getDocumentCatalog().setDocumentOutline(outline);
            }
            for (JsonElement value : items) {
                if (!value.isJsonObject()) throw new IllegalArgumentException("书签项须为对象");
                JsonObject item = value.getAsJsonObject();
                String title = item.has("title") ? item.get("title").getAsString().trim() : "";
                int page = item.has("page") ? item.get("page").getAsInt() : 0;
                if (title.isEmpty() || title.length() > 500) throw new IllegalArgumentException("书签title须为1到500字符");
                if (page < 1 || page > doc.getNumberOfPages()) throw new IllegalArgumentException("书签页码越界: " + page);
                PDPageDestination destination = new org.apache.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageFitDestination();
                destination.setPage(doc.getPage(page - 1));
                PDOutlineItem entry = new PDOutlineItem();
                entry.setTitle(title);
                entry.setDestination(destination);
                outline.addLast(entry);
            }
            doc.getDocumentCatalog().setPageMode(org.apache.pdfbox.pdmodel.PageMode.USE_OUTLINES);
            doc.save(stage.toFile());
            move(stage, output);
            return items.size();
        } finally {
            Files.deleteIfExists(stage);
        }
    }

    static List<String> extractImages(Path input, Path outputDirectory, JsonObject data) throws Exception {
        Files.createDirectories(outputDirectory);
        boolean overwrite = data != null && data.has("overwrite") && data.get("overwrite").getAsBoolean();
        Set<Integer> selected = selectedPages(data == null ? null : data.get("pages"));
        List<String> outputs = new ArrayList<String>();
        try (PDDocument doc = PDDocument.load(input.toFile())) {
            if (doc.isEncrypted()) throw new IllegalArgumentException("加密PDF须先由用户解密");
            for (Integer page : selected) {
                if (page.intValue() > doc.getNumberOfPages())
                    throw new IllegalArgumentException("图片提取页码越界: " + page);
            }
            for (int page = 1; page <= doc.getNumberOfPages(); page++) {
                if (!selected.isEmpty() && !selected.contains(page)) continue;
                Set<org.apache.pdfbox.cos.COSBase> visited = new HashSet<org.apache.pdfbox.cos.COSBase>();
                extractResources(doc.getPage(page - 1).getResources(), page, outputDirectory,
                        overwrite, outputs, visited);
            }
        }
        return outputs;
    }

    private static void extractResources(PDResources resources, int page, Path directory, boolean overwrite,
            List<String> outputs, Set<org.apache.pdfbox.cos.COSBase> visited) throws Exception {
        if (resources == null) return;
        for (org.apache.pdfbox.cos.COSName name : resources.getXObjectNames()) {
            PDXObject object = resources.getXObject(name);
            if (object instanceof PDFormXObject) {
                PDFormXObject form = (PDFormXObject) object;
                if (visited.add(form.getCOSObject()))
                    extractResources(form.getResources(), page, directory, overwrite, outputs, visited);
                continue;
            }
            if (!(object instanceof PDImageXObject)) continue;
            PDImageXObject image = (PDImageXObject) object;
            if (!visited.add(image.getCOSObject())) continue;
            if ((long) image.getWidth() * image.getHeight() > 25000000L)
                throw new IllegalArgumentException("图片像素超过2500万，已停止提取");
            if (outputs.size() >= 200) throw new IllegalArgumentException("每次最多提取200张去重图片");
            BufferedImage pixels = image.getImage();
            if (pixels == null) continue;
            String filename = String.format(java.util.Locale.ROOT, "page-%04d-image-%03d.png", page, outputs.size() + 1);
            Path output = directory.resolve(filename);
            if (Files.exists(output) && !overwrite) throw new IllegalStateException("输出已存在，默认不覆盖: " + output);
            Path stage = Files.createTempFile(directory, ".pdf-image-", ".png");
            try {
                if (!ImageIO.write(pixels, "png", stage.toFile())) throw new IllegalStateException("当前图片无法编码为PNG");
                move(stage, output);
            } finally {
                Files.deleteIfExists(stage);
            }
            outputs.add(output.toString());
        }
    }

    /** Rasterizes every output page, so hidden/source text and removable annotation overlays do not survive. */
    static String redact(Path input, Path output, JsonObject data) throws Exception {
        JsonArray regions = requiredArray(data, "regions");
        if (regions.size() == 0 || regions.size() > 1000) throw new IllegalArgumentException("regions须为1到1000项");
        int dpi = data.has("dpi") ? data.get("dpi").getAsInt() : 150;
        if (dpi < 72 || dpi > 200) throw new IllegalArgumentException("dpi须在72到200之间");
        int rectangles = 0;
        Path stage = Files.createTempFile(output.getParent(), ".pdf-redact-", ".pdf");
        try (PDDocument source = PDDocument.load(input.toFile()); PDDocument target = new PDDocument()) {
            if (source.isEncrypted()) throw new IllegalArgumentException("加密PDF须先由用户解密");
            if (source.getNumberOfPages() < 1 || source.getNumberOfPages() > 50)
                throw new IllegalArgumentException("永久脱敏每次限1到50页");
            PDFRenderer renderer = new PDFRenderer(source);
            for (int pageNumber = 1; pageNumber <= source.getNumberOfPages(); pageNumber++) {
                PDPage sourcePage = source.getPage(pageNumber - 1);
                if (Math.floorMod(sourcePage.getRotation(), 360) != 0)
                    throw new IllegalArgumentException("旋转页须先校正为0度再脱敏: " + pageNumber);
                PDRectangle box = sourcePage.getCropBox();
                double pixelCount = box.getWidth() * dpi / 72.0 * box.getHeight() * dpi / 72.0;
                if (!Double.isFinite(pixelCount) || pixelCount < 1 || pixelCount > 12000000L)
                    throw new IllegalArgumentException("第" + pageNumber + "页渲染像素过大");
                BufferedImage image = renderer.renderImageWithDPI(pageNumber - 1, dpi, ImageType.RGB);
                Graphics2D graphics = image.createGraphics();
                try {
                    graphics.setColor(Color.BLACK);
                    for (JsonElement value : regions) {
                        if (!value.isJsonObject()) throw new IllegalArgumentException("region须为对象");
                        JsonObject region = value.getAsJsonObject();
                        if (!containsPage(region.get("pages"), pageNumber)) continue;
                        float x = number(region, "x"), y = number(region, "y");
                        float w = number(region, "width"), h = number(region, "height");
                        if (x < 0 || y < 0 || w <= 0 || h <= 0 || x + w > box.getWidth() + .001
                                || y + h > box.getHeight() + .001)
                            throw new IllegalArgumentException("脱敏框须位于第" + pageNumber + "页cropBox内");
                        float scale = dpi / 72f;
                        int left = Math.max(0, Math.round(x * scale));
                        int top = Math.max(0, Math.round(image.getHeight() - (y + h) * scale));
                        int right = Math.min(image.getWidth(), (int) Math.ceil((x + w) * scale));
                        int bottom = Math.min(image.getHeight(), (int) Math.ceil(image.getHeight() - y * scale));
                        graphics.fillRect(left, top, Math.max(1, right - left), Math.max(1, bottom - top));
                        rectangles++;
                    }
                } finally {
                    graphics.dispose();
                }
                PDPage targetPage = new PDPage(new PDRectangle(box.getWidth(), box.getHeight()));
                target.addPage(targetPage);
                PDImageXObject flattened = LosslessFactory.createFromImage(target, image);
                try (PDPageContentStream content = new PDPageContentStream(target, targetPage)) {
                    content.drawImage(flattened, 0, 0, box.getWidth(), box.getHeight());
                }
            }
            if (rectangles == 0) throw new IllegalArgumentException("没有匹配任何脱敏区域，未生成输出");
            target.save(stage.toFile());
            move(stage, output);
            return "永久脱敏完成：绘制区域 " + rectangles + " 个；输出 " + target.getNumberOfPages()
                    + " 页。全部页面已重栅格化，原文本层、链接和可选内容不再保留；仍须逐页视觉复核。";
        } finally {
            Files.deleteIfExists(stage);
        }
    }

    /** Coordinate-driven table extraction; scanned PDFs require OCR before this operation. */
    static String extractTables(Path input, Path output, JsonObject data) throws Exception {
        JsonArray regions = requiredArray(data, "regions");
        if (regions.size() == 0 || regions.size() > 100) throw new IllegalArgumentException("表格regions须为1到100项");
        StringBuilder csv = new StringBuilder("﻿");
        int cells = 0, nonempty = 0;
        try (PDDocument doc = PDDocument.load(input.toFile())) {
            if (doc.isEncrypted()) throw new IllegalArgumentException("加密PDF须先由用户解密");
            for (int regionIndex = 0; regionIndex < regions.size(); regionIndex++) {
                JsonObject region = regions.get(regionIndex).getAsJsonObject();
                int page = region.has("page") ? region.get("page").getAsInt() : 0;
                if (page < 1 || page > doc.getNumberOfPages()) throw new IllegalArgumentException("表格页码越界: " + page);
                JsonArray rows = requiredArray(region, "rowBoundaries");
                JsonArray columns = requiredArray(region, "columnBoundaries");
                if (rows.size() < 2 || rows.size() > 101 || columns.size() < 2 || columns.size() > 51)
                    throw new IllegalArgumentException("行列边界各须2到101/51项");
                PDRectangle box = doc.getPage(page - 1).getCropBox();
                validateBoundaries(rows, 0, box.getHeight(), "rowBoundaries");
                validateBoundaries(columns, 0, box.getWidth(), "columnBoundaries");
                if (regionIndex > 0) csv.append("\r\n");
                org.apache.pdfbox.text.PDFTextStripperByArea stripper = new org.apache.pdfbox.text.PDFTextStripperByArea();
                stripper.setSortByPosition(true);
                PDPage targetPage = doc.getPage(page - 1);
                if (Math.floorMod(targetPage.getRotation(), 360) != 0)
                    throw new IllegalArgumentException("旋转页须先校正为0度再提取表格: " + page);
                // PDFTextStripperByArea uses a top-left origin; the public schema uses cropBox-relative,
                // bottom-left PDF points. Add every region before parsing so the page is processed once.
                for (int r = rows.size() - 2; r >= 0; r--) {
                    for (int c = 0; c < columns.size() - 1; c++) {
                        float x = columns.get(c).getAsFloat(), x2 = columns.get(c + 1).getAsFloat();
                        float y = rows.get(r).getAsFloat(), y2 = rows.get(r + 1).getAsFloat();
                        stripper.addRegion("cell-" + r + "-" + c, new java.awt.geom.Rectangle2D.Float(
                                box.getLowerLeftX() + x, box.getUpperRightY() - y2, x2 - x, y2 - y));
                    }
                }
                stripper.extractRegions(targetPage);
                for (int r = rows.size() - 2; r >= 0; r--) {
                    for (int c = 0; c < columns.size() - 1; c++) {
                        String value = stripper.getTextForRegion("cell-" + r + "-" + c).replaceAll("\\s+", " ").trim();
                        if (!value.isEmpty()) nonempty++;
                        cells++;
                        if (c > 0) csv.append(',');
                        csv.append('"').append(value.replace("\"", "\"\"")).append('"');
                    }
                    csv.append("\r\n");
                }
            }
        }
        Path stage = Files.createTempFile(output.getParent(), ".pdf-table-", ".csv");
        try {
            Files.write(stage, csv.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            move(stage, output);
        } finally {
            Files.deleteIfExists(stage);
        }
        return "坐标表格提取完成：单元格 " + cells + " 个，非空 " + nonempty
                + " 个。CSV为UTF-8带BOM；坐标法不做无线表自动识别，扫描件须先OCR，结果须抽样复核。";
    }

    private static void validateBoundaries(JsonArray values, float minimum, float maximum, String label) {
        double previous = Double.NEGATIVE_INFINITY;
        for (JsonElement item : values) {
            double value = item.getAsDouble();
            if (!Double.isFinite(value) || value < minimum || value > maximum || value <= previous)
                throw new IllegalArgumentException(label + "必须严格递增且位于页面cropBox内");
            previous = value;
        }
    }

    private static JsonArray requiredArray(JsonObject data, String name) {
        if (data == null || !data.has(name) || !data.get(name).isJsonArray())
            throw new IllegalArgumentException(name + "须为数组");
        return data.getAsJsonArray(name);
    }

    private static float number(JsonObject value, String name) {
        if (!value.has(name)) throw new IllegalArgumentException("region缺少" + name);
        double number = value.get(name).getAsDouble();
        if (!Double.isFinite(number)) throw new IllegalArgumentException("region数值非法");
        return (float) number;
    }

    private static Set<Integer> selectedPages(JsonElement value) {
        Set<Integer> pages = new HashSet<Integer>();
        if (value == null || value.isJsonNull()) return pages;
        if (!value.isJsonArray()) throw new IllegalArgumentException("pages须为页码数组");
        for (JsonElement item : value.getAsJsonArray()) {
            int page = item.getAsInt();
            if (page < 1 || !pages.add(page)) throw new IllegalArgumentException("页码无效或重复: " + page);
        }
        return pages;
    }

    private static boolean containsPage(JsonElement value, int page) {
        if (value == null || !value.isJsonArray() || value.getAsJsonArray().size() == 0)
            throw new IllegalArgumentException("region.pages须为非空页码数组");
        for (JsonElement item : value.getAsJsonArray()) if (item.getAsInt() == page) return true;
        return false;
    }

    private static void move(Path stage, Path output) throws Exception {
        try {
            Files.move(stage, output, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException unsupported) {
            Files.move(stage, output, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
