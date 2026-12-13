package com.minion.core.config;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 企业安全键锁定（2026-12-13 WP4）。企业策略（{@code %ProgramData%\minion\settings.json}）里用
 * {@code management.lockedKeys} 列出的键只认企业策略给的值：用户 / 项目 / 本地 / CLI {@code --settings} /
 * 环境变量 / 命令行 {@code --config} / 会话内存覆盖一概不让改，{@link Config#get} 一进门就先看它。
 *
 * <p>规则：
 * <ul>
 * <li>只有企业层能声明。别的层里出现 {@code management.lockedKeys} 不算数，doctor 里列出来。</li>
 * <li>只能锁 {@link #LOCKABLE} 名单里的键（名单外的不生效，doctor 里列出来）。</li>
 * <li>企业策略列了某个键却没给值：用名单里写明的安全默认（一律是收紧的那一头），不落到项目值、也不落到出厂值。</li>
 * <li>默认没有任何锁定（企业策略没写这个键）：所有键的优先级与以前逐个相同。</li>
 * </ul>
 * 没有企业策略的环境（环境变量 ProgramData 没设，或那个文件不存在）等同没有锁定。
 */
public final class LockedKeys {

    public static final String KEY = "management.lockedKeys";

    /**
     * 可以被锁定的键，以及「列了却没给值」时用的安全默认。
     * 开发说明首批里的 {@code hooks.disableAll} 没列进来：它至今没有读取点（配置事实表），锁了也不生效；接线之后再纳入
     */
    static final Map<String, String> LOCKABLE;

    static {
        Map<String, String> lockable = new LinkedHashMap<String, String>();
        lockable.put("credentials.protect", "true");
        lockable.put("trace.enabled", "true");
        lockable.put("plugins.requireSignature", "true");
        lockable.put("team.enabled", "false");
        lockable.put("memory.autoApproveVerified", "false");
        lockable.put("memory.llmRecall.enabled", "false");
        lockable.put("lsp.enabled", "false");
        LOCKABLE = Collections.unmodifiableMap(lockable);
    }

    private static final LockedKeys NONE = new LockedKeys(
            Collections.<String, String>emptyMap(), Collections.<String>emptyList(), Collections.<String>emptyList(),
            Collections.<String>emptyList(), null);

    /** 键 -> 生效值（企业策略给的；没给的用安全默认） */
    private final Map<String, String> values;
    /** 列了但企业策略没给值、正在用安全默认的键 */
    private final List<String> safeDefaults;
    /** 列了但不在可锁定名单里的键（不生效） */
    private final List<String> unknown;
    /** 别的层里也写了 management.lockedKeys：层名和写的内容（不算数） */
    private final List<String> declaredElsewhere;
    /** 企业策略文件在、但读不了的原因；没有就是 null。这时没有任何锁定生效 */
    private final String policyProblem;

    private LockedKeys(Map<String, String> values, List<String> safeDefaults, List<String> unknown,
            List<String> declaredElsewhere, String policyProblem) {
        this.values = Collections.unmodifiableMap(new LinkedHashMap<String, String>(values));
        this.safeDefaults = Collections.unmodifiableList(new ArrayList<String>(safeDefaults));
        this.unknown = Collections.unmodifiableList(new ArrayList<String>(unknown));
        this.declaredElsewhere = Collections.unmodifiableList(new ArrayList<String>(declaredElsewhere));
        this.policyProblem = policyProblem;
    }

    public static LockedKeys none() { return NONE; }

    /** 从分层链里读企业层的声明；chain 为 null 等同没有锁定 */
    public static LockedKeys of(SettingsChain chain) {
        if (chain == null) return NONE;
        Map<String, String> values = new LinkedHashMap<String, String>();
        List<String> safeDefaults = new ArrayList<String>();
        List<String> unknown = new ArrayList<String>();
        List<String> declaredElsewhere = new ArrayList<String>();
        String problem = null;
        List<SettingsChain.Layer> layers = chain.layers();
        // 企业策略文件在、却读不了：这一层的声明一个都不知道，所以没有任何锁定生效——必须让人看见
        for (SettingsChain.Layer layer : layers) {
            if (SettingsChain.ENTERPRISE.equals(layer.name) && !layer.present && !"不存在".equals(layer.note))
                problem = layer.note;
        }
        for (SettingsChain.Layer layer : layers) {
            if (!layer.present) continue;                       // 没装载的层谈不上声明
            String declared = layer.flat.get(KEY);
            if (declared == null || declared.trim().isEmpty()) continue;
            if (!SettingsChain.ENTERPRISE.equals(layer.name)) {
                declaredElsewhere.add(layer.name + "：" + declared.trim());
                continue;
            }
            for (String raw : names(declared)) {
                String key = SettingsChain.canonicalKey(raw.trim());
                if (!LOCKABLE.containsKey(key)) {
                    unknown.add(key);
                    continue;
                }
                String given = layer.flat.get(key);
                if (given == null || given.trim().isEmpty()) {
                    safeDefaults.add(key);
                    values.put(key, LOCKABLE.get(key));
                } else {
                    values.put(key, given.trim());
                }
            }
        }
        return new LockedKeys(values, safeDefaults, unknown, declaredElsewhere, problem);
    }

    /** 声明的写法：JSON 数组（{@code ["a","b"]}），或者逗号 / 分号 / 空白分隔的一行 */
    private static List<String> names(String declared) {
        Set<String> out = new LinkedHashSet<String>();
        try {
            JsonElement parsed = JsonParser.parseString(declared.trim());
            if (parsed.isJsonArray()) {
                for (JsonElement e : parsed.getAsJsonArray())
                    if (e.isJsonPrimitive() && !e.getAsString().trim().isEmpty()) out.add(e.getAsString().trim());
                return new ArrayList<String>(out);
            }
        } catch (Exception notJson) {
            // 不是 JSON：按分隔符拆
        }
        for (String name : declared.split("[,;\\s]+"))
            if (!name.trim().isEmpty()) out.add(name.trim());
        return new ArrayList<String>(out);
    }

    public boolean isLocked(String key) {
        return key != null && values.containsKey(SettingsChain.canonicalKey(key));
    }

    /** 锁定键的生效值；没锁定返回 null */
    public String effective(String key) {
        return key == null ? null : values.get(SettingsChain.canonicalKey(key));
    }

    public boolean isEmpty() { return values.isEmpty(); }

    /** 被锁定的键（声明顺序） */
    public List<String> keys() { return new ArrayList<String>(values.keySet()); }

    /** 有要给人看的问题：名单外的键、别的层冒名声明、企业策略读不了 */
    public boolean hasProblems() {
        return policyProblem != null || !unknown.isEmpty() || !declaredElsewhere.isEmpty();
    }

    /** 给 doctor、/config、命令行标准错误看的说明，一行一条；没有任何事返回空表 */
    public List<String> notes() {
        List<String> out = new ArrayList<String>();
        if (policyProblem != null)
            out.add("企业策略文件读不了（" + policyProblem + "）：management.lockedKeys 一律没有生效");
        for (Map.Entry<String, String> e : values.entrySet())
            out.add("已锁定 " + e.getKey() + "=" + e.getValue()
                    + (safeDefaults.contains(e.getKey()) ? "（企业策略没给值，用安全默认）" : ""));
        if (!unknown.isEmpty()) out.add("management.lockedKeys 里列了不能锁定的键（不生效）: " + String.join(", ", unknown));
        if (!declaredElsewhere.isEmpty())
            out.add("只有企业策略能声明 management.lockedKeys，下面这些不算数: " + String.join("; ", declaredElsewhere));
        return out;
    }
}
