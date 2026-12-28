package com.minion.gui.command;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/** 2.4.44 M6：/preset office 全部通过公开入口 {@link CommandDispatcher#dispatch} 走真实分发路径（注入临时 jarDir）。 */
public class OfficePresetCommandTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String CONFIG_ORIGINAL =
            "# 中文注释：办公配置，保留原字节\r\n"
                    + "model.key=secret:model-key-entry\r\n"
                    + "cost.ledger.enabled=false\r\n"
                    + "permission.window.enabled=true\r\n"
                    + "agent.resumeOnChildReturn=false\r\n"
                    + "path.中文=C:\\办公目录\\测试 路径\r\n"
                    + "# cost.ledger.enabled=true 这行是注释不能动\r\n";

    private static final String TOOLS_ORIGINAL =
            "{\n"
                    + "  \"browser\": {\n"
                    + "    \"enabled\": true,\n"
                    + "    \"tabAuditEnabled\": false,\n"
                    + "    \"fileReceiptEnabled\": false,\n"
                    + "    \"mirrorByteBudgetEnabled\": false,\n"
                    + "    \"truthReceiptEnabled\": false,\n"
                    + "    \"truthReceiptStrict\": true,\n"
                    + "    \"coordinateFallbackEnabled\": true,\n"
                    + "    \"batchRetries\": 3,\n"
                    + "    \"customBrowserNote\": \"自定义字段不能丢\"\n"
                    + "  },\n"
                    + "  \"mysql\": { \"password\": \"secret:mysql-secret-ref\", \"port\": 3306 },\n"
                    + "  \"customTopLevel\": { \"keep\": [1, 2, 3] }\n"
                    + "}\n";

    private CommandDispatcher dispatcher(Path jarDir) {
        return new CommandDispatcher().presetJarDir(() -> jarDir);
    }

    private Path writeFixtures() throws Exception {
        Path dir = tmp.getRoot().toPath().resolve("install");
        Files.createDirectories(dir);
        Files.write(dir.resolve("config.properties"), CONFIG_ORIGINAL.getBytes(StandardCharsets.UTF_8));
        Files.write(dir.resolve("tools.json"), TOOLS_ORIGINAL.getBytes(StandardCharsets.UTF_8));
        return dir;
    }

    private static List<Path> backupDirs(Path jarDir) throws Exception {
        List<Path> out = new ArrayList<Path>();
        Path minion = jarDir.resolve(".minion");
        if (!Files.isDirectory(minion)) return out;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(minion, "backup-preset-office-*")) {
            for (Path p : stream) if (Files.isDirectory(p)) out.add(p);
        }
        return out;
    }

    @Test public void previewIsPurelyReadOnlyEvenWhenFilesDoNotExistYet() throws Exception {
        Path jarDir = tmp.getRoot().toPath().resolve("fresh-install");
        Files.createDirectories(jarDir);
        String out = dispatcher(jarDir).dispatch(null, "/preset office");
        assertNotNull(out);
        assertTrue(out, out.contains("办公推荐预设预览（只读"));
        assertTrue(out, out.contains("尚未修改任何文件，确认后执行 /preset office apply"));
        assertTrue(out, out.contains("agent.noProgressReminder") && out.contains("新会话生效"));
        assertFalse("preview 不得创建 .minion", Files.exists(jarDir.resolve(".minion")));
        assertFalse("preview 不得创建 config.properties", Files.exists(jarDir.resolve("config.properties")));
        assertFalse("preview 不得创建 tools.json", Files.exists(jarDir.resolve("tools.json")));

        String viaPreview = dispatcher(jarDir).dispatch(null, "/preset office preview");
        assertEquals(out, viaPreview);

        Path dir = writeFixtures();
        byte[] c0 = Files.readAllBytes(dir.resolve("config.properties"));
        byte[] t0 = Files.readAllBytes(dir.resolve("tools.json"));
        String existing = dispatcher(dir).dispatch(null, "/preset office");
        assertTrue(existing, existing.contains("false → true") || existing.contains("→ true"));
        assertArrayEquals(c0, Files.readAllBytes(dir.resolve("config.properties")));
        assertArrayEquals(t0, Files.readAllBytes(dir.resolve("tools.json")));
        assertTrue(backupDirs(dir).isEmpty());
    }

    @Test public void applyTouchesOnlyTheSevenWhitelistKeysAndBacksUpOriginalBytes() throws Exception {
        Path dir = writeFixtures();
        CommandDispatcher dispatcher = dispatcher(dir);
        String r = dispatcher.dispatch(null, "/preset office apply");
        assertTrue(r, r.startsWith("已应用办公预设"));
        assertTrue(r, r.contains("实际修改 7 项"));
        assertTrue(r, r.contains("备份目录") || r.contains("原文件备份目录"));
        assertTrue(r, r.contains("/preset office reset"));

        List<Path> backups = backupDirs(dir);
        assertEquals(1, backups.size());
        assertArrayEquals(CONFIG_ORIGINAL.getBytes(StandardCharsets.UTF_8),
                Files.readAllBytes(backups.get(0).resolve("config.properties")));
        assertArrayEquals(TOOLS_ORIGINAL.getBytes(StandardCharsets.UTF_8),
                Files.readAllBytes(backups.get(0).resolve("tools.json")));

        byte[] configBytes = Files.readAllBytes(dir.resolve("config.properties"));
        String config = new String(configBytes, StandardCharsets.UTF_8);
        assertTrue(config, config.contains("\r\n"));
        assertTrue(config, config.contains("cost.ledger.enabled=true\r\n"));
        assertTrue(config, config.contains("deliverable.manifest.enabled=true\r\n"));
        assertTrue(config, config.contains("diagnostic.ring.enabled=true\r\n"));
        assertTrue(config, config.contains("agent.noProgressReminder=ui\r\n"));
        assertTrue(config, config.contains("# 中文注释：办公配置，保留原字节\r\n"));
        assertTrue(config, config.contains("model.key=secret:model-key-entry\r\n"));
        assertTrue(config, config.contains("permission.window.enabled=true\r\n"));
        assertTrue(config, config.contains("agent.resumeOnChildReturn=false\r\n"));
        assertTrue(config, config.contains("path.中文=C:\\办公目录\\测试 路径\r\n"));
        assertTrue(config, config.contains("# cost.ledger.enabled=true 这行是注释不能动\r\n"));
        assertFalse(config, config.contains("permission.window.enabled=false"));

        JsonObject root = JsonParser.parseString(new String(Files.readAllBytes(dir.resolve("tools.json")), StandardCharsets.UTF_8)).getAsJsonObject();
        JsonObject browser = root.getAsJsonObject("browser");
        assertTrue(browser.get("tabAuditEnabled").getAsBoolean());
        assertTrue(browser.get("fileReceiptEnabled").getAsBoolean());
        assertTrue(browser.get("mirrorByteBudgetEnabled").getAsBoolean());
        assertFalse(browser.get("truthReceiptEnabled").getAsBoolean());
        assertTrue(browser.get("truthReceiptStrict").getAsBoolean());
        assertTrue(browser.get("coordinateFallbackEnabled").getAsBoolean());
        assertEquals(3, browser.get("batchRetries").getAsInt());
        assertTrue(browser.get("enabled").getAsBoolean());
        assertEquals("自定义字段不能丢", browser.get("customBrowserNote").getAsString());
        assertEquals("secret:mysql-secret-ref", root.getAsJsonObject("mysql").get("password").getAsString());
        assertEquals(3, root.getAsJsonObject("customTopLevel").getAsJsonArray("keep").size());
    }

    @Test public void repeatedApplyIsIdempotentAndOnlyListsChangedKeys() throws Exception {
        Path dir = writeFixtures();
        // cost.ledger.enabled 已是目标值：apply 时既不列进修改清单也不重写它
        String presetWithOneTrue = CONFIG_ORIGINAL.replace("cost.ledger.enabled=false", "cost.ledger.enabled=true");
        Files.write(dir.resolve("config.properties"), presetWithOneTrue.getBytes(StandardCharsets.UTF_8));
        CommandDispatcher dispatcher = dispatcher(dir);
        String first = dispatcher.dispatch(null, "/preset office apply");
        assertTrue(first, first.contains("实际修改 6 项"));
        assertFalse("已经等于目标值的 cost.ledger.enabled 不应列为本次修改项", first.contains("\n  cost.ledger.enabled →"));

        byte[] c1 = Files.readAllBytes(dir.resolve("config.properties"));
        byte[] t1 = Files.readAllBytes(dir.resolve("tools.json"));
        String second = dispatcher.dispatch(null, "/preset office apply");
        assertTrue(second, second.contains("已是最新"));
        assertEquals(1, backupDirs(dir).size());
        assertArrayEquals(c1, Files.readAllBytes(dir.resolve("config.properties")));
        assertArrayEquals(t1, Files.readAllBytes(dir.resolve("tools.json")));
    }

    @Test public void resetRestoresOriginalBytesIncludingChineseAndLineEndings() throws Exception {
        Path dir = writeFixtures();
        CommandDispatcher dispatcher = dispatcher(dir);
        dispatcher.dispatch(null, "/preset office apply");
        assertNotEquals(CONFIG_ORIGINAL, new String(Files.readAllBytes(dir.resolve("config.properties")), StandardCharsets.UTF_8));

        String reset = dispatcher.dispatch(null, "/preset office reset");
        assertTrue(reset, reset.contains("已从最近一次备份恢复") && reset.contains("字节"));
        assertArrayEquals(CONFIG_ORIGINAL.getBytes(StandardCharsets.UTF_8), Files.readAllBytes(dir.resolve("config.properties")));
        assertArrayEquals(TOOLS_ORIGINAL.getBytes(StandardCharsets.UTF_8), Files.readAllBytes(dir.resolve("tools.json")));
    }

    @Test public void applyWhenFilesWereMissingCreatesThemAndResetRemovesThemBack() throws Exception {
        Path dir = tmp.getRoot().toPath().resolve("empty-install");
        Files.createDirectories(dir);
        CommandDispatcher dispatcher = dispatcher(dir);
        dispatcher.dispatch(null, "/preset office apply");
        assertTrue(Files.isRegularFile(dir.resolve("config.properties")));
        assertTrue(Files.isRegularFile(dir.resolve("tools.json")));

        String reset = dispatcher.dispatch(null, "/preset office reset");
        assertTrue(reset, reset.contains("apply 前不存在"));
        assertFalse(Files.exists(dir.resolve("config.properties")));
        assertFalse(Files.exists(dir.resolve("tools.json")));
    }

    @Test public void resetWithoutAnyBackupChangesNothing() throws Exception {
        Path dir = writeFixtures();
        byte[] c0 = Files.readAllBytes(dir.resolve("config.properties"));
        String r = dispatcher(dir).dispatch(null, "/preset office reset");
        assertTrue(r, r.contains("未找到办公预设备份") && r.contains("未修改任何文件"));
        assertArrayEquals(c0, Files.readAllBytes(dir.resolve("config.properties")));
        assertTrue(backupDirs(dir).isEmpty());
    }

    @Test public void corruptToolsJsonCancelsApplyWithoutTouchingConfig() throws Exception {
        Path dir = writeFixtures();
        Files.write(dir.resolve("tools.json"), "{ 不是合法 JSON".getBytes(StandardCharsets.UTF_8));
        byte[] c0 = Files.readAllBytes(dir.resolve("config.properties"));
        String r = dispatcher(dir).dispatch(null, "/preset office apply");
        assertTrue(r, r.contains("已取消 apply") && r.contains("tools.json"));
        assertArrayEquals(c0, Files.readAllBytes(dir.resolve("config.properties")));
        assertTrue(backupDirs(dir).isEmpty());
    }

    @Test public void invalidSubcommandsGiveUsageAndWriteNothing() throws Exception {
        Path dir = writeFixtures();
        CommandDispatcher dispatcher = dispatcher(dir);
        for (String cmd : Arrays.asList("/preset", "/preset bogus", "/preset office bogus", "/preset office apply extra")) {
            String r = dispatcher.dispatch(null, cmd);
            assertNotNull(cmd, r);
            assertTrue(cmd + " -> " + r, r.contains("用法: /preset office [preview | apply | reset]"));
            assertFalse(r.startsWith("未知命令"));
        }
        assertArrayEquals(CONFIG_ORIGINAL.getBytes(StandardCharsets.UTF_8), Files.readAllBytes(dir.resolve("config.properties")));
        assertArrayEquals(TOOLS_ORIGINAL.getBytes(StandardCharsets.UTF_8), Files.readAllBytes(dir.resolve("tools.json")));
        assertTrue(backupDirs(dir).isEmpty());
    }

    @Test public void presetIsListedInHelpAndPaletteCatalog() {
        CommandDispatcher dispatcher = new CommandDispatcher();
        assertTrue(dispatcher.dispatch(null, "/help").contains("/preset office"));
        boolean found = false;
        for (String[] entry : CommandDispatcher.helpCatalog())
            if ("/preset".equals(entry[0]) && !entry[1].isEmpty()) found = true;
        assertTrue(found);
        assertTrue(CommandDispatcher.isDocumented("/preset office preview"));
    }
}
