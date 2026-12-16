package com.minion.core.mcp;

import com.google.gson.JsonObject;
import com.minion.core.security.ProjectTrustStore;
import com.minion.core.security.TrustedExecutable;
import com.minion.core.tools.ProcessCleanup;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.function.BooleanSupplier;

import static org.junit.Assert.*;

/**
 * 2026-12-07 W6：插件声明的托管 MCP 服务器（名字 plugin:&lt;插件&gt;:&lt;服务&gt;）——只在内存里、不进 mcp.json；
 * 连接 / 调用与用户配置的服务器一样；启动子进程之前按批准时的指纹再核一次；注销即断开、子进程退出。
 */
public class McpManagerManagedTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private McpManager manager;
    private Path jar;

    @After public void tearDown() {
        if (manager != null) manager.shutdown();
    }

    private McpManager fresh() throws Exception {
        jar = tmp.newFolder("jar").toPath();
        manager = new McpManager(McpStore.load(jar));
        return manager;
    }

    /** 会把自己的进程号写到 pidFile 的伪服务器 */
    private static McpServer pidServer(String name, Path pidFile) {
        McpServer s = new McpServer();
        s.name = name;
        s.transport = "stdio";
        s.command = System.getProperty("java.home") + "/bin/java";
        s.args = new ArrayList<String>();
        s.args.add("-cp");
        s.args.add(System.getProperty("java.class.path"));
        s.args.add(PidFakeMcpServer.class.getName());
        s.args.add(pidFile.toString());
        return s;
    }

    private static McpServer server(McpManager m, String name) {
        for (McpServer s : m.allServers()) if (s.name.equals(name)) return s;
        return null;
    }

    private static boolean await(long millis, BooleanSupplier condition) throws Exception {
        long deadline = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) return true;
            Thread.sleep(100);
        }
        return condition.getAsBoolean();
    }

    private static int pid(Path pidFile) throws Exception {
        return Integer.parseInt(new String(Files.readAllBytes(pidFile), StandardCharsets.UTF_8).trim());
    }

    @Test public void managedServerIsMemoryOnlyAndDiesWhenUnregistered() throws Exception {
        McpManager m = fresh();
        Path pidFile = tmp.getRoot().toPath().resolve("mcp.pid");
        McpServer managed = pidServer("plugin:demo:fake", pidFile);
        assertNull(m.registerManaged(managed, null, null));
        assertTrue(m.isManaged("plugin:demo:fake"));
        assertTrue("enabled 由登记决定", managed.enabled);
        assertFalse("不进 mcp.json 的服务器表", m.servers().contains(managed));
        assertTrue(m.allServers().contains(managed));
        m.save();
        assertFalse(new String(Files.readAllBytes(jar.resolve("mcp.json")), StandardCharsets.UTF_8).contains("plugin:demo"));

        m.ensureConnectedAsync(managed.name);
        assertTrue("托管服务器照样连上", await(30_000, () -> server(m, managed.name) != null
                && server(m, managed.name).state == McpServer.State.CONNECTED));
        assertEquals("fake_tool", server(m, managed.name).tools.get(0).name);
        JsonObject args = new JsonObject();
        args.addProperty("q", "hi");
        assertEquals("hello \nworld", m.call(managed.name, "fake_tool", args));
        int pid = pid(pidFile);
        assertTrue(ProcessCleanup.isAlive(pid));

        // 同一份声明重复登记：空操作，连接不动
        McpServer again = pidServer("plugin:demo:fake", pidFile);
        assertNull(m.registerManaged(again, null, null));
        assertEquals(McpServer.State.CONNECTED, server(m, managed.name).state);
        assertTrue("还是原来那个进程", ProcessCleanup.isAlive(pid));

        // 注销：断开、从清单消失、子进程退出
        assertTrue(m.unregisterManaged(managed.name));
        assertFalse(m.isManaged(managed.name));
        assertNull(server(m, managed.name));
        assertEquals(0, m.toolsOf(managed.name).size());
        assertTrue("子进程随注销退出", await(15_000, () -> !ProcessCleanup.isAlive(pid)));
        assertFalse("再注销返回 false", m.unregisterManaged(managed.name));
        m.save();
        assertFalse(new String(Files.readAllBytes(jar.resolve("mcp.json")), StandardCharsets.UTF_8).contains("plugin:demo"));
    }

    /** 2026-12-09 审计 P0-2：MCP 子进程带 PYTHONDONTWRITEBYTECODE=1——插件的 MCP 服务端在插件目录里跑 Python，
     *  而插件目录里出现字节码缓存整个插件就不装载了。服务端自己的 env 里显式写了就以配置为准 */
    @Test public void stdioChildrenGetTheNoBytecodeEnvironmentUnlessTheServerSetsIt() throws Exception {
        McpManager m = fresh();
        Path seen = tmp.getRoot().toPath().resolve("env.txt");
        McpServer managed = envServer("plugin:demo:env", seen, null);
        assertNull(m.registerManaged(managed, null, null));
        m.ensureConnectedAsync(managed.name);
        // 等文件非空再读：子进程先建出文件、再写内容，等到“存在”就读会读到空串（全量里偶发过，能力补齐 WP10）
        assertTrue(await(30_000, () -> hasContent(seen)));
        assertEquals("1", new String(Files.readAllBytes(seen), StandardCharsets.UTF_8).trim());
        assertTrue(m.unregisterManaged(managed.name));

        Path overridden = tmp.getRoot().toPath().resolve("env-override.txt");
        McpServer explicit = envServer("plugin:demo:env2", overridden, "0");
        assertNull(m.registerManaged(explicit, null, null));
        m.ensureConnectedAsync(explicit.name);
        assertTrue(await(30_000, () -> hasContent(overridden)));
        assertEquals("0", new String(Files.readAllBytes(overridden), StandardCharsets.UTF_8).trim());
        assertTrue(m.unregisterManaged(explicit.name));
    }

    /** 文件已经写出内容（不是刚建出来的空文件）；读不了当作还没写好 */
    private static boolean hasContent(Path file) {
        try {
            return Files.isRegularFile(file) && Files.size(file) > 0;
        } catch (IOException unreadable) {
            return false;
        }
    }

    /** 启动时把环境里 PYTHONDONTWRITEBYTECODE 的值写到 file 的伪服务器；override 非 null 时写进它自己的 env */
    private static McpServer envServer(String name, Path file, String override) {
        McpServer s = pidServer(name, file);
        s.args.set(2, EnvFakeMcpServer.class.getName());
        if (override != null) s.env.put("PYTHONDONTWRITEBYTECODE", override);
        return s;
    }

    @Test public void managedServerNamesMustBeNamespacedAndUnique() throws Exception {
        McpManager m = fresh();
        Path pidFile = tmp.getRoot().toPath().resolve("mcp.pid");
        McpServer plain = pidServer("plain", pidFile);
        assertTrue(m.registerManaged(plain, null, null).contains("必须以 plugin: 开头"));
        McpServer clashing = pidServer("plugin:demo:fake", pidFile);
        m.servers().add(clashing);
        McpServer duplicate = pidServer("plugin:demo:fake", pidFile);
        assertEquals("与已有 MCP 服务器重名: plugin:demo:fake", m.registerManaged(duplicate, null, null));
        assertFalse(m.isManaged(clashing.name));
        assertTrue(m.registerManaged(null, null, null).contains("缺少名字"));
    }

    /** 启动子进程之前按登记时的批准再核一次：没批准 / 批准被撤销 → 不启动，FAILED、原因说明白 */
    @Test public void managedStdioServerIsRecheckedBeforeItsProcessStarts() throws Exception {
        McpManager m = fresh();
        Path pidFile = tmp.getRoot().toPath().resolve("mcp.pid");
        McpServer managed = pidServer("plugin:demo:fake", pidFile);
        ProjectTrustStore store = ProjectTrustStore.load(tmp.newFolder("jar-trust").toPath());
        TrustedExecutable spec = TrustedExecutable.of(TrustedExecutable.TYPE_PLUGIN, "plugin:demo:mcp:fake", "user",
                managed.command, managed.args, managed.env, "",
                TrustedExecutable.referencedScripts(managed.command, managed.args, jar));   // 与被测代码同口径：命令、每个参数各一个词
        assertNull(m.registerManaged(managed, spec, store));

        m.ensureConnectedAsync(managed.name);
        assertTrue(await(15_000, () -> server(m, managed.name) != null
                && server(m, managed.name).state == McpServer.State.FAILED));
        assertTrue(server(m, managed.name).failReason, server(m, managed.name).failReason.contains("重新批准前不启动子进程"));
        assertFalse("没批准就没有子进程", Files.exists(pidFile));

        store.approve(spec);
        m.ensureConnectedAsync(managed.name);
        assertTrue("批准后连上", await(30_000, () -> server(m, managed.name) != null
                && server(m, managed.name).state == McpServer.State.CONNECTED));
        int pid = pid(pidFile);

        // 批准被撤销：下次连接（重连）时拦住
        assertTrue(store.remove(TrustedExecutable.TYPE_PLUGIN, spec.id));
        m.disconnect(managed.name);
        m.ensureConnectedAsync(managed.name);
        assertTrue(await(15_000, () -> server(m, managed.name) != null
                && server(m, managed.name).state == McpServer.State.FAILED));
        assertTrue("断开后旧子进程退出", await(15_000, () -> !ProcessCleanup.isAlive(pid)));
    }

    /** 用户在 mcp.json 里的服务器表照旧可改；托管服务器不影响它 */
    @Test public void userServersTableIsUnaffectedByManagedOnes() throws Exception {
        McpManager m = fresh();
        McpServer user = pidServer("user-server", tmp.getRoot().toPath().resolve("u.pid"));
        m.servers().add(user);
        m.registerManaged(pidServer("plugin:demo:fake", tmp.getRoot().toPath().resolve("m.pid")), null, null);
        assertEquals(Collections.singletonList(user), m.servers());
        assertEquals(2, m.allServers().size());
        m.servers().remove(user);
        assertEquals(1, m.allServers().size());
    }

    /** W8：所属插件的权限声明记录在连接前一并复核；同一份声明重复登记（重载时会发生）不掐断连接 */
    @Test public void managedServerIsHeldWhileThePluginsPermissionRecordIsUnapproved() throws Exception {
        McpManager m = fresh();
        Path pidFile = tmp.getRoot().toPath().resolve("mcp.pid");
        McpServer managed = pidServer("plugin:demo:fake", pidFile);
        ProjectTrustStore store = ProjectTrustStore.load(tmp.newFolder("jar-trust").toPath());
        TrustedExecutable spec = TrustedExecutable.of(TrustedExecutable.TYPE_PLUGIN, "plugin:demo:mcp:fake", "user",
                managed.command, managed.args, managed.env, "",
                TrustedExecutable.referencedScripts(managed.command, managed.args, jar));   // 与被测代码同口径：命令、每个参数各一个词
        TrustedExecutable permission = TrustedExecutable.of(TrustedExecutable.TYPE_PLUGIN, "plugin:demo:permissions",
                "user", "permissions {}", Collections.singletonList("declare"), Collections.<String, String>emptyMap(),
                jar.toString(), Collections.<java.nio.file.Path>emptyList());
        store.approve(spec);                           // 命令自己批准了
        assertNull(m.registerManaged(managed, spec, store, permission));

        m.ensureConnectedAsync(managed.name);
        assertTrue(await(15_000, () -> server(m, managed.name) != null
                && server(m, managed.name).state == McpServer.State.FAILED));
        assertTrue(server(m, managed.name).failReason,
                server(m, managed.name).failReason.contains("权限声明在批准之后发生了变化"));
        assertFalse("权限声明没批准就没有子进程", Files.exists(pidFile));

        store.approve(permission);
        m.ensureConnectedAsync(managed.name);
        assertTrue("批准后连上", await(30_000, () -> server(m, managed.name) != null
                && server(m, managed.name).state == McpServer.State.CONNECTED));

        TrustedExecutable sameDeclaration = TrustedExecutable.of(TrustedExecutable.TYPE_PLUGIN, "plugin:demo:permissions",
                "user", "permissions {}", Collections.singletonList("declare"), Collections.<String, String>emptyMap(),
                jar.toString(), Collections.<java.nio.file.Path>emptyList());
        assertNull(m.registerManaged(managed, spec, store, sameDeclaration));
        assertEquals("同一份声明重复登记：连接不动", McpServer.State.CONNECTED, server(m, managed.name).state);

        // 批准被撤销：重连时拦住
        assertTrue(store.remove(TrustedExecutable.TYPE_PLUGIN, permission.id));
        m.disconnect(managed.name);
        m.ensureConnectedAsync(managed.name);
        assertTrue(await(15_000, () -> server(m, managed.name) != null
                && server(m, managed.name).state == McpServer.State.FAILED));
        assertTrue(server(m, managed.name).failReason, server(m, managed.name).failReason.contains("权限声明"));
    }
}
