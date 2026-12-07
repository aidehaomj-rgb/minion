package com.minion.core.plugins;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.minion.core.security.TrustedExecutable;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * 插件的权限声明（2026-12-07 内网效能升级 W8）：{@code plugin.json} 里可选的 {@code permissions} 对象。
 *
 * <pre>
 * "permissions": { "fsRead": ["workspace"], "fsWrite": [], "exec": false, "network": [], "mcp": false }
 * </pre>
 *
 * <p>本机没有 OS 沙箱（红线），fsRead / fsWrite / network 拦不住脚本去碰文件、去联网。所以这份声明的效力在三处：
 * <ol>
 *   <li><b>进批准材料</b>：批准弹窗第一项就是它，用户对照着后面的命令与脚本指纹逐条核对；</li>
 *   <li><b>进指纹</b>：声明本身是一条信任记录（编号 {@code plugin:<插件>:permissions}）。声明一变（权限扩大），
 *       这条记录对不上，插件的所有可执行能力一起变回待批准；执行前每次复核，被撤销后脚本工具与 MCP 不再启动；</li>
 *   <li><b>可机械核对的一致性</b>：声明 {@code exec:false} 却带 Hook / 脚本工具 / stdio MCP、{@code mcp:false} 却声明
 *       MCP、{@code fsWrite:[]} 却有不声明只读的脚本工具、{@code network:[]} 却有远程 MCP——这些互相矛盾的条目直接跳过。</li>
 * </ol>
 * 没声明 permissions 的插件行为不变（与 W6 / W7 相同）。
 */
public final class PluginPermissions {
    /** 批准项的类型 */
    public static final String KIND = "permissions";
    private static final int MAX_ITEMS = 16, MAX_LABEL = 40;

    /** 打算读哪些范围（声明用，如 workspace / user-home） */
    public final List<String> fsRead;
    /** 打算写哪些范围；空 = 声明不写文件 */
    public final List<String> fsWrite;
    /** 打算访问哪些网络范围；空 = 声明不联网 */
    public final List<String> network;
    /** 是否要启动本地命令 / 子进程；没写这个键 = null（未表态，不作限制） */
    public final Boolean exec;
    /** 是否声明 MCP 服务；没写 = null */
    public final Boolean mcp;
    /** 规范化后的 JSON（键排序、范围去重排序），进指纹 */
    private final String canonical;

    private PluginPermissions(List<String> fsRead, List<String> fsWrite, List<String> network,
            Boolean exec, Boolean mcp) {
        this.fsRead = immutable(fsRead);
        this.fsWrite = immutable(fsWrite);
        this.network = immutable(network);
        this.exec = exec;
        this.mcp = mcp;
        JsonObject o = new JsonObject();
        o.add("fsRead", array(this.fsRead));
        o.add("fsWrite", array(this.fsWrite));
        o.add("network", array(this.network));
        if (exec != null) o.addProperty("exec", exec);
        if (mcp != null) o.addProperty("mcp", mcp);
        this.canonical = o.toString();
    }

    /** 解析 plugin.json 里的 permissions：没声明（或为 null）返回 null；结构不对抛 IOException（消息说哪里不对） */
    public static PluginPermissions parse(JsonElement element) throws IOException {
        if (element == null || element.isJsonNull()) return null;
        if (!element.isJsonObject()) throw new IOException("permissions 须是 JSON 对象");
        JsonObject o = element.getAsJsonObject();
        for (Map.Entry<String, JsonElement> e : o.entrySet()) {
            String key = e.getKey();
            if (!"fsRead".equals(key) && !"fsWrite".equals(key) && !"network".equals(key)
                    && !"exec".equals(key) && !"mcp".equals(key))
                throw new IOException("不认识的键 " + key + "（只认 fsRead / fsWrite / network / exec / mcp）");
        }
        return new PluginPermissions(scopes(o, "fsRead"), scopes(o, "fsWrite"), scopes(o, "network"),
                bool(o, "exec"), bool(o, "mcp"));
    }

    private static List<String> scopes(JsonObject o, String key) throws IOException {
        if (!o.has(key) || o.get(key).isJsonNull()) return new ArrayList<String>();
        JsonElement value = o.get(key);
        if (!value.isJsonArray()) throw new IOException(key + " 须是字符串数组（声明的范围，如 [\"workspace\"]）");
        TreeSet<String> out = new TreeSet<String>();
        for (JsonElement item : value.getAsJsonArray()) {
            if (!item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString())
                throw new IOException(key + " 里的每一项须是字符串");
            String label = item.getAsString().trim();
            if (label.isEmpty() || label.length() > MAX_LABEL || !label.matches("[^\\p{Cntrl}\"'<>\\\\]+"))
                throw new IOException(key + " 里的范围名不合规矩（非空、不超过 " + MAX_LABEL + " 个字符、不含引号与尖括号）: " + label);
            out.add(label);
            if (out.size() > MAX_ITEMS) throw new IOException(key + " 最多列 " + MAX_ITEMS + " 个范围");
        }
        return new ArrayList<String>(out);
    }

    private static Boolean bool(JsonObject o, String key) throws IOException {
        if (!o.has(key) || o.get(key).isJsonNull()) return null;
        JsonElement value = o.get(key);
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean())
            throw new IOException(key + " 须是 true 或 false");
        return value.getAsBoolean();
    }

    private static JsonArray array(List<String> values) {
        JsonArray array = new JsonArray();
        for (String value : values) array.add(value);
        return array;
    }

    private static List<String> immutable(List<String> values) {
        return Collections.unmodifiableList(new ArrayList<String>(values));
    }

    /** 是否声明了「不启动本地命令 / 子进程」 */
    public boolean forbidsExec() { return exec != null && !exec; }

    /** 是否声明了「不声明 MCP」 */
    public boolean forbidsMcp() { return mcp != null && !mcp; }

    /** 是否声明了「不写文件」 */
    public boolean forbidsWrites() { return fsWrite.isEmpty(); }

    /** 是否声明了「不联网」 */
    public boolean forbidsNetwork() { return network.isEmpty(); }

    /** 批准弹窗与清单上的一句话 */
    public String summary() {
        return "读取范围: " + list(fsRead) + "；写入范围: " + list(fsWrite) + "；执行本地命令: " + flag(exec)
                + "；联网: " + list(network) + "；MCP: " + flag(mcp);
    }

    private static String list(List<String> values) {
        return values.isEmpty() ? "无" : String.join("、", values);
    }

    private static String flag(Boolean value) {
        return value == null ? "未表态" : value ? "是" : "否";
    }

    /** 信任库里的编号：plugin:&lt;插件&gt;:permissions（/plugin revoke &lt;插件&gt; 按前缀一并撤销） */
    public static String id(String plugin) { return "plugin:" + plugin + ":permissions"; }

    /** 这份声明本身的信任规格（没有任何文件内容：签的是声明文本与它所在的插件目录） */
    public TrustedExecutable spec(Path pluginDir, String plugin) {
        return TrustedExecutable.of(TrustedExecutable.TYPE_PLUGIN, id(plugin), "user",
                "permissions " + canonical, Collections.singletonList("declare"),
                Collections.<String, String>emptyMap(), pluginDir.toAbsolutePath().normalize().toString(),
                Collections.<Path>emptyList());
    }
}
