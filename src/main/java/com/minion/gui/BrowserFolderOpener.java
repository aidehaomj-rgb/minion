package com.minion.gui;

import java.io.IOException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 「打开所在目录」（M4-A，2026-12-20）：只在用户点按钮时调用；用 {@code explorer.exe /select,<path>} 在资源管理器里选中文件。
 * 不经过 shell，路径先拒绝控制符 / 引号 / 空值并安全加引号；启动失败只返回一句提示，不抛到界面线程外面。
 */
final class BrowserFolderOpener {
    interface Launcher { void launch(List<String> command) throws IOException; }

    static final Launcher SYSTEM = new Launcher() {
        @Override public void launch(List<String> command) throws IOException {
            new ProcessBuilder(command).start();
        }
    };

    private BrowserFolderOpener() { }

    static List<String> commandFor(String filePath) throws IOException {
        if (filePath == null || filePath.trim().isEmpty()) throw new IOException("文件路径是空的");
        String path = filePath.trim();
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c < 0x20 || c == 0x7f) throw new IOException("文件路径里有控制字符，拒绝执行");
        }
        if (path.indexOf('"') >= 0) throw new IOException("文件路径里有引号，拒绝执行");
        if (path.startsWith("\\\\") || path.startsWith("//"))
            throw new IOException("不接受 UNC 网络路径，只允许本地盘符绝对路径");
        Path resolved;
        try {
            resolved = Paths.get(path);
        } catch (InvalidPathException invalid) {
            throw new IOException("文件路径不合法：" + invalid.getMessage());
        }
        Path root = resolved.getRoot();
        String rootText = root == null ? "" : root.toString();
        if (!resolved.isAbsolute() || !rootText.matches("^[A-Za-z]:[\\\\/]$"))
            throw new IOException("只允许本地盘符绝对路径（拒绝 UNC / URI 协议 / 相对路径）");
        // JDK 8 Windows ProcessBuilder 会按 Windows 命令行规则自动引用含空格的参数；这里不再手工加引号，
        // 否则内层引号会被 JVM 再转义成 \" 传给 explorer。真机 explorer /select, 行为列为未实测。
        List<String> command = new ArrayList<String>();
        command.add("explorer.exe");
        command.add("/select," + path);
        return Collections.unmodifiableList(command);
    }

    /** 成功返回 null；失败返回一句人能看懂的提示（不抛异常） */
    static String open(String filePath, Launcher launcher) {
        try {
            List<String> command = commandFor(filePath);
            Launcher active = launcher == null ? SYSTEM : launcher;
            active.launch(command);
            return null;
        } catch (IOException | RuntimeException failed) {
            String message = failed.getMessage();
            return message == null || message.trim().isEmpty() ? failed.toString() : message;
        }
    }
}
