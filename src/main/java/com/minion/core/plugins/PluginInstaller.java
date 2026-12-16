package com.minion.core.plugins;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipInputStream;

/**
 * 本地／内网插件安装器。版本目录隔离；先校验并写暂存目录，再原子替换元数据，
 * 任一步失败均保留旧版本。不会在依赖解析或安装过程中访问互联网。
 */
public final class PluginInstaller {

    public static final class Installed {
        public final String name, market, version;
        public final boolean enabled;
        public final Path cacheDir;

        Installed(String name, String market, String version, boolean enabled, Path cacheDir) {
            this.name = name;
            this.market = market;
            this.version = version;
            this.enabled = enabled;
            this.cacheDir = cacheDir;
        }
    }

    /** 单个插件的只读健康报告；healthy=false 时插件不应被视为可可靠使用。 */
    public static final class Health {
        public final String name;
        public final String version;
        public final boolean enabled;
        public final List<String> issues;
        /** WP16：因为用户配置不齐 / 不对而不健康时，说明缺什么、怎么补的那一句（同时在 issues 里）；没有 = null */
        public final String configProblem;
        /** WP16 第 5 条：不算不健康、但要说一声的（数据目录被新版本用过、超过警戒线）；没有 = 空表 */
        public final List<String> notes;

        Health(String name, String version, boolean enabled, List<String> issues) {
            this(name, version, enabled, issues, null, java.util.Collections.<String>emptyList());
        }

        Health(String name, String version, boolean enabled, List<String> issues, String configProblem) {
            this(name, version, enabled, issues, configProblem, java.util.Collections.<String>emptyList());
        }

        Health(String name, String version, boolean enabled, List<String> issues, String configProblem, List<String> notes) {
            this.name = name;
            this.version = version;
            this.enabled = enabled;
            this.issues = java.util.Collections.unmodifiableList(new ArrayList<String>(issues));
            this.configProblem = configProblem;
            this.notes = java.util.Collections.unmodifiableList(new ArrayList<String>(notes));
        }

        public boolean healthy() { return issues.isEmpty(); }

        public String text() {
            return name + "@" + version + " [" + (enabled ? "启用" : "停用") + "] "
                    + (healthy() ? "健康" : "异常：" + String.join("；", issues)) + notesText();
        }

        /** 提醒那一段（带前面的分号）；没有提醒 = 空串 */
        public String notesText() {
            return notes.isEmpty() ? "" : "；提醒：" + String.join("；", notes);
        }
    }

    private final Path cacheRoot;
    private final Path installedFile;
    private final PluginMarketplace market;
    /** 企业离线验签的受信公钥目录：<jarDir>/.minion/trusted-keys */
    private final Path trustedKeysDir;
    /** plugins.requireSignature：true = 没有受信公钥签名的包一律不装、不装载 */
    private final boolean requireSignature;
    /** 压缩包条目名既没打 UTF-8 标记、又解不出 UTF-8 时（Win7 资源管理器压的包用系统代码页）退回的字符集 */
    private Charset archiveFallbackCharset = Charset.defaultCharset();
    /** 最近一次装成功的插件名（离线包导入后调用方据此重载、请求批准） */
    private String lastInstalled;
    /** 已解析插件树的锁文件：<jarDir>/.minion/plugins/plugins-lock.json */
    private final PluginLock lock;
    /** WP16：插件用户配置的存储（界面、无界面、SDK 同一份）；null = 这里没有接（声明了 userConfig 的插件不装载） */
    private final PluginConfigStore configStore;
    /** WP16 第 5 条：插件数据目录的存储（与只读的版本缓存分开）；null = 这里没有接（声明了 pluginData 的插件不装载） */
    private final PluginDataStore dataStore;

    /** 离线包导入进缓存时登记的来源名（设置页据此把来源显示成 ZIP，2026-12-07 W9） */
    public static final String ARCHIVE_MARKET = "zip";
    static final long MAX_ARCHIVE_BYTES = 256L * 1024 * 1024;
    static final long MAX_ARCHIVE_TOTAL_BYTES = 256L * 1024 * 1024;
    static final long MAX_ARCHIVE_ENTRY_BYTES = 64L * 1024 * 1024;
    static final int MAX_ARCHIVE_FILES = 4096;

    /** 不接用户配置的存储：声明了 {@code userConfig} 的插件按「这里没有接入配置存储」不装载（{@link #configStore()} 是 null）。
     *  要用用户配置的装配方必须显式给出密钥库的模式或存储——不在这里替它猜（{@code secret.store.v2=false} 是应急回退，
     *  按 v2 打开密钥库会把旧条目迁走，DPAPI 不可用的机器上还会直接失败） */
    public PluginInstaller(Path jarDir, PluginMarketplace market) {
        this(jarDir, market, false, (PluginConfigStore) null);
    }

    public PluginInstaller(Path jarDir, PluginMarketplace market, boolean requireSignature) {
        this(jarDir, market, requireSignature, (PluginConfigStore) null);
    }

    /** 接上用户配置的存储：密钥库的模式按配置给（正式装配传 {@code Config.secretStoreV2}；用户配置的敏感项和别的凭据共用那一个密钥库） */
    public PluginInstaller(Path jarDir, PluginMarketplace market, boolean requireSignature, boolean secretStoreV2) {
        this(jarDir, market, requireSignature, PluginConfigStore.create(jarDir, secretStoreV2));
    }

    /** 同上，直接给用户配置的存储（测试注入；null = 不接，声明了 userConfig 的插件不装载）。数据目录的存储按程序目录装配 */
    public PluginInstaller(Path jarDir, PluginMarketplace market, boolean requireSignature, PluginConfigStore configStore) {
        this(jarDir, market, requireSignature, configStore, PluginDataStore.create(jarDir));
    }

    /** 用户配置与数据目录的存储都直接给（测试注入；null = 不接，声明了 userConfig / pluginData 的插件不装载） */
    public PluginInstaller(Path jarDir, PluginMarketplace market, boolean requireSignature, PluginConfigStore configStore,
            PluginDataStore dataStore) {
        Path plugins = jarDir.resolve(".minion").resolve("plugins");
        this.cacheRoot = plugins.resolve("cache");
        this.installedFile = plugins.resolve("installed_plugins.json");
        this.market = market;
        this.trustedKeysDir = jarDir.resolve(".minion").resolve("trusted-keys");
        this.requireSignature = requireSignature;
        this.lock = new PluginLock(plugins);
        this.configStore = configStore;
        this.dataStore = dataStore;
    }

    public Path cacheRoot() { return cacheRoot; }
    /** WP16：用户配置的存储；null = 没接 */
    public PluginConfigStore configStore() { return configStore; }
    /** WP16 第 5 条：插件数据目录的存储；null = 没接 */
    public PluginDataStore dataStore() { return dataStore; }
    public Path trustedKeysDir() { return trustedKeysDir; }
    public boolean requireSignature() { return requireSignature; }
    /** 锁文件路径（plugins-lock.json） */
    public Path lockFile() { return lock.file(); }

    /** 最近一次装成功的插件名（离线包导入时命令里给的是文件路径，调用方从这里拿插件名）；没装过 = null */
    public String lastInstalled() { return lastInstalled; }

    /** 压缩包条目名的备用字符集（默认系统代码页；测试显式指定，不依赖跑测试的机器） */
    void archiveFallbackCharset(Charset charset) { this.archiveFallbackCharset = charset; }

    public List<Installed> installed() {
        List<Installed> out = new ArrayList<Installed>();
        try {
            if (!Files.isRegularFile(installedFile)) return out;
            JsonElement parsed = JsonParser.parseString(
                    new String(Files.readAllBytes(installedFile), StandardCharsets.UTF_8));
            if (!parsed.isJsonArray()) return out;
            for (JsonElement e : parsed.getAsJsonArray()) {
                if (!e.isJsonObject()) continue;
                JsonObject o = e.getAsJsonObject();
                String name = primitive(o, "name");
                String ver = primitive(o, "version") == null ? "?" : primitive(o, "version");
                String mk = primitive(o, "market") == null ? "local" : primitive(o, "market");
                String dir = primitive(o, "dir");
                if (name == null || dir == null) continue;
                out.add(new Installed(name, mk, ver, enabledNames().contains(name), java.nio.file.Paths.get(dir)));
            }
        } catch (Exception ignored) {
            // health() 会对无法解析的元数据给出显式异常，而不是“没有插件”的健康假象。
        }
        return out;
    }

    public List<Health> health() {
        List<Health> reports = new ArrayList<Health>();
        try {
            if (Files.isRegularFile(installedFile)) {
                JsonElement parsed = JsonParser.parseString(new String(Files.readAllBytes(installedFile), StandardCharsets.UTF_8));
                if (!parsed.isJsonArray()) throw new IOException("installed_plugins.json 不是数组");
            }
        } catch (Exception e) {
            reports.add(new Health("<metadata>", "?", false,
                    java.util.Collections.singletonList("插件元数据不可读: " + e.getMessage())));
            return reports;
        }
        for (Installed installed : installed()) reports.add(inspect(installed));
        return reports;
    }

    public Health health(String pluginName) {
        for (Installed installed : installed()) if (installed.name.equals(pluginName)) return inspect(installed);
        return new Health(pluginName, "?", false, java.util.Collections.singletonList("未安装"));
    }

    private Health inspect(Installed installed) {
        List<String> issues = new ArrayList<String>();
        List<String> notes = new ArrayList<String>();
        String configProblem = null;
        List<Installed> installedNow = installed();
        Map<String, PluginLock.Entry> locked = lock.read();
        try {
            Path root = installed.cacheDir.toAbsolutePath().normalize();
            if (!root.startsWith(cacheRoot.toAbsolutePath().normalize()))
                issues.add("缓存目录越出插件缓存根目录");
            if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(root)) {
                issues.add("缓存目录缺失或是符号链接");
            } else {
                PluginManifest manifest = PluginManifest.load(root);
                if (!installed.name.equals(manifest.name)) issues.add("manifest 名称与安装记录不一致");
                if (!installed.version.equals(manifest.version)) issues.add("manifest 版本与安装记录不一致");
                issues.addAll(PluginPackageVerifier.verify(manifest, trustedKeysDir, requireSignature));
                // 依赖只看已安装的：装的时候已经解析过、装进了缓存，原市场源还在不在都不影响（2026-12-07 W8）
                for (Map.Entry<String, String> dependency : manifest.dependencies.entrySet()) {
                    Installed dep = named(installedNow, dependency.getKey());
                    if (dep == null)
                        issues.add("依赖 " + dependency.getKey() + " 未安装（/plugin install " + installed.name
                                + " 会按本地市场自动安装依赖）");
                    else if (!PluginVersion.satisfies(dep.version, dependency.getValue()))
                        issues.add("依赖 " + dependency.getKey() + " "
                                + PluginVersion.describeError(dep.version, dependency.getValue()));
                    else if (!dep.enabled)
                        issues.add("依赖 " + dependency.getKey() + " 已停用（/plugin enable " + dependency.getKey() + "）");
                }
                // WP15：脚本工具声明的必填环境变量在宿主里没有值——健康检查不通过（只报变量名，不报值）。
                // 声明本身不合规矩的在装载时已经报过，这里不重复
                for (ScriptToolDeclaration tool : PluginLoader.scriptToolsOf(root, installed.name, new ArrayList<String>())) {
                    List<String> missing = tool.missingEnv();
                    if (!missing.isEmpty())
                        issues.add("脚本工具 " + tool.toolName + " 的必填环境变量 " + String.join("、", missing)
                                + " 在宿主环境里没有值（装载时这项工具被跳过）");
                }
                PluginLock.Entry entry = locked.get(installed.name);
                if (entry != null && installed.version.equals(entry.version) && !entry.sha256.isEmpty()
                        && !entry.sha256.equals(PluginLock.packageSha256(root)))
                        issues.add("包内容与 plugins-lock.json 记录的摘要不一致（安装之后被改过；要用改过的内容请重新安装。"
                                + "插件要保存状态请写进 MINION_PLUGIN_DATA 指的数据目录，不要写进只读的版本缓存）");
                // WP16：声明了用户配置的插件，配置不齐 / 不对就不装载（整包，不部分加载）。只说缺什么、哪里不对，不说值
                String problem = userConfigProblem(installed.name, manifest);
                if (problem != null) {
                    issues.add(problem);
                    configProblem = problem;
                }
                // WP16 第 5 条：声明了数据目录的插件，目录不可用就不装载（整包，不部分加载）；回退 / 超过警戒线只是提醒
                if (manifest.persistentData) {
                    if (dataStore == null)
                        issues.add("插件 " + installed.name + " 声明了 pluginData，但这里没有接入数据目录存储，不装载");
                    else {
                        PluginDataStore.Check data = dataStore.check(installed.name, installed.version);
                        if (data.problem != null) issues.add(data.problem);
                        notes.addAll(data.notes);
                    }
                }
                // WP17：没声明 apiVersion 的旧包里有不认识的字段——只提醒（声明了 apiVersion 的在包校验里就是错误）
                notes.addAll(PluginApiContract.notes(manifest));
            }
        } catch (Exception e) {
            issues.add("manifest 或缓存不可读: " + e.getMessage());
        }
        return new Health(installed.name, installed.version, installed.enabled, issues, configProblem, notes);
    }

    /** 用户配置现在能不能用：能用或没声明 = null；不能用 = 一句说明（缺什么 / 哪里不对 / 怎么补） */
    private String userConfigProblem(String plugin, PluginManifest manifest) {
        PluginUserConfig schema;
        try {
            schema = manifest.userConfigSchema();
        } catch (IOException invalid) {
            return null;   // 声明本身不合规：包校验（PluginPackageVerifier）已经报过
        }
        if (schema == null || schema.fields.isEmpty()) return null;
        if (configStore == null) return "插件 " + plugin + " 声明了用户配置，但这里没有接入配置存储，不装载";
        return configStore.problem(plugin, schema);
    }

    private static Installed named(List<Installed> installed, String name) {
        for (Installed i : installed) if (i.name.equals(name)) return i;
        return null;
    }

    public java.util.Set<String> enabledNames() {
        java.util.Set<String> names = new java.util.LinkedHashSet<String>();
        try {
            JsonElement parsed = JsonParser.parseString(
                    new String(Files.readAllBytes(enabledFile()), StandardCharsets.UTF_8));
            if (parsed.isJsonObject() && parsed.getAsJsonObject().has("enabledPlugins")
                    && parsed.getAsJsonObject().get("enabledPlugins").isJsonArray())
                for (JsonElement e : parsed.getAsJsonObject().getAsJsonArray("enabledPlugins"))
                    if (e.isJsonPrimitive()) names.add(e.getAsString());
        } catch (Exception ignored) {
        }
        if (names.isEmpty()) {
            Path legacy = installedFile.getParent().resolve("enabled_plugins.txt");
            try {
                if (Files.isRegularFile(legacy))
                    for (String line : Files.readAllLines(legacy, StandardCharsets.UTF_8))
                        if (!line.trim().isEmpty()) names.add(line.trim());
            } catch (IOException ignored) {
            }
        }
        return names;
    }

    private Path enabledFile() { return installedFile.getParent().resolve("settings.json"); }

    /**
     * 从本地市场安装（2026-12-07 W8 起连同传递依赖一起）：缺的依赖按「被依赖的在前」的顺序自动装，
     * 循环依赖、版本冲突、缺依赖在动任何文件之前报清楚；任何一步失败，这一步之前的全部撤销。
     */
    public synchronized String install(String pluginName) {
        PluginManifest found = market.find(pluginName);
        if (found == null) return "未在本地市场找到插件: " + pluginName;
        if (!safeSegment(found.name) || !safeSegment(found.version) || !PluginVersion.valid(found.version))
            return "安装失败：插件名或版本无效（名称须为安全目录段，版本须为语义化版本）；已保留原版本";
        PluginDependencies.Plan plan;
        try {
            plan = resolve(found);
            // 动文件之前先把每个要装的源包都校验一遍
            for (PluginManifest source : plan.order)
                PluginPackageVerifier.requireValid(source, trustedKeysDir, requireSignature);
        } catch (IOException e) {
            return "安装失败：" + e.getMessage() + "；已保留原版本";
        }
        List<Source> sources = new ArrayList<Source>();
        for (PluginManifest source : plan.order) sources.add(new Source(source, null, marketNameOf(source)));
        return installPlan(sources, "", plan);
    }

    /** 解析一个插件的传递依赖（只看已安装的与本地市场里的）；依赖的插件名 / 版本不合规也在这里报 */
    private PluginDependencies.Plan resolve(PluginManifest root) throws IOException {
        PluginDependencies.Plan plan = PluginDependencies.resolve(root, sources());
        for (PluginManifest source : plan.order)
            if (!safeSegment(source.name) || !safeSegment(source.version) || !PluginVersion.valid(source.version))
                throw new IOException("依赖 " + source.name + " 的插件名或版本无效（名称须为安全目录段，版本须为语义化版本）");
        return plan;
    }

    /** 依赖解析怎么看「已安装的」与「本地市场里的」（只读：读安装记录和登记的市场；{@link PluginValidator} 也拿它解析依赖，不安装） */
    PluginDependencies.Sources sources() {
        final List<Installed> installedNow = installed();
        return new PluginDependencies.Sources() {
            @Override public String installedVersion(String name) {
                Installed found = named(installedNow, name);
                return found == null ? null : found.version;
            }

            @Override public PluginManifest installedManifest(String name) throws IOException {
                Installed found = named(installedNow, name);
                if (found == null) return null;
                try {
                    return PluginManifest.load(found.cacheDir);
                } catch (Exception broken) {
                    throw new IOException("依赖 " + name + " 的已安装版本读不出来（" + broken.getMessage()
                            + "）：先 /plugin health " + name + " 查看，或重装它");
                }
            }

            @Override public PluginManifest marketManifest(String name) { return market.find(name); }

            @Override public List<PluginManifest> allInstalled() {
                List<PluginManifest> out = new ArrayList<PluginManifest>();
                for (Installed i : installedNow)
                    try { out.add(PluginManifest.load(i.cacheDir)); } catch (Exception ignored) { }
                return out;
            }
        };
    }

    /** 事务里要装的一个插件：来源清单 + 市场名；离线包的直接给已经解好、校验过的目录 */
    private static final class Source {
        final PluginManifest manifest;
        final Path staged;
        final String market;
        Source(PluginManifest manifest, Path staged, String market) {
            this.manifest = manifest;
            this.staged = staged;
            this.market = market;
        }
    }

    /** 事务里落位的每一步：失败时按相反顺序撤销，全部成功才删备份 */
    private static final class Step {
        final Path target;
        /** 原来就有这个版本目录时，它被挪到了这里；null = 原来没有 */
        final Path backup;
        Step(Path target, Path backup) { this.target = target; this.backup = backup; }

        /**
         * 删备份只是收尾：删不掉（被占用之类）就把备份目录留着，不算安装失败。
         * 抛出去的话回滚面对的是一个已经写新了的锁文件和一份删了一半的备份（2026-12-09 审计 P1 #15）
         */
        void commit() {
            if (backup == null) return;
            try { deleteRecursively(backup); } catch (Exception ignored) { }
        }

        void undo() {
            try { deleteRecursively(target); } catch (Exception ignored) { }
            if (backup == null) return;
            try {
                if (Files.exists(backup, LinkOption.NOFOLLOW_LINKS) && !Files.exists(target, LinkOption.NOFOLLOW_LINKS))
                    Files.move(backup, target);
            } catch (Exception ignored) { }
        }
    }

    /**
     * 按解析好的顺序把一组插件装上（被依赖的在前，最后一个是要装的那个）。任何一步失败：这一步之前的
     * 全部撤销，安装记录与启用状态恢复到事务开始之前；全部成功才删备份、重写锁文件。
     *
     * @param note   写在「已安装 X@V（」后面的那一段（离线包的来源、验签、清单）
     * @param plan   依赖解析结果（自动装了哪些依赖、哪些依赖原先是停用的）；单装一个传 null
     */
    private String installPlan(List<Source> sources, String note, PluginDependencies.Plan plan) {
        byte[] metadataBefore = snapshot(installedFile), enabledBefore = snapshot(enabledFile());
        // 安装记录 / 启用状态读不出来就不开工：失败时没法把它们原样写回（2026-12-09 审计 P1 #15）。
        // 以前读不出来也当成“不存在”，回滚时直接把读不出来的那份文件删了
        if (metadataBefore == UNREADABLE || enabledBefore == UNREADABLE)
            return "安装失败：读不了当前的安装记录 / 启用状态（" + installedFile.getFileName() + " 被占用或没有权限），"
                    + "这次没有改动任何东西；处理后重试";
        List<Step> steps = new ArrayList<Step>();
        List<Path> cleanups = new ArrayList<Path>();
        Source root = sources.get(sources.size() - 1);
        try {
            for (Source source : sources) {
                Path staging = source.staged;
                if (staging == null) {
                    Path parent = cacheRoot.resolve(source.market).resolve(source.manifest.name);
                    staging = parent.resolve(".installing-" + UUID.randomUUID().toString());
                    cleanups.add(staging);
                    copyRecursively(source.manifest.dir, staging);
                }
                PluginManifest cached = PluginManifest.load(staging);
                if (!source.manifest.name.equals(cached.name) || !source.manifest.version.equals(cached.version))
                    throw new IOException("复制后的 manifest 名称或版本发生变化");
                PluginPackageVerifier.requireValid(cached, trustedKeysDir, requireSignature);
                Step step = place(cached, staging, source.market);
                steps.add(step);
                saveMetadata(cached.name, cached.version, step.target, source.market);
            }
            List<String> notes = new ArrayList<String>();
            for (Source source : sources)
                if (!enabledNames().contains(source.manifest.name)) {
                    String enabled = setEnabled(source.manifest.name, true);
                    if (!enabled.startsWith("已启用")) notes.add(enabled);
                }
            // 依赖已安装、版本也对，只是被停用过：这次要用它，启用并说明
            if (plan != null)
                for (String name : plan.reused)
                    if (!enabledNames().contains(name)) {
                        setEnabled(name, true);
                        notes.add("已启用原先停用的依赖 " + name);
                    }
            // 先写锁文件，再删备份（2026-12-09 审计 P1 #15）：以前反过来——锁文件写不进去时备份已经删了，
            // 回滚把新版本目录删掉之后旧版本无处可恢复，回的那句“已保留原版本”是假的
            writeLock();
            for (Step step : steps) step.commit();
            lastInstalled = root.manifest.name;
            Health health = health(root.manifest.name);
            StringBuilder out = new StringBuilder("已安装 ").append(root.manifest.name).append('@')
                    .append(root.manifest.version).append("（").append(note).append("缓存隔离目录 ")
                    .append(cacheRoot.resolve(root.market).resolve(root.manifest.name).resolve(root.manifest.version))
                    .append("；").append(health.healthy() ? "健康检查通过" + health.notesText() : health.text());
            if (plan != null && !plan.dependencyLabels().isEmpty())
                out.append("；自动安装了依赖 ").append(String.join("、", plan.dependencyLabels()));
            for (String extra : notes) out.append("；").append(extra);
            return out.append("）").toString();
        } catch (Exception e) {
            for (int i = steps.size() - 1; i >= 0; i--) steps.get(i).undo();
            restore(installedFile, metadataBefore);
            restore(enabledFile(), enabledBefore);
            return "安装失败: " + (e.getMessage() == null ? e.toString() : e.getMessage()) + "；已保留原版本";
        } finally {
            for (Path path : cleanups)
                try { if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) deleteRecursively(path); } catch (Exception ignored) { }
        }
    }

    /** 把校验过的暂存目录换成正式版本目录：原来就有这个版本时先挪到备份（事务成功后才删）；搬不进去就地恢复 */
    private Step place(PluginManifest cached, Path staging, String marketName) throws IOException {
        Path parent = cacheRoot.resolve(marketName).resolve(cached.name);
        Path target = parent.resolve(cached.version);
        Files.createDirectories(parent);
        Path backup = null;
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            backup = parent.resolve(".backup-" + UUID.randomUUID().toString());
            Files.move(target, backup);
        }
        try {
            Files.move(staging, target);
        } catch (IOException moveFailed) {
            if (backup != null)
                try { Files.move(backup, target); } catch (IOException restoreFailed) { moveFailed.addSuppressed(restoreFailed); }
            throw moveFailed;
        }
        return new Step(target, backup);
    }

    /** 文件读不出来时的占位：与“不存在”区分开（按引用比较）——事务开始前读不出来的，回滚时不碰它 */
    private static final byte[] UNREADABLE = new byte[0];

    /** 文件的当前内容（不存在 = null；读不出来 = {@link #UNREADABLE}），事务失败时原样写回 */
    private static byte[] snapshot(Path file) {
        if (!Files.isRegularFile(file)) return null;
        try { return Files.readAllBytes(file); }
        catch (IOException unreadable) { return UNREADABLE; }
    }

    private static void restore(Path file, byte[] content) {
        if (content == UNREADABLE) return;   // 事务开始前就读不出来：别碰它，更不能删
        try {
            if (content == null) Files.deleteIfExists(file);
            else writeAtomically(file, content);
        } catch (Exception ignored) { }
    }

    /** 按当前的安装记录重写锁文件：版本、来源、包级摘要、对各依赖的版本约束 */
    private void writeLock() throws IOException {
        List<PluginLock.Entry> entries = new ArrayList<PluginLock.Entry>();
        for (Installed i : installed()) {
            String sha256 = "";
            Map<String, String> requires = java.util.Collections.<String, String>emptyMap();
            try {
                requires = PluginManifest.load(i.cacheDir).dependencies;
                sha256 = PluginLock.packageSha256(i.cacheDir);
            } catch (Exception unreadable) { }
            entries.add(new PluginLock.Entry(i.name, i.version, i.market, sha256, requires));
        }
        lock.write(entries);
    }

    /** 锁文件写不进去不算安装失败：返回一句提醒（空串 = 正常） */
    private String refreshLock() {
        try {
            writeLock();
            return "";
        } catch (IOException e) {
            return "（plugins-lock.json 没能更新: " + e.getMessage() + "）";
        }
    }

    /**
     * 单包离线导入（2026-12-07 W8）：把 .zip 解到缓存根下的暂存目录，包名、版本、完整性清单、数字签名、依赖
     * 全部通过后才原子换成正式版本目录；任何一步失败都不留半截安装。压缩包里要么只有一个插件目录，
     * 要么 .minion-plugin/plugin.json 就在压缩包的根上；离线包必须带 plugin.json（写明 name 与 version）。
     * 依赖不会联网解析：须已安装，或在本地市场里。
     */
    public synchronized String installArchive(Path archive) {
        if (archive == null || !Files.isRegularFile(archive))
            return "离线包不存在: " + archive + "（/plugin install <包.zip>）";
        Path zip = archive.toAbsolutePath().normalize();
        Path staging = null;
        try {
            if (Files.size(zip) > MAX_ARCHIVE_BYTES)
                return "安装失败：离线包超过 " + describeBytes(MAX_ARCHIVE_BYTES) + "；已保留原版本";
            staging = Files.createDirectories(cacheRoot).resolve(".staging-" + UUID.randomUUID().toString());
            Extracted extracted = extract(zip, staging);
            Path root = extracted.root;
            if (!Files.isRegularFile(root.resolve(".minion-plugin").resolve("plugin.json")))
                throw new IOException("离线包里没有 .minion-plugin/plugin.json（离线包必须写明 name 与 version）");
            PluginManifest manifest = PluginManifest.load(root);
            if (!safeSegment(manifest.name) || !safeSegment(manifest.version) || !PluginVersion.valid(manifest.version))
                throw new IOException("插件名或版本无效（名称须为安全目录段，版本须为语义化版本）");
            PluginPackageVerifier.requireValid(manifest, trustedKeysDir, requireSignature);
            PluginDependencies.Plan plan = resolve(manifest);
            PluginSignature.Status signature = PluginSignature.verify(root, trustedKeysDir);
            String note = "离线包 " + zip + "；" + extracted.files + " 个文件；验签: "
                    + (signature.verified() ? "通过（" + signature.detail + "）" : signature.detail)
                    + (manifest.integrity.isEmpty() ? "；未提供 integrity 清单"
                            : "；integrity 清单 " + manifest.integrity.size() + " 项全部核对通过") + "；";
            List<Source> sources = new ArrayList<Source>();
            for (PluginManifest source : plan.order)
                sources.add(source == manifest ? new Source(manifest, root, ARCHIVE_MARKET)
                        : new Source(source, null, marketNameOf(source)));
            return installPlan(sources, note, plan);
        } catch (IOException e) {
            return "安装失败（离线包校验）: " + e.getMessage() + "；已保留原版本";
        } catch (Exception e) {
            return "安装失败（离线包校验）: " + (e.getMessage() == null ? e.toString() : e.getMessage()) + "；已保留原版本";
        } finally {
            try { if (staging != null && Files.exists(staging, LinkOption.NOFOLLOW_LINKS)) deleteRecursively(staging); }
            catch (Exception ignored) { }
        }
    }

    /** 解压结果：插件根目录（暂存目录本身，或它下面唯一的那个子目录）与文件数 */
    /** 解压结果：插件根目录（暂存目录本身，或它下面唯一的那个子目录）与文件数。能力补齐 WP18：作者用的包体检（{@link PluginValidator}）也经它读离线包 */
    static final class Extracted {
        final Path root;
        final int files;
        Extracted(Path root, int files) { this.root = root; this.files = files; }
    }

    /** 先按 UTF-8 解条目名；解不出（没打 UTF-8 标记的系统代码页包）就清掉暂存目录，按备用字符集重来一遍。
     *  能力补齐 WP18 起包级可见：{@link PluginValidator} 体检离线包时走同一个解压例程（路径穿越、重名、大小上限一个口径） */
    Extracted extract(Path zip, Path staging) throws IOException {
        try {
            return extract(zip, staging, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException malformedName) {
            deleteRecursively(staging);
            Files.createDirectories(staging);
            return extract(zip, staging, archiveFallbackCharset);
        }
    }

    /**
     * 安全解压：只建普通文件和目录（不建链接）；拒绝路径穿越、绝对路径、反斜杠、冒号、Windows 不允许的字符、
     * 重复条目与大小写重名；限制条目数、单文件大小、解压后总大小（防压缩炸弹）。
     */
    private Extracted extract(Path zip, Path staging, Charset charset) throws IOException {
        Map<String, String> casing = new LinkedHashMap<String, String>();   // 小写路径 → 第一次出现的写法
        java.util.Set<String> files = new java.util.HashSet<String>();
        int count = 0, fileCount = 0;
        long total = 0;
        try (ZipInputStream in = new ZipInputStream(
                new java.io.BufferedInputStream(Files.newInputStream(zip), 64 * 1024), charset)) {
            java.util.zip.ZipEntry entry;
            byte[] buffer = new byte[64 * 1024];
            while ((entry = in.getNextEntry()) != null) {
                String name = entry.getName();
                boolean directory = name.endsWith("/");
                String relative = directory ? name.substring(0, name.length() - 1) : name;
                String problem = entryProblem(relative);
                if (problem != null) throw new IOException("压缩包条目 " + name + " " + problem);
                if (++count > MAX_ARCHIVE_FILES)
                    throw new IOException("压缩包里的条目超过 " + MAX_ARCHIVE_FILES + " 个");
                // 文件对文件：同名（不分大小写）重复；目录对目录的大小写冲突由 registerCasing 报
                boolean duplicateFile = !directory && !files.add(relative.toLowerCase(Locale.ROOT));
                if (duplicateFile) throw new IOException("压缩包里有重复条目或大小写重名: " + name);
                registerCasing(casing, relative);
                Path target = staging.resolve(relative).normalize();
                if (!target.startsWith(staging) || target.equals(staging))
                    throw new IOException("压缩包条目 " + name + " 越出了暂存目录");
                if (directory) {
                    ensureDirectory(target, name);
                    continue;
                }
                if (entry.getSize() > MAX_ARCHIVE_ENTRY_BYTES)
                    throw new IOException("压缩包条目 " + name + " 超过 " + describeBytes(MAX_ARCHIVE_ENTRY_BYTES));
                ensureDirectory(target.getParent(), name);
                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("压缩包里同一路径既是文件又是目录: " + name);
                fileCount++;
                try (java.io.OutputStream out = Files.newOutputStream(target)) {
                    int read;
                    long written = 0;
                    while ((read = in.read(buffer)) >= 0) {
                        if (read == 0) continue;
                        written += read;
                        total += read;
                        if (written > MAX_ARCHIVE_ENTRY_BYTES)
                            throw new IOException("压缩包条目 " + name + " 超过 " + describeBytes(MAX_ARCHIVE_ENTRY_BYTES));
                        if (total > MAX_ARCHIVE_TOTAL_BYTES)
                            throw new IOException("压缩包解压后超过 " + describeBytes(MAX_ARCHIVE_TOTAL_BYTES));
                        out.write(buffer, 0, read);
                    }
                }
            }
        }
        if (Files.isRegularFile(staging.resolve(".minion-plugin").resolve("plugin.json")))
            return new Extracted(staging, fileCount);
        List<Path> children = new ArrayList<Path>();
        try (java.nio.file.DirectoryStream<Path> stream = Files.newDirectoryStream(staging)) {
            for (Path child : stream) children.add(child);
        }
        if (children.size() == 1 && Files.isDirectory(children.get(0), LinkOption.NOFOLLOW_LINKS)
                && !Files.isSymbolicLink(children.get(0)))
            return new Extracted(children.get(0), fileCount);
        throw new IOException("压缩包里须只有一个插件目录（或 .minion-plugin/plugin.json 在压缩包的根上）");
    }

    /** 建目录；它或它的哪一级上级已经是文件 = 压缩包里同一路径既当文件又当目录 */
    private static void ensureDirectory(Path dir, String entryName) throws IOException {
        try {
            Files.createDirectories(dir);
        } catch (java.nio.file.FileAlreadyExistsException isFile) {
            throw new IOException("压缩包里同一路径既是文件又是目录: " + entryName);
        }
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("压缩包里同一路径既是文件又是目录: " + entryName);
    }

    /** 同一个路径（含每一级目录）只能有一种大小写写法：Windows 不分大小写，a.md 与 A.md 会互相覆盖 */
    private static void registerCasing(Map<String, String> casing, String relative) throws IOException {
        String[] segments = relative.split("/");
        StringBuilder path = new StringBuilder();
        for (String segment : segments) {
            if (path.length() > 0) path.append('/');
            path.append(segment);
            String seen = casing.put(path.toString().toLowerCase(Locale.ROOT), path.toString());
            if (seen != null && !seen.equals(path.toString()))
                throw new IOException("压缩包里有大小写重名: " + seen + " 与 " + path);
        }
    }

    /** 条目名不合规时返回原因（合规返回 null）：在 Windows 上落不了盘、或者能越出暂存目录的写法都拒 */
    private static String entryProblem(String relative) {
        if (relative.isEmpty()) return "名字为空";
        if (relative.indexOf('\\') >= 0) return "用了反斜杠分隔符";
        if (relative.startsWith("/")) return "是绝对路径";
        for (String segment : relative.split("/", -1)) {
            if (segment.isEmpty()) return "含空路径段";
            if (".".equals(segment) || "..".equals(segment)) return "含 . 或 .. 路径段（路径穿越）";
            if (segment.indexOf(':') >= 0) return "含冒号（盘符 / 备用数据流）";
            if (segment.endsWith(".") || segment.endsWith(" ")) return "以点或空格结尾";
            for (int i = 0; i < segment.length(); i++) {
                char c = segment.charAt(i);
                if (c < 0x20 || c == 0x7F || c == '<' || c == '>' || c == '"' || c == '|' || c == '?' || c == '*')
                    return "含 Windows 不允许的字符";
            }
        }
        return null;
    }

    private static String describeBytes(long bytes) {
        return (bytes / (1024 * 1024)) + " MiB";
    }

    public synchronized String uninstall(String pluginName) {
        List<JsonObject> kept = new ArrayList<JsonObject>();
        boolean removed = false;
        for (Installed i : installed()) {
            if (i.name.equals(pluginName)) { removed = true; continue; }
            kept.add(record(i));
        }
        if (!removed) return "未安装: " + pluginName;
        List<String> dependents = new ArrayList<String>();
        for (PluginManifest other : sources().allInstalled())
            if (other.dependencies.containsKey(pluginName)) dependents.add(other.name);
        try {
            writeMetadata(kept);
        } catch (Exception e) {
            return "卸载失败（元数据未更新）: " + e.getMessage();
        }
        // 成功的提示在 try 之外拼：以前它拼在 try 里，Windows 上路径里的 * 让它抛异常，
        // 结果元数据明明更新了却回报「卸载失败（元数据未更新）」（2026-12-07 W8 修）
        String outcome = "已卸载 " + pluginName + "（缓存目录、用户配置与数据目录都保留，重装可以恢复；彻底清理请手动删除 "
                + cacheRoot + java.io.File.separator + "<市场名>" + java.io.File.separator + pluginName
                + "，配置与密钥用 /plugin config purge " + pluginName + " 清除，数据目录用 /plugin data purge " + pluginName + " 清除）";
        return outcome + (dependents.isEmpty() ? "" : "；注意：已安装的 " + String.join("、", dependents)
                + " 依赖它，它们会因「依赖未安装」不再装载（重装它们会自动把 " + pluginName + " 装回来）")
                + refreshLock();
    }

    public synchronized String setEnabled(String pluginName, boolean enabled) {
        java.util.Set<String> names = enabledNames();
        if (enabled) names.add(pluginName); else names.remove(pluginName);
        try {
            JsonObject root = new JsonObject();
            JsonArray arr = new JsonArray();
            for (String n : names) arr.add(n);
            root.add("enabledPlugins", arr);
            writeAtomically(enabledFile(), root.toString().getBytes(StandardCharsets.UTF_8));
            // 只报落盘结果；重载与「下一轮生效」的说明由 PluginControl 接上重载后补（2026-12-07 W8）
            String done = (enabled ? "已启用 " : "已停用 ") + pluginName;
            // WP17：启用一个装着的、但不健康的包（宿主版本 / API 不匹配……）——当场说清它为什么还是不会装载
            if (enabled && named(installed(), pluginName) != null) {
                Health health = health(pluginName);
                if (!health.healthy()) return done + "；" + health.text();
            }
            return done;
        } catch (Exception e) {
            return "写入启用状态失败: " + e.getMessage();
        }
    }

    public synchronized String rollback(String pluginName) {
        List<Installed> all = installed();
        Installed current = null;
        for (Installed i : all) if (i.name.equals(pluginName)) { current = i; break; }
        if (current == null) return "未安装: " + pluginName;
        List<String> versions;
        try {
            versions = versionsOf(current);
        } catch (IOException e) {
            return "读取版本目录失败: " + e.getMessage();
        }
        int idx = versions.indexOf(current.version);
        if (idx <= 0) return "无更早版本可回退（当前 " + current.version + "）";
        String previous = versions.get(idx - 1);
        Path previousDir = current.cacheDir.getParent().resolve(previous);
        try {
            PluginManifest previousManifest = PluginManifest.load(previousDir);
            PluginPackageVerifier.requireValid(previousManifest, trustedKeysDir, requireSignature);
            saveMetadata(current.name, previous, previousDir, current.market);
            String lockNote = refreshLock();
            Health health = health(current.name);
            return "已回退 " + pluginName + ": " + current.version + " → " + previous + lockNote
                    + (health.healthy() ? health.notesText() : "；" + health.text());
        } catch (Exception e) {
            return "回退失败（已保留当前版本）: " + e.getMessage();
        }
    }

    /**
     * 缓存里有没有比当前版本更早的版本可以回退（2026-12-07 W9：设置页的「回退上一版本」按钮据此置灰）。
     * 只读版本目录，不校验那个版本还能不能用——能不能回退以 {@link #rollback} 的结果为准。
     */
    public boolean hasEarlierVersion(String pluginName) {
        Installed current = named(installed(), pluginName);
        if (current == null) return false;
        try {
            return versionsOf(current).indexOf(current.version) > 0;
        } catch (IOException unreadable) {
            return false;
        }
    }

    /** 一个插件的缓存版本目录里的全部版本（跳过符号链接与点开头的目录），按版本从旧到新排 */
    private static List<String> versionsOf(Installed current) throws IOException {
        Path versionsRoot = current.cacheDir.getParent();
        List<String> versions = new ArrayList<String>();
        try (java.nio.file.DirectoryStream<Path> stream = Files.newDirectoryStream(versionsRoot)) {
            for (Path p : stream)
                if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(p)
                        && !p.getFileName().toString().startsWith(".")) versions.add(p.getFileName().toString());
        }
        versions.sort((a, b) -> {
            if (PluginVersion.valid(a) && PluginVersion.valid(b)) return PluginVersion.compare(a, b);
            return a.compareTo(b);
        });
        return versions;
    }

    private void saveMetadata(String name, String version, Path dir, String marketName) throws IOException {
        List<JsonObject> rows = new ArrayList<JsonObject>();
        for (Installed i : installed()) if (!i.name.equals(name)) rows.add(record(i));
        JsonObject fresh = new JsonObject();
        fresh.addProperty("name", name);
        fresh.addProperty("version", version);
        fresh.addProperty("market", marketName);
        fresh.addProperty("dir", dir.toString());
        rows.add(fresh);
        writeMetadata(rows);
    }

    private static JsonObject record(Installed i) {
        JsonObject o = new JsonObject();
        o.addProperty("name", i.name);
        o.addProperty("version", i.version);
        o.addProperty("market", i.market);
        o.addProperty("dir", i.cacheDir.toString());
        return o;
    }

    private void writeMetadata(List<JsonObject> rows) throws IOException {
        JsonArray arr = new JsonArray();
        for (JsonObject o : rows) arr.add(o);
        writeAtomically(installedFile, arr.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static void writeAtomically(Path file, byte[] content) throws IOException {
        Files.createDirectories(file.getParent());
        Path temporary = file.resolveSibling(file.getFileName().toString() + ".tmp-" + UUID.randomUUID().toString());
        try {
            Files.write(temporary, content);
            try {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static String primitive(JsonObject object, String key) {
        return object.has(key) && object.get(key).isJsonPrimitive() ? object.get(key).getAsString() : null;
    }

    static boolean safeSegment(String value) {
        return value != null && value.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}")
                && !".".equals(value) && !"..".equals(value);
    }

    private static String marketNameOf(PluginManifest m) {
        return m.dir == null || m.dir.getParent() == null || m.dir.getParent().getFileName() == null
                ? "local" : m.dir.getParent().getFileName().toString();
    }

    private static void copyRecursively(final Path from, final Path to) throws IOException {
        Files.walkFileTree(from, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs)
                    throws IOException {
                if (Files.isSymbolicLink(dir)) throw new IOException("不允许复制目录符号链接: " + from.relativize(dir));
                Files.createDirectories(to.resolve(from.relativize(dir).toString()));
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
                    throws IOException {
                if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("不允许复制符号链接或非普通文件: " + from.relativize(file));
                Path dest = to.resolve(from.relativize(file).toString());
                Files.createDirectories(dest.getParent());
                Files.copy(file, dest, StandardCopyOption.REPLACE_EXISTING);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static void deleteRecursively(Path dir) throws IOException {
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) return;
        Files.walkFileTree(dir, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
                    throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path d, IOException e)
                    throws IOException {
                if (e != null) throw e;
                Files.delete(d);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
