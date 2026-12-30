package com.minion.core.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 配置：classpath 默认值 + 外部覆盖（jar 同目录 config.properties，首启自动生成） */
public class Config {

    public static final String EXTERNAL_FILE_NAME = "config.properties";
    private static final String DEFAULT_RESOURCE = "/config.properties";

    /** 并发容器：界面线程与工具线程都会读写（get 无锁）；写回文件由 fileLock 串行化 */
    private final Map<String, String> props = new java.util.concurrent.ConcurrentHashMap<String, String>();
    /** 串行化 set/appendWhitelist 的“读文件→改行→写回”：以前两个线程各改一个键再整份写回，先写的键被丢掉 */
    private final Object fileLock = new Object();
    /** classpath 默认值快照（不含外部文件覆盖）：FeatureFlags 来源追溯用（§13.1） */
    private final Map<String, String> resourceDefaults = new HashMap<String, String>();
    private final Path externalFile;
    /** 只在本次运行期生效的覆盖（命令行 --config）：不写文件、不进 props；优先级高于分层链与 config.properties */
    private final Map<String, String> transientOverrides = new java.util.concurrent.ConcurrentHashMap<String, String>();
    /** §13.1 settings.json 分层链（可空=未装配，V68 原行为）；值优先于 config.properties */
    private volatile SettingsChain settingsChain;
    /** 企业安全键锁定（management.lockedKeys，2026-12-13 WP4）：随分层链一起算出来；没有锁定时对 get() 完全透明 */
    private volatile LockedKeys lockedKeys = LockedKeys.none();

    private Config(Path externalFile) { this.externalFile = externalFile; }

    /** §13.1 附加分层链（SessionManager/HeadlessRunner 按 workspace 装配；null=卸下）。企业锁定键跟着这一条链重新算 */
    public void attachSettingsChain(SettingsChain chain) {
        this.settingsChain = chain;
        this.lockedKeys = LockedKeys.of(chain);
    }

    public SettingsChain settingsChain() { return settingsChain; }

    /**
     * 只应用企业策略里的锁定键，不装配分层链（界面启动最前面用，2026-12-13 WP4）：{@code credentials.protect} 在读
     * model.json / tools.json / mcp.json 的时候就要认，那时还没有工作空间、装不了整条链。之后按工作空间装配链时会重算
     */
    public void applyEnterpriseLock() {
        if (SettingsChain.enterprisePolicyPresent()) lockTo(SettingsChain.load(jarDir(), null, null));
    }

    /** 只把这一条链上的企业锁定记下来，不装配链本身（链上的其它键不生效） */
    void lockTo(SettingsChain chain) { lockedKeys = LockedKeys.of(chain); }

    public LockedKeys lockedKeys() { return lockedKeys; }

    /** 这个键是不是被企业策略锁定了（只认企业策略给的值） */
    public boolean isLocked(String key) { return lockedKeys.isLocked(key); }

    /** 企业锁定键的生效值；没锁定返回 null */
    public String lockedValue(String key) { return lockedKeys.effective(key); }

    public static Config load() { return load(jarDir()); }

    /** @param overrideDir 外部配置文件所在目录（测试注入） */
    public static Config load(Path overrideDir) {
        return load(overrideDir, DEFAULT_RESOURCE);
    }

    /** @param defaultResource 默认值资源路径（测试注入纯净默认值，避免读到本机真实配置） */
    static Config load(Path overrideDir, String defaultResource) {
        Config c = new Config(overrideDir.resolve(EXTERNAL_FILE_NAME));
        loadResource(c.props, defaultResource);
        loadResource(c.resourceDefaults, defaultResource);
        if (Files.exists(c.externalFile)) {
            loadFile(c.props, c.externalFile);
        } else {
            try {
                Files.createDirectories(overrideDir);
                String defaults = new String(
                        readResource(defaultResource), StandardCharsets.UTF_8);
                Files.write(c.externalFile, defaults.getBytes(StandardCharsets.UTF_8));
            } catch (IOException e) {
                System.err.println("[minion] 无法生成外部配置文件: " + e.getMessage());
            }
        }
        return c;
    }

    /** jar 所在目录（workspace.json/model.json/会话目录的基准） */
    public static Path jarDir() {
        try {
            Path p = Paths.get(Config.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            return p.getParent() != null ? p.getParent() : Paths.get(".");
        } catch (Exception e) { return Paths.get("."); }
    }

    private static byte[] readResource(String name) throws IOException {
        java.io.InputStream in = Config.class.getResourceAsStream(name);
        if (in == null) throw new IOException("missing resource " + name);
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        return out.toByteArray();
    }

    private static void loadResource(Map<String, String> m, String resource) {
        try { loadLines(m, new String(readResource(resource), StandardCharsets.UTF_8).split("\\r?\\n")); }
        catch (IOException e) { throw new IllegalStateException("默认配置缺失", e); }
    }

    private static void loadFile(Map<String, String> m, Path f) {
        try { loadLines(m, Files.readAllLines(f, StandardCharsets.UTF_8).toArray(new String[0])); }
        catch (IOException e) { System.err.println("[minion] 读取外部配置失败: " + e.getMessage()); }
    }

    private static void loadLines(Map<String, String> m, String[] lines) {
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            int i = line.indexOf('=');
            if (i <= 0) continue;
            m.put(line.substring(0, i).trim(), line.substring(i + 1).trim());
        }
    }

    public String get(String key, String def) {
        // 企业锁定的键（2026-12-13 WP4）排最前面：只认企业策略给的值，运行期覆盖、环境变量、各层 settings 都不让改
        String locked = lockedKeys.effective(key);
        if (locked != null) return locked;
        String overridden = transientOverrides.get(key);
        if (overridden != null && !overridden.isEmpty()) return overridden;   // 空值的覆盖视同没给
        // §13.1 分层链（企业→用户→项目→本地→CLI→env）优先于 config.properties；
        // 链未装配/未命中时完全保持 V68（classpath 默认 + config.properties 覆盖）
        SettingsChain chain = settingsChain;
        if (chain != null) {
            String layered = chain.resolve(key);
            if (layered != null && !layered.isEmpty()) return layered;
        }
        String v = props.get(key);
        return v == null || v.isEmpty() ? def : v;
    }

    /** classpath 默认值（无外部覆盖时）；FeatureFlags 判断「显式配置 vs 默认」用（§13.1） */
    public String defaultOf(String key) { return resourceDefaults.get(key); }

    /** 这个键本次运行有没有被 --config 覆盖（不写文件；/config 报来源用）。空值的覆盖视同没给，与 get() 一致；
     *  企业锁定的键上 --config 不生效，也就不报 */
    public boolean isTransient(String key) {
        return !lockedKeys.isLocked(key) && transientSetting(key) != null;
    }

    /** --config 给了这个键什么值（不管它最终有没有生效）；没给返回 null。锁定键上这个值被忽略，/config 要把它列出来 */
    public String transientSetting(String key) {
        String value = transientOverrides.get(key);
        return value == null || value.isEmpty() ? null : value;
    }

    /** 以前缀枚举配置键（§1.1 单价表 cost.price.* 注册用）；含 classpath 默认与外部覆盖 */
    public java.util.Set<String> keysWithPrefix(String prefix) {
        java.util.Set<String> out = new java.util.HashSet<String>();
        for (String k : props.keySet()) if (k.startsWith(prefix)) out.add(k);
        return out;
    }

    public String skillsDir()    { return get("skills.dir", "./skills"); }
    /**
     * v2.4 §7.1 skills.enabled（默认 true）：关闭仅禁用新增扩展（paths 条件激活/fork/
     * 内联 shell/命名参数展开），V68 既有技能行为（扫描/合并/Skill 工具/常驻配额）完整保留。
     */
    public boolean skillsExtendedEnabled() { return Boolean.parseBoolean(get("skills.enabled", "true")); }
    /** 所有工作空间共用的只读 Markdown 知识库目录；留空则只使用项目知识库。 */
    public String sharedKnowledgeDir() { return get("knowledge.shared.dir", ""); }
    /** 三批 B1：知识库 search 走 BM25 索引（默认 true；任何异常自动回退旧全量扫描）。 */
    public boolean knowledgeSearchIndexEnabled() { return Boolean.parseBoolean(get("knowledge.search.index.enabled", "true")); }
    /** 路线图 T19 / 三批 B2：内网站点离线检索工具 SiteSearch（默认 false；另需 tools.webfetch.intranet.enabled 与非空白名单）。 */
    public boolean knowledgeSiteEnabled() { return Boolean.parseBoolean(get("knowledge.site.enabled", "false")); }
    /** 站点检索的种子 URL（逗号分隔）。 */
    public String knowledgeSiteUrls() { return get("knowledge.site.urls", ""); }
    /** 三批 B3：会话历史主动召回工具 SessionRecall（默认 true；纯只读本地，仅当前项目）。 */
    public boolean sessionRecallEnabled() { return Boolean.parseBoolean(get("session.recall.enabled", "true")); }
    /** 2.4.45 启动提速：临时输出清理的产物引用集在后台收集，不挡窗口出现（默认 true）；false 回到启动前同步收集。 */
    public boolean sessionArtifactCleanupAsyncEnabled() { return Boolean.parseBoolean(get("session.artifactCleanup.async.enabled", "true")); }
    /** 三批 D1：澄清策略 conservative（默认，零行为变化）/ proactive（opt-in 主动澄清）。 */
    public String intentClarifyPolicy() { return get("intent.clarify.policy", "conservative"); }
    /** 三批 D4：问题台账去重（默认 true；false 仅记录不去重）。 */
    public boolean intentLedgerDedupe() { return Boolean.parseBoolean(get("intent.ledger.dedupe", "true")); }
    /** 路线图 T16：意图守卫 OFF（默认，零行为变化）/ HINT / GATE；非法值一律回落 OFF。 */
    public String intentGuardMode() {
        String v = get("intent.guard.mode", "OFF").trim().toUpperCase(java.util.Locale.ROOT);
        return "HINT".equals(v) || "GATE".equals(v) ? v : "OFF";
    }
    /** 意图检查的硬超时（毫秒，500–3000）：内网小模型往返 P95 超过 3 秒时不建议开启。 */
    public int intentGuardTimeoutMs() {
        try {
            int ms = Integer.parseInt(get("intent.guard.timeoutMs", "3000").trim());
            return ms < 500 ? 500 : Math.min(ms, 3000);
        } catch (RuntimeException invalid) { return 3000; }
    }
    /** Python/Anaconda 解释器；留空时自动探测 MINION_PYTHON、Conda 和常见安装目录。 */
    public String pythonPath()   { return get("python.path", ""); }
    public String ocrPath() { return get("ocr.path", "tesseract"); }
    public String ocrLanguage() { return get("ocr.language", "chi_sim+eng"); }
    public String officePath() { return get("office.path", "soffice"); }

    /** 空间外读：true 时 Read/Grep/Glob 可读取工作区外文件（写入类工具不受影响，仍受限） */
    public boolean readAllowOutside() { return Boolean.parseBoolean(get("paths.read.allowOutside", "false")); }
    /** 空间外写：true 时 Write/Edit 越界写放行至高危确认链（会话放行/确认跳过/白名单/弹框）；false（默认）时越界写直接拒绝 */
    public boolean writeAllowOutside() { return Boolean.parseBoolean(get("paths.write.allowOutside", "false")); }
    /** 工具空输出占位：true 时成功空输出发送「输出内容为空」占位（服务端校验通过+模型可识别）；默认 false */
    public boolean emptyOutputPlaceholder() { return Boolean.parseBoolean(get("agent.emptyOutput.placeholder", "false")); }
    public boolean confirmSkip() { return Boolean.parseBoolean(get("confirm.skip", "false")); }
    /**
     * MCP 工具确认缺口应急回退（默认 false，开发说明 v2.4 §3.7 P0）：
     * 默认时 MCP 工具按高危确认（整 server 白名单键 {@code mcp:<server>} 或单工具名放行）；
     * true 时回退 V68 旧行为（MCP 永不确认），仅限应急排障，不作为长期配置。
     */
    public boolean mcpConfirmSkip() { return Boolean.parseBoolean(get("mcp.confirm.skip", "false")); }

    /**
     * MCP 的 HTTPS 连接要信任的企业根证书（2026-12-07 W10）：内网 MCP 服务器多用企业 CA 自签的证书，
     * JVM 默认信任库里没有。值是 JKS / PKCS12 密钥库或 PEM 证书文件的路径；与 JVM 默认信任<b>叠加</b>（不是替换），
     * 只给 MCP 的 HTTP 传输用。空 = 不配。
     */
    public String mcpSslTrustStore() {
        String value = get("mcp.ssl.trustStore", "");
        return value == null ? "" : value.trim();
    }

    /** 上面那个密钥库的口令（PEM 证书文件不需要）；不写按 keytool 的默认口令 changeit */
    public String mcpSslTrustStorePassword() { return get("mcp.ssl.trustStorePassword", "changeit"); }

    /**
     * 权限引擎 v2（默认 true，开发说明 v2.4 §4.1，属 0.3 明示安全修复）：
     * 13 步统一裁决管线（deny 前置、内容级 deny 免疫 bypass、模式映射）。
     * false 仅用于 legacy 对照排障。
     */
    /** Bash/PowerShell/CMD 分析器（默认 true，v2.4 §4.4 明示安全修复）；false 回退 DangerousCommands 黑名单 */
    public boolean bashAnalyzerEnabled() { return Boolean.parseBoolean(get("bash.analyzer.enabled", "true")); }

    /** v2.4 §9.1：transcript JSONL 双写层（默认 false=legacy 单写；replica-offline 开启双写） */
    public boolean transcriptJsonl() { return Boolean.parseBoolean(get("session.transcript.jsonl", "false")); }

    /**
     * v2.4 §3.1/§4.5 Read/Edit/Write 的 CC 语义：Read 去重 stub、read-before-write、
     * 整文件哈希冲突校验。默认 false 完整保留 V68（14.3 开关表）。读状态登记本身
     * 无条件（纯簿记不影响行为），仅消费侧受此开关控制。
     */
    public boolean readCcSemantics() { return Boolean.parseBoolean(get("read.ccSemantics", "true")); }

    /**
     * v2.4 §4.6 SecretStore 加固（默认 true，0.3 明示安全修复例外）：随机主密钥 + DPAPI/PBKDF2
     * + AES/GCM + 旧 CBC 数据迁移。false 完整回退旧实现（可预测密钥 CBC，仅应急排障）。
     */
    public boolean secretStoreV2() { return Boolean.parseBoolean(get("secret.store.v2", "true")); }

    /**
     * 2026-12-07 W4：tools.json（数据库密码、SSH 密码/口令）与 mcp.json（鉴权头、名字含 token/secret/key/password
     * 的 headers/env）里的凭据是否收口进 SecretStore——磁盘上只存 secret: 引用，旧明文读入时自动迁移并写回。
     * 默认 true；写 false 回退明文落盘（与此前一致）。密钥库不可用时两种设置都自动退回明文，不丢配置。重启生效。
     */
    public boolean credentialsProtect() { return Boolean.parseBoolean(get("credentials.protect", "true")); }

    /**
     * v2.4 §4.8 SSH TOFU（默认 true，0.3 明示安全修复例外）：首次连接未知主机警告并询问
     * （确认后记录 known_hosts），指纹变化按中间人拒绝。false 回退旧 StrictHostKeyChecking=no。
     */
    public boolean sshStrictHostKey() { return Boolean.parseBoolean(get("ssh.strictHostKey", "true")); }

    /**
     * v2.4 §10.9 可执行配置持续信任（默认 true，第 7 个 0.3 明示安全修复例外，2026-11-22 裁决）：
     * 项目 Hook/MCP stdio/LSP/statusLine/Skill 内联 shell 等启动命令按指纹持久批准，
     * 内容变化（git pull/外部编辑/升级）即失效待重新批准，未批准不启动子进程。
     * false 仅应急排障（回退无持续复核的旧行为）。
     */
    public boolean trustStoreEnabled() { return Boolean.parseBoolean(get("trust.store.v2", "true")); }

    /**
     * 2026-12-07 内网效能升级 W7：声明了 readOnly=true 且批准仍然有效的脚本工具（插件 / 技能目录 tools/ 下的声明）
     * 每次调用是否免确认。默认 false = 每次调用都确认；脚本以当前用户全部权限运行，本机没有 OS 沙箱，
     * 免确认只认「声明只读 + 批准有效 + 这里打开」，声明 highRisk=true 的永远确认。
     */
    public boolean pluginsScriptToolsReadOnlySkipConfirm() {
        return Boolean.parseBoolean(get("plugins.scriptTools.readOnlySkipConfirm", "false"));
    }

    /**
     * 脚本工具的子进程是不是继承宿主的全部环境变量（2026-12-14 能力补齐 WP15）。默认 false = 只带系统基础项和声明里写明的变量
     * （模型密钥 MINION_MODEL_KEY、代理凭据、各种 token 默认到不了脚本）。true 退回 WP15 之前的做法——只在迁移老插件、
     * 并且清楚脚本会读到哪些变量时才打开；界面和无界面两条装配路径读的是同一个值。
     */
    public boolean pluginsScriptToolsFullHostEnv() {
        return Boolean.parseBoolean(get("plugins.scriptTools.fullHostEnv", "false"));
    }

    /**
     * 2026-12-07 内网效能升级 W8：外部插件包（市场安装与 .zip 离线导入）是否必须有受信公钥的数字签名。
     * 默认 false = 不强制；内网推广后管理员切 true。无论取值如何，带了签名却验不过的包一律拒。
     */
    public boolean pluginsRequireSignature() {
        return Boolean.parseBoolean(get("plugins.requireSignature", "false"));
    }

    /**
     * v2.4 §4.7 用户项目 hook 开关（P1-D 接线）：仅控制用户自定义 cc-hooks.json 项目 hook。
     * 未显式设置时保持 2.4.32 行为（已批准项目 hook 照常跑）；显式 false 只暂停用户项目 hook，
     * 已批准插件 hook / 安全策略 hook 不受影响；hooks.disableAll 仍是全部 hook 的唯一紧急总闸。
     */
    public boolean hooksEnabled() { return Boolean.parseBoolean(get("hooks.enabled", "false")); }

    /** HookSystem 绑定的项目 hook 使能判定：只有显式配置 hooks.enabled=false 才暂停项目 hook（缺省保持旧行为）。 */
    public boolean hooksProjectEnabled() { return get("hooks.enabled", null) == null || hooksEnabled(); }

    /** §4.7 应急总闸：true 时不再启动任何 Hook；由 AgentLoop 绑定到 HookSystem，每次用到时现读 */
    public boolean hooksDisableAll() { return Boolean.parseBoolean(get("hooks.disableAll", "false")); }

    /** §4.7 超时行为（P1-D 接线到 HookSystem）：ask（默认，保持旧 fail-ask 行为）| deny（超时直接阻断）；其余非法值回落 ask */
    public String hooksTimeoutBehavior() {
        String v = get("hooks.timeoutBehavior", "ask").toLowerCase(java.util.Locale.ROOT);
        return "deny".equals(v) ? "deny" : "ask";
    }

    /** 技能内联 shell 注入总开关（P1-D 接线）：出厂默认 false 关闭；开启仍需过来源限制、Shell 分析器、权限与信任复核 */
    public boolean skillsShellInjection() { return Boolean.parseBoolean(get("skills.shellInjection", "false")); }

    /** 会话清理保留天数（P1-D 接线）：0（默认）不清理；>0 只清理最后活动早于该天数且不在保护名单里的会话文件 */
    public int sessionCleanupPeriodDays() { return clampInt(get("session.cleanupPeriodDays", "0"), 0, 0, 3650); }

    /** MCP 信任目录路径：mcp.readonly.trustFile 为空时取配置目录下 mcp-readonly-trust.json */
    public Path mcpReadonlyTrustFilePath() {
        String raw = get("mcp.readonly.trustFile", "").trim();
        if (raw.isEmpty()) return externalFile.getParent().resolve("mcp-readonly-trust.json");
        Path p = Paths.get(raw);
        return p.isAbsolute() ? p : externalFile.getParent().resolve(p).normalize();
    }

    /** MCP 并行候选 server 白名单（逗号分隔）：非空时收窄 parallelSafe；仍需信任目录证明 parallelSafe 才生效 */
    public String mcpTrustedConcurrencyServers() { return get("mcp.trustedConcurrencyServers", ""); }

    /** P2 声明式批次扩展（id / expect / onError / ${step.*}）开关：2.4.35 起默认 true，显式设 false 回退旧批次 JSON 行为（带新字段拒绝执行） */
    public boolean batchExtendedSchemaEnabled() { return Boolean.parseBoolean(get("tools.batch.extendedSchema.enabled", "true")); }

    /** v2.4 §1.4 max_tokens 截断两级恢复总开关（默认 true；现状已有 hint 续写，此为增强不收紧） */
    public boolean llmAutoContinueEnabled() { return Boolean.parseBoolean(get("llm.autoContinue.enabled", "true")); }

    /** §1.4 升档目标（默认 64000，受模型 maxOutputTokens 上限约束） */
    public int llmEscalatedMaxTokens() { return (int) longOf("llm.escalatedMaxTokens", 64000); }

    /** §1.4 续写次数上限（默认 12=V68 现状；cc 语义可配 3） */
    public int llmMaxContinueRecovery() { return (int) longOf("llm.maxContinueRecovery", 12); }

    /** v2.4 §1.5 token 预算（默认 true；无预算输入时零影响） */
    public boolean budgetEnabled() { return Boolean.parseBoolean(get("budget.enabled", "true")); }

    /**
     * v2.4 §2.2 元数据驱动并行（tools.parallel.metadataDriven 默认 false=沿用按名判定；
     * replica-offline 开启）。批大小上限 tools.maxConcurrency 仅新调度器生效（replica 默认 2）。
     */
    public boolean toolsParallelMetadataDriven() { return Boolean.parseBoolean(get("tools.parallel.metadataDriven", "true")); }

    /** P1-C 只读并行+写互斥并按调用序回执调度总开关（默认 false=沿用旧 ToolBatchScheduler；推荐生产验证后设 true） */
    public boolean toolsOrderedConcurrencyEnabled() { return Boolean.parseBoolean(get("tools.orderedConcurrency.enabled", "false")); }

    /** P1-C 后台子 Agent 完成通知模式：batch_boundary（默认，安全点合批）或 immediate（单条即时） */
    public String agentChildNoticeMode() {
        String value = get("agent.childNotice.mode", "batch_boundary");
        return value != null && "immediate".equalsIgnoreCase(value.trim()) ? "immediate" : "batch_boundary";
    }

    /** 运行中引导直接送达（steer.immediateDelivery，默认 true）：模型正在输出或工具正在执行时，用户发来的引导在最近的安全检查点
     *  打断当前这一步、立即让模型读到；设 false 回退旧时机（等当前这一步执行完，下一个排空点才读）。每次用到时现读 */
    public boolean steerImmediateDelivery() { return Boolean.parseBoolean(get("steer.immediateDelivery", "true")); }

    /** v2.4 §5.1 microcompact（默认 false=legacy；replica-offline 开启）；闲置阈值分钟数可配 */
    public boolean microcompactEnabled() { return Boolean.parseBoolean(get("microcompact.enabled", "false")); }

    public int microcompactIdleMinutes() { return (int) longOf("microcompact.idleMinutes", 60); }

    /** v2.4 §5.2 autocompact 公式制阈值（默认 false=沿用 150K 现状） */
    public boolean autocompactFormula() { return Boolean.parseBoolean(get("autocompact.formula", "false")); }

    /** Qwen 并行工具调用（2026-12-07）：auto（单次输出预算 ≥4096 且不是恢复轮时放开）/ true / false（每轮只允许一个，即此前行为） */
    public String qwenParallelToolCalls() { return get("llm.qwen.parallelToolCalls", "auto"); }

    /** 保持请求前缀稳定（2026-12-07）：发出去的历史不再被原地改写，只靠正式压缩收敛；不发任何私有缓存头 */
    public boolean preservePrefixCache() { return Boolean.parseBoolean(get("context.preservePrefixCache", "true")); }

    /** 是否按任务关键词动态裁剪重型工具的 schema（2026-12-07）；关掉则每次请求都带全量已启用工具，tools 数组稳定 */
    public boolean toolsSchemaRouterEnabled() { return Boolean.parseBoolean(get("tools.schemaRouter.enabled", "false")); }

    /** v2.4 §5.3 压缩后文件重读（默认 true；无读状态时零影响） */
    public boolean compactRestoreEnabled() { return Boolean.parseBoolean(get("compact.restore.enabled", "true")); }

    /** v2.5 §6.1 MINION.md 分层指令加载（instructions.enabled 默认 true，2026-12-02 起毕业默认开启）；--bare 仍禁用 */
    public boolean instructionsEnabled() { return Boolean.parseBoolean(get("instructions.enabled", "true")); }

    public int childRoundLimit() {
        try { return Math.max(1,Math.min(1000,Integer.parseInt(get("agent.child.roundLimit","100").trim()))); }
        catch (RuntimeException invalid) { return 100; }
    }

    /** 子 Agent 连续空转（只有思考 / 工具调用被截断）多少轮后以 output_limit 结束；默认 2，夹 1..6 */
    public int childMaxEmptyRounds() {
        try { return Math.max(1,Math.min(6,Integer.parseInt(get("agent.child.maxEmptyRounds","2").trim()))); }
        catch (RuntimeException invalid) { return 2; }
    }

    /** 代码子任务（requiresMerge）在自己的 git worktree 里可以用 Bash / Build 编译、跑测试自测；默认开 */
    public boolean childWorktreeSelfTest() { return Boolean.parseBoolean(get("agent.child.worktreeSelfTest", "true")); }

    public boolean episodeMemoryEnabled() {
        return Boolean.parseBoolean(get("memory.episodes.enabled", "true"));
    }

    /** v2.4 §5.4 ToolSearch 工具注册（toolsearch.enabled 默认 true，2026-12-02 起毕业默认开启） */
    public boolean toolSearchEnabled() { return Boolean.parseBoolean(get("toolsearch.enabled", "true")); }

    /** v2.4 §8.2/§8.3 团队（team.enabled 默认 false；replica-offline 开启时注册 Team 工具） */
    public boolean teamEnabled() { return Boolean.parseBoolean(get("team.enabled", "false")); }

    /** v2.4 §13.2 提交归因（attribution.commit 默认 true）：commit 追加 Generated with Minion + Co-Authored-By */
    public boolean attributionCommit() { return Boolean.parseBoolean(get("attribution.commit", "true")); }

    /** v2.4 §1.1 成本统计（默认 true，纯统计无副作用） */
    public boolean costTrackingEnabled() { return Boolean.parseBoolean(get("cost.tracking.enabled", "true")); }

    /** P1-5 会话级 token 与工具成本账本开关（默认 false，仅只读统计不影响压缩或模型调用）。 */
    public boolean costLedgerEnabled() { return Boolean.parseBoolean(get("cost.ledger.enabled", "false")); }

    /** P2-2 交付物摘要清单开关（默认 false，关闭时 status 输出与旧版逐字一致、不建 deliverables/ 目录；每次用时现读）。 */
    public boolean deliverableManifestEnabled() { return Boolean.parseBoolean(get("deliverable.manifest.enabled", "false")); }

    /** 组合 2 第一批 证据图摘要导出开关（默认 true，只导出哈希与引用、不存正文；关闭时不写任何文件；每次用时现读）。 */
    public boolean evidenceGraphEnabled() { return Boolean.parseBoolean(get("evidence.graph.enabled", "true")); }
    public boolean evidenceFormPreviewEnabled() { return Boolean.parseBoolean(get("evidence.formPreview.enabled", "true")); }
    /** 组合 2 第三批 /work 多对话任务总览开关（默认 true；关闭时命令只回一行提示，不收集任何数据） */
    public boolean workQueueEnabled() { return Boolean.parseBoolean(get("work.queue.enabled", "true")); }

    /** P2-3 跨工具诊断 ring buffer 开关（默认 false；关闭时每次工具调用只多一次开关判断，不解析不分配；每次用时现读）。 */
    public boolean diagnosticRingEnabled() { return Boolean.parseBoolean(get("diagnostic.ring.enabled", "false")); }
    /** P2-3 诊断 ring buffer 容量（默认 256，解析不出来按 256，夹到 32..1024）；新建会话装配工具时读一次。 */
    public int diagnosticRingCapacity() { return clampInt(get("diagnostic.ring.capacity", "256"), 256, 32, 1024); }
    public long costLedgerTokenWarn() { try { return Long.parseLong(get("cost.ledger.token.warn", "0").trim()); } catch (RuntimeException e) { return 0L; } }

    /** v2.4 §1.1 缓存打破检测（默认 true） */
    public boolean cacheBreakDetectEnabled() { return Boolean.parseBoolean(get("cost.cachebreak.detect", "true")); }

    /** v2.4 §3.3 shell 快照（默认 false 保守：先验证不破坏现有执行；replica-offline 开启） */
    public boolean bashSnapshotEnabled() { return Boolean.parseBoolean(get("bash.snapshot.enabled", "false")); }

    /** v2.4 §8.2 协调器模式（agent.coordinatorMode 默认 false）：system prompt 增补协调器分工段 */
    public boolean agentCoordinatorMode() { return Boolean.parseBoolean(get("agent.coordinatorMode", "false")); }

    /** J 批：协调队列默认并行度（agent.childConcurrency，夹 1..16）；运行期仍可用 child_capacity 覆盖。
     *  键缺失或写错时的回落值是 2（Win7 / 8GB 资源兜底）：写错的配置不能反而换来更高的并行度 */
    public int childConcurrency() {
        int n;
        try { n = Integer.parseInt(get("agent.childConcurrency", "2").trim()); }
        catch (NumberFormatException e) { n = 2; }
        return Math.max(1, Math.min(16, n));
    }

    /** v2.4 §3.2 Monitor（tools.monitor.enabled 默认 false=legacy；replica-offline 开启） */
    public boolean toolsMonitorEnabled() { return Boolean.parseBoolean(get("tools.monitor.enabled", "false")); }

    /** v2.4 §6.2 autoDream 空闲整理（memory.dream.enabled；2026-12-02 起默认开，写 false 关） */
    public boolean memoryDreamEnabled() { return Boolean.parseBoolean(get("memory.dream.enabled", "true")); }

    public int memoryDreamMinHours() { return (int) longOf("memory.dream.minHours", 24); }

    /** W16 空闲整理提炼的候选记忆：默认 false 一律进待核验区（记忆面板里人工确认）；
     *  true 时也只有够得上有限资格的才自动核验（WP5，AutoDreamExtractor.eligibility：用户偏好 / 纠正类、不针对旧条目、不敏感、
     *  置信度 ≥0.9、证据一字不改出自真实用户说的话、不是一次性说法也没有超出原文的概括）；其余照旧等人工 */
    public boolean memoryAutoApproveVerified() { return Boolean.parseBoolean(get("memory.autoApproveVerified", "false")); }

    /** W16 召回精排：词法召回之后再让审查角色的模型选一遍（多一次侧路请求）；默认关，内网低延迟模型可开 */
    public boolean memoryLlmRecallEnabled() { return Boolean.parseBoolean(get("memory.llmRecall.enabled", "false")); }

    /** WP6 记忆精排那一次侧路请求的整次墙钟超时，毫秒（memory.llmRecall.timeoutMs，默认 5000，夹 500..30000）：
     *  到点就放弃、保留词法结果，不进侧路通道的限流等待 */
    public long memoryLlmRecallTimeoutMs() { return clampLong(get("memory.llmRecall.timeoutMs", "5000"), 5000L, 500L, 30000L); }

    /** WP6 记忆精排那一次侧路请求的输出上限，token（memory.llmRecall.maxTokens，默认 256，夹 64..1024） */
    public int memoryLlmRecallMaxTokens() { return clampInt(get("memory.llmRecall.maxTokens", "256"), 256, 64, 1024); }

    /** W18 任务时间轴：每次任务把轮次耗时 / TTFT / KV 前缀 / 工具 / StopGate 判定 / 子 Agent 写进
     *  <工作区>/.minion/traces/<会话>.jsonl，界面「诊断」页只读回放。默认开；关掉后不写文件、「诊断」页为空 */
    public boolean traceEnabled() { return Boolean.parseBoolean(get("trace.enabled", "true")); }

    /** v2.4 §5.6 工具结果预算（toolResults.budget.enabled 默认 false；超预算旧结果请求侧折叠） */
    public boolean toolResultsBudgetEnabled() { return Boolean.parseBoolean(get("toolResults.budget.enabled", "false")); }

    public int toolResultsBudgetChars() { return (int) longOf("toolResults.budget.chars", 2000); }

    /** v2.4 §5.7 会话记忆辅助压缩（compact.sessionMemory.enabled 默认 false=legacy） */
    public boolean compactSessionMemoryEnabled() { return Boolean.parseBoolean(get("compact.sessionMemory.enabled", "false")); }

    /** v2.4 §5.8 工具调用摘要（toolSummary.enabled 默认 false=legacy；replica-offline 开启） */
    public boolean toolSummaryEnabled() { return Boolean.parseBoolean(get("toolSummary.enabled", "false")); }

    /** v2.4 §3.1 LSP（lsp.enabled 默认 false 保守起步；Win7 x64 实机验收覆盖开启态） */
    public boolean lspEnabled() { return Boolean.parseBoolean(get("lsp.enabled", "false")); }

    /** 组合 3 第二批：编辑成功后向已在运行的 LSP server 要新版本诊断（默认 true；lsp.enabled=false 时没有意义） */
    public boolean lspEditDiagnosticsEnabled() { return Boolean.parseBoolean(get("lsp.editDiagnostics.enabled", "true")); }

    /** §3.1 LSP server 命令表（lsp.servers.<lang>=<command>；如 lsp.servers.python=pylsp） */
    public java.util.Map<String, String> lspServers() {
        java.util.Map<String, String> out = new java.util.LinkedHashMap<String, String>();
        for (String key : keysWithPrefix("lsp.servers.")) {
            String lang = key.substring("lsp.servers.".length());
            String command = get(key, "");
            if (!lang.isEmpty() && !command.trim().isEmpty()) out.put(lang, command.trim());
        }
        return out;
    }

    /** v2.4 §3.9 内网 WebFetch（tools.webfetch.intranet.enabled 默认 false；总验收覆盖开启态） */
    public boolean toolsWebfetchIntranetEnabled() { return Boolean.parseBoolean(get("tools.webfetch.intranet.enabled", "false")); }

    /** §3.9 内网白名单（逗号分隔：域名后缀 / 单 IP / CIDR） */
    public String toolsWebfetchIntranetAllowlist() { return get("tools.webfetch.intranet.allowlist", ""); }

    /** WebFetch / SiteSearch 的 User-Agent（tools.webfetch.userAgent，默认 minion/0.1；留空也按默认）。
     *  个别站点对非浏览器 UA 返回 403，可改成浏览器式 UA（2026-12-03） */
    public String toolsWebfetchUserAgent() {
        String ua = get("tools.webfetch.userAgent", "minion/0.1");
        return ua == null || ua.trim().isEmpty() ? "minion/0.1" : ua.trim();
    }

    /** 自动压缩熔断后连续多少次主请求成功就自动复位（autocompact.resetAfterTurns，默认 5；≤0 = 不自动复位） */
    public int autocompactResetAfterTurns() { return clampInt(get("autocompact.resetAfterTurns", "5"), 5, 0, 100); }

    /** 侧路请求（压缩摘要 / 标题 / 空闲整理等；记忆精排的那次请求不走侧路通道，它自带整次墙钟超时，见 memory.llmRecall.timeoutMs）
     *  遇限流/过载时的等待预算，毫秒（sidequery.rateLimitBudgetMs，默认 180000；0 = 立即放弃） */
    public long sidequeryRateLimitBudgetMs() { return clampLong(get("sidequery.rateLimitBudgetMs", "180000"), 180000L, 0L, 30 * 60 * 1000L); }

    /** 单个子任务本次运行的累计 token 上限（agent.child.maxTokensPerRun，每次模型请求的输入 token 也算；出厂 3000000，0 = 不限制；热修设计 §3.6） */
    public long childMaxTokensPerRun() { return clampLong(get("agent.child.maxTokensPerRun", "0"), 0L, 0L, Long.MAX_VALUE / 4); }
    /** 非交互子Agent的任意run_code默认拒绝；true=明确恢复旧的分析通道，仍有危险子串检查。 */
    public boolean agentChildPythonRunCode(){return Boolean.parseBoolean(get("agent.child.pythonRunCode","false"));}

    /** 子 Agent 只读工具等主目录读锁的最长时间，毫秒（agent.child.readLockWaitMs，默认 2000；超时后不再等、直接读；≤0 = 一直等） */
    public long childReadLockWaitMs() { return clampLong(get("agent.child.readLockWaitMs", "2000"), 2000L, 0L, 600000L); }

    /** 并行子 Agent 与主 Agent 共用按端点的限流准入（agent.admission.enabled，默认开）：某一路撞 429/529 后其余路排队等，不再各自撞端点 */
    public boolean agentAdmissionEnabled() { return Boolean.parseBoolean(get("agent.admission.enabled", "true")); }

    /** 后台子 Agent / 团队成员的高危确认是否冒泡到主界面的确认卡（agent.child.permissionBubble，默认开）；
     *  关掉、或界面不支持（命令行 / 无界面）时保持原来的“后台问 = 拒” */
    public boolean childPermissionBubble() { return Boolean.parseBoolean(get("agent.child.permissionBubble", "true")); }

    /** git worktree add（代码子任务的隔离目录检出）的超时，毫秒（agent.worktree.timeoutMs，默认 120000）；其余隔离 git 操作仍 30 秒 */
    public long worktreeTimeoutMs() { return clampLong(get("agent.worktree.timeoutMs", "120000"), 120000L, 5000L, 600000L); }

    /** 每个会话目录下最多保留的检查点条数（checkpoint.maxEntries，默认 300；超出按创建时间淘汰最旧的；0 = 不淘汰） */
    public int checkpointMaxEntries() { return clampInt(get("checkpoint.maxEntries", "300"), 300, 0, 100000); }

    /** 持久化用户消息到检查点水位，启用生产 code/both rewind；失败时本轮 fail-closed，不发出模型请求。 */
    public boolean checkpointMessageLevel() { return Boolean.parseBoolean(get("checkpoint.messageLevel", "true")); }

    /** 界面字体栈（ui.font.family，默认空 = 样式表里的 "Segoe UI", "Microsoft YaHei UI", "Microsoft YaHei", sans-serif）。
     *  内网 Win7 若中文回落不理想，可填 "Microsoft YaHei UI", sans-serif 之类整条字体栈（2026-12-03） */
    public String uiFontFamily() { String v = get("ui.font.family", ""); return v == null ? "" : v.trim(); }

    /** 子 Agent 转录每多少条事件写一次快照（agent.child.transcript.snapshotEvery，默认 20，夹 1..1000；状态变化 / 压缩 / 结束时总会写） */
    public int childTranscriptSnapshotEvery() { return clampInt(get("agent.child.transcript.snapshotEvery", "20"), 20, 1, 1000); }

    /** WP13：子 Agent 返回时主 Agent 空闲，是否自动续接没做完的任务（agent.resumeOnChildReturn，默认关：基线门禁未过，只做 opt-in）。
     *  只续接停在响应流中断上的任务（唯一一种子 Agent 会继续跑的异常停点），同一任务最多 3 次，不重放用户指令；
     *  模型请求失败等其余异常结束、用户停止、预算边界、等待用户都不续。
     *  单次运行的无界面模式（-p）进程跑完就退出，不支持，结束时会明说还有结果没处理。建会话 / 装载会话时读。 */
    public boolean resumeOnChildReturn() { return Boolean.parseBoolean(get("agent.resumeOnChildReturn", "false")); }

    /** WP13：子 Agent 无进展提醒（agent.noProgressReminder）：off 关（默认）/ ui 只在界面提醒 / model 另把提醒送进下一轮对话。
     *  默认关：基线门禁未过只做 opt-in；model 档没有做过真实模型的 token / 时延实测，实测之前不要开。
     *  等权限、等用户、已取消、已结束、旧执行的子 Agent 不提醒；无进展不是失败，不会自动停止。 */
    public String noProgressReminder() {
        String value = get("agent.noProgressReminder", "off");
        value = value == null ? "off" : value.trim().toLowerCase(java.util.Locale.ROOT);
        return "ui".equals(value) || "model".equals(value) ? value : "off";
    }
    /** 无进展多久后第一次提醒（分钟，夹 1..1440）；之后每次间隔翻倍，封顶 agent.noProgressReminder.maxMinutes */
    public long noProgressReminderFirstMinutes() { return clampLong(get("agent.noProgressReminder.firstMinutes", "15"), 15L, 1L, 1440L); }
    /** 无进展提醒的最大间隔（分钟，夹 1..10080）；比首次阈值还小时按首次阈值算 */
    public long noProgressReminderMaxMinutes() { return clampLong(get("agent.noProgressReminder.maxMinutes", "240"), 240L, 1L, 10080L); }

    /** 内网浏览器方案 BR12：主 Agent 是否被提示把网页 / 内网站点上的多步操作派给 browser 子 Agent（browser.subagent.auto，默认开——方案 §5.2）。
     *  只在浏览器插件启用后起作用（插件默认关）；关了之后只显式 /browser，或者主 Agent 自己调浏览器工具。建会话 / 装载会话时读。 */
    public boolean browserSubagentAuto() { return Boolean.parseBoolean(get("browser.subagent.auto", "true")); }

    /** 内网浏览器方案 BR13：右侧「浏览器」面板的画面帧率上限（browser.screencast.fps，默认 2，夹 1..30）；到得太密的帧只回执不交给面板。新会话生效 */
    public int browserScreencastFps() { return clampInt(get("browser.screencast.fps", "2"), 2, 1, 30); }
    public boolean browserMirrorAdaptiveFps() { return Boolean.parseBoolean(get("browser.mirrorAdaptiveFps", "true")); }
    public int browserMirrorAdaptiveTargetFps() { return clampInt(get("browser.mirrorAdaptiveTargetFps", "15"), 15, 3, 30); }
    public int browserMirrorAdaptiveHoldMs() { return clampInt(get("browser.mirrorAdaptiveHoldMs", "3000"), 3000, 500, 15000); }

    /** 2.4.46 工作区自动挂载：当前对话第一次做真实页面动作并成功时，工作区自动挂到该动作实际作用的页签（每次用到时现读） */
    public boolean browserWorkspaceAutoShowEnabled() { return Boolean.parseBoolean(get("browser.workspaceAutoShow.enabled", "true")); }
    /** 2.4.46 镜像观看优先跟随本会话和子 Agent 家族的租约页，地址栏与页签下拉的归属标签跟着走 */
    public boolean browserMirrorLeaseFollowEnabled() { return Boolean.parseBoolean(get("browser.mirrorLeaseFollowEnabled", "true")); }
    /** 2.4.46 非最小化后台页的兜底截图参数优化与自动重试 */
    public boolean browserMirrorHiddenShotRecoverEnabled() { return Boolean.parseBoolean(get("browser.mirrorHiddenShotRecoverEnabled", "true")); }
    /** 2.4.46 非最小化后台页截图超时后的重试间隔（毫秒，夹 1500..15000）；窗口最小化仍按原 15 秒保护 */
    public int browserMirrorHiddenRetryMs() { return clampInt(get("browser.mirrorHiddenRetryMs", "4000"), 4000, 1500, 15000); }
    /** 2.4.46 切对话时若正停在「浏览器」页，工作区保持展开并跟随新对话的租约页 */
    public boolean browserMirrorSessionSwitchFollowEnabled() { return Boolean.parseBoolean(get("browser.mirrorSessionSwitchFollowEnabled", "true")); }
    /** 2.4.46 主窗口最小化时暂停兜底截图与画面解码交付（只保留推流回执保活连接） */
    public boolean browserMirrorViewerSuspendedEnabled() { return Boolean.parseBoolean(get("browser.mirrorViewerSuspendedEnabled", "true")); }
    /** 2.4.46 「运行」页的浏览器回执只显示当前对话及其子 Agent 家族的 */
    public boolean browserRuntimeReceiptSessionScopeEnabled() { return Boolean.parseBoolean(get("browser.runtimeReceiptSessionScopeEnabled", "true")); }
    /** 2.4.46 委托批：内置 browser 子 Agent 继承父页面租约（自己的句柄，租约归在父会话名下、下命令的记成子会话）；关掉回第一批的独立子租约 */
    public boolean browserChildInheritParentTabEnabled() { return Boolean.parseBoolean(get("browser.childInheritParentTab.enabled", "true")); }
    /** 2.4.46 委托批：切对话后工作区没开着时，把「预览」页的成果列表换成新对话的（只换列表，不弹文件） */
    public boolean browserWorkspacePreviewSyncEnabled() { return Boolean.parseBoolean(get("browser.workspacePreviewSyncEnabled", "true")); }

    /** WP14：自动化调度参数（都是数值，不是开关；装配调度器时经 {@code LocalJobs#tune} 生效）。
     *  到点之后这么久还没能派给对话（对话一直忙、机器休眠）就记一次「已跳过」，等下一次，不补跑（秒，夹 10..86400） */
    public long automationMisfireGraceSeconds() { return clampLong(get("automation.misfireGraceSeconds", "300"), 300L, 10L, 86400L); }
    /** 瞬时派发故障的退避起点（秒，夹 1..3600）：每次失败后翻倍，封顶 automation.retry.maxSeconds */
    public long automationRetryBaseSeconds() { return clampLong(get("automation.retry.baseSeconds", "30"), 30L, 1L, 3600L); }
    /** 瞬时派发故障的退避封顶（秒，夹 1..86400）；比起点的秒数还小时按起点算 */
    public long automationRetryMaxSeconds() { return clampLong(get("automation.retry.maxSeconds", "900"), 900L, 1L, 86400L); }
    /** 瞬时派发故障最多尝试这么多次就停用等人工（夹 1..10）。只重试确认还没交给模型执行的派发故障 */
    public long automationRetryMaxAttempts() { return clampLong(get("automation.retry.maxAttempts", "5"), 5L, 1L, 10L); }
    /** 每项计划任务保留多少条运行记录（旧的先出；夹 1..500）。记录里只有状态、时间、原因分类和一句摘要 */
    public long automationHistoryPerJob() { return clampLong(get("automation.historyPerJob", "20"), 20L, 1L, 500L); }

    /** 团队回执投递失败多少次后进 dead_letter（team.outbox.maxAttempts，默认 300；之后仍可人工重投） */
    public int teamOutboxMaxAttempts() { return clampInt(get("team.outbox.maxAttempts", "300"), 300, 1, 100000); }

    /** 团队执行租约有效期（team.lease.ttlMs，默认 60000；进程崩溃后需等过期才允许恢复判定） */
    public long teamLeaseTtlMillis() { return clampLong(get("team.lease.ttlMs", "60000"), 60000L, 5000L, 30 * 60 * 1000L); }

    /** 团队执行租约心跳间隔（team.lease.heartbeatMs，默认 10000；自动限制为 TTL 的三分之一以内） */
    public long teamLeaseHeartbeatMillis() {
        long ttl = teamLeaseTtlMillis();
        long value = clampLong(get("team.lease.heartbeatMs", "10000"), 10000L, 1000L, ttl);
        return Math.max(1000L, Math.min(value, Math.max(1000L, ttl / 3)));
    }

    private static int clampInt(String raw, int fallback, int min, int max) {
        int v; try { v = Integer.parseInt(raw == null ? "" : raw.trim()); } catch (NumberFormatException e) { v = fallback; }
        return Math.max(min, Math.min(max, v));
    }
    private static long clampLong(String raw, long fallback, long min, long max) {
        long v; try { v = Long.parseLong(raw == null ? "" : raw.trim()); } catch (NumberFormatException e) { v = fallback; }
        return Math.max(min, Math.min(max, v));
    }

    /** v2.4 §12.3 本地 IDE 桥接（ide.bridge.enabled 默认 false；开启后监听 127.0.0.1 供 VS Code 1.70+ 插件发现） */
    public boolean ideBridgeEnabled() { return Boolean.parseBoolean(get("ide.bridge.enabled", "false")); }

    private long longOf(String key, long fallback) {
        try { return Long.parseLong(get(key, String.valueOf(fallback)).trim()); }
        catch (Exception e) { return fallback; }
    }

    public boolean permissionEngineV2() { return Boolean.parseBoolean(get("permission.engine.v2", "true")); }
    /** read-only / workspace-write / full；未知值回落 workspace-write。 */
    public String permissionMode() { String mode=get("permission.mode","workspace-write").toLowerCase(); return mode.matches("read-only|workspace-write|full")?mode:"workspace-write"; }
    public String contextOutputMode() { return get("context.outputMode", "balanced"); }
    public String contextReadMode() { return get("context.readMode", "chunked"); }
    /** 输入框发送键：true=Enter 发送（Ctrl+Enter 换行）；false=Ctrl+Enter 发送（Enter 换行）；无键（空/旧配置）默认 true */
    public boolean enterSends() { return Boolean.parseBoolean(get("input.enterSends", "true")); }
    /** 历史输入（2.4.44 M1）：输入框为空时上、下键翻已发送的正文；false 时既不读也不写磁盘、也不翻历史。每次用到时现读 */
    public boolean promptHistoryEnabled() { return Boolean.parseBoolean(get("input.promptHistory.enabled", "true")); }
    /** 草稿跨重启落盘（2.4.44 M3）：输入框里没发出去的草稿记在程序目录 .minion/drafts；false 时既不读也不写磁盘，
     *  并删掉这个会话已经落盘的草稿。每次用到时现读 */
    public boolean composerDraftPersistEnabled() { return Boolean.parseBoolean(get("composer.draft.persist.enabled", "true")); }
    /** 子任务成果待回看提示（2.4.44 M7）：父会话空闲且有未消费子结果时在 NeedsYou 角标提示；默认 true，每次采集现读 */
    public boolean childResultReviewHintEnabled() { return Boolean.parseBoolean(get("ui.childResultReviewHint.enabled", "true")); }
    /** 额度/余额不足时是否允许按降级链自动换模型（组合 A P0-2）：默认 false——不足时只给一句可读的话，绝不自动换模型。装配会话时读一次 */
    public boolean quotaFallbackEnabled() { return Boolean.parseBoolean(get("model.quotaFallback.enabled", "false")); }
    /** 自动压缩「刚压完又被撑满」保护（组合 A P0-3）：默认 true；false 时回到接线前的自动压缩逻辑。装配会话时读一次 */
    public boolean compactionRefillGuardEnabled() { return Boolean.parseBoolean(get("compaction.refillGuard.enabled", "true")); }
    /** /btw 旁路只读问答（组合 A P0-1）：默认 true；false 时 /btw 逐字回到接线前的占位提示。每次发命令时现读 */
    public boolean sideConversationEnabled() { return Boolean.parseBoolean(get("agent.sideConversation.enabled", "true")); }
    /** 任务级模型路由（2.4.46 组合 1）：默认 false，额度不足时保持 model.quotaFallback.enabled 的行为；true 时候选模型先过 ModelRoutingPolicy。装配会话时读一次 */
    public boolean taskRoutingEnabled() { return Boolean.parseBoolean(get("model.taskRouting.enabled", "false")); }
    /** 每个根任务里最多自动切换几次模型（model.taskRouting.maxSwitches）：默认 3，收到 1..20。装配会话时读一次 */
    public int taskRoutingMaxSwitches() {
        return com.minion.core.llm.ModelRoutingPolicy.parseMaxSwitches(get("model.taskRouting.maxSwitches", "3"));
    }
    /** 允许自动切换到的模型白名单（model.taskRouting.whitelist）：逗号分隔、精确匹配、忽略大小写；默认空 = 路由打开时不自动切任何模型。装配会话时读一次 */
    public String taskRoutingWhitelist() { String v = get("model.taskRouting.whitelist", ""); return v == null ? "" : v.trim(); }
    /** 本机任务是否高风险（model.taskRouting.highStakes）：默认 false；true 时路由打开后不自动切换模型。装配会话时读一次 */
    public boolean taskRoutingHighStakes() { return Boolean.parseBoolean(get("model.taskRouting.highStakes", "false")); }
    /** /btw 旁路问答是否附带只读工具（agent.sideConversation.readTools，2.4.46 组合 1）：默认 false，旁路请求不带任何工具。每次发命令时现读 */
    public boolean sideConversationReadToolsEnabled() { return Boolean.parseBoolean(get("agent.sideConversation.readTools", "false")); }
    /** 子任务结构化成果清单（2.4.45 B1）：子任务返回的 *.manifest.json 经核对后记入协调记录/通知台账；默认 true，false 恢复纯摘要 */
    public boolean structuredArtifactsEnabled() { return Boolean.parseBoolean(get("agent.structuredArtifacts.enabled", "true")); }
    public boolean partialResultsEnabled() { return Boolean.parseBoolean(get("agent.partialResults.enabled", "true")); }
    public boolean procedureRecallEnabled() { return Boolean.parseBoolean(get("memory.procedureRecall.enabled", "true")); }
    /** 工作台主题 id；未知值由 Theme 统一回落深夜黑。 */
    public String uiTheme() { return get("ui.theme", "obsidian"); }
    /** 对话界面：flow=新对话界面（执行时间轴/富文本回复/子Agent矩阵卡）；classic=原控制台式消息区 */
    public String chatMode() {
        String mode = get("ui.chat.mode", "flow");
        return mode == null ? "flow" : mode.trim().toLowerCase(java.util.Locale.ROOT);
    }
    /** 固定阅读列最大宽度；仅在 ui.reader.adaptive=false 时生效。 */
    public int readerMaxWidth() {
        try {
            int width = Integer.parseInt(get("ui.reader.maxWidth", "880").trim());
            return width < 0 ? 880 : width;
        } catch (RuntimeException invalid) { return 880; }
    }
    /** 对话区与输入舱自适应可用宽度；默认开启，旧固定 880px 配置也会随窗口展开。 */
    public boolean readerAdaptive() {
        return Boolean.parseBoolean(get("ui.reader.adaptive", "true"));
    }
    public Set<String> whitelistTools()    { return csv(get("confirm.whitelist.tools", "")); }
    public Set<String> whitelistCommands() { return csv(get("confirm.whitelist.commands", "")); }
    private static Set<String> csv(String s) {
        Set<String> set = new HashSet<String>();
        for (String part : s.split(",")) {
            if (!part.trim().isEmpty()) set.add(part.trim().toLowerCase());
        }
        return set;
    }

    public Path externalFile() { return externalFile; }

    /** Host-owned budgets, never adjustable by a model tool call. */
    public int taskContinuationWindows() { return positiveBudget("agent.task.continuationWindows", 96, 10000); }
    public long runBudgetMaxTokens(){return clampLong(get("agent.run.maxTokens","0"),0L,0L,Long.MAX_VALUE/4);}
    public long runBudgetMaxWallMillis(){return clampLong(get("agent.run.maxWallMillis","0"),0L,0L,7L*24*3600*1000);}
    public long runBudgetMaxRequests(){return clampLong(get("agent.run.maxRequests","0"),0L,0L,1_000_000L);}
    public long runBudgetMaxChildren(){return clampLong(get("agent.run.maxChildren","0"),0L,0L,100_000L);}
    public long runBudgetMaxManualRetries(){return clampLong(get("agent.run.maxManualRetries","0"),0L,0L,100_000L);}
    private int positiveBudget(String key, int fallback, int maximum) {
        try { int n = Integer.parseInt(get(key, String.valueOf(fallback))); return n > 0 && n <= maximum ? n : fallback; }
        catch (RuntimeException invalid) { return fallback; }
    }

    /**
     * 运行时写回配置：更新内存 + 重写外部 config.properties（保留注释行，替换/追加 key 行）。
     * 实时生效核对：confirmSkip/whitelist/readAllowOutside/writeAllowOutside 每次使用即读 Config → 立即生效；
     * skills.dir 由新会话 buildCtx 读取 → 新会话生效。
     */
    public void set(String key, String value) {
        String v = value == null ? "" : value;
        synchronized (fileLock) {
            try {
                List<String> lines = Files.exists(externalFile)
                        ? Files.readAllLines(externalFile, StandardCharsets.UTF_8)
                        : new java.util.ArrayList<String>();
                StringBuilder sb = new StringBuilder();
                boolean replaced = false;
                for (String line : lines) {
                    if (line.trim().startsWith(key + "=")) {
                        sb.append(key).append('=').append(v).append('\n');
                        replaced = true;
                    } else {
                        sb.append(line).append('\n');
                    }
                }
                if (!replaced) sb.append(key).append('=').append(v).append('\n');
                com.minion.core.tools.AtomicFiles.writeText(externalFile, sb.toString(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                System.err.println("[minion] 写入配置失败: " + e.getMessage());
            }
            props.put(key, v);   // 文件写失败时本次运行期仍生效（与旧行为一致）
        }
    }

    /**
     * 只在本次运行期生效的覆盖（2026-12-06，命令行 --config）：不写外部文件、不进 props，get() 最先看它。
     * 与 {@link #set} 的区别就在这里——set 是“运行时写回配置”，会重写 config.properties；
     * 冒烟 / 评测给单个用例换输出上限、上下文窗口不该动用户的配置文件。
     */
    public void setTransient(String key, String value) {
        transientOverrides.put(key, value == null ? "" : value);
    }

    /** 追加白名单（去重）。section 形如 confirm.whitelist.tools */
    public void appendWhitelist(String section, String value) {
        String v = value.trim().toLowerCase();
        if (v.isEmpty()) return;
        synchronized (fileLock) {
            try {
                String existing = props.containsKey(section) ? props.get(section) : "";
                Set<String> set = csv(existing);
                if (set.contains(v)) return;
                List<String> lines = Files.exists(externalFile)
                        ? Files.readAllLines(externalFile, StandardCharsets.UTF_8)
                        : new java.util.ArrayList<String>();
                StringBuilder sb = new StringBuilder();
                sb.append("# ").append(v).append(" added by minion ").append(new java.util.Date()).append('\n');
                boolean replaced = false;
                for (String line : lines) {
                    if (line.trim().startsWith(section + "=")) {
                        String sep = line.trim().endsWith("=") || set.isEmpty() ? "" : ",";
                        sb.append(section).append('=').append(existing)
                          .append(sep).append(v).append('\n');
                        replaced = true;
                    } else {
                        sb.append(line).append('\n');
                    }
                }
                if (!replaced) {
                    sb.append(section).append('=').append(existing)
                      .append(existing.isEmpty() ? "" : ",").append(v).append('\n');
                }
                com.minion.core.tools.AtomicFiles.writeText(externalFile, sb.toString(), StandardCharsets.UTF_8);
                props.put(section, set.isEmpty() ? v : existing + "," + v);
            } catch (IOException e) {
                System.err.println("[minion] 写入白名单失败: " + e.getMessage());
            }
        }
    }

    // P0-A 动作账本恢复与 StopGate capability 路由开关
    public boolean recoveryLedgerEnabled() { return Boolean.parseBoolean(get("recovery.ledger.enabled", "true")); }
    /** 当前仅测试/预留使用，生产恢复链路未接线（FeatureFlags.UNWIRED），向后兼容保留读取值。 */
    public int recoveryAutoRetryMaxAttempts() { return Math.max(0, Integer.parseInt(get("recovery.autoRetry.maxAttempts", "1"))); }
    /** 当前仅测试/预留使用，生产恢复链路未接线（FeatureFlags.UNWIRED），向后兼容保留读取值。 */
    public int recoveryTicketQueryTimeoutMs() { return Math.max(50, Integer.parseInt(get("recovery.ticketQuery.timeoutMs", "800"))); }
    public boolean stopgateCapabilityRoutingEnabled() { return Boolean.parseBoolean(get("stopgate.capability.routing.enabled", "true")); }
    public String stopgateCapabilityIsolatedReview() { return get("stopgate.capability.isolatedReview", "auto"); }
    public String stopgateCapabilitySfmIsolatedUrl() { return get("stopgate.capability.sfmIsolatedUrl", ""); }

    // P0-3 功能 A：对账时向外部任务提供方做一次只读核验（默认关闭；地址模板只来自配置，模型给不了）
    public boolean jobProbeEnabled() { return Boolean.parseBoolean(get("job.probe.enabled", "false")); }
    public String jobProbeUrlTemplate() { String v = get("job.probe.urlTemplate", ""); return v == null ? "" : v.trim(); }
    public int jobProbeTimeoutMs() { return (int) clampLong(get("job.probe.timeoutMs", "5000"), 5000L, 500L, 10000L); }
    public String jobProbeStatusField() { String v = get("job.probe.statusField", "status"); return v == null ? "" : v.trim(); }
    public String jobProbeDoneValues() { return get("job.probe.doneValues", "success,succeeded,completed,done,finished").trim(); }
    public String jobProbeRunningValues() { return get("job.probe.runningValues", "running,pending,queued,processing").trim(); }
    public String jobProbeNotStartedValues() { return get("job.probe.notStartedValues", "not_started").trim(); }
    /** P3-3 探针每次请求都带的固定鉴权请求头的名字（job.probe.headerName，默认空串 = 不带）。只认 [A-Za-z0-9-]{1,64}、且不是 Host 这类
     *  由 JDK 自己管的头；配了名字就要有合规的值，否则探针整个不装配（HttpExternalJobProbe.fromConfig）。 */
    public String jobProbeHeaderName() { String v = get("job.probe.headerName", ""); return v == null ? "" : v.trim(); }
    /** 固定鉴权请求头的值（job.probe.headerValue，默认空串，原样）。这是敏感凭证：只由探针设进请求头，不进任何返回字段、日志、
     *  异常文本；/config 与 Config 工具里按秘密键处理，只显示有没有设置（FeatureFlags.secretKey）。 */
    public String jobProbeHeaderValue() { String v = get("job.probe.headerValue", ""); return v == null ? "" : v; }

    // P0-3 功能 B：会话短时审批窗口（默认关闭、名单默认空；开关和名单只来自配置，模型在工具参数里给不了）
    public boolean permissionWindowEnabled() { return Boolean.parseBoolean(get("permission.window.enabled", "false")); }
    public String permissionWindowTools() { String v = get("permission.window.tools", ""); return v == null ? "" : v.trim(); }
    public long permissionWindowTtlMs() { return clampLong(get("permission.window.ttlMs", "300000"), 300000L, 100L, 1800000L); }
    public int permissionWindowMaxUses() { return clampInt(get("permission.window.maxUses", "20"), 20, 1, 200); }
}
