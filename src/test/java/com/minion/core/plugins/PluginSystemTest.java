package com.minion.core.plugins;

import com.minion.core.security.ProjectTrustStore;
import com.minion.core.skills.Skill;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

/**
 * v2.4 §7.2 Plugins 验收：本地目录市场安装→启用→技能/命令生效；禁用完全消失；
 * 版本升级缓存隔离；缺依赖失败保留旧版本；未信任声明不执行（§10.9）。
 */
public class PluginSystemTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private Path dir(String... path) throws Exception {
        Path p = tmp.getRoot().toPath();
        for (String s : path) p = p.resolve(s);
        Files.createDirectories(p);
        return p;
    }

    private void write(Path file, String content) throws Exception {
        Files.createDirectories(file.getParent());
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));
    }

    /** 造一个本地市场插件（manifest+技能+命令+hook 声明） */
    private Path marketWithPlugin(String marketName, String plugin, String version,
            String hookCommand, String... extraDeps) throws Exception {
        Path pluginDir = dir("market-" + marketName, plugin);
        write(pluginDir.resolve(".minion-plugin/plugin.json"),
                "{\"name\":\"" + plugin + "\",\"version\":\"" + version + "\",\"description\":\"测试插件\""
                + (extraDeps.length > 0 ? ",\"dependencies\":{\"" + extraDeps[0] + "\":\"*\"}" : "") + "}");
        write(pluginDir.resolve("skills/inner/SKILL.md"),
                "---\nname: inner\ndescription: " + plugin + " 内置技能\n---\n内置技能正文");
        write(pluginDir.resolve("commands/deploy.md"), "执行部署：按项目 README 步骤");
        write(pluginDir.resolve("agents/office-worker.md"),
                "---\nname: office-worker\ndescription: 文档处理\ntools: Read,Document,Write\nmodel: inherit\n---\n只处理文档任务");
        if (hookCommand != null)
            write(pluginDir.resolve("hooks/hooks.json"),
                    "{\"hooks\":{\"Stop\":[{\"matcher\":\"\",\"hooks\":[{\"type\":\"command\","
                            + "\"command\":\"" + hookCommand + "\"}]}]}}");
        return pluginDir;
    }

    private PluginMarketplace marketplace(Path jarDir, String marketDir) throws Exception {
        PluginMarketplace m = new PluginMarketplace(jarDir);
        m.add("local", "directory", marketDir);
        return m;
    }

    /** 安装→启用→技能/命令装载生效（SOURCE_PLUGIN 默认禁 shell） */
    @Test public void installEnableLoadEffective() throws Exception {
        Path jarDir = dir("jar");
        marketWithPlugin("m1", "demo", "1.0.0", null);
        PluginInstaller installer = new PluginInstaller(jarDir,
                marketplace(jarDir, tmp.getRoot().toPath().resolve("market-m1").toString()));

        String result = installer.install("demo");
        assertTrue(result, result.contains("已安装 demo@1.0.0"));
        // 版本化缓存目录
        assertEquals(1, installer.installed().size());
        assertTrue(installer.installed().get(0).cacheDir.toString().contains("demo")
                && installer.installed().get(0).cacheDir.toString().contains("1.0.0"));
        assertTrue(installer.installed().get(0).enabled);

        PluginLoader loader = new PluginLoader(installer, ProjectTrustStore.load(jarDir));
        PluginLoader.Runtime runtime = loader.loadEnabled();
        assertEquals(1, runtime.skills.size());
        assertEquals("inner", runtime.skills.get(0).name);
        assertEquals(Skill.SOURCE_PLUGIN, runtime.skills.get(0).source);
        assertFalse("插件技能默认禁内联 shell", runtime.skills.get(0).shellInjectionAllowed());
        assertEquals(1, runtime.commands.size());
        assertEquals("deploy", runtime.commands.get(0).name);
        assertTrue(runtime.commands.get(0).promptBody.contains("部署"));
        assertEquals(1,runtime.agents.size());
        assertEquals("office-worker",runtime.agents.get(0).name);
        assertEquals("Read,Document,Write",runtime.agents.get(0).tools);
        assertTrue(runtime.pendingTrust.isEmpty());
    }

    /** 禁用后完全消失（loadEnabled 不再装载） */
    @Test public void disableRemovesEverything() throws Exception {
        Path jarDir = dir("jar2");
        marketWithPlugin("m2", "demo", "1.0.0", null);
        PluginInstaller installer = new PluginInstaller(jarDir,
                marketplace(jarDir, tmp.getRoot().toPath().resolve("market-m2").toString()));
        installer.install("demo");
        assertTrue(installer.setEnabled("demo", false).contains("已停用"));

        PluginLoader loader = new PluginLoader(installer, ProjectTrustStore.load(jarDir));
        PluginLoader.Runtime runtime = loader.loadEnabled();
        assertTrue("禁用=技能完全消失", runtime.skills.isEmpty());
        assertTrue("禁用=命令完全消失", runtime.commands.isEmpty());
        assertTrue("禁用=子Agent定义完全消失",runtime.agents.isEmpty());
        assertFalse(installer.installed().get(0).enabled);
    }

    /** 版本升级缓存隔离 + 回退到旧版本 */
    @Test public void versionUpgradeIsolationAndRollback() throws Exception {
        Path jarDir = dir("jar3");
        Path pluginDir = marketWithPlugin("m3", "demo", "1.0.0", null);
        PluginInstaller installer = new PluginInstaller(jarDir,
                marketplace(jarDir, pluginDir.getParent().toString()));
        installer.install("demo");

        // 市场升级到 2.0.0
        write(pluginDir.resolve(".minion-plugin/plugin.json"),
                "{\"name\":\"demo\",\"version\":\"2.0.0\",\"description\":\"测试插件 v2\"}");
        installer.install("demo");
        PluginInstaller.Installed current = installer.installed().get(0);
        assertEquals("2.0.0", current.version);
        assertTrue("旧版本目录保留（缓存隔离）",
                Files.isDirectory(current.cacheDir.getParent().resolve("1.0.0")));

        // 回退 2.0.0 → 1.0.0
        assertTrue(installer.rollback("demo").contains("1.0.0"));
        assertEquals("1.0.0", installer.installed().get(0).version);
    }

    /** 缺依赖：安装失败并保留旧版本（禁止联网解析） */
    @Test public void missingDependencyFailsKeepsOld() throws Exception {
        Path jarDir = dir("jar4");
        Path pluginDir = marketWithPlugin("m4", "demo", "1.0.0", null, "nonexistent-dep-x");
        PluginInstaller installer = new PluginInstaller(jarDir,
                marketplace(jarDir, pluginDir.getParent().toString()));

        String failed = installer.install("demo");
        assertTrue(failed, failed.contains("缺少依赖 nonexistent-dep-x"));
        assertTrue("失败不半安装", installer.installed().isEmpty());

        // 旧版本在装的插件升级缺依赖 → 保留旧版本
        write(pluginDir.resolve(".minion-plugin/plugin.json"),
                "{\"name\":\"demo\",\"version\":\"1.0.0\",\"description\":\"无依赖\"}");
        installer.install("demo");
        write(pluginDir.resolve(".minion-plugin/plugin.json"),
                "{\"name\":\"demo\",\"version\":\"2.0.0\",\"dependencies\":{\"ghost\":\"*\"}}");
        String upgradeFailed = installer.install("demo");
        assertTrue(upgradeFailed, upgradeFailed.contains("缺少依赖 ghost"));
        assertEquals("旧版本保留", "1.0.0", installer.installed().get(0).version);
    }

    /**
     * 没有执行接线的声明（statusLine / lsp）从能力补齐 WP17 起按不支持明确拒绝：装不上（错误码 plugin.unsupported）。
     * 以前是装上是健康的、装载了、只在清单里列一句「不支持」。
     * hook 有执行接线（2026-12-07 W6）：没批准就不进 hooks、逐条记入 pendingTrust——信任状态不会让它自己执行。
     */
    @Test public void unsupportedDeclarationsAreRefusedAndUnapprovedHooksNeverExecute() throws Exception {
        Path jarDir = dir("jar5");
        marketWithPlugin("m5", "demo", "1.0.0", "cmd /c echo status");
        Path withStatusLine = dir("market-m5", "statusdemo");
        write(withStatusLine.resolve(".minion-plugin/plugin.json"),
                "{\"name\":\"statusdemo\",\"version\":\"1.0.0\",\"description\":\"d\",\"statusLine\":\"echo hi\"}");
        PluginInstaller installer = new PluginInstaller(jarDir,
                marketplace(jarDir, tmp.getRoot().toPath().resolve("market-m5").toString()));

        String refused = installer.install("statusdemo");
        assertFalse(refused, refused.startsWith("已安装"));
        assertTrue(refused, refused.contains("[plugin.unsupported]") && refused.contains("statusLine") && refused.contains("已保留原版本"));

        assertTrue(installer.install("demo").startsWith("已安装 demo@1.0.0"));
        PluginLoader loader = new PluginLoader(installer, ProjectTrustStore.load(jarDir));
        PluginLoader.Runtime runtime = loader.loadEnabled();
        assertEquals(1, runtime.skills.size());
        assertTrue("没批准的 hook 不会被附着", runtime.hooks.isEmpty());
        assertEquals("没批准的 hook 逐条记入 pendingTrust", 1, runtime.pendingTrust.size());
        assertTrue(runtime.pendingTrust.get(0), runtime.pendingTrust.get(0).contains("cmd /c echo status"));
        assertTrue(runtime.pendingTrust.get(0), runtime.pendingTrust.get(0).contains("/plugin approve demo"));
        assertEquals("只有 demo 装上了", 1, installer.installed().size());
    }

    /**
     * 审计 P1 #15：锁文件写不进去 → 整个安装回滚，旧版本目录必须还在。
     * 以前先删备份再写锁：同一个版本重装时，回滚把新目录删掉之后备份已经没了，旧版本无处可恢复。
     */
    @Test public void aFailedLockWriteKeepsThePreviousVersion() throws Exception {
        Path jarDir = dir("jar-lockfail");
        Path pluginDir = marketWithPlugin("m-lock", "demo", "1.0.0", null);
        PluginInstaller installer = new PluginInstaller(jarDir, marketplace(jarDir, pluginDir.getParent().toString()));
        installer.install("demo");
        Path cache = installer.installed().get(0).cacheDir;
        assertEquals("1.0.0", installer.installed().get(0).version);

        // 锁文件写不进去：它的位置被换成一个同名目录。同一个版本再装一次
        blockTheLockFile(installer);
        String failed = installer.install("demo");
        assertTrue(failed, failed.startsWith("安装失败"));
        assertTrue("旧版本目录还在: " + cache, Files.isDirectory(cache));
        assertEquals("安装记录还是 1.0.0", "1.0.0", installer.installed().get(0).version);
    }

    /**
     * 审计 P1 #15：安装记录读不出来时不开工，更不能在回滚时把它删掉。
     * 以前读不出来也当成“不存在”，事务失败时直接把读不出来的那份文件删了。
     */
    @Test public void anUnreadableInstallRecordIsLeftAloneWhenTheInstallFails() throws Exception {
        Path jarDir = dir("jar-unreadable");
        Path pluginDir = marketWithPlugin("m-unreadable", "demo", "1.0.0", null);
        PluginInstaller installer = new PluginInstaller(jarDir, marketplace(jarDir, pluginDir.getParent().toString()));
        installer.install("demo");
        Path cache = installer.installed().get(0).cacheDir;
        Path record = installer.lockFile().resolveSibling("installed_plugins.json");
        java.nio.file.attribute.AclFileAttributeView acl =
                Files.getFileAttributeView(record, java.nio.file.attribute.AclFileAttributeView.class);
        Assume.assumeTrue("这台机器的文件系统不支持 ACL，跳过", acl != null);
        java.nio.file.attribute.UserPrincipal owner = acl.getOwner();
        java.util.List<java.nio.file.attribute.AclEntry> original = acl.getAcl();
        String failed;
        try {
            acl.setAcl(java.util.Collections.singletonList(java.nio.file.attribute.AclEntry.newBuilder()
                    .setType(java.nio.file.attribute.AclEntryType.DENY).setPrincipal(owner)
                    .setPermissions(java.nio.file.attribute.AclEntryPermission.READ_DATA).build()));
            assertTrue("准备：安装记录已经读不出来", unreadable(record));
            blockTheLockFile(installer);   // 让事务走到最后一步失败
            failed = installer.install("demo");
        } finally {
            acl.setAcl(original);   // 恢复权限，临时目录才清得掉，断言也才读得了
        }
        assertTrue(failed, failed.startsWith("安装失败"));
        assertTrue("安装记录不能被回滚删掉", Files.exists(record));
        assertEquals("1.0.0", installer.installed().get(0).version);
        assertTrue(Files.isDirectory(cache));
    }

    /** 让锁文件写不进去：把它换成一个同名目录（PluginLock.write 的临时文件挪不过去） */
    private static void blockTheLockFile(PluginInstaller installer) throws Exception {
        Files.delete(installer.lockFile());
        Files.createDirectories(installer.lockFile());
    }

    private static boolean unreadable(Path file) {
        try { Files.readAllBytes(file); return false; }
        catch (java.io.IOException denied) { return true; }
    }

    /** 审计 P1 #11：装载时把所属插件的权限声明挂到每条已批准的 hook 上（执行前逐次复核用） */
    @Test public void approvedHooksCarryThePluginsPermissionSpec() throws Exception {
        Path jarDir = dir("jar-hooks");
        Path pluginDir = marketWithPlugin("m-hooks", "demo", "1.0.0", "cmd /c echo hook");
        write(pluginDir.resolve(".minion-plugin/plugin.json"),
                "{\"name\":\"demo\",\"version\":\"1.0.0\",\"description\":\"带权限声明\","
                        + "\"permissions\":{\"fsRead\":[\"workspace\"],\"fsWrite\":[],\"network\":[]}}");
        PluginInstaller installer = new PluginInstaller(jarDir, marketplace(jarDir, pluginDir.getParent().toString()));
        installer.install("demo");
        ProjectTrustStore store = ProjectTrustStore.load(jarDir);
        PluginLoader loader = new PluginLoader(installer, store);
        PluginLoader.Runtime first = loader.loadEnabled();
        assertTrue("权限声明没批准时 hook 不附着", first.hooks.isEmpty());
        for (PluginLoader.Approval a : first.approvals) store.approve(a.spec);
        PluginLoader.Runtime runtime = loader.loadEnabled();
        assertEquals(1, runtime.hooks.size());
        assertNotNull("hook 挂着所属插件的权限声明", runtime.hooks.get(0).permissionSpec());
        assertEquals(PluginPermissions.id("demo"), runtime.hooks.get(0).permissionSpec().id);
    }

    /** manifest 缺失：目录约定推断（name=目录名，version=0.0.0） */
    @Test public void manifestOptionalByConvention() throws Exception {
        Path pluginDir = dir("market-m6", "conventional");
        write(pluginDir.resolve("skills/x/SKILL.md"), "---\nname: x\ndescription: 约定技能\n---\n内容");
        PluginManifest m = PluginManifest.load(pluginDir);
        assertEquals("conventional", m.name);
        assertEquals("0.0.0", m.version);
        assertTrue(m.dependencies.isEmpty());
    }

    /** 在线源（github/url/npm）剔除：登记被拒或读回不含 */
    @Test public void onlineSourcesRejected() throws Exception {
        Path jarDir = dir("jar7");
        PluginMarketplace m = new PluginMarketplace(jarDir);
        m.add("web", "github", "https://github.com/x/y");
        assertTrue("github 源登记后读回剔除", m.known().isEmpty());
        // 2026-12-03：git 源里的公共托管站点同样不接受（内网市场只认内网 git 服务器）
        assertTrue(m.add("web2", "git", "https://github.com/x/y.git").contains("在线源不接受"));
        assertTrue(m.add("web3", "git", "git@gitlab.com:grp/rep.git").contains("在线源不接受"));
        assertTrue(m.known().isEmpty());
    }

    /** 2026-12-03：git 源接入——登记时浅克隆到缓存，之后按 directory 一样列出 / 安装；update 做 pull；remove 删缓存 */
    @Test public void gitMarketIsClonedListedInstalledAndUpdated() throws Exception {
        Path source = dir("git-source");   // 用本地裸仓库模拟内网 git 服务器（file 路径克隆）
        com.minion.core.tools.dev.GitCommand.run(source, java.util.Arrays.asList("init", "-q"), 20000, 1024);
        com.minion.core.tools.dev.GitCommand.run(source, java.util.Arrays.asList("-c", "user.name=t", "-c", "user.email=t@invalid", "commit", "--allow-empty", "-m", "init"), 20000, 1024);
        Path pluginDir = marketWithPlugin("gitm", "demo", "1.0.0", null);
        // 把插件目录搬进源仓库根（市场 = 仓库根下的插件子目录）
        copy(pluginDir, source.resolve("demo"));
        com.minion.core.tools.dev.GitCommand.run(source, java.util.Arrays.asList("add", "-A"), 20000, 1024);
        com.minion.core.tools.dev.GitCommand.run(source, java.util.Arrays.asList("-c", "user.name=t", "-c", "user.email=t@invalid", "commit", "-q", "-m", "demo 1.0.0"), 20000, 1024);

        Path jarDir = dir("jar-git");
        PluginMarketplace m = new PluginMarketplace(jarDir);
        String added = m.add("intranet", "git", source.toAbsolutePath().toString());
        assertTrue(added, added.contains("已登记市场 intranet（git"));
        PluginMarketplace.Source git = m.known().get(0);
        assertEquals("git", git.type);
        assertNotNull("git 市场解析出克隆缓存目录", git.dir);
        assertEquals(1, m.listPlugins(git).size());
        assertEquals("demo", m.find("demo").name);
        assertTrue("缓存不是源目录本身（克隆出来的）", !git.dir.toAbsolutePath().equals(source.toAbsolutePath()));

        // 源仓库升级到 1.1.0：update 拉到新版本
        write(source.resolve("demo/.minion-plugin/plugin.json"),
                "{\"name\":\"demo\",\"version\":\"1.1.0\",\"description\":\"测试插件\"}");
        com.minion.core.tools.dev.GitCommand.run(source, java.util.Arrays.asList("add", "-A"), 20000, 1024);
        com.minion.core.tools.dev.GitCommand.run(source, java.util.Arrays.asList("-c", "user.name=t", "-c", "user.email=t@invalid", "commit", "-q", "-m", "demo 1.1.0"), 20000, 1024);
        assertTrue(m.update("intranet"), m.update("intranet").contains("已更新市场"));
        assertEquals("1.1.0", m.find("demo").version);
        assertTrue(m.add("local", "directory", pluginDir.toString()).contains("已登记"));
        assertTrue("非 git 市场不能 update", m.update("local").contains("不是 git 源"));
        assertEquals("未登记的市场", "未找到市场: nowhere", m.update("nowhere"));
        assertTrue(m.remove("local").contains("已移除"));

        PluginInstaller installer = new PluginInstaller(jarDir, m);
        assertTrue(installer.install("demo"), installer.install("demo").contains("demo"));

        assertTrue(m.remove("intranet").contains("已移除"));
        assertTrue("移除时克隆缓存一并删", !Files.exists(git.dir));
        assertTrue(m.known().isEmpty());
        // 克隆不了的地址：登记失败、不留下半截记录
        assertTrue(m.add("broken", "git", source.resolve("does-not-exist").toAbsolutePath().toString()).contains("克隆失败"));
        assertTrue(m.known().isEmpty());
    }

    private static void copy(Path from, Path to) throws Exception {
        Files.createDirectories(to);
        try (java.nio.file.DirectoryStream<Path> stream = Files.newDirectoryStream(from)) {
            for (Path p : stream) {
                if (Files.isDirectory(p)) copy(p, to.resolve(p.getFileName()));
                else Files.copy(p, to.resolve(p.getFileName()));
            }
        }
    }
}
