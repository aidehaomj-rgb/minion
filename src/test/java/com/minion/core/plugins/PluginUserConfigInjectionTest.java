package com.minion.core.plugins;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.mcp.EnvDumpMcpServer;
import com.minion.core.mcp.McpManager;
import com.minion.core.mcp.McpServer;
import com.minion.core.mcp.McpStore;
import com.minion.core.security.ProjectTrustStore;
import com.minion.core.security.SecretStore;
import com.minion.core.tools.BashTool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.python.PythonRuntime;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

import static org.junit.Assert.*;

/**
 * 能力补齐 WP16：用户配置的值怎么到脚本和 MCP 子进程手里——只给各自声明里写明的那几项，运行时才注入；
 * 声明、登记对象、信任指纹里留的都是「读哪个配置项」，不是值；启动命令 / 参数 / 地址里不让写；
 * MCP 在密钥轮换后重新登记会重新连接，新进程拿到新值。
 */
public class PluginUserConfigInjectionTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String SECRET = "s3cr3t-value-XYZ";
    private static final String SCHEMA = "{\"apiKey\":{\"type\":\"string\",\"required\":true,\"sensitive\":true},"
            + "\"baseUrl\":{\"type\":\"string\",\"default\":\"http://default/\",\"pattern\":\"^https?://\"},"
            + "\"retries\":{\"type\":\"integer\",\"default\":3}}";
    private static final String PARAMETERS = "{\"type\":\"object\",\"properties\":{\"name\":{\"type\":\"string\"}},\"required\":[\"name\"]}";
    /** 把几个环境变量的值写进工作目录下的 env-dump.txt（没拿到的变量是空的） */
    private static final String DUMP_SCRIPT = "@echo off\r\n"
            + "> env-dump.txt echo AUDIT_TOKEN=[%AUDIT_TOKEN%]\r\n"
            + ">> env-dump.txt echo BASE=[%BASE%]\r\n"
            + ">> env-dump.txt echo RETRIES=[%RETRIES%]\r\n"
            + ">> env-dump.txt echo OTHER=[%OTHER_TOKEN%]\r\n"
            + ">> env-dump.txt echo MODEL=[%MINION_MODEL_KEY%]\r\n"
            + "echo {\"ok\":true,\"output\":\"dumped\"}\r\n";

    private static final class XorDpapi implements SecretStore.Dpapi {
        @Override public byte[] protect(byte[] plain) {
            byte[] out = new byte[plain.length];
            for (int i = 0; i < plain.length; i++) out[i] = (byte) (plain[i] ^ 0x5A);
            return out;
        }
        @Override public byte[] unprotect(byte[] blob) { return protect(blob); }
    }

    private static void write(Path file, String content) throws IOException {
        Files.createDirectories(file.getParent());
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));
    }

    private static String read(Path file) throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    private static JsonObject server(String command, String... args) {
        JsonObject server = new JsonObject();
        server.addProperty("command", command);
        JsonArray list = new JsonArray();
        for (String arg : args) list.add(arg);
        server.add("args", list);
        return server;
    }

    /** 一个 stdio 声明：cmd /c &lt;参数&gt;，env 另给 */
    private static JsonObject stdio(String env, String... args) {
        JsonObject server = server("cmd", args);
        server.add("env", env == null ? new JsonObject() : JsonParser.parseString(env).getAsJsonObject());
        return server;
    }

    /** 造插件源目录：manifest 的 userConfig + mcpServers + 一个读配置的脚本工具，由调用方拼 */
    private static Path plugin(Path market, JsonObject mcpServers, String toolBinds) throws IOException {
        Path plugin = market.resolve("demo");
        JsonObject manifest = new JsonObject();
        manifest.addProperty("name", "demo");
        manifest.addProperty("version", "1.0.0");
        manifest.addProperty("description", "读用户配置");
        manifest.add("userConfig", JsonParser.parseString(SCHEMA));
        if (mcpServers != null) manifest.add("mcpServers", mcpServers);
        write(plugin.resolve(".minion-plugin/plugin.json"), manifest.toString());
        write(plugin.resolve("scripts/env.cmd"), DUMP_SCRIPT);
        write(plugin.resolve("tools/dump.json"), "{\"name\":\"dump\",\"description\":\"导出环境\",\"runtime\":\"cmd\","
                + "\"entry\":\"scripts/env.cmd\",\"parameters\":" + PARAMETERS
                + (toolBinds == null ? "" : ",\"userConfig\":" + toolBinds) + "}");
        return plugin;
    }

    private static final class Fixture {
        final Path jar;
        final PluginInstaller installer;
        final PluginConfigStore store;
        final ProjectTrustStore trust;
        final Path market;

        Fixture(TemporaryFolder tmp, Path market, String toolBinds) throws IOException {
            this.market = Files.createDirectories(market);
            jar = tmp.newFolder("jar").toPath();
            installer = new PluginInstaller(jar, new PluginMarketplace(jar), false,
                    new PluginConfigStore(jar.resolve(".minion/plugins/config"), new SecretStore(jar, true, new XorDpapi())));
            new PluginMarketplace(jar).add("local", "directory", this.market.toString());
            plugin(this.market, null, toolBinds);
            installer.install("demo");
            store = installer.configStore();
            trust = ProjectTrustStore.load(jar);
        }

        PluginUserConfig schema() throws Exception {
            return PluginManifest.load(installer.installed().get(0).cacheDir).userConfigSchema();
        }

        void configure() throws Exception {
            store.set("demo", schema(), "apiKey", SECRET);
            store.set("demo", schema(), "baseUrl", "http://intranet.example/");
            store.set("demo", schema(), "retries", "5");
        }

        PluginLoader.Runtime load() {
            return new PluginLoader(installer, trust).loadEnabled();
        }

        void approveEverything() {
            for (PluginLoader.Approval a : load().approvals) trust.approve(a.spec);
        }
    }

    private static boolean windows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    private static boolean await(long millis, BooleanSupplier condition) throws Exception {
        long deadline = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) return true;
            Thread.sleep(100);
        }
        return condition.getAsBoolean();
    }

    @Test public void aScriptToolSeesOnlyTheConfigItemsItDeclares() throws Exception {
        Assume.assumeTrue("脚本用 cmd 运行时，只在 Windows 上跑", windows());
        Fixture f = new Fixture(tmp, tmp.getRoot().toPath().resolve("src"),
                "{\"AUDIT_TOKEN\":\"apiKey\",\"BASE\":\"baseUrl\",\"RETRIES\":\"retries\"}");
        f.configure();
        f.approveEverything();
        PluginLoader.Runtime runtime = f.load();
        assertEquals(1, runtime.tools.size());
        ScriptToolDeclaration d = runtime.tools.get(0);

        // 进指纹的是「读哪个配置项」，值不进
        assertEquals("${userConfig.apiKey}", d.spec().env.get("AUDIT_TOKEN"));
        assertEquals("${userConfig.retries}", d.spec().env.get("RETRIES"));
        assertFalse(runtime.approvals.get(0).detail.contains(SECRET));

        // 宿主环境里有一个模型密钥和一个没声明的变量：都不该到脚本手里
        Map<String, String> host = new HashMap<String, String>(System.getenv());
        host.put("MINION_MODEL_KEY", "model-key-must-not-leak");
        host.put("OTHER_TOKEN", "other-token-must-not-leak");
        Path work = tmp.newFolder("work").toPath();
        ScriptToolRunner runner = new ScriptToolRunner(new PythonRuntime(""), BashTool::findGitBashPublic, false,
                () -> host);
        ScriptPluginTool tool = new ScriptPluginTool(d, f.trust, false, runner, new Workspace(work.toString()), work);
        JsonObject args = new JsonObject();
        args.addProperty("name", "x");
        ToolResult result = tool.execute(args);
        assertTrue(result.output, result.output.contains("dumped"));

        String dump = read(work.resolve("env-dump.txt"));
        assertTrue(dump, dump.contains("AUDIT_TOKEN=[" + SECRET + "]"));
        assertTrue(dump, dump.contains("BASE=[http://intranet.example/]"));
        assertTrue("整数项按字符串交给脚本", dump.contains("RETRIES=[5]"));
        assertTrue("没声明读取的配置项 / 变量到不了脚本", dump.contains("OTHER=[]"));
        assertTrue("宿主的密钥到不了脚本", dump.contains("MODEL=[]"));
        assertFalse("整段导出里没有别的值", dump.contains("must-not-leak"));
    }

    @Test public void configValuesAreNotAllowedInCommandsArgsOrUrls() throws Exception {
        JsonObject servers = new JsonObject();
        servers.add("inArgs", server("cmd", "/c", "${userConfig.apiKey}"));
        JsonObject inEnvOfCommand = server("cmd", "/c", "echo hi");
        inEnvOfCommand.addProperty("command", "cmd ${userConfig.apiKey}");
        servers.add("inCommand", inEnvOfCommand);
        JsonObject inUrl = new JsonObject();
        inUrl.addProperty("type", "http");
        inUrl.addProperty("url", "https://${userConfig.baseUrl}/api");
        servers.add("inUrl", inUrl);
        servers.add("glued", stdio("{\"A\":\"Bearer ${userConfig.apiKey}\"}", "/c", "echo hi"));
        servers.add("unknown", stdio("{\"A\":\"${userConfig.nope}\"}", "/c", "echo hi"));
        servers.add("plain", stdio("{\"A\":\"literal-text\"}", "/c", "echo hi"));
        Path dir = plugin(tmp.getRoot().toPath().resolve("src"), servers, null);
        Path jar = tmp.newFolder("jar").toPath();
        PluginInstaller installer = new PluginInstaller(jar, new PluginMarketplace(jar), false,
                new PluginConfigStore(jar.resolve(".minion/plugins/config"), new SecretStore(jar, true, new XorDpapi())));
        new PluginMarketplace(jar).add("local", "directory", dir.getParent().toString());
        installer.install("demo");
        installer.configStore().set("demo", PluginManifest.load(dir).userConfigSchema(), "apiKey", SECRET);
        ProjectTrustStore trust = ProjectTrustStore.load(jar);
        PluginLoader.Runtime held = new PluginLoader(installer, trust).loadEnabled();

        assertEquals("只有写纯文本 env 的那一条进入了审批（其余写得不合规的直接跳过）", 1, mcpApprovals(held).size());
        assertEquals("MCP 服务 plain", mcpApprovals(held).get(0).label);
        for (PluginLoader.Approval a : held.approvals) trust.approve(a.spec);
        PluginLoader.Runtime runtime = new PluginLoader(installer, trust).loadEnabled();
        assertEquals(1, runtime.mcpServers.size());
        assertEquals("plain", runtime.mcpServers.get(0).serverId);
        assertNull("不读用户配置的服务器没有叠层", runtime.mcpServers.get(0).overlay);
        String issues = String.join("\n", runtime.loadIssues);
        assertTrue(issues, issues.contains("的 MCP 服务 inArgs 已跳过：启动命令 / 参数 / 地址里不能写 ${userConfig.键}"));
        assertTrue(issues, issues.contains("的 MCP 服务 inCommand 已跳过：启动命令 / 参数 / 地址里不能写"));
        assertTrue(issues, issues.contains("的 MCP 服务 inUrl 已跳过：启动命令 / 参数 / 地址里不能写"));
        assertTrue(issues, issues.contains("的 MCP 服务 glued 已跳过：A 里的 ${userConfig.键} 必须单独占一个值"));
        assertTrue(issues, issues.contains("的 MCP 服务 unknown 已跳过：它读取的用户配置项 nope 没有在 manifest 的 userConfig 里声明"));
        assertFalse(issues, issues.contains(SECRET));
    }

    @Test public void aRemoteServerGetsItsHeaderFromConfigAndTheDeclarationKeepsTheReference() throws Exception {
        JsonObject remote = new JsonObject();
        remote.addProperty("type", "http");
        remote.addProperty("url", "https://mcp.intranet/api");
        JsonObject headers = new JsonObject();
        headers.addProperty("Authorization", "${userConfig.apiKey}");
        headers.addProperty("X-Tenant", "fixed");
        remote.add("headers", headers);
        JsonObject servers = new JsonObject();
        servers.add("remote", remote);
        Path dir = plugin(tmp.getRoot().toPath().resolve("src"), servers, null);
        Path jar = tmp.newFolder("jar").toPath();
        PluginInstaller installer = new PluginInstaller(jar, new PluginMarketplace(jar), false,
                new PluginConfigStore(jar.resolve(".minion/plugins/config"), new SecretStore(jar, true, new XorDpapi())));
        new PluginMarketplace(jar).add("local", "directory", dir.getParent().toString());
        installer.install("demo");
        installer.configStore().set("demo", PluginManifest.load(dir).userConfigSchema(), "apiKey", SECRET);
        ProjectTrustStore trust = ProjectTrustStore.load(jar);
        PluginLoader.Runtime held = new PluginLoader(installer, trust).loadEnabled();
        String asking = String.join("\n", held.pendingTrust);
        assertTrue(asking, asking.contains("Authorization（取自用户配置 apiKey"));
        assertFalse("审批材料里没有值", asking.contains(SECRET));
        for (PluginLoader.Approval a : held.approvals) trust.approve(a.spec);
        PluginLoader.Runtime runtime = new PluginLoader(installer, trust).loadEnabled();

        PluginLoader.ManagedMcp managed = runtime.mcpServers.get(0);
        assertEquals("${userConfig.apiKey}", managed.server.headers.get("Authorization"));
        assertEquals("fixed", managed.server.headers.get("X-Tenant"));
        assertEquals("apiKey", managed.configHeaders.get("Authorization"));
        assertEquals("${userConfig.apiKey}", managed.spec.env.get("Authorization"));
        assertNotNull(managed.overlay);
        assertEquals(SECRET, managed.overlay.headers.get("Authorization"));
        assertEquals(1, managed.overlay.headers.size());
    }

    /** 这一次装载里 MCP 的批准项（已批准的与没批准的都在） */
    private static List<PluginLoader.Approval> mcpApprovals(PluginLoader.Runtime runtime) {
        List<PluginLoader.Approval> out = new ArrayList<PluginLoader.Approval>();
        for (PluginLoader.Approval a : runtime.approvals)
            if (PluginLoader.Approval.KIND_MCP.equals(a.kind)) out.add(a);
        return out;
    }

    @Test public void anMcpServerReceivesTheValuesOnlyWhenItStartsAndRestartsAfterRotation() throws Exception {
        Assume.assumeTrue("要起 java 子进程，只在 Windows 上跑", windows());
        Path dump = tmp.getRoot().toPath().resolve("mcp-env.txt");
        JsonObject servers = new JsonObject();
        servers.add("audit", server(System.getProperty("java.home") + "/bin/java",
                "-cp", System.getProperty("java.class.path"), EnvDumpMcpServer.class.getName(), "AUDIT_TOKEN", "BASE", "NOTE"));
        JsonObject env = new JsonObject();
        env.addProperty(EnvDumpMcpServer.DUMP_ENV, dump.toString());
        env.addProperty("AUDIT_TOKEN", "${userConfig.apiKey}");
        env.addProperty("BASE", "${userConfig.baseUrl}");
        env.addProperty("NOTE", "plain-value");
        servers.getAsJsonObject("audit").add("env", env);
        Path dir = plugin(tmp.getRoot().toPath().resolve("src"), servers, null);
        Path jar = tmp.newFolder("jar").toPath();
        PluginInstaller installer = new PluginInstaller(jar, new PluginMarketplace(jar), false,
                new PluginConfigStore(jar.resolve(".minion/plugins/config"), new SecretStore(jar, true, new XorDpapi())));
        new PluginMarketplace(jar).add("local", "directory", dir.getParent().toString());
        installer.install("demo");
        PluginUserConfig schema = PluginManifest.load(dir).userConfigSchema();
        installer.configStore().set("demo", schema, "apiKey", SECRET);
        installer.configStore().set("demo", schema, "baseUrl", "http://intranet.example/");
        ProjectTrustStore trust = ProjectTrustStore.load(jar);
        for (PluginLoader.Approval a : new PluginLoader(installer, trust).loadEnabled().approvals) trust.approve(a.spec);
        PluginLoader.ManagedMcp managed = new PluginLoader(installer, trust).loadEnabled().mcpServers.get(0);

        // 登记对象里只有声明：没有值
        assertEquals("${userConfig.apiKey}", managed.server.env.get("AUDIT_TOKEN"));
        assertEquals("plain-value", managed.server.env.get("NOTE"));

        McpManager mcp = new McpManager(McpStore.load(jar));
        try {
            assertNull(mcp.registerManaged(managed.server, managed.spec, managed.trustStore, managed.permissionSpec, managed.overlay));
            mcp.ensureConnectedAsync(managed.server.name);
            assertTrue("托管服务器连上", await(60_000, () -> {
                McpServer s = server(mcp, managed.server.name);
                return s != null && s.state == McpServer.State.CONNECTED;
            }));
            String first = read(dump);
            assertTrue(first, first.contains("AUDIT_TOKEN=" + SECRET));
            assertTrue(first, first.contains("BASE=http://intranet.example/"));
            assertTrue(first, first.contains("NOTE=plain-value"));
            String names = first.substring(first.indexOf("NAMES="));
            assertFalse("没声明读取的配置项（retries）不在这个进程的环境里", names.contains("RETRIES"));
            assertFalse("密钥的值不出现在登记对象上", managed.server.env.containsValue(SECRET));

            // 轮换密钥 → 重新装载 → 重新登记：叠层变了就按配置变了处理，断开重连，新进程拿到新值
            installer.configStore().set("demo", schema, "apiKey", "rotated-value-222");
            PluginLoader.ManagedMcp rotated = new PluginLoader(installer, trust).loadEnabled().mcpServers.get(0);
            assertEquals("rotated-value-222", rotated.overlay.env.get("AUDIT_TOKEN"));
            assertNull(mcp.registerManaged(rotated.server, rotated.spec, rotated.trustStore, rotated.permissionSpec, rotated.overlay));
            mcp.ensureConnectedAsync(rotated.server.name);
            assertTrue("重新连接后的进程拿到轮换后的值", await(60_000, () -> {
                try {
                    return Files.isRegularFile(dump) && read(dump).contains("AUDIT_TOKEN=rotated-value-222");
                } catch (IOException notYet) {
                    return false;
                }
            }));
        } finally {
            mcp.shutdown();
        }
    }

    private static McpServer server(McpManager mcp, String name) {
        for (McpServer s : mcp.allServers()) if (s.name.equals(name)) return s;
        return null;
    }
}
