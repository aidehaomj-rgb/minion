package com.minion.core.plugins;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.minion.core.security.SecretRef;
import com.minion.core.security.SecretStore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 插件用户配置的存储与解析（能力补齐 WP16，2026-12-14）。界面、无界面、SDK 读写的都是这一份：
 * {@code <程序目录>/.minion/plugins/config/<插件>.json} 里放非敏感的值和敏感项的密钥引用
 * （{@code secret:cred.plugin.<插件>.<配置项>}），敏感项的值本身只在 {@link SecretStore} 里。
 *
 * <p>几个口径：
 * <ul>
 *   <li><b>缺必填项不部分加载</b>：{@link #resolve} 要么给出每一项的有效值（没存的用默认值），要么抛出一句说清楚
 *       缺什么 / 哪里不对的 IOException。所有说明里只有配置项的名字，没有值。</li>
 *   <li><b>两个文件没有事务</b>：密钥在 secrets.json，引用在插件的配置文件里。写的时候先写密钥、后写引用；
 *       清除的时候先删引用、后删密钥。中断在两步之间最多留下一条没人引用的密钥，不会出现引用指向空。</li>
 *   <li><b>单写者</b>：本实例内的写全部串行（synchronized），每个文件先写临时文件再原子替换。界面和无界面是两个进程时
 *       仍然是「后写的赢」——这一点和 secrets.json 本身一样，没有跨进程锁。</li>
 *   <li><b>版本</b>：文件里有 {@code v}。读到不认识的版本、读不出来、不是对象，一律按「配置不可用」处理，不当成没配置。</li>
 *   <li><b>升级与回退</b>：配置按插件名存，不在版本缓存目录里。新版本不认识的配置项留着不动（回退到旧版本还要用），
 *       解析时跳过；新版本新增的必填项没有值时同样不装载，直到填上。</li>
 *   <li><b>卸载</b>：{@code /plugin uninstall} 保留配置与密钥（和缓存目录一样，重装可以恢复）；
 *       要抹掉用 {@code /plugin config purge <插件>}（{@link #purge}）。</li>
 *   <li><b>秘密轮换</b>：对同一个敏感项再存一次新值就是轮换。密钥名不变，信任指纹里只有「读哪个配置项」，所以不用重新批准。</li>
 * </ul>
 */
public final class PluginConfigStore {
    /** 密钥库里这一类条目的名字前缀：cred.plugin.<插件>.<配置项>（Secrets 工具不碰 cred. 开头的条目） */
    static final String SECRET_PREFIX = SecretRef.MANAGED_PREFIX + "plugin";
    /** 配置文件的格式版本；读到别的版本一律按读不出来处理 */
    static final int FORMAT_VERSION = 1;
    private static final Pattern SAFE_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}");

    /** 一次解析出来的有效配置：每个声明过的配置项的值（没有值的必填项不会走到这里） */
    public static final class Resolved {
        private final Map<String, JsonPrimitive> values;

        Resolved(Map<String, JsonPrimitive> values) {
            this.values = Collections.unmodifiableMap(new LinkedHashMap<String, JsonPrimitive>(values));
        }

        public boolean has(String key) { return values.containsKey(key); }

        /** 值的字符串形式（注入环境变量 / 请求头用）；没有这一项 = null */
        public String text(String key) {
            JsonPrimitive value = values.get(key);
            return value == null ? null : value.getAsString();
        }

        public Map<String, JsonPrimitive> values() { return values; }
    }

    /** 配置文件里现在存着的东西 */
    public static final class Stored {
        /** 非敏感的值 */
        public final Map<String, JsonPrimitive> values;
        /** 敏感项 → secret: 引用 */
        public final Map<String, String> secrets;

        Stored(Map<String, JsonPrimitive> values, Map<String, String> secrets) {
            this.values = Collections.unmodifiableMap(values);
            this.secrets = Collections.unmodifiableMap(secrets);
        }
    }

    private final Path dir;
    /** 密钥库；null = 这里没有密钥库（敏感项存不了也解不开） */
    private final SecretStore secrets;

    /** @param dir 配置目录（{@code <程序目录>/.minion/plugins/config}） */
    public PluginConfigStore(Path dir, SecretStore secrets) {
        this.dir = dir == null ? null : dir.toAbsolutePath().normalize();
        this.secrets = secrets;
    }

    /** 程序目录那一份：配置目录在插件目录下，密钥库和模型 / MCP / tools.json 的凭据共用同一个实例 */
    public static PluginConfigStore create(Path jarDir, boolean secretStoreV2) {
        Path dir = jarDir.toAbsolutePath().normalize().resolve(".minion").resolve("plugins").resolve("config");
        return new PluginConfigStore(dir, SecretStore.shared(jarDir, secretStoreV2));
    }

    /** 这个插件的配置文件。插件名当文件名用，所以先核一遍：不是安全的目录段就不能有用户配置 */
    public Path file(String plugin) throws IOException {
        if (plugin == null || !SAFE_NAME.matcher(plugin).matches() || ".".equals(plugin) || "..".equals(plugin))
            throw new IOException("插件名不合法，不能有用户配置: " + plugin);
        return dir.resolve(plugin + ".json");
    }

    // ==================== 读 ====================

    /** 这份配置现在能不能用：能 = null；不能 = 一句说清楚缺什么 / 哪里不对的说明（不含值） */
    public String problem(String plugin, PluginUserConfig schema) {
        try {
            effective(plugin, schema);
            return null;
        } catch (IOException unavailable) {
            return unavailable.getMessage();
        } catch (RuntimeException unexpected) {
            return "插件 " + plugin + " 的用户配置读不出来: " + unexpected.getClass().getSimpleName();
        }
    }

    /** 有效配置；不齐 / 不对时抛 IOException（消息同 {@link #problem}） */
    public Resolved resolve(String plugin, PluginUserConfig schema) throws IOException {
        return effective(plugin, schema);
    }

    /** 每个配置项现在的状态（已设置 / 默认值 / 未设置），给清单用；敏感项只报有没有 */
    public Map<String, String> status(String plugin, PluginUserConfig schema) throws IOException {
        Stored stored = read(plugin);
        Map<String, String> out = new LinkedHashMap<String, String>();
        for (PluginUserConfig.Field f : schema.fields.values()) {
            if (f.sensitive) out.put(f.key, stored.secrets.containsKey(f.key) ? "已设置" : "未设置");
            else if (stored.values.containsKey(f.key)) out.put(f.key, "已设置");
            else out.put(f.key, f.defaultValue == null ? "未设置" : "默认值: " + f.defaultValue.getAsString());
        }
        return out;
    }

    /** 配置文件里现在存着的值与引用（设置页的表单用；读不出来抛 IOException） */
    public Stored stored(String plugin) throws IOException {
        return read(plugin);
    }

    private Resolved effective(String plugin, PluginUserConfig schema) throws IOException {
        Stored stored = read(plugin);
        Map<String, JsonPrimitive> out = new LinkedHashMap<String, JsonPrimitive>();
        List<String> missing = new ArrayList<String>();
        for (PluginUserConfig.Field f : schema.fields.values()) {
            JsonPrimitive value = f.sensitive ? secret(plugin, f, stored)
                    : stored.values.containsKey(f.key) ? stored.values.get(f.key) : f.defaultValue;
            if (value == null) {
                if (f.required) missing.add(f.key);
                continue;
            }
            // 存的值按现在的声明再核一遍：升级后声明收紧了（新加了正则、枚举换了），旧值不对就报出来，不带着错值运行
            String problem = f.problem(value);
            if (problem != null)
                throw new IOException("插件 " + plugin + " 的配置项 " + f.key + " 的值无效（" + problem + "），在设置页改正");
            out.put(f.key, value);
        }
        if (!missing.isEmpty())
            throw new IOException("插件 " + plugin + " 缺少必填配置: " + String.join("、", missing)
                    + "（在设置页「插件与工具」里这个插件的「配置…」填写；非敏感项也可以用 /plugin config set " + plugin
                    + " <配置项> <值>；暂时不用这个插件就 /plugin disable " + plugin + "）");
        return new Resolved(out);
    }

    /** 敏感项的值：没存 = null；引用不是这一项自己的、密钥没了、解不开——各自说清楚 */
    private JsonPrimitive secret(String plugin, PluginUserConfig.Field f, Stored stored) throws IOException {
        String reference = stored.secrets.get(f.key);
        if (reference == null) return null;
        String name = f.secretName(plugin);
        if (!SecretRef.format(name).equals(reference))
            throw new IOException("插件 " + plugin + " 的敏感配置项 " + f.key + " 的密钥引用无效（配置文件被改过），在设置页重新填写");
        if (secrets == null)
            throw new IOException("插件 " + plugin + " 的敏感配置项 " + f.key + " 没有可用的密钥库，解不开");
        String value;
        try {
            value = secrets.get(name);
        } catch (Exception undecryptable) {
            throw new IOException("插件 " + plugin + " 的敏感配置项 " + f.key + " 的密钥解不开（不是当前 Windows 用户保存的，"
                    + "或密钥库没解锁）: " + (undecryptable.getMessage() == null
                    ? undecryptable.getClass().getSimpleName() : undecryptable.getMessage()));
        }
        if (value == null)
            throw new IOException("插件 " + plugin + " 的敏感配置项 " + f.key + " 引用的密钥已不存在，在设置页重新填写");
        return new JsonPrimitive(value);
    }

    private Stored read(String plugin) throws IOException {
        Path file = file(plugin);
        if (!Files.isRegularFile(file)) return new Stored(new LinkedHashMap<String, JsonPrimitive>(), new LinkedHashMap<String, String>());
        String unreadable = "插件 " + plugin + " 的配置文件读不出来（" + file.getFileName() + "）";
        JsonElement parsed;
        try {
            parsed = JsonParser.parseString(new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException broken) {
            throw new IOException(unreadable);
        }
        if (!parsed.isJsonObject()) throw new IOException(unreadable);
        JsonObject root = parsed.getAsJsonObject();
        JsonElement version = root.get("v");
        if (version == null || !version.isJsonPrimitive() || !version.getAsJsonPrimitive().isNumber()
                || version.getAsDouble() != FORMAT_VERSION)
            throw new IOException("插件 " + plugin + " 的配置文件版本不认识（" + file.getFileName() + "，这里的 Minion 只认 v"
                    + FORMAT_VERSION + "）");
        Map<String, JsonPrimitive> values = new LinkedHashMap<String, JsonPrimitive>();
        Map<String, String> refs = new LinkedHashMap<String, String>();
        try {
            for (Map.Entry<String, JsonElement> e : root.getAsJsonObject("values").entrySet()) {
                if (!e.getValue().isJsonPrimitive()) throw new ClassCastException();
                values.put(e.getKey(), e.getValue().getAsJsonPrimitive());
            }
            for (Map.Entry<String, JsonElement> e : root.getAsJsonObject("secrets").entrySet()) {
                if (!e.getValue().isJsonPrimitive() || !e.getValue().getAsJsonPrimitive().isString()) throw new ClassCastException();
                refs.put(e.getKey(), e.getValue().getAsString());
            }
        } catch (RuntimeException wrongShape) {
            throw new IOException(unreadable);
        }
        return new Stored(values, refs);
    }

    // ==================== 写 ====================

    /**
     * 存一项。值按声明核对过才落盘；敏感项的值进密钥库，配置文件里只留引用。
     * 非敏感项的文字去掉首尾空白；敏感项原样保存（口令里的空白可能是有意的，空的不接受，不填就用 {@link #unset}）。
     */
    public synchronized void set(String plugin, PluginUserConfig schema, String key, String text) throws IOException {
        PluginUserConfig.Field f = field(plugin, schema, key);
        String input = f.sensitive ? (text == null ? "" : text) : (text == null ? "" : text.trim());
        String invalid = "插件 " + plugin + " 的配置项 " + key + " 的值无效（";
        JsonPrimitive value;
        try {
            value = PluginUserConfig.parse(f, input);
        } catch (IOException wrongType) {
            throw new IOException(invalid + wrongType.getMessage() + "）");
        }
        if (f.sensitive && input.trim().isEmpty())
            throw new IOException(invalid + "敏感项不能是空的；不想用就清除它）");
        String problem = f.problem(value);
        if (problem != null) throw new IOException(invalid + problem + "）");
        Stored stored = read(plugin);   // 先读：读不出来就什么都不动
        if (f.sensitive) {
            if (secrets == null)
                throw new IOException("插件 " + plugin + " 的敏感配置项 " + key + " 保存不了：没有可用的密钥库");
            try {
                secrets.set(f.secretName(plugin), input);   // 先写密钥
            } catch (Exception unavailable) {
                throw new IOException("插件 " + plugin + " 的敏感配置项 " + key + " 保存不了：密钥库不可用（"
                        + (unavailable.getMessage() == null ? unavailable.getClass().getSimpleName() : unavailable.getMessage()) + "）");
            }
        }
        Map<String, JsonPrimitive> values = new LinkedHashMap<String, JsonPrimitive>(stored.values);
        Map<String, String> refs = new LinkedHashMap<String, String>(stored.secrets);
        if (f.sensitive) refs.put(key, SecretRef.format(f.secretName(plugin)));   // 后写引用
        else values.put(key, value);
        write(plugin, values, refs);
    }

    /** 清除一项：回到默认值（或没有值）。没存过的返回 false，不建文件 */
    public synchronized boolean unset(String plugin, PluginUserConfig schema, String key) throws IOException {
        PluginUserConfig.Field f = field(plugin, schema, key);
        Stored stored = read(plugin);
        Map<String, JsonPrimitive> values = new LinkedHashMap<String, JsonPrimitive>(stored.values);
        Map<String, String> refs = new LinkedHashMap<String, String>(stored.secrets);
        if (f.sensitive) {
            if (refs.remove(key) == null) return false;
            if (Files.isRegularFile(file(plugin))) write(plugin, values, refs);   // 先删引用
            if (secrets != null)
                try {
                    secrets.delete(f.secretName(plugin));   // 后删密钥
                } catch (Exception ignored) {
                    // 密钥条目没删掉：引用已经没了，这一项不再被用到；留着的条目 purge 时再清
                }
        } else {
            if (values.remove(key) == null) return false;
            write(plugin, values, refs);
        }
        return true;
    }

    /**
     * 抹掉一个插件的全部配置与密钥（卸载后不打算再用、或要把这台机器上的痕迹清干净时用）。
     * 先删配置文件、后删密钥。返回一句清了多少
     */
    public synchronized String purge(String plugin, PluginUserConfig schema) throws IOException {
        Path file = file(plugin);
        Map<String, String> refs = new LinkedHashMap<String, String>();
        try {
            refs.putAll(read(plugin).secrets);
        } catch (IOException unreadable) {
            // 文件读不出来也照样删；密钥按声明里的敏感项逐个清
        }
        int removed = Files.deleteIfExists(file) ? 1 : 0;
        // 只清这个插件自己名下的条目（cred.plugin.<插件>.…）：配置文件被改成别的插件 / 模型的密钥名时，不替它删别人的
        String own = SECRET_PREFIX + "." + SecretRef.slug(plugin) + ".";
        java.util.Set<String> names = new java.util.LinkedHashSet<String>();
        for (String reference : refs.values()) {
            String name = SecretRef.parse(reference);
            if (name != null && name.startsWith(own)) names.add(name);
        }
        if (schema != null) for (PluginUserConfig.Field f : schema.fields.values())
            if (f.sensitive) names.add(f.secretName(plugin));
        int secretsRemoved = 0;
        if (secrets != null)
            for (String name : names)
                try {
                    if (secrets.delete(name)) secretsRemoved++;
                } catch (Exception ignored) {
                    // 单条删不掉不中断：其余的照清，结果里少计一条
                }
        return "已清除插件 " + plugin + " 的配置（配置文件 " + (removed == 1 ? "已删除" : "本来就没有") + "，密钥 "
                + secretsRemoved + " 条）";
    }

    private static PluginUserConfig.Field field(String plugin, PluginUserConfig schema, String key) throws IOException {
        PluginUserConfig.Field f = schema == null ? null : schema.fields.get(key);
        if (f == null) throw new IOException("插件 " + plugin + " 没有声明配置项 " + key);
        return f;
    }

    private void write(String plugin, Map<String, JsonPrimitive> values, Map<String, String> refs) throws IOException {
        JsonObject root = new JsonObject();
        root.addProperty("v", FORMAT_VERSION);
        root.addProperty("plugin", plugin);
        JsonObject valueObject = new JsonObject();
        for (Map.Entry<String, JsonPrimitive> e : values.entrySet()) valueObject.add(e.getKey(), e.getValue());
        JsonObject refObject = new JsonObject();
        for (Map.Entry<String, String> e : refs.entrySet()) refObject.addProperty(e.getKey(), e.getValue());
        root.add("values", valueObject);
        root.add("secrets", refObject);
        byte[] data = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(root)
                .getBytes(StandardCharsets.UTF_8);
        Path file = file(plugin);
        Files.createDirectories(file.getParent());
        Path temporary = file.resolveSibling(file.getFileName().toString() + ".tmp-" + UUID.randomUUID().toString());
        try {
            Files.write(temporary, data);
            try {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
