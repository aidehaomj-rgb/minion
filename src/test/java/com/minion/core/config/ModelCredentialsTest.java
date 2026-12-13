package com.minion.core.config;

import com.minion.core.security.SecretRef;
import com.minion.core.security.SecretStore;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

/**
 * model.json 的密钥收口（2026-12-13 WP3）：开了 credentials.protect 时文件里只存 secret:cred.model.<显示名> 引用，
 * 值在 SecretStore 里；旧明文先备份再迁移；命令行只读时解得开引用但不写盘；密钥库出任何毛病都不会把密钥变成空的。
 * DPAPI 走可注入的 mock（与 CredentialMigrationTest 同一套），不依赖本机 crypt32
 */
public class ModelCredentialsTest {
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

    /** DPAPI 不可用、又没设主密码：密钥库用不了（另一个 Windows 用户拿到这份目录也是这个结果） */
    private static final class BrokenDpapi implements SecretStore.Dpapi {
        public byte[] protect(byte[] plain) throws Exception { throw new IllegalStateException("DPAPI 不可用"); }
        public byte[] unprotect(byte[] blob) throws Exception { throw new IllegalStateException("DPAPI 不可用"); }
    }

    private static final String NAME_A = "内网 70B", NAME_B = "备用", NAME_C = "third";
    private static final String KEY_A = "sk-live-aaa", KEY_C = "sk-live-ccc";
    private static final String REF_A = SecretRef.name(ModelManager.CREDENTIAL_PREFIX, SecretRef.slug(NAME_A));
    private static final String REF_C = SecretRef.name(ModelManager.CREDENTIAL_PREFIX, SecretRef.slug(NAME_C));

    /** 旧版本落盘的样子：两把明文密钥、一个没填密钥的模型 */
    private static final String PLAIN = "{\"models\":[" + model(NAME_A, KEY_A) + "," + model(NAME_B, "") + ","
            + model(NAME_C, KEY_C) + "],\"currentModelName\":\"" + NAME_A + "\",\"defaultModelName\":\"" + NAME_A
            + "\",\"contextTriggerMigrationVersion\":2}";

    private static String model(String name, String key) {
        return "{\"displayName\":\"" + name + "\",\"url\":\"http://h/v1/chat/completions\",\"apiKey\":\"" + key
                + "\",\"modelName\":\"m\",\"provider\":\"\",\"thinking\":false,\"reasoningEffort\":\"max\","
                + "\"maxOutputTokens\":8192,\"maxContextTokens\":131072,\"compressThreshold\":0.8,"
                + "\"stableContextTokens\":0,\"keepRecentMessages\":50}";
    }

    private Path jar(String name) throws Exception { return tmp.newFolder(name).toPath(); }
    private static Path file(Path jar) { return jar.resolve(ModelManager.FILE_NAME); }
    private static Path backup(Path jar) { return jar.resolve(ModelManager.PRE_SECRETS_BACKUP); }

    private static void write(Path file, String text) throws Exception {
        Files.createDirectories(file.getParent());
        Files.write(file, text.getBytes(StandardCharsets.UTF_8));
    }

    private static String read(Path file) throws Exception {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    private static SecretStore vault(Path jar, SecretStore.Dpapi dpapi) { return new SecretStore(jar, true, dpapi); }

    private static ModelConfig withKey(ModelManager m, String name, String key) {
        ModelConfig edited = m.get(name).copy();
        edited.apiKey = key;
        return edited;
    }

    @Test public void plaintextFileIsBackedUpThenMigratedToReferencesAndComesBackAsPlaintext() throws Exception {
        Path jar = jar("migrate");
        write(file(jar), PLAIN);
        SecretStore secrets = vault(jar, new MockDpapi());
        ModelManager m = ModelManager.load(jar, secrets, true);
        // 内存里是明文：读 apiKey 的地方都不用改
        assertEquals(KEY_A, m.get(NAME_A).apiKey);
        assertEquals(KEY_C, m.get(NAME_C).apiKey);
        assertEquals("", m.get(NAME_B).apiKey);
        assertNull(m.credentialWarning());
        // 文件里只有引用；没填密钥的模型不留引用
        String onDisk = read(file(jar));
        assertFalse(onDisk, onDisk.contains(KEY_A) || onDisk.contains(KEY_C));
        assertTrue(onDisk, onDisk.contains("\"apiKey\":\"secret:" + REF_A + "\""));
        assertTrue(onDisk, onDisk.contains("\"apiKey\":\"secret:" + REF_C + "\""));
        assertTrue(onDisk, onDisk.contains("\"apiKey\":\"\""));
        assertEquals("迁移前的明文原样留一份备份", PLAIN, read(backup(jar)));
        assertEquals(KEY_A, secrets.get(REF_A));
        assertEquals(KEY_C, secrets.get(REF_C));
        assertEquals("只有填了的密钥进密钥库", 2, secrets.list().size());

        // 轮换密钥：引用名不变，变的是密钥库里的值；迁移前的那份备份不被改写
        assertTrue(m.update(withKey(m, NAME_C, "sk-live-ccc-rotated")));
        String rotated = read(file(jar));
        assertTrue(rotated, rotated.contains("\"apiKey\":\"secret:" + REF_C + "\""));
        assertFalse(rotated, rotated.contains("rotated"));
        assertEquals("sk-live-ccc-rotated", secrets.get(REF_C));
        assertEquals(PLAIN, read(backup(jar)));

        // 重启再读（模型切换也走同一条路）
        ModelManager again = ModelManager.load(jar, secrets, true);
        assertEquals(KEY_A, again.get(NAME_A).apiKey);
        assertEquals("sk-live-ccc-rotated", again.get(NAME_C).apiKey);
        assertTrue(again.setCurrent(NAME_C));
        assertEquals("sk-live-ccc-rotated", ModelManager.load(jar, secrets, true).current().apiKey);

        // 删掉模型：它的密钥条目跟着回收，别的还在
        assertTrue(again.remove(NAME_C));
        assertEquals(java.util.Arrays.asList(REF_A), secrets.list());
    }

    @Test public void protectionOffNeverTouchesTheFileAndRestoresReferencesToPlaintext() throws Exception {
        // 回退开关关着：明文进来明文出去，不建密钥库、不留备份
        Path plain = jar("protect-off");
        write(file(plain), PLAIN);
        ModelManager m = ModelManager.load(plain, vault(plain, new MockDpapi()), false);
        assertEquals(KEY_A, m.get(NAME_A).apiKey);
        m.update(withKey(m, NAME_B, "sk-added-with-protection-off"));
        String onDisk = read(file(plain));
        assertTrue(onDisk, onDisk.contains(KEY_A) && onDisk.contains("sk-added-with-protection-off"));
        assertFalse(onDisk, onDisk.contains("secret:"));
        assertFalse(Files.exists(plain.resolve(".minion")));
        assertFalse(Files.exists(backup(plain)));

        // 先开着收口迁移，再关掉：引用还原成明文写回文件（迁移前备份还在）
        Path off = jar("protect-off-later");
        write(file(off), PLAIN);
        SecretStore secrets = vault(off, new MockDpapi());
        ModelManager.load(off, secrets, true);
        assertFalse(read(file(off)).contains(KEY_A));
        ModelManager unprotected = ModelManager.load(off, secrets, false);
        assertEquals(KEY_A, unprotected.get(NAME_A).apiKey);
        assertTrue(read(file(off)).contains(KEY_A));
        assertFalse(read(file(off)).contains("secret:"));
        assertEquals(PLAIN, read(backup(off)));
    }

    @Test public void oneMissingEntryBlanksOnlyThatModelAndItsPlaceholderSurvivesSaves() throws Exception {
        Path jar = jar("missing-entry");
        write(file(jar), PLAIN);
        SecretStore secrets = vault(jar, new MockDpapi());
        ModelManager.load(jar, secrets, true);
        secrets.delete(REF_C);                                 // 密钥库里的条目丢了
        ModelManager m = ModelManager.load(jar, secrets, true);
        assertEquals(KEY_A, m.get(NAME_A).apiKey);
        assertEquals("解不开的那一把在内存里是空的", "", m.get(NAME_C).apiKey);
        String warning = m.credentialWarning();
        assertTrue(warning, warning.contains("1 项凭据无法解密") && warning.contains(REF_C));
        assertFalse(warning, warning.contains("sk-"));

        // 存一次与密钥无关的改动：解不开的那一格占位原样留在文件里，不会变成空密钥、也不会被写成别的
        assertTrue(m.setDefault(NAME_A));
        String onDisk = read(file(jar));
        assertTrue(onDisk, onDisk.contains("\"apiKey\":\"secret:" + REF_C + "\""));
        assertTrue(onDisk, onDisk.contains("\"apiKey\":\"secret:" + REF_A + "\""));

        // 重新填上就接得回去
        assertTrue(m.update(withKey(m, NAME_C, "sk-retyped")));
        ModelManager healed = ModelManager.load(jar, secrets, true);
        assertEquals("sk-retyped", healed.get(NAME_C).apiKey);
        assertEquals(KEY_A, healed.get(NAME_A).apiKey);
        assertNull(healed.credentialWarning());
    }

    /**
     * 凭据层自己出错时的兜底（2026-12-13 审查意见）：文件里的 secret: 引用不能原样进内存——连接会拿它当密钥用。
     * 以前这里「按原样读入」，内存里的密钥栏就是引用字符串；现在按解不开处理（内存里置空、命令行据此报配置错误）
     */
    @Test public void whenTheCredentialLayerItselfFailsReferencesNeverReachMemoryAsKeys() throws Exception {
        Path jar = jar("stranded");
        SecretStore secrets = vault(jar, new MockDpapi());
        ModelManager m = ModelManager.loadReadOnly(jar, secrets);
        String onDisk = "{\"models\":[" + model(NAME_A, SecretRef.format(REF_A)) + "," + model(NAME_C, KEY_C) + "],"
                + "\"currentModelName\":\"" + NAME_A + "\",\"defaultModelName\":\"" + NAME_A + "\"}";
        // 第一次 of(disk) 正常、第二次 of(memory) 抛异常：模拟凭据层在换算途中出错
        com.minion.core.security.CredentialProtector.Slots failing = new com.minion.core.security.CredentialProtector.Slots() {
            int calls;
            @Override public java.util.List<com.minion.core.security.CredentialProtector.Slot> of(
                    com.google.gson.JsonElement tree) {
                if (++calls == 2) throw new IllegalStateException("模拟凭据层出错");
                return ModelManager.credentialSlots(tree);
            }
        };
        assertTrue(m.readProtected(new com.google.gson.JsonParser().parse(onDisk), failing));

        ModelConfig a = m.get(NAME_A), c = m.get(NAME_C);
        assertEquals("引用字符串不能当密钥进内存", "", a.apiKey);
        assertEquals("旧明文不受连累", KEY_C, c.apiKey);
        assertTrue("按解不开处理：命令行据此报配置错误、一个请求都不发", m.credentialUnresolved(a));
        assertFalse(m.credentialUnresolved(c));
        String warning = m.credentialWarning();
        assertTrue(warning, warning.contains("凭据收口这一步出错") && warning.contains(REF_A));
        assertFalse("警告里只出现密钥名，不出现整条引用", warning.contains(SecretRef.format(REF_A)));
    }

    /** master.key 是按用户包裹的：目录被别的用户拿走后一把也解不开；这时不改写文件，原用户回来还接得上 */
    @Test public void anotherUsersProfileCannotDecryptAndTheFileIsLeftAlone() throws Exception {
        Path jar = jar("other-user");
        write(file(jar), PLAIN);
        ModelManager.load(jar, vault(jar, new MockDpapi()), true);
        String migrated = read(file(jar));
        SecretStore stranger = vault(jar, new BrokenDpapi());
        ModelManager m = ModelManager.load(jar, stranger, true);
        assertEquals("", m.get(NAME_A).apiKey);
        assertEquals("", m.get(NAME_C).apiKey);
        assertTrue(m.credentialWarning(), m.credentialWarning().contains("2 项凭据无法解密"));
        assertTrue(m.setCurrent(NAME_A));                     // 原样存一次
        assertEquals(migrated, read(file(jar)));
        // 回到原用户：引用还在，照旧解得开
        assertEquals(KEY_A, ModelManager.loadReadOnly(jar, vault(jar, new MockDpapi())).get(NAME_A).apiKey);
    }

    @Test public void vaultDownAtMigrationTimeKeepsEveryKeyInPlaintext() throws Exception {
        Path jar = jar("vault-down");
        write(file(jar), PLAIN);
        ModelManager m = ModelManager.load(jar, vault(jar, new BrokenDpapi()), true);
        assertEquals(KEY_A, m.get(NAME_A).apiKey);
        assertEquals(KEY_C, m.get(NAME_C).apiKey);
        assertEquals("迁移不了：文件一个字节不动，也不留备份", PLAIN, read(file(jar)));
        assertFalse(Files.exists(backup(jar)));
        assertTrue(m.credentialWarning(), m.credentialWarning().contains("密钥库不可用"));
        // 这时照常改配置：整份文件按明文落盘，没有哪一把变成空的
        assertTrue(m.update(withKey(m, NAME_B, "sk-added-while-vault-down")));
        String onDisk = read(file(jar));
        assertTrue(onDisk, onDisk.contains(KEY_A) && onDisk.contains(KEY_C) && onDisk.contains("sk-added-while-vault-down"));
        assertFalse(onDisk, onDisk.contains("secret:"));
        ModelManager reloaded = ModelManager.load(jar, vault(jar, new BrokenDpapi()), true);
        assertEquals(KEY_A, reloaded.get(NAME_A).apiKey);
        assertEquals("sk-added-while-vault-down", reloaded.get(NAME_B).apiKey);
    }

    /** 保存到一半密钥库才写不了：整棵树退回明文，不写半截引用，更不会留下空的 apiKey */
    @Test public void vaultFailingDuringSaveFallsBackToPlaintextForEveryKey() throws Exception {
        Path jar = jar("save-fails");
        write(file(jar), PLAIN);
        SecretStore secrets = vault(jar, new MockDpapi());
        ModelManager m = ModelManager.load(jar, secrets, true);
        assertFalse(read(file(jar)).contains(KEY_A));         // 已经迁移成引用
        Files.createDirectories(jar.resolve(".minion").resolve("secrets.json.tmp"));   // 密钥库的临时文件名被占住
        assertTrue(m.update(withKey(m, NAME_B, "sk-added-during-outage")));
        String onDisk = read(file(jar));
        assertTrue(onDisk, onDisk.contains(KEY_A) && onDisk.contains(KEY_C) && onDisk.contains("sk-added-during-outage"));
        assertFalse(onDisk, onDisk.contains("secret:") || onDisk.contains("\"apiKey\":\"\""));
        ModelManager reloaded = ModelManager.load(jar, secrets, true);
        assertEquals(KEY_A, reloaded.get(NAME_A).apiKey);
        assertEquals("sk-added-during-outage", reloaded.get(NAME_B).apiKey);
        assertNull(reloaded.credentialWarning());
    }

    @Test public void readOnlyLoadsResolveReferencesButNeverMigrateOrWrite() throws Exception {
        // 明文文件：明文读，不迁移、不建密钥库、不留备份
        Path jar = jar("read-only");
        write(file(jar), PLAIN);
        SecretStore secrets = vault(jar, new MockDpapi());
        assertEquals(KEY_A, ModelManager.loadReadOnly(jar, secrets).defaultModel().apiKey);
        assertEquals(PLAIN, read(file(jar)));
        assertFalse(Files.exists(jar.resolve(".minion")));
        assertFalse(Files.exists(backup(jar)));

        // 界面迁移之后：命令行解得开引用，文件不动
        ModelManager.load(jar, secrets, true);
        String migrated = read(file(jar));
        assertFalse(migrated.contains(KEY_A));
        assertEquals(KEY_A, ModelManager.loadReadOnly(jar, secrets).defaultModel().apiKey);
        assertEquals(KEY_C, ModelManager.loadReadOnly(jar, secrets).get(NAME_C).apiKey);
        assertEquals(migrated, read(file(jar)));

        // 没接密钥库 / 密钥库打不开：解不开的按空值并说明是哪一条；引用字符串本身不会当成密钥
        ModelManager bare = ModelManager.loadReadOnly(jar);
        assertEquals("", bare.defaultModel().apiKey);
        assertTrue(bare.credentialWarning(), bare.credentialWarning().contains("2 项凭据无法解密"));
        ModelManager locked = ModelManager.loadReadOnly(jar, vault(jar, new BrokenDpapi()));
        assertEquals("", locked.get(NAME_A).apiKey);
        assertTrue(locked.credentialWarning(), locked.credentialWarning().contains("密钥库不可用"));
    }

    /** 引用被抄进了内存对象（手改、别处复制过来的配置）：写回去还是引用，不会把 secret: 这串字当成密钥存进密钥库 */
    @Test public void aReferenceInMemoryIsWrittenBackAsAReferenceNotStoredAsTheKey() throws Exception {
        Path jar = jar("reference-in-memory");
        write(file(jar), PLAIN);
        SecretStore secrets = vault(jar, new MockDpapi());
        ModelManager m = ModelManager.load(jar, secrets, true);
        assertTrue(m.update(withKey(m, NAME_C, "secret:" + REF_A)));
        assertEquals(KEY_A, secrets.get(REF_A));
        assertTrue(read(file(jar)).contains("\"apiKey\":\"secret:" + REF_A + "\""));
        assertEquals("读回来是那一格引用的密钥", KEY_A, ModelManager.load(jar, secrets, true).get(NAME_C).apiKey);
    }

    /** 读不了、结构对不上的文件：还是先备份 .bak 再重建默认（与收口之前逐个相同），不会误留迁移备份 */
    @Test public void unusableFilesKeepTheBackupAndRebuildBehaviour() throws Exception {
        String[] unusable = {"not json at all", "[]", "{\"models\":\"x\"}", "{\"models\":[]}"};
        for (int i = 0; i < unusable.length; i++) {
            Path jar = jar("unusable-" + i);
            write(file(jar), unusable[i]);
            ModelManager m = ModelManager.load(jar, vault(jar, new MockDpapi()), true);
            assertEquals(2, m.list().size());
            assertEquals(unusable[i], read(jar.resolve("model.json.bak")));
            assertFalse(Files.exists(backup(jar)));
        }
    }

    /** 手改文件出现重名：两把密钥各存各的，不并成一把 */
    @Test public void duplicateDisplayNamesKeepSeparateKeys() throws Exception {
        Path jar = jar("duplicates");
        write(file(jar), "{\"models\":[" + model("same", "sk-first") + "," + model("same", "sk-second") + "]}");
        SecretStore secrets = vault(jar, new MockDpapi());
        assertEquals("sk-first", ModelManager.load(jar, secrets, true).get("same").apiKey);
        assertEquals("sk-first", secrets.get(SecretRef.name(ModelManager.CREDENTIAL_PREFIX, SecretRef.slug("same"))));
        assertEquals("sk-second", secrets.get(SecretRef.name(ModelManager.CREDENTIAL_PREFIX, SecretRef.slug("same"), "dup1")));
        assertFalse(read(file(jar)).contains("sk-first") || read(file(jar)).contains("sk-second"));
    }
}
