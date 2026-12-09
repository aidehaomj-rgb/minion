package com.minion.core.hooks;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.minion.core.security.ProjectTrustStore;
import com.minion.core.security.TrustedExecutable;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 2026-12-07 W6：插件 hook——来自插件包的 hooks/hooks.json，在插件目录里运行，信任规格记在用户级信任库（类型 plugin），
 * 没批准 / 批准后脚本变了都不执行；附到项目的 HookSystem 上之后与项目 hook 共用事件点。
 * 另：hook 进程现在挂进 Windows Job，它留在后台的子孙进程随它一起结束。
 */
public class HookSystemPluginTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static boolean windows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    private static String hooksJson(String event, String matcher, String command) {
        JsonObject hook = new JsonObject();
        hook.addProperty("type", "command");
        hook.addProperty("command", command);
        hook.addProperty("timeout", 10_000);
        JsonArray hooks = new JsonArray();
        hooks.add(hook);
        JsonObject group = new JsonObject();
        group.addProperty("matcher", matcher);
        group.add("hooks", hooks);
        JsonArray groups = new JsonArray();
        groups.add(group);
        JsonObject events = new JsonObject();
        events.add(event, groups);
        JsonObject root = new JsonObject();
        root.add("hooks", events);
        return root.toString();
    }

    /** 插件目录：hooks/mark.cmd 往当前目录写一个标记文件（证明进程的工作目录是插件目录） */
    private Path plugin(String markerLine) throws Exception {
        Path plugin = tmp.newFolder("plugin").toPath();
        write(plugin.resolve("hooks/hooks.json"),
                hooksJson(HookSystem.STOP, "", "${CLAUDE_PLUGIN_ROOT}\\mark.cmd"));
        write(plugin.resolve("mark.cmd"), "@echo off\r\n" + markerLine + "\r\n");
        return plugin;
    }

    private static void write(Path file, String content) throws Exception {
        Files.createDirectories(file.getParent());
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));
    }

    private static boolean waitFor(Path file) throws Exception {
        long deadline = System.currentTimeMillis() + 8000;
        while (System.currentTimeMillis() < deadline) {
            if (Files.exists(file)) return true;
            Thread.sleep(100);
        }
        return Files.exists(file);
    }

    @Test public void pluginHooksRunInThePluginDirectoryOnlyOnceApproved() throws Exception {
        if (!windows()) return;
        Path plugin = plugin("echo ok> \"%CD%\\ran.txt\"");
        HookSystem system = new HookSystem(tmp.newFolder("workspace").toPath());
        ProjectTrustStore store = ProjectTrustStore.load(tmp.newFolder("jar").toPath());
        List<HookSystem.PluginHook> hooks = HookSystem.parsePluginHooks(plugin, "demo", store);
        assertEquals(1, hooks.size());
        assertFalse(system.enabled());
        system.attachPluginHooks(hooks);
        assertTrue("附上插件 hook 后就算启用", system.enabled());
        assertTrue(system.matches(HookSystem.STOP, ""));
        assertFalse("没有 PreToolUse 的插件 hook", system.matches(HookSystem.PRE_TOOL_USE, "Bash"));
        assertTrue("变量换成了插件目录", hooks.get(0).command().equals(plugin.toAbsolutePath().normalize() + "\\mark.cmd"));

        // 没批准：不执行，回一句说明
        HookSystem.Outcome skipped = system.run(HookSystem.STOP, "", null);
        assertEquals(0, skipped.executed);
        assertTrue(skipped.systemMessage, skipped.systemMessage.contains("未重新批准前不执行"));
        assertFalse(Files.exists(plugin.resolve("ran.txt")));

        // 批准后：执行，工作目录是插件目录
        store.approve(hooks.get(0).spec());
        HookSystem.Outcome ran = system.run(HookSystem.STOP, "", null);
        assertEquals(1, ran.executed);
        assertFalse(ran.blocked);
        assertTrue("标记文件落在插件目录里", waitFor(plugin.resolve("ran.txt")));

        // 批准后脚本内容变了：指纹对不上，又不执行了
        Files.delete(plugin.resolve("ran.txt"));
        write(plugin.resolve("mark.cmd"), "@echo off\r\necho changed> \"%CD%\\ran.txt\"\r\n");
        HookSystem.Outcome changed = system.run(HookSystem.STOP, "", null);
        assertEquals(0, changed.executed);
        assertFalse("变了内容的脚本不执行", Files.exists(plugin.resolve("ran.txt")));
    }

    /**
     * 审计 P1 #11：插件 hook 挂着所属插件的权限声明——权限批准被撤销之后，已经附着的 hook 不再执行。
     * 以前只在装载时看一次，之后凭自己那条批准一直跑到下次重载（脚本工具 / MCP 早就按这个口径逐次复核）
     */
    @Test public void aPluginHookStopsOnceThePluginsPermissionApprovalIsRevoked() throws Exception {
        if (!windows()) return;
        Path plugin = plugin("echo ok> \"%CD%\\ran.txt\"");
        HookSystem system = new HookSystem(tmp.newFolder("workspace").toPath());
        ProjectTrustStore store = ProjectTrustStore.load(tmp.newFolder("jar").toPath());
        List<HookSystem.PluginHook> hooks = HookSystem.parsePluginHooks(plugin, "demo", store);
        TrustedExecutable permission = TrustedExecutable.of(TrustedExecutable.TYPE_PLUGIN,
                com.minion.core.plugins.PluginPermissions.id("demo"), "user", "permissions declare",
                java.util.Collections.singletonList("declare"), java.util.Collections.<String, String>emptyMap(),
                plugin.toAbsolutePath().normalize().toString(), java.util.Collections.<Path>emptyList());
        hooks.get(0).bindPermission(permission);
        system.attachPluginHooks(hooks);
        store.approve(hooks.get(0).spec());
        store.approve(permission);
        assertEquals("权限声明与 hook 都批准着：执行", 1, system.run(HookSystem.STOP, "", null).executed);

        // 只撤销插件权限声明的批准（hook 自己的批准没动）：不再执行
        assertTrue(store.remove(permission.type, permission.id));
        Files.delete(plugin.resolve("ran.txt"));
        HookSystem.Outcome revoked = system.run(HookSystem.STOP, "", null);
        assertEquals("权限批准撤销后 hook 不再执行", 0, revoked.executed);
        assertTrue(revoked.systemMessage, revoked.systemMessage.contains("权限声明已撤销"));
        assertFalse(Files.exists(plugin.resolve("ran.txt")));
        assertTrue("hook 自己的批准还在", store.isTrusted(hooks.get(0).spec()));
    }

    /** 装配方关掉信任复核时（trust.store.v2=false）不带信任库：执行前那道复核一并跳过，不用批准就执行 */
    @Test public void pluginHookWithoutTrustStoreRunsUnchecked() throws Exception {
        if (!windows()) return;
        Path plugin = plugin("echo ok> \"%CD%\\ran.txt\"");
        HookSystem system = new HookSystem(tmp.newFolder("workspace").toPath());
        system.attachPluginHooks(HookSystem.parsePluginHooks(plugin, "demo", null));
        assertEquals(1, system.run(HookSystem.STOP, "", null).executed);
        assertTrue(waitFor(plugin.resolve("ran.txt")));
    }

    /** 信任规格：类型 plugin、编号带插件名、作用域 user、根为插件目录；同一份声明指纹稳定，换了目录就不同 */
    @Test public void pluginHookFingerprintCoversPluginDirAndScriptContent() throws Exception {
        Path plugin = plugin("rem ok");
        ProjectTrustStore store = ProjectTrustStore.load(tmp.newFolder("jar").toPath());
        HookSystem.PluginHook first = HookSystem.parsePluginHooks(plugin, "demo", store).get(0);
        TrustedExecutable spec = first.spec();
        assertEquals(TrustedExecutable.TYPE_PLUGIN, spec.type);
        assertTrue(spec.id, spec.id.startsWith("plugin:demo:hook:"));
        assertEquals("user", spec.scope);
        assertEquals(plugin.toAbsolutePath().normalize().toString(), spec.cwd);
        assertEquals("mark.cmd", spec.referencedScripts.get(0).getFileName().toString());
        assertEquals(spec.fingerprint(), HookSystem.parsePluginHooks(plugin, "demo", store).get(0).spec().fingerprint());
        String before = spec.fingerprint();
        write(plugin.resolve("mark.cmd"), "@echo off\r\nrem touched\r\n");
        assertNotEquals("脚本内容在指纹里", before, HookSystem.parsePluginHooks(plugin, "demo", store).get(0).spec().fingerprint());

        // 项目 hook 的指纹口径没变：W6 之前批准过的项目 hook 继续有效（落盘的指纹 = 旧公式算出来的）
        Path workspace = tmp.newFolder("ws").toPath();
        write(workspace.resolve(".minion/cc-hooks.json"), hooksJson(HookSystem.STOP, "", "echo legacy"));
        ProjectTrustStore projectStore = ProjectTrustStore.load(workspace);
        HookSystem project = new HookSystem(workspace);
        project.attachTrustStore(projectStore);
        project.approve(TrustedExecutable.sha256Hex(Files.readAllBytes(workspace.resolve(".minion/cc-hooks.json"))));
        TrustedExecutable legacy = TrustedExecutable.of(TrustedExecutable.TYPE_HOOK,
                TrustedExecutable.shortId("Stop||echo legacy"), "project", "echo legacy",
                java.util.Collections.<String>emptyList(), java.util.Collections.<String, String>emptyMap(),
                workspace.toAbsolutePath().normalize().toString(),
                TrustedExecutable.referencedScripts("echo legacy", workspace));
        assertEquals(1, projectStore.entries().get("hook").size());
        assertEquals(legacy.fingerprint(),
                projectStore.entries().get("hook").get(TrustedExecutable.shortId("Stop||echo legacy")).fingerprint);
    }

    /** 摘掉插件 hook：事件不再匹配 */
    @Test public void detachingPluginHooksStopsThem() throws Exception {
        Path plugin = plugin("rem ok");
        ProjectTrustStore store = ProjectTrustStore.load(tmp.newFolder("jar").toPath());
        HookSystem system = new HookSystem(tmp.newFolder("workspace").toPath());
        system.attachPluginHooks(HookSystem.parsePluginHooks(plugin, "demo", store));
        assertTrue(system.matches(HookSystem.STOP, ""));
        system.attachPluginHooks(Arrays.<HookSystem.PluginHook>asList());
        assertFalse(system.enabled());
        assertFalse(system.matches(HookSystem.STOP, ""));
        assertEquals(HookSystem.Outcome.PASS.executed, system.run(HookSystem.STOP, "", null).executed);
    }

    /**
     * hook 留在后台的子孙进程随它一起结束：hook 用 start /b 拉起一个改了名的 ping（跑 60 秒）就退出。
     * 以前 hook 进程不挂 Job，这个 ping 会一直跑到自己结束。
     */
    @Test public void backgroundChildrenLeftByAHookDieWithIt() throws Exception {
        if (!windows()) return;
        String systemRoot = System.getenv("SystemRoot");
        Path ping = Paths.get(systemRoot == null ? "C:\\Windows" : systemRoot, "System32", "ping.exe");
        if (!Files.isRegularFile(ping)) return;
        String exeName = "hookleak" + System.nanoTime() + ".exe";
        Path leak = tmp.getRoot().toPath().resolve(exeName);
        Files.copy(ping, leak);
        try {
            Path plugin = tmp.newFolder("plugin").toPath();
            write(plugin.resolve("hooks/hooks.json"), hooksJson(HookSystem.STOP, "",
                    "start /b \"\" \"" + leak + "\" -n 60 127.0.0.1"));
            ProjectTrustStore store = ProjectTrustStore.load(tmp.newFolder("jar").toPath());
            List<HookSystem.PluginHook> hooks = HookSystem.parsePluginHooks(plugin, "demo", store);
            store.approve(hooks.get(0).spec());
            HookSystem system = new HookSystem(tmp.newFolder("workspace").toPath());
            system.attachPluginHooks(hooks);
            assertEquals(1, system.run(HookSystem.STOP, "", null).executed);
            long deadline = System.currentTimeMillis() + 8000;
            while (System.currentTimeMillis() < deadline && running(exeName)) Thread.sleep(200);
            assertFalse("hook 退出后它拉起的后台进程不应还在", running(exeName));
        } finally {
            new ProcessBuilder("taskkill", "/IM", exeName, "/F").redirectErrorStream(true).start().waitFor();
        }
    }

    /** 进程是否还在。必须用 CSV：默认表格把超过 25 个字符的进程名截断，按全名 contains 永远查不到 */
    private static boolean running(String exeName) throws Exception {
        Process p = new ProcessBuilder("tasklist", "/FI", "IMAGENAME eq " + exeName, "/FO", "CSV", "/NH")
                .redirectErrorStream(true).start();
        String out;
        try (java.io.InputStream in = p.getInputStream()) {
            java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
            byte[] b = new byte[4096];
            int n;
            while ((n = in.read(b)) >= 0) buffer.write(b, 0, n);
            out = new String(buffer.toByteArray(), java.nio.charset.Charset.defaultCharset());
        }
        p.waitFor();
        return out.contains("\"" + exeName + "\"");
    }
}
