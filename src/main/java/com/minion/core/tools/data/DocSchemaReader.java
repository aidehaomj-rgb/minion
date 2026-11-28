package com.minion.core.tools.data;

import org.apache.pdfbox.io.MemoryUsageSetting;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineNode;
import org.apache.pdfbox.text.PDFTextStripper;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** 文档结构的读取器（路线图 T18）：Word 章节树、Excel 表头与列类型、PDF 书签、PPT 各页标题。
 *  只用 JDK 的 zip/DOM/StAX 与 pdfbox，零新依赖；所有 XML 都关掉外部实体与 DOCTYPE。
 *  Excel 的工作表与共享字符串按流读取（表头与其后若干行解析类型，其余行只计数），不把整个部件建成 DOM。 */
final class DocSchemaReader {
    private DocSchemaReader() { }

    static final int MAX_HEADINGS = 400, MAX_ENTRIES = 60, MAX_SHEET_ROWS = 200, MAX_COLUMNS = 40;
    private static final int MAX_SCAN_COLUMNS = 64, MAX_SHARED_STRINGS = 200000;
    private static final long MAX_XML_BYTES = 16L * 1024 * 1024, MAX_STREAM_BYTES = 128L * 1024 * 1024;
    private static final String W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";
    private static final String P = "http://schemas.openxmlformats.org/presentationml/2006/main";
    private static final String REL = "http://schemas.openxmlformats.org/officeDocument/2006/relationships";
    private static final Set<String> FORMATS = new HashSet<String>(Arrays.asList("docx", "pptx", "xlsx", "xlsm", "pdf"));
    private static final Set<String> LEGACY = new HashSet<String>(Arrays.asList("doc", "ppt", "xls"));
    /** 内置的日期 / 时间格式号（含东亚本地化的 27–36、50–58，如 yyyy"年"m"月"d"日"）。 */
    private static final Set<Integer> DATE_FORMATS = new HashSet<Integer>();
    static {
        int[] ids = {14, 15, 16, 17, 18, 19, 20, 21, 22, 27, 28, 29, 30, 31, 32, 33, 34, 35, 36, 45, 46, 47, 50, 51, 52, 53, 54, 55, 56, 57, 58};
        for (int id : ids) DATE_FORMATS.add(id);
    }
    private static final Pattern HEADING_NAME = Pattern.compile("(?i)^\\s*(?:heading|标题)\\s*([1-9])\\s*$");
    private static final Pattern SLIDE_ENTRY = Pattern.compile("ppt/slides/slide([0-9]+)\\.xml");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final Pattern ELAPSED = Pattern.compile("[hms]");

    /** 本读取器自己给出的可读说明（超限、缺少部件、XML 无效…）：read() 不再给它包一层。 */
    static final class Invalid extends IOException {
        private static final long serialVersionUID = 1L;
        Invalid(String message) { super(message); }
        Invalid(String message, Throwable cause) { super(message, cause); }
    }

    /** 一份文档的结构：说明行 + 若干条目（层级从 1 起）。 */
    static final class Outline {
        final String kind, header;
        final List<String[]> entries;
        Outline(String kind, String header, List<String[]> entries) {
            this.kind = kind; this.header = header; this.entries = Collections.unmodifiableList(entries);
        }
    }

    static boolean supported(String lowerName) {
        int dot = lowerName.lastIndexOf('.');
        return dot >= 0 && FORMATS.contains(lowerName.substring(dot + 1));
    }

    /** 旧版二进制 Office 格式：没有解析库，只说明需要转换。 */
    static boolean legacy(String lowerName) {
        int dot = lowerName.lastIndexOf('.');
        return dot >= 0 && LEGACY.contains(lowerName.substring(dot + 1));
    }

    static Outline read(Path file) throws IOException {
        if (!Files.isRegularFile(file)) throw new IOException("不是普通文件: " + file);
        if (Files.size(file) > 50L * 1024 * 1024) throw new IOException("超过 50MB，请先拆分");
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        try {
            if (name.endsWith(".docx")) return docx(file);
            if (name.endsWith(".pptx")) return pptx(file);
            if (name.endsWith(".xlsx") || name.endsWith(".xlsm")) return xlsx(file);
            if (name.endsWith(".pdf")) return pdf(file);
        } catch (Invalid ours) {
            throw ours;
        } catch (IOException | RuntimeException | StackOverflowError broken) {
            // 压缩包损坏、PDF 嵌套过深等都归成一句话，别把底层 zip/pdfbox 的原始报错直接甩给模型
            throw new IOException("文档无法解析（" + broken.getClass().getSimpleName()
                    + (broken.getMessage() == null ? "" : "：" + broken.getMessage()) + "）", broken);
        }
        throw new IOException("不支持结构读取的格式: " + name);
    }

    // ---------------------------------------------------------------- Word

    private static Outline docx(Path file) throws IOException {
        try (ZipFile zip = new ZipFile(file.toFile())) {
            Map<String, Integer> headingStyles = docxHeadingStyles(zip);
            Document document = xml(zip, "word/document.xml");
            NodeList paragraphs = document.getElementsByTagNameNS(W, "p");
            List<String[]> entries = new ArrayList<String[]>();
            int nonEmpty = 0, clipped = 0;
            for (int i = 0; i < paragraphs.getLength(); i++) {
                Element paragraph = (Element) paragraphs.item(i);
                String text = text(paragraph).trim();
                if (text.isEmpty()) continue;
                nonEmpty++;
                Integer level = docxLevel(paragraph, headingStyles);
                if (level == null) continue;
                if (entries.size() >= MAX_HEADINGS) { clipped++; continue; }
                entries.add(new String[] { String.valueOf(level + 1), clip(text) });
            }
            int tables = document.getElementsByTagNameNS(W, "tbl").getLength(), images = 0;
            for (Enumeration<? extends ZipEntry> e = zip.entries(); e.hasMoreElements(); )
                if (e.nextElement().getName().startsWith("word/media/")) images++;
            StringBuilder header = new StringBuilder("章节 ").append(entries.size() + clipped)
                    .append(" · 段落 ").append(nonEmpty).append(" · 表格 ").append(tables).append(" · 图片 ").append(images);
            if (clipped > 0) header.append("（章节超过 ").append(MAX_HEADINGS).append(" 条，只列前 ").append(MAX_HEADINGS).append(" 条）");
            if (entries.isEmpty()) {
                header.append("；未检测到标题样式");
                entries.add(new String[] { "1", "（无标题层级）首段：" + clip(firstParagraph(document)) });
            }
            return new Outline("Word", header.toString(), entries);
        }
    }

    private static String firstParagraph(Document document) {
        NodeList paragraphs = document.getElementsByTagNameNS(W, "p");
        for (int i = 0; i < paragraphs.getLength(); i++) {
            String text = text((Element) paragraphs.item(i)).trim();
            if (!text.isEmpty()) return text;
        }
        return "（空文档）";
    }

    /** styleId → 大纲层级（0 起）。来源：styles.xml 的 outlineLvl，或样式名里的 heading N / 标题 N；
     *  自己没有层级的样式沿 basedOn 向上继承（公文模板里“基于标题 1”的自定义样式很常见），最多 8 层。 */
    private static Map<String, Integer> docxHeadingStyles(ZipFile zip) throws IOException {
        Map<String, Integer> levels = new HashMap<String, Integer>();
        if (zip.getEntry("word/styles.xml") == null) return levels;
        NodeList styles = xml(zip, "word/styles.xml").getElementsByTagNameNS(W, "style");
        Map<String, String> parents = new HashMap<String, String>();
        for (int i = 0; i < styles.getLength(); i++) {
            Element style = (Element) styles.item(i);
            String id = attr(style, W, "styleId");
            if (id.isEmpty()) continue;
            String parent = attr(first(style, W, "basedOn"), W, "val");
            if (!parent.isEmpty()) parents.put(id, parent);
            Integer level = null;
            Element outline = first(style, W, "outlineLvl");
            if (outline != null) {
                try { level = Integer.parseInt(attr(outline, W, "val")); } catch (NumberFormatException ignored) { }
            }
            if (level == null) {
                Element name = first(style, W, "name");
                Matcher m = name == null ? null : HEADING_NAME.matcher(attr(name, W, "val"));
                if (m != null && m.matches()) level = Integer.parseInt(m.group(1)) - 1;
            }
            if (level != null && level >= 0 && level <= 8) levels.put(id, level);
        }
        for (String id : parents.keySet()) {
            Integer level = null;
            String cursor = id;
            for (int depth = 0; depth < 8 && level == null; depth++) {   // 环由层数上限兜住
                cursor = parents.get(cursor);
                if (cursor == null) break;
                level = levels.get(cursor);
            }
            if (level != null) levels.put(id, level);
        }
        return levels;
    }

    private static Integer docxLevel(Element paragraph, Map<String, Integer> headingStyles) {
        Element properties = first(paragraph, W, "pPr");
        if (properties == null) return null;
        Element style = first(properties, W, "pStyle");
        if (style != null) {
            Integer level = headingStyles.get(attr(style, W, "val"));
            if (level != null) return level;
        }
        Element outline = first(properties, W, "outlineLvl");
        if (outline != null) {
            try {
                int level = Integer.parseInt(attr(outline, W, "val"));
                if (level >= 0 && level <= 8) return level;
            } catch (NumberFormatException ignored) { }
        }
        return null;
    }

    // ---------------------------------------------------------------- PowerPoint

    private static Outline pptx(Path file) throws IOException {
        try (ZipFile zip = new ZipFile(file.toFile())) {
            List<String> order = slideOrder(zip);
            List<String[]> entries = new ArrayList<String[]>();
            for (int i = 0; i < order.size() && entries.size() < MAX_ENTRIES; i++) {
                String title;
                try { title = clip(slideTitle(xml(zip, order.get(i)))); }
                catch (IOException unreadable) { title = "（读取失败：" + unreadable.getMessage() + "）"; }   // 一页坏了不拖垮整份
                entries.add(new String[] { "1", "P" + (i + 1) + " " + title });
            }
            return new Outline("PPT", order.size() + " 页" + (order.size() > MAX_ENTRIES ? "（只列前 " + MAX_ENTRIES + " 页）" : ""), entries);
        }
    }

    /** 页序取 presentation.xml 的 sldIdLst（重排过页的 PPT 里，第 12 个部件不一定是第 12 页）；读不到时退回按部件序号。 */
    private static List<String> slideOrder(ZipFile zip) throws IOException {
        List<String> order = new ArrayList<String>();
        if (zip.getEntry("ppt/presentation.xml") != null) {
            Map<String, String> relationships = relationships(zip, "ppt/_rels/presentation.xml.rels");
            NodeList slides = xml(zip, "ppt/presentation.xml").getElementsByTagNameNS(P, "sldId");
            for (int i = 0; i < slides.getLength(); i++) {
                String target = relationships.get(attr((Element) slides.item(i), REL, "id"));
                try { order.add(part("ppt", target)); } catch (IOException outsideOrMissing) { }
            }
        }
        if (!order.isEmpty()) return order;
        List<Integer> numbers = new ArrayList<Integer>();
        for (Enumeration<? extends ZipEntry> e = zip.entries(); e.hasMoreElements(); ) {
            Matcher m = SLIDE_ENTRY.matcher(e.nextElement().getName());
            if (m.matches()) try { numbers.add(Integer.parseInt(m.group(1))); } catch (NumberFormatException absurd) { }
        }
        Collections.sort(numbers);
        for (int number : numbers) order.add("ppt/slides/slide" + number + ".xml");
        return order;
    }

    private static String slideTitle(Document slide) {
        NodeList shapes = slide.getElementsByTagNameNS(P, "sp");
        String firstText = "";
        for (int i = 0; i < shapes.getLength(); i++) {
            Element shape = (Element) shapes.item(i);
            String text = text(shape).trim();
            if (text.isEmpty()) continue;
            if (firstText.isEmpty()) firstText = text;
            Element placeholder = first(first(first(shape, P, "nvSpPr"), P, "nvPr"), P, "ph");
            String type = placeholder == null ? "" : placeholder.getAttribute("type");
            if ("title".equals(type) || "ctrTitle".equals(type)) return text;
        }
        return firstText.isEmpty() ? "（无文字）" : firstText;
    }

    // ---------------------------------------------------------------- Excel

    private static Outline xlsx(Path file) throws IOException {
        try (ZipFile zip = new ZipFile(file.toFile())) {
            List<String> shared = sharedStrings(zip);
            Map<String, String> relationships = relationships(zip, "xl/_rels/workbook.xml.rels");
            Set<Integer> dateStyles = dateStyles(zip);
            Element sheets = first(xml(zip, "xl/workbook.xml").getDocumentElement(), "*", "sheets");
            if (sheets == null) throw new Invalid("XLSX 缺少工作表目录。");
            NodeList list = sheets.getElementsByTagNameNS("*", "sheet");
            List<String[]> entries = new ArrayList<String[]>();
            for (int i = 0; i < list.getLength() && entries.size() < MAX_ENTRIES; i++) {
                Element sheet = (Element) list.item(i);
                String id = attr(sheet, REL, "id");
                if (id.isEmpty()) id = sheet.getAttribute("r:id");
                String text;
                try { text = sheet(zip, part("xl", relationships.get(id)), sheet.getAttribute("name"), shared, dateStyles); }
                catch (IOException unreadable) { text = clip(sheet.getAttribute("name")) + "（读取失败：" + unreadable.getMessage() + "）"; }   // 一张表坏了不拖垮整本
                entries.add(new String[] { "1", text });
            }
            return new Outline("Excel", entries.size() + " 个工作表", entries);
        }
    }

    /** 流式读一个工作表：单元格按行收集、处理完即弃；表头行与其后 MAX_SHEET_ROWS 行解析类型，其余行只计数。 */
    private static String sheet(ZipFile zip, String part, String name, List<String> shared, Set<Integer> dateStyles) throws IOException {
        Columns columns = new Columns(name);
        XMLStreamReader reader = null;
        try (InputStream in = open(zip, part, MAX_STREAM_BYTES)) {
            reader = xmlInput(in);
            List<Cell> cells = null;
            Cell cell = null;
            boolean inValue = false, inText = false;
            int phonetic = 0, cursor = 0;
            while (reader.hasNext()) {
                int event = reader.next();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    String local = reader.getLocalName();
                    if ("row".equals(local)) {
                        columns.rows++;
                        cursor = 0;
                        cells = columns.parsing() ? new ArrayList<Cell>() : null;
                    } else if (cells != null && "c".equals(local) && cells.size() < MAX_SCAN_COLUMNS) {
                        String reference = reader.getAttributeValue(null, "r");
                        cell = new Cell(reference == null ? cursor : columnIndex(reference), reader.getAttributeValue(null, "t"), reader.getAttributeValue(null, "s"));
                        cursor = cell.column + 1;
                        cells.add(cell);
                    } else if (cell != null && "v".equals(local)) inValue = true;
                    else if (cell != null && "is".equals(local)) cell.inline = true;
                    else if (cell != null && "rPh".equals(local)) phonetic++;
                    else if (cell != null && "t".equals(local)) inText = true;
                } else if (event == XMLStreamConstants.CHARACTERS) {
                    if (inValue || inText && phonetic == 0) cell.raw.append(reader.getText());   // 注音（rPh）里的 t 不是单元格文字
                } else if (event == XMLStreamConstants.END_ELEMENT) {
                    String local = reader.getLocalName();
                    if ("row".equals(local)) { if (cells != null) columns.accept(cells, shared, dateStyles); cells = null; cell = null; }
                    else if ("c".equals(local)) cell = null;
                    else if ("v".equals(local)) inValue = false;
                    else if ("t".equals(local)) inText = false;
                    else if ("rPh".equals(local)) phonetic--;
                }
            }
        } catch (XMLStreamException broken) {
            throw new Invalid("OOXML XML 无效: " + part, broken);
        } finally {
            if (reader != null) try { reader.close(); } catch (XMLStreamException ignored) { }
        }
        return columns.render();
    }

    private static final class Cell {
        final int column;
        final String type, style;
        final StringBuilder raw = new StringBuilder();
        boolean inline;
        Cell(int column, String type, String style) {
            this.column = column; this.type = type == null ? "" : type; this.style = style == null ? "" : style;
        }
        String value(List<String> shared) {
            String text = raw.toString();
            if ("s".equals(type)) {
                try {
                    int index = Integer.parseInt(text.trim());
                    return index >= 0 && index < shared.size() ? shared.get(index) : text;
                } catch (NumberFormatException invalid) { return text; }
            }
            return "b".equals(type) ? ("1".equals(text) ? "TRUE" : "FALSE") : text;
        }
        /** 0 空 1 整数 2 小数 3 日期 4 文本 */
        int type(List<String> shared, Set<Integer> dateStyles) {
            String value = value(shared).trim();
            if (value.isEmpty()) return 0;
            if (inline || "s".equals(type) || "str".equals(type) || "b".equals(type)) return 4;
            if (!style.isEmpty()) {
                try { if (dateStyles.contains(Integer.parseInt(style))) return 3; } catch (NumberFormatException ignored) { }
            }
            boolean integer = true;
            boolean digit = false;
            for (int i = 0; i < value.length(); i++) {
                char ch = value.charAt(i);
                if (ch >= '0' && ch <= '9') { digit = true; continue; }
                if (i == 0 && (ch == '-' || ch == '+')) continue;
                if (ch == '.' || ch == 'E' || ch == 'e') { integer = false; continue; }
                return 4;                                           // 不是数字：按文本
            }
            return !digit ? 4 : integer ? 1 : 2;
        }
    }

    /** 一张表的列统计：表头、每列的类型计数与首个样例。 */
    private static final class Columns {
        final String name;
        int rows, scanned, lastColumn;
        boolean headerFound, beyondLimit;
        final List<String> headers = new ArrayList<String>(), samples = new ArrayList<String>();
        final List<int[]> counts = new ArrayList<int[]>();
        Columns(String name) { this.name = name; }

        /** 表头出现之前只会有空行；表头出现后解析到 MAX_SHEET_ROWS 行为止。 */
        boolean parsing() { return scanned < MAX_SHEET_ROWS; }

        void accept(List<Cell> cells, List<String> shared, Set<Integer> dateStyles) {
            boolean empty = true;
            for (Cell cell : cells) if (!cell.value(shared).trim().isEmpty()) { empty = false; break; }
            if (empty) return;
            if (!headerFound) {
                headerFound = true;                                  // 表头 = 第一行有内容的行
                for (Cell cell : cells) if (cell.column < MAX_COLUMNS) {
                    set(headers, cell.column, clip(cell.value(shared)));
                    lastColumn = Math.max(lastColumn, cell.column + 1);
                }
                return;
            }
            scanned++;
            for (Cell cell : cells) {
                if (cell.column >= MAX_COLUMNS) { beyondLimit = true; continue; }
                lastColumn = Math.max(lastColumn, cell.column + 1);
                while (counts.size() <= cell.column) counts.add(new int[5]);
                int type = cell.type(shared, dateStyles);
                counts.get(cell.column)[type]++;
                if (type != 0 && samples.size() <= cell.column) set(samples, cell.column, clip(cell.value(shared)));
            }
        }

        String render() {
            StringBuilder out = new StringBuilder(clip(name)).append("（").append(rows).append(" 行");
            if (!headerFound) return out.append("，空表）").toString();
            out.append("，表头 ").append(lastColumn).append(" 列");
            if (beyondLimit) out.append("（").append(MAX_COLUMNS).append(" 列之后的内容未列出）");
            if (scanned >= MAX_SHEET_ROWS) out.append("，类型按前 ").append(scanned).append(" 行推断");
            out.append("）");
            for (int column = 0; column < lastColumn; column++) {
                out.append("\n      ").append(columnLetter(column)).append(' ')
                        .append(at(headers, column).isEmpty() ? "(无表头)" : at(headers, column))
                        .append(" [").append(typeName(column < counts.size() ? counts.get(column) : new int[5])).append(']');
                if (!at(samples, column).isEmpty()) out.append(" 如：").append(samples.get(column));
            }
            return out.toString();
        }

        private static String at(List<String> list, int index) {
            String value = index < list.size() ? list.get(index) : null;
            return value == null ? "" : value;
        }
    }

    private static <T> void set(List<T> list, int index, T value) {
        while (list.size() <= index) list.add(null);
        list.set(index, value);
    }

    private static String typeName(int[] counts) {
        String[] names = { "空", "整数", "小数", "日期", "文本" };
        int best = 0, total = 0;
        for (int i = 1; i < 5; i++) { total += counts[i]; if (counts[i] > counts[best]) best = i; }
        return total == 0 ? "空" : names[best] + (counts[best] * 10 < total * 8 ? "（混合）" : "");
    }

    private static int columnIndex(String reference) {
        int column = 0;
        for (int i = 0; i < reference.length(); i++) {
            char ch = reference.charAt(i);
            if (ch >= 'A' && ch <= 'Z') column = column * 26 + (ch - 'A' + 1);
            else if (ch >= 'a' && ch <= 'z') column = column * 26 + (ch - 'a' + 1);
            else break;
        }
        return Math.max(0, column - 1);
    }

    private static String columnLetter(int index) {
        StringBuilder out = new StringBuilder();
        for (int n = index + 1; n > 0; n = (n - 1) / 26) out.insert(0, (char) ('A' + (n - 1) % 26));
        return out.toString();
    }

    /** 哪些单元格样式（xf 序号）是日期格式：内置日期格式号，或自定义格式代码里带年月日时分。
     *  方括号里是颜色 / 条件等内容（如 [Red]），不是格式字母；只有 [h] [m] [s]（经过时长）算。 */
    private static Set<Integer> dateStyles(ZipFile zip) throws IOException {
        Set<Integer> dates = new HashSet<Integer>();
        if (zip.getEntry("xl/styles.xml") == null) return dates;
        Document styles = xml(zip, "xl/styles.xml");
        Map<Integer, Boolean> dateFormats = new HashMap<Integer, Boolean>();
        for (Integer id : DATE_FORMATS) dateFormats.put(id, true);
        Element formats = first(styles.getDocumentElement(), "*", "numFmts");
        NodeList custom = formats == null ? null : formats.getElementsByTagNameNS("*", "numFmt");
        for (int i = 0; custom != null && i < custom.getLength(); i++) {
            Element format = (Element) custom.item(i);
            String code = format.getAttribute("formatCode").toLowerCase(Locale.ROOT);
            StringBuilder bare = new StringBuilder(), bracket = new StringBuilder();
            boolean quoted = false, inBracket = false;
            for (int j = 0; j < code.length(); j++) {
                char ch = code.charAt(j);
                if (ch == '"') { quoted = !quoted; continue; }
                if (quoted) continue;
                if (ch == '[') { inBracket = true; bracket.setLength(0); continue; }
                if (ch == ']') { inBracket = false; if (ELAPSED.matcher(bracket).matches()) bare.append(bracket); continue; }
                (inBracket ? bracket : bare).append(ch);
            }
            String letters = bare.toString().replaceAll("[^a-z]", "");
            boolean date = letters.indexOf('y') >= 0 || letters.indexOf('d') >= 0 || letters.indexOf('h') >= 0
                    || (letters.indexOf('m') >= 0 && !letters.equals("general"));
            try { dateFormats.put(Integer.parseInt(format.getAttribute("numFmtId")), date); } catch (NumberFormatException ignored) { }
        }
        Element xfs = first(styles.getDocumentElement(), "*", "cellXfs");
        NodeList list = xfs == null ? null : xfs.getElementsByTagNameNS("*", "xf");
        for (int i = 0; list != null && i < list.getLength(); i++) {
            String id = ((Element) list.item(i)).getAttribute("numFmtId");
            try { if (Boolean.TRUE.equals(dateFormats.get(Integer.parseInt(id)))) dates.add(i); } catch (NumberFormatException ignored) { }
        }
        return dates;
    }

    /** 共享字符串按流读取（大工作簿的这一部件常有几十 MB）；注音（rPh）里的文字不算。 */
    private static List<String> sharedStrings(ZipFile zip) throws IOException {
        if (zip.getEntry("xl/sharedStrings.xml") == null) return Collections.emptyList();
        List<String> out = new ArrayList<String>();
        XMLStreamReader reader = null;
        try (InputStream in = open(zip, "xl/sharedStrings.xml", MAX_STREAM_BYTES)) {
            reader = xmlInput(in);
            StringBuilder text = null;
            boolean inText = false;
            int phonetic = 0;
            while (reader.hasNext() && out.size() < MAX_SHARED_STRINGS) {
                int event = reader.next();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    String local = reader.getLocalName();
                    if ("si".equals(local)) text = new StringBuilder();
                    else if (text != null && "t".equals(local) && phonetic == 0) inText = true;
                    else if (text != null && "rPh".equals(local)) phonetic++;
                } else if (event == XMLStreamConstants.CHARACTERS) {
                    if (inText) text.append(reader.getText());
                } else if (event == XMLStreamConstants.END_ELEMENT) {
                    String local = reader.getLocalName();
                    if ("si".equals(local)) { out.add(text.toString()); text = null; }
                    else if ("t".equals(local)) inText = false;
                    else if ("rPh".equals(local)) phonetic--;
                }
            }
        } catch (XMLStreamException broken) {
            throw new Invalid("OOXML XML 无效: xl/sharedStrings.xml", broken);
        } finally {
            if (reader != null) try { reader.close(); } catch (XMLStreamException ignored) { }
        }
        return out;
    }

    private static Map<String, String> relationships(ZipFile zip, String part) throws IOException {
        if (zip.getEntry(part) == null) return Collections.emptyMap();
        NodeList list = xml(zip, part).getElementsByTagNameNS("*", "Relationship");
        Map<String, String> out = new HashMap<String, String>();
        for (int i = 0; i < list.getLength(); i++) {
            Element relationship = (Element) list.item(i);
            out.put(relationship.getAttribute("Id"), relationship.getAttribute("Target"));
        }
        return out;
    }

    /** 关系目标 → 压缩包内的部件名：相对 base（xl / ppt），拒绝越界。 */
    private static String part(String base, String target) throws IOException {
        if (target == null || target.trim().isEmpty()) throw new Invalid("OOXML 关系目标为空。");
        String value = target.replace('\\', '/');
        if (!value.startsWith("/") && !value.startsWith(base + "/")) value = base + "/" + value;
        StringBuilder out = new StringBuilder();
        for (String piece : value.split("/")) {
            if (piece.isEmpty() || ".".equals(piece)) continue;
            if ("..".equals(piece)) throw new Invalid("OOXML 部件路径越界。");
            if (out.length() > 0) out.append('/');
            out.append(piece);
        }
        return out.toString();
    }

    // ---------------------------------------------------------------- PDF

    private static Outline pdf(Path file) throws IOException {
        try (PDDocument document = PDDocument.load(file.toFile(), MemoryUsageSetting.setupTempFileOnly())) {
            int pages = document.getNumberOfPages();
            boolean textLayer = false;
            String firstPage = "";
            try {
                PDFTextStripper stripper = new PDFTextStripper();
                stripper.setStartPage(1); stripper.setEndPage(Math.min(2, pages));
                textLayer = !stripper.getText(document).trim().isEmpty();
                stripper.setEndPage(1);
                firstPage = stripper.getText(document).trim().replaceAll("\\s+", " ");
            } catch (Exception unreadable) { }                      // 取不出文字层不影响书签
            List<String[]> entries = new ArrayList<String[]>();
            walkOutline(document, document.getDocumentCatalog().getDocumentOutline(), 1, entries);
            StringBuilder header = new StringBuilder().append(pages).append(" 页 · ")
                    .append(textLayer ? "有文字层" : "无文字层（可能是扫描件）").append(" · 书签 ").append(entries.size()).append(" 条");
            if (entries.isEmpty() && !firstPage.isEmpty()) entries.add(new String[] { "1", "（无书签大纲）首页：" + clip(firstPage) });
            return new Outline("PDF", header.toString(), entries);
        }
    }

    private static void walkOutline(PDDocument document, PDOutlineNode node, int depth, List<String[]> entries) throws IOException {
        if (node == null || depth > 4) return;
        node.openNode();                                            // 折叠状态下的节点不展开子项；大纲要的是全部条目
        for (PDOutlineItem item = node.getFirstChild(); item != null && entries.size() < MAX_HEADINGS; item = item.getNextSibling()) {
            String title = item.getTitle() == null ? "" : item.getTitle().trim();
            String page = "";
            try {
                PDPage destination = item.findDestinationPage(document);
                if (destination != null) page = " (p" + (document.getPages().indexOf(destination) + 1) + ")";
            } catch (Exception unreadable) { }
            entries.add(new String[] { String.valueOf(depth), clip(title) + page });
            walkOutline(document, item, depth + 1, entries);
        }
    }

    // ---------------------------------------------------------------- 共用

    private static final ThreadLocal<XMLInputFactory> STAX = ThreadLocal.withInitial(() -> {
        XMLInputFactory factory = XMLInputFactory.newInstance();
        try {
            factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
            factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        } catch (IllegalArgumentException unsupported) { }
        return factory;
    });

    private static XMLStreamReader xmlInput(InputStream in) throws XMLStreamException {
        return STAX.get().createXMLStreamReader(in);
    }

    /** 建成 DOM 的小部件（document.xml / styles.xml / 各页）。 */
    private static Document xml(ZipFile zip, String name) throws IOException {
        ZipEntry entry = zip.getEntry(name);
        if (entry == null) throw new Invalid("OOXML 缺少 " + name);
        ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.max(64, Math.min(entry.getSize(), MAX_XML_BYTES)) + 1);
        try (InputStream in = open(zip, name, MAX_XML_BYTES)) {
            byte[] buffer = new byte[8192]; int count;
            while ((count = in.read(buffer)) >= 0) out.write(buffer, 0, count);
        }
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            return factory.newDocumentBuilder().parse(new ByteArrayInputStream(out.toByteArray()));
        } catch (Exception invalid) {
            throw new Invalid("OOXML XML 无效: " + name, invalid);
        }
    }

    /** 压缩包条目的输入流，读取量有硬上限（防解压炸弹撑爆内存）。 */
    private static InputStream open(ZipFile zip, String name, long limit) throws IOException {
        ZipEntry entry = zip.getEntry(name);
        if (entry == null) throw new Invalid("OOXML 缺少 " + name);
        if (entry.getSize() > limit) throw new Invalid("OOXML 条目超过安全上限: " + name);
        return new Limited(zip.getInputStream(entry), limit, name);
    }

    private static final class Limited extends FilterInputStream {
        private final long limit;
        private final String name;
        private long count;
        Limited(InputStream in, long limit, String name) { super(in); this.limit = limit; this.name = name; }
        @Override public int read(byte[] buffer, int offset, int length) throws IOException {
            int read = super.read(buffer, offset, (int) Math.min(length, limit - count + 1));
            if (read > 0) count += read;
            if (count > limit) throw new Invalid("OOXML 条目超过安全上限: " + name);
            return read;
        }
        @Override public int read() throws IOException {
            int b = super.read();
            if (b >= 0 && ++count > limit) throw new Invalid("OOXML 条目超过安全上限: " + name);
            return b;
        }
    }

    private static Element first(Element parent, String namespace, String localName) {
        if (parent == null) return null;
        NodeList list = parent.getElementsByTagNameNS(namespace, localName);
        return list.getLength() == 0 ? null : (Element) list.item(0);
    }

    private static String attr(Element element, String namespace, String localName) {
        return element == null ? "" : element.getAttributeNS(namespace, localName);
    }

    /** 元素内全部文字运行（w:t / a:t）拼起来 */
    private static String text(Element element) {
        StringBuilder out = new StringBuilder();
        NodeList list = element.getElementsByTagNameNS("*", "t");
        for (int i = 0; i < list.getLength(); i++) out.append(list.item(i).getTextContent());
        return out.toString();
    }

    private static String clip(String text) {
        String flat = WHITESPACE.matcher(text).replaceAll(" ").trim();
        return flat.length() > 80 ? flat.substring(0, 77) + "…" : flat;
    }
}
