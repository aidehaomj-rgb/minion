package com.minion.core.tools.browser;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.minion.core.tools.AtomicFiles;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 「一个目录、一个 &lt;id&gt;.json 一份」的存放处（内网浏览器方案 BR16，2026-12-16）：站点档案（{@link BrowserSiteStore}，BR15 写的，
 * BR16 把目录看管的那一段挪到这里）和流程（{@link BrowserFlowStore}）共用。
 * 目录不存在 = 还没有东西；只读的方法不会去建目录。{@link #list()} 每次看一眼目录有没有变（文件名、大小、修改时间），变了才重读——
 * 手改文件、别的窗口存了，都不用重启。
 *
 * <p>读不出来的文件（不是 JSON、超了大小、内容不合规、id 和文件名对不上）跳过并在 {@link #problems()} 里说清是哪个文件、为什么，别的照常用。
 * 写用 {@link AtomicFiles}（临时文件 + 原子覆盖）。线程安全：都拿这一份的锁。</p>
 *
 * @param <T> 一份东西的类型
 */
public abstract class BrowserJsonStore<T> {
    /** id：小写字母、数字、下划线、连字符，开头是字母或数字，最长 40 个字符；它就是文件名 */
    static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9_-]{0,39}");
    /** 存文件、命令里「看一份」：带缩进、中文不转义 */
    static final Gson PRETTY = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private final Path dir;
    private final long maxFileBytes;
    /** 这一类东西的名字，用在报错的话里（「站点档案」「流程」） */
    private final String kind;
    private List<T> items = Collections.<T>emptyList();
    private List<String> problems = Collections.<String>emptyList();
    /** 上一次读目录时的样子（文件名 + 大小 + 修改时间）；和现在不一样就重读。null = 还没读过（不能拿空串当「还没读过」：目录空了指纹也是空串，删掉最后一个文件之后就不会重读） */
    private String stamp;

    /** @param maxFileBytes 单个文件的上限：这些是说明文字，不是数据 dump；@param kind 这一类东西的名字（报错时用） */
    protected BrowserJsonStore(Path dir, long maxFileBytes, String kind) {
        this.dir = dir == null ? null : dir.toAbsolutePath().normalize();
        this.maxFileBytes = maxFileBytes;
        this.kind = kind;
    }

    /** 这一份的 id（也就是文件名，不含 .json） */
    protected abstract String idOf(T item);

    /** 这一份合不合规：问题清单（给模型 / 用户看的一句话一条），空 = 没问题 */
    protected abstract List<String> validate(T item);

    /** 规范化（不改传入的那份）：去空白、去重、统一写法；有问题的那份先看 {@link #validate} */
    protected abstract T normalize(T item);

    /** 文本 → 一份；不是 JSON 之类读不出来的抛异常（RuntimeException 或 IOException 都算读不出来） */
    protected abstract T parse(String text) throws IOException;

    /** 存之前在规范化之后的那份上盖更新时间（默认什么都不做） */
    protected void touch(T clean) { }

    /** 读文件的时候按什么判合不合规：默认和存的时候一样；子类可以放宽（比如它引用的别的东西不在了，不算这一份读不出来） */
    protected List<String> loadProblems(T item) { return validate(item); }

    /** 这一份写成 JSON（带缩进、中文不转义）；工具里 flow_get 用（站点档案那一份的静态 jsonOf 是同一个写法） */
    public String toJson(T item) { return PRETTY.toJson(item); }

    public Path dir() { return dir; }

    /** 某一份的文件；id 不合法时为 null（拼不出安全的文件名） */
    public Path fileOf(String id) {
        return dir != null && id != null && ID.matcher(id).matches() ? dir.resolve(id + ".json") : null;
    }

    /** 全部，按 id 排序。每次都先看目录有没有变 */
    public synchronized List<T> list() {
        reloadIfChanged();
        return new ArrayList<T>(items);
    }

    /** 上一次 {@link #list()} 时读不出来的文件和原因（「&lt;文件名&gt;: 原因」）；都读得出来是空表 */
    public synchronized List<String> problems() {
        reloadIfChanged();
        return new ArrayList<String>(problems);
    }

    public T get(String id) {
        if (id == null) return null;
        for (T item : list()) if (id.equals(idOf(item))) return item;
        return null;
    }

    /** 存一份：先校验，有问题就不写、把问题逐条报出来；写之前规范化、盖上更新时间（{@link #touch}） */
    public synchronized void save(T item) throws IOException {
        if (dir == null) throw new IOException("没有" + kind + "目录：这份工具不是由插件建出来的");
        List<String> wrong = validate(item);
        if (!wrong.isEmpty()) throw new IOException(kind + "不合规，没有保存：\n" + join(wrong));
        T clean = normalize(item);
        touch(clean);
        Files.createDirectories(dir);
        AtomicFiles.writeText(fileOf(idOf(clean)), PRETTY.toJson(clean) + "\n", StandardCharsets.UTF_8);
        stamp = null;   // 下一次 list() 重读
    }

    /** 删掉一份；没有这份返回 false。只删自己目录里、文件名就是 &lt;id&gt;.json 的那一个 */
    public synchronized boolean remove(String id) throws IOException {
        Path file = fileOf(id);
        if (file == null || !Files.isRegularFile(file)) return false;
        Files.delete(file);
        stamp = null;
        return true;
    }

    // ==================== 读 ====================

    private void reloadIfChanged() {
        String now = directoryStamp();
        if (now.equals(stamp)) return;
        stamp = now;
        List<T> loaded = new ArrayList<T>();
        List<String> bad = new ArrayList<String>();
        boolean notRead = false;
        if (dir != null && Files.isDirectory(dir)) {
            for (Path file : jsonFiles()) notRead |= loadOne(file, loaded, bad);
        }
        items = Collections.unmodifiableList(loaded);
        problems = Collections.unmodifiableList(bad);
        // 有文件只是这一回没读到（被别的程序占着、线程正被打断……），不是内容坏了：不记住这个结果，下一次 list() 再读。
        // 记住的话，一份好好的档案会一直「读不出来」，直到目录里有了别的变化
        if (notRead) stamp = null;
    }

    /** 读一份文件。@return 是不是「这一回没读到」（I/O 上的事，要重试）；内容有问题的（不是 JSON、不合规、id 对不上）不算 */
    private boolean loadOne(Path file, List<T> into, List<String> bad) {
        String name = file.getFileName().toString();
        String id = name.substring(0, name.length() - ".json".length());
        byte[] bytes;
        try {
            long size = Files.size(file);
            if (size > maxFileBytes) { bad.add(name + ": 超过 " + maxFileBytes / 1024 + " KB，不是一份" + kind); return false; }
            bytes = Files.readAllBytes(file);
        } catch (IOException | RuntimeException unreadable) {
            bad.add(name + ": 读不出来（" + unreadable.getMessage() + "）");
            return true;
        }
        try {
            T item = parse(new String(bytes, StandardCharsets.UTF_8));
            if (item == null) { bad.add(name + ": 是空的"); return false; }
            List<String> wrong = new ArrayList<String>(loadProblems(item));
            if (!id.equals(idOf(item))) wrong.add("文件名是 " + name + "，里面的 id 是「" + idOf(item) + "」");
            if (!wrong.isEmpty()) { bad.add(name + ": " + join(wrong)); return false; }
            into.add(normalize(item));
            return false;
        } catch (IOException | RuntimeException broken) {
            bad.add(name + ": 读不出来（" + broken.getMessage() + "）");
            return false;
        }
    }

    private String directoryStamp() {
        List<Path> files = jsonFiles();
        if (files == null) return "unreadable:" + System.nanoTime();
        StringBuilder sb = new StringBuilder();
        for (Path p : files) {
            try {
                BasicFileAttributes attrs = Files.readAttributes(p, BasicFileAttributes.class);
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
            for (Iterator<Path> it = walk.iterator(); it.hasNext(); ) {
                Path p = it.next();
                if (p.getFileName().toString().endsWith(".json")) files.add(p);
            }
        } catch (IOException | RuntimeException unreadable) { return null; }
        Collections.sort(files);
        return files;
    }

    static String join(List<String> items) {
        StringBuilder sb = new StringBuilder();
        for (String item : items) sb.append("- ").append(item).append('\n');
        return sb.toString().trim();
    }
}
