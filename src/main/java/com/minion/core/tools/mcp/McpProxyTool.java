package com.minion.core.tools.mcp;

import com.google.gson.JsonObject;
import com.minion.core.mcp.McpManager;
import com.minion.core.mcp.McpServer;
import com.minion.core.mcp.McpToolInfo;
import com.minion.core.mcp.McpToolResult;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.mcp.trust.McpTrustCatalog;
import com.minion.core.tools.mcp.trust.McpTrustCatalogSource;
import com.minion.core.tools.mcp.trust.McpTrustDecision;

import java.nio.file.Path;
import java.util.function.Supplier;

/**
 * MCP 工具适配器：把 MCP 服务器的工具暴露为内部 Tool（调用委托 McpManager 路由）。
 *
 * <p>确认语义（开发说明 v2.4 §3.7 P0）：MCP 工具是外部进程，行为不受 Minion 侧静态分析约束，
 * 因此<b>默认按高危确认</b>；免确认只认用户存过的 allow 规则——ConfirmGate 白名单中的
 * 整 server 键 {@code mcp:<server>} 或本工具名单独键。服务器自声明的 {@code readOnlyHint}
 * 只用于展示，不产生任何免确认或并行效果（§2.1）。</p>
 *
 * <p>P1-D 信任目录：isReadOnly / isConcurrencySafe 查询部署侧 {@code mcp-readonly-trust.json}
 * （连接身份 + 可选工具版本 + inputSchema SHA-256 指纹逐条匹配，readOnly 与 parallelSafe 独立裁决）。
 * 信任文件缺省/损坏/未登记/指纹漂移一律 false，恢复 2.4.32 保守行为。isHighRisk 不因信任目录改变，
 * 所以 readOnly=true 在非 Plan 模式仍照常走原有确认/白名单策略；Plan 模式只读放行由权限入口核对 isReadOnly。</p>
 */
public class McpProxyTool implements Tool {

    private final McpManager manager;
    private final String serverName;
    private final McpToolInfo info;
    /** false = mcp.confirm.skip 应急开关生效，恢复 V68 永不确认行为 */
    private final boolean confirmRequired;
    /** 注册进注册表的名字；与内置 / 别的服务器的工具重名时是 mcp__&lt;server&gt;__&lt;tool&gt;，null = 用原名 */
    private final String registeredName;
    private final Path trustFile;
    private final McpServer serverConfig;
    private final Supplier<String> trustedConcurrencyServers;

    public McpProxyTool(McpManager manager, String serverName, McpToolInfo info) {
        this(manager, serverName, info, true);
    }

    public McpProxyTool(McpManager manager, String serverName, McpToolInfo info, boolean confirmRequired) {
        this(manager, serverName, info, confirmRequired, null);
    }

    public McpProxyTool(McpManager manager, String serverName, McpToolInfo info, boolean confirmRequired,
            String registeredName) {
        this(manager, serverName, info, confirmRequired, registeredName, null, null, null);
    }

    public McpProxyTool(McpManager manager, String serverName, McpToolInfo info, boolean confirmRequired,
            String registeredName, Path trustFile, McpServer serverConfig, Supplier<String> trustedConcurrencyServers) {
        this.manager = manager;
        this.serverName = serverName;
        this.info = info;
        this.confirmRequired = confirmRequired;
        this.registeredName = registeredName == null || registeredName.trim().isEmpty() ? null : registeredName;
        this.trustFile = trustFile;
        this.serverConfig = serverConfig;
        this.trustedConcurrencyServers = trustedConcurrencyServers != null ? trustedConcurrencyServers
                : new Supplier<String>() {
                    @Override public String get() {
                        return System.getProperty("minion.mcp.trustedConcurrencyServers", "");
                    }
                };
    }

    @Override public String name() { return registeredName == null ? info.name : registeredName; }
    @Override public String description() { return info.description; }
    @Override public JsonObject schema() { return info.schema; }

    /** 远端的工具名（调用时用；注册名可能带了重名前缀） */
    public String remoteName() { return info.name; }

    /** 重名时的注册名：mcp__&lt;server&gt;__&lt;tool&gt;；服务器名 / 工具名里不是字母、数字、下划线、短横的字符换成下划线 */
    public static String prefixedName(String server, String tool) {
        return "mcp__" + server.replaceAll("[^A-Za-z0-9_-]", "_") + "__" + tool.replaceAll("[^A-Za-z0-9_-]", "_");
    }

    /** 所属服务器名（注册冲突判定：同名已注册工具是否本服务器旧注册） */
    public String serverName() { return serverName; }

    /** 整 server 白名单键：ConfirmGate.whitelistTools 中配置 {@code mcp:<server>} 放行整个服务器 */
    public String serverWhitelistKey() { return "mcp:" + serverName; }

    @Override
    public ToolResult execute(JsonObject args) {
        try {
            // 结构化结果（2026-12-07 W10）：文本进 output，图片内容块单独带回去给视觉模型
            McpToolResult result = manager.callToolResult(serverName, info.name, args);
            ToolResult out = ToolResult.success(result.text);
            if (result.hasImages()) out.images = result.images;
            return out;
        } catch (Exception e) {
            // 传输层失败/工具错误：返回失败 ToolResult 给模型自调
            return ToolResult.error(e.getMessage() == null ? "MCP 调用失败" : e.getMessage());
        }
    }

    private McpServer effectiveServerConfig() {
        if (serverConfig != null) return serverConfig;
        if (manager == null) return null;
        try {
            for (McpServer s : manager.allServers()) if (s != null && serverName.equals(s.name)) return s;
        } catch (RuntimeException ignored) { }
        return null;
    }

    /** 当前信任裁决（每次现算 schema 指纹并核对目录 mtime，缓存键含 schema 指纹与连接身份）。 */
    public McpTrustDecision trustDecision() {
        Path path = trustFile != null ? trustFile : McpTrustCatalogSource.defaultPath();
        McpTrustCatalog catalog = McpTrustCatalogSource.shared(path).current();
        String whitelist = "";
        try { String w = trustedConcurrencyServers.get(); whitelist = w == null ? "" : w; }
        catch (RuntimeException ignored) { }
        McpTrustCatalog.Query q = McpTrustCatalog.queryOf(effectiveServerConfig(), serverName, info.name, info.version, info.schema);
        q.trustedServersRaw = whitelist;
        return catalog.decide(q);
    }

    /** 信任目录授予只读证明（供 Plan 只读判断调用）；绝不附带免审效果 */
    public boolean trustedReadOnly() { return isReadOnly(null); }

    @Override public boolean isReadOnly(JsonObject args) { return trustDecision().readOnly; }
    @Override public boolean isHighRisk(JsonObject args) { return confirmRequired; }
    @Override public boolean isConcurrencySafe(JsonObject args) { return trustDecision().parallelSafe; }
    @Override public boolean isDestructive(JsonObject args) {
        return info.destructiveHint||!info.readOnlyHint;
    }
}
