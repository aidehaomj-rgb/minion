package com.minion.core.tools;

import com.google.gson.JsonArray;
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

public class MultiEditToolTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test public void appliesAllEditsAndPreservesCrLf() throws Exception {
        Path file = tmp.newFile("sample.txt").toPath();
        Files.write(file, "alpha\r\nbeta\r\nalpha\r\n".getBytes(StandardCharsets.UTF_8));
        JsonArray edits = new JsonArray();
        edits.add(edit("alpha", "one", true));
        edits.add(edit("beta", "two", false));
        ToolResult result = new MultiEditTool(new Workspace(tmp.getRoot().toString()))
                .execute(args("sample.txt", edits));

        assertTrue(result.output, result.ok);
        assertEquals("one\r\ntwo\r\none\r\n",
                new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
    }

    @Test public void failedEditLeavesFileUntouched() throws Exception {
        Path file = tmp.newFile("sample.txt").toPath();
        String original = "alpha\nbeta\n";
        Files.write(file, original.getBytes(StandardCharsets.UTF_8));
        JsonArray edits = new JsonArray();
        edits.add(edit("alpha", "one", false));
        edits.add(edit("missing", "two", false));

        ToolResult result = new MultiEditTool(new Workspace(tmp.getRoot().toString()))
                .execute(args("sample.txt", edits));

        assertFalse(result.ok);
        assertEquals(original, new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
    }

    private static JsonObject edit(String oldText, String newText, boolean all) {
        JsonObject e = new JsonObject();
        e.addProperty("oldString", oldText);
        e.addProperty("newString", newText);
        e.addProperty("replaceAll", all);
        return e;
    }

    private static JsonObject args(String path, JsonArray edits) {
        JsonObject args = new JsonObject();
        args.addProperty("path", path);
        args.add("edits", edits);
        return args;
    }
}
