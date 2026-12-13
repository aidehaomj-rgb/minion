package com.minion.gui.session;

import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.mcp.McpManager;
import com.minion.core.mcp.McpStore;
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
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;

import static org.junit.Assert.*;

/**
 * 凭据收口接到会话管理器上（2026-12-07 W4，无界面）：{@code /doctor} 的「凭据引用」一行报出解不开的引用、
 * 密钥库退回明文、以及回退开关关着的状态。密钥库走可注入的 mock，不依赖本机 crypt32。
 */
public class SessionManagerCredentialsWiringTest {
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

    private static final class BrokenDpapi implements SecretStore.Dpapi {
        public byte[] protect(byte[] plain) throws Exception { throw new IllegalStateException("DPAPI 不可用"); }
        public byte[] unprotect(byte[] blob) throws Exception { throw new IllegalStateException("DPAPI 不可用"); }
    }

    private static final ConfirmUi FAKE_UI = new ConfirmUi() {
        @Override public Decision ask(String message) { return Decision.REJECT; }
    };

    private static final class Manager extends SessionManager {
        Manager(Config config, Path jar, ToolPluginManager plugins, McpManager mcp) {
            super(FAKE_UI, config, jar, WorkspaceManager.load(jar), ModelManager.load(jar),
                    new ArrayList<Skill>(), plugins, mcp);
        }
        @Override public LlmClient newLlm(ModelConfig mc) { return new FakeLlmClient(); }
    }

    private static final String TOOLS_PLAIN = "{\"mysql\":{\"dataSources\":[{\"name\":\"prod\",\"user\":\"root\",\"password\":\"p@ss\"}]}}";
    private static final String MCP_PLAIN = "{\"servers\":[{\"name\":\"wiki\",\"url\":\"https://mcp.example/mcp\","
            + "\"headers\":{\"Authorization\":\"Bearer abc\"}}]}";

    private static void write(Path file, String text) throws Exception {
        Files.createDirectories(file.getParent());
        Files.write(file, text.getBytes(StandardCharsets.UTF_8));
    }

    /** /doctor 里「凭据引用」这一行去掉标签后的值 */
    private static String credentialLine(String doctor) {
        for (String line : doctor.split("\\r?\\n"))
            if (line.contains("凭据引用")) return line.substring(line.indexOf("凭据引用") + "凭据引用".length()).trim();
        return "（/doctor 输出里没有「凭据引用」这一行）:\n" + doctor;
    }

    @Test public void doctorIsQuietWhenTheVaultWorksAndNamesTheFilesWhenReferencesAreLocked() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        write(jar.resolve("tools.json"), TOOLS_PLAIN);
        write(jar.resolve("mcp.json"), MCP_PLAIN);
        SecretStore secrets = new SecretStore(jar, true, new MockDpapi());
        Config config = Config.load(jar);

        // 迁移成功：两个文件里都没有明文，/doctor 这一行不报警
        Manager healthy = new Manager(config, jar,
                new ToolPluginManager(ToolStore.load(jar, secrets, true)),
                new McpManager(McpStore.load(jar, secrets, true)));
        try {
            assertEquals("p@ss", healthy.plugins().store().dbConfig("mysql").dataSources.get(0).password);
            assertFalse(new String(Files.readAllBytes(jar.resolve("tools.json")), StandardCharsets.UTF_8).contains("p@ss"));
            assertFalse(new String(Files.readAllBytes(jar.resolve("mcp.json")), StandardCharsets.UTF_8).contains("Bearer abc"));
            assertEquals("无解不开的凭据", credentialLine(healthy.doctorText()));
        } finally { healthy.shutdown(); }

        // 密钥库条目丢了：引用解不开，/doctor 点名是哪两个文件、几项
        Files.delete(jar.resolve(".minion/secrets.json"));
        Manager locked = new Manager(config, jar,
                new ToolPluginManager(ToolStore.load(jar, secrets, true)),
                new McpManager(McpStore.load(jar, secrets, true)));
        try {
            assertEquals("", locked.plugins().store().dbConfig("mysql").dataSources.get(0).password);
            String line = credentialLine(locked.doctorText());
            assertTrue(line, line.startsWith("[警告] "));
            assertTrue(line, line.contains("tools.json：1 项凭据无法解密") && line.contains("mcp.json：1 项凭据无法解密"));
        } finally { locked.shutdown(); }
    }

    @Test public void doctorExplainsPlaintextFallbackAndTheKillSwitch() throws Exception {
        Path jar = tmp.newFolder("fallback").toPath();
        write(jar.resolve("tools.json"), TOOLS_PLAIN);
        Config config = Config.load(jar);
        SecretStore broken = new SecretStore(jar, true, new BrokenDpapi());   // DPAPI 不可用又没设主密码

        // 开关开着但密钥库不可用：退回明文，配置不丢，/doctor 说明原因
        Manager fallback = new Manager(config, jar,
                new ToolPluginManager(ToolStore.load(jar, broken, true)), null);
        try {
            assertEquals("p@ss", fallback.plugins().store().dbConfig("mysql").dataSources.get(0).password);
            assertEquals(TOOLS_PLAIN, new String(Files.readAllBytes(jar.resolve("tools.json")), StandardCharsets.UTF_8));
            String line = credentialLine(fallback.doctorText());
            assertTrue(line, line.contains("[警告]") && line.contains("tools.json：密钥库不可用"));
        } finally { fallback.shutdown(); }

        // 回退开关关着：明确说凭据是明文保存的
        Files.write(config.externalFile(), "credentials.protect=false\n".getBytes(StandardCharsets.UTF_8),
                StandardOpenOption.APPEND);
        Config off = Config.load(jar);
        assertFalse(off.credentialsProtect());
        Manager switchedOff = new Manager(off, jar,
                new ToolPluginManager(ToolStore.load(jar, new SecretStore(jar, true, new MockDpapi()), false)), null);
        try {
            // 2026-12-13 WP3：model.json 的 apiKey 也在收口范围内，关掉开关时这一行把三个文件都点出来
            assertEquals("已关闭（credentials.protect=false）：凭据明文保存在 tools.json / mcp.json / model.json",
                    credentialLine(switchedOff.doctorText()));
        } finally { switchedOff.shutdown(); }
    }
}
