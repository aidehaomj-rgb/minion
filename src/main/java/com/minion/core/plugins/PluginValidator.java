package com.minion.core.plugins;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.security.ProjectTrustStore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * 作者用的包体检（能力补齐 WP18，2026-12-17）：{@code minion plugin validate <目录|zip>} 背后的那一套（SDK 宿主也可以直接调）。
 * 一个包拿进来，不安装、不启用、不执行任何脚本、不连接任何服务，回答三件事：
 * <ol>
 *   <li><b>装不装得上</b>——同一道包校验（{@link PluginPackageVerifier}：manifest、符号链接、字节码缓存、integrity、数字签名、
 *       {@code userConfig} / {@code pluginData} 声明、宿主 / API 契约）；离线包走安装器同一个解压例程。</li>
 *   <li><b>合不合打包脚本的规矩</b>——{@code plugins/build_offline_plugins.py} 打包前查的那几条（目录名、版本号、脚本工具声明、
 *       技能 / 命令 / 子代理的 frontmatter）在这里逐条对齐。**改脚本的时候要同步改这里**（见 {@link #authorProblems}）。
 *       依赖声明先查写法，再用安装器同一个解析器对着这台机器的已安装插件和登记的市场解一遍（只读，见 {@link #resolveDependencies}）。</li>
 *   <li><b>装上去之后会怎样</b>——在临时目录里用真实的装载器空跑一遍：信任库是空的，所以可执行能力全部列成「待批准」；
 *       技能、命令、子代理、脚本工具、Hook、MCP 各有几项、装载时会跳过什么都照实报。空跑只在临时目录里写东西
 *       （数据目录、必填配置的占位值），跑完就删，程序目录下的安装、配置、信任库一概不碰。</li>
 * </ol>
 * 输出里不出现敏感值：用户配置只列配置项的名字、类型和是不是敏感项；脚本工具 / MCP 的 env、headers 只出现名字。
 * 没有签名时明确说一句：integrity 只证明包里的内容和清单一致，不证明是谁发布的。
 */
public final class PluginValidator {
    private PluginValidator() { }

    /** 打包脚本的 TOOL_NAME */
    private static final Pattern TOOL_NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_]{0,39}");
    /** 打包脚本的 SEMVER：X.Y.Z，可带 -预发布；不省略段、没有前导零、没有 +构建信息（minion 装包时认得更宽，打包脚本只认这个） */
    private static final Pattern STRICT_SEMVER =
            Pattern.compile("(0|[1-9]\\d*)\\.(0|[1-9]\\d*)\\.(0|[1-9]\\d*)(?:-[0-9A-Za-z.-]+)?");
    /** 打包脚本认的运行时 */
    private static final Set<String> RUNTIMES =
            Collections.unmodifiableSet(new HashSet<String>(Arrays.asList("python", "cmd", "powershell", "bash")));
    /** 打包脚本：一个插件的 tools/ 下最多 16 个声明 */
    static final int MAX_TOOL_DECLARATIONS = 16;

    /** 体检结论。{@link #valid()} = 没有不合格的地方；提醒和概要不影响结论 */
    public static final class Report {
        public final String name;
        public final String version;
        /** 不合格：装不上，或者装上去之后会被跳过 */
        private final List<String> errors;
        /** 提醒：不影响装，但发布前该知道 */
        private final List<String> notices;
        /** 概要：它声明了什么、空跑的结果 */
        private final List<String> facts;
        /** 空跑时装载器有没有把它整包装上（不合格的包装不上） */
        public final boolean loaded;

        Report(String name, String version, List<String> errors, List<String> notices, List<String> facts, boolean loaded) {
            this.name = name;
            this.version = version;
            this.errors = Collections.unmodifiableList(new ArrayList<String>(errors));
            this.notices = Collections.unmodifiableList(new ArrayList<String>(notices));
            this.facts = Collections.unmodifiableList(new ArrayList<String>(facts));
            this.loaded = loaded;
        }

        public boolean valid() { return errors.isEmpty(); }
        public List<String> errors() { return errors; }
        public List<String> notices() { return notices; }
        public List<String> facts() { return facts; }

        /** 给人看的：第一行是结论，然后依次是不合格、提醒、概要 */
        public List<String> lines() {
            List<String> out = new ArrayList<String>();
            out.add("插件 " + name + "@" + version + "：" + (valid() ? "体检通过" : "体检不通过（" + errors.size() + " 处不合格）"));
            for (String error : errors) out.add("  不合格：" + error);
            for (String notice : notices) out.add("  提醒：" + notice);
            for (String fact : facts) out.add("  " + fact);
            return out;
        }

        public String text() { return String.join("\n", lines()); }
    }

    /**
     * 体检一个插件目录或离线包。
     *
     * @param installer      提供程序目录的口径：受信公钥目录（验签）、要不要强制验签；它自己的安装记录、配置、信任库都不碰
     * @param secretStoreV2  空跑时代填必填配置时，临时目录里的密钥库按哪种模式开（和正式装配同一个配置）
     * @param target         插件目录，或 .zip 离线包
     */
    public static Report validate(PluginInstaller installer, boolean secretStoreV2, Path target) {
        return validate(installer, secretStoreV2, target, null);
    }

    /**
     * 同上；临时目录建在 scratchDir 下面（测试用来核对跑完之后没留下东西），不给就建在系统临时目录里
     *
     * @param scratchDir  临时目录的上一级；null = 系统临时目录
     */
    public static Report validate(PluginInstaller installer, boolean secretStoreV2, Path target, Path scratchDir) {
        List<String> errors = new ArrayList<String>();
        List<String> notices = new ArrayList<String>();
        List<String> facts = new ArrayList<String>();
        Path work = null;
        try {
            if (target == null || (!Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)
                    && !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)))
                return new Report("?", "?", Collections.singletonList("找不到插件目录或离线包: " + target),
                        notices, facts, false);
            if (scratchDir != null) Files.createDirectories(scratchDir);
            work = scratchDir == null
                    ? Files.createTempDirectory("minion-plugin-validate-")
                    : Files.createTempDirectory(scratchDir, "run-");

            // ===== 定位插件根目录：离线包走安装器同一个解压例程 =====
            Path root = target;
            boolean namedRoot = true;
            if (Files.isRegularFile(target)) {
                // 目录先建出来：空压缩包解不出任何条目时，安装器的解压例程报的才是「须只有一个插件目录」，不是裸路径
                PluginInstaller.Extracted extracted = installer.extract(target, Files.createDirectories(work.resolve("unzipped")));
                root = extracted.root;
                namedRoot = !extracted.root.equals(work.resolve("unzipped").toAbsolutePath().normalize());
                facts.add("离线包 " + target.getFileName() + "（解压后 " + extracted.files + " 个文件）");
            } else {
                root = target.toAbsolutePath().normalize();
            }

            // ===== ① manifest 与同一道包校验 =====
            PluginManifest manifest;
            try {
                manifest = PluginManifest.load(root);
            } catch (Exception unreadable) {
                return new Report("?", "?", Collections.singletonList("manifest 读不出来: " + message(unreadable)),
                        notices, facts, false);
            }
            List<String> packageProblems =
                    PluginPackageVerifier.verify(manifest, installer.trustedKeysDir(), installer.requireSignature());
            errors.addAll(packageProblems);

            // ===== ② 打包脚本的规矩 =====
            errors.addAll(authorProblems(root, manifest, namedRoot));

            // ===== 依赖：先查声明的写法，再用安装器同一个解析器对着这台机器的已安装插件和登记的市场解一遍（只读，不安装） =====
            List<String> dependencyProblems = dependencyProblems(manifest);
            errors.addAll(dependencyProblems);
            if (!manifest.dependencies.isEmpty() && dependencyProblems.isEmpty())
                resolveDependencies(installer, manifest, errors, facts);

            // ===== 签名与清单：说清它们各证明什么 =====
            PluginSignature.Status signature =
                    PluginSignature.verify(root.toAbsolutePath().normalize(), installer.trustedKeysDir());
            if (signature.verified())
                facts.add("数字签名验过了（公钥 " + signature.detail + "）：签名盖住 plugin.json，清单盖住其余文件");
            else if (!signature.present())
                notices.add("没有数字签名：integrity 清单只证明包里的内容和清单一致，不证明是谁发布的（plugins.requireSignature="
                        + installer.requireSignature() + (installer.requireSignature() ? "，现在必须签名才装得上）" : "，现在不强制验签）"));
            if (manifest.integrity.isEmpty())
                notices.add("没有 integrity 清单：包里的文件不在任何清单的覆盖之下，装上去之后被改了也看不出来；发布前用打包脚本生成");

            // ===== 包级摘要（装机后记进 plugins-lock.json 的那一个）：验收报告、机器之间核对用 =====
            try {
                facts.add("包级 SHA-256（装机后记进 plugins-lock.json 的那一个）: " + PluginLock.packageSha256(root));
            } catch (IOException unreadable) {
                notices.add("包级摘要算不出来: " + message(unreadable));
            }

            // ===== 契约、声明：只列名字和类型 =====
            JsonObject raw = manifest.raw;
            if (raw != null) {
                if (raw.has("minionVersion") && !raw.get("minionVersion").isJsonNull())
                    facts.add("要的宿主版本 minionVersion: " + raw.get("minionVersion"));
                facts.add(raw.has("apiVersion") && !raw.get("apiVersion").isJsonNull()
                        ? "按插件 API " + raw.get("apiVersion") + " 写的" : "没声明 apiVersion（按旧包对待）");
            }
            notices.addAll(PluginApiContract.notes(manifest));
            try {
                PluginPermissions permissions = PluginPermissions.parse(manifest.permissions);
                if (permissions != null) facts.add("权限声明：" + permissions.summary());
            } catch (IOException invalid) {
                // 不合规的声明在空跑里会报成不合格，这里不重复
            }
            if (manifest.persistentData) facts.add("声明了 pluginData：装载时发放数据目录");

            // ===== ③ 空跑：临时目录里的安装器 + 空的信任库 + 真实的装载器 =====
            Path sandbox = Files.createDirectories(work.resolve("sandbox"));
            copyTrustedKeys(installer.trustedKeysDir(), sandbox.resolve(".minion").resolve("trusted-keys"));
            PluginConfigStore configStore = prepareConfig(sandbox, secretStoreV2, manifest, notices, facts);
            PluginInstaller dry = new PluginInstaller(sandbox, new PluginMarketplace(sandbox),
                    installer.requireSignature(), configStore, PluginDataStore.create(sandbox));
            PluginLoader.Runtime runtime = new PluginLoader.Runtime();
            boolean loaded = new PluginLoader(dry, ProjectTrustStore.load(sandbox), true).loadDir(root, runtime);
            // 包校验没过时装载器只是把同一批问题复述一遍（「X（目录）不予装载：…」）——那就只报包校验自己的那一份，不说两遍
            if (packageProblems.isEmpty()) errors.addAll(runtime.loadIssues);
            for (String unconfigured : runtime.unconfiguredPlugins)
                errors.add("空跑没装上——用户配置不齐，或必填项在体检里代填不了: " + unconfigured);
            facts.add("空跑装载：" + (loaded ? "装得上" : "没装上")
                    + "——技能 " + runtime.skills.size() + "、命令 " + runtime.commands.size() + "、子代理定义 " + runtime.agents.size());
            if (!runtime.pendingTrust.isEmpty()) {
                int executables = 0;
                for (PluginLoader.Approval approval : runtime.approvals)
                    if (!PluginLoader.Approval.KIND_PERMISSIONS.equals(approval.kind)) executables++;
                facts.add("可执行能力 " + executables + " 项（权限声明之外），装上去之后要先批准：");
                for (String pending : runtime.pendingTrust) facts.add("  " + pending);
            }
            return new Report(manifest.name, manifest.version, errors, notices, facts, loaded);
        } catch (IOException e) {
            errors.add(message(e) == null ? e.toString() : message(e));
            return new Report("?", "?", errors, notices, facts, false);
        } finally {
            deleteQuietly(work);
        }
    }

    /**
     * 打包脚本 {@code plugins/build_offline_plugins.py} 在打包前查的那几条（逐条对齐；改脚本的时候要同步改这里）：
     * 目录名与 manifest.name 一致；版本号是 X.Y.Z；tools/ 下最多 16 个声明，每个声明的 name / runtime / entry / parameters /
     * required 合规，非只读工具必须 highRisk=true；技能和子代理的 frontmatter 有 name、description，命令的有 description；
     * 命令正文的参数占位符是 $ARGUMENTS（不是 ${ARGUMENTS}）。
     * minion 装包时自己的规则（脚本工具声明的其余限制、命令名的字符、Hook / MCP 的结构……）不在这里重复——空跑会报。
     *
     * @param namedRoot  插件根目录是不是包自己的目录（离线包把 plugin.json 放在压缩包根上时不是，这时没法比目录名）
     */
    static List<String> authorProblems(Path root, PluginManifest manifest, boolean namedRoot) throws IOException {
        List<String> out = new ArrayList<String>();
        String dirName = root.getFileName() == null ? "" : root.getFileName().toString();
        if (namedRoot && !manifest.name.equals(dirName))
            out.add("manifest 的 name（" + manifest.name + "）与目录名（" + dirName + "）不一致");
        if (!STRICT_SEMVER.matcher(manifest.version == null ? "" : manifest.version).matches())
            out.add("版本号须是 X.Y.Z（可带 -预发布；不省略段、没有前导零），现在是 " + manifest.version);
        Path tools = root.resolve("tools");
        List<Path> declarations = new ArrayList<Path>();
        if (Files.isDirectory(tools, LinkOption.NOFOLLOW_LINKS)) {
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(tools, "*.json")) {
                for (Path declaration : stream) declarations.add(declaration);
            }
            Collections.sort(declarations);
        }
        if (declarations.size() > MAX_TOOL_DECLARATIONS)
            out.add("tools/ 下的脚本工具声明超过 " + MAX_TOOL_DECLARATIONS + " 个（" + declarations.size() + " 个）");
        for (Path declaration : declarations) out.addAll(toolProblems(declaration, root));
        walkMarkdown(root, root.resolve("skills"), "SKILL.md", new String[]{"name", "description"}, out);
        walkMarkdown(root, root.resolve("commands"), null, new String[]{"description"}, out);
        walkMarkdown(root, root.resolve("agents"), null, new String[]{"name", "description"}, out);
        out.addAll(commandPlaceholderProblems(root));
        return out;
    }

    /**
     * 命令正文里的参数占位符：minion 只认 {@code $ARGUMENTS}（{@link PluginLoader.PluginCommand#expand}）。
     * 写成 {@code ${ARGUMENTS}} 不会被替换——占位符原样发给模型，参数跟在正文后面。打包脚本不查这一条；
     * 入库的 golden 包第一版就这么写错过，所以体检替作者看一眼。
     */
    private static List<String> commandPlaceholderProblems(Path root) throws IOException {
        List<String> out = new ArrayList<String>();
        Path commands = root.resolve("commands");
        if (!Files.isDirectory(commands, LinkOption.NOFOLLOW_LINKS)) return out;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(commands, "*.md")) {
            for (Path file : stream) {
                if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) continue;
                if (new String(Files.readAllBytes(file), StandardCharsets.UTF_8).contains("${ARGUMENTS}"))
                    out.add(relative(root, file) + "：参数占位符写成了 ${ARGUMENTS}——minion 只认 $ARGUMENTS；"
                            + "写成这样占位符会原样发给模型，参数跟在正文后面");
            }
        }
        return out;
    }

    /**
     * 依赖声明的写法：名字是安全目录段，版本要求是 {@link PluginVersion#satisfies} 认得的写法（空、*、latest、版本号或约束）。
     * 写错了安装的时候只会得到一句「不满足」或者根本算不出来，所以先在这里报清楚
     */
    private static List<String> dependencyProblems(PluginManifest manifest) {
        List<String> out = new ArrayList<String>();
        for (Map.Entry<String, String> dependency : new TreeMap<String, String>(manifest.dependencies).entrySet()) {
            if (!PluginInstaller.safeSegment(dependency.getKey()))
                out.add("dependencies 里的 " + dependency.getKey() + "：插件名须为安全目录段（字母、数字、- _ .，128 个字符以内）");
            String requirement = dependency.getValue();
            if (requirement == null || !(requirement.trim().isEmpty() || "*".equals(requirement.trim())
                    || "latest".equalsIgnoreCase(requirement.trim()) || PluginApiContract.validRequirement(requirement)))
                out.add("dependencies 里 " + dependency.getKey() + " 的版本要求写得不对（现在是 " + requirement + "）");
        }
        return out;
    }

    /**
     * 用安装器同一个解析器（{@link PluginDependencies#resolve}）看这个包的依赖在这台机器上解不解得出来——已安装的、登记的市场里的都算；
     * 缺的、版本不满足的、循环依赖都报成不合格。「在这台机器上装不上」和「强制验签时没签名」是同一个口径（都是这个程序目录的口径）。
     * 只读安装记录和市场登记，不安装任何东西；装机之后才有的 {@code plugins-lock.json} 这里不产出。
     */
    private static void resolveDependencies(PluginInstaller installer, PluginManifest manifest, List<String> errors,
            List<String> facts) {
        try {
            PluginDependencies.Plan plan = PluginDependencies.resolve(manifest, installer.sources());
            StringBuilder how = new StringBuilder();
            if (!plan.reused.isEmpty()) how.append("沿用已安装的 ").append(String.join("、", plan.reused));
            if (!plan.dependencies.isEmpty()) {
                if (how.length() > 0) how.append("；");
                how.append("装的时候要一起装 ").append(String.join("、", plan.dependencyLabels()));
            }
            facts.add("依赖 " + manifest.dependencies.size() + " 项，在这台机器上解析得出来：" + how);
        } catch (IOException | RuntimeException e) {
            errors.add("依赖解析不出来（装机之前要先解决）：" + message(e));
        }
    }

    /** 一条脚本工具声明里打包脚本查的那几项（路径都按包目录算） */
    private static List<String> toolProblems(Path declaration, Path root) throws IOException {
        List<String> out = new ArrayList<String>();
        String where = "脚本工具声明 " + relative(root, declaration);
        Path normalizedRoot = root.toAbsolutePath().normalize();
        JsonElement parsed;
        try {
            parsed = JsonParser.parseString(new String(Files.readAllBytes(declaration), StandardCharsets.UTF_8));
        } catch (RuntimeException notJson) {
            return Collections.singletonList(where + " 不是合法的 JSON");
        }
        if (!parsed.isJsonObject()) return Collections.singletonList(where + " 最外层须是 JSON 对象");
        JsonObject o = parsed.getAsJsonObject();
        String name = text(o, "name");
        if (name == null || !TOOL_NAME.matcher(name).matches())
            out.add(where + "：name 须以字母开头，只含字母、数字、下划线，不超过 40 个字符（现在是 " + name + "）");
        String runtime = text(o, "runtime");
        if (runtime == null || !RUNTIMES.contains(runtime))
            out.add(where + "：runtime 只支持 python / cmd / powershell / bash（现在是 " + runtime + "）");
        String entry = text(o, "entry");
        boolean entryOk = false;
        if (entry != null && !entry.isEmpty()) {
            try {
                Path candidate = normalizedRoot.resolve(entry).normalize();
                entryOk = !candidate.equals(normalizedRoot) && candidate.startsWith(normalizedRoot)
                        && Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS);
            } catch (java.nio.file.InvalidPathException unparsable) {
                entryOk = false;
            }
        }
        if (!entryOk) out.add(where + "：入口脚本不存在，或不在包目录里（entry: " + entry + "）");
        JsonElement parameters = o.get("parameters");
        JsonObject schema = parameters != null && parameters.isJsonObject() ? parameters.getAsJsonObject() : null;
        boolean propertiesOk = schema != null && "object".equals(text(schema, "type")) && schema.has("properties")
                && schema.get("properties").isJsonObject();
        if (!propertiesOk) {
            out.add(where + "：parameters 须是带 properties 的 JSON Schema 对象（type 为 object）");
        } else if (schema.has("required") && schema.get("required").isJsonArray()) {
            JsonObject properties = schema.getAsJsonObject("properties");
            for (JsonElement required : schema.getAsJsonArray("required"))
                if (!required.isJsonPrimitive() || !properties.has(required.getAsString()))
                    out.add(where + "：required 里的 " + (required.isJsonPrimitive() ? required.getAsString() : required.toString())
                            + " 没有在 properties 里声明");
        }
        if (Boolean.FALSE.equals(flag(o, "readOnly")) && !Boolean.TRUE.equals(flag(o, "highRisk")))
            out.add(where + "：非只读工具（readOnly: false）必须 highRisk=true（写操作每次确认）");
        return out;
    }

    /** 目录下（技能递归、命令和子代理只一层）指定名字的 Markdown 文件，逐个查 frontmatter */
    private static void walkMarkdown(Path root, Path dir, String fileName, String[] required, List<String> out) throws IOException {
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return;
        Files.walkFileTree(dir, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes attrs) {
                // 符号链接指向别处的内容不看（包校验已经把符号链接报成不合格了）
                if (!d.equals(dir) && (Files.isSymbolicLink(d) || attrs.isOther())) return FileVisitResult.SKIP_SUBTREE;
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                String name = file.getFileName() == null ? "" : file.getFileName().toString();
                boolean wanted = fileName != null ? fileName.equals(name)
                        : name.toLowerCase(java.util.Locale.ROOT).endsWith(".md");
                // 技能递归找；命令和子代理只看这一层（和打包脚本的 glob 一样）
                if (wanted && (fileName != null || file.getParent().equals(dir)) && !Files.isSymbolicLink(file))
                    checkFrontmatter(file, relative(root, file), required, out);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /** frontmatter 完整（--- 开头、再用一行 --- 结束），并且写了要求的键（和打包脚本的 check_frontmatter 一个写法） */
    private static void checkFrontmatter(Path file, String label, String[] required, List<String> out) {
        String text;
        try {
            text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        } catch (IOException | java.io.UncheckedIOException unreadable) {
            out.add("读不了 " + label + ": " + message(unreadable));
            return;
        }
        if (!text.startsWith("---") || text.indexOf("\n---", 3) < 0) {
            out.add(label + " 的 frontmatter 不完整（须以 --- 开头、再用一行 --- 结束）");
            return;
        }
        for (String key : required)
            if (!Pattern.compile("(?m)^" + Pattern.quote(key) + "\\s*:").matcher(text).find())
                out.add(label + " 的 frontmatter 缺少 " + key + ":");
    }

    /** 把程序目录的受信公钥带进沙箱（空跑时验签用）：只拷普通文件，公钥不是秘密 */
    private static void copyTrustedKeys(Path from, Path to) throws IOException {
        if (from == null || !Files.isDirectory(from, LinkOption.NOFOLLOW_LINKS)) return;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(from)) {
            for (Path key : stream)
                if (Files.isRegularFile(key, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(key)) {
                    Files.createDirectories(to);
                    Files.copy(key, to.resolve(key.getFileName().toString()), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
        }
    }

    /**
     * 插件声明了用户配置时，在沙箱里给它开一份配置存储，必填又没有默认值的项用占位值代填——
     * 只为让空跑走得过「配置不齐就不装载」那一道，值只写进临时目录。代填不上的项照实说；存储开不了就不接，空跑会把它报成不合格。
     */
    private static PluginConfigStore prepareConfig(Path sandbox, boolean secretStoreV2, PluginManifest manifest,
            List<String> notices, List<String> facts) {
        PluginUserConfig schema;
        try {
            schema = manifest.userConfigSchema();
        } catch (IOException invalid) {
            return null;   // 声明本身不合规：包校验已经报了
        }
        if (schema == null || schema.fields.isEmpty()) return null;
        int required = 0, sensitive = 0;
        StringBuilder names = new StringBuilder();
        for (PluginUserConfig.Field field : schema.fields.values()) {
            if (field.required) required++;
            if (field.sensitive) sensitive++;
            if (names.length() > 0) names.append("、");
            names.append(field.key).append("（").append(field.type).append(field.required ? "，必填" : "")
                    .append(field.sensitive ? "，敏感" : "").append("）");
        }
        notices.add("声明了用户配置 " + schema.fields.size() + " 项（必填 " + required + "、敏感 " + sensitive + "）：" + names
                + "——敏感项的值只进目标机器的密钥库，这里不显示");
        PluginConfigStore store;
        try {
            store = PluginConfigStore.create(sandbox, secretStoreV2);
        } catch (Exception unavailable) {
            return null;   // 开不了就不接：空跑会把它报成不合格（「没有接入配置存储，不装载」）
        }
        int filled = 0;
        for (PluginUserConfig.Field field : schema.fields.values()) {
            if (!field.required || field.defaultValue != null) continue;
            for (String candidate : placeholders(field)) {
                try {
                    store.set(manifest.name, schema, field.key, candidate);
                    filled++;
                    break;
                } catch (IOException rejected) {
                    // 这一个占位值不合这项的声明，换下一个；都合不上的空跑会报成不合格
                }
            }
        }
        if (filled > 0) facts.add("体检时给 " + filled + " 个必填配置项代填了占位值（只写进临时目录，跑完即删）");
        return store;
    }

    /** 按声明猜几个可能合规的占位值：枚举取第一个选项，字符串试几种常见写法，数字取下限（没有下限取 1），布尔取 true */
    private static List<String> placeholders(PluginUserConfig.Field field) {
        List<String> out = new ArrayList<String>();
        if (!field.options.isEmpty()) out.addAll(field.options);
        if ("string".equals(field.type)) {
            int shortest = field.minLength == null ? 1 : Math.min(field.minLength, 64);
            for (String seed : new String[]{"validate", "1", "a1", "A1b2", "http://example.invalid/", "Validate-1_x"}) {
                StringBuilder value = new StringBuilder(seed);
                while (value.length() < shortest) value.append('x');
                out.add(value.toString());
            }
        } else if ("integer".equals(field.type) || "number".equals(field.type)) {
            Double bound = field.minimum != null ? field.minimum : field.maximum;
            String number = bound == null ? "1" : bound == Math.rint(bound) ? String.valueOf(bound.longValue()) : String.valueOf(bound);
            out.add(number);
            if (!out.contains("1")) out.add("1");
        } else if ("boolean".equals(field.type)) {
            out.add("true");
        }
        return out;
    }

    private static String text(JsonObject o, String key) {
        JsonElement value = o.get(key);
        return value != null && value.isJsonPrimitive() ? value.getAsString().trim() : null;
    }

    /** JSON 的 true / false；没写或写了别的类型 = null */
    private static Boolean flag(JsonObject o, String key) {
        JsonElement value = o.get(key);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean() ? value.getAsBoolean() : null;
    }

    private static String relative(Path root, Path file) {
        return root.toAbsolutePath().normalize().relativize(file.toAbsolutePath().normalize()).toString().replace('\\', '/');
    }

    private static String message(Throwable t) {
        return t == null ? null : t.getMessage() == null ? t.toString() : t.getMessage();
    }

    /** 删掉体检自己的临时目录；里面不会有链接，真碰上重解析点只删链接本身、不跟进去 */
    static void deleteQuietly(Path dir) {
        if (dir == null) return;
        try {
            if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) return;
            Files.walkFileTree(dir, new SimpleFileVisitor<Path>() {
                @Override public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes attrs) throws IOException {
                    if (!d.equals(dir) && attrs.isOther()) {
                        Files.delete(d);
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Files.delete(file);
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult postVisitDirectory(Path d, IOException e) throws IOException {
                    if (e != null) throw e;
                    Files.delete(d);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException left) {
            // 删不掉的留给系统清理临时目录；里面只有这个包解出来的东西和占位值
        }
    }
}
