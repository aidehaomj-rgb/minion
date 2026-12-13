package com.minion.core.security;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.minion.core.diagnostics.DiagnosticLog;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 把配置树里的敏感格换成 {@link SecretStore} 引用（2026-12-07 W4）。tools.json 的数据库密码、SSH 密码与私钥口令，
 * mcp.json 里敏感的 headers / env 都走这一套：
 * <ul>
 * <li>读：{@code secret:<名>} 换成明文进内存；文件里还是旧明文的，转存密钥库后把文件上的那一格改成引用（迁移）。</li>
 * <li>写：内存里的明文转存密钥库，落盘的树里只留引用。</li>
 * <li>密钥库不可用（DPAPI 不可用又没设主密码）时读写都退回明文，与此前行为一致，不丢配置。</li>
 * </ul>
 * 内存对象里始终是明文：连接、弹窗、脱敏这些读取方都不用改。
 */
public final class CredentialProtector {

    /** 在一棵配置树上找出全部敏感格。同一棵树的两次遍历（磁盘树与内存树结构相同）给出相同顺序 */
    public interface Slots {
        List<Slot> of(JsonElement tree);
    }

    /**
     * 配置树上的一个敏感格：对象的 key 这一格，或者数组里的一个元素（元素 = prefix + 值 + suffix）；对应的密钥名是 ref。
     * 数组元素这一种是 2026-12-13 WP3 给 MCP 启动参数加的：{@code --api-key=值} 只收等号后面的值，选项名留在文件里
     */
    public static final class Slot {
        private final JsonObject owner;
        private final String key;
        private final JsonArray array;
        private final int index;
        private final String prefix;
        private final String suffix;
        /** 结构位置上的备用名：密钥名取自值本身的格（比如打码后的地址），值解不开、内存里是空串时推不出原来的名字，占位按它记、按它找 */
        private final String alias;
        public final String ref;

        private Slot(JsonObject owner, String key, JsonArray array, int index, String prefix, String suffix, String alias,
                String ref) {
            this.owner = owner;
            this.key = key;
            this.array = array;
            this.index = index;
            this.prefix = prefix;
            this.suffix = suffix;
            this.alias = alias;
            this.ref = ref;
        }

        /** 对象的一格 */
        public static Slot of(JsonObject owner, String key, String ref) {
            return new Slot(owner, key, null, -1, "", "", null, ref);
        }

        /** 对象的一格，密钥名取自值；带上结构位置上的备用名 */
        public static Slot of(JsonObject owner, String key, String ref, String alias) {
            if (alias == null) throw new IllegalArgumentException("敏感格的备用名不能为空");
            return new Slot(owner, key, null, -1, "", "", alias, ref);
        }
        /** 数组的一个元素；前后缀都空 = 整个元素就是值 */
        public static Slot of(JsonArray array, int index, String prefix, String suffix, String ref) {
            return of(array, index, prefix, suffix, ref, null);
        }

        /** 数组的一个元素，密钥名取自值；带上结构位置上的备用名（alias 为 null 表示这一格的名字总能从结构推出来） */
        public static Slot of(JsonArray array, int index, String prefix, String suffix, String ref, String alias) {
            if (array == null || index < 0 || index >= array.size())
                throw new IllegalArgumentException("敏感格的数组下标越界: " + index);
            return new Slot(null, null, array, index, prefix == null ? "" : prefix, suffix == null ? "" : suffix, alias, ref);
        }

        /** 这一格的文本；缺失、null 或不是字符串都按空串 */
        public String text() {
            String whole = whole();
            if (array == null || !spans(whole)) return whole;
            return whole.substring(prefix.length(), whole.length() - suffix.length());
        }

        void set(String value) {
            if (array != null) {
                // 元素对不上前后缀（不该发生）就整个换掉，不把前缀重复拼一遍
                array.set(index, new JsonPrimitive(spans(whole()) ? prefix + value + suffix : value));
            } else if (owner != null) owner.addProperty(key, value);
        }

        private String whole() {
            if (array != null) {
                JsonElement value = array.get(index);
                return value != null && value.isJsonPrimitive() ? value.getAsString() : "";
            }
            if (owner == null || !owner.has(key)) return "";
            JsonElement value = owner.get(key);
            return value.isJsonPrimitive() ? value.getAsString() : "";
        }

        private boolean spans(String whole) {
            if (prefix.isEmpty() && suffix.isEmpty()) return true;
            return whole.length() >= prefix.length() + suffix.length()
                    && whole.startsWith(prefix) && whole.endsWith(suffix);
        }
    }

    private final SecretStore secrets;
    private final boolean protect;
    /** 本存储管理的密钥名前缀，如 cred.tools（回收孤儿条目只在这个前缀下进行） */
    private final String prefix;
    /** 上次读入时没解开的占位：密钥名 -> 文件里的原值。内存里这一格是空串，落盘时把占位原样写回去 */
    private final ConcurrentMap<String, String> unresolved = new ConcurrentHashMap<String, String>();
    /** 结构位置上的备用名 -> 它真正的密钥名（2026-12-13 WP3）：值解不开、内存里是空串时，密钥名取自值的格推不出自己的名字，靠这张表找回占位 */
    private final ConcurrentMap<String, String> aliases = new ConcurrentHashMap<String, String>();

    /** secrets 为 null 或 protect 为 false 都表示不收口：读写一律明文 */
    public CredentialProtector(SecretStore secrets, boolean protect, String managedPrefix) {
        this.secrets = secrets;
        this.protect = protect;
        this.prefix = managedPrefix;
    }

    public boolean active() {
        return secrets != null && protect;
    }

    /** 没解开的凭据引用（密钥库不可用或条目缺失） */
    public List<String> locked() {
        return new ArrayList<String>(new TreeSet<String>(unresolved.keySet()));
    }

    /** 最近一次密钥库操作失败、退回明文的原因；没有就是 null */
    private volatile String fallback;
    /** 上次读入时 {@link #load} 自己出了错（2026-12-13 审查意见）；没有就是 null */
    private volatile String stranded;

    /** 给 /doctor 看的一句话：有解不开的引用先说它，否则说有没有退回明文；都没有返回 null */
    public String warning() {
        List<String> locked = locked();
        String cannotDecrypt = locked.isEmpty() ? null
                : locked.size() + " 项凭据无法解密（密钥库不可用或条目缺失），对应密码已置空，请重新填写: "
                + String.join(", ", locked);
        if (cannotDecrypt != null && stranded != null) return stranded + "；" + cannotDecrypt;
        return cannotDecrypt != null ? cannotDecrypt : fallback;
    }

    /**
     * 读入：把 disk（文件原样）里的敏感格换算到 memory（disk 的副本）上——引用换成明文，旧明文原样进内存。
     * 文件里还是旧明文、且已成功转存密钥库的格，disk 上改成引用。返回 true 表示 disk 变了，调用方要把它写回文件。
     */
    public boolean load(JsonElement disk, JsonElement memory, Slots slots) {
        fallback = null;
        stranded = null;
        List<Slot> onDisk = slots.of(disk);
        List<Slot> inMemory = slots.of(memory);
        boolean rewrite = false;
        for (int i = 0; i < onDisk.size() && i < inMemory.size(); i++) {
            Slot file = onDisk.get(i);
            Slot loaded = inMemory.get(i);
            String raw = file.text();
            String referenced = SecretRef.parse(raw);
            if (referenced != null) {
                String plain = null;
                String reason;
                if (secrets == null) {
                    reason = "没有接入密钥库";
                } else {
                    try {
                        plain = secrets.get(referenced);
                        reason = plain == null ? "密钥库里没有这条条目" : null;
                    } catch (Exception unavailable) {
                        reason = "密钥库不可用: " + unavailable.getMessage();
                    }
                }
                if (plain == null) {
                    unresolved.put(file.ref, raw);
                    if (file.alias != null) aliases.put(file.alias, file.ref);
                    DiagnosticLog.warn("credentials", "凭据解不开，内存里按空值处理，重新填写即可: "
                            + referenced + "（" + reason + "）");
                } else if (!active()) {
                    rewrite = true;   // 收口已关闭：把引用还原成明文写回文件
                }
                loaded.set(plain == null ? "" : plain);
            } else {
                loaded.set(raw);
                if (!raw.isEmpty() && active()) {
                    // 旧版本的明文：转存密钥库，文件上的这一格改成引用
                    try {
                        secrets.set(file.ref, raw);
                        file.set(SecretRef.format(file.ref));
                        rewrite = true;
                    } catch (Exception unavailable) {
                        fallback = "密钥库不可用，凭据按明文保存在配置文件里: " + unavailable.getMessage();
                        DiagnosticLog.warn("credentials", "密钥库不可用，凭据保持明文: " + file.ref + "（"
                                + unavailable.getMessage() + "）");
                    }
                }
            }
        }
        return rewrite;
    }

    /**
     * {@link #load} 自己出错时的兜底（2026-12-13 审查意见）：文件里的 secret: 引用不能原样进内存——连接会拿它当密钥用。
     * 返回 disk 的副本：密钥栏是引用的格一律按「解不开」处理（内存里置空、记进没解开的清单，落盘时占位原样带回），
     * 旧明文原样保留。这一步再出错就让异常抛出去：调用方按文件不可用处理，也好过把引用当密钥用
     */
    public JsonElement stranded(JsonElement disk, Slots slots, Exception cause) {
        JsonElement copy = disk.deepCopy();
        for (Slot slot : slots.of(copy)) {
            String raw = slot.text();
            if (SecretRef.parse(raw) == null) continue;
            unresolved.put(slot.ref, raw);
            if (slot.alias != null) aliases.put(slot.alias, slot.ref);
            slot.set("");
        }
        stranded = "凭据收口这一步出错（" + cause.getClass().getSimpleName() + ": " + cause.getMessage()
                + "），文件里的 secret: 引用一律按空值处理";
        DiagnosticLog.warn("credentials", stranded);
        return copy;
    }

    /**
     * 落盘前调用：返回可以写进文件的树（明文已换成引用）。没开收口、或密钥库不可用时返回明文树。
     * 内存里的值一律当明文处理——里面从来不会是引用（没解开的占位在内存里是空串）。
     *
     * <p>没解开的占位要原样带回文件（2026-12-09 审计 P0-5）：以前这两条分支直接把内存树交出去，
     * 占位在内存里是空串，保存一次文件里的 secret: 引用就没了——密钥库恢复之后也接不回来。
     * 返回的永远是副本，内存树不动（内存里不能出现 secret: 字样，连接会拿它当密码用）
     */
    public JsonElement forDisk(JsonElement plain, Slots slots) {
        if (!active()) return restoreUnresolved(plain.deepCopy(), slots);
        fallback = null;
        JsonElement copy = plain.deepCopy();
        try {
            for (Slot slot : slots.of(copy)) {
                String raw = slot.text();
                if (raw.isEmpty()) {
                    String kept = placeholder(slot);   // 占位留着：哪天密钥库恢复了还能解开
                    if (kept != null) slot.set(kept);
                    continue;
                }
                if (SecretRef.parse(raw) != null) continue;   // 内存里已经是引用：引用不是密钥，不往密钥库里存
                secrets.set(slot.ref, raw);
                forget(slot);
                slot.set(SecretRef.format(slot.ref));
            }
            return copy;
        } catch (Exception unavailable) {
            // 中途失败也不写半截：整棵树退回明文。已经转存进密钥库的那几条是无害的多余副本
            fallback = "密钥库不可用，凭据按明文保存在配置文件里: " + unavailable.getMessage();
            DiagnosticLog.warn("credentials", "密钥库不可用，凭据按明文落盘: " + unavailable.getMessage());
            return restoreUnresolved(plain.deepCopy(), slots);
        }
    }

    /**
     * 这棵树落盘时的样子，但不碰密钥库（2026-12-13 WP3）：开了收口，敏感格一律写成它的引用——值换成什么都不算声明变了；
     * 没解开的占位原样带出；没开收口就是内存里的明文。给信任指纹用：{@link #forDisk} 会往密钥库里存值，
     * 启动前每次复核都调它不合适。返回的永远是副本
     */
    public JsonElement declared(JsonElement plain, Slots slots) {
        JsonElement copy = plain.deepCopy();
        if (!active()) return copy;
        for (Slot slot : slots.of(copy)) {
            String kept = slot.text().isEmpty() ? placeholder(slot) : null;
            if (kept != null) slot.set(kept);
            else if (SecretRef.parse(slot.text()) == null) slot.set(SecretRef.format(slot.ref));
        }
        return copy;
    }

    /** 这一格没解开的占位：按密钥名找；密钥名取自值、推不出来的，按结构位置上的备用名找到它真正的密钥名再找 */
    private String placeholder(Slot slot) {
        String kept = unresolved.get(slot.ref);
        if (kept != null || slot.alias == null) return kept;
        String name = aliases.get(slot.alias);
        return name == null ? null : unresolved.get(name);
    }

    /** 这一格重新填过了：占位记录清掉（密钥名和它的备用名） */
    private void forget(Slot slot) {
        if (slot.alias != null) {
            String name = aliases.remove(slot.alias);
            if (name != null) unresolved.remove(name);
        }
        unresolved.remove(slot.ref);
    }

    /** 明文树里空着的敏感格，如果是没解开的占位就把它写回去；用户重新填过的不动，占位记录随之清掉 */
    private JsonElement restoreUnresolved(JsonElement tree, Slots slots) {
        for (Slot slot : slots.of(tree)) {
            String kept = slot.text().isEmpty() ? placeholder(slot) : null;
            if (kept != null) slot.set(kept);
            else forget(slot);
        }
        return tree;
    }

    /**
     * 文件写成功后调用：这个前缀下已经没有任何一格引用的密钥条目删掉（条目删了或改名了）。
     * 尽力而为；文件里一个引用都没有时不动密钥库。
     */
    public void retain(JsonElement written, Slots slots) {
        if (!active()) return;
        try {
            Set<String> inUse = new HashSet<String>();
            for (Slot slot : slots.of(written)) {
                String referenced = SecretRef.parse(slot.text());
                if (referenced != null) inUse.add(referenced);
            }
            if (inUse.isEmpty()) return;
            for (String name : secrets.list())
                if (name.startsWith(prefix + ".") && !inUse.contains(name)) secrets.delete(name);
        } catch (Exception ignored) {
            // 回收不到就留着，不影响配置本身
        }
    }
}
