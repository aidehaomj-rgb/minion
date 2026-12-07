package com.minion.gui.session;

import com.minion.core.plugins.PluginInstaller;
import com.minion.core.plugins.PluginLoader;
import com.minion.core.plugins.PluginMarketplace;
import com.minion.core.security.ProjectTrustStore;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

/**
 * 2026-12-07 内网效能升级 W8：/plugin list 里每个插件行后面写出它的权限声明（批没批准都写），
 * 没声明 permissions 的插件不写这一行。
 */
public class PluginPermissionListingTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static void write(Path file, String content) throws Exception {
        Files.createDirectories(file.getParent());
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));
    }

    @Test public void listShowsThePermissionDeclarationOfEachPlugin() throws Exception {
        Path jar = tmp.newFolder("jar").toPath(), market = tmp.newFolder("market").toPath();
        write(market.resolve("demo/.minion-plugin/plugin.json"), "{\"name\":\"demo\",\"version\":\"1.0.0\","
                + "\"description\":\"带权限声明\",\"permissions\":{\"fsRead\":[\"workspace\"],\"fsWrite\":[],"
                + "\"exec\":true,\"network\":[],\"mcp\":false}}");
        write(market.resolve("demo/skills/x/SKILL.md"), "---\nname: x\ndescription: x\n---\n正文");
        write(market.resolve("plain/.minion-plugin/plugin.json"), "{\"name\":\"plain\",\"version\":\"1.0.0\"}");
        PluginMarketplace source = new PluginMarketplace(jar);
        assertTrue(source.add("local", "directory", market.toString()).contains("已登记"));
        PluginInstaller installer = new PluginInstaller(jar, source);
        assertTrue(installer.install("demo").startsWith("已安装 demo@1.0.0"));
        assertTrue(installer.install("plain").startsWith("已安装 plain@1.0.0"));
        PluginLoader.Runtime runtime = new PluginLoader(installer, ProjectTrustStore.load(jar)).loadEnabled();

        String demo = SessionManager.contributionsOf(runtime, "demo", installer.installed().get(0).cacheDir);
        assertTrue(demo, demo.contains("技能 1、子代理 0、命令 0、Hook 0、MCP 0"));
        assertTrue(demo, demo.contains("权限声明（未获批准）：读取范围: workspace；写入范围: 无；执行本地命令: 是；联网: 无；MCP: 否"));
        assertFalse("只有权限声明、没有可执行能力的插件：不催着去批准", demo.contains("/plugin approve"));

        String plain = SessionManager.contributionsOf(runtime, "plain", installer.installed().get(1).cacheDir);
        assertFalse("没声明 permissions 的插件没有这一行", plain.contains("权限声明"));
    }
}
