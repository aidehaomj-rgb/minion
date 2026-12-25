package com.minion.core.tools.plugin;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.minion.core.tools.db.DataSourceConfig;
import com.minion.core.tools.ssh.SshConfig;
import com.minion.core.tools.ssh.SshConnection;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 可插拔工具配置：jarDir/tools.json 单文件（仿 McpStore）。
 * 文件不存在 → 生成默认（全部工具不启用）；损坏 → 备份 .bak 后重建；写入用 .tmp + move 原子覆盖。
 *
 * <p>2026-12-07 W4：数据库密码、SSH 密码与私钥口令不再明文落盘。文件里写 {@code secret:<密钥名>}，
 * 值在 SecretStore 里；内存对象里仍是明文。旧版本的明文文件读入时自动迁移并写回；没接密钥库
 * （{@link #load(Path)}）或密钥库不可用时保持明文，行为与此前一致。
 */
public class ToolStore {

    public static final String FILE_NAME = "tools.json";

    /** gson 映射根对象：字段名即 JSON 顶层键名 */
    private static class Root {
        BrowserConfig browser = new BrowserConfig();
        DbConfig mysql = new DbConfig();
        DbConfig postgresql = new DbConfig();
        DbConfig oracle = new DbConfig();
        SshConfig ssh = new SshConfig();
        com.minion.core.tools.computeruse.ComputerUseConfig computerUse = new com.minion.core.tools.computeruse.ComputerUseConfig();
    }

    private final Path file;
    private final Root root;
    private final Gson gson = new GsonBuilder().setPrettyPrinting().create();
    private final com.minion.core.security.CredentialProtector credentials;

    /** 敏感格：三种数据库的数据源密码、ssh 连接的密码与私钥口令。密钥名 = 段名 + 条目名 + 字段 */
    private static final com.minion.core.security.CredentialProtector.Slots CREDENTIAL_SLOTS =
            new com.minion.core.security.CredentialProtector.Slots() {
                @Override public List<com.minion.core.security.CredentialProtector.Slot> of(
                        com.google.gson.JsonElement tree) {
                    return credentialSlots(tree);
                }
            };

    private ToolStore(Path file, Root root, com.minion.core.security.CredentialProtector credentials) {
        this.file = file;
        this.root = root;
        this.credentials = credentials;
    }

    /** 启动早期（内置技能扫描前）只读 tools.json 的 browser 段同步静态开关用：不建文件、不备份、不触碰凭据；缺失/损坏回默认 */
    public static BrowserConfig loadBrowserConfigQuietly(Path jarDir) {
        try {
            Path file = jarDir.resolve(FILE_NAME);
            if (!Files.isRegularFile(file)) return new BrowserConfig();
            String json = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            Root root = new Gson().fromJson(json, Root.class);
            return root != null && root.browser != null ? root.browser : new BrowserConfig();
        } catch (Exception unreadable) { return new BrowserConfig(); }
    }

    /** jar 同目录 tools.json；缺失生成默认；损坏备份 .bak 后重建。不接密钥库：凭据按明文读写 */
    public static ToolStore load(Path jarDir) {
        return load(jarDir, null, true);
    }

    /**
     * 同上，并接入凭据密钥库：secrets 为 null 或 protect 为 false（回退开关 credentials.protect）时凭据保持明文；
     * 否则文件里只存 secret: 引用，旧明文读入时自动迁移并写回。
     */
    public static ToolStore load(Path jarDir, com.minion.core.security.SecretStore secrets, boolean protect) {
        Path file = jarDir.resolve(FILE_NAME);
        com.minion.core.security.CredentialProtector protector = new com.minion.core.security.CredentialProtector(
                secrets, protect, com.minion.core.security.SecretRef.MANAGED_PREFIX + "tools");
        Root root = null;
        boolean write = false;
        if (Files.exists(file)) {
            try {
                String json = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
                com.google.gson.JsonElement onDisk = com.google.gson.JsonParser.parseString(json);
                if (!onDisk.isJsonObject()) throw new IllegalStateException("顶层不是 JSON 对象");
                com.google.gson.JsonElement inMemory = onDisk.deepCopy();
                // 旧明文转存密钥库；成功转存的格要写回成引用
                write = protector.load(onDisk, inMemory, CREDENTIAL_SLOTS);
                root = new Gson().fromJson(inMemory, Root.class);
            } catch (Exception e) {
                System.err.println("[minion] tools.json 解析失败: " + e.getMessage());
                root = null;
                write = false;
            }
            if (root == null) backupCorrupt(file);
        }
        if (root == null) {
            root = new Root();      // 缺失/损坏：默认值
            write = true;
        }
        ToolStore store = new ToolStore(file, root, protector);
        store.normalize();
        if (write) store.save();
        return store;
    }

    public BrowserConfig browserConfig() { return root.browser; }

    /** mysql / postgresql / oracle；未知 id 返回 null */
    public DbConfig dbConfig(String id) {
        if ("mysql".equals(id)) return root.mysql;
        if ("postgresql".equals(id)) return root.postgresql;
        if ("oracle".equals(id)) return root.oracle;
        return null;
    }

    /** tools.json 的 ssh 段（可插拔工具第 5 个） */
    public SshConfig sshConfig() { return root.ssh; }

    /** tools.json 的 computerUse 段（计算机使用插件） */
    public com.minion.core.tools.computeruse.ComputerUseConfig computerUseConfig() { return root.computerUse; }

    /** gson 可能把显式 null 写进字段（手改文件/旧版本），统一归一化为可用默认值 */
    private void normalize() {
        if (root.browser == null) root.browser = new BrowserConfig();
        BrowserConfig b = root.browser;
        if (b.path == null) b.path = "";
        if (b.userDataDir == null) b.userDataDir = "./.minion/browser-profile";
        if (b.port <= 0) b.port = 9222;
        if (b.timeoutMs <= 0) b.timeoutMs = 30000;
        // 站点策略 / 危险动作（BR8）：旧版本的 tools.json 里没有这三个键，读到 null 按「没配」处理
        if (b.allowedOrigins == null) b.allowedOrigins = "";
        if (b.deniedOrigins == null) b.deniedOrigins = "";
        if (b.dangerousPatterns == null) b.dangerousPatterns = "";
        // 站点并发锁（BR10）：旧版本的 tools.json 里没有这个键（int 读成 0 = 没开）；写成负数按 0
        if (b.siteLockTimeoutMs < 0) b.siteLockTimeoutMs = 0;
        // 下载目录（BR11）：旧版本的 tools.json 里没有这个键，读到 null 按「没配」（工作区下的 browser-downloads）处理
        if (b.downloadDir == null) b.downloadDir = "";
        // 批量作业的上限（BR17）：旧版本的 tools.json 里没有这三个键（Gson 读成 0），按方案的默认值补上；负数 / 0 行没意义，按默认值
        if (b.batchMaxRows <= 0) b.batchMaxRows = 500;
        if (b.batchRowTimeoutMs < 0) b.batchRowTimeoutMs = 0;
        if (b.batchRetries < 0) b.batchRetries = 0;
        if (root.computerUse == null) root.computerUse = new com.minion.core.tools.computeruse.ComputerUseConfig();
        for (String id : new String[]{"mysql", "postgresql", "oracle"}) {
            DbConfig db = dbConfig(id);
            if (db == null) continue;
            if (db.dataSources == null) db.dataSources = new CopyOnWriteArrayList<DataSourceConfig>();
            if (db.current == null) db.current = "";
            // current 指向已不存在的数据源（手改文件）→ 回退到第一个，与删除回退规则一致
            if (!db.current.trim().isEmpty() && db.currentDataSource() == null) {
                List<DataSourceConfig> list = db.dataSources;
                db.current = list.isEmpty() ? ""
                        : (list.get(0).name == null ? "" : list.get(0).name.trim());
            }
        }
        if (root.ssh == null) root.ssh = new SshConfig();
        SshConfig ssh = root.ssh;
        if (ssh.connections == null) ssh.connections = new CopyOnWriteArrayList<SshConnection>();
        if (ssh.current == null) ssh.current = "";
        // current 指向已不存在的连接（手改文件）→ 回退到第一个，与删除回退规则一致
        if (!ssh.current.trim().isEmpty() && ssh.currentConnection() == null) {
            List<SshConnection> list = ssh.connections;
            ssh.current = list.isEmpty() ? ""
                    : (list.get(0).name == null ? "" : list.get(0).name.trim());
        }
    }

    /** 给 /doctor 看的凭据状态：有解不开的引用或密钥库退回了明文时是一句警告，否则 null */
    public String credentialWarning() { return credentials.warning(); }

    /**
     * 整段串行化（2026-12-09 审计 P0-7）：换引用 → 写文件 → 回收没人引用的密钥条目是一个整体。
     * 以前没有锁：两次并发保存共用同一个 .tmp（互相覆盖、一方 move 走了另一方还在写的半截文件）；
     * 后发先至的那次 retain() 按旧快照回收，把另一次刚存进去的新密码当孤儿删掉。
     * 临时文件改用 AtomicFiles（名字唯一、ATOMIC_MOVE 失败时降级、写后校验长度）
     */
    public synchronized void save() {
        try {
            // 落盘的树里凭据换成 secret: 引用（内存对象不动）；没开收口或密钥库不可用时就是明文树
            com.google.gson.JsonElement tree = credentials.forDisk(gson.toJsonTree(root), CREDENTIAL_SLOTS);
            com.minion.core.tools.AtomicFiles.writeBytes(file, gson.toJson(tree).getBytes(StandardCharsets.UTF_8));
            credentials.retain(tree, CREDENTIAL_SLOTS);   // 写成功后再回收没人引用的密钥条目
        } catch (IOException e) {
            System.err.println("[minion] 写入 tools.json 失败: " + e.getMessage());
        }
    }

    /** 配置树里的全部敏感格。顺序只由结构决定，磁盘树与它的副本遍历出来一一对应 */
    static List<com.minion.core.security.CredentialProtector.Slot> credentialSlots(
            com.google.gson.JsonElement tree) {
        List<com.minion.core.security.CredentialProtector.Slot> slots =
                new ArrayList<com.minion.core.security.CredentialProtector.Slot>();
        if (tree == null || !tree.isJsonObject()) return slots;
        com.google.gson.JsonObject root = tree.getAsJsonObject();
        String managed = com.minion.core.security.SecretRef.MANAGED_PREFIX;
        for (String id : new String[]{"mysql", "postgresql", "oracle"})
            for (com.google.gson.JsonElement e : array(member(root, id), "dataSources")) {
                if (!e.isJsonObject()) continue;
                com.google.gson.JsonObject source = e.getAsJsonObject();
                slots.add(com.minion.core.security.CredentialProtector.Slot.of(source, "password",
                        com.minion.core.security.SecretRef.name(managed + "tools", id,
                                com.minion.core.security.SecretRef.slug(string(source, "name")), "password")));
            }
        for (com.google.gson.JsonElement e : array(member(root, "ssh"), "connections")) {
            if (!e.isJsonObject()) continue;
            com.google.gson.JsonObject connection = e.getAsJsonObject();
            String base = managed + "tools.ssh";
            String slug = com.minion.core.security.SecretRef.slug(string(connection, "name"));
            slots.add(com.minion.core.security.CredentialProtector.Slot.of(connection, "password",
                    com.minion.core.security.SecretRef.name(base, slug, "password")));
            slots.add(com.minion.core.security.CredentialProtector.Slot.of(connection, "passphrase",
                    com.minion.core.security.SecretRef.name(base, slug, "passphrase")));
        }
        return slots;
    }

    private static com.google.gson.JsonObject member(com.google.gson.JsonObject parent, String key) {
        return parent != null && parent.has(key) && parent.get(key).isJsonObject()
                ? parent.getAsJsonObject(key) : null;
    }

    /** parent.key 这个数组；缺失或不是数组按空处理 */
    private static List<com.google.gson.JsonElement> array(com.google.gson.JsonObject parent, String key) {
        List<com.google.gson.JsonElement> out = new ArrayList<com.google.gson.JsonElement>();
        if (parent != null && parent.has(key) && parent.get(key).isJsonArray())
            for (com.google.gson.JsonElement e : parent.getAsJsonArray(key)) out.add(e);
        return out;
    }

    private static String string(com.google.gson.JsonObject parent, String key) {
        return parent.has(key) && parent.get(key).isJsonPrimitive() ? parent.get(key).getAsString() : "";
    }

    private static void backupCorrupt(Path file) {
        try {
            Files.move(file, file.resolveSibling(file.getFileName() + ".bak"),
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            System.err.println("[minion] tools.json 损坏备份失败: " + e.getMessage());
        }
    }
}
