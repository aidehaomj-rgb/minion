package com.minion.core.tools.browser;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.minion.core.config.Config;
import com.minion.core.tools.AtomicFiles;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.Stream;

/**
 * 站点档案的存放处（内网浏览器方案 BR15，2026-12-16）：{@code <程序目录>/.minion/browser/sites/<id>.json}，一个站点一个文件，
 * 全局、跨项目。{@link #list()} 每次看一眼目录有没有变（文件名、大小、修改时间），变了才重读——手改文件、别的窗口存了，都不用重启。
 *
 * <p>读不出来的文件（不是 JSON、超了大小、内容不合规、id 和文件名对不上）跳过并在 {@link #problems()} 里说清是哪个文件、为什么，
 * 别的档案照常用。目录不存在 = 还没有档案；只读的方法不会去建目录。写用 {@link AtomicFiles}（临时文件 + 原子覆盖）。</p>
 *
 * <p>线程安全：都拿这一份的锁。</p>
 */
public final class BrowserSiteStore {
    /** 一个档案文件的上限：档案是说明文字，不是数据 dump */
    static final long MAX_FILE_BYTES = 64 * 1024;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private final Path dir;
    private List<BrowserSite> sites = Collections.<BrowserSite>emptyList();
    private List<String> problems = Collections.<String>emptyList();
    /** 上一次读目录时的样子（文件名 + 大小 + 修改时间）；和现在不一样就重读 */
    private String stamp = "";

    public BrowserSiteStore(Path dir) { this.dir = dir == null ? null : dir.toAbsolutePath().normalize(); }

    private static final class Shared { static final BrowserSiteStore ONE = new BrowserSiteStore(
            Config.jarDir().resolve(".minion").resolve("browser").resolve("sites")); }

    /** 整个 minion 共用的那一份（<程序目录>/.minion/browser/sites） */
    public static BrowserSiteStore shared() { return Shared.ONE; }

    public Path dir() { return dir; }

    /** 某个档案的文件；id 不合法时为 null（拼不出安全的文件名） */
    public Path fileOf(String id) {
        return dir != null && id != null && BrowserSite.ID.matcher(id).matches() ? dir.resolve(id + ".json") : null;
    }

    /** 一份档案的 JSON（和存进文件的同一个写法：字段原样、带缩进、中文不转义）；/sites show 和 site_get 用 */
    public static String jsonOf(BrowserSite site) { return GSON.toJson(site); }

    /** 全部档案，按 id 排序。每次都先看目录有没有变 */
    public synchronized List<BrowserSite> list() {
        reloadIfChanged();
        return new ArrayList<BrowserSite>(sites);
    }

    /** 上一次 {@link #list()} 时读不出来的文件和原因（「<文件名>: 原因」）；都读得出来是空表 */
    public synchronized List<String> problems() {
        reloadIfChanged();
        return new ArrayList<String>(problems);
    }

    public BrowserSite get(String id) {
        if (id == null) return null;
        for (BrowserSite site : list()) if (id.equals(site.id)) return site;
        return null;
    }

    /** 这个地址属于哪个站点（按源比，档案之间有重叠时按 id 排序取第一个）；不属于任何站点为 null */
    public BrowserSite match(String url) {
        String origin = BrowserPolicy.originOf(url);
        if (origin.isEmpty()) return null;
        for (BrowserSite site : list()) if (site.origins.contains(origin)) return site;
        return null;
    }

    /** 存一份：先校验（{@link BrowserSite#problems}），有问题就不写、把问题逐条报出来；写之前规范化、盖上更新时间 */
    public synchronized void save(BrowserSite site) throws IOException {
        if (dir == null) throw new IOException("没有站点档案目录：这份工具不是由插件建出来的");
        List<String> wrong = BrowserSite.problems(site);
        if (!wrong.isEmpty()) throw new IOException("站点档案不合规，没有保存：\n" + join(wrong));
        BrowserSite clean = BrowserSite.normalized(site);
        clean.updatedAt = java.time.LocalDateTime.now().withNano(0).toString();
        Files.createDirectories(dir);
        AtomicFiles.writeText(fileOf(clean.id), GSON.toJson(clean) + "\n", StandardCharsets.UTF_8);
        stamp = "";   // 下一次 list() 重读
    }

    /** 删掉一份；没有这份返回 false。只删自己目录里、文件名就是 <id>.json 的那一个 */
    public synchronized boolean remove(String id) throws IOException {
        Path file = fileOf(id);
        if (file == null || !Files.isRegularFile(file)) return false;
        Files.delete(file);
        stamp = "";
        return true;
    }

    // ==================== 读 ====================

    private void reloadIfChanged() {
        String now = directoryStamp();
        if (now.equals(stamp)) return;
        stamp = now;
        List<BrowserSite> loaded = new ArrayList<BrowserSite>();
        List<String> bad = new ArrayList<String>();
        if (dir != null && Files.isDirectory(dir)) {
            for (Path file : jsonFiles()) loadOne(file, loaded, bad);
        }
        sites = Collections.unmodifiableList(loaded);
        problems = Collections.unmodifiableList(bad);
    }

    private void loadOne(Path file, List<BrowserSite> into, List<String> bad) {
        String name = file.getFileName().toString();
        String id = name.substring(0, name.length() - ".json".length());
        try {
            long size = Files.size(file);
            if (size > MAX_FILE_BYTES) { bad.add(name + ": 超过 " + MAX_FILE_BYTES / 1024 + " KB，不是一份说明档案"); return; }
            BrowserSite site = GSON.fromJson(new String(Files.readAllBytes(file), StandardCharsets.UTF_8), BrowserSite.class);
            if (site == null) { bad.add(name + ": 是空的"); return; }
            List<String> wrong = new ArrayList<String>(BrowserSite.problems(site));
            if (!id.equals(site.id)) wrong.add("文件名是 " + name + "，里面的 id 是「" + site.id + "」");
            if (!wrong.isEmpty()) { bad.add(name + ": " + join(wrong)); return; }
            into.add(BrowserSite.normalized(site));
        } catch (IOException | RuntimeException broken) {
            bad.add(name + ": 读不出来（" + broken.getMessage() + "）");
        }
    }

    private String directoryStamp() {
        List<Path> files = jsonFiles();
        if (files == null) return "unreadable:" + System.nanoTime();
        StringBuilder sb = new StringBuilder();
        for (Path p : files) {
            try {
                java.nio.file.attribute.BasicFileAttributes attrs = Files.readAttributes(p, java.nio.file.attribute.BasicFileAttributes.class);
                sb.append(p.getFileName()).append('|').append(attrs.size()).append('|').append(attrs.lastModifiedTime().toMillis()).append('\n');
            } catch (IOException | RuntimeException gone) { sb.append(p.getFileName()).append("|gone\n"); }
        }
        return sb.toString();
    }

    /** 目录里的 .json 文件，按文件名排序；目录不存在 = 空表，读不出来 = null */
    private List<Path> jsonFiles() {
        if (dir == null || !Files.isDirectory(dir)) return new ArrayList<Path>();
        List<Path> files = new ArrayList<Path>();
        try (Stream<Path> walk = Files.list(dir)) {
            for (java.util.Iterator<Path> it = walk.iterator(); it.hasNext(); ) {
                Path p = it.next();
                if (p.getFileName().toString().endsWith(".json")) files.add(p);
            }
        } catch (IOException | RuntimeException unreadable) { return null; }
        Collections.sort(files);
        return files;
    }

    private static String join(List<String> items) {
        StringBuilder sb = new StringBuilder();
        for (String item : items) sb.append("- ").append(item).append('\n');
        return sb.toString().trim();
    }
}
