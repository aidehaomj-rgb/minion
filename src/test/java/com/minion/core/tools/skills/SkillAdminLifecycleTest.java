package com.minion.core.tools.skills;

import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

public class SkillAdminLifecycleTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test public void goldenHistoryAndRollbackRestoreVerifiedSnapshot() throws Exception {
        Path work = tmp.newFolder("work").toPath(), skills = tmp.newFolder("skills").toPath();
        SkillAdminTool tool = new SkillAdminTool(skills.toString(), new Workspace(work.toString()));
        JsonObject create = action("create", "reporting"); create.addProperty("description", "报告复核"); create.addProperty("content", "原始步骤");
        assertTrue(tool.execute(create).ok);
        JsonObject golden = action("golden", "reporting");
        golden.addProperty("data", "{\"cases\":[{\"name\":\"basic\",\"input\":\"生成报告\",\"expectedContains\":[\"来源\",\"待核实\"]}]}");
        ToolResult saved = tool.execute(golden); assertTrue(saved.output, saved.ok); assertTrue(saved.output.contains("尚未运行模型评测"));
        JsonObject update = action("update", "reporting"); update.addProperty("description", "报告复核"); update.addProperty("content", "修改后的步骤");
        assertTrue(tool.execute(update).ok);
        ToolResult history = tool.execute(action("history", "reporting")); assertTrue(history.output, history.output.contains("update"));
        ToolResult audit = tool.execute(action("audit", "reporting")); assertTrue(audit.output, audit.ok); assertTrue(audit.output.contains("sha256"));
        ToolResult rollback = tool.execute(action("rollback", "reporting")); assertTrue(rollback.output, rollback.ok);
        String body = new String(Files.readAllBytes(skills.resolve("reporting/SKILL.md")), StandardCharsets.UTF_8);
        assertTrue(body.contains("原始步骤")); assertTrue(Files.exists(skills.resolve("reporting/golden.json")));
    }

    @Test public void exportZipImportsManifestNameAndAssetsIntoAnotherRoot() throws Exception {
        Path work = tmp.newFolder("portable").toPath(), first = tmp.newFolder("first").toPath(), second = tmp.newFolder("second").toPath();
        SkillAdminTool source = new SkillAdminTool(first.toString(), new Workspace(work.toString()));
        Files.write(work.resolve("template.txt"), "模板".getBytes(StandardCharsets.UTF_8));
        JsonObject capture = action("capture", "monthly-report"); capture.addProperty("description", "月报"); capture.addProperty("content", "使用assets/template.txt"); capture.addProperty("resourcePaths", "template.txt");
        assertTrue(source.execute(capture).ok);
        JsonObject export = action("export", "monthly-report"); export.addProperty("outputPath", "monthly.zip");
        ToolResult exported = source.execute(export); assertTrue(exported.output, exported.ok); assertTrue(exported.output.contains("SHA-256"));
        SkillAdminTool target = new SkillAdminTool(second.toString(), new Workspace(work.toString()));
        JsonObject imported = new JsonObject(); imported.addProperty("action", "import"); imported.addProperty("path", "monthly.zip");
        ToolResult result = target.execute(imported); assertTrue(result.output, result.ok);
        assertTrue(Files.exists(second.resolve("monthly-report/SKILL.md")));
        assertEquals("模板", new String(Files.readAllBytes(second.resolve("monthly-report/assets/template.txt")), StandardCharsets.UTF_8));
    }

    @Test public void exportZipRejectsFilesMissingFromIntegrityManifest() throws Exception {
        Path work = tmp.newFolder("tamper-work").toPath(), first = tmp.newFolder("tamper-first").toPath(), second = tmp.newFolder("tamper-second").toPath();
        SkillAdminTool source = new SkillAdminTool(first.toString(), new Workspace(work.toString()));
        JsonObject create = action("create", "portable"); create.addProperty("description", "测试"); create.addProperty("content", "步骤"); assertTrue(source.execute(create).ok);
        JsonObject export = action("export", "portable"); export.addProperty("outputPath", "source.zip"); assertTrue(source.execute(export).ok);
        java.util.zip.ZipFile zip = new java.util.zip.ZipFile(work.resolve("source.zip").toFile());
        java.util.zip.ZipOutputStream out = new java.util.zip.ZipOutputStream(Files.newOutputStream(work.resolve("tampered.zip")));
        try {
            java.util.Enumeration<? extends java.util.zip.ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                java.util.zip.ZipEntry entry = entries.nextElement(); out.putNextEntry(new java.util.zip.ZipEntry(entry.getName()));
                copy(zip.getInputStream(entry), out); out.closeEntry();
            }
            out.putNextEntry(new java.util.zip.ZipEntry("unexpected.py")); out.write("unexpected".getBytes(StandardCharsets.UTF_8)); out.closeEntry();
        } finally { out.close(); zip.close(); }
        SkillAdminTool target = new SkillAdminTool(second.toString(), new Workspace(work.toString()));
        JsonObject args = new JsonObject(); args.addProperty("action", "import"); args.addProperty("path", "tampered.zip");
        try { target.execute(args); fail("unlisted file must fail integrity verification"); }
        catch (IllegalArgumentException expected) { assertTrue(expected.getMessage().contains("清单外")); }
        assertFalse(Files.exists(second.resolve("portable")));
    }

    @Test public void singleSkillFileImportDoesNotCopySiblingFiles() throws Exception {
        Path work = tmp.newFolder("single-work").toPath(), source = work.resolve("source"), skills = tmp.newFolder("single-skills").toPath();
        Files.createDirectories(source);
        Files.write(source.resolve("SKILL.md"), "---\nname: one\ndescription: one\n---\nsteps".getBytes(StandardCharsets.UTF_8));
        Files.write(source.resolve("secret.txt"), "must not copy".getBytes(StandardCharsets.UTF_8));
        SkillAdminTool tool = new SkillAdminTool(skills.toString(), new Workspace(work.toString()));
        JsonObject args = new JsonObject(); args.addProperty("action", "import"); args.addProperty("path", "source/SKILL.md"); args.addProperty("name", "one");
        assertTrue(tool.execute(args).ok); assertTrue(Files.exists(skills.resolve("one/SKILL.md"))); assertFalse(Files.exists(skills.resolve("one/secret.txt")));
    }

    @Test public void rejectsDotAndParentTraversalSkillNames() throws Exception {
        Path work = tmp.newFolder("dot-work").toPath(), skills = tmp.newFolder("dot-skills").toPath();
        SkillAdminTool tool = new SkillAdminTool(skills.toString(), new Workspace(work.toString()));
        for (String bad : new String[]{".", "..", "a..b", ".hidden"}) {
            JsonObject args = action("create", bad);
            args.addProperty("description", "bad"); args.addProperty("content", "body");
            assertFalse(bad, tool.execute(args).ok);
        }
    }

    private static void copy(java.io.InputStream in, java.io.OutputStream out) throws Exception {
        try { byte[] buffer = new byte[8192]; int read; while ((read = in.read(buffer)) != -1) out.write(buffer, 0, read); }
        finally { in.close(); }
    }

    private static JsonObject action(String action, String name) {
        JsonObject value = new JsonObject(); value.addProperty("action", action); value.addProperty("name", name); return value;
    }
}
