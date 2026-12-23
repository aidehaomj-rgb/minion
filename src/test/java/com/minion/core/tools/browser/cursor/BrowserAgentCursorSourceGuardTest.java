package com.minion.core.tools.browser.cursor;

import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 源码守卫（可视化光标事件流，2026-12-23）：新包只发元数据，不许碰真实鼠标、不许自己连浏览器、不许依赖界面层。
 * 事件流是纯显示层——它能动真实鼠标或往页面发输入的话，「不影响真实鼠标、不污染真实动作」就没有保证了。
 */
public class BrowserAgentCursorSourceGuardTest {
    private static final Path PACKAGE = Paths.get("src/main/java/com/minion/core/tools/browser/cursor");

    private static final String[] FORBIDDEN = {
            "Robot", "SetCursorPos", "SendInput", "mouse_event",
            "java.awt", "javafx",                   // 纯 Java：不动桌面、不依赖界面层
            "CdpClient", "ChromeLauncher",           // 自己不连浏览器、不探测 / 启动 Chrome
            "Input.dispatch", "Input.insertText",    // 不往页面发任何输入
            "dispatchMouse", "clickControl", "user32", "jna",
    };

    @Test public void theCursorPackageOnlyPassesMetadataAndNeverTouchesTheMouseOrTheBrowser() throws IOException {
        assertTrue("找不到新包: " + PACKAGE.toAbsolutePath(), Files.isDirectory(PACKAGE));
        List<String> problems = new ArrayList<String>();
        List<String> sources = new ArrayList<String>();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(PACKAGE, "*.java")) {
            for (Path file : files) {
                sources.add(file.getFileName().toString());
                String source = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
                for (String forbidden : FORBIDDEN)
                    if (source.contains(forbidden)) problems.add(file.getFileName() + " 里有 " + forbidden);
            }
        }
        assertTrue("新包里要有事件、hub、订阅接口三个类: " + sources,
                sources.contains("BrowserAgentActionEvent.java") && sources.contains("BrowserAgentActionHub.java")
                        && sources.contains("BrowserAgentActionListener.java"));
        assertTrue("cursor 包只许是纯元数据: " + problems, problems.isEmpty());
    }
}
