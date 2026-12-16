package com.minion.core.plugins;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.minion.core.agent.AgentDefinitions;
import com.minion.core.hooks.HookSystem;
import com.minion.core.mcp.McpManager;
import com.minion.core.mcp.McpServer;
import com.minion.core.security.ProjectTrustStore;
import com.minion.core.security.TrustedExecutable;
import com.minion.core.skills.Skill;
import com.minion.core.skills.SkillManager;

import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 已启用且健康的插件装载 skills/commands/agents 资料级能力，并复核 hooks / mcpServers / 脚本工具这三类可执行能力
 * （2026-12-07 内网效能升级 W6、W7）。
 *
 * <p>可执行能力<b>绝不静默启用</b>：每条 hook、每个 MCP 服务器、每个脚本工具各有一份信任规格（命令、参数、env、引用脚本内容
 * 都在 SHA-256 指纹里），指纹已在信任库里的才进 {@link Runtime#hooks} / {@link Runtime#mcpServers} / {@link Runtime#tools}；
 * 没批准的被阻止并逐条记进 {@link Runtime#pendingTrust}，等 {@code /plugin approve <插件名>} 或启用时的确认。
 * 信任复核被 {@code trust.store.v2=false} 关掉时照其余可执行配置的口径放行，但在 {@link Runtime#trustNotices} 里明示。
 *
 * <p>lsp / statusLine 仍然没有执行接线，无论信任状态都明确列为不支持、不会执行。
 *
 * <p>用户配置（能力补齐 WP16）：manifest 声明了 {@code userConfig} 的插件，装载前先解析配置（{@link PluginConfigStore}）。
 * 缺必填项、密钥引用坏了、解不开——整包不装载，技能 / 命令 / 子代理 / Hook / MCP / 脚本工具一样都不给（不部分加载），
 * 原因记进 {@link Runtime#loadIssues} 与 {@link Runtime#unconfiguredPlugins}。配置齐的，脚本工具与 MCP 各自按声明读取
 * （{@link ScriptToolDeclaration#userConfig}、{@code ${userConfig.键}}）：值只在运行时注入，信任指纹里只有「读哪个配置项」。
 *
 * <p>持久数据目录（WP16 第 5 条）：manifest 写了 {@code "pluginData": true} 的插件装载时得到 {@link PluginDataStore} 发放的目录
 * （与只读的版本缓存分开，升级 / 回退 / 卸载都保留），经环境变量 {@link PluginDataStore#ENV} 交给它的脚本工具、Hook 与 stdio MCP；
 * 目录不可用的插件整包不装载。没声明的插件一切照旧。
 */
public final class PluginLoader {

    public static final class Runtime {
        public final List<Skill> skills = new ArrayList<Skill>();
        public final List<PluginCommand> commands = new ArrayList<PluginCommand>();
        public final List<AgentDefinitions.Definition> agents = new ArrayList<AgentDefinitions.Definition>();
        /** 已过信任复核、可以直接附到会话上的插件 hook */
        public final List<HookSystem.PluginHook> hooks = new ArrayList<HookSystem.PluginHook>();
        /** 已过信任复核、可以登记进 McpManager 的托管 MCP 声明 */
        public final List<ManagedMcp> mcpServers = new ArrayList<ManagedMcp>();
        /** 已过信任复核、可以注册进会话的脚本工具（W7：包根 tools 目录与各技能目录 tools 目录里的声明） */
        public final List<ScriptToolDeclaration> tools = new ArrayList<ScriptToolDeclaration>();
        /** 每个已启用插件的全部可执行能力（待批准与已批准都在），供审批界面与清单用 */
        public final List<Approval> approvals = new ArrayList<Approval>();
        /** 确实没有执行接线的声明（lsp / statusLine） */
        public final List<String> unsupportedCapabilities = new ArrayList<String>();
        public final List<String> loadIssues = new ArrayList<String>();
        /** 未获批准、已被阻止的 hook / mcpServers，每条一句 */
        public final List<String> pendingTrust = new ArrayList<String>();
        /** 信任复核关闭时可执行能力未经复核就启用的明示 */
        public final List<String> trustNotices = new ArrayList<String>();
        /** WP16：因为用户配置不齐 / 不对而整包没装载的插件，每个一句（缺什么、怎么补）。无界面入口据此明确报错 */
        public final List<String> unconfiguredPlugins = new ArrayList<String>();

        /** 某个插件还没批准的可执行能力 */
        public List<Approval> pendingApprovalsOf(String plugin) {
            List<Approval> out = new ArrayList<Approval>();
            for (Approval a : approvals) if (a.plugin.equals(plugin) && !a.approved) out.add(a);
            return out;
        }

        /** 某个插件有没有声明任何可执行能力（批准过与否都算；权限声明本身不算） */
        public boolean hasExecutables(String plugin) {
            for (Approval a : approvals)
                if (a.plugin.equals(plugin) && !Approval.KIND_PERMISSIONS.equals(a.kind)) return true;
            return false;
        }

        /** 某个插件的权限声明批准项（没声明 permissions = null） */
        public Approval permissionsOf(String plugin) {
            for (Approval a : approvals)
                if (a.plugin.equals(plugin) && Approval.KIND_PERMISSIONS.equals(a.kind)) return a;
            return null;
        }

        /** 某个插件的待批准项里除了权限声明还有没有别的（决定要不要提示「批准之前不会执行」） */
        public boolean hasPendingExecutables(String plugin) {
            for (Approval a : approvals)
                if (a.plugin.equals(plugin) && !a.approved && !Approval.KIND_PERMISSIONS.equals(a.kind)) return true;
            return false;
        }
    }

    /** commands/&lt;名&gt;.md：frontmatter（description / argument-hint）之后的正文是提示模板 */
    public static final class PluginCommand {
        public final String plugin;
        public final String name;
        /** 提示模板：可含 $ARGUMENTS 与 ${CLAUDE_PLUGIN_ROOT} */
        public final String promptBody;
        /** frontmatter description（没写为空） */
        public final String description;
        /** frontmatter argument-hint（没写为空） */
        public final String argumentHint;
        /** 插件目录（缓存里的绝对路径） */
        public final Path dir;

        PluginCommand(String plugin, String name, String promptBody, String description, String argumentHint, Path dir) {
            this.plugin = plugin;
            this.name = name;
            this.promptBody = promptBody;
            this.description = description;
            this.argumentHint = argumentHint;
            this.dir = dir;
        }

        /** 解析一个 commands/&lt;名&gt;.md：frontmatter（description / argument-hint）之后的正文是提示模板 */
        public static PluginCommand parse(String plugin, String name, Path dir, String text) {
            String description = "", hint = "";
            String content = text.startsWith("\uFEFF") ? text.substring(1) : text;
            String body = content;
            if (content.startsWith("---")) {
                int end = content.indexOf("\n---", 3);
                if (end >= 0) {
                    for (String line : content.substring(3, end).split("\n")) {
                        int colon = line.indexOf(':');
                        if (colon <= 0) continue;
                        String key = line.substring(0, colon).trim();
                        String value = line.substring(colon + 1).trim().replace("\"", "");
                        if ("description".equals(key)) description = value;
                        else if ("argument-hint".equals(key) || "argumentHint".equals(key)) hint = value;
                    }
                    int lineEnd = content.indexOf('\n', end + 1);
                    // 换行统一成 \n：提示模板的发包内容不随文件是 CRLF 还是 LF 而变
                    body = lineEnd < 0 ? "" : content.substring(lineEnd + 1)
                            .replace("\r\n", "\n").replaceFirst("^[\\n]+", "");
                }
            }
            return new PluginCommand(plugin, name, body.replaceAll("[\\r\\n\\s]+$", ""), description, hint,
                    dir.toAbsolutePath().normalize());
        }

        /** 命名空间写法 */
        public String qualified() { return plugin + ":" + name; }

        /** 给补全弹层 / 清单用的一句话说明 */
        public String summary() {
            return description.isEmpty() ? "插件命令" : description;
        }

        /**
         * 把模板展开成要发给模型的文本：${CLAUDE_PLUGIN_ROOT} 换成插件目录；$ARGUMENTS 换成用户给的参数。
         * 正文里没有 $ARGUMENTS 却带了参数时，参数跟在正文后面，不丢。
         */
        public String expand(String arguments) {
            String args = arguments == null ? "" : arguments.trim();
            String out = promptBody.replace("${CLAUDE_PLUGIN_ROOT}", dir.toString());
            if (out.contains("$ARGUMENTS")) return out.replace("$ARGUMENTS", args);
            return args.isEmpty() ? out : out + "\n\n参数: " + args;
        }
    }

    /** 插件声明的一个 MCP 服务器（已过复核才进入 {@link Runtime#mcpServers}） */
    public static final class ManagedMcp {
        public final String plugin;
        /** 插件清单里的键 */
        public final String serverId;
        /** 名字固定为 {@link #managedName}，enabled = true；只在内存里，不进 mcp.json */
        public final McpServer server;
        /** 信任复核开着时的规格（连接前再核一次）；复核关闭 = null */
        public final TrustedExecutable spec;
        public final ProjectTrustStore trustStore;
        /** 所属插件的权限声明记录（W8）：连接前与 spec 一起复核；插件没声明权限或复核关闭 = null */
        public TrustedExecutable permissionSpec;
        /** WP16：启动时要换成用户配置值的 env / headers（名字 → 配置项）。声明里的 {@code ${userConfig.键}} 原样留在
         *  server.env / headers 里进指纹；值在 {@link #overlay} 里 */
        public final Map<String, String> configEnv;
        public final Map<String, String> configHeaders;
        /** WP16：连接时叠到启动配置上的值（只在内存里）：用户配置的值，加上 WP16 第 5 条的数据目录（stdio 且插件声明了 pluginData）。
         *  这个服务器两样都没有 = null */
        public final McpManager.LaunchOverlay overlay;

        ManagedMcp(String plugin, String serverId, McpServer server, TrustedExecutable spec,
                ProjectTrustStore trustStore) {
            this(plugin, serverId, server, spec, trustStore,
                    Collections.<String, String>emptyMap(), Collections.<String, String>emptyMap(), null);
        }

        ManagedMcp(String plugin, String serverId, McpServer server, TrustedExecutable spec,
                ProjectTrustStore trustStore, Map<String, String> configEnv, Map<String, String> configHeaders,
                McpManager.LaunchOverlay overlay) {
            this.plugin = plugin;
            this.serverId = serverId;
            this.server = server;
            this.spec = spec;
            this.trustStore = trustStore;
            this.configEnv = Collections.unmodifiableMap(new TreeMap<String, String>(configEnv));
            this.configHeaders = Collections.unmodifiableMap(new TreeMap<String, String>(configHeaders));
            this.overlay = overlay;
        }
    }

    /** 插件的一项可执行能力（一条 hook、一个 MCP 服务器或一个脚本工具）与它的信任规格 */
    public static final class Approval {
        public static final String KIND_HOOK = "hook";
        public static final String KIND_MCP = "mcp";
        public static final String KIND_TOOL = "tool";
        /** 权限声明（W8）：不是可执行能力，是插件自己声明的权限范围；它没批准时插件的可执行能力一并搁置 */
        public static final String KIND_PERMISSIONS = PluginPermissions.KIND;
        public final String plugin;
        public final String kind;
        /** 人看的名字，如「Hook PreToolUse（Bash|Write）」「MCP 服务 tools」 */
        public final String label;
        /** 要执行什么：命令与参数、环境变量的名字（值不显示）、引用脚本；审批弹窗与 /plugin 清单用 */
        public final String detail;
        public final TrustedExecutable spec;
        /** 这次装载时是否已获批准 */
        public final boolean approved;
        /** 列清单时按当时的内容算的指纹：批准时只认这一份，列出来之后内容变了就不批准（2026-12-09 审计 P1 #12） */
        public final String listedFingerprint;

        Approval(String plugin, String kind, String label, String detail, TrustedExecutable spec, boolean approved) {
            this.plugin = plugin;
            this.kind = kind;
            this.label = label;
            this.detail = detail;
            this.spec = spec;
            this.approved = approved;
            this.listedFingerprint = spec == null ? null : spec.fingerprint();
        }

        /** 装配方给不在插件包里的可执行能力（技能目录的脚本工具）建批准项：plugin 写批准命令里的键，如 skill:&lt;技能名&gt; */
        public static Approval of(String plugin, String kind, String label, String detail,
                TrustedExecutable spec, boolean approved) {
            return new Approval(plugin, kind, label, detail, spec, approved);
        }
    }

    /** 托管 MCP 服务器的名字：<插件>:<服务>，与用户在 mcp.json 里配的服务器不会重名 */
    public static String managedName(String plugin, String serverId) {
        return com.minion.core.mcp.McpManager.MANAGED_PREFIX + plugin + ":" + serverId;
    }

    private final PluginInstaller installer;
    /** jar 目录的用户级信任库；null = 没有信任库可用，可执行能力一律记为待批准 */
    private final ProjectTrustStore trustStore;
    /** 是否做信任复核（trust.store.v2）；关掉 = 应急排障，可执行能力不经复核即启用，但明示 */
    private final boolean trustReview;

    public PluginLoader(PluginInstaller installer, ProjectTrustStore trustStore) {
        this(installer, trustStore, true);
    }

    public PluginLoader(PluginInstaller installer, ProjectTrustStore trustStore, boolean trustReview) {
        this.installer = installer;
        this.trustStore = trustStore;
        this.trustReview = trustReview;
    }

    /** 装载所有已启用且健康的已安装插件 */
    public Runtime loadEnabled() {
        Runtime out = new Runtime();
        for (PluginInstaller.Installed installed : installer.installed()) {
            if (!installed.enabled) continue;
            PluginInstaller.Health health = installer.health(installed.name);
            if (!health.healthy()) {
                out.loadIssues.add(health.text());
                if (health.configProblem != null) out.unconfiguredPlugins.add(health.configProblem);
                continue;
            }
            load(installed.name, installed.cacheDir, out);
        }
        return out;
    }

    /**
     * 装载一个不经过安装器的插件目录（Headless 的 --plugin-dir，2026-12-07 W8）：不查安装记录与锁文件，
     * 但包结构、integrity 清单、数字签名的口径与安装的一样；可执行能力照常过信任复核。
     *
     * @return 装上了没有（没装上时原因记在 out.loadIssues 里；用户配置不齐的另见 {@link Runtime#unconfiguredPlugins}）
     */
    public boolean loadDir(Path pluginDir, Runtime out) {
        Path dir = pluginDir == null ? null : pluginDir.toAbsolutePath().normalize();
        if (dir == null || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            out.loadIssues.add("插件目录不存在: " + pluginDir);
            return false;
        }
        try {
            PluginManifest manifest = PluginManifest.load(dir);
            List<String> issues = PluginPackageVerifier.verify(manifest, installer.trustedKeysDir(),
                    installer.requireSignature());
            if (!issues.isEmpty()) {
                out.loadIssues.add(manifest.name + "（" + dir + "）不予装载：" + String.join("；", issues));
                return false;
            }
            return load(manifest.name, dir, out);
        } catch (Exception e) {
            out.loadIssues.add(dir + " 装载失败: " + (e.getMessage() == null ? e.toString() : e.getMessage()));
            return false;
        }
    }

    /** @return 这个插件装载上了没有（false = 用户配置不齐，整包没装载） */
    private boolean load(String plugin, Path dir, Runtime out) {
        PluginManifest manifest;
        try {
            manifest = PluginManifest.load(dir);
        } catch (Exception e) {
            // 与以前一样：manifest 读不出来只影响可执行能力那一层（那时在 loadExecutables 里报），资料级能力照常
            loadSkills(plugin, dir, out);
            loadCommands(plugin, dir, out);
            loadAgents(plugin, dir, out);
            out.loadIssues.add(plugin + " manifest 读取失败: " + e.getMessage());
            return true;
        }
        // WP16：声明了用户配置的插件，配置不齐 / 不对就整包不装载（缺什么、怎么补各一句）
        PluginUserConfig schema = null;
        PluginConfigStore.Resolved config = null;
        try {
            schema = manifest.userConfigSchema();
            if (schema != null && !schema.fields.isEmpty()) {
                PluginConfigStore store = installer.configStore();
                if (store == null) throw new java.io.IOException("插件 " + plugin + " 声明了用户配置，但这里没有接入配置存储，不装载");
                config = store.resolve(plugin, schema);
            }
        } catch (Exception unavailable) {
            String reason = unavailable.getMessage() == null ? unavailable.toString() : unavailable.getMessage();
            out.loadIssues.add(reason);
            out.unconfiguredPlugins.add(reason);
            return false;
        }
        // WP16 第 5 条：声明了 pluginData 的插件——数据目录不可用就整包不装载（不部分加载）；可用就在装载时发放
        // （建目录、写标记），交给它的脚本工具 / Hook / stdio MCP。没声明的插件这里什么都不做
        Path dataDir = null;
        if (manifest.persistentData) {
            if (installer.dataStore() == null) {
                out.loadIssues.add("插件 " + plugin + " 声明了 pluginData，但这里没有接入数据目录存储，不装载");
                return false;
            }
            Path provisioned = null;
            try {
                provisioned = installer.dataStore().provision(plugin, manifest.version);
            } catch (java.io.IOException unusable) {
                out.loadIssues.add(unusable.getMessage());
            }
            if (provisioned == null) return false;
            dataDir = provisioned;
        }
        loadSkills(plugin, dir, out);
        loadCommands(plugin, dir, out);
        loadAgents(plugin, dir, out);
        loadExecutables(plugin, dir, manifest, out, schema, config, dataDir);   // 里面顺带把 lsp / statusLine 列为不支持
        return true;
    }

    private void loadSkills(String plugin, Path dir, Runtime out) {
        Path skills = dir.resolve("skills");
        if (!Files.isDirectory(skills)) return;
        SkillManager.ScanResult scan = SkillManager.scanTree(skills, 4, 64);
        for (Skill s : scan.skills)
            out.skills.add(new Skill(s.name, s.description, s.instructions, s.file,
                    Skill.SOURCE_PLUGIN, s.whenToUse, s.allowedTools, s.argumentHint,
                    s.arguments, s.model, s.version, s.disableModelInvocation, s.userInvocable,
                    s.context, s.agent, s.paths));
    }

    private void loadCommands(String plugin, Path dir, Runtime out) {
        Path commands = dir.resolve("commands");
        if (!Files.isDirectory(commands)) return;
        try (DirectoryStream<Path> files = DirectoryStreamUtil.markdown(commands)) {
            List<Path> sorted = new ArrayList<Path>();
            for (Path file : files) sorted.add(file);
            Collections.sort(sorted, (a, b) -> a.getFileName().toString().compareTo(b.getFileName().toString()));
            for (Path file : sorted) {
                String fileName = file.getFileName().toString();
                String name = fileName.substring(0, fileName.length() - 3);
                if (!validCommandName(name)) {
                    out.loadIssues.add(plugin + " 命令 " + fileName + " 已跳过：名字不能为空，"
                            + "也不能含空白、冒号或斜杠");
                    continue;
                }
                String body = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
                out.commands.add(PluginCommand.parse(plugin, name, dir, body));
            }
        } catch (Exception e) {
            out.loadIssues.add(plugin + " commands 读取失败: " + e.getMessage());
        }
    }

    /** 命令名进的是 /<插件>:<命令>，所以不能带空白、冒号（命名空间分隔符）、斜杠 */
    static boolean validCommandName(String name) {
        return name != null && !name.isEmpty() && name.length() <= 64
                && name.matches("[^\\s:/\\\\]+");
    }

    private void loadAgents(String plugin, Path dir, Runtime out) {
        Path agents = dir.resolve("agents");
        if (!Files.isDirectory(agents)) return;
        try (DirectoryStream<Path> files = DirectoryStreamUtil.markdown(agents)) {
            for (Path file : files) {
                AgentDefinitions.Definition definition =
                        AgentDefinitions.parse(file, AgentDefinitions.pluginSource(plugin));
                if (definition != null) out.agents.add(definition);
            }
        } catch (Exception e) {
            out.loadIssues.add(plugin + " agents 读取失败: " + e.getMessage());
        }
    }

    /**
     * hooks、mcpServers 与脚本工具：逐条建信任规格、复核；过了才进 Runtime，没过的记入 pendingTrust。
     *
     * @param schema  这个插件的用户配置声明（WP16；没声明 = null）
     * @param config  它的有效配置（没声明 = null）；脚本工具与 MCP 按各自的声明从这里读
     * @param dataDir 这个插件的数据目录（WP16 第 5 条；没声明 pluginData = null）——脚本工具、Hook、stdio MCP 经 MINION_PLUGIN_DATA 拿到
     */
    private void loadExecutables(String plugin, Path dir, PluginManifest m, Runtime out,
            PluginUserConfig schema, PluginConfigStore.Resolved config, Path dataDir) {
        collectUnsupportedCapabilities(m, plugin, out);
        // 权限声明（W8）：先复核它。声明无效或没获批准时，这个插件的可执行能力一律搁置
        PluginPermissions permissions = null;
        TrustedExecutable permissionSpec = null;
        boolean permitted = true;
        try {
            permissions = PluginPermissions.parse(m.permissions);
        } catch (java.io.IOException invalid) {
            permitted = false;
            out.loadIssues.add(plugin + " 的 permissions 声明无效，它的可执行能力一律不启用: " + invalid.getMessage());
        }
        if (permissions != null) {
            permissionSpec = permissions.spec(dir, plugin);
            permitted = review(out, plugin, Approval.KIND_PERMISSIONS, "权限声明", permissions.summary(),
                    permissionSpec, true).approved;
        }
        final boolean allowed = permitted;
        final TrustedPermissions declared = new TrustedPermissions(permissions, permissionSpec);
        // 复核关闭时不给 hook 信任库：执行前那次复核也一并跳过（与项目 hook 在 trust.store.v2=false 时相同）
        ProjectTrustStore hookStore = trustReview ? trustStore : null;
        List<HookSystem.PluginHook> hooks;
        try {
            hooks = HookSystem.parsePluginHooks(dir, plugin, hookStore);
        } catch (Exception invalid) {
            out.loadIssues.add(plugin + " hooks/hooks.json 无效，它的 hook 一条都不接: " + invalid.getMessage());
            hooks = Collections.emptyList();
        }
        if (declared.permissions != null && declared.permissions.forbidsExec() && !hooks.isEmpty()) {
            out.loadIssues.add(plugin + " 声明了 exec:false（不启动本地命令），却带有 " + hooks.size()
                    + " 条 Hook：已跳过");
            hooks = Collections.emptyList();
        }
        for (HookSystem.PluginHook h : hooks) {
            String matcher = h.matcher();
            String label = "Hook " + h.event() + (matcher.isEmpty() ? "" : "（" + matcher + "）");
            Approval approval = review(out, plugin, Approval.KIND_HOOK, label,
                    "命令: " + h.command() + scriptsOf(h.spec()) + dataNote(dataDir, plugin), h.spec(), allowed);
            if (approval.approved) {
                // 挂上所属插件的权限声明：执行前逐次复核，权限批准被撤销后已附着的 hook 立刻停（2026-12-09 审计 P1 #11）
                h.bindPermission(permissionSpec);
                h.bindDataDir(dataDir);
                out.hooks.add(h);
            }
        }
        for (Map.Entry<String, JsonObject> e : new TreeMap<String, JsonObject>(m.mcpServers).entrySet()) {
            String id = e.getKey();
            if (!id.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}")) {
                out.loadIssues.add(plugin + " 的 MCP 服务 " + id + " 已跳过：名字只能用字母、数字、_ . -");
                continue;
            }
            StringBuilder problem = new StringBuilder();
            ManagedMcp managed = buildManagedMcp(plugin, id, e.getValue(), dir, schema, config, problem, dataDir);
            if (managed == null) {
                out.loadIssues.add(plugin + " 的 MCP 服务 " + id + " 已跳过：" + (problem.length() == 0
                        ? "stdio 要有 command，远程传输要有 url；args 须是字符串数组，env / headers 须是字符串对" : problem));
                continue;
            }
            String contradiction = permissionContradiction(declared.permissions, managed);
            if (contradiction != null) {
                out.loadIssues.add(plugin + " 的 MCP 服务 " + id + " 已跳过：" + contradiction);
                continue;
            }
            managed.permissionSpec = declared.spec;
            Approval approval = review(out, plugin, Approval.KIND_MCP, "MCP 服务 " + id,
                    detailOf(managed) + (McpServer.STDIO.equals(managed.server.transport) ? dataNote(dataDir, plugin) : ""),
                    managed.spec, allowed);
            if (approval.approved) out.mcpServers.add(managed);
        }
        // tools/*.json 与技能目录里的 tools/*.json：声明式脚本工具（W7）。单条声明不合规矩只跳过它自己
        List<ScriptToolDeclaration> declaredTools = new ArrayList<ScriptToolDeclaration>();
        collectScriptTools(dir, plugin, declaredTools, out.loadIssues);
        java.util.Set<String> toolNames = new java.util.HashSet<String>();
        for (int i = 0; i < declaredTools.size(); i++) {
            ScriptToolDeclaration d = declaredTools.get(i);
            if (i >= ScriptToolDeclaration.MAX_PER_PACKAGE) {
                out.loadIssues.add(plugin + " 的脚本工具 " + d.toolName + " 已跳过：一个插件最多声明 "
                        + ScriptToolDeclaration.MAX_PER_PACKAGE + " 个脚本工具");
                continue;
            }
            if (!toolNames.add(d.toolName)) {
                out.loadIssues.add(plugin + " 的脚本工具 " + d.toolName + " 重复声明，只保留第一个");
                continue;
            }
            if (declared.permissions != null && declared.permissions.forbidsExec()) {
                out.loadIssues.add(plugin + " 的脚本工具 " + d.toolName + " 已跳过：声明了 exec:false（不启动本地命令）");
                continue;
            }
            if (declared.permissions != null && declared.permissions.forbidsWrites() && !d.readOnly) {
                out.loadIssues.add(plugin + " 的脚本工具 " + d.toolName + " 已跳过：声明了 fsWrite 为空（不写文件），"
                        + "工具却没有声明 readOnly:true");
                continue;
            }
            // WP15：声明的必填环境变量在宿主里没有值——脚本起来了也跑不对，不放行；只报变量名，不报值
            List<String> missing = d.missingEnv();
            if (!missing.isEmpty()) {
                out.loadIssues.add(plugin + " 的脚本工具 " + d.toolName + " 已跳过：声明的必填环境变量 "
                        + String.join("、", missing) + " 在宿主环境里没有值");
                continue;
            }
            // WP16：工具读取的用户配置项必须是这个插件 manifest 里声明过的；配置在装载时装上，运行时才取值
            List<String> unknown = d.unknownConfigKeys(schema);
            if (!unknown.isEmpty()) {
                out.loadIssues.add(plugin + " 的脚本工具 " + d.toolName + " 已跳过：它读取的用户配置项 "
                        + String.join("、", unknown) + " 没有在 manifest 的 userConfig 里声明");
                continue;
            }
            d.config = schema == null ? null : config;
            TrustedExecutable spec = d.spec();
            if (spec == null) {
                out.loadIssues.add(plugin + " 的脚本工具 " + d.toolName + " 已跳过：脚本目录里有符号链接，或文件多到无法全部记入指纹");
                continue;
            }
            d.permissionSpec = declared.spec;
            d.pluginData = dataDir;
            Approval approval = review(out, plugin, Approval.KIND_TOOL, "脚本工具 " + d.toolName,
                    scriptToolDetail(d, spec.referencedScripts.size()) + dataNote(dataDir, plugin), spec, allowed);
            if (approval.approved) out.tools.add(d);
        }
    }

    /** WP16 第 5 条：批准材料里的一句——这条可执行能力拿得到插件的数据目录（批准的人看得见它有可写的持久存储）；没声明 = 空串 */
    private static String dataNote(Path dataDir, String plugin) {
        return dataDir == null ? "" : "；可写的数据目录经 MINION_PLUGIN_DATA 交给它（.minion/plugins/data/" + plugin
                + "，升级 / 回退 / 卸载都保留）";
    }

    /** 一个插件解析后的权限声明与它的信任记录（都没声明 = 两个 null） */
    private static final class TrustedPermissions {
        final PluginPermissions permissions;
        final TrustedExecutable spec;
        TrustedPermissions(PluginPermissions permissions, TrustedExecutable spec) {
            this.permissions = permissions;
            this.spec = spec;
        }
    }

    /** 声明与这个 MCP 服务器对不上时返回原因（null = 对得上） */
    private static String permissionContradiction(PluginPermissions declared, ManagedMcp managed) {
        if (declared == null) return null;
        if (declared.forbidsMcp()) return "声明了 mcp:false，却声明了 MCP 服务";
        boolean local = McpServer.STDIO.equals(McpServer.normalizedTransport(managed.server.transport));
        if (declared.forbidsExec() && local)
            return "声明了 exec:false（不启动本地命令），MCP 服务却要启动本地子进程";
        if (declared.forbidsNetwork() && !local) return "声明了 network 为空（不联网），MCP 服务却是远程传输";
        return null;
    }

    /** 插件包 tools/ 下的声明，加上它每个技能目录 tools/ 下的声明（技能自带的脚本工具随插件一起批准） */
    private static void collectScriptTools(Path dir, String plugin, List<ScriptToolDeclaration> out,
            List<String> issues) {
        out.addAll(ScriptToolDeclaration.loadTools(dir, ScriptToolDeclaration.KIND_PLUGIN, plugin, "user", issues));
        Path skills = dir.resolve("skills");
        if (!Files.isDirectory(skills)) return;
        List<Path> children = new ArrayList<Path>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(skills)) {
            for (Path child : stream) if (Files.isDirectory(child)) children.add(child);
        } catch (java.io.IOException unreadable) {
            issues.add(plugin + " 的 skills 目录读取失败: " + unreadable.getMessage());
            return;
        }
        Collections.sort(children);
        for (Path child : children)
            out.addAll(ScriptToolDeclaration.loadTools(child, ScriptToolDeclaration.KIND_PLUGIN, plugin, "user", issues));
    }

    /** 一个插件包里声明的全部脚本工具（包根 tools/ 和每个技能目录下的 tools/）；单条不合规矩的记进 issues。健康检查用 */
    public static List<ScriptToolDeclaration> scriptToolsOf(Path dir, String plugin, List<String> issues) {
        List<ScriptToolDeclaration> out = new ArrayList<ScriptToolDeclaration>();
        collectScriptTools(dir, plugin, out, issues);
        return out;
    }

    /** 批准清单里一个脚本工具要执行什么（fingerprintFiles = 内容进指纹的文件数，含入口脚本）；技能目录的脚本工具也用它。
     *  WP15：声明了要从宿主环境读取的变量时列出名字——批准的人看得见脚本能读到什么；值不显示 */
    public static String scriptToolDetail(ScriptToolDeclaration d, int fingerprintFiles) {
        StringBuilder sb = new StringBuilder("运行时: ").append(d.runtime).append("；脚本: ").append(d.entryRelative)
                .append("（内容已记入指纹");
        if (fingerprintFiles > 1)
            sb.append("，连同脚本目录下其余 ").append(fingerprintFiles - 1).append(" 个文件");
        sb.append("）；声明只读: ").append(d.readOnly ? "是" : "否")
                .append("；超时 ").append(d.timeoutSeconds).append(" 秒").append(d.envNote());
        return sb.toString();
    }

    /**
     * 复核一项可执行能力，登记它的批准状态。复核开着：指纹已在信任库才算批准，否则阻止并记入 pendingTrust。
     * 复核关闭（trust.store.v2=false）：算已批准，但在 trustNotices 里写明没有复核过。
     *
     * @param permitted 所属插件的权限声明是否已经批准（或声明无效时为 false）；false 时这一项指纹对得上也不启用
     */
    private Approval review(Runtime out, String plugin, String kind, String label, String detail,
            TrustedExecutable spec, boolean permitted) {
        boolean approved;
        if (!trustReview) {
            approved = true;
            out.trustNotices.add(plugin + " " + label + "：trust.store.v2=false，信任复核已关闭，未经复核即启用");
        } else {
            approved = permitted && trustStore != null && trustStore.isTrusted(spec);
        }
        Approval approval = new Approval(plugin, kind, label, detail, spec, approved);
        out.approvals.add(approval);
        if (!approved) {
            if (Approval.KIND_PERMISSIONS.equals(kind))
                out.pendingTrust.add(plugin + " 的权限声明未获批准，它的可执行能力一并搁置。" + detail
                        + "（/plugin approve " + plugin + " 查看并批准）");
            else
                out.pendingTrust.add(plugin + " " + label + " 未获批准，不会执行或连接。" + detail
                        + (permitted ? "" : "（它所属插件的权限声明无效或还没批准，先看上面的「权限声明」）")
                        + "（/plugin approve " + plugin + " 查看并批准）");
        }
        return approval;
    }

    private static final String CONFIG_MARK = "${userConfig.";
    private static final java.util.regex.Pattern CONFIG_PLACEHOLDER =
            java.util.regex.Pattern.compile("\\$\\{userConfig\\.([A-Za-z][A-Za-z0-9_]{0,39})\\}");
    private static final String NO_CONFIG_IN_COMMAND = "启动命令 / 参数 / 地址里不能写 ${userConfig.键}（它们会出现在进程列表和日志里）；"
            + "用户配置的值只能放进 env / headers";

    /**
     * 清单里的一条 mcpServers 声明 → 托管服务器；结构不对（缺 command / url、字段类型不对、JSON 畸形）返回 null。
     * 单条声明畸形只跳过它自己，不让整个插件的装载失败。
     *
     * <p>WP16：env / headers 的值可以写 {@code ${userConfig.键}}。留在声明里（进指纹）的是这个写法本身，值放进连接时叠上去的
     * 那一份（{@link ManagedMcp#overlay}）。写进 command / args / url 的、和别的文字拼在一起的、指向没声明的配置项的——
     * 不认这一条，原因写进 problem
     *
     * <p>WP16 第 5 条：插件声明了 pluginData 时，stdio 服务（有本地子进程）的叠层里另有 {@link PluginDataStore#ENV} = 数据目录——
     * 同样不进声明、不进指纹；远程服务没有本地进程，不给
     */
    private ManagedMcp buildManagedMcp(String plugin, String id, JsonObject spec, Path dir,
            PluginUserConfig schema, PluginConfigStore.Resolved config, StringBuilder problem, Path dataDir) {
        try {
            if (spec == null) return null;
            McpServer server = new McpServer();
            server.name = managedName(plugin, id);
            String transport = text(spec, "transport", text(spec, "type", McpServer.STDIO));
            if ("http".equalsIgnoreCase(transport)) transport = McpServer.STREAMABLE;
            server.transport = McpServer.normalizedTransport(transport);
            TrustedExecutable trustSpec;
            Map<String, String> envBinds = new TreeMap<String, String>(), headerBinds = new TreeMap<String, String>();
            Map<String, String> envValues = new TreeMap<String, String>(), headerValues = new TreeMap<String, String>();
            if (McpServer.STDIO.equals(server.transport)) {
                server.command = expandRoot(text(spec, "command", ""), dir);
                if (server.command.trim().isEmpty()) return null;
                if (mentionsConfig(server.command)) {
                    problem.append(NO_CONFIG_IN_COMMAND);
                    return null;
                }
                server.args = stringList(spec.get("args"), dir);
                if (server.args == null) return null;
                for (String arg : server.args)
                    if (mentionsConfig(arg)) {
                        problem.append(NO_CONFIG_IN_COMMAND);
                        return null;
                    }
                if (spec.has("env") && spec.get("env").isJsonObject()) {
                    for (Map.Entry<String, JsonElement> e : spec.getAsJsonObject("env").entrySet()) {
                        if (!isString(e.getValue())) return null;
                        String bound = bind(e.getKey(), e.getValue().getAsString(), dir, schema, config,
                                envBinds, envValues, problem);
                        if (bound == null) return null;
                        server.env.put(e.getKey(), bound);
                    }
                }
                // WP16 第 5 条：数据目录只放进连接时叠上去的那一份（值不进声明，换目录不用重新批准）
                if (dataDir != null) envValues.put(PluginDataStore.ENV, dataDir.toString());
                // 命令和每个参数各算一个词（2026-12-09 审计 P0-3）：以前拼成一串再按空白切，带空格的脚本路径不进指纹
                trustSpec = TrustedExecutable.of(TrustedExecutable.TYPE_PLUGIN, "plugin:" + plugin + ":mcp:" + id,
                        "user", server.command, server.args, server.env, "",
                        TrustedExecutable.referencedScripts(server.command, server.args, dir));
            } else {
                server.url = text(spec, "url", "");
                if (server.url.trim().isEmpty()) return null;
                if (mentionsConfig(server.url)) {
                    problem.append(NO_CONFIG_IN_COMMAND);
                    return null;
                }
                if (spec.has("headers") && spec.get("headers").isJsonObject()) {
                    for (Map.Entry<String, JsonElement> e : spec.getAsJsonObject("headers").entrySet()) {
                        if (!isString(e.getValue())) return null;
                        String bound = bind(e.getKey(), e.getValue().getAsString(), dir, schema, config,
                                headerBinds, headerValues, problem);
                        if (bound == null) return null;
                        server.headers.put(e.getKey(), bound);
                    }
                }
                // 远程服务器没有本地子进程，但它带来的工具照样能做事：地址与请求头同样纳入批准
                trustSpec = TrustedExecutable.of(TrustedExecutable.TYPE_PLUGIN, "plugin:" + plugin + ":mcp:" + id,
                        "user", server.url.trim(), new ArrayList<String>(), server.headers, "",
                        new ArrayList<Path>());
            }
            server.enabled = true;
            // 复核关闭时不带信任库：连接前那次复核一并跳过
            return new ManagedMcp(plugin, id, server, trustSpec, trustReview ? trustStore : null, envBinds, headerBinds,
                    envValues.isEmpty() && headerValues.isEmpty() ? null : new McpManager.LaunchOverlay(envValues, headerValues));
        } catch (RuntimeException malformed) {
            return null;
        }
    }

    /** env / headers 的一项：写了 ${userConfig.键} 就登记这次读取，返回要留在声明里的写法；没写就原样（展开插件目录）。
     *  写得不合规时把原因写进 problem 并返回 null */
    private static String bind(String name, String value, Path dir, PluginUserConfig schema,
            PluginConfigStore.Resolved config, Map<String, String> binds, Map<String, String> values, StringBuilder problem) {
        if (!mentionsConfig(value)) return expandRoot(value, dir);
        String key = placeholderKey(value);
        if (key == null) {
            problem.append(name + " 里的 ${userConfig.键} 必须单独占一个值，不能和别的文字拼在一起");
            return null;
        }
        if (schema == null || !schema.fields.containsKey(key) || config == null || !config.has(key)) {
            problem.append("它读取的用户配置项 " + key + " 没有在 manifest 的 userConfig 里声明");
            return null;
        }
        binds.put(name, key);
        values.put(name, config.text(key));
        return "${userConfig." + key + "}";
    }

    /** 这段声明文字里有没有 ${userConfig.…} */
    static boolean mentionsConfig(String value) {
        return value != null && value.contains(CONFIG_MARK);
    }

    /** 整个值就是一个 ${userConfig.键} 时返回键；嵌在别的文字里的、没写的 = null */
    static String placeholderKey(String value) {
        if (value == null) return null;
        java.util.regex.Matcher matcher = CONFIG_PLACEHOLDER.matcher(value);
        return matcher.matches() ? matcher.group(1) : null;
    }

    private static String expandRoot(String value, Path dir) {
        return value.replace("${CLAUDE_PLUGIN_ROOT}", dir.toAbsolutePath().normalize().toString());
    }

    /** args：字符串数组才认；混进非字符串（数字 / 对象 / null）返回 null */
    private static List<String> stringList(JsonElement array, Path dir) {
        List<String> out = new ArrayList<String>();
        if (array == null || array.isJsonNull()) return out;
        if (!array.isJsonArray()) return null;
        for (JsonElement e : array.getAsJsonArray()) {
            if (!isString(e)) return null;
            out.add(expandRoot(e.getAsString(), dir));
        }
        return out;
    }

    private static String text(JsonObject o, String key, String fallback) {
        return o != null && o.has(key) && isString(o.get(key)) ? o.get(key).getAsString() : fallback;
    }

    /** 清单里的标量只认字符串：数字 / 布尔不悄悄转成字符串（写错的声明按畸形处理：跳过这一条并说明） */
    private static boolean isString(JsonElement e) {
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isString();
    }

    /** stdio：命令与参数、环境变量的名字、引用脚本；远程：地址与请求头的名字（值一律不显示）。
     *  WP16：取自用户配置的那几项标出读的是哪个配置项 */
    private static String detailOf(ManagedMcp managed) {
        StringBuilder sb = new StringBuilder();
        if (McpServer.STDIO.equals(managed.server.transport)) {
            sb.append("命令: ").append(managed.spec.command);
            for (String arg : managed.spec.args) sb.append(' ').append(arg);
            sb.append(envNames("；环境变量", managed.spec.env, managed.configEnv)).append(scriptsOf(managed.spec));
        } else {
            sb.append("地址: ").append(managed.server.url)
                    .append(envNames("；请求头", managed.spec.env, managed.configHeaders));
        }
        return sb.toString();
    }

    /** 引用脚本（内容指纹已记录）的名字；没有就空 */
    private static String scriptsOf(TrustedExecutable spec) {
        if (spec.referencedScripts.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("；引用脚本（内容已记入指纹）: ");
        for (int i = 0; i < spec.referencedScripts.size(); i++) {
            if (i > 0) sb.append("、");
            sb.append(spec.referencedScripts.get(i).getFileName());
        }
        return sb.toString();
    }

    /** 环境变量 / 请求头的名字（值不显示）；没有就空。WP16：取自用户配置的那几项写明读的是哪个配置项 */
    private static String envNames(String prefix, Map<String, String> env, Map<String, String> binds) {
        if (env == null || env.isEmpty()) return "";
        List<String> names = new ArrayList<String>();
        for (String name : env.keySet()) {   // TreeMap：键序稳定
            String key = binds == null ? null : binds.get(name);
            names.add(key == null ? name : name + "（取自用户配置 " + key + "）");
        }
        return prefix + "（值不显示）: " + String.join("、", names);
    }

    /** lsp / statusLine：确实没有执行接线的声明，明确列为不支持 */
    private static void collectUnsupportedCapabilities(PluginManifest m, String plugin, Runtime out) {
        for (Map.Entry<String, String> e : m.lspServers.entrySet())
            out.unsupportedCapabilities.add(plugin + " lsp:" + e.getKey() + " → 当前不支持，不会启动");
        if (m.statusLine != null && !m.statusLine.isEmpty())
            out.unsupportedCapabilities.add(plugin + " statusLine → 当前不支持，不会执行: " + m.statusLine);
    }

    public PluginInstaller installer() { return installer; }

    /** 保留 JDK 8 编译器对泛型 DirectoryStream 的清晰推断。 */
    private static final class DirectoryStreamUtil {
        static DirectoryStream<Path> markdown(Path dir) throws java.io.IOException {
            return Files.newDirectoryStream(dir, "*.md");
        }
    }
}
