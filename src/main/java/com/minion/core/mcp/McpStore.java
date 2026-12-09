package com.minion.core.mcp;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.minion.core.security.CredentialProtector;
import com.minion.core.security.CredentialProtector.Slot;
import com.minion.core.security.SecretRef;
import com.minion.core.security.SecretStore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * MCP 服务器配置：jarDir/mcp.json 单文件多服务器（仿 WorkspaceManager 模式）。
 *
 * <p>2026-12-07 W4：鉴权头（Authorization）和名字里带 token / secret / key / password 的 headers / env
 * 不再明文落盘——文件里写 {@code secret:<密钥名>}，值在 SecretStore 里；内存对象里仍是明文。
 * 旧版本的明文文件读入时自动迁移并写回；没接密钥库（{@link #load(Path)}）或密钥库不可用时保持明文。
 */
public class McpStore {

    public static final String FILE_NAME = "mcp.json";

    private final Path file;
    /** 设置窗口在界面线程上增删、别的线程可能正在 save()：遍历时拍快照，不抛 ConcurrentModificationException */
    private final List<McpServer> servers = new java.util.concurrent.CopyOnWriteArrayList<McpServer>();
    private final CredentialProtector credentials;

    private static final CredentialProtector.Slots CREDENTIAL_SLOTS = new CredentialProtector.Slots() {
        @Override public List<Slot> of(JsonElement tree) { return credentialSlots(tree); }
    };

    private McpStore(Path file, CredentialProtector credentials) {
        this.file = file;
        this.credentials = credentials;
    }

    /** jar 同目录 mcp.json；缺失生成空列表；损坏备份 .bak 后重建。不接密钥库：凭据按明文读写 */
    public static McpStore load(Path jarDir) {
        return load(jarDir, null, true);
    }

    /**
     * 同上，并接入凭据密钥库：secrets 为 null 或 protect 为 false（回退开关 credentials.protect）时凭据保持明文；
     * 否则文件里只存 secret: 引用，旧明文读入时自动迁移并写回。
     */
    public static McpStore load(Path jarDir, SecretStore secrets, boolean protect) {
        McpStore s = new McpStore(jarDir.resolve(FILE_NAME),
                new CredentialProtector(secrets, protect, SecretRef.MANAGED_PREFIX + "mcp"));
        JsonElement onDisk = null;
        boolean broken = false;
        if (Files.exists(s.file)) {
            try {
                String json = new String(Files.readAllBytes(s.file), StandardCharsets.UTF_8);
                onDisk = com.google.gson.JsonParser.parseString(json);
                if (!onDisk.isJsonObject()) onDisk = null;
            } catch (Exception e) {
                broken = true;
            }
        }
        if (broken) backupCorrupt(s.file);
        boolean loaded = false;
        if (onDisk != null) {
            try {
                JsonElement inMemory = onDisk.deepCopy();
                // 旧明文转存密钥库；成功转存的格要写回成引用
                boolean rewrite = s.credentials.load(onDisk, inMemory, CREDENTIAL_SLOTS);
                Holder h = new Gson().fromJson(inMemory, Holder.class);
                if (h != null && h.servers != null) {
                    s.servers.addAll(h.servers);
                    loaded = true;
                }
                if (loaded && rewrite) s.save();
            } catch (Exception e) {
                backupCorrupt(s.file);   // 解析得了但结构对不上（如 servers 不是数组）：同样按损坏备份
            }
        }
        if (!loaded) {
            s.save();
        }
        return s;
    }

    public List<McpServer> list() { return servers; }

    /** mcp.json 路径（信任复核以配置所在目录为引用脚本解析根） */
    public Path file() { return file; }

    /** 给 /doctor 看的凭据状态：有解不开的引用或密钥库退回了明文时是一句警告，否则 null */
    public String credentialWarning() { return credentials.warning(); }

    /**
     * 整段串行化（2026-12-09 审计 P0-7，与 ToolStore.save 同理）：换引用 → 写文件 → 回收没人引用的密钥条目是一个整体。
     * 以前没有锁，两次并发保存共用同一个 .tmp，后发的 retain() 还会按旧快照把刚存进去的新密码当孤儿删掉。
     * 临时文件改用 AtomicFiles（名字唯一、ATOMIC_MOVE 失败时降级、写后校验长度）
     */
    public synchronized void save() {
        try {
            Holder h = new Holder();
            h.servers = servers;
            // 落盘的树里凭据换成 secret: 引用（内存对象不动）；没开收口或密钥库不可用时就是明文树
            JsonElement tree = credentials.forDisk(new Gson().toJsonTree(h), CREDENTIAL_SLOTS);
            com.minion.core.tools.AtomicFiles.writeBytes(file, new Gson().toJson(tree).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            credentials.retain(tree, CREDENTIAL_SLOTS);   // 写成功后再回收没人引用的密钥条目
        } catch (IOException e) {
            System.err.println("[minion] 写入 mcp.json 失败: " + e.getMessage());
        }
    }

    /** 哪些 header / env 的值当凭据（规则在 {@link SecretRef#isSecretKey}） */
    static boolean isSecretKey(String key) { return SecretRef.isSecretKey(key); }

    /** 配置树里的全部敏感格：每个服务器的 headers（密钥名里带 h）与 env（带 e）里该当凭据的键 */
    static List<Slot> credentialSlots(JsonElement tree) {
        List<Slot> slots = new ArrayList<Slot>();
        if (tree == null || !tree.isJsonObject() || !tree.getAsJsonObject().has("servers")
                || !tree.getAsJsonObject().get("servers").isJsonArray())
            return slots;
        for (JsonElement e : tree.getAsJsonObject().getAsJsonArray("servers")) {
            if (!e.isJsonObject()) continue;
            JsonObject server = e.getAsJsonObject();
            String base = SecretRef.name(SecretRef.MANAGED_PREFIX + "mcp", SecretRef.slug(string(server, "name")));
            slots.addAll(bagSlots(server, "headers", base, "h"));
            slots.addAll(bagSlots(server, "env", base, "e"));
        }
        return slots;
    }

    private static List<Slot> bagSlots(JsonObject server, String field, String base, String kind) {
        List<Slot> slots = new ArrayList<Slot>();
        if (!server.has(field) || !server.get(field).isJsonObject()) return slots;
        JsonObject bag = server.getAsJsonObject(field);
        for (Map.Entry<String, JsonElement> entry : bag.entrySet())
            if (isSecretKey(entry.getKey()))
                slots.add(Slot.of(bag, entry.getKey(),
                        SecretRef.name(base, kind, SecretRef.slug(entry.getKey()))));
        return slots;
    }

    private static String string(JsonObject parent, String key) {
        return parent.has(key) && parent.get(key).isJsonPrimitive() ? parent.get(key).getAsString() : "";
    }

    private static void backupCorrupt(Path file) {
        try {
            Files.move(file, file.resolveSibling(file.getFileName() + ".bak"),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            System.err.println("[minion] mcp.json 损坏备份失败: " + e.getMessage());
        }
    }

    private static class Holder {
        List<McpServer> servers;
    }
}
