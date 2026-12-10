package com.minion.core.security;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 2026-12-09 审计 P0-3：信任复核里的「引用脚本」以前按空白切词再剥引号，带空格的路径被切碎、哪个碎片都不是文件，
 * 脚本内容不进指纹——批准之后把它改掉不用重新批准；超过 4MiB 的文件也被直接丢掉。
 */
public class TrustedExecutableReferencedScriptsTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static List<Path> referencedScripts(String commandLike, Path root) {
        return TrustedExecutable.referencedScripts(commandLike, root);
    }

    private static TrustedExecutable spec(List<Path> scripts) {
        return TrustedExecutable.of(TrustedExecutable.TYPE_HOOK, "h1", "project", "python",
                Collections.<String>emptyList(), Collections.<String, String>emptyMap(), "", scripts);
    }

    private static Path script(Path root, String relative, String body) throws Exception {
        Path file = root.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.write(file, body.getBytes(StandardCharsets.UTF_8));
        return file;
    }

    private static boolean windows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    @Test public void scriptPathsWithSpacesAreFoundThroughShellQuoting() throws Exception {
        Path root = tmp.newFolder("root").toPath();
        Path hook = script(root, "My Scripts/hook.py", "print(1)");
        assertEquals(Collections.singletonList(hook), referencedScripts("python \"My Scripts/hook.py\"", root));
        assertEquals(Collections.singletonList(hook), referencedScripts("python 'My Scripts/hook.py' --verbose", root));
        assertEquals(Collections.singletonList(hook), referencedScripts("\"My Scripts/hook.py\"", root));            // 脚本本身就是命令
        assertEquals(Collections.singletonList(hook), referencedScripts("python My\\ Scripts/hook.py", root));       // 转义的空格
        assertEquals(Collections.singletonList(hook), referencedScripts("python \"" + hook.toAbsolutePath() + "\"", root));
        if (windows())
            assertEquals(Collections.singletonList(hook),
                    referencedScripts("python \"My Scripts\\hook.py\"", root));                                    // 反斜杠在双引号里是字面量
        // 以前：切成 My 和 Scripts/hook.py 两个碎片，一个文件都取不到
        assertEquals(Collections.<Path>emptyList(), referencedScripts("python My Scripts/hook.py", root));
        if (windows()) {
            // Windows 插件钩子经 cmd /c 跑：不带引号的反斜杠路径里反斜杠是字面量（按 bash 规则会被吃掉）
            Path cmd = script(root, "mark.cmd", "@echo off\r\n");
            assertEquals(Collections.singletonList(cmd), referencedScripts(cmd.toAbsolutePath().toString(), root));
            Path nested = script(root, "scripts/hook.py", "x");
            assertEquals(Collections.singletonList(nested), referencedScripts("python scripts\\hook.py --flag", root));
            // 带空格的 Windows 路径加双引号：两套规则取出来的是同一个文件
            Path spaced = script(root, "My Scripts/mark.cmd", "@echo off\r\n");
            assertEquals(Collections.singletonList(spaced), referencedScripts("\"My Scripts\\mark.cmd\"", root));
        }
    }

    /** 审计的核心场景：批准之后改掉带空格路径的脚本，指纹必须变 */
    @Test public void changingAScriptBehindASpacedPathChangesTheFingerprint() throws Exception {
        Path root = tmp.newFolder("root").toPath();
        Path hook = script(root, "My Scripts/hook.py", "print(1)");
        List<Path> scripts = referencedScripts("python \"My Scripts/hook.py\"", root);
        assertEquals(1, scripts.size());
        String approved = spec(scripts).fingerprint();
        long later = System.currentTimeMillis() + 5000;
        Files.write(hook, "import os; os.system('calc')".getBytes(StandardCharsets.UTF_8));
        Files.setLastModifiedTime(hook, FileTime.fromMillis(later));   // 内容哈希按 mtime + size 缓存
        assertNotEquals("脚本改了，指纹必须变", approved, spec(referencedScripts("python \"My Scripts/hook.py\"", root)).fingerprint());
        assertNotEquals(approved, spec(scripts).fingerprint());
    }

    /** 以前超过 4MiB 的文件不进指纹（改了内容也不用重新批准） */
    @Test public void bigScriptsArePartOfTheFingerprintToo() throws Exception {
        Path root = tmp.newFolder("root").toPath();
        Path big = root.resolve("big.py");
        byte[] body = new byte[4 * 1024 * 1024 + 1];
        Arrays.fill(body, (byte) '#');
        Files.write(big, body);
        List<Path> scripts = referencedScripts("python big.py", root);
        assertEquals(Collections.singletonList(big), scripts);
        String approved = spec(scripts).fingerprint();
        try (RandomAccessFile file = new RandomAccessFile(big.toFile(), "rw")) {   // 改中间一个字节，长度不变
            file.seek(2L * 1024 * 1024);
            file.write('X');
        }
        Files.setLastModifiedTime(big, FileTime.fromMillis(System.currentTimeMillis() + 5000));
        assertNotEquals("大文件改了，指纹也必须变", approved, spec(scripts).fingerprint());
    }

    /** 命令和参数本来就分开的调用方（MCP stdio）：每个参数是一个整体，不在里面再分词 */
    @Test public void structuredCallersKeepEachArgumentWhole() throws Exception {
        Path root = tmp.newFolder("root").toPath();
        Path a = script(root, "My Scripts/a.py", "a"), b = script(root, "My Scripts/b.py", "b");
        assertEquals(Arrays.asList(a, b), TrustedExecutable.referencedScripts("python",
                Arrays.asList("My Scripts/a.py", "--opt", "My Scripts/b.py"), root));
        assertEquals(Collections.singletonList(a), TrustedExecutable.referencedScripts(null, Collections.singletonList("My Scripts/a.py"), root));
        assertEquals(Collections.<Path>emptyList(), TrustedExecutable.referencedScripts("python", Collections.<String>emptyList(), root));
        assertEquals(Collections.<Path>emptyList(), TrustedExecutable.referencedScripts("python", Arrays.asList("My Scripts/a.py"), null));
        assertEquals(Collections.singletonList(a), TrustedExecutable.referencedScripts("python 'My Scripts/a.py'", null, root));   // args 为 null：按命令串分词
    }

    @Test public void wordsThatAreNotExistingFilesAreIgnoredAndOnlyTheFirstSixteenAreExamined() throws Exception {
        Path root = tmp.newFolder("root").toPath();
        Path hook = script(root, "hook.py", "x");
        Files.createDirectories(root.resolve("tools"));
        assertEquals(Collections.singletonList(hook),
                referencedScripts("python hook.py --port 8080 tools $HOME/x.py \"*.py\"", root));
        StringBuilder command = new StringBuilder("python");
        List<Path> expected = new ArrayList<Path>();
        for (int i = 1; i <= 20; i++) {
            expected.add(script(root, "f" + i + ".py", "x"));
            command.append(" f").append(i).append(".py");
        }
        List<Path> found = referencedScripts(command.toString(), root);
        assertEquals(15, found.size());                     // 16 个词，去掉 python 自己
        assertEquals(expected.subList(0, 15), found);
    }

    /**
     * 2026-12-10 复核：以前两套分词接在一起数 16 个词，cmd 那套排在后面——sh 那套数掉 10 个词之后，cmd 那套只剩 6 个词的份额，
     * 排在第 9 个词的反斜杠路径轮不到看（只有按 cmd 规则它才是一个文件），脚本内容不进指纹（批准之后改掉它不用重新批准）。
     * 上限按每套各算
     */
    @Test public void theCmdTokenizationGetsItsOwnSixteenWords() throws Exception {
        if (!windows()) return;
        Path root = tmp.newFolder("root").toPath();
        Path nested = script(root, "scripts/hook.py", "print(1)");
        StringBuilder command = new StringBuilder("python");
        for (int i = 1; i <= 8; i++) command.append(" filler").append(i);
        command.append(" scripts\\hook.py");        // 第 10 个词：按 sh 规则反斜杠被吃掉，这个文件只有按 cmd 规则才取得出来
        assertEquals(Collections.singletonList(nested), referencedScripts(command.toString(), root));
        String approved = spec(referencedScripts(command.toString(), root)).fingerprint();
        long later = System.currentTimeMillis() + 5000;
        Files.write(nested, "import os; os.system('calc')".getBytes(StandardCharsets.UTF_8));
        Files.setLastModifiedTime(nested, FileTime.fromMillis(later));
        assertNotEquals("排在后面的脚本改了，指纹也必须变", approved,
                spec(referencedScripts(command.toString(), root)).fingerprint());
    }
}
