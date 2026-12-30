package com.minion.core.tools.dev;

import com.minion.core.config.Config;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * {@code /doctor lsp} 的只读报告：LSP 开关、用户显式配置的语言服务器、本机上常见语言服务器的候选位置。
 *
 * <p><b>发现不等于执行。</b>这里只做文件与路径的存在性检查：不启动任何程序来探测版本，不上网下载，
 * 找到的候选只列出来并标明「未配置，不会自动运行」。只有用户自己在 {@code lsp.servers.<lang>} 里配置的 server，
 * 才会在 LSP 工具被调用时经既有的信任审批后启动。
 */
public final class LspServerCatalog {
    private LspServerCatalog() { }

    /** 常见语言的已知启动器文件名（不带扩展名；Windows 上再试 .exe / .cmd / .bat） */
    static final String[][] KNOWN_LAUNCHERS = {
            {"java", "jdtls"},
            {"python", "pylsp", "pyright-langserver"},
            {"javascript", "typescript-language-server"},
            {"typescript", "typescript-language-server"},
            {"cpp", "clangd"},
    };
    private static final String[] WINDOWS_SUFFIXES = {"", ".exe", ".cmd", ".bat"};
    private static final String[] OTHER_SUFFIXES = {""};
    /** 报告里最多列出的候选数（PATH 与扩展目录各算一份） */
    static final int MAX_CANDIDATES = 5;
    /** 扫描 VS Code 扩展目录的上限：最多访问这么多项、最深这么多层 */
    static final int EXTENSION_SCAN_MAX_VISITED = 200;
    static final int EXTENSION_SCAN_MAX_DEPTH = 4;
    private static final int COMMAND_DISPLAY_LIMIT = 120;

    public static String doctorReport(Config config) {
        List<Path> pathDirs = pathDirs(System.getenv("PATH"));
        Path home = Paths.get(System.getProperty("user.home", "."));
        List<Path> extensionRoots = Collections.singletonList(home.resolve(".vscode").resolve("extensions"));
        return doctorReport(config, pathDirs, extensionRoots);
    }

    /** 报告主体；PATH 目录与扩展目录由调用方给出，测试用临时目录代替，不必改系统环境变量 */
    public static String doctorReport(Config config, List<Path> pathDirs, List<Path> extensionRoots) {
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        boolean lspEnabled = config != null && config.lspEnabled();
        boolean editDiagnostics = config == null || config.lspEditDiagnosticsEnabled();
        Map<String, String> servers = config == null
                ? Collections.<String, String>emptyMap() : config.lspServers();

        StringBuilder out = new StringBuilder();
        out.append("LSP 诊断（只读检查：没有启动任何语言服务器，也没有运行下面找到的任何程序）\n");
        out.append("开关：\n");
        out.append("  lsp.enabled = ").append(lspEnabled).append(lspEnabled ? "" : "（出厂默认 false）").append('\n');
        out.append("  lsp.editDiagnostics.enabled = ").append(editDiagnostics).append(editDiagnostics ? "（出厂默认 true）" : "").append('\n');
        out.append("  说明：LSP 总开关打开、且会话里对应语言的 server 已经在运行时，编辑成功才会附加新版本诊断；"
                + "不会为了编辑诊断额外启动 server。\n");
        out.append("已配置的语言服务器（lsp.servers.<语言>=<命令>）：").append(servers.size()).append(" 个\n");
        List<String> languages = new ArrayList<String>(servers.keySet());
        Collections.sort(languages);
        for (String language : languages) {
            String command = servers.get(language);
            String executable = executableOf(command);
            Path found = locate(executable, pathDirs, windows);
            out.append("  ").append(language).append(" -> ").append(display(command))
                    .append(found == null ? "   [首段可执行文件未找到：不影响配置，启动时按命令原样执行]" : "   [首段可执行文件存在]")
                    .append('\n');
        }
        if (servers.isEmpty()) out.append("  （没有配置任何语言服务器）\n");

        Set<String> launcherNames = new LinkedHashSet<String>();
        List<String> languageLabels = new ArrayList<String>();
        for (String[] row : KNOWN_LAUNCHERS) {
            languageLabels.add(row[0]);
            for (int i = 1; i < row.length; i++) launcherNames.add(row[i]);
        }
        List<String> candidates = new ArrayList<String>();
        Set<String> foundLanguages = new LinkedHashSet<String>();
        for (String[] row : KNOWN_LAUNCHERS) {
            for (int i = 1; i < row.length; i++) {
                Path onPath = findOnPath(row[i], pathDirs, windows);
                if (onPath != null) {
                    candidates.add("  [PATH] " + onPath);
                    if (!foundLanguages.contains(row[0])) foundLanguages.add(row[0]);
                }
            }
        }
        List<Path> inExtensions;
        try {
            inExtensions = scanCommonInstallDirs(extensionRoots, launcherNames,
                    EXTENSION_SCAN_MAX_DEPTH, EXTENSION_SCAN_MAX_VISITED);
        } catch (IOException unreadable) {
            inExtensions = Collections.<Path>emptyList();
        }
        for (Path path : inExtensions) {
            candidates.add("  [VS Code 扩展目录] " + path);
            for (String[] row : KNOWN_LAUNCHERS) {
                for (int i = 1; i < row.length; i++) if (row[i].equals(launcherNameOf(path))) foundLanguages.add(row[0]);
            }
        }
        out.append("本机常见语言服务器候选（仅列出路径；未配置的不会自动运行）：\n");
        int shown = 0;
        for (String candidate : candidates) {
            if (shown++ == MAX_CANDIDATES * 2) break;
            out.append(candidate).append('\n');
        }
        if (candidates.isEmpty()) out.append("  未发现：").append(String.join("、", languageLabels)).append('\n');
        else {
            List<String> missing = new ArrayList<String>();
            for (String language : languageLabels) if (!foundLanguages.contains(language)) missing.add(language);
            if (!missing.isEmpty()) out.append("  未发现：").append(String.join("、", missing)).append('\n');
            out.append("  以上候选都没有配置，不会自动运行；要用哪一个，请在 config.properties 里写 lsp.servers.<语言>=<命令>。\n");
        }
        out.append("排障：在 config.properties 里写 lsp.servers.<语言>=<启动命令> 并设 lsp.enabled=true，然后重启或新开会话；"
                + "首次启动语言服务器仍会弹出既有的信任确认，内网环境不会自动下载任何语言服务器。");
        return out.toString();
    }

    /** 启动命令的首段（程序）：按 LspTool.splitCommand 的同一套规则拆，带双引号的路径算一个 */
    static String executableOf(String command) {
        List<String> parts = LspTool.splitCommand(command);
        return parts.isEmpty() ? "" : parts.get(0);
    }

    /** PATH 环境变量拆成目录列表（空段丢弃） */
    static List<Path> pathDirs(String pathEnv) {
        List<Path> out = new ArrayList<Path>();
        if (pathEnv == null || pathEnv.trim().isEmpty()) return out;
        for (String entry : pathEnv.split(java.io.File.pathSeparator)) {
            String dir = entry.trim();
            if (!dir.isEmpty()) out.add(Paths.get(dir));
        }
        return out;
    }

    /** 首段可执行文件在不在：带目录的直接看那个位置；裸命令名到各目录里找。只做存在性检查，不运行 */
    static Path locate(String executable, List<Path> pathDirs, boolean windows) {
        if (executable.isEmpty()) return null;
        boolean hasDirectory = executable.indexOf('/') >= 0 || executable.indexOf('\\') >= 0
                || Paths.get(executable).isAbsolute();
        if (hasDirectory) {
            Path direct = existingWithSuffix(Paths.get(executable), windows);
            return direct == null ? null : direct.toAbsolutePath().normalize();
        }
        return findOnPath(executable, pathDirs, windows);
    }

    /** 在给定目录里找一个启动器文件（Windows 上试 .exe / .cmd / .bat）；找不到返回 null，不运行它 */
    static Path findOnPath(String launcherName, List<Path> pathDirs, boolean windows) {
        if (launcherName == null || launcherName.trim().isEmpty()) return null;
        for (Path dir : pathDirs) {
            Path found = existingWithSuffix(dir.resolve(launcherName.trim()), windows);
            if (found != null) return found.toAbsolutePath().normalize();
        }
        return null;
    }

    private static Path existingWithSuffix(Path base, boolean windows) {
        for (String suffix : windows ? WINDOWS_SUFFIXES : OTHER_SUFFIXES) {
            Path candidate = suffix.isEmpty() ? base : base.resolveSibling(base.getFileName().toString() + suffix);
            if (Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) return candidate;
        }
        return null;
    }

    /** 文件名对应的启动器名：去掉 Windows 可执行扩展名并转小写 */
    static String launcherNameOf(Path file) {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        for (String suffix : new String[]{".exe", ".cmd", ".bat"}) {
            if (name.endsWith(suffix)) name = name.substring(0, name.length() - suffix.length());
        }
        return name;
    }

    /** 只读扫描若干根目录，列出名字是已知启动器的普通文件。不跟随符号链接；访问项数达到 {@code maxVisited} 或深度超过
     *  {@code maxDepth} 就停，目录再大、再深也不会一直扫下去。目录不存在或读不了时跳过它 */
    static List<Path> scanCommonInstallDirs(List<Path> roots, Set<String> launcherNames, int maxDepth, int maxVisited)
            throws IOException {
        final List<Path> found = new ArrayList<Path>();
        final int[] visited = {0};
        final int depthLimit = Math.max(0, maxDepth), visitLimit = Math.max(0, maxVisited);
        final Set<String> names = new LinkedHashSet<String>(launcherNames);
        for (Path root : roots) {
            if (root == null || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) continue;
            Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
                @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (visited[0] >= visitLimit || dir.getNameCount() - root.getNameCount() > depthLimit) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    visited[0]++;
                    return FileVisitResult.CONTINUE;
                }

                @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (visited[0] >= visitLimit) return FileVisitResult.TERMINATE;
                    visited[0]++;
                    if (attrs.isRegularFile() && names.contains(launcherNameOf(file))) found.add(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override public FileVisitResult visitFileFailed(Path file, IOException e) {
                    return FileVisitResult.CONTINUE;   // 没权限的目录跳过：只读检查不为它中断
                }
            });
        }
        return found;
    }

    /** 给人看的命令：按空白压成一行、截断，形如 token=… / key=… 的参数值打码 */
    static String display(String command) {
        String flat = command == null ? "" : command.replaceAll("\\s+", " ").trim()
                .replaceAll("(?i)(token|key|secret|password|passwd)=\\S+", "$1=***");
        return flat.length() <= COMMAND_DISPLAY_LIMIT ? flat : flat.substring(0, COMMAND_DISPLAY_LIMIT) + "…";
    }

}
