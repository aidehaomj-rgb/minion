package com.minion.core.tools;

import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ApplyPatchToolTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test public void supportsAddUpdateDeleteAcrossFiles() throws Exception {
        Path update = tmp.newFile("update.txt").toPath();
        Path delete = tmp.newFile("delete.txt").toPath();
        Files.write(update, "before\n".getBytes(StandardCharsets.UTF_8));
        Files.write(delete, "remove\n".getBytes(StandardCharsets.UTF_8));

        String patch = "*** Begin Patch\n"
                + "*** Add File: added.txt\n"
                + "+new line\n"
                + "*** Update File: update.txt\n"
                + "@@\n"
                + "-before\n"
                + "+after\n"
                + "*** Delete File: delete.txt\n"
                + "*** End Patch";
        ToolResult result = new ApplyPatchTool(new Workspace(tmp.getRoot().toString()))
                .execute(args(patch));

        assertTrue(result.output, result.ok);
        assertEquals("new line\n",
                new String(Files.readAllBytes(tmp.getRoot().toPath().resolve("added.txt")),
                        StandardCharsets.UTF_8));
        assertEquals("after\n", new String(Files.readAllBytes(update), StandardCharsets.UTF_8));
        assertFalse(Files.exists(delete));
    }

    @Test public void conflictPreventsEveryFileChange() throws Exception {
        Path first = tmp.newFile("first.txt").toPath();
        Path second = tmp.newFile("second.txt").toPath();
        Files.write(first, "one\n".getBytes(StandardCharsets.UTF_8));
        Files.write(second, "two\n".getBytes(StandardCharsets.UTF_8));

        String patch = "*** Begin Patch\n"
                + "*** Update File: first.txt\n"
                + "@@\n"
                + "-one\n"
                + "+changed\n"
                + "*** Update File: second.txt\n"
                + "@@\n"
                + "-missing\n"
                + "+also-changed\n"
                + "*** End Patch";
        ToolResult result = new ApplyPatchTool(new Workspace(tmp.getRoot().toString()))
                .execute(args(patch));

        assertFalse(result.ok);
        assertEquals("one\n", new String(Files.readAllBytes(first), StandardCharsets.UTF_8));
        assertEquals("two\n", new String(Files.readAllBytes(second), StandardCharsets.UTF_8));
        assertFalse(Files.exists(tmp.getRoot().toPath().resolve("added.txt")));
    }

    @Test public void appliesMultipleHunksInOneFile() throws Exception {
        Path file = tmp.newFile("multi.txt").toPath();
        Files.write(file, "a\nb\nc\nd\n".getBytes(StandardCharsets.UTF_8));
        String patch = "*** Begin Patch\n"
                + "*** Update File: multi.txt\n"
                + "@@\n"
                + "-a\n"
                + "+A\n"
                + "@@\n"
                + "-d\n"
                + "+D\n"
                + "*** End Patch";

        ToolResult result = new ApplyPatchTool(new Workspace(tmp.getRoot().toString()))
                .execute(args(patch));

        assertTrue(result.output, result.ok);
        assertEquals("A\nb\nc\nD\n",
                new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
    }

    @Test public void exactHunkIsNotRejectedByDifferentIndentMatch() throws Exception {
        Path file = tmp.newFile("indent.txt").toPath();
        Files.write(file, ("    return null;\n" + "other\n" + "        return null;\n")
                .getBytes(StandardCharsets.UTF_8));
        String patch = "*** Begin Patch\n*** Update File: indent.txt\n@@\n"
                + "-    return null;\n+    return value;\n*** End Patch";

        ToolResult result = new ApplyPatchTool(new Workspace(tmp.getRoot().toString()))
                .execute(args(patch));

        assertTrue(result.output, result.ok);
        String changed = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        assertTrue(changed, changed.startsWith("    return value;\n"));
    }

    /** 模糊匹配是按 trim 比对的：上下文行只负责定位。补丁里把缩进写错了，不能顺手把文件的缩进也改掉 */
    @Test public void fuzzyMatchKeepsTheFilesOwnContextLines() throws Exception {
        Path file = tmp.newFile("fuzzy.txt").toPath();
        Files.write(file, ("def a():\n        return 1\ndef b():\n    return 2\n")
                .getBytes(StandardCharsets.UTF_8));
        // 模型给两条上下文行各多写了 4 个空格，只想改 return 那一行
        String patch = "*** Begin Patch\n*** Update File: fuzzy.txt\n@@\n"
                + "     def a():\n-        return 1\n+        return 10\n     def b():\n*** End Patch";

        ToolResult result = new ApplyPatchTool(new Workspace(tmp.getRoot().toString()))
                .execute(args(patch));

        assertTrue(result.output, result.ok);
        assertEquals("def a():\n        return 10\ndef b():\n    return 2\n",
                new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
    }

    /** *** End of File 是文件尾锚点：以前被当成“含非法行”整份拒绝；标了它但上下文不在文件末尾，预演失败并说明原因 */
    @Test public void endOfFileMarkerIsHonouredAsAnAnchor() throws Exception {
        Path file = tmp.newFile("eof.txt").toPath();
        Files.write(file, "first\n}\nlast\n".getBytes(StandardCharsets.UTF_8));
        ApplyPatchTool tool = new ApplyPatchTool(new Workspace(tmp.getRoot().toString()));

        ToolResult appended = tool.execute(args("*** Begin Patch\n*** Update File: eof.txt\n@@\n"
                + " last\n+appended\n*** End of File\n*** End Patch"));
        assertTrue(appended.output, appended.ok);
        assertEquals("first\n}\nlast\nappended\n",
                new String(Files.readAllBytes(file), StandardCharsets.UTF_8));

        // 文件不以换行结尾时，最后一行同样算文件尾
        Files.write(file, "a\nb".getBytes(StandardCharsets.UTF_8));
        assertTrue(tool.execute(args("*** Begin Patch\n*** Update File: eof.txt\n@@\n"
                + " b\n+c\n*** End of File\n*** End Patch")).ok);
        assertEquals("a\nb\nc", new String(Files.readAllBytes(file), StandardCharsets.UTF_8));

        ToolResult misplaced = tool.execute(args("*** Begin Patch\n*** Update File: eof.txt\n@@\n"
                + " a\n+misplaced\n*** End of File\n*** End Patch"));
        assertFalse(misplaced.output, misplaced.ok);
        assertTrue(misplaced.output, misplaced.output.contains("文件末尾"));
        assertEquals("a\nb\nc", new String(Files.readAllBytes(file), StandardCharsets.UTF_8));

        // 锚点前面必须有上下文
        ToolResult bare = tool.execute(args("*** Begin Patch\n*** Update File: eof.txt\n@@\n"
                + "*** End of File\n*** End Patch"));
        assertFalse(bare.output, bare.ok);
        assertTrue(bare.output, bare.output.contains("补丁格式错误"));
    }

    /** 回退开关 applyPatch.move.enabled=false 时 Move 被拒绝，且给一句能照着办的话 */
    @Test public void moveToStringIsRejectedWithAnActionableMessage() throws Exception {
        Path file = tmp.newFile("a.txt").toPath();
        Files.write(file, "x\n".getBytes(StandardCharsets.UTF_8));

        Path cfgDir = tmp.newFolder("cfg").toPath();
        Files.write(cfgDir.resolve("config.properties"),
                "applyPatch.move.enabled=false\n".getBytes(StandardCharsets.UTF_8));
        ApplyPatchTool switchedOff = new ApplyPatchTool(new Workspace(tmp.getRoot().toString()));
        switchedOff.setConfig(Config.load(cfgDir));

        ToolResult result = switchedOff.execute(args(
                "*** Begin Patch\n*** Update File: a.txt\n*** Move to: b.txt\n@@\n-x\n+y\n*** End Patch"));

        assertFalse(result.output, result.ok);
        assertTrue(result.output, result.output.contains("git mv"));
        assertFalse(Files.exists(tmp.getRoot().toPath().resolve("b.txt")));
        assertEquals("x\n", new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
    }

    @Test public void addFileMissingPlusFailsAndWritesNothing() throws Exception {
        String patch = "*** Begin Patch\n*** Add File: bad.txt\n+good\nmissing-plus\n*** End Patch";
        ToolResult result = new ApplyPatchTool(new Workspace(tmp.getRoot().toString()))
                .execute(args(patch));
        assertFalse(result.ok);
        assertFalse(Files.exists(tmp.getRoot().toPath().resolve("bad.txt")));
    }

    @Test public void deletesBinaryFileWithoutTextDecoding() throws Exception {
        Path binary = tmp.newFile("data.bin").toPath();
        Files.write(binary, new byte[]{0, (byte) 0xff, (byte) 0x80, 1});
        String patch = "*** Begin Patch\n*** Delete File: data.bin\n*** End Patch";
        ToolResult result = new ApplyPatchTool(new Workspace(tmp.getRoot().toString()))
                .execute(args(patch));
        assertTrue(result.output, result.ok);
        assertFalse(Files.exists(binary));
    }

    private static JsonObject args(String patch) {
        JsonObject args = new JsonObject();
        args.addProperty("patch", patch);
        return args;
    }
}
