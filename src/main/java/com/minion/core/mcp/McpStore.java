package com.minion.core.mcp;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * MCP 服务器配置：jarDir/mcp.json 单文件多服务器（仿 WorkspaceManager 模式）。
 *
 * <p>2026-12-07 W4：鉴权头（Authorization）和名字里带 token / secret / key / password 的 headers / env
 * 不再明文落盘——文件里写 {@code secret:<密钥名>}，值在 SecretStore 里；内存对象里仍是明文。
 * 旧版本的明文文件读入时自动迁移并写回；没接密钥库（{@link #load(Path)}）或密钥库不可用时保持明文。
 *
 * <p>2026-12-13 WP3：启动参数里写明白的凭据选项（{@code --api-key=值}、{@code --token 值} 这一类的名单，见
 * {@link #optionName}）和带口令 / 密钥参数的地址、连接串同样收口。信任指纹改按 {@link #declared} 的落盘声明算。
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

    /** 启动参数里算凭据的选项名，按去掉短横线和下划线的样子比：--api-key、--apikey、--API_KEY、--AccessToken 都算。
     *  整个名字比：--key、--keyring、--keyboard、--private-key-file、--token-file 这些普通参数里有 key、有 token 也不动 */
    private static final Map<String, String> SECRET_OPTIONS = named(
            "api-key", "apikey", "token", "access-token", "auth-token", "bearer-token", "secret", "password", "passwd");

    /** 地址查询串里算凭据的参数名（同一套比法） */
    private static final Map<String, String> SECRET_QUERY = named(
            "api-key", "apikey", "access-token", "auth-token", "token", "secret", "client-secret",
            "password", "passwd", "sig", "signature");

    /** 名单：去掉短横线和下划线后的名字 -> 名单里的写法 */
    private static Map<String, String> named(String... names) {
        Map<String, String> out = new HashMap<String, String>();
        for (String name : names) if (!out.containsKey(squash(name))) out.put(squash(name), name);
        return out;
    }

    /** 地址 / 连接串的开头：scheme://，允许 jdbc:mysql:// 这类「前缀:」套在前面 */
    private static final java.util.regex.Pattern SCHEME = java.util.regex.Pattern.compile(
            "^[A-Za-z][A-Za-z0-9+.-]*(?::[A-Za-z][A-Za-z0-9+.-]*)*://");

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
     * 这台服务器「落盘声明」的样子（2026-12-13 WP3）：开了收口，凭据格（headers / env / 启动参数 / 地址）一律是
     * secret: 引用——密钥的值换成什么都不算声明变了。信任指纹按它算，所以规则是：轮换密钥不用重新批准；
     * 改命令、改别的参数、改 env 变量名、改引用名才要。没开收口时就是传入对象里的明文（与以前逐字相同）。
     * 不碰密钥库，返回的是新对象，传入的不动；只保证 name / args / env / headers / url 几项有意义
     */
    public McpServer declared(McpServer server) {
        McpServer out = new McpServer();
        out.name = server == null ? null : server.name;
        out.command = server == null ? null : server.command;
        out.transport = server == null ? null : server.transport;
        McpServer view = null;
        if (server != null) {
            Holder one = new Holder();
            one.servers = java.util.Collections.singletonList(server);
            Holder back = new Gson().fromJson(credentials.declared(new Gson().toJsonTree(one), CREDENTIAL_SLOTS), Holder.class);
            view = back == null || back.servers == null || back.servers.isEmpty() ? null : back.servers.get(0);
        }
        out.args = view == null || view.args == null ? new ArrayList<String>() : view.args;
        out.env = view == null || view.env == null ? new HashMap<String, String>() : view.env;
        out.headers = view == null || view.headers == null ? new HashMap<String, String>() : view.headers;
        out.url = view == null ? null : view.url;
        return out;
    }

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

    /** 配置树里的全部敏感格：每个服务器的 headers（密钥名里带 h）、env（带 e）、启动参数里的凭据（带 a）、
     *  带凭据的地址（带 u）。同一棵树的两次遍历顺序相同 */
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
            slots.addAll(argSlots(server, base));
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

    /**
     * 地址一格 + 启动参数里的凭据格。密钥名取自值本身的格（引用里的名字、打码后的地址）都带一个结构位置上的备用名：
     * 值解不开、内存里是空串时推不出原来的名字，占位靠备用名找回（否则一存盘就把那一格写成空串）
     */
    private static List<Slot> argSlots(JsonObject server, String base) {
        List<Slot> slots = new ArrayList<Slot>();
        if (isString(server.get("url"))) {
            String alias = SecretRef.name(base, "u", "url");
            String ref = standalone(server.get("url").getAsString(), base + ".u", alias);
            if (ref != null) slots.add(Slot.of(server, "url", ref, alias));
        }
        if (!server.has("args") || !server.get("args").isJsonArray()) return slots;
        JsonArray args = server.getAsJsonArray("args");
        for (int i = 0; i < args.size(); i++) {
            String alias = SecretRef.name(base, "a", "at" + i);
            String option = optionName(args.get(i));
            if (option != null) {
                String element = text(args.get(i));
                int eq = element.indexOf('=');
                if (eq >= 0) {   // --api-key=值：只收等号后面的值，选项名留在文件里
                    slots.add(Slot.of(args, i, element.substring(0, eq + 1), "",
                            reference(element.substring(eq + 1), SecretRef.name(base, "a", i + "-" + SecretRef.slug(option))), alias));
                } else if (i + 1 < args.size() && isString(args.get(i + 1)) && !looksLikeOption(text(args.get(i + 1)))) {
                    i++;        // --token 值：值在下一个元素里
                    slots.add(Slot.of(args, i, "", "",
                            reference(text(args.get(i)), SecretRef.name(base, "a", i + "-" + SecretRef.slug(option))),
                            SecretRef.name(base, "a", "at" + i)));
                }
                continue;
            }
            if (isString(args.get(i))) {   // 不在凭据选项后面的：看是不是带凭据的地址 / 连接串，或者是解不开后留下的空位
                String ref = standalone(text(args.get(i)), base + ".a." + i + "-", alias);
                if (ref != null) slots.add(Slot.of(args, i, "", "", ref, alias));
            }
        }
        return slots;
    }

    /** 凭据选项的值：本身已经是引用的照用引用里的名字，否则按参数位置起名 */
    private static String reference(String value, String fallback) {
        String referenced = SecretRef.parse(value);
        return referenced != null ? referenced : fallback;
    }

    /**
     * 一格独立的字符串该不该收（地址字段，或数组里的一个元素）：本身已经是引用的照用引用里的名字；
     * 是带口令 / 密钥参数的地址、连接串的整格收起来，密钥名取自打码后的地址——换密钥名字不变，换主机、换参数名名字就变。
     * 空串按备用名收进来（它可能是解不开后留下的空位；真要是本来就空着，收进来也不做任何事）。别的返回 null
     */
    private static String standalone(String text, String prefix, String alias) {
        String referenced = SecretRef.parse(text);
        if (referenced != null) return referenced;
        String redacted = redactUrl(text);
        if (redacted != null) return SecretRef.name(prefix, SecretRef.slug(redacted));
        return text.isEmpty() ? alias : null;
    }

    /** 名单里的凭据选项：--api-key、--api-key=值、--token …；不是名单里的、不是字符串的都返回 null */
    static String optionName(JsonElement element) {
        return isString(element) ? optionName(element.getAsString()) : null;
    }

    /** 启动参数里有没有写明白的凭据选项：有的话密钥是随命令行交给子进程的，本机进程列表里看得到（env 不会） */
    public static boolean hasSecretArgument(List<String> args) {
        if (args == null) return false;
        for (String arg : args) if (arg != null && optionName(arg) != null) return true;
        return false;
    }

    static String optionName(String text) {
        if (text == null) return null;
        text = text.trim();
        if (!text.startsWith("-")) return null;
        int eq = text.indexOf('=');
        String name = squash(eq < 0 ? text : text.substring(0, eq));
        while (name.startsWith("-")) name = name.substring(1);
        return SECRET_OPTIONS.get(name);
    }

    /**
     * 地址 / 连接串里带着凭据时返回打码后的样子（口令、密钥参数的值换成 ***），没有凭据返回 null。
     * {@code scheme://user:pass@host/path?api_key=…#frag}
     */
    static String redactUrl(String text) {
        if (text == null) return null;
        String value = text.trim();
        java.util.regex.Matcher head = SCHEME.matcher(value);
        if (!head.find()) return null;   // 不是 scheme://… 的样子（jdbc:mysql:// 这类带前缀的也算）
        int scheme = head.end() - 3;
        int authorityStart = scheme + 3;
        int authorityEnd = value.length();
        for (int i = authorityStart; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '/' || c == '?' || c == '#') { authorityEnd = i; break; }
        }
        List<int[]> ranges = new ArrayList<int[]>();   // 要打码的区间 [start, end)，都在原文上
        String authority = value.substring(authorityStart, authorityEnd);
        int at = authority.lastIndexOf('@');
        int colon = authority.indexOf(':');
        if (at > 0 && colon >= 0 && colon < at && colon + 1 < at)
            ranges.add(new int[]{authorityStart + colon + 1, authorityStart + at});   // user:pass@
        int query = value.indexOf('?', authorityEnd);
        if (query >= 0) {
            int fragment = value.indexOf('#', query + 1);
            if (fragment < 0) fragment = value.length();
            int start = query + 1;
            while (start < fragment) {
                int amp = value.indexOf('&', start);
                if (amp < 0 || amp > fragment) amp = fragment;
                int eq = value.indexOf('=', start);
                if (eq >= 0 && eq < amp && eq + 1 < amp && SECRET_QUERY.containsKey(squash(value.substring(start, eq))))
                    ranges.add(new int[]{eq + 1, amp});
                start = amp + 1;
            }
        }
        if (ranges.isEmpty()) return null;
        StringBuilder out = new StringBuilder(value);
        for (int i = ranges.size() - 1; i >= 0; i--)   // 从右往左替换，前面的区间不会串位
            out.replace(ranges.get(i)[0], ranges.get(i)[1], "***");
        return out.toString();
    }

    /** 下一个参数像不像又一个选项（--verbose、-y）：像选项的说明上一个选项没有给值，不把它当密钥收 */
    private static boolean looksLikeOption(String value) {
        String text = value.trim();
        return text.length() > 1 && text.charAt(0) == '-' && !Character.isDigit(text.charAt(1));
    }

    /** 名字的比较形态：不分大小写，短横线和下划线都不算（api-key、API_KEY、apiKey 是同一个名字） */
    private static String squash(String name) {
        return name.trim().toLowerCase(java.util.Locale.ROOT).replace("_", "").replace("-", "");
    }

    private static boolean isString(JsonElement element) {
        return element != null && element.isJsonPrimitive() && element.getAsJsonPrimitive().isString();
    }

    private static String text(JsonElement element) { return element.getAsString(); }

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
