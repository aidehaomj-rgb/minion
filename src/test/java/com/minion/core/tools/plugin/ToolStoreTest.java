package com.minion.core.tools.plugin;

import com.minion.core.tools.db.DataSourceConfig;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

/** tools.json：缺失生成默认（全不启用）/ 往返保存 / 损坏备份重建 / 未知 id */
public class ToolStoreTest {

    private Path dir() throws Exception {
        Path d = Files.createTempDirectory("tool-store-test");
        d.toFile().deleteOnExit();
        return d;
    }

    @Test
    public void loadMissingFileCreatesAllDisabledDefaults() throws Exception {
        Path d = dir();
        ToolStore s = ToolStore.load(d);
        Path f = d.resolve("tools.json");
        assertTrue("缺省文件应已生成", Files.exists(f));

        BrowserConfig b = s.browserConfig();
        assertFalse(b.enabled);
        assertEquals("", b.path);
        assertEquals(9222, b.port);
        assertEquals("./.minion/browser-profile", b.userDataDir);
        assertFalse(b.headless);
        assertEquals(30000, b.timeoutMs);

        for (String id : new String[]{"mysql", "postgresql", "oracle"}) {
            DbConfig db = s.dbConfig(id);
            assertNotNull(id, db);
            assertFalse(id + " 默认应不启用", db.enabled);
            assertEquals("", db.current);
            assertTrue(db.dataSources.isEmpty());
            assertNull(db.currentDataSource());
        }
        // 生成文件里四项 enabled 都是 false
        String json = new String(Files.readAllBytes(f), StandardCharsets.UTF_8);
        assertFalse(json.contains("\"enabled\":true"));
    }

    @Test
    public void saveRoundtripPreservesEverything() throws Exception {
        Path d = dir();
        ToolStore s = ToolStore.load(d);
        s.browserConfig().enabled = true;
        s.browserConfig().path = "C:\\chrome\\chrome.exe";
        s.browserConfig().port = 9333;
        s.browserConfig().headless = true;
        s.browserConfig().timeoutMs = 5000;

        DbConfig my = s.dbConfig("mysql");
        my.enabled = true;
        my.dataSources.add(new DataSourceConfig("prod", "jdbc:mysql://h:3306/db", "u1", "p@ss"));
        my.dataSources.add(new DataSourceConfig("dev", "jdbc:mysql://h2:3306/db", "u2", ""));
        my.current = "prod";
        s.save();

        ToolStore s2 = ToolStore.load(d);
        assertTrue(s2.browserConfig().enabled);
        assertEquals("C:\\chrome\\chrome.exe", s2.browserConfig().path);
        assertEquals(9333, s2.browserConfig().port);
        assertTrue(s2.browserConfig().headless);
        assertEquals(5000, s2.browserConfig().timeoutMs);

        DbConfig my2 = s2.dbConfig("mysql");
        assertTrue(my2.enabled);
        assertEquals(2, my2.dataSources.size());
        assertEquals("prod", my2.current);
        DataSourceConfig prod = my2.currentDataSource();
        assertNotNull(prod);
        assertEquals("jdbc:mysql://h:3306/db", prod.url);
        assertEquals("u1", prod.user);
        assertEquals("p@ss", prod.password);   // 不接密钥库（单参 load）时密码仍是明文往返；接了密钥库见 CredentialMigrationTest
        assertFalse(s2.dbConfig("oracle").enabled);
        assertTrue(s2.dbConfig("oracle").dataSources.isEmpty());
    }

    /** 站点并发锁（内网浏览器方案 BR10）：旧 tools.json 里没有这个键 = 0（不加锁）；写了正整数原样往返；手改成负数按 0 */
    @Test
    public void siteLockTimeoutIsOffByDefaultRoundTripsAndNegativeMeansOff() throws Exception {
        Path d = dir();
        ToolStore s = ToolStore.load(d);
        assertEquals("旧文件里没有这个键：不加锁", 0, s.browserConfig().siteLockTimeoutMs);
        assertTrue("默认生成的文件里写着 0", new String(Files.readAllBytes(d.resolve("tools.json")), StandardCharsets.UTF_8).contains("\"siteLockTimeoutMs\": 0"));
        s.browserConfig().siteLockTimeoutMs = 30000;
        s.save();
        assertEquals(30000, ToolStore.load(d).browserConfig().siteLockTimeoutMs);
        String handEdited = new String(Files.readAllBytes(d.resolve("tools.json")), StandardCharsets.UTF_8).replace("\"siteLockTimeoutMs\": 30000", "\"siteLockTimeoutMs\": -5");
        Files.write(d.resolve("tools.json"), handEdited.getBytes(StandardCharsets.UTF_8));
        assertEquals("负数按 0", 0, ToolStore.load(d).browserConfig().siteLockTimeoutMs);
    }

    /** 下载目录（内网浏览器方案 BR11）：旧 tools.json 里没有这个键 = 空（工作区下的 browser-downloads）；写了原样往返 */
    @Test
    public void downloadDirIsBlankByDefaultAndRoundTrips() throws Exception {
        Path d = dir();
        ToolStore s = ToolStore.load(d);
        assertEquals("", s.browserConfig().downloadDir);
        assertTrue(new String(Files.readAllBytes(d.resolve("tools.json")), StandardCharsets.UTF_8).contains("\"downloadDir\": \"\""));
        s.browserConfig().downloadDir = "downloads/oa";
        s.save();
        assertEquals("downloads/oa", ToolStore.load(d).browserConfig().downloadDir);
        String handEdited = new String(Files.readAllBytes(d.resolve("tools.json")), StandardCharsets.UTF_8).replace("\"downloadDir\": \"downloads/oa\"", "\"downloadDir\": null");
        Files.write(d.resolve("tools.json"), handEdited.getBytes(StandardCharsets.UTF_8));
        assertEquals("手改成 null 按没配", "", ToolStore.load(d).browserConfig().downloadDir);
    }

    /** 实时画面（内网浏览器方案 BR13）：出厂开着；写了 false 原样往返、复制带着走；旧版本的 tools.json 里没有这个键仍按出厂值开 */
    @Test
    public void screencastIsOnByDefaultAndRoundTrips() throws Exception {
        Path d = dir();
        ToolStore s = ToolStore.load(d);
        assertTrue(s.browserConfig().screencast);
        assertTrue(new String(Files.readAllBytes(d.resolve("tools.json")), StandardCharsets.UTF_8).contains("\"screencast\": true"));
        s.browserConfig().screencast = false;
        s.save();
        assertFalse(ToolStore.load(d).browserConfig().screencast);
        assertFalse("复制带着走", ToolStore.load(d).browserConfig().copy().screencast);
        BrowserConfig onto = new BrowserConfig();
        onto.copyFrom(ToolStore.load(d).browserConfig());
        assertFalse("copyFrom 带着走", onto.screencast);
        String old = new String(Files.readAllBytes(d.resolve("tools.json")), StandardCharsets.UTF_8)
                .replaceAll(",?\\s*\"screencast\":\\s*(true|false)", "");
        assertFalse(old, old.contains("screencast"));
        Files.write(d.resolve("tools.json"), old.getBytes(StandardCharsets.UTF_8));
        assertTrue("旧版本的 tools.json（没有这个键）：按出厂值开", ToolStore.load(d).browserConfig().screencast);
    }

    @Test
    public void loadCorruptFileBacksUpAndRebuilds() throws Exception {
        Path d = dir();
        Path f = d.resolve("tools.json");
        Files.write(f, "{ 这不是合法 JSON".getBytes(StandardCharsets.UTF_8));

        ToolStore s = ToolStore.load(d);
        assertTrue("损坏文件应备份为 .bak", Files.exists(d.resolve("tools.json.bak")));
        assertFalse(s.browserConfig().enabled);
        assertEquals(9222, s.browserConfig().port);
        assertTrue(s.dbConfig("mysql").dataSources.isEmpty());
    }

    @Test
    public void loadNullCollectionsNormalized() throws Exception {
        Path d = dir();
        Files.write(d.resolve("tools.json"),
                "{\"browser\":{\"enabled\":true,\"path\":null},\"mysql\":{\"dataSources\":null,\"current\":null}}"
                        .getBytes(StandardCharsets.UTF_8));
        ToolStore s = ToolStore.load(d);
        assertEquals("", s.browserConfig().path);
        assertNotNull(s.dbConfig("mysql").dataSources);
        assertTrue(s.dbConfig("mysql").dataSources.isEmpty());
        assertEquals("", s.dbConfig("mysql").current);
        assertTrue(s.browserConfig().enabled);   // 已有值不被默认覆盖
    }

    /** 站点策略 / 危险动作三个键（内网浏览器方案 BR8）：旧版本的 tools.json 里没有、或者手改成 null，都按「没配」处理 */
    @Test
    public void browserPolicyKeysWrittenAsNullAreNormalizedToEmpty() throws Exception {
        Path d = dir();
        Files.write(d.resolve("tools.json"),
                "{\"browser\":{\"allowedOrigins\":null,\"deniedOrigins\":null,\"dangerousPatterns\":null}}"
                        .getBytes(StandardCharsets.UTF_8));
        BrowserConfig b = ToolStore.load(d).browserConfig();
        assertEquals("", b.allowedOrigins);
        assertEquals("", b.deniedOrigins);
        assertEquals("", b.dangerousPatterns);
        assertTrue("审计开关不在文件里：默认开", b.auditEnabled);
    }

    @Test
    public void dbConfigUnknownIdReturnsNull() throws Exception {
        ToolStore s = ToolStore.load(dir());
        assertNull(s.dbConfig("sqlserver"));
        assertNull(s.dbConfig(null));
    }
}
