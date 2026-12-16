package com.minion.core.plugins;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * 插件 API 契约（能力补齐 WP17，2026-12-16）：这个 minion 实现的插件 API 是哪一代、manifest 认识哪些字段、不兼容时怎么报。
 * 安装（含离线包）、健康检查、直接装载目录三条路都在包校验里过这一道——不兼容的插件明确拒绝、整包不装载，
 * 不会「装上了、装载了、跑到一半才失败」。
 *
 * <p>manifest 的两个字段：<b>{@code minionVersion}</b>（要的宿主版本：一个版本号，或 {@link PluginVersion} 认识的约束，
 * 如 {@code ^2.4.0}、{@code >=2.4.25 <3}、{@code 2.4.x}；预发布按语义化版本的先后比；光写 {@code 2.4} 是精确版本，
 * 和 {@code 2.4.0} 一个意思）和 <b>{@code apiVersion}</b>（插件按哪一代插件 API 写的，现在只有 {@value #API_VERSION}；
 * {@code "1"}、{@code "1.0"}、{@code "1.0.0"} 是同一代；不写 = 旧包，按 API {@value #API_VERSION} 对待）。
 * 两个字段都写成 JSON null 等于没声明。不认识的字段：声明了 {@code apiVersion} 的包按错误处理（写明了契约就该写对）；
 * 没声明的旧包只在健康检查里提醒一句。{@code lspServers} / {@code statusLine} 这个 minion 没有执行接线——按不支持明确拒绝，
 * 不再「装上是健康的、装载了、只是那一项悄悄不执行」。
 *
 * <p>错误码写在每句原因的最前面（脚本和界面都按它认）：
 * <ul>
 *   <li>{@value #CODE_HOST_VERSION}——{@code minionVersion} 要的宿主版本这个 minion 不满足（原因后面跟着一句建议：
 *       这个宿主太旧还是太新）；</li>
 *   <li>{@value #CODE_API_VERSION}——{@code apiVersion} 不是这个 minion 实现的那一代，或写得不对；</li>
 *   <li>{@value #CODE_UNKNOWN_FIELD}——声明了 {@code apiVersion} 的 manifest 里有不认识的字段；</li>
 *   <li>{@value #CODE_UNSUPPORTED}——声明了这个 minion 没有执行接线的扩展点（{@code lspServers} / {@code statusLine}）；</li>
 *   <li>{@value #CODE_MANIFEST}——{@code minionVersion} 本身写得不对（不是版本号，也不是约束）。</li>
 * </ul>
 * 比这个契约早的宿主不认识 {@code minionVersion} / {@code apiVersion}，拦不住为更新的 API 写的插件——所以给新 API 写的插件
 * 应当同时写 {@code minionVersion}。
 */
final class PluginApiContract {
    /** 这个 minion 实现的插件 API 代 */
    static final String API_VERSION = "1";
    static final String CODE_MANIFEST = "plugin.manifest";
    static final String CODE_HOST_VERSION = "plugin.host-version";
    static final String CODE_API_VERSION = "plugin.api-version";
    static final String CODE_UNKNOWN_FIELD = "plugin.unknown-field";
    static final String CODE_UNSUPPORTED = "plugin.unsupported";
    /** 插件 API 1 认识的 manifest 顶层字段（元数据类的字段只认、不用；按名字排好序） */
    static final Set<String> MANIFEST_KEYS = Collections.unmodifiableSet(new TreeSet<String>(Arrays.asList(
            "name", "version", "description", "author", "homepage", "repository", "license", "keywords",
            "dependencies", "mcpServers", "lspServers", "statusLine", "integrity", "permissions", "userConfig",
            "pluginData", "minionVersion", "apiVersion")));

    private PluginApiContract() { }

    /** 这个 manifest 在运行着 hostVersion 的 minion 上有哪些不合格的地方（带错误码，一句一条）；都合格 = 空表。不抛异常 */
    static List<String> problems(PluginManifest manifest, String hostVersion) {
        List<String> out = new ArrayList<String>();
        JsonObject raw = manifest.raw;
        if (raw == null) return out;
        if (declared(raw, "minionVersion")) {
            JsonElement value = raw.get("minionVersion");
            String wanted = scalar(value);
            if (wanted == null || wanted.isEmpty() || !validRequirement(wanted))
                out.add("[" + CODE_MANIFEST + "] minionVersion 须是版本号或版本约束（如 2.4.25、^2.4.0、>=2.4.25 <3），现在是: " + value);
            else if (!PluginVersion.valid(hostVersion))
                out.add("[" + CODE_HOST_VERSION + "] 插件 " + manifest.name + " 要 minion " + wanted + "，这里的 minion 报自己的版本是 "
                        + hostVersion + "（不是版本号），没法比：换一个正式发布的 minion");
            else if (!PluginVersion.satisfies(hostVersion, wanted))
                out.add("[" + CODE_HOST_VERSION + "] 插件 " + manifest.name + " 要 minion " + wanted + "，这里是 " + hostVersion
                        + "：" + hostAdvice(hostVersion, wanted));
        }
        boolean versioned = declared(raw, "apiVersion");
        if (versioned) {
            JsonElement value = raw.get("apiVersion");
            String api = scalar(value);
            if (api == null || !PluginVersion.valid(api))
                out.add("[" + CODE_API_VERSION + "] apiVersion 须是一个版本号（如 \"" + API_VERSION + "\"），现在是: " + value);
            else if (PluginVersion.compare(api, API_VERSION) != 0)
                out.add("[" + CODE_API_VERSION + "] 插件 " + manifest.name + " 按 minion 插件 API " + api + " 写的，这个 minion 实现的是 API "
                        + API_VERSION + "：" + (PluginVersion.compare(api, API_VERSION) > 0 ? NEWER_HOST : OLDER_HOST));
        }
        List<String> unknown = unknownKeys(raw);
        if (versioned && !unknown.isEmpty())
            out.add("[" + CODE_UNKNOWN_FIELD + "] 插件 " + manifest.name + " 声明了 apiVersion，manifest 里却有这个 minion 不认识的字段: "
                    + String.join("、", unknown) + "（插件 API " + API_VERSION + " 认识的字段: " + String.join("、", MANIFEST_KEYS) + "）");
        if (declared(raw, "lspServers")) {
            List<String> languages = new ArrayList<String>();
            if (raw.get("lspServers").isJsonObject())
                for (Map.Entry<String, JsonElement> e : raw.getAsJsonObject("lspServers").entrySet()) languages.add(e.getKey());
            out.add("[" + CODE_UNSUPPORTED + "] 插件 " + manifest.name + " 声明了 lspServers"
                    + (languages.isEmpty() ? "" : "（" + String.join("、", languages) + "）")
                    + "：这个 minion 没有它的执行接线，不会启动；去掉这一项再装");
        }
        if (declared(raw, "statusLine"))
            out.add("[" + CODE_UNSUPPORTED + "] 插件 " + manifest.name + " 声明了 statusLine：这个 minion 没有它的执行接线，不会执行；去掉这一项再装");
        return out;
    }

    private static final String NEWER_HOST = "换新一点的 minion，或装这个插件的旧版本";
    private static final String OLDER_HOST = "换旧一点的 minion，或装这个插件的新版本";

    /**
     * 宿主版本不满足时跟在原因后面的建议：约束里有比这个宿主还新的下限 → 这个宿主太旧；有这个宿主已经越过的上限 → 这个宿主太新；
     * 同一段里下限不比上限低 = 这个约束本身没有哪个版本能满足；光写一个版本号对不上、只有 2.x 这种范围写法、
     * 或者这个宿主正落在「||」隔开的两段之间——说居中的那一句
     */
    static String hostAdvice(String hostVersion, String wanted) {
        boolean tooOld = false, tooNew = false, contradictory = false;
        for (String alternative : wanted.split("\\|\\|")) {
            boolean oldHere = false, newHere = false;
            for (String term : alternative.trim().replaceAll("([<>=~^])\\s+", "$1").split("\\s+")) {
                String base = baseOf(term);
                if (base == null) continue;
                int cmp = PluginVersion.compare(hostVersion, base);
                if (term.startsWith("<")) {                       // 上限：这个宿主已经越过它 = 太新
                    if (term.startsWith("<=") ? cmp > 0 : cmp >= 0) newHere = true;
                } else if (term.startsWith(">")) {               // 下限：这个宿主还没到 = 太旧（> 是严格的，正好等于也不算）
                    if (term.startsWith(">=") ? cmp < 0 : cmp <= 0) oldHere = true;
                } else if (cmp < 0) {                             // 光写版本号 / =：这个宿主比它旧
                    oldHere = true;
                } else if (cmp > 0 && !term.startsWith("^") && !term.startsWith("~")) {   // 比它新（^ ~ 只看下限）
                    newHere = true;
                }
            }
            contradictory |= oldHere && newHere;
            tooOld |= oldHere;
            tooNew |= newHere;
        }
        if (contradictory) return "这个版本约束没有哪个 minion 版本满足（下限不比上限低），请插件作者改正";
        if (tooOld && !tooNew) return NEWER_HOST;
        if (tooNew && !tooOld) return OLDER_HOST;
        return "换一个版本合适的 minion，或装这个插件的别的版本";
    }

    /** 不算不合格、但要说一声的：没声明 apiVersion 的旧包里有不认识的字段（声明了 apiVersion 的话这就是错误） */
    static List<String> notes(PluginManifest manifest) {
        List<String> out = new ArrayList<String>();
        JsonObject raw = manifest.raw;
        if (raw == null || declared(raw, "apiVersion")) return out;
        List<String> unknown = unknownKeys(raw);
        if (!unknown.isEmpty())
            out.add("插件 " + manifest.name + " 的 manifest 里有这个 minion 不认识的字段: " + String.join("、", unknown)
                    + "（没有声明 apiVersion，按旧包只提醒；声明 apiVersion \"" + API_VERSION + "\" 之后这就是错误）");
        return out;
    }

    /** manifest 顶层里 {@link #MANIFEST_KEYS} 没有的字段（按名字排序） */
    static List<String> unknownKeys(JsonObject raw) {
        List<String> out = new ArrayList<String>();
        for (String key : raw.keySet()) if (!MANIFEST_KEYS.contains(key)) out.add(key);
        Collections.sort(out);
        return out;
    }

    /** 字段写了而且不是 JSON null（null 等于没声明，和 manifest 里别的可选字段一个口径） */
    private static boolean declared(JsonObject raw, String key) {
        return raw.has(key) && !raw.get(key).isJsonNull();
    }

    /** 字符串或数字的写法 → 文本（两头去空白）；别的类型 = null */
    private static String scalar(JsonElement e) {
        if (e == null || !e.isJsonPrimitive()) return null;
        try { return e.getAsString().trim(); } catch (RuntimeException notText) { return null; }
    }

    /**
     * 是一个版本号，或者由比较符 / ^ / ~ / 范围段组成的约束（空格分隔表示都要满足，|| 表示任一满足）。
     * 写法和 {@link PluginVersion#satisfies} 能算的对齐：每一段要么是通配符（*、x），要么是 {@code 2.x} / {@code 2.4.x} 这种范围写法，
     * 要么是「可选的比较符 / ^ / ~ + 一个真的版本号」——写法上能算出来，才不会把写错的约束报成「宿主版本不够」。
     */
    static boolean validRequirement(String text) {
        for (String alternative : text.split("\\|\\|")) {
            String one = alternative.trim().replaceAll("([<>=~^])\\s+", "$1");
            if (one.isEmpty()) return false;
            for (String term : one.split("\\s+"))
                if (!evaluableTerm(term)) return false;
        }
        return true;
    }

    private static boolean evaluableTerm(String term) {
        if ("*".equals(term) || "x".equalsIgnoreCase(term)) return true;
        return baseOf(term) != null || term.matches("[0-9]+(?:\\.[0-9]+)?\\.(?:x|X|\\*)");
    }

    /** 一段约束里的版本号本体（去掉比较符 / ^ / ~；比较符后面可以有空格，和 {@link PluginVersion} 的读法一致）；不是真的版本号 = null */
    private static String baseOf(String term) {
        if ("*".equals(term) || "x".equalsIgnoreCase(term)) return null;
        int operator = term.startsWith(">=") || term.startsWith("<=") ? 2 : "~^><=".indexOf(term.charAt(0)) >= 0 ? 1 : 0;
        String base = term.substring(operator);
        return PluginVersion.valid(base) ? base : null;
    }
}
