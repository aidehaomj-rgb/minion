package com.minion.core.plugins;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.security.TrustedExecutable;
import com.minion.core.tools.ValidationResult;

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
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * 声明式脚本工具的一条声明（2026-12-07 内网效能升级 W7）：包目录里的 {@code tools/<名>.json}。
 * 包是插件（包根的 tools 目录与它每个技能目录下的 tools 目录都算）或技能目录。内网团队不改 Java、不重打 fat jar 就能加工具：
 * 写一个脚本、配一份 JSON Schema，模型按 schema 传参，参数写进临时 UTF-8 文件交给脚本。
 *
 * <p>声明里只有「可执行」的部分进信任指纹：运行时、脚本路径、脚本内容（连同脚本所在目录下的其余文件）、
 * 要从宿主环境读取的变量名（WP15；只有名字进指纹，值永远不进）。
 * 改说明、改参数 schema 不用重新批准；换脚本、改脚本内容、插件升级换了缓存目录、增减环境变量都要。
 * 指纹里的路径是绝对路径，所以同一个包换地方放也算变化。
 *
 * <p>环境变量（WP15）：脚本默认只拿到系统基础项（见 {@link ScriptToolEnvironment}）；要读宿主环境里的别的变量，
 * 在声明里写 {@code "env": {"JAVA_HOME": "required", "MAVEN_OPTS": "optional"}}。必填的在宿主环境里没有值时这项工具被跳过、健康检查不通过。
 *
 * <p>插件的用户配置（WP16）：插件的脚本工具可以读 {@code plugin.json} 里声明的 {@code userConfig} 项——在声明里写
 * {@code "userConfig": {"AUDIT_API_KEY": "apiKey"}}（环境变量名 → 配置项），装载时把配置装上（{@link #config}），
 * 每次运行才取出值放进子进程的环境（{@link ScriptToolEnvironment#visible} 之外另加的）。只有插件的脚本工具能写；
 * 配置项必须是这个插件 manifest 里声明过的，否则这项工具被跳过。进信任指纹的是「读哪个配置项」，不是值：
 * 轮换密钥不用重新批准，换成读另一个配置项要。
 */
public final class ScriptToolDeclaration {
    /** 一个包里最多声明几个脚本工具 */
    public static final int MAX_PER_PACKAGE = 16;
    public static final int DEFAULT_TIMEOUT_SECONDS = 60;
    public static final int MAX_TIMEOUT_SECONDS = 600;
    public static final String KIND_PLUGIN = "plugin";
    public static final String KIND_SKILL = "skill";
    /** 技能的脚本工具在批准命令里的写法：/plugin approve skill:&lt;技能名&gt; */
    public static final String SKILL_KEY_PREFIX = "skill:";
    /** 进指纹的文件数上限（入口脚本 + 脚本目录下的其余文件） */
    static final int MAX_FINGERPRINT_FILES = 64;
    /** WP15：一份声明里最多写几个要从宿主环境读取的变量 */
    public static final int MAX_ENV = 32;
    /** WP16：一份声明里最多读几个插件用户配置项 */
    public static final int MAX_USER_CONFIG = 32;
    /** WP16：脚本工具读取插件用户配置的键（plugin.json 的 userConfig 里声明的配置项名） */
    static final java.util.regex.Pattern CONFIG_KEY =
            java.util.regex.Pattern.compile("[A-Za-z][A-Za-z0-9_]{0,39}");

    private static final int MAX_NAME = 40, MAX_TOOL_NAME = 64, MAX_DESCRIPTION = 1024, MAX_DECLARATION_BYTES = 65536;
    /** 运行时白名单 → 入口脚本允许的扩展名 */
    private static final Map<String, String[]> EXTENSIONS = new LinkedHashMap<String, String[]>();
    static {
        EXTENSIONS.put("python", new String[]{".py"});
        EXTENSIONS.put("cmd", new String[]{".cmd", ".bat", ".exe"});
        EXTENSIONS.put("powershell", new String[]{".ps1"});
        EXTENSIONS.put("bash", new String[]{".sh"});
    }

    public final String kind;
    /** 插件名，或技能名 */
    public final String owner;
    /** 声明里的 name */
    public final String name;
    /** 模型看到的工具名：plugin_&lt;插件&gt;_&lt;名&gt; / skill_&lt;技能&gt;_&lt;名&gt; */
    public final String toolName;
    public final String description;
    public final boolean readOnly;
    /** 声明里写了 highRisk=true：即使只读且已批准，每次调用仍然确认 */
    public final boolean alwaysConfirm;
    public final int timeoutSeconds;
    public final String runtime;
    /** 入口脚本的绝对路径（已核验在包目录内、不是符号链接） */
    public final Path entry;
    /** 包目录的绝对路径 */
    public final Path dir;
    /** 入口脚本相对包目录的写法（正斜杠） */
    public final String entryRelative;
    /** JSON Schema（type: object，带 properties），原样给模型 */
    public final JsonObject parameters;
    /** WP15：从宿主环境原样带给脚本的变量（名字按声明里的写法 → 是不是必填；按名字排序）。没有声明就是空表 */
    public final Map<String, Boolean> env;
    /** WP16：从所属插件的用户配置读取、交给脚本的变量（环境变量名 → 配置项；按变量名排序）。只有插件的脚本工具能声明；没有就是空表 */
    public final Map<String, String> userConfig;
    private final List<String> required;
    private final String scope;
    private final String trustId;
    /** 所属插件的权限声明记录（W8）：每次执行前与脚本指纹一起复核，声明变了 / 批准撤销了就不执行。
     *  技能目录的脚本工具、插件没声明 permissions 时为 null */
    public TrustedExecutable permissionSpec;
    /** WP16：装载时装上的有效配置（{@link PluginLoader}）；每次运行时才从里面取值。这项工具不读配置 = null */
    volatile PluginConfigStore.Resolved config;
    /** WP16 第 5 条：所属插件的数据目录（{@link PluginLoader} 装载时发放）；每次运行时经 {@link PluginDataStore#ENV} 交给脚本。
     *  插件没声明 pluginData、技能的脚本工具 = null。路径不进声明、不进信任指纹 */
    public volatile Path pluginData;

    private ScriptToolDeclaration(String kind, String owner, String name, String toolName, String description,
            boolean readOnly, boolean alwaysConfirm, int timeoutSeconds, String runtime, Path entry, Path dir,
            String entryRelative, JsonObject parameters, List<String> required, String scope, String trustId,
            Map<String, Boolean> env, Map<String, String> userConfig) {
        this.kind = kind;
        this.owner = owner;
        this.name = name;
        this.toolName = toolName;
        this.description = description;
        this.readOnly = readOnly;
        this.alwaysConfirm = alwaysConfirm;
        this.timeoutSeconds = timeoutSeconds;
        this.runtime = runtime;
        this.entry = entry;
        this.dir = dir;
        this.entryRelative = entryRelative;
        this.parameters = parameters;
        this.required = Collections.unmodifiableList(new ArrayList<String>(required));
        this.scope = scope;
        this.trustId = trustId;
        this.env = Collections.unmodifiableMap(new TreeMap<String, Boolean>(env));
        this.userConfig = Collections.unmodifiableMap(new TreeMap<String, String>(userConfig));
    }

    /** WP16：这项工具要读、但所属插件的 manifest 里没有声明的配置项（没有用户配置的插件 = 全部）；都声明过返回空表 */
    public List<String> unknownConfigKeys(PluginUserConfig schema) {
        List<String> out = new ArrayList<String>();
        for (String key : userConfig.values()) if (schema == null || !schema.fields.containsKey(key)) out.add(key);
        return out;
    }

    /**
     * WP16：要交给脚本的插件用户配置（环境变量名 → 值）。只在子进程的环境里出现：不进命令行、日志和信任材料。
     * 装载时配置没装上（不该发生：装不上的插件整包不装载）时抛 IOException
     */
    Map<String, String> configEnv() throws IOException {
        Map<String, String> out = new LinkedHashMap<String, String>();
        for (Map.Entry<String, String> bind : userConfig.entrySet()) {
            String value = config == null ? null : config.text(bind.getValue());
            if (value == null)
                throw new IOException("所属插件 " + owner + " 的用户配置项 " + bind.getValue() + " 现在没有值，重新加载插件后再试");
            out.put(bind.getKey(), value);
        }
        return out;
    }

    /** WP15：声明的必填环境变量里，宿主环境里没有值的那些（按声明里的写法；变量名不分大小写地查）。没有缺的返回空表 */
    public List<String> missingEnv(Map<String, String> hostEnv) {
        List<String> missing = new ArrayList<String>();
        for (Map.Entry<String, Boolean> variable : env.entrySet())
            if (variable.getValue() && !ScriptToolEnvironment.present(hostEnv, variable.getKey())) missing.add(variable.getKey());
        return missing;
    }

    /** 同上，查的是宿主当前的环境 */
    public List<String> missingEnv() { return missingEnv(ScriptToolEnvironment.hostEnvironment()); }

    /** 给批准材料和确认卡用的一句话：从宿主环境、从插件用户配置各读哪些变量（只有名字，值不显示）；都没有声明就空 */
    public String envNote() {
        StringBuilder sb = new StringBuilder();
        if (!env.isEmpty()) {
            List<String> names = new ArrayList<String>();
            for (Map.Entry<String, Boolean> variable : env.entrySet())
                names.add(variable.getKey() + (variable.getValue() ? "（必填）" : "（可选）"));
            sb.append("；从宿主环境读取（值不显示）: ").append(String.join("、", names));
        }
        if (!userConfig.isEmpty()) {
            List<String> binds = new ArrayList<String>();
            for (Map.Entry<String, String> bind : userConfig.entrySet()) binds.add(bind.getKey() + "←" + bind.getValue());
            sb.append("；从插件用户配置读取（值不显示）: ").append(String.join("、", binds));
        }
        return sb.toString();
    }

    /** 进指纹的环境声明：宿主变量只有名字，值一律留空。增减变量算换了要执行的东西，要重新批准；
     *  必填改成可选不改变脚本能读到什么，不用重新批准。变量的值永远不进指纹。
     *  WP16：读哪个用户配置项也在这里（写法与 MCP 声明里的 {@code ${userConfig.键}} 相同）——换成读别的配置项要重新批准，轮换密钥不用 */
    private Map<String, String> envSpec() {
        Map<String, String> spec = new TreeMap<String, String>();
        for (String name : env.keySet()) spec.put(name, "");
        for (Map.Entry<String, String> bind : userConfig.entrySet())
            spec.put(bind.getKey(), "${userConfig." + bind.getValue() + "}");
        return spec;
    }

    /** 批准命令里怎么写它：插件就是插件名；技能的脚本工具写作 skill:&lt;技能名&gt; */
    public String ownerKey() { return KIND_SKILL.equals(kind) ? SKILL_KEY_PREFIX + owner : owner; }

    /** 信任库里的编号：plugin:&lt;插件&gt;:tool:&lt;名&gt; / skill:&lt;技能&gt;:tool:&lt;名&gt;（撤销时按前缀清） */
    public String trustId() { return trustId; }

    /** 给清单用的一句话：运行时 + 脚本 */
    public String summary() { return runtime + " " + entryRelative; }

    /**
     * 信任规格。每次调用都重新枚举脚本目录：批准之后目录里多出来一个公共模块，等于换了可能要执行的代码，
     * 旧批准不作数（文件清单不能在解析声明时定死）。目录里出现符号链接、或文件多到数不过来时返回 null = 无法核对。
     */
    public TrustedExecutable spec() {
        List<Path> files;
        try {
            files = fingerprintFiles(dir, entry);
        } catch (IOException undigestible) {
            return null;
        }
        return TrustedExecutable.of(TrustedExecutable.TYPE_PLUGIN, trustId, scope, runtime + " " + entryRelative,
                Collections.singletonList(toolName), envSpec(), dir.toString(), files);
    }

    /** {@link #spec()} 为 null 的原因（脚本目录里有符号链接、Python 字节码缓存，或文件过多）；能核对时返回 null */
    public String unverifiableReason() {
        try {
            fingerprintFiles(dir, entry);
            return null;
        } catch (IOException reason) {
            return reason.getMessage();
        }
    }

    /**
     * 解析并校验一条声明。任何不合规矩的地方都抛 IOException（消息里带「已跳过」），由装载方记为问题后跳过这一条。
     *
     * @param scope 信任作用域（入指纹）
     */
    public static ScriptToolDeclaration parse(Path file, Path packageDir, String kind, String owner, String scope)
            throws IOException {
        String where = (KIND_SKILL.equals(kind) ? "技能 " : "插件 ") + owner + " 的脚本工具 "
                + packageDir.toAbsolutePath().normalize().relativize(file.toAbsolutePath().normalize())
                        .toString().replace('\\', '/') + " 已跳过：";
        if (Files.size(file) > MAX_DECLARATION_BYTES) throw new IOException(where + "声明文件超过 64KiB");
        JsonElement parsed;
        try {
            parsed = JsonParser.parseString(new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
        } catch (RuntimeException notJson) {
            throw new IOException(where + "不是合法的 JSON");
        }
        if (!parsed.isJsonObject()) throw new IOException(where + "最外层须是 JSON 对象");
        JsonObject o = parsed.getAsJsonObject();
        String name = string(o, "name");
        if (name == null || !name.matches("[A-Za-z][A-Za-z0-9_]{0," + (MAX_NAME - 1) + "}"))
            throw new IOException(where + "name 须以字母开头，只含字母、数字、下划线，不超过 " + MAX_NAME + " 个字符");
        String description = string(o, "description");
        if (description == null || description.trim().isEmpty())
            throw new IOException(where + "缺少 description（给模型看的用途说明）");
        if (description.length() > MAX_DESCRIPTION)
            throw new IOException(where + "description 超过 " + MAX_DESCRIPTION + " 个字符");
        String toolName = (KIND_SKILL.equals(kind) ? "skill_" : "plugin_") + segment(owner) + "_" + name;
        if (toolName.length() > MAX_TOOL_NAME)
            throw new IOException(where + "工具名 " + toolName + " 超过 " + MAX_TOOL_NAME + " 个字符");
        boolean readOnly = bool(o, "readOnly", false), alwaysConfirm = bool(o, "highRisk", false);
        JsonElement timeout = o.get("timeoutSeconds");
        int timeoutSeconds = DEFAULT_TIMEOUT_SECONDS;
        if (timeout != null && !timeout.isJsonNull()) {
            if (!timeout.isJsonPrimitive() || !timeout.getAsJsonPrimitive().isNumber()
                    || timeout.getAsDouble() != Math.rint(timeout.getAsDouble())
                    || timeout.getAsDouble() < 1 || timeout.getAsDouble() > MAX_TIMEOUT_SECONDS)
                throw new IOException(where + "timeoutSeconds 须是 1.." + MAX_TIMEOUT_SECONDS + " 之间的整数");
            timeoutSeconds = (int) timeout.getAsDouble();
        }
        String runtime = string(o, "runtime");
        if (runtime == null || !EXTENSIONS.containsKey(runtime))
            throw new IOException(where + "runtime 只支持 python / cmd / powershell / bash");
        String entry = string(o, "entry");
        if (entry == null || entry.trim().isEmpty())
            throw new IOException(where + "缺少 entry（入口脚本相对包目录的路径）");
        Path dir = packageDir.toAbsolutePath().normalize();
        Path candidate;
        try {
            if (java.nio.file.Paths.get(entry.trim()).isAbsolute())
                throw new IOException(where + "entry 须是包目录内的相对路径（" + entry + "）");
            candidate = dir.resolve(entry.trim()).normalize();
        } catch (java.nio.file.InvalidPathException unparsable) {
            throw new IOException(where + "entry 不是合法路径（" + entry + "）");
        }
        if (!candidate.startsWith(dir) || candidate.equals(dir))
            throw new IOException(where + "entry 越出了包目录（" + entry + "）");
        if (!Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(candidate))
            throw new IOException(where + "entry 文件不存在或是符号链接（" + entry + "）");
        // 中间任何一级都不能是符号链接：真实路径必须仍在包目录的真实路径之内
        if (!candidate.toRealPath().startsWith(dir.toRealPath()))
            throw new IOException(where + "entry 经符号链接指到了包目录之外（" + entry + "）");
        String lower = candidate.getFileName().toString().toLowerCase(Locale.ROOT);
        boolean extensionOk = false;
        for (String extension : EXTENSIONS.get(runtime)) if (lower.endsWith(extension)) extensionOk = true;
        if (!extensionOk)
            throw new IOException(where + "runtime=" + runtime + " 的入口脚本须是 "
                    + String.join(" / ", EXTENSIONS.get(runtime)) + " 文件（" + entry + "）");
        JsonObject parameters = o.has("parameters") && o.get("parameters").isJsonObject()
                ? o.getAsJsonObject("parameters") : null;
        if (parameters == null || !"object".equals(string(parameters, "type"))
                || !(parameters.has("properties") && parameters.get("properties").isJsonObject()))
            throw new IOException(where + "parameters 须是 JSON Schema 对象（type 为 object，且带 properties）");
        List<String> required = new ArrayList<String>();
        if (parameters.has("required")) {
            JsonElement requiredList = parameters.get("required");
            if (!requiredList.isJsonArray()) throw new IOException(where + "parameters.required 须是字符串数组");
            for (JsonElement r : requiredList.getAsJsonArray())
                if (!r.isJsonPrimitive() || !r.getAsJsonPrimitive().isString()
                        || !parameters.getAsJsonObject("properties").has(r.getAsString()))
                    throw new IOException(where + "parameters.required 里的 " + r + " 须是 properties 里声明过的参数名");
                else required.add(r.getAsString());
        }
        // WP15：从宿主环境读取的变量。只有名字进声明和指纹；值在运行时从宿主环境取，任何地方都不记
        Map<String, Boolean> env = new TreeMap<String, Boolean>();
        java.util.Set<String> envUpper = new java.util.HashSet<String>();
        if (o.has("env") && !o.get("env").isJsonNull()) {
            JsonElement declared = o.get("env");
            if (!declared.isJsonObject()) throw new IOException(where + "env 须是 JSON 对象（变量名 → \"required\" 或 \"optional\"）");
            for (Map.Entry<String, JsonElement> variable : declared.getAsJsonObject().entrySet()) {
                String variableName = variable.getKey();
                if (!variableName.matches("[A-Za-z_][A-Za-z0-9_]{0,63}"))
                    throw new IOException(where + "env 里的变量名 " + variableName + " 不合法（字母、数字、下划线，不超过 64 个字符）");
                if (variableName.toUpperCase(Locale.ROOT).startsWith("MINION_"))
                    throw new IOException(where + "env 里的 " + variableName + " 不能声明：MINION_ 开头的变量由 Minion 自己交给脚本");
                if (!envUpper.add(variableName.toUpperCase(Locale.ROOT)))
                    throw new IOException(where + "env 里的 " + variableName + " 重复声明（变量名不分大小写）");
                boolean needed;
                if (variable.getValue() != null && variable.getValue().isJsonPrimitive() && "required".equals(variable.getValue().getAsString()))
                    needed = true;
                else if (variable.getValue() != null && variable.getValue().isJsonPrimitive() && "optional".equals(variable.getValue().getAsString()))
                    needed = false;
                else throw new IOException(where + "env 里的 " + variableName + " 要写 \"required\" 或 \"optional\"");
                env.put(variableName, needed);
            }
            if (env.size() > MAX_ENV) throw new IOException(where + "env 最多声明 " + MAX_ENV + " 个变量");
        }
        // WP16：读所属插件的用户配置（环境变量名 → 配置项）。配置项在不在 manifest 里声明过，装载时由 PluginLoader 核对
        Map<String, String> userConfig = new TreeMap<String, String>();
        if (o.has("userConfig") && !o.get("userConfig").isJsonNull()) {
            if (!KIND_PLUGIN.equals(kind))
                throw new IOException(where + "技能的脚本工具不能写 userConfig（用户配置只属于插件）");
            JsonElement declared = o.get("userConfig");
            if (!declared.isJsonObject())
                throw new IOException(where + "userConfig 须是 JSON 对象（环境变量名 → 插件 userConfig 里的配置项名）");
            for (Map.Entry<String, JsonElement> variable : declared.getAsJsonObject().entrySet()) {
                String variableName = variable.getKey();
                if (!variableName.matches("[A-Za-z_][A-Za-z0-9_]{0,63}"))
                    throw new IOException(where + "userConfig 里的变量名 " + variableName
                            + " 不合法（字母、数字、下划线，不超过 64 个字符）");
                if (variableName.toUpperCase(Locale.ROOT).startsWith("MINION_"))
                    throw new IOException(where + "userConfig 里的 " + variableName + " 不能声明：MINION_ 开头的变量由 Minion 自己交给脚本");
                if (!envUpper.add(variableName.toUpperCase(Locale.ROOT)))
                    throw new IOException(where + "userConfig 里的 " + variableName + " 与别的变量重复声明（变量名不分大小写）");
                if (!isConfigKey(variable.getValue()))
                    throw new IOException(where + "userConfig 里的 " + variableName
                            + " 要写插件 userConfig 里的一个配置项名（字母开头，只含字母、数字、下划线，不超过 40 个字符）");
                userConfig.put(variableName, variable.getValue().getAsString());
            }
            if (userConfig.size() > MAX_USER_CONFIG) throw new IOException(where + "userConfig 最多读 " + MAX_USER_CONFIG + " 个配置项");
        }
        String relative = dir.relativize(candidate).toString().replace('\\', '/');
        String id = (KIND_SKILL.equals(kind) ? SKILL_KEY_PREFIX : KIND_PLUGIN + ":") + owner + ":tool:" + name;
        ScriptToolDeclaration declaration = new ScriptToolDeclaration(kind, owner, name, toolName, description.trim(),
                readOnly, alwaysConfirm, timeoutSeconds, runtime, candidate, dir, relative, parameters, required,
                scope, id, env, userConfig);
        try {
            // 解析时先走一遍：脚本目录里有符号链接、文件过多，这份声明现在就不认
            fingerprintFiles(dir, candidate);
        } catch (IOException undigestible) {
            throw new IOException(where + undigestible.getMessage());
        }
        return declaration;
    }

    /** 列出并解析包目录 tools/ 下的全部声明；单条不合规矩的记进 issues 后跳过，不让整包装载失败 */
    public static List<ScriptToolDeclaration> loadTools(Path packageDir, String kind, String owner, String scope,
            List<String> issues) {
        List<ScriptToolDeclaration> out = new ArrayList<ScriptToolDeclaration>();
        Path tools = packageDir.resolve("tools");
        if (!Files.isDirectory(tools)) return out;
        List<Path> files = new ArrayList<Path>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(tools, "*.json")) {
            for (Path file : stream) if (Files.isRegularFile(file)) files.add(file);
        } catch (IOException unreadable) {
            issues.add((KIND_SKILL.equals(kind) ? "技能 " : "插件 ") + owner + " 的 tools 目录读取失败: " + unreadable.getMessage());
            return out;
        }
        Collections.sort(files);
        for (Path file : files) {
            try {
                out.add(parse(file, packageDir, kind, owner, scope));
            } catch (IOException invalid) {
                issues.add(invalid.getMessage());
            }
        }
        return out;
    }

    /**
     * 内容进指纹的文件：入口脚本，加上脚本所在目录（含子目录）下的其余文件——入口 import 的公共模块改了内容，
     * 等于换了要执行的代码。入口就在包目录根上时只算它自己（包目录下还有技能、Hook 等别的东西），
     * 但能盖过它的那份字节码缓存照样不能有（见 {@link #rejectCacheShadowingEntry}）。
     * 目录里出现符号链接、Python 字节码缓存、或文件多到数不过来，都不认这份声明。
     */
    private static List<Path> fingerprintFiles(Path dir, Path entry) throws IOException {
        final List<Path> files = new ArrayList<Path>();
        files.add(entry);
        Path parent = entry.getParent();
        if (parent == null || parent.equals(dir)) {
            rejectCacheShadowingEntry(dir, entry);
            return files;
        }
        Files.walkFileTree(parent, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes attrs) throws IOException {
                if (Files.isSymbolicLink(d)) throw new IOException("脚本目录里有符号链接: " + d.getFileName());
                // 字节码缓存不进指纹，Python 却拿它代替同名的 .py 执行（2026-12-09 审计 P0-2）。
                // minion 起的 Python 不写字节码，它出现在这里就来源不明：每次调用都会重新枚举，出现即不可信
                if ("__pycache__".equals(d.getFileName() == null ? "" : d.getFileName().toString()))
                    throw new IOException("脚本目录里有 Python 字节码缓存（" + dir.relativize(d).toString().replace('\\', '/')
                            + "）：字节码不进指纹，却能盖过同名的 .py 被加载；删掉后再用");
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (Files.isSymbolicLink(file)) throw new IOException("脚本目录里有符号链接: " + file.getFileName());
                String name = file.getFileName() == null ? "" : file.getFileName().toString();
                if (PluginPackageVerifier.isBytecodeCache(name, null) && !file.equals(entry))
                    throw new IOException("脚本目录里有 Python 字节码缓存（" + name
                            + "）：字节码不进指纹，却能盖过同名的 .py 被加载；删掉后再用");
                if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && !file.equals(entry)) files.add(file);
                return FileVisitResult.CONTINUE;
            }
        });
        if (files.size() > MAX_FINGERPRINT_FILES)
            throw new IOException("脚本目录 " + dir.relativize(parent) + " 下的文件超过 " + MAX_FINGERPRINT_FILES
                    + " 个，无法把内容全部记入指纹（把工具脚本单独放一个子目录）");
        return files;
    }

    /**
     * 入口就在包目录根上：Python 跑 {@code tool.py} 之前会先找同目录的 {@code __pycache__/tool.<版本>.pyc}，
     * 里面记的源码时间和大小对得上就拿它代替源码——缓存不进指纹，批准之后放一个进去就不用再批准
     * （2026-12-10 复核：以前这个摆法下同目录的缓存没人看）。出现即不可信。
     *
     * <p>只看能盖过入口的那一个。包根里别的 {@code __pycache__} 不见得来路不明：包里的 Hook 脚本 import 了同目录的模块，
     * 系统的 Python 就会写出来；按「出现即不可信」会把好好的工具拦掉。入口在子目录时没有这个问题——那个目录里
     * 只有工具自己的文件，所以那里是整个目录都不许有缓存
     */
    private static void rejectCacheShadowingEntry(Path dir, Path entry) throws IOException {
        Path cache = dir.resolve("__pycache__");
        if (!Files.isDirectory(cache)) return;     // 跟着链接看：经联接点指到别处的缓存一样会被加载
        String name = entry.getFileName() == null ? "" : entry.getFileName().toString();
        int dot = name.lastIndexOf('.');
        String prefix = (dot > 0 ? name.substring(0, dot) : name).toLowerCase(Locale.ROOT) + ".";
        List<String> cachedNames = new ArrayList<String>();
        try (DirectoryStream<Path> cached = Files.newDirectoryStream(cache)) {
            for (Path file : cached) cachedNames.add(file.getFileName() == null ? "" : file.getFileName().toString());
        } catch (IOException unreadable) {
            throw new IOException("脚本目录里的 Python 字节码缓存目录读不了（"
                    + dir.relativize(cache).toString().replace('\\', '/') + "）：" + unreadable.getMessage());
        }
        for (String cachedName : cachedNames) {
            String candidate = cachedName.toLowerCase(Locale.ROOT);
            if (candidate.startsWith(prefix) && (candidate.endsWith(".pyc") || candidate.endsWith(".pyo")))
                throw new IOException("脚本目录里有 Python 字节码缓存（"
                        + dir.relativize(cache.resolve(cachedName)).toString().replace('\\', '/')
                        + "）：字节码不进指纹，却能盖过入口脚本被加载；删掉后再用");
        }
    }

    /** 工具名里只留 ASCII 字母、数字、下划线；其它的字符换成下划线（插件名里可以有点、横线，中文也能用） */
    static String segment(String owner) {
        StringBuilder sb = new StringBuilder(owner.length());
        for (int i = 0; i < owner.length(); i++) {
            char c = owner.charAt(i);
            sb.append(c == '_' || (c < 128 && Character.isLetterOrDigit(c)) ? c : '_');
        }
        return sb.toString();
    }

    /**
     * 按 schema 校验模型给的参数：必填的不缺、类型对得上、枚举取值在范围内。在权限确认之前执行——
     * 参数都不对的调用不该弹确认卡。未在 properties 里声明的参数按 JSON Schema 的默认口径放行
     * （写了 additionalProperties: false 才拒绝）。
     */
    public ValidationResult validate(JsonObject args) {
        if (args == null) return ValidationResult.invalid("参数须是 JSON 对象");
        JsonObject properties = parameters.getAsJsonObject("properties");
        for (String key : required)
            if (!args.has(key) || args.get(key).isJsonNull()) return ValidationResult.invalid("缺少必填参数: " + key);
        boolean closed = parameters.has("additionalProperties") && parameters.get("additionalProperties").isJsonPrimitive()
                && !parameters.get("additionalProperties").getAsBoolean();
        for (Map.Entry<String, JsonElement> e : args.entrySet()) {
            JsonElement schema = properties.get(e.getKey());
            if (schema == null || !schema.isJsonObject()) {
                if (closed && !e.getValue().isJsonNull())
                    return ValidationResult.invalid("未声明的参数: " + e.getKey()
                            + "（可用: " + String.join(", ", properties.keySet()) + "）");
                continue;
            }
            String problem = typeProblem(schema.getAsJsonObject(), e.getValue());
            if (problem != null) return ValidationResult.invalid("参数 " + e.getKey() + ": " + problem);
        }
        return ValidationResult.ok();
    }

    /** 值与 schema 的 type / enum 对不上时返回一句说明；对得上返回 null */
    private static String typeProblem(JsonObject schema, JsonElement value) {
        if (value.isJsonNull()) return null;
        List<String> types = new ArrayList<String>();
        if (schema.has("type")) {
            if (schema.get("type").isJsonPrimitive()) types.add(schema.get("type").getAsString());
            else if (schema.get("type").isJsonArray())
                for (JsonElement t : schema.getAsJsonArray("type")) types.add(t.getAsString());
        }
        boolean matched = types.isEmpty();
        for (String type : types) if (matches(type, value)) matched = true;
        if (!matched) return "须是 " + String.join(" 或 ", types) + " 类型";
        if (schema.has("enum") && schema.get("enum").isJsonArray()) {
            boolean listed = false;
            for (JsonElement option : schema.getAsJsonArray("enum")) if (option.equals(value)) listed = true;
            if (!listed) return "取值须在 " + schema.get("enum") + " 之内";
        }
        return null;
    }

    private static boolean matches(String type, JsonElement value) {
        if ("string".equals(type)) return value.isJsonPrimitive() && value.getAsJsonPrimitive().isString();
        if ("boolean".equals(type)) return value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean();
        if ("number".equals(type)) return value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber();
        if ("integer".equals(type)) {
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) return false;
            return value.getAsJsonPrimitive().getAsString().matches("-?\\d+");
        }
        if ("object".equals(type)) return value.isJsonObject();
        if ("array".equals(type)) return value.isJsonArray();
        if ("null".equals(type)) return value.isJsonNull();
        return true;   // 没写 type，或写的是这里不认识的类型：不拦
    }

    private static String string(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isString() ? e.getAsString() : null;
    }

    /** WP16：userConfig 映射的值须是字符串，且是合法的配置项名 */
    private static boolean isConfigKey(JsonElement e) {
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isString() && CONFIG_KEY.matcher(e.getAsString()).matches();
    }

    private static boolean bool(JsonObject o, String key, boolean fallback) {
        JsonElement e = o.get(key);
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isBoolean() ? e.getAsBoolean() : fallback;
    }
}
