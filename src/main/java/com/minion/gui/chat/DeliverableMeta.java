package com.minion.gui.chat;

import com.minion.core.agent.TaskState;
import org.apache.pdfbox.pdmodel.PDDocument;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 交付物的元信息（路线图 T06，纯 Java，可单测）：格式徽标、体积、结构摘要与“已核验”判定。
 *
 * <p>结构摘要直接读 OOXML 包内部（DOCX/XLSX/PPTX 都是 zip），PDF 用 pdfbox 数页数——不起 Python、
 * 不解析全文排版，只数“几节、几张表、几页”。任何读不出来、超过体积上限或格式不认识的情况都
 * 返回空摘要，只在卡片上显示体积，绝不影响文件本身的打开。
 *
 * <p>“已核验”只反映真实证据：当前任务里有成功的 ArtifactVerification 记录、路径一致、且时间不早于
 * 该产物的最近修改时间。没有证据就不显示盾牌，不替模型宣称正确。
 */
final class DeliverableMeta {
    /** 超过这个体积不再解析结构（只显示体积），防止打开一张卡片就去读几百兆 */
    static final long MAX_STRUCTURE_BYTES = 200L * 1024 * 1024;
    /** OOXML 包里单个部件最多读这么多字节来数结构 */
    static final long MAX_ENTRY_BYTES = 32L * 1024 * 1024;
    /** 文本类文件最多数这么多行 */
    static final int MAX_TEXT_LINES = 200_000;
    /** 结构摘要缓存条数（翻页、切换会话回来不重复解析） */
    static final int CACHE_ENTRIES = 256;

    private static final ExecutorService POOL = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "minion-deliverable-meta");
        thread.setDaemon(true);
        return thread;
    });
    private static final Map<String, String> CACHE = new LinkedHashMap<String, String>(64, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
            return size() > CACHE_ENTRIES;
        }
    };

    private DeliverableMeta() { }

    /** 一张卡片要显示的全部元信息 */
    static final class Info {
        final String path, name;
        final String label, styleClass, size;
        /** 结构摘要；空串=未知或不适用 */
        final String structure;
        /** 有真实证据表明当前版本的产物通过了 ArtifactVerification */
        final boolean verified;

        Info(String path, String name, String label, String styleClass, String size, String structure, boolean verified) {
            this.path = path;
            this.name = name;
            this.label = label;
            this.styleClass = styleClass;
            this.size = size;
            this.structure = structure;
            this.verified = verified;
        }

        /** 体积与结构摘要拼成一行说明 */
        String detail() {
            boolean hasSize = !size.isEmpty(), hasStructure = !structure.isEmpty();
            if (hasSize && hasStructure) return structure + " · " + size;
            return hasStructure ? structure : size;
        }
    }

    static String extension(String name) {
        if (name == null) return "";
        int dot = name.lastIndexOf('.');
        return dot < 0 || dot == name.length() - 1 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    /** 徽标文字：DOCX / XLSX / PPTX / PDF …；没有扩展名或过长时显示 FILE */
    static String formatLabel(String name) {
        String ext = extension(name);
        return ext.isEmpty() || ext.length() > 5 ? "FILE" : ext.toUpperCase(Locale.ROOT);
    }

    /** 徽标配色类：文档 / 表格 / 幻灯片 / PDF / 数据 */
    static String formatClass(String name) {
        switch (extension(name)) {
            case "doc": case "docx": case "wps": case "rtf": return "doc";
            case "xls": case "xlsx": case "et": case "csv": case "tsv": return "sheet";
            case "ppt": case "pptx": case "dps": return "slide";
            case "pdf": case "ofd": return "pdf";
            default: return "data";
        }
    }

    /** 体积等人读的格式 */
    static String size(long bytes) {
        if (bytes < 0) return "";
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.ROOT, "%.0f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024));
        return String.format(Locale.ROOT, "%.2f GB", bytes / (1024.0 * 1024 * 1024));
    }

    /**
     * 同步取得体积与核验状态（都是廉价查询）；结构摘要放到后台线程算，算完经 done 回调（也在后台线程）。
     * 读不到的文件返回 null，调用方退回到一行文件链接。
     */
    static Info quick(Path file, List<TaskState.Evidence> evidence, long updatedAt) {
        try {
            if (!Files.isRegularFile(file)) return null;
            return new Info(file.toString(), String.valueOf(file.getFileName()), formatLabel(file.getFileName().toString()),
                    formatClass(file.getFileName().toString()), size(Files.size(file)), "",
                    verified(evidence, file, updatedAt));
        } catch (IOException | RuntimeException unreadable) {
            return null;
        }
    }

    /** 后台补上结构摘要（带缓存：路径 + 修改时间 + 体积相同的直接复用） */
    static void describeAsync(final Path file, final Consumer<String> done) {
        try {
            if (!Files.isRegularFile(file)) return;
            final long size = Files.size(file);
            FileTime modified = Files.getLastModifiedTime(file);
            final String key = file + "|" + (modified == null ? 0 : modified.toMillis()) + "|" + size;
            String cached;
            synchronized (CACHE) { cached = CACHE.get(key); }
            if (cached != null) {
                done.accept(cached);
                return;
            }
            POOL.execute(() -> {
                String structure = size > MAX_STRUCTURE_BYTES ? "" : describe(file);
                synchronized (CACHE) { CACHE.put(key, structure); }
                done.accept(structure);
            });
        } catch (IOException | RuntimeException unreadable) {
            // 读不到就不显示结构摘要
        }
    }

    /** 结构摘要；无法确定时返回空串 */
    static String describe(Path file) {
        try {
            if (!Files.isRegularFile(file)) return "";
            switch (extension(file.getFileName().toString())) {
                case "docx": return docx(file);
                case "xlsx": return xlsx(file);
                case "pptx": return pptx(file);
                case "pdf": return pdf(file);
                case "csv": case "tsv": return delimited(file, extension(file.getFileName().toString()));
                case "txt": case "md": case "log": case "json": case "xml": case "yaml": case "yml":
                case "ini": case "properties": case "java": case "py": case "sql": return text(file);
                default: return "";
            }
        } catch (IOException | RuntimeException unreadable) {
            return "";
        }
    }

    // ==================== 各格式 ====================

    private static String docx(Path file) throws IOException {
        String xml = zipEntry(file, "word/document.xml");
        if (xml == null) return "";
        List<String> parts = new ArrayList<String>();
        int tables = countOpens(xml, "<w:tbl");
        int headings = 0;
        for (int at = xml.indexOf("<w:pStyle"); at >= 0; at = xml.indexOf("<w:pStyle", at + 10)) {
            String value = utf8(attribute(xml, at, "w:val"));
            // Word 中文版用“标题 1”，python-docx 等生成器用 “Heading1”，另有只写级别数字的
            if (value.toLowerCase(Locale.ROOT).startsWith("heading") || value.startsWith("标题") || value.matches("[1-9]")) headings++;
        }
        int paragraphs = countOpens(xml, "<w:p");   // 不含 <w:pPr>、<w:pStyle> 等属性节点
        if (tables > 0) parts.add(tables + " 张表格");
        if (headings > 0) parts.add(headings + " 节");
        if (paragraphs > 0) parts.add(paragraphs + " 段");
        return String.join(" · ", parts);
    }

    /** 统计“以 prefix 开头、紧接着是 > 或空格”的标签个数（排除同名前缀的其它标签，如 &lt;w:tblPr&gt;） */
    static int countOpens(String xml, String prefix) {
        int count = 0;
        for (int at = xml.indexOf(prefix); at >= 0; at = xml.indexOf(prefix, at + prefix.length())) {
            int next = at + prefix.length();
            if (next < xml.length() && (xml.charAt(next) == '>' || xml.charAt(next) == ' ')) count++;
        }
        return count;
    }

    private static String xlsx(Path file) throws IOException {
        String workbook = zipEntry(file, "xl/workbook.xml");
        if (workbook == null) return "";
        List<String> parts = new ArrayList<String>();
        int sheets = countOpens(workbook, "<sheet");
        if (sheets > 0) parts.add(sheets + " 张工作表");
        String sheet = zipEntry(file, "xl/worksheets/sheet1.xml");
        if (sheet != null) {
            int rows = 0, columns = 0;
            int at = sheet.indexOf("<dimension");
            if (at >= 0) {
                String ref = attribute(sheet, at, "ref");
                String[] range = ref.split(":");
                int[] last = cellRef(range[range.length - 1]);
                rows = last[0];
                columns = last[1];
            }
            if (rows <= 0) rows = countOpens(sheet, "<row");
            if (rows > 0) parts.add("首表 " + rows + " 行" + (columns > 0 ? " × " + columns + " 列" : ""));
        }
        return String.join(" · ", parts);
    }

    /** A1 → {1, 1}；AA12 → {12, 27}；解析不了返回 {0, 0} */
    static int[] cellRef(String reference) {
        int row = 0, column = 0, i = 0;
        for (; i < reference.length() && Character.isLetter(reference.charAt(i)); i++)
            column = column * 26 + (Character.toUpperCase(reference.charAt(i)) - 'A' + 1);
        try { row = Integer.parseInt(reference.substring(i).trim()); }
        catch (RuntimeException notANumber) { return new int[] {0, 0}; }
        return new int[] {row, column};
    }

    private static String pptx(Path file) throws IOException {
        int slides = 0;
        try (ZipInputStream zip = new ZipInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            for (ZipEntry entry; (entry = zip.getNextEntry()) != null; ) {
                if (entry.getName().matches("ppt/slides/slide\\d+\\.xml")) slides++;
                zip.closeEntry();
            }
        }
        return slides > 0 ? slides + " 页" : "";
    }

    private static String pdf(Path file) throws IOException {
        try (PDDocument document = PDDocument.load(file.toFile())) {
            int pages = document.getNumberOfPages();
            return pages > 0 ? pages + " 页" : "";
        }
    }

    /** 首行按引号外的分隔符数列数（分隔符与引号都是 ASCII，GBK/UTF-8 的多字节里不会出现，所以不用猜编码） */
    private static String delimited(Path file, String ext) throws IOException {
        int separator = "tsv".equals(ext) ? '\t' : ',';
        long lines = 0;
        int columns = 1;
        boolean quoted = false, any = false, endsWithNewline = false, header = true;
        try (InputStream in = new BufferedInputStream(Files.newInputStream(file))) {
            int b;
            while ((b = in.read()) != -1) {
                any = true;
                if (b == '\r') continue;
                if (b == '\n') {
                    lines++;
                    endsWithNewline = true;
                    header = false;
                    if (lines >= MAX_TEXT_LINES) break;
                    continue;
                }
                endsWithNewline = false;
                if (header) {
                    if (b == '"') quoted = !quoted;
                    else if (b == separator && !quoted) columns++;
                }
            }
        }
        if (!any) return "";
        if (!endsWithNewline && lines < MAX_TEXT_LINES) lines++;
        return lines + " 行 × " + columns + " 列";
    }

    private static String text(Path file) throws IOException {
        long lines = 0;
        boolean any = false, endsWithNewline = false;
        try (InputStream in = new BufferedInputStream(Files.newInputStream(file))) {
            int b;
            while ((b = in.read()) != -1) {
                any = true;
                endsWithNewline = b == '\n';
                if (!endsWithNewline) continue;
                lines++;
                if (lines >= MAX_TEXT_LINES) break;
            }
        }
        if (!any) return "";
        if (!endsWithNewline && lines < MAX_TEXT_LINES) lines++;
        return lines + " 行";
    }

    /**
     * 部件文本是按单字节编码读进来的（数标签够用，也不受编码声明影响）；只有真正要比对的属性值
     * 才还原成 UTF-8——Word 中文版的样式名“标题 1”就是 UTF-8 中文。
     */
    static String utf8(String latin) {
        return new String(latin.getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8);
    }

    // ==================== OOXML 读取小工具 ====================

    /** 读出 zip 里某个部件的文本（按单字节编码读，数标签足够）；没有这个部件或读不出来返回 null */
    private static String zipEntry(Path file, String name) throws IOException {
        byte[] bytes = zipEntryBytes(file, name);
        return bytes == null ? null : new String(bytes, StandardCharsets.ISO_8859_1);
    }

    private static byte[] zipEntryBytes(Path file, String name) throws IOException {
        try (ZipInputStream zip = new ZipInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            for (ZipEntry entry; (entry = zip.getNextEntry()) != null; ) {
                if (!name.equals(entry.getName())) {
                    zip.closeEntry();
                    continue;
                }
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buffer = new byte[64 * 1024];
                for (int read; out.size() < MAX_ENTRY_BYTES && (read = zip.read(buffer)) != -1; )
                    out.write(buffer, 0, (int) Math.min(read, MAX_ENTRY_BYTES - out.size()));
                return out.toByteArray();
            }
        }
        return null;
    }

    /** 从 start 处的标签里取属性值（大小写不敏感的属性名）；没有返回空串 */
    static String attribute(String xml, int start, String name) {
        int end = xml.indexOf('>', start);
        if (end < 0) end = xml.length();
        String tag = xml.substring(start, end);
        int at = 0;
        while ((at = tag.indexOf(name, at)) >= 0) {
            int value = at + name.length();
            int quote = -1;
            for (int i = value; i < tag.length(); i++) if (tag.charAt(i) == '"' || tag.charAt(i) == '\'') { quote = i; break; }
            if (quote < 0) return "";
            int close = tag.indexOf(tag.charAt(quote), quote + 1);
            return close < 0 ? "" : tag.substring(quote + 1, close);
        }
        return "";
    }

    // ==================== 已核验判定 ====================

    /** 当前版本的产物有成功的 ArtifactVerification 证据且路径一致才算核验过；updatedAt<=0 时不比较时间 */
    static boolean verified(List<TaskState.Evidence> evidence, Path file, long updatedAt) {
        if (evidence == null || file == null) return false;
        Path target = file.toAbsolutePath().normalize();
        for (TaskState.Evidence item : evidence) {
            if (item == null || !item.success || item.tool == null || !"ArtifactVerification".equalsIgnoreCase(item.tool)) continue;
            if (item.file == null || item.file.path == null || !samePath(item.file.path, target)) continue;
            if (updatedAt > 0 && item.time > 0 && item.time < updatedAt) continue;   // 核验的是旧版本
            return true;
        }
        return false;
    }

    private static boolean samePath(String left, Path right) {
        try {
            Path path = java.nio.file.Paths.get(left).toAbsolutePath().normalize();
            return java.nio.file.Files.exists(path) && java.nio.file.Files.exists(right)
                    ? java.nio.file.Files.isSameFile(path, right) : path.equals(right);
        } catch (IOException | RuntimeException invalid) {
            return left.replace('\\', '/').equalsIgnoreCase(right.toString().replace('\\', '/'));
        }
    }
}
