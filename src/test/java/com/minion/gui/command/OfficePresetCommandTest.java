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
        // 7 项原有白名单键（3 个 tools.json + 4 个 config.properties）+ 组合 A P0-3 的工具结果预算 4 项 + P1-3 的只读并行调度 1 项
        assertTrue(r, r.contains("实际修改 12 项"));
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
        // 组合 A P0-3：工具结果预算 4 项（原本不存在 → 追加到末尾），且不碰预算的 token 上限 / 档位与微压缩
        // 组合 A P1-3：只读并行调度项（原本不存在 → 追加到末尾）
        assertTrue(config, config.contains("tools.orderedConcurrency.enabled=true\r\n"));
        assertTrue(config, config.contains("context.toolBudget.enabled=true\r\n"));
        assertTrue(config, config.contains("context.toolBudget.singleMaxChars=12000\r\n"));
        assertTrue(config, config.contains("context.toolBudget.batchMaxChars=60000\r\n"));
        assertTrue(config, config.contains("context.toolExternalize.enabled=true\r\n"));
        assertFalse(config, config.contains("context.toolBudget.tier"));
        assertFalse(config, config.contains("context.toolBudget.singleMaxTokens"));
        assertFalse(config, config.contains("context.toolBudget.batchMaxTokens"));
        assertFalse(config, config.contains("microcompact"));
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
        assertTrue(first, first.contains("实际修改 11 项"));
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
        // apply 时新增的预算键（原本不存在）在 reset 后彻底消失
        String afterReset = new String(Files.readAllBytes(dir.resolve("config.properties")), StandardCharsets.UTF_8);
        assertFalse(afterReset, afterReset.contains("context.toolBudget"));
        assertFalse(afterReset, afterReset.contains("context.toolExternalize"));
        assertFalse(afterReset, afterReset.contains("tools.orderedConcurrency.enabled"));
    }

    /** 组合 A P0-3：预算键原本就存在（值不是目标值）时，preview 显示当前值 → 目标值，apply 原地替换，reset 字节级还原 */
    @Test public void budgetKeysWithExistingValuesArePreviewedAppliedInPlaceAndResetByteExact() throws Exception {
        Path dir = tmp.getRoot().toPath().resolve("budget-install");
        Files.createDirectories(dir);
        String original = "# 预算配置\r\n"
                + "context.toolBudget.enabled=false\r\n"
                + "context.toolBudget.singleMaxChars=20000\r\n"
                + "context.toolBudget.tier=small\r\n"
                + "context.toolBudget.batchMaxChars=200000\r\n"
                + "context.toolBudget.singleMaxTokens=8000\r\n"
                + "context.toolExternalize.enabled=false\r\n"
                + "microcompact.enabled=true\r\n"
                + "permission.window.enabled=true\r\n"
                + "cost.ledger.enabled=true\r\n"
                + "deliverable.manifest.enabled=true\r\n"
                + "diagnostic.ring.enabled=true\r\n"
                + "agent.noProgressReminder=ui\r\n";
        Files.write(dir.resolve("config.properties"), original.getBytes(StandardCharsets.UTF_8));
        Files.write(dir.resolve("tools.json"), TOOLS_ORIGINAL.getBytes(StandardCharsets.UTF_8));
        CommandDispatcher dispatcher = dispatcher(dir);

        String preview = dispatcher.dispatch(null, "/preset office preview");
        assertTrue(preview, preview.contains("context.toolBudget.enabled：false → true"));
        assertTrue(preview, preview.contains("context.toolBudget.singleMaxChars：20000 → 12000"));
        assertTrue(preview, preview.contains("context.toolBudget.batchMaxChars：200000 → 60000"));
        assertTrue(preview, preview.contains("context.toolExternalize.enabled：false → true"));
        assertTrue(preview, preview.contains("只改以上 12 个白名单键"));
        assertTrue(preview, preview.contains("cost.ledger.enabled：true → true"));
        assertTrue(preview, preview.contains("tools.orderedConcurrency.enabled：未配置（默认 false） → true"));
        assertFalse(preview, preview.contains("context.toolBudget.tier："));
        assertFalse(preview, preview.contains("microcompact.enabled："));
        assertArrayEquals(original.getBytes(StandardCharsets.UTF_8), Files.readAllBytes(dir.resolve("config.properties")));

        String applied = dispatcher.dispatch(null, "/preset office apply");
        assertTrue(applied, applied.contains("实际修改 8 项"));   // 3 个 browser 项 + 4 个预算项 + 新加的只读并行调度项；原有 4 项已是目标值
        String config = new String(Files.readAllBytes(dir.resolve("config.properties")), StandardCharsets.UTF_8);
        assertTrue(config, config.contains("context.toolBudget.enabled=true\r\n"));
        assertTrue(config, config.contains("context.toolBudget.singleMaxChars=12000\r\n"));
        assertTrue(config, config.contains("context.toolBudget.batchMaxChars=60000\r\n"));
        assertTrue(config, config.contains("context.toolExternalize.enabled=true\r\n"));
        // 白名单之外的键与注释原样保留，行的先后顺序也不变
        assertTrue(config, config.contains("# 预算配置\r\ncontext.toolBudget.enabled=true\r\n"
                + "context.toolBudget.singleMaxChars=12000\r\ncontext.toolBudget.tier=small\r\n"
                + "context.toolBudget.batchMaxChars=60000\r\ncontext.toolBudget.singleMaxTokens=8000\r\n"
                + "context.toolExternalize.enabled=true\r\nmicrocompact.enabled=true\r\n"
                + "permission.window.enabled=true\r\n"));

        dispatcher.dispatch(null, "/preset office reset");
        assertArrayEquals(original.getBytes(StandardCharsets.UTF_8), Files.readAllBytes(dir.resolve("config.properties")));
        assertArrayEquals(TOOLS_ORIGINAL.getBytes(StandardCharsets.UTF_8), Files.readAllBytes(dir.resolve("tools.json")));
    }

    /** 条目数文案：用法与预览里的项数与白名单实际条数一致（组合 A P0-3 起 11 项，P1-3 起 12 项） */
    @Test public void usageAndPreviewStateTheWhitelistSize() throws Exception {
        Path dir = writeFixtures();
        String usage = OfficePreset.usage();
        assertTrue(usage, usage.contains("只读预览 12 项"));
        assertTrue(usage, usage.contains("用法: /preset office [preview | apply | reset]"));
        String preview = dispatcher(dir).dispatch(null, "/preset office");
        assertTrue(preview, preview.contains("只改以上 12 个白名单键"));
        int listed = 0;
        for (String line : preview.split("\n")) if (line.startsWith("  [")) listed++;
        assertEquals("预览逐项列出全部白名单键", 12, listed);
        for (String cmd : Arrays.asList("/preset bogus", "/preset office bogus")) {
            String r = dispatcher(dir).dispatch(null, cmd);
            assertTrue(cmd + " -> " + r, r.contains("只读预览 12 项"));
        }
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
