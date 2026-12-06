package com.minion.core.plugins;

import com.minion.core.security.ProjectTrustStore;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

/** 插件安装的版本、完整性、fail-closed 与健康报告回归。 */
public class PluginSecurityRegressionTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private Path dir(String... parts) throws Exception {
        Path path = tmp.getRoot().toPath();
        for (String part : parts) path = path.resolve(part);
        Files.createDirectories(path);
        return path;
    }

    private void write(Path path, String value) throws Exception {
        Files.createDirectories(path.getParent());
        Files.write(path, value.getBytes(StandardCharsets.UTF_8));
    }

    private PluginMarketplace market(Path jar, Path root) {
        PluginMarketplace market = new PluginMarketplace(jar);
        assertTrue(market.add("local", "directory", root.toString()).contains("已登记"));
        return market;
    }

    @Test public void dependencyConstraintIsCheckedAgainstLocalVersion() throws Exception {
        Path jar = dir("jar"), root = dir("market"), demo = dir("market", "demo"), dep = dir("market", "base");
        write(demo.resolve(".minion-plugin/plugin.json"),
                "{\"name\":\"demo\",\"version\":\"1.0.0\",\"dependencies\":{\"base\":\"^2.0.0\"}}");
        write(dep.resolve(".minion-plugin/plugin.json"), "{\"name\":\"base\",\"version\":\"1.9.0\"}");
        PluginInstaller installer = new PluginInstaller(jar, market(jar, root));
        String failed = installer.install("demo");
        assertTrue(failed, failed.contains("不满足约束 ^2.0.0"));
        assertTrue(installer.installed().isEmpty());

        write(dep.resolve(".minion-plugin/plugin.json"), "{\"name\":\"base\",\"version\":\"2.4.0\"}");
        assertTrue(installer.install("demo"), installer.install("demo").contains("健康检查通过"));
        assertTrue(installer.health("demo").healthy());
    }

    @Test public void semanticVersionRangesCoverCaretTildeAndComparisons() {
        assertTrue(PluginVersion.satisfies("2.4.1", "^2.0.0"));
        assertFalse(PluginVersion.satisfies("3.0.0", "^2.0.0"));
        assertTrue(PluginVersion.satisfies("0.2.9", "^0.2.3"));
        assertFalse(PluginVersion.satisfies("0.3.0", "^0.2.3"));
        assertTrue(PluginVersion.satisfies("1.2.9", "~1.2.3"));
        assertFalse(PluginVersion.satisfies("1.3.0", "~1.2.3"));
        assertTrue(PluginVersion.satisfies("1.5.0", ">=1.2.0 <2.0.0"));
        assertTrue(PluginVersion.satisfies("1.9.0", "1.x"));
        assertFalse(PluginVersion.satisfies("2.0.0", "1.x"));
        assertTrue(PluginVersion.satisfies("1.2.9", "1.2.*"));
        assertFalse(PluginVersion.satisfies("1.3.0", "1.2.*"));
        assertTrue(PluginVersion.satisfies("2.0.0", "1.x || ^2.0.0"));
        assertTrue(PluginVersion.satisfies("2.0.0", "1.0.0 || ^2.0.0"));
        assertTrue(PluginVersion.satisfies("1.0.0-beta.2", "*"));
        assertTrue(PluginVersion.compare("1.0.0", "1.0.0-beta.2") > 0);
    }

    @Test public void integrityFailureKeepsPreviousVersionUntouched() throws Exception {
        Path jar = dir("jar2"), root = dir("market2"), demo = dir("market2", "demo");
        write(demo.resolve("commands/run.md"), "hello");
        write(demo.resolve(".minion-plugin/plugin.json"),
                "{\"name\":\"demo\",\"version\":\"1.0.0\",\"integrity\":{\"commands/run.md\":"
                        + "\"2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824\"}}");
        PluginInstaller installer = new PluginInstaller(jar, market(jar, root));
        assertTrue(installer.install("demo").contains("健康检查通过"));
        Path installedFile = installer.installed().get(0).cacheDir.resolve("commands/run.md");
        assertEquals("hello", new String(Files.readAllBytes(installedFile), StandardCharsets.UTF_8));

        write(demo.resolve("commands/run.md"), "tampered");
        String failed = installer.install("demo");
        assertTrue(failed, failed.contains("SHA-256 不匹配"));
        assertEquals("hello", new String(Files.readAllBytes(installedFile), StandardCharsets.UTF_8));
        assertTrue(installer.health("demo").healthy());
    }

    @Test public void tamperedInstalledPackageIsReportedAndNotLoaded() throws Exception {
        Path jar = dir("jar3"), root = dir("market3"), demo = dir("market3", "demo");
        write(demo.resolve("skills/x/SKILL.md"), "---\nname: x\ndescription: x\n---\nbody");
        write(demo.resolve(".minion-plugin/plugin.json"),
                "{\"name\":\"demo\",\"version\":\"1.0.0\",\"integrity\":{\"skills/x/SKILL.md\":"
                        + "\"2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824\"}}");
        PluginInstaller installer = new PluginInstaller(jar, market(jar, root));
        // 源摘要不匹配也不能安装。
        assertTrue(installer.install("demo").contains("SHA-256 不匹配"));
        String actual = sha256(demo.resolve("skills/x/SKILL.md"));
        write(demo.resolve(".minion-plugin/plugin.json"),
                "{\"name\":\"demo\",\"version\":\"1.0.0\",\"integrity\":{\"skills/x/SKILL.md\":\"" + actual + "\"}}");
        assertTrue(installer.install("demo").contains("健康检查通过"));
        write(installer.installed().get(0).cacheDir.resolve("skills/x/SKILL.md"), "tampered");
        assertFalse(installer.health("demo").healthy());
        PluginLoader.Runtime runtime = new PluginLoader(installer, ProjectTrustStore.load(jar)).loadEnabled();
        assertTrue(runtime.skills.isEmpty());
        assertEquals(1, runtime.loadIssues.size());
        assertTrue(runtime.loadIssues.get(0).contains("SHA-256 不匹配"));
    }

    @Test public void integrityPathCannotEscapePackage() throws Exception {
        Path jar = dir("jar4"), root = dir("market4"), demo = dir("market4", "demo");
        write(root.resolve("outside.txt"), "outside");
        write(demo.resolve(".minion-plugin/plugin.json"),
                "{\"name\":\"demo\",\"version\":\"1.0.0\",\"integrity\":{\"../outside.txt\":"
                        + "\"2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824\"}}");
        PluginInstaller installer = new PluginInstaller(jar, market(jar, root));
        String result = installer.install("demo");
        assertTrue(result, result.contains("路径越界"));
        assertTrue(installer.installed().isEmpty());
    }

    private static String sha256(Path file) throws Exception {
        java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
        byte[] hash = digest.digest(Files.readAllBytes(file));
        StringBuilder out = new StringBuilder();
        for (byte b : hash) out.append(String.format("%02x", b & 0xff));
        return out.toString();
    }
}
