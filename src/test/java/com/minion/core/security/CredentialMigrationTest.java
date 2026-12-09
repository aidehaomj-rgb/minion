package com.minion.core.security;

import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.mcp.McpServer;
import com.minion.core.mcp.McpStore;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.db.DataSourceConfig;
import com.minion.core.tools.plugin.ToolStore;
import com.minion.core.tools.security.SecretsTool;
import com.minion.core.tools.ssh.SshConnection;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/**
 * tools.json / mcp.json 的凭据收口（2026-12-07 W4）：旧明文文件读入时自动迁移成 secret: 引用，磁盘上不再有明文，
 * 重启后解回明文；密钥库不可用时退回明文不丢配置。DPAPI 走可注入的 mock，不依赖本机 crypt32。
 */
public class CredentialMigrationTest {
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

    /** DPAPI 完全不可用，又没设主密码：密钥库用不了 */
    private static final class BrokenDpapi implements SecretStore.Dpapi {
        public byte[] protect(byte[] plain) throws Exception { throw new IllegalStateException("DPAPI 不可用"); }
        public byte[] unprotect(byte[] blob) throws Exception { throw new IllegalStateException("DPAPI 不可用"); }
    }

    /** 旧版本落盘的样子：密码、口令全是明文（中文名、带空格的密码也在内） */
    private static final String TOOLS_PLAIN = "{\n"
            + "  \"browser\": {\"path\": \"\"},\n"
            + "  \"mysql\": {\"current\": \"prod\", \"dataSources\": [\n"
            + "    {\"name\": \"prod\", \"url\": \"jdbc:mysql://h/db\", \"user\": \"root\", \"password\": \"p@ss-prod\"},\n"
            + "    {\"name\": \"报表 库\", \"url\": \"jdbc:mysql://h/r\", \"user\": \"ro\", \"password\": \"中文 密码\"}]},\n"
            + "  \"postgresql\": {\"dataSources\": [{\"name\": \"empty\", \"password\": \"\"}]},\n"
            + "  \"oracle\": {},\n"
            + "  \"ssh\": {\"current\": \"jump\", \"connections\": [\n"
            + "    {\"name\": \"jump\", \"host\": \"10.0.0.1\", \"user\": \"op\", \"password\": \"ssh-pass\"},\n"
            + "    {\"name\": \"key\", \"host\": \"10.0.0.2\", \"user\": \"op\", \"privateKeyPath\": \"id_rsa\", \"passphrase\": \"key-pass\"}]}\n"
            + "}";
    private static final String[] TOOL_SECRETS = {"p@ss-prod", "中文 密码", "ssh-pass", "key-pass"};

    /** 旧版本的 mcp.json：鉴权头、API key、令牌，与普通头、普通环境变量混在一起 */
    private static final String MCP_PLAIN = "{\"servers\":["
            + "{\"name\":\"wiki\",\"transport\":\"streamable\",\"url\":\"https://mcp.example/mcp\",\"enabled\":true,"
            + "\"headers\":{\"Authorization\":\"Bearer abc-123\",\"Accept\":\"application/json\","
            + "\"X-Api-Key\":\"k-1-key\",\"X-Trace-Id\":\"trace-77\"},"
            + "\"env\":{\"API_TOKEN\":\"tok-456\",\"DB_PASSWORD\":\"pw-789\",\"PATH\":\"C:\\\\bin\"}},"
            + "{\"name\":\"fs\",\"transport\":\"stdio\",\"command\":\"node\",\"args\":[\"server.js\"],\"enabled\":false,"
            + "\"headers\":{},\"env\":{\"HOME\":\"C:\\\\Users\\\\x\",\"MY_SECRET\":\"s-3\"}}"
            + "]}";
    private static final String[] MCP_SECRETS = {"Bearer abc-123", "k-1-key", "tok-456", "pw-789", "s-3"};

    private Path jar(String name) throws Exception { return tmp.newFolder(name).toPath(); }

    private static void write(Path file, String text) throws Exception {
        Files.createDirectories(file.getParent());
        Files.write(file, text.getBytes(StandardCharsets.UTF_8));
    }

    private static String read(Path file) throws Exception {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    private static SecretStore vault(Path jar, SecretStore.Dpapi dpapi) {
        return new SecretStore(jar, true, dpapi);
    }

    private static DataSourceConfig source(ToolStore store, String db, String name) {
        for (DataSourceConfig ds : store.dbConfig(db).dataSources) if (name.equals(ds.name)) return ds;
        throw new AssertionError("没有数据源 " + name);
    }

    private static SshConnection connection(ToolStore store, String name) {
        for (SshConnection c : store.sshConfig().connections) if (name.equals(c.name)) return c;
        throw new AssertionError("没有连接 " + name);
    }

    private static String ref(String... parts) { return SecretRef.name(parts); }

    @Test public void plaintextToolsJsonIsMigratedToReferencesAndComesBackAsPlaintext() throws Exception {
        Path jar = jar("tools-migrate");
        Path file = jar.resolve("tools.json");
        write(file, TOOLS_PLAIN);
        SecretStore secrets = vault(jar, new MockDpapi());

        ToolStore store = ToolStore.load(jar, secrets, true);

        // 内存里是明文：连接、弹窗、脱敏这些读取方不用改
        assertEquals("p@ss-prod", source(store, "mysql", "prod").password);
        assertEquals("中文 密码", source(store, "mysql", "报表 库").password);
        assertEquals("", source(store, "postgresql", "empty").password);
        assertEquals("ssh-pass", connection(store, "jump").password);
        assertEquals("", connection(store, "jump").passphrase);
        assertEquals("", connection(store, "key").password);
        assertEquals("key-pass", connection(store, "key").passphrase);
        assertNull("没有解不开的引用", store.credentialWarning());

        // 磁盘上没有明文，只有引用；值在密钥库（密文）里
        String onDisk = read(file);
        for (String secret : TOOL_SECRETS) assertFalse(secret + " 不该留在 tools.json 里:\n" + onDisk, onDisk.contains(secret));
        String prodRef = ref(SecretRef.MANAGED_PREFIX + "tools", "mysql", SecretRef.slug("prod"), "password");
        assertTrue(onDisk, onDisk.contains("\"password\": \"secret:" + prodRef + "\""));
        assertTrue(onDisk, onDisk.contains("\"passphrase\": \"secret:"
                + ref(SecretRef.MANAGED_PREFIX + "tools", "ssh", SecretRef.slug("key"), "passphrase") + "\""));
        assertTrue("不敏感的字段原样留在文件里", onDisk.contains("\"user\": \"root\""));
        assertTrue(onDisk, onDisk.contains("\"url\": \"jdbc:mysql://h/r\""));
        String vaultFile = read(jar.resolve(".minion/secrets.json"));
        for (String secret : TOOL_SECRETS) assertFalse(secret + " 不该以明文进密钥库", vaultFile.contains(secret));
        assertEquals(sorted(Arrays.asList(prodRef,
                        ref(SecretRef.MANAGED_PREFIX + "tools", "mysql", SecretRef.slug("报表 库"), "password"),
                        ref(SecretRef.MANAGED_PREFIX + "tools", "ssh", SecretRef.slug("jump"), "password"),
                        ref(SecretRef.MANAGED_PREFIX + "tools", "ssh", SecretRef.slug("key"), "passphrase"))),
                sorted(secrets.list()));
        assertTrue("主密钥文件已生成", Files.isRegularFile(jar.resolve(".minion/master.key")));

        // 重启：引用解回明文，文件不再被改写
        long stamp = Files.getLastModifiedTime(file).toMillis();
        ToolStore reopened = ToolStore.load(jar, secrets, true);
        assertEquals("p@ss-prod", source(reopened, "mysql", "prod").password);
        assertEquals("中文 密码", source(reopened, "mysql", "报表 库").password);
        assertEquals("key-pass", connection(reopened, "key").passphrase);
        assertEquals(onDisk, read(file));
        assertEquals("第二次读入不该再写文件", stamp, Files.getLastModifiedTime(file).toMillis());
    }

    @Test public void editsSaveThroughTheVaultAndRenamedOrDeletedEntriesRetireTheirSecrets() throws Exception {
        Path jar = jar("tools-edit");
        Path file = jar.resolve("tools.json");
        write(file, TOOLS_PLAIN);
        SecretStore secrets = vault(jar, new MockDpapi());
        ToolStore store = ToolStore.load(jar, secrets, true);
        String prodRef = ref(SecretRef.MANAGED_PREFIX + "tools", "mysql", SecretRef.slug("prod"), "password");
        String jumpRef = ref(SecretRef.MANAGED_PREFIX + "tools", "ssh", SecretRef.slug("jump"), "password");
        String keyRef = ref(SecretRef.MANAGED_PREFIX + "tools", "ssh", SecretRef.slug("key"), "passphrase");

        source(store, "mysql", "prod").password = "rotated-1";
        store.save();
        assertEquals("rotated-1", secrets.get(prodRef));
        assertFalse("新密码也不落明文", read(file).contains("rotated-1"));
        assertEquals("rotated-1", source(ToolStore.load(jar, secrets, true), "mysql", "prod").password);

        // 数据源改名：密钥跟着换名，旧名下的条目回收
        source(store, "mysql", "prod").name = "prod2";
        store.dbConfig("mysql").current = "prod2";
        store.save();
        String renamedRef = ref(SecretRef.MANAGED_PREFIX + "tools", "mysql", SecretRef.slug("prod2"), "password");
        assertFalse("改名前的条目已回收", secrets.list().contains(prodRef));
        assertEquals("rotated-1", secrets.get(renamedRef));
        assertTrue(read(file).contains("\"password\": \"secret:" + renamedRef + "\""));

        // 删掉一条 ssh 连接：它的密码一起回收，别的条目不动
        store.sshConfig().connections.removeIf(c -> "jump".equals(c.name));
        store.save();
        assertFalse(secrets.list().contains(jumpRef));
        assertTrue(secrets.list().contains(keyRef));
        ToolStore reopened = ToolStore.load(jar, secrets, true);
        assertEquals("rotated-1", source(reopened, "mysql", "prod2").password);
        assertEquals(1, reopened.sshConfig().connections.size());
    }

    @Test public void plaintextMcpJsonMigratesOnlyTheSensitiveKeys() throws Exception {
        Path jar = jar("mcp-migrate");
        Path file = jar.resolve("mcp.json");
        write(file, MCP_PLAIN);
        SecretStore secrets = vault(jar, new MockDpapi());

        McpStore store = McpStore.load(jar, secrets, true);
        McpServer wiki = store.list().get(0), fs = store.list().get(1);
        assertEquals("Bearer abc-123", wiki.headers.get("Authorization"));
        assertEquals("application/json", wiki.headers.get("Accept"));
        assertEquals("k-1-key", wiki.headers.get("X-Api-Key"));
        assertEquals("tok-456", wiki.env.get("API_TOKEN"));
        assertEquals("pw-789", wiki.env.get("DB_PASSWORD"));
        assertEquals("C:\\bin", wiki.env.get("PATH"));
        assertEquals("s-3", fs.env.get("MY_SECRET"));
        assertNull(store.credentialWarning());

        String onDisk = read(file);
        for (String secret : MCP_SECRETS) assertFalse(secret + " 不该留在 mcp.json 里:\n" + onDisk, onDisk.contains(secret));
        assertTrue(onDisk, onDisk.contains("\"Authorization\":\"secret:"
                + ref(SecretRef.MANAGED_PREFIX + "mcp", SecretRef.slug("wiki"), "h", SecretRef.slug("Authorization")) + "\""));
        assertTrue(onDisk, onDisk.contains("\"DB_PASSWORD\":\"secret:")
                && onDisk.contains("\"X-Api-Key\":\"secret:"));
        // 不敏感的头和环境变量原样留在文件里
        assertTrue(onDisk, onDisk.contains("\"Accept\":\"application/json\""));
        assertTrue(onDisk, onDisk.contains("\"X-Trace-Id\":\"trace-77\""));
        assertTrue(onDisk, onDisk.contains("\"PATH\":\"C:\\\\bin\""));
        assertTrue(onDisk, onDisk.contains("\"HOME\":\"C:\\\\Users\\\\x\""));
        assertEquals(5, secrets.list().size());

        McpStore reopened = McpStore.load(jar, secrets, true);
        assertEquals("Bearer abc-123", reopened.list().get(0).headers.get("Authorization"));
        assertEquals("k-1-key", reopened.list().get(0).headers.get("X-Api-Key"));
        assertEquals("pw-789", reopened.list().get(0).env.get("DB_PASSWORD"));
        assertEquals("s-3", reopened.list().get(1).env.get("MY_SECRET"));
        assertEquals(onDisk, read(file));

        // 改了鉴权头再保存：密钥库更新，文件里没有明文；删掉服务器后它的密钥回收
        reopened.list().get(0).headers.put("Authorization", "Bearer rotated-9");
        reopened.save();
        assertFalse(read(file).contains("Bearer rotated-9"));
        assertEquals("Bearer rotated-9", McpStore.load(jar, secrets, true).list().get(0).headers.get("Authorization"));
        reopened.list().remove(1);
        reopened.save();
        assertFalse(secrets.list().contains(
                ref(SecretRef.MANAGED_PREFIX + "mcp", SecretRef.slug("fs"), "e", SecretRef.slug("MY_SECRET"))));
        assertEquals(4, secrets.list().size());
    }

    @Test public void anUnavailableVaultFallsBackToPlaintextAndNothingIsLost() throws Exception {
        Path jar = jar("fallback");
        Path toolsFile = jar.resolve("tools.json"), mcpFile = jar.resolve("mcp.json");
        write(toolsFile, TOOLS_PLAIN);
        write(mcpFile, MCP_PLAIN);
        SecretStore broken = vault(jar, new BrokenDpapi());

        ToolStore tools = ToolStore.load(jar, broken, true);
        McpStore mcp = McpStore.load(jar, broken, true);
        assertEquals("p@ss-prod", source(tools, "mysql", "prod").password);
        assertEquals("key-pass", connection(tools, "key").passphrase);
        assertEquals("Bearer abc-123", mcp.list().get(0).headers.get("Authorization"));
        assertEquals("读入不改写文件", TOOLS_PLAIN, read(toolsFile));
        assertEquals(MCP_PLAIN, read(mcpFile));
        assertTrue("/doctor 能看到退回了明文: " + tools.credentialWarning(),
                tools.credentialWarning().contains("密钥库不可用") && tools.credentialWarning().contains("DPAPI 不可用"));
        assertTrue(mcp.credentialWarning().contains("密钥库不可用"));

        // 修改后保存：照旧写明文，重启后读得回来
        source(tools, "mysql", "prod").password = "edited-in-plaintext";
        tools.save();
        mcp.list().get(0).headers.put("Authorization", "Bearer edited");
        mcp.save();
        assertEquals("edited-in-plaintext", source(ToolStore.load(jar, broken, true), "mysql", "prod").password);
        assertEquals("Bearer edited", McpStore.load(jar, broken, true).list().get(0).headers.get("Authorization"));
        assertFalse("密钥库不可用时不该建出主密钥文件", Files.exists(jar.resolve(".minion/master.key")));
        assertFalse(Files.exists(jar.resolve(".minion/secrets.json")));
    }

    @Test public void referencesThatCannotBeResolvedAreKeptOnDiskAndReported() throws Exception {
        Path jar = jar("locked");
        Path file = jar.resolve("tools.json");
        write(file, TOOLS_PLAIN);
        SecretStore secrets = vault(jar, new MockDpapi());
        ToolStore.load(jar, secrets, true);                 // 先正常迁移
        Files.delete(jar.resolve(".minion/secrets.json"));  // 密钥库条目丢了（比如只备份恢复了 tools.json）

        ToolStore store = ToolStore.load(jar, secrets, true);
        DataSourceConfig prod = source(store, "mysql", "prod");
        assertEquals("解不开的引用在内存里是空串", "", prod.password);
        assertEquals("其余字段照常", "root", prod.user);
        String warning = store.credentialWarning();
        assertTrue(warning, warning.contains("4 项凭据无法解密"));
        String prodRef = ref(SecretRef.MANAGED_PREFIX + "tools", "mysql", SecretRef.slug("prod"), "password");
        String jumpRef = ref(SecretRef.MANAGED_PREFIX + "tools", "ssh", SecretRef.slug("jump"), "password");
        assertTrue(warning, warning.contains(prodRef) && warning.contains(jumpRef));

        // 落盘时不拿空串覆盖占位：密钥库恢复后还能解开
        store.save();
        assertTrue(read(file).contains("\"password\": \"secret:" + prodRef + "\""));
        secrets.set(prodRef, "restored");
        ToolStore recovered = ToolStore.load(jar, secrets, true);
        assertEquals("restored", source(recovered, "mysql", "prod").password);
        assertTrue("其余三项仍解不开", recovered.credentialWarning().contains("3 项凭据无法解密"));

        // 用户重新填写：新密码写进同一个密钥名下，占位解得开了
        connection(recovered, "jump").password = "typed-again";
        recovered.save();
        assertFalse(read(file).contains("typed-again"));
        assertEquals("typed-again", secrets.get(jumpRef));
        ToolStore after = ToolStore.load(jar, secrets, true);
        assertEquals("typed-again", connection(after, "jump").password);
        assertTrue(after.credentialWarning().contains("2 项凭据无法解密"));
    }

    /** 审计 P0-5：密钥库够不着（没接 / 收口关着 / 保存到一半才失败）的时候保存，解不开的占位照样留在文件里 */
    @Test public void unresolvedReferencesSurviveSavesWhileTheVaultIsUnreachable() throws Exception {
        String prodRef = ref(SecretRef.MANAGED_PREFIX + "tools", "mysql", SecretRef.slug("prod"), "password");
        String reportRef = ref(SecretRef.MANAGED_PREFIX + "tools", "mysql", SecretRef.slug("报表 库"), "password");
        String authRef = ref(SecretRef.MANAGED_PREFIX + "mcp", SecretRef.slug("wiki"), "h", SecretRef.slug("Authorization"));

        // 1) 没接密钥库（load(jar)）：引用解不开，内存里是空串
        Path bare = jar("no-vault");
        write(bare.resolve("tools.json"), TOOLS_PLAIN);
        write(bare.resolve("mcp.json"), MCP_PLAIN);
        ToolStore.load(bare, vault(bare, new MockDpapi()), true);     // 先正常迁移成引用
        McpStore.load(bare, vault(bare, new MockDpapi()), true);
        ToolStore bareTools = ToolStore.load(bare);
        McpStore bareMcp = McpStore.load(bare);
        assertEquals("", source(bareTools, "mysql", "prod").password);
        assertEquals("", bareMcp.list().get(0).headers.get("Authorization"));
        bareTools.save();
        bareMcp.save();
        assertTrue("没接密钥库时保存，引用要原样留在 tools.json 里",
                read(bare.resolve("tools.json")).contains("\"password\": \"secret:" + prodRef + "\""));
        assertTrue(read(bare.resolve("mcp.json")).contains("\"Authorization\":\"secret:" + authRef + "\""));
        // 用户重新填过的那一格按明文落盘，其余占位不动
        source(bareTools, "mysql", "prod").password = "typed-without-vault";
        bareTools.save();
        String onDisk = read(bare.resolve("tools.json"));
        assertTrue(onDisk, onDisk.contains("\"password\": \"typed-without-vault\""));
        assertTrue(onDisk, onDisk.contains("\"password\": \"secret:" + reportRef + "\""));

        // 2) 收口关着（credentials.protect=false），而密钥库里的条目又丢了
        Path off = jar("protect-off-locked");
        write(off.resolve("tools.json"), TOOLS_PLAIN);
        SecretStore offSecrets = vault(off, new MockDpapi());
        ToolStore.load(off, offSecrets, true);
        Files.delete(off.resolve(".minion/secrets.json"));
        ToolStore offTools = ToolStore.load(off, offSecrets, false);
        assertEquals("", source(offTools, "mysql", "prod").password);
        assertTrue(offTools.credentialWarning().contains("4 项凭据无法解密"));
        offTools.save();
        assertTrue(read(off.resolve("tools.json")).contains("\"password\": \"secret:" + prodRef + "\""));

        // 3) 保存到一半密钥库才失败：整棵树退回明文，解不开的那个占位也要带回去，密钥库恢复后还接得上
        Path halfway = jar("halfway");
        Path file = halfway.resolve("tools.json");
        write(file, TOOLS_PLAIN.replace("\"p@ss-prod\"", "\"secret:cred.tools.old.password\""));
        ToolStore failing = ToolStore.load(halfway, vault(halfway, new BrokenDpapi()), true);
        assertEquals("", source(failing, "mysql", "prod").password);
        failing.save();
        String inPlaintext = read(file);
        assertTrue(inPlaintext, inPlaintext.contains("\"secret:cred.tools.old.password\""));
        assertTrue(inPlaintext, inPlaintext.contains("\"ssh-pass\""));
        assertTrue(failing.credentialWarning().contains("1 项凭据无法解密"));
        SecretStore healed = vault(halfway, new MockDpapi());
        healed.set("cred.tools.old.password", "recovered");
        assertEquals("recovered", source(ToolStore.load(halfway, healed, true), "mysql", "prod").password);
    }

    /** 审计 P0-6：真密码恰好以 secret: 开头的，就是个密码——不去密钥库查、不置空，照样加密收进密钥库 */
    @Test public void aPasswordThatHappensToStartWithSecretIsJustAPassword() throws Exception {
        Path jar = jar("secret-looking");
        write(jar.resolve("tools.json"), TOOLS_PLAIN.replace("\"p@ss-prod\"", "\"secret:my-password\""));
        write(jar.resolve("mcp.json"), MCP_PLAIN.replace("\"k-1-key\"", "\"secret:k-1-key\""));
        SecretStore secrets = vault(jar, new MockDpapi());
        ToolStore tools = ToolStore.load(jar, secrets, true);
        McpStore mcp = McpStore.load(jar, secrets, true);
        assertEquals("secret:my-password", source(tools, "mysql", "prod").password);
        assertEquals("secret:k-1-key", mcp.list().get(0).headers.get("X-Api-Key"));
        assertNull(tools.credentialWarning());
        assertNull(mcp.credentialWarning());
        String prodRef = ref(SecretRef.MANAGED_PREFIX + "tools", "mysql", SecretRef.slug("prod"), "password");
        assertEquals("secret:my-password", secrets.get(prodRef));
        assertFalse("文件里不留明文", read(jar.resolve("tools.json")).contains("secret:my-password"));
        assertFalse(read(jar.resolve("mcp.json")).contains("secret:k-1-key"));
        // 改了再存、重启再读，都还是这个密码
        source(tools, "mysql", "prod").password = "secret:another-one";
        tools.save();
        assertEquals("secret:another-one", source(ToolStore.load(jar, secrets, true), "mysql", "prod").password);
        assertEquals("secret:k-1-key", McpStore.load(jar, secrets, true).list().get(0).headers.get("X-Api-Key"));
    }

    @Test public void onlyManagedLookingValuesCountAsReferences() {
        assertEquals("cred.x", SecretRef.parse("secret:cred.x"));
        for (String notAReference : new String[]{"secret:my-password", "secret:db.main", "secret:", "secret:cred",
                "secret:cred.tools.a b", "secret:cred.tools.a!", " secret:cred.x", "secret:cred.x "})
            assertNull(notAReference, SecretRef.parse(notAReference));
        // 存储写出来的密钥名最长 80 个字符：刚好 80 的认，81 的不认
        char[] filler = new char[75];
        java.util.Arrays.fill(filler, 'x');
        String longest = "secret:cred." + new String(filler);
        assertEquals(80, longest.length() - "secret:".length());
        assertEquals(longest.substring("secret:".length()), SecretRef.parse(longest));
        assertNull(SecretRef.parse(longest + "x"));
    }

    @Test public void turningProtectionOffKeepsPlaintextAndWritesReferencesBackOut() throws Exception {
        Path jar = jar("protect-off");
        Path file = jar.resolve("tools.json");
        write(file, TOOLS_PLAIN);
        SecretStore secrets = vault(jar, new MockDpapi());

        ToolStore off = ToolStore.load(jar, secrets, false);
        assertEquals("p@ss-prod", source(off, "mysql", "prod").password);
        assertEquals("读入不改写文件", TOOLS_PLAIN, read(file));
        assertTrue("密钥库里什么都没写", secrets.list().isEmpty());
        source(off, "mysql", "prod").password = "typed-while-off";
        off.save();
        assertTrue(read(file).contains("\"password\": \"typed-while-off\""));
        assertTrue(secrets.list().isEmpty());

        // 先开着收口迁移成引用，再关掉：引用被还原成明文写回文件
        write(file, TOOLS_PLAIN);
        ToolStore.load(jar, secrets, true);
        assertFalse(read(file).contains("p@ss-prod"));
        ToolStore back = ToolStore.load(jar, secrets, false);
        assertEquals("p@ss-prod", source(back, "mysql", "prod").password);
        assertTrue(read(file).contains("\"password\": \"p@ss-prod\""));
        assertFalse(read(file).contains("secret:cred."));
    }

    @Test public void loadingWithoutAVaultKeepsTheOldPlaintextBehaviour() throws Exception {
        Path jar = jar("legacy");
        write(jar.resolve("tools.json"), TOOLS_PLAIN);
        write(jar.resolve("mcp.json"), MCP_PLAIN);

        ToolStore tools = ToolStore.load(jar);
        McpStore mcp = McpStore.load(jar);
        assertEquals("p@ss-prod", source(tools, "mysql", "prod").password);
        assertEquals("Bearer abc-123", mcp.list().get(0).headers.get("Authorization"));
        tools.save();
        mcp.save();
        assertTrue(read(jar.resolve("tools.json")).contains("p@ss-prod"));
        assertTrue(read(jar.resolve("mcp.json")).contains("Bearer abc-123"));
        assertFalse(Files.exists(jar.resolve(".minion")));
    }

    /** 结构对不上的文件照旧按损坏处理（备份 .bak 后落默认值），收口不让它变成异常 */
    @Test public void oddShapesStillTakeTheCorruptFileBackupPath() throws Exception {
        Path jar = jar("odd");
        write(jar.resolve("tools.json"), "{\"mysql\":{\"dataSources\":[\"not-an-object\",7,{\"password\":\"only-password\"}]},"
                + "\"ssh\":{\"connections\":{\"oops\":1}}}");
        write(jar.resolve("mcp.json"), "{\"servers\":[{\"headers\":[],\"env\":\"x\"},\"str\"]}");
        SecretStore secrets = vault(jar, new MockDpapi());

        ToolStore tools = ToolStore.load(jar, secrets, true);
        McpStore mcp = McpStore.load(jar, secrets, true);
        assertTrue(Files.isRegularFile(jar.resolve("tools.json.bak")));
        assertTrue(Files.isRegularFile(jar.resolve("mcp.json.bak")));
        assertTrue(tools.dbConfig("mysql").dataSources.isEmpty());
        assertTrue(tools.sshConfig().connections.isEmpty());
        assertTrue(mcp.list().isEmpty());
        assertTrue(read(jar.resolve("tools.json")).contains("\"browser\""));
        assertTrue(read(jar.resolve("mcp.json")).contains("\"servers\":[]"));
    }

    private static List<String> sorted(List<String> names) {
        List<String> copy = new java.util.ArrayList<String>(names);
        java.util.Collections.sort(copy);
        return copy;
    }

    @Test public void theSecretsToolLeavesManagedCredentialsAlone() throws Exception {
        Path jar = jar("secrets-tool");
        write(jar.resolve("tools.json"), TOOLS_PLAIN);
        SecretStore secrets = vault(jar, new MockDpapi());
        ToolStore.load(jar, secrets, true);
        secrets.set("db.main", "password-123");
        SecretsTool tool = new SecretsTool(secrets);
        String prodRef = ref(SecretRef.MANAGED_PREFIX + "tools", "mysql", SecretRef.slug("prod"), "password");

        String listed = tool.execute(args("list", null, null)).output;
        assertTrue(listed, listed.contains("db.main"));
        assertFalse("自动管理的条目不列明细", listed.contains("cred.tools."));
        assertTrue(listed, listed.contains("4 条"));

        ToolResult set = tool.execute(args("set", prodRef, "overridden"));
        assertFalse(set.output, set.ok);
        assertTrue(set.output, set.output.contains("自动维护"));
        assertEquals("p@ss-prod", secrets.get(prodRef));
        assertFalse(tool.execute(args("delete", prodRef, null)).ok);
        assertEquals("p@ss-prod", secrets.get(prodRef));
        assertEquals("已配置", tool.execute(args("exists", prodRef, null)).output);
        // 名字前后带空白：密钥库校验时会去掉空白，落到的还是同一条（审计 P1 #7）
        ToolResult padded = tool.execute(args("set", " " + prodRef, "overridden"));
        assertFalse(padded.output, padded.ok);
        assertEquals("p@ss-prod", secrets.get(prodRef));
        assertFalse(tool.execute(args("delete", prodRef + "\t", null)).ok);
        assertEquals("p@ss-prod", secrets.get(prodRef));
        assertTrue(SecretRef.isManaged(" cred.tools.a"));

        // 用户自己的条目照常增删
        assertEquals("已加密保存: mine", tool.execute(args("set", "mine", "v")).output);
        assertEquals("已删除: mine", tool.execute(args("delete", "mine", null)).output);
    }

    @Test public void secretNamesAreReadableStableAndLegal() {
        String chinese = SecretRef.slug("报表 库");
        assertTrue(chinese, chinese.matches("[a-z0-9_-]{1,31}"));
        assertTrue(SecretRef.slug("prod").matches("prod-[0-9a-f]{6}"));
        assertNotEquals("名字区分大小写，是两个条目", SecretRef.slug("Prod"), SecretRef.slug("prod"));
        assertNotEquals("换成下划线后会撞车的名字由哈希区分", SecretRef.slug("a b"), SecretRef.slug("a_b"));
        assertNotEquals(SecretRef.slug(""), SecretRef.slug("_"));
        char[] longName = new char[200];
        java.util.Arrays.fill(longName, 'x');
        String worst = ref(SecretRef.MANAGED_PREFIX + "mcp", SecretRef.slug(new String(longName)), "h",
                SecretRef.slug("X-SOME-VERY-LONG-HEADER-NAME-THAT-GOES-ON-AND-ON"));
        assertTrue(worst, worst.length() <= 80 && worst.matches("[A-Za-z0-9._-]{1,80}"));

        assertEquals("cred.x", SecretRef.parse("secret:cred.x"));
        assertNull(SecretRef.parse("secret:"));
        assertNull(SecretRef.parse("p@ss"));
        assertNull(SecretRef.parse(null));
        assertEquals("secret:cred.x", SecretRef.format("cred.x"));
        assertTrue(SecretRef.isManaged("cred.tools.a"));
        assertFalse(SecretRef.isManaged("db.main"));
        try {
            SecretRef.name("cred", "bad name!");
            fail("非法密钥名应当直接抛出");
        } catch (IllegalArgumentException expected) { }

        for (String key : new String[]{"Authorization", "x-api-key", "GITHUB_TOKEN", "client_secret", "db_password"})
            assertTrue(key, SecretRef.isSecretKey(key));
        for (String key : new String[]{"Accept", "PATH", "HOME", "X-Trace-Id"})
            assertFalse(key, SecretRef.isSecretKey(key));
        assertFalse(SecretRef.isSecretKey(null));
    }

    /** 回退开关：默认开；写 false 后 Config 读到关 */
    @Test public void protectionIsOnByDefaultAndCanBeTurnedOffInConfig() throws Exception {
        Path dir = jar("config");
        Config on = Config.load(dir);
        assertTrue(on.credentialsProtect());
        Files.write(on.externalFile(), "credentials.protect=false\n".getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);
        assertFalse(Config.load(dir).credentialsProtect());
    }

    private static JsonObject args(String action, String name, String value) {
        JsonObject o = new JsonObject();
        o.addProperty("action", action);
        if (name != null) o.addProperty("name", name);
        if (value != null) o.addProperty("value", value);
        return o;
    }
}
