package com.minion.core.tools.data;

import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.*;

public class FileBatchToolTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test public void duplicateHashReportsWithoutDeleting() throws Exception {
        Path root = tmp.newFolder("duplicates").toPath();
        Files.write(root.resolve("a.txt"), "same".getBytes(StandardCharsets.UTF_8));
        Files.write(root.resolve("b.txt"), "same".getBytes(StandardCharsets.UTF_8));
        Files.write(root.resolve("c.txt"), "different".getBytes(StandardCharsets.UTF_8));
        FileBatchTool tool = new FileBatchTool(new Workspace(root.toString()));
        JsonObject args = args("hash_duplicates", ".", "report.json");
        ToolResult result = tool.execute(args);
        assertTrue(result.output, result.ok); assertTrue(result.output.contains("重复组 1"));
        String report = new String(Files.readAllBytes(root.resolve("report.json")), StandardCharsets.UTF_8);
        assertTrue(report.contains("a.txt")); assertTrue(report.contains("b.txt")); assertFalse(report.contains("c.txt"));
        assertTrue(Files.exists(root.resolve("a.txt"))); assertTrue(Files.exists(root.resolve("b.txt")));
    }

    @Test public void renameDefaultsToPlanAndSupportsVerifiedSwap() throws Exception {
        Path root = tmp.newFolder("rename").toPath();
        Files.write(root.resolve("a.txt"), "A".getBytes(StandardCharsets.UTF_8));
        Files.write(root.resolve("b.txt"), "B".getBytes(StandardCharsets.UTF_8));
        FileBatchTool tool = new FileBatchTool(new Workspace(root.toString()));
        JsonObject args = args("rename", ".", "receipt.json");
        args.addProperty("data", "{\"items\":[{\"from\":\"a.txt\",\"to\":\"b.txt\"},{\"from\":\"b.txt\",\"to\":\"a.txt\"}]}");
        ToolResult planned = tool.execute(args);
        assertTrue(planned.output, planned.ok); assertTrue(planned.output.contains("未移动"));
        assertEquals("A", new String(Files.readAllBytes(root.resolve("a.txt")), StandardCharsets.UTF_8));
        args.addProperty("dryRun", false); ToolResult renamed = tool.execute(args);
        assertTrue(renamed.output, renamed.ok);
        assertEquals("B", new String(Files.readAllBytes(root.resolve("a.txt")), StandardCharsets.UTF_8));
        assertEquals("A", new String(Files.readAllBytes(root.resolve("b.txt")), StandardCharsets.UTF_8));
        assertTrue(new String(Files.readAllBytes(root.resolve("receipt.json")), StandardCharsets.UTF_8).contains("completed"));
    }

    @Test public void zipRoundTripAndZipSlipRejected() throws Exception {
        Path root = tmp.newFolder("zip").toPath(); Files.createDirectories(root.resolve("in/sub"));
        Files.write(root.resolve("in/sub/中文.txt"), "内容".getBytes(StandardCharsets.UTF_8));
        FileBatchTool tool = new FileBatchTool(new Workspace(root.toString()));
        ToolResult zipped = tool.execute(args("zip", "in", "archive.zip"));
        assertTrue(zipped.output, zipped.ok);
        ToolResult unzipped = tool.execute(args("unzip", "archive.zip", "out"));
        assertTrue(unzipped.output, unzipped.ok);
        assertEquals("内容", new String(Files.readAllBytes(root.resolve("out/sub/中文.txt")), StandardCharsets.UTF_8));
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(); ZipOutputStream evil = new ZipOutputStream(bytes);
        evil.putNextEntry(new ZipEntry("../escape.txt")); evil.write("bad".getBytes(StandardCharsets.UTF_8)); evil.closeEntry(); evil.close();
        Files.write(root.resolve("evil.zip"), bytes.toByteArray());
        try {
            tool.execute(args("unzip", "evil.zip", "evil-out"));
            fail("zip slip must be rejected");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("路径穿越"));
        }
        assertFalse(Files.exists(root.resolve("escape.txt"))); assertFalse(Files.exists(root.resolve("evil-out")));
    }

    @Test public void imageCropResizeIsRealPixels() throws Exception {
        Path root = tmp.newFolder("image").toPath(); BufferedImage source = new BufferedImage(40, 20, BufferedImage.TYPE_INT_RGB);
        ImageIO.write(source, "png", root.resolve("source.png").toFile());
        FileBatchTool tool = new FileBatchTool(new Workspace(root.toString()));
        JsonObject args = args("image", "source.png", "result.png");
        args.addProperty("data", "{\"x\":10,\"y\":0,\"cropWidth\":20,\"cropHeight\":20,\"width\":40}");
        ToolResult result = tool.execute(args); assertTrue(result.output, result.ok);
        BufferedImage output = ImageIO.read(root.resolve("result.png").toFile());
        assertEquals(40, output.getWidth()); assertEquals(40, output.getHeight());
        assertTrue(Files.exists(root.resolve("source.png")));
    }

    private static JsonObject args(String action, String path, String output) {
        JsonObject o = new JsonObject(); o.addProperty("action", action); o.addProperty("path", path); o.addProperty("outputPath", output); return o;
    }
}
