package com.minion.core.config;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.diagnostics.DiagnosticLog;
import com.minion.core.security.CredentialProtector;
import com.minion.core.security.CredentialProtector.Slot;
import com.minion.core.security.SecretRef;
import com.minion.core.security.SecretStore;
import com.minion.core.tools.AtomicFiles;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 模型配置：jarDir/model.json 单文件多模型；至少保留一个模型。
 *
 * <p>2026-12-13 WP3：apiKey 接入凭据密钥库（与 tools.json / mcp.json 同一套 {@link CredentialProtector}）。
 * 界面启动走 {@link #load(Path, SecretStore, boolean)}，开了 {@code credentials.protect} 时文件里的 apiKey 只存
 * {@code secret:cred.model.<显示名>} 引用，值在密钥库里；内存对象里始终是明文，读 apiKey 的地方都不用改。
 * 旧版本的明文文件读入时先把原文件备份成 {@value #PRE_SECRETS_BACKUP}，再原子迁移写回。
 * 命令行走 {@link #loadReadOnly(Path, SecretStore)}：引用解回明文，但不迁移、不备份、不写盘。
 */
public class ModelManager {

    public static final String FILE_NAME = "model.json";
    /** 迁移成引用之前那份明文文件的备份：只留最早的一份，不自动删。回滚到不认识 secret: 引用的旧版本前，把它复制回 model.json */
    public static final String PRE_SECRETS_BACKUP = FILE_NAME + ".pre-secrets.bak";

    /** 模型密钥在密钥库里的名字前缀：cred.model.<显示名> */
    static final String CREDENTIAL_PREFIX = SecretRef.MANAGED_PREFIX + "model";

    private final Path file;
    private final List<ModelConfig> models = new ArrayList<ModelConfig>();
    private String currentName;
    private String defaultName;
    /** One-time migration of the old 80K/120K worksets; later user edits stay user-owned.
     *  v1: 80K/120K → 150K; v2 (2026-11-28): 150000 → blank, because a stored 150000 now counts as an explicit value. */
    private int contextTriggerMigrationVersion;
    private static final int CONTEXT_TRIGGER_MIGRATION = 2;

    private final CredentialProtector credentials;
    /** 只读读取（命令行）：不迁移、不备份、不写盘 */
    private final boolean readOnly;

    private static final CredentialProtector.Slots CREDENTIAL_SLOTS = new CredentialProtector.Slots() {
        @Override public List<Slot> of(JsonElement tree) { return credentialSlots(tree); }
    };

    private ModelManager(Path file, CredentialProtector credentials, boolean readOnly) {
        this.file = file;
        this.credentials = credentials;
        this.readOnly = readOnly;
    }

    /** jar 同目录 model.json；缺失生成默认模型，损坏备份 .bak 后重建。不接密钥库：apiKey 按明文读写 */
    public static ModelManager load(Path jarDir) {
        return load(jarDir, null, false);
    }

    /**
     * 同上，并接入凭据密钥库（2026-12-13 WP3）：secrets 为 null 或 protect 为 false（回退开关 credentials.protect）时
     * apiKey 保持明文；否则文件里只存 secret: 引用，旧明文读入时先备份原文件再迁移写回。密钥库不可用时同样保持明文。
     */
    public static ModelManager load(Path jarDir, SecretStore secrets, boolean protect) {
        ModelManager m = new ModelManager(jarDir.resolve(FILE_NAME),
                new CredentialProtector(secrets, protect, CREDENTIAL_PREFIX), false);
        boolean loaded = false;
        if (Files.exists(m.file)) {
            try {
                JsonElement onDisk = JsonParser.parseString(new String(Files.readAllBytes(m.file), StandardCharsets.UTF_8));
                if (onDisk.isJsonObject()) loaded = m.readProtected(onDisk);
            } catch (Exception e) {
                loaded = false;   // 读不了或结构对不上：下面按损坏处理
            }
        }
        if (!loaded) {
            if (Files.exists(m.file)) backupCorrupt(m.file); // 文件存在但不可用：先备份再重建，避免配置丢失
            m.models.add(createDeepseek());
            m.models.add(createQwen());
            m.currentName = m.models.get(0).displayName;
            m.contextTriggerMigrationVersion = CONTEXT_TRIGGER_MIGRATION;
            m.save();
        }
        // 回退检查：current 指向不存在的模型时取第一个（列表已保证非空且无 null）
        if (m.get(m.currentName) == null) m.currentName = m.models.get(0).displayName;
        if (m.get(m.defaultName) == null) m.defaultName = m.currentName;
        if (loaded && m.contextTriggerMigrationVersion < CONTEXT_TRIGGER_MIGRATION) {
            for (ModelConfig c : m.models) {
                // 第一次（v1）：把旧配置里的 80K/120K 工作区一次性改成当时的 150K 目标
                if (m.contextTriggerMigrationVersion < 1 && usesRequested150kTrigger(c)
                        && (c.stableContextTokens == 80000 || c.stableContextTokens == 120000))
                    c.stableContextTokens = 150000;
                // 第二次（v2，2026-11-28）：「自动压缩点」改成用户填多少就是多少之后，这些被写进去的 150000 会被当成
                // “用户显式填了 150000”——窗口不到 187K 的模型上压缩线会比以前晚（128K 窗口：104857 → 122880），
                // 而用户其实从没填过这个数。留空（0）的规则与改动前逐个相同，所以把恰好是 150000 的条目归一为留空；
                // 窗口不大于 150000 的条目在设置页也会因为 150000 ≥ 窗口而打不开保存。
                if (c.stableContextTokens == 150000) c.stableContextTokens = 0;
            }
            m.contextTriggerMigrationVersion = CONTEXT_TRIGGER_MIGRATION;
            m.save();
        }
        return m;
    }

    /** 只读读取 jar 同目录 model.json，不接密钥库（文件里有 secret: 引用时解不开，apiKey 按空值处理） */
    public static ModelManager loadReadOnly(Path jarDir) {
        return loadReadOnly(jarDir, null);
    }

    /**
     * 只读读取 jar 同目录 model.json（无界面模式 -p / eval --run 用，2026-12-06）：文件缺失或不可用时列表为空；
     * 不生成默认模型、不备份、不迁移、不写盘——命令行不该改动用户配置。条目过滤与字段兜底同 {@link #load}。
     * 2026-12-13 WP3：接入密钥库后，文件里的 secret: 引用解回明文（界面上填好的密钥命令行也用得上）；
     * 解不开的按空值处理，原因见 {@link #credentialWarning()}。明文文件照样明文读，不迁移。
     * 返回的实例只供 {@link #list()} / {@link #get(String)} / {@link #defaultModel()} 读取；调用方不要调用会保存的方法。
     */
    public static ModelManager loadReadOnly(Path jarDir, SecretStore secrets) {
        ModelManager m = new ModelManager(jarDir.resolve(FILE_NAME),
                new CredentialProtector(secrets, false, CREDENTIAL_PREFIX), true);
        if (Files.exists(m.file)) {
            try {
                JsonElement onDisk = JsonParser.parseString(new String(Files.readAllBytes(m.file), StandardCharsets.UTF_8));
                if (onDisk.isJsonObject()) {
                    if (!m.readProtected(onDisk)) m.loadProblem = "里面没有可用的模型条目";
                } else m.loadProblem = "内容不是 JSON 对象";
            } catch (Exception unusable) {
                m.models.clear();
                m.loadProblem = unusable.getClass().getSimpleName() + ": " + unusable.getMessage();
            }
        }
        if (m.models.isEmpty()) return m;
        if (m.get(m.currentName) == null) m.currentName = m.models.get(0).displayName;
        if (m.get(m.defaultName) == null) m.defaultName = m.currentName;
        return m;
    }

    /**
     * 只读读取时 model.json 为什么没被用上（读不了、不是 JSON 对象、没有可用条目）；用上了、或者文件本来就不存在就是 null。
     * 2026-12-13 审查整改：以前读不了也一声不响地当作「没有 model.json」，无界面模式接着退回 config.properties
     */
    private String loadProblem;

    public String loadProblem() { return loadProblem; }

    /**
     * 读入磁盘树：引用换成明文；旧明文已经转存密钥库的格要写回成引用（先备份原文件）。
     * 没有可用条目返回 false。凭据这一层自己出错不连累读取：文件里的 secret: 引用按解不开处理（内存里置空），旧明文照旧读入
     */
    private boolean readProtected(JsonElement onDisk) { return readProtected(onDisk, CREDENTIAL_SLOTS); }

    /** slots 参数只为测试能替换：让凭据层出错，验证兜底不会把文件里的 secret: 引用原样带进内存 */
    boolean readProtected(JsonElement onDisk, CredentialProtector.Slots slots) {
        JsonElement inMemory = onDisk.deepCopy();
        boolean rewrite = false;
        try {
            rewrite = credentials.load(onDisk, inMemory, slots);
        } catch (Exception failed) {
            // 凭据这一层自己出错不连累读取；但文件里的 secret: 引用不能原样进内存（连接会拿它当密钥用）——
            // 按「解不开」处理（2026-12-13 审查意见）。以前这里按原样读入
            inMemory = credentials.stranded(onDisk, slots, failed);
        }
        boolean loaded = parseInto(this, new Gson().toJson(inMemory));
        if (loaded && rewrite && !readOnly && backupBeforeMigration()) save();
        return loaded;
    }

    /**
     * 配置树里的全部敏感格：每个模型的 apiKey，密钥名 cred.model.<显示名>（更新表单里显示名改不了，名字是稳定的；
     * 手改文件出现重名时给后面的加 .dup序号，两把密钥不并成一把）
     */
    static List<Slot> credentialSlots(JsonElement tree) {
        List<Slot> slots = new ArrayList<Slot>();
        if (tree == null || !tree.isJsonObject() || !tree.getAsJsonObject().has("models")
                || !tree.getAsJsonObject().get("models").isJsonArray())
            return slots;
        Set<String> seen = new HashSet<String>();
        int index = 0;
        for (JsonElement e : tree.getAsJsonObject().getAsJsonArray("models")) {
            String name = SecretRef.slug(string(e, "displayName"));
            if (!seen.add(name)) name = SecretRef.name(name, "dup" + index);
            slots.add(Slot.of(e.isJsonObject() ? e.getAsJsonObject() : new JsonObject(), "apiKey",
                    SecretRef.name(CREDENTIAL_PREFIX, name)));
            index++;
        }
        return slots;
    }

    /** 迁移前把明文原文件备份一份（已有备份不覆盖：留的是最早那份）。备份不成这次就不迁移，下次启动再试 */
    private boolean backupBeforeMigration() {
        Path backup = file.resolveSibling(PRE_SECRETS_BACKUP);
        try {
            if (!Files.exists(backup)) Files.copy(file, backup);
            return true;
        } catch (IOException e) {
            DiagnosticLog.warn("credentials", "迁移前备份 model.json 失败，本次保持明文，下次启动再试: " + e.getMessage());
            return false;
        }
    }

    /** 这份 model.json 旁边的迁移前备份还在不在：在就有一句提醒（/doctor 用），没有返回 null */
    public String plaintextBackupWarning() { return plaintextBackupWarning(file.getParent()); }

    /**
     * 迁移前备份的提醒（2026-12-17 审计）：{@value #PRE_SECRETS_BACKUP} 里是旧的明文密钥，迁移之后没人管它就一直留在磁盘上。
     * 只提醒、不自动删——它是迁移出了问题时唯一的退路，删不删由用户定。备份不在返回 null
     */
    public static String plaintextBackupWarning(Path jarDir) {
        if (jarDir == null || !Files.isRegularFile(jarDir.resolve(PRE_SECRETS_BACKUP))) return null;
        return "迁移前备份 " + PRE_SECRETS_BACKUP + " 里是旧的明文密钥：确认各个模型都能用之后请手动删除（不删就一直留在磁盘上）";
    }

    private static String string(JsonElement element, String key) {
        return element != null && element.isJsonObject() && element.getAsJsonObject().has(key)
                && element.getAsJsonObject().get(key).isJsonPrimitive() ? element.getAsJsonObject().get(key).getAsString() : "";
    }

    /** 给 /doctor、命令行提示用的凭据状态：有解不开的引用或密钥库退回了明文时是一句警告，否则 null */
    public String credentialWarning() { return credentials.warning(); }

    /**
     * 这个模型的密钥是不是「解不开的引用」（密钥库不可用或条目缺失，内存里是空的）。和「本来就没填密钥」不同：
     * 命令行据此直接报配置错误，不拿空密钥去发请求（2026-12-13 审查整改）
     */
    public boolean credentialUnresolved(ModelConfig model) {
        return model != null && model.displayName != null
                && credentials.locked().contains(SecretRef.name(CREDENTIAL_PREFIX, SecretRef.slug(model.displayName)));
    }

    /** 解析 model.json 文本；没有可用条目返回 false（调用方决定是重建默认还是当作没有配置） */
    private static boolean parseInto(ModelManager m, String json) {
        Holder h = new Gson().fromJson(json, Holder.class);
        if (h != null && h.models != null && !h.models.isEmpty()) { // models 键存在且非空才采用
            for (ModelConfig c : h.models) {
                // 过滤 null / displayName 缺失条目，保证列表无不可用元素
                if (c != null && c.displayName != null && !c.displayName.trim().isEmpty()) {
                    // reasoningEffort 缺失兜底：qwen 默认 xhigh（平台档位最高），其余默认 max
                    if (c.reasoningEffort == null || c.reasoningEffort.trim().isEmpty()) {
                        c.reasoningEffort = "qwen".equalsIgnoreCase(c.provider) ? "xhigh" : "max";
                    }
                    // 旧 model.json 没有该字段时 Gson 读为 0；迁移到安全默认值，
                    // 避免服务端采用常见的 2048 默认上限截断思考/工具调用。
                    if (c.maxOutputTokens <= 0) c.maxOutputTokens = 8192;
                    m.models.add(c);
                }
            }
            if (h.currentModelName != null) m.currentName = h.currentModelName;
            m.defaultName = h.defaultModelName;
            m.contextTriggerMigrationVersion = h.contextTriggerMigrationVersion;
        }
        return !m.models.isEmpty(); // 无有效条目视为未加载成功
    }

    private static boolean usesRequested150kTrigger(ModelConfig c) {
        String name = ((c.modelName == null ? "" : c.modelName) + " "
                + (c.displayName == null ? "" : c.displayName))
                .toLowerCase(java.util.Locale.ROOT).replace('_', '-').replace(' ', '-');
        return name.contains("deepseek") || name.contains("qwen3.8-flash");
    }

    public static ModelConfig createDeepseek() {
        ModelConfig c = new ModelConfig();
        c.displayName = "deepseek-v4-flash";
        c.url = "https://api.deepseek.com/v1/chat/completions";
        c.apiKey = "";
        c.modelName = "deepseek-v4-flash";
        c.provider = "deepseek";
        c.thinking = true;
        c.reasoningEffort = "max";
        c.maxOutputTokens = 8192;
        c.maxContextTokens = 900000;
        c.compressThreshold = 0.8;
        c.keepRecentMessages = 50;
        return c;
    }

    /** 千问（阿里百炼 DashScope OpenAI 兼容模式）；effort 档位至 xhigh（平台默认 xhigh） */
    public static ModelConfig createQwen() {
        ModelConfig c = new ModelConfig();
        c.displayName = "qwen3-max";
        c.url = "https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions";
        c.apiKey = "";
        c.modelName = "qwen3-max";
        c.provider = "qwen";
        c.thinking = true;
        c.reasoningEffort = "xhigh";
        c.maxOutputTokens = 8192;
        c.maxContextTokens = 131072;
        c.compressThreshold = 0.8;
        c.keepRecentMessages = 50;
        return c;
    }

    public List<ModelConfig> list() {
        List<ModelConfig> copy = new ArrayList<ModelConfig>();
        for (ModelConfig c : models) copy.add(c);
        return copy;
    }

    public ModelConfig get(String displayName) {
        for (ModelConfig c : models) {
            if (c != null && c.displayName != null && c.displayName.equals(displayName)) return c;
        }
        return null;
    }

    public ModelConfig current() { return get(currentName); }

    public String currentName() { return currentName; }
    /** 新会话默认值；不改变任何已保存会话的模型选择。 */
    public String defaultName() { return get(defaultName) == null ? currentName : defaultName; }
    public ModelConfig defaultModel() { return get(defaultName()); }
    public boolean setDefault(String displayName) {
        if (get(displayName) == null) return false;
        String previous = defaultName;
        defaultName = displayName;
        if (!save()) {
            defaultName = previous;
            return false;
        }
        return true;
    }

    public boolean add(ModelConfig c) {
        if (c == null || c.displayName == null || c.displayName.trim().isEmpty()) return false;
        if (get(c.displayName) != null) return false;
        String previousCurrent = currentName;
        models.add(c);
        if (models.size() == 1) currentName = c.displayName;
        if (!save()) {
            models.remove(c);
            currentName = previousCurrent;
            return false;
        }
        return true;
    }

    public boolean update(ModelConfig c) {
        if (c == null || c.displayName == null) return false;
        ModelConfig old = get(c.displayName);
        if (old == null) return false;
        ModelConfig merged = old.copy();
        merged.url = c.url;
        merged.apiKey = c.apiKey;
        merged.modelName = c.modelName;
        merged.provider = c.provider;
        merged.sessionId = c.sessionId;
        merged.thinking = c.thinking;
        merged.reasoningEffort = c.reasoningEffort;
        merged.maxOutputTokens = c.maxOutputTokens <= 0 ? 8192 : c.maxOutputTokens;
        merged.maxContextTokens = c.maxContextTokens;
        merged.compressThreshold = c.compressThreshold;
        merged.stableContextTokens = c.stableContextTokens;
        merged.keepRecentMessages = c.keepRecentMessages;
        int index = models.indexOf(old);
        models.set(index, merged);
        if (!save()) {
            models.set(index, old);
            return false;
        }
        return true;
    }

    public boolean remove(String displayName) {
        ModelConfig c = get(displayName);
        if (c == null || models.size() <= 1) return false;
        int index = models.indexOf(c);
        String previousCurrent = currentName;
        String previousDefault = defaultName;
        models.remove(c);
        if (currentName.equals(displayName)) currentName = models.get(0).displayName;
        if (displayName.equals(defaultName)) defaultName = currentName;
        if (!save()) {
            models.add(index, c);
            currentName = previousCurrent;
            defaultName = previousDefault;
            return false;
        }
        return true;
    }

    public boolean setCurrent(String displayName) {
        if (get(displayName) == null) return false;
        String previousCurrent = currentName;
        String previousDefault = defaultName;
        currentName = displayName;
        defaultName = displayName; // 保留旧“激活”API设置新会话默认值的兼容行为。
        if (!save()) {
            currentName = previousCurrent;
            defaultName = previousDefault;
            return false;
        }
        return true;
    }

    /**
     * 整段串行化（与 McpStore.save 同理）：换引用 → 写文件 → 回收没人引用的密钥条目是一个整体。
     * 落盘的树里 apiKey 换成 secret: 引用（内存对象不动）；没开收口或密钥库不可用时就是明文树。
     * 临时文件用 AtomicFiles（名字唯一、ATOMIC_MOVE 失败时降级、写后校验长度）
     */
    private synchronized boolean save() {
        try {
            Holder h = new Holder();
            h.models = models;
            h.currentModelName = currentName;
            h.defaultModelName = defaultName();
            h.contextTriggerMigrationVersion = contextTriggerMigrationVersion;
            JsonElement tree = credentials.forDisk(new Gson().toJsonTree(h), CREDENTIAL_SLOTS);
            AtomicFiles.writeBytes(file, new Gson().toJson(tree).getBytes(StandardCharsets.UTF_8));
            credentials.retain(tree, CREDENTIAL_SLOTS);   // 写成功后再回收没人引用的密钥条目
            return true;
        } catch (IOException e) {
            System.err.println("[minion] 写入 model.json 失败: " + e.getMessage());
            return false;
        }
    }

    private static void backupCorrupt(Path file) {
        try {
            Files.move(file, file.resolveSibling(file.getFileName() + ".bak"),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            // 备份失败仅告警，load 仍继续重建默认
            System.err.println("[minion] model.json 损坏备份失败: " + e.getMessage());
        }
    }

    private static class Holder {
        List<ModelConfig> models;
        String currentModelName;
        String defaultModelName;
        int contextTriggerMigrationVersion;
    }
}
