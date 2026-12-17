package com.minion.gui.session;

import com.minion.core.config.Config;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.security.SecretStore;
import com.minion.core.skills.Skill;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.ConfirmUi.Decision;
import com.minion.core.tools.plugin.ToolPluginManager;
import com.minion.core.tools.plugin.ToolStore;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;

import static org.junit.Assert.*;

/**
 * {@code /doctor} 的「明文备份」一行（2026-12-17 审计）：model.json 迁移前的备份里是旧的明文密钥，迁移之后没人管它就一直留在
 * 磁盘上——备份在就提醒，删了就不再提；提醒里不出现密钥。走真实的迁移路径（mock DPAPI），不依赖本机 crypt32；无界面
 */
public class DoctorPlaintextBackupTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    /** 简单可逆 mock：XOR 定长密钥（仅测试 DPAPI 通道，非加密强度） */
    private static final class MockDpapi implements SecretStore.Dpapi {
        public byte[] protect(byte[] plain) {
            byte[] out = new byte[plain.length];
            for (int i = 0; i < plain.length; i++) out[i] = (byte) (plain[i] ^ 0x5A);
            return out;
        }
        public byte[] unprotect(byte[] blob) { return protect(blob); }
    }

    private static final ConfirmUi FAKE_UI = new ConfirmUi() {
        @Override public Decision ask(String message) { return Decision.REJECT; }
    };

    private static final class Manager extends SessionManager {
        Manager(Config config, Path jar, ModelManager models) {
            super(FAKE_UI, config, jar, WorkspaceManager.load(jar), models,
                    new ArrayList<Skill>(), new ToolPluginManager(ToolStore.load(jar)), null);
        }
    }

    private static final String KEY = "sk-backup-111";
    private static final String PLAIN = "{\"models\":[{\"displayName\":\"内网 70B\",\"url\":\"http://h/v1/chat/completions\",\"apiKey\":\""
            + KEY + "\",\"modelName\":\"m\",\"provider\":\"\",\"thinking\":false,\"reasoningEffort\":\"max\",\"maxOutputTokens\":8192,"
            + "\"maxContextTokens\":131072,\"compressThreshold\":0.8,\"stableContextTokens\":0,\"keepRecentMessages\":50}],"
            + "\"currentModelName\":\"内网 70B\",\"defaultModelName\":\"内网 70B\",\"contextTriggerMigrationVersion\":2}";

    /** /doctor 里「明文备份」这一行去掉标签后的值 */
    private static String backupLine(String doctor) {
        for (String line : doctor.split("\\r?\\n"))
            if (line.contains("明文备份")) return line.substring(line.indexOf("明文备份") + "明文备份".length()).trim();
        return "（/doctor 输出里没有「明文备份」这一行）:\n" + doctor;
    }

    private static ModelManager migrated(Path jar) throws Exception {
        Files.write(jar.resolve(ModelManager.FILE_NAME), PLAIN.getBytes(StandardCharsets.UTF_8));
        return ModelManager.load(jar, new SecretStore(jar, true, new MockDpapi()), true);
    }

    @Test public void aRealMigrationLeavesABackupTheDoctorPointsAtUntilItIsDeleted() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        ModelManager models = migrated(jar);
        Path backup = jar.resolve(ModelManager.PRE_SECRETS_BACKUP);
        assertTrue("迁移前的明文原样留一份备份（既有行为）", Files.isRegularFile(backup));
        Config config = Config.load(jar);
        Manager pointed = new Manager(config, jar, models);
        try {
            String value = backupLine(pointed.doctorText());
            assertTrue(value, value.startsWith("[提示] ") && value.contains(ModelManager.PRE_SECRETS_BACKUP) && value.contains("手动删除"));
            assertFalse("提醒里不出现密钥", value.contains(KEY));
            assertFalse("提醒里不出现密钥", pointed.doctorText().contains(KEY));
        } finally { pointed.shutdown(); }

        Files.delete(backup);                                    // 用户确认各模型可用之后手动删掉
        Manager quiet = new Manager(config, jar, models);
        try {
            assertEquals("无", backupLine(quiet.doctorText()));
        } finally { quiet.shutdown(); }
    }

    @Test public void aFreshInstallWithoutAnyMigrationStaysQuiet() throws Exception {
        Path jar = tmp.newFolder("fresh").toPath();
        Manager manager = new Manager(Config.load(jar), jar, ModelManager.load(jar));
        try {
            assertEquals("无", backupLine(manager.doctorText()));
        } finally { manager.shutdown(); }
    }
}
