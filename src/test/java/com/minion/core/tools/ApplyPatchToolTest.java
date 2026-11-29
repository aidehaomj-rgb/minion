package com.minion.core.tools;

import com.google.gson.JsonObject;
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
