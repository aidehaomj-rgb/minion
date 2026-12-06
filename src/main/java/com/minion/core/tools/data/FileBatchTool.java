package com.minion.core.tools.data;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.minion.core.checkpoint.CheckpointStore;
import com.minion.core.tools.AtomicFiles;
import com.minion.core.tools.PathsGuard;
import com.minion.core.tools.SchemaGenerator;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/** Offline file maintenance with explicit plans, bounded archives and verifiable receipts. */
public final class FileBatchTool implements Tool {
    private static final long MAX_EXPANDED = 1024L * 1024 * 1024;
    private final Workspace workspace;
    private final CheckpointStore checkpoints;

    public FileBatchTool(Workspace workspace, CheckpointStore checkpoints) {
        this.workspace = workspace; this.checkpoints = checkpoints;
    }
    public FileBatchTool(Workspace workspace) { this(workspace, null); }

    @Override public String name() { return "FileBatch"; }
    @Override public String description() {
        return "内网文件批处理：hash_duplicates按大小预分组再SHA-256找重复（不删除）；rename按data显式from/to映射预演或两阶段重命名并出JSON回执；zip/unzip安全压缩解压，拒绝符号链接、路径穿越、重复目标和超1GB展开；image按data裁剪/缩放/转换PNG/JPG。所有操作限制在工作区，源文件不默认覆盖。";
    }
    @Override public JsonObject schema() {
        JsonObject schema = SchemaGenerator.objectSchema("文件批处理、去重审计、安全ZIP与图片处理",
                new String[]{"action", "path", "outputPath", "data", "dryRun"}, new String[]{"action"});
        schema.getAsJsonObject("properties").getAsJsonObject("data").addProperty("description",
                "JSON字符串。rename:{items:[{from:'旧相对路径',to:'新相对路径'}]}，path为根目录，dryRun默认true；image:{x,y,cropWidth,cropHeight,width,height}，先裁剪再缩放，单边尺寸自动等比；hash_duplicates不需要data。");
        schema.getAsJsonObject("properties").getAsJsonObject("outputPath").addProperty("description",
                "hash_duplicates可选JSON报告；rename必须JSON回执；zip为不存在的.zip；unzip/image为不存在的输出目录/图片。");
        return schema;
    }
    @Override public boolean isHighRisk(JsonObject args) {
        String action = text(args, "action").toLowerCase(Locale.ROOT);
        if ("rename".equals(action)) return !args.has("dryRun") || !args.get("dryRun").getAsBoolean()
                || Files.exists(resolve(text(args, "outputPath")));
        if ("zip".equals(action) || "unzip".equals(action) || "image".equals(action)
                || ("hash_duplicates".equals(action) && !text(args, "outputPath").isEmpty()))
            return text(args, "outputPath").isEmpty() || Files.exists(resolve(text(args, "outputPath")));
        return false;
    }
    @Override public ToolResult execute(JsonObject args) throws Exception {
        String action = text(args, "action").toLowerCase(Locale.ROOT);
        if ("hash_duplicates".equals(action)) return duplicates(args);
        if ("rename".equals(action)) return rename(args);
        if ("zip".equals(action)) return zip(args);
        if ("unzip".equals(action)) return unzip(args);
        if ("image".equals(action)) return image(args);
        return ToolResult.error("未知action（支持hash_duplicates/rename/zip/unzip/image）");
    }

    private ToolResult duplicates(JsonObject args) throws Exception {
        Path root = requireDirectory(text(args, "path"));
        Map<Long, List<Path>> bySize = new LinkedHashMap<Long, List<Path>>();
        int scanned = 0;
        try (Stream<Path> stream = Files.walk(root)) {
            for (java.util.Iterator<Path> it = stream.iterator(); it.hasNext();) {
                Path file = it.next();
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) continue;
                if (++scanned > 10000) throw new IllegalArgumentException("每次最多扫描10000个文件");
                long size = Files.size(file);
                List<Path> group = bySize.get(size);
                if (group == null) { group = new ArrayList<Path>(); bySize.put(size, group); }
                group.add(file);
            }
        }
        Map<String, List<Path>> hashes = new LinkedHashMap<String, List<Path>>();
        for (List<Path> sameSize : bySize.values()) {
            if (sameSize.size() < 2) continue;
            for (Path file : sameSize) {
                String hash = sha256(file);
                List<Path> group = hashes.get(hash + ":" + Files.size(file));
                if (group == null) { group = new ArrayList<Path>(); hashes.put(hash + ":" + Files.size(file), group); }
                group.add(file);
            }
        }
        JsonArray groups = new JsonArray(); int duplicateFiles = 0;
        for (Map.Entry<String, List<Path>> entry : hashes.entrySet()) {
            if (entry.getValue().size() < 2) continue;
            duplicateFiles += entry.getValue().size();
            JsonObject group = new JsonObject();
            group.addProperty("sha256", entry.getKey().substring(0, 64));
            group.addProperty("size", Files.size(entry.getValue().get(0)));
            JsonArray files = new JsonArray();
            for (Path file : entry.getValue()) files.add(root.relativize(file).toString().replace('\\', '/'));
            group.add("files", files); groups.add(group);
        }
        JsonObject report = new JsonObject(); report.addProperty("root", root.toString());
        report.addProperty("scannedFiles", scanned); report.addProperty("duplicateGroups", groups.size());
        report.addProperty("filesInDuplicateGroups", duplicateFiles); report.add("groups", groups);
        String raw = text(args, "outputPath");
        if (!raw.isEmpty()) {
            Path output = requireOutput(raw);
            if (!"json".equals(extension(output))) return ToolResult.error("重复报告outputPath须为.json");
            checkpoint(output, "FileBatch.hash_duplicates"); AtomicFiles.writeText(output, report.toString(), StandardCharsets.UTF_8);
            report.addProperty("reportPath", output.toString());
        }
        StringBuilder summary = new StringBuilder("扫描文件 ").append(scanned).append(" 个；重复组 ").append(groups.size())
                .append(" 个，涉及文件 ").append(duplicateFiles).append(" 个。仅报告，不删除、不判断应保留哪份。");
        for (int i = 0; i < Math.min(20, groups.size()); i++) summary.append('\n').append(groups.get(i).toString());
        if (groups.size() > 20) summary.append("\n仅显示前20组；完整结果请指定outputPath保存JSON。");
        if (report.has("reportPath")) summary.append("\n报告: ").append(report.get("reportPath").getAsString());
        return ToolResult.success(summary.toString());
    }

    private ToolResult rename(JsonObject args) throws Exception {
        Path root = requireDirectory(text(args, "path")); Path receipt = requireOutput(text(args, "outputPath"));
        if (!"json".equals(extension(receipt))) return ToolResult.error("rename的outputPath须为JSON回执");
        JsonObject payload = parseObject(text(args, "data"));
        if (!payload.has("items") || !payload.get("items").isJsonArray()) return ToolResult.error("rename需要data.items数组");
        JsonArray items = payload.getAsJsonArray("items");
        if (items.size() < 1 || items.size() > 1000) return ToolResult.error("rename每次限1到1000项");
        boolean dryRun = !args.has("dryRun") || args.get("dryRun").getAsBoolean();
        List<RenameItem> plan = new ArrayList<RenameItem>(); Set<String> targets = new HashSet<String>(); Set<Path> sources = new HashSet<Path>();
        for (JsonElement element : items) {
            if (!element.isJsonObject()) return ToolResult.error("rename.items每项须为对象");
            JsonObject item = element.getAsJsonObject(); Path from = child(root, text(item, "from")), to = child(root, text(item, "to"));
            if (!Files.isRegularFile(from, LinkOption.NOFOLLOW_LINKS)) return ToolResult.error("rename源文件不存在或为符号链接: " + from);
            if (from.equals(to)) return ToolResult.error("rename源和目标相同: " + from);
            if (!sources.add(from)) return ToolResult.error("rename源文件重复: " + from);
            String key = to.toString().toLowerCase(Locale.ROOT);
            if (!targets.add(key)) return ToolResult.error("rename目标重复或大小写冲突: " + to);
            plan.add(new RenameItem(from, to));
        }
        for (RenameItem item : plan) if (Files.exists(item.to, LinkOption.NOFOLLOW_LINKS) && !sources.contains(item.to))
            return ToolResult.error("rename目标已被非本批文件占用，未执行: " + item.to);
        JsonArray mappings = new JsonArray();
        for (RenameItem item : plan) {
            item.hash = sha256(item.from);
            JsonObject mapping = new JsonObject(); mapping.addProperty("from", root.relativize(item.from).toString());
            mapping.addProperty("to", root.relativize(item.to).toString()); mapping.addProperty("sha256", item.hash); mappings.add(mapping);
        }
        JsonObject result = new JsonObject(); result.addProperty("root", root.toString()); result.addProperty("dryRun", dryRun);
        result.addProperty("items", plan.size()); result.add("mappings", mappings); result.addProperty("status", dryRun ? "planned" : "started");
        checkpoint(receipt, "FileBatch.rename");
        if (!dryRun) {
            for (RenameItem item : plan) { checkpoint(item.from, "FileBatch.rename.source"); checkpoint(item.to, "FileBatch.rename.target"); }
            executeRename(root, plan); result.addProperty("status", "completed");
        }
        AtomicFiles.writeText(receipt, result.toString(), StandardCharsets.UTF_8);
        return ToolResult.success((dryRun ? "重命名预演完成，未移动文件" : "重命名完成并通过逐文件SHA-256核验")
                + "： " + plan.size() + " 项\n回执: " + receipt);
    }

    private void executeRename(Path root, List<RenameItem> plan) throws Exception {
        Path stage = Files.createTempDirectory(root, ".minion-rename-"); List<RenameItem> staged = new ArrayList<RenameItem>();
        List<RenameItem> committed = new ArrayList<RenameItem>();
        try {
            for (int i = 0; i < plan.size(); i++) {
                RenameItem item = plan.get(i); item.stage = stage.resolve(String.format(Locale.ROOT, "%04d.tmp", i));
                move(item.from, item.stage, false); staged.add(item);
            }
            for (RenameItem item : plan) {
                if (item.to.getParent() != null) Files.createDirectories(item.to.getParent());
                move(item.stage, item.to, false); committed.add(item);
                if (!item.hash.equals(sha256(item.to))) throw new java.io.IOException("重命名后哈希核验失败: " + item.to);
            }
        } catch (Exception failure) {
            StringBuilder rollbackErrors = new StringBuilder();
            for (int i = committed.size() - 1; i >= 0; i--) {
                RenameItem item = committed.get(i);
                try {
                    if (Files.exists(item.to, LinkOption.NOFOLLOW_LINKS) && !Files.exists(item.stage, LinkOption.NOFOLLOW_LINKS))
                        move(item.to, item.stage, false);
                } catch (Exception e) { rollbackErrors.append(" 回滚目标失败 ").append(item.to).append(':').append(e.getMessage()); }
            }
            for (RenameItem item : staged) {
                try {
                    if (Files.exists(item.stage, LinkOption.NOFOLLOW_LINKS)) {
                        if (item.from.getParent() != null) Files.createDirectories(item.from.getParent());
                        move(item.stage, item.from, false);
                    }
                } catch (Exception e) { rollbackErrors.append(" 回滚源文件失败 ").append(item.from).append(':').append(e.getMessage()); }
            }
            throw new java.io.IOException("重命名失败，已尝试回滚；completedBeforeRollback=" + committed.size() + rollbackErrors, failure);
        } finally {
            try { Files.deleteIfExists(stage); } catch (Exception ignored) { }
        }
    }

    private ToolResult zip(JsonObject args) throws Exception {
        Path input = requireExisting(text(args, "path")), output = requireOutput(text(args, "outputPath"));
        if (!"zip".equals(extension(output))) return ToolResult.error("zip的outputPath须为.zip");
        if (Files.exists(output, LinkOption.NOFOLLOW_LINKS)) return ToolResult.error("ZIP输出必须不存在，不覆盖: " + output);
        Path base = Files.isDirectory(input, LinkOption.NOFOLLOW_LINKS) ? input : input.getParent();
        List<Path> files = new ArrayList<Path>();
        if (Files.isRegularFile(input, LinkOption.NOFOLLOW_LINKS)) files.add(input);
        else if (base != null) try (Stream<Path> stream = Files.walk(input)) {
            for (java.util.Iterator<Path> it = stream.iterator(); it.hasNext();) {
                Path p = it.next();
                if (Files.isSymbolicLink(p)) throw new IllegalArgumentException("ZIP拒绝符号链接: " + p);
                if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                    if (p.equals(output)) continue;
                    files.add(p); if (files.size() > 10000) throw new IllegalArgumentException("ZIP每次最多10000个文件");
                }
            }
        } else return ToolResult.error("zip输入须为普通文件或不带符号链接的目录");
        Collections.sort(files); long total = 0; Path stage = Files.createTempFile(output.getParent(), ".minion-zip-", ".zip");
        try {
            OutputStream fileOut = Files.newOutputStream(stage); ZipOutputStream zip = new ZipOutputStream(new BufferedOutputStream(fileOut), StandardCharsets.UTF_8);
            try {
                for (Path file : files) {
                    total += Files.size(file); if (total > MAX_EXPANDED) throw new IllegalArgumentException("ZIP源文件总大小超过1GB");
                    String name = base.relativize(file).toString().replace('\\', '/');
                    if (name.isEmpty() || name.startsWith("/") || name.contains("../")) throw new IllegalArgumentException("非法ZIP条目名");
                    zip.putNextEntry(new ZipEntry(name)); InputStream in = new BufferedInputStream(Files.newInputStream(file));
                    try { copy(in, zip, MAX_EXPANDED); } finally { in.close(); }
                    zip.closeEntry();
                }
            } finally { zip.close(); }
            checkpoint(output, "FileBatch.zip"); move(stage, output, false);
        } finally { Files.deleteIfExists(stage); }
        return ToolResult.success("已生成安全ZIP： " + files.size() + " 个文件， " + total + " bytes（未压缩）\n" + output);
    }

    private ToolResult unzip(JsonObject args) throws Exception {
        Path input = requireExisting(text(args, "path")), output = requireOutput(text(args, "outputPath"));
        if (!Files.isRegularFile(input, LinkOption.NOFOLLOW_LINKS) || !"zip".equals(extension(input))) return ToolResult.error("unzip输入须为普通ZIP文件");
        if (Files.exists(output, LinkOption.NOFOLLOW_LINKS)) return ToolResult.error("解压输出目录必须不存在: " + output);
        Path stage = Files.createTempDirectory(output.getParent(), ".minion-unzip-"); long total = 0; int files = 0;
        Set<String> names = new HashSet<String>();
        try {
            ZipFile zip;
            try {
                zip = new ZipFile(input.toFile(), StandardCharsets.UTF_8);
            } catch (IllegalArgumentException badUtf8) {
                zip = new ZipFile(input.toFile(), java.nio.charset.Charset.forName("GBK"));
            }
            try {
                java.util.Enumeration<? extends ZipEntry> entries = zip.entries(); int count = 0;
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement(); if (++count > 10000) throw new IllegalArgumentException("ZIP条目超过10000");
                    String name = entry.getName();
                    if (name.indexOf('\\') >= 0 || name.startsWith("/") || name.matches("^[A-Za-z]:.*") || name.indexOf('\0') >= 0)
                        throw new IllegalArgumentException("ZIP条目路径非法: " + name);
                    Path target = stage.resolve(name).normalize();
                    if (!target.startsWith(stage) || name.contains("../") || name.equals("..")) throw new IllegalArgumentException("ZIP路径穿越: " + name);
                    if (!names.add(name.toLowerCase(Locale.ROOT))) throw new IllegalArgumentException("ZIP条目重复或大小写冲突: " + name);
                    if (entry.isDirectory()) { Files.createDirectories(target); continue; }
                    if (++files > 10000 || entry.getSize() > MAX_EXPANDED) throw new IllegalArgumentException("ZIP文件数量或大小超限");
                    if (target.getParent() != null) Files.createDirectories(target.getParent());
                    try (InputStream in = new BufferedInputStream(zip.getInputStream(entry));
                         OutputStream out = new BufferedOutputStream(Files.newOutputStream(target))) {
                        total += copy(in, out, MAX_EXPANDED - total);
                    }
                    if (entry.getSize() >= 0 && Files.size(target) != entry.getSize()) throw new java.io.IOException("ZIP条目长度核验失败: " + name);
                }
            } finally { zip.close(); }
            if (Files.exists(output, LinkOption.NOFOLLOW_LINKS)) throw new java.io.IOException("输出目录在解压期间被创建，未覆盖");
            move(stage, output, false);
        } finally { deleteTree(stage); }
        return ToolResult.success("安全解压完成： " + files + " 个文件， " + total + " bytes；路径穿越/符号链接未被执行\n" + output);
    }

    private ToolResult image(JsonObject args) throws Exception {
        Path input = requireExisting(text(args, "path")), output = requireOutput(text(args, "outputPath"));
        if (!Files.isRegularFile(input, LinkOption.NOFOLLOW_LINKS)) return ToolResult.error("image输入须为普通图片文件");
        String format = extension(output); if ("jpeg".equals(format)) format = "jpg";
        if (!"png".equals(format) && !"jpg".equals(format)) return ToolResult.error("image输出仅支持.png/.jpg/.jpeg");
        if (Files.exists(output, LinkOption.NOFOLLOW_LINKS)) return ToolResult.error("图片输出已存在，默认不覆盖: " + output);
        if (Files.size(input) > 50L * 1024 * 1024) return ToolResult.error("图片文件超过50MB");
        JsonObject data = parseObject(text(args, "data")); BufferedImage source;
        try (ImageInputStream stream = ImageIO.createImageInputStream(input.toFile())) {
            if (stream == null) return ToolResult.error("无法读取图片");
            java.util.Iterator<ImageReader> readers = ImageIO.getImageReaders(stream);
            if (!readers.hasNext()) return ToolResult.error("不支持此图片编码");
            ImageReader reader = readers.next();
            try {
                reader.setInput(stream, true, true); int w = reader.getWidth(0), h = reader.getHeight(0);
                if (w < 1 || h < 1 || (long) w * h > 25000000L) throw new IllegalArgumentException("图片像素为空或超过2500万");
                source = reader.read(0);
            } finally { reader.dispose(); }
        }
        int x = integer(data, "x", 0), y = integer(data, "y", 0);
        int cropWidth = integer(data, "cropWidth", source.getWidth() - x), cropHeight = integer(data, "cropHeight", source.getHeight() - y);
        if (x < 0 || y < 0 || cropWidth < 1 || cropHeight < 1 || x + cropWidth > source.getWidth() || y + cropHeight > source.getHeight())
            return ToolResult.error("裁剪区域越界");
        int width = integer(data, "width", 0), height = integer(data, "height", 0);
        if (width < 0 || height < 0) return ToolResult.error("width/height不能为负");
        if (width == 0 && height == 0) { width = cropWidth; height = cropHeight; }
        else if (width == 0) width = Math.max(1, Math.round((float) cropWidth * height / cropHeight));
        else if (height == 0) height = Math.max(1, Math.round((float) cropHeight * width / cropWidth));
        if ((long) width * height > 25000000L) return ToolResult.error("输出图片超过2500万像素");
        BufferedImage result = new BufferedImage(width, height, "jpg".equals(format) ? BufferedImage.TYPE_INT_RGB : BufferedImage.TYPE_INT_ARGB);
        Graphics2D graphics = result.createGraphics();
        try {
            if ("jpg".equals(format)) { graphics.setColor(Color.WHITE); graphics.fillRect(0, 0, width, height); }
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            graphics.drawImage(source, 0, 0, width, height, x, y, x + cropWidth, y + cropHeight, null);
        } finally { graphics.dispose(); }
        Path stage = Files.createTempFile(output.getParent(), ".minion-image-", "." + format);
        try {
            if (!ImageIO.write(result, "jpg".equals(format) ? "jpeg" : "png", stage.toFile())) throw new java.io.IOException("图片编码失败");
            checkpoint(output, "FileBatch.image"); move(stage, output, false);
        } finally { Files.deleteIfExists(stage); }
        return ToolResult.success("图片处理完成： " + width + "×" + height + "，格式 " + format + "\n" + output + "\n仍须实际看图复核。 ");
    }

    private JsonObject parseObject(String raw) {
        if (raw == null || raw.trim().isEmpty()) return new JsonObject();
        JsonObject value = new Gson().fromJson(raw, JsonObject.class); if (value == null) throw new IllegalArgumentException("data须为JSON对象"); return value;
    }
    private Path requireDirectory(String raw) {
        Path path = resolve(raw.isEmpty() ? "." : raw);
        if (!inside(path) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(path))
            throw new IllegalArgumentException("需要工作区内非符号链接目录: " + raw);
        return path;
    }
    private Path requireExisting(String raw) {
        Path path = resolve(raw); if (!inside(path) || !Files.exists(path, LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("输入不存在或越出工作区: " + raw); return path;
    }
    private Path requireOutput(String raw) {
        if (raw == null || raw.trim().isEmpty()) throw new IllegalArgumentException("缺少outputPath"); Path path = resolve(raw);
        if (!inside(path)) throw new IllegalArgumentException("输出必须位于工作区");
        if (path.getParent() != null) try { Files.createDirectories(path.getParent()); } catch (java.io.IOException e) { throw new IllegalArgumentException("无法创建输出父目录", e); }
        return path;
    }
    private Path child(Path root, String raw) {
        if (raw == null || raw.trim().isEmpty()) throw new IllegalArgumentException("from/to不能为空"); Path path = root.resolve(raw).normalize();
        if (!path.startsWith(root) || path.equals(root) || !inside(path)) throw new IllegalArgumentException("rename路径越界: " + raw); return path;
    }
    private boolean inside(Path path) { return PathsGuard.inside(workspace.workDir(), path.toAbsolutePath().normalize()); }
    private Path resolve(String raw) { return PathsGuard.resolve(workspace.cwd().toString(), raw == null ? "" : raw).toAbsolutePath().normalize(); }
    private void checkpoint(Path path, String reason) throws Exception { if (checkpoints != null) checkpoints.create(path, reason); }
    private static long copy(InputStream in, OutputStream out, long maximum) throws Exception {
        byte[] buffer = new byte[8192]; long total = 0; int read;
        while ((read = in.read(buffer)) != -1) { total += read; if (total > maximum) throw new IllegalArgumentException("展开内容超过1GB上限"); out.write(buffer, 0, read); }
        return total;
    }
    private static void move(Path from, Path to, boolean replace) throws Exception {
        try {
            if (replace) Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            else Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException unsupported) {
            if (replace) Files.move(from, to, StandardCopyOption.REPLACE_EXISTING); else Files.move(from, to);
        }
    }
    private static String sha256(Path file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256"); InputStream in = new BufferedInputStream(Files.newInputStream(file));
        try { byte[] buffer = new byte[8192]; int read; while ((read = in.read(buffer)) != -1) digest.update(buffer, 0, read); } finally { in.close(); }
        StringBuilder out = new StringBuilder(); for (byte b : digest.digest()) out.append(String.format(Locale.ROOT, "%02x", b & 0xff)); return out.toString();
    }
    private static void deleteTree(Path root) throws Exception {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return;
        try (Stream<Path> stream = Files.walk(root)) {
            for (java.util.Iterator<Path> it = stream.sorted(Comparator.reverseOrder()).iterator(); it.hasNext();) Files.deleteIfExists(it.next());
        }
    }
    private static int integer(JsonObject object, String name, int fallback) {
        if (!object.has(name)) return fallback; int value = object.get(name).getAsInt(); if (object.get(name).getAsDouble() != value) throw new IllegalArgumentException(name + "须为整数"); return value;
    }
    private static String extension(Path path) { String name = path.getFileName().toString(); int at = name.lastIndexOf('.'); return at < 0 ? "" : name.substring(at + 1).toLowerCase(Locale.ROOT); }
    private static String text(JsonObject object, String name) { return object != null && object.has(name) && !object.get(name).isJsonNull() ? object.get(name).getAsString() : ""; }
    private static final class RenameItem { final Path from, to; String hash; Path stage; RenameItem(Path from, Path to) { this.from = from; this.to = to; } }
}
