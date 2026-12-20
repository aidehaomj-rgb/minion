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
    public void loadMissingFileCreatesBrowserEnabledDefaults() throws Exception {
        Path d = dir();
        ToolStore s = ToolStore.load(d);
        Path f = d.resolve("tools.json");
        assertTrue("缺省文件应已生成", Files.exists(f));

        BrowserConfig b = s.browserConfig();
        assertTrue("浏览器控制出厂启用", b.enabled);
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
        // 生成文件里只有浏览器默认启用，数据库/SSH/Computer Use 仍全部关闭
        String json = new String(Files.readAllBytes(f), StandardCharsets.UTF_8);
        assertEquals(1, json.split("\\\"enabled\\\"\\s*:\\s*true", -1).length - 1);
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

    /**
     * 批量作业的上限（内网浏览器方案 BR17）：出厂 500 行 / 一行 10 分钟 / 不重试（方案的默认值）；写了原样往返、复制带着走；
     * 旧版本的 tools.json 里没有这三个键按出厂值；行数写成 0 或负数、重试写成负数按出厂值，单行时限写成负数按「不限」
     */
    @Test
    public void batchLimitsHaveThePlansDefaultsAndRoundTrip() throws Exception {
        Path d = dir();
        ToolStore s = ToolStore.load(d);
        assertEquals(500, s.browserConfig().batchMaxRows);
        assertEquals(600000L, s.browserConfig().batchRowTimeoutMs);
        assertEquals(0, s.browserConfig().batchRetries);
        String json = new String(Files.readAllBytes(d.resolve("tools.json")), StandardCharsets.UTF_8);
        assertTrue(json, json.contains("\"batchMaxRows\": 500") && json.contains("\"batchRowTimeoutMs\": 600000") && json.contains("\"batchRetries\": 0"));
        s.browserConfig().batchMaxRows = 50;
        s.browserConfig().batchRowTimeoutMs = 0;
        s.browserConfig().batchRetries = 1;
        s.save();
        BrowserConfig loaded = ToolStore.load(d).browserConfig();
        assertEquals(50, loaded.batchMaxRows);
        assertEquals("0 = 不限，原样留着", 0L, loaded.batchRowTimeoutMs);
        assertEquals(1, loaded.batchRetries);
        BrowserConfig copy = loaded.copy();
        assertEquals("复制带着走", 50, copy.batchMaxRows);
        assertEquals("复制带着走", 0L, copy.batchRowTimeoutMs);
        assertEquals("复制带着走", 1, copy.batchRetries);
        BrowserConfig onto = new BrowserConfig();
        onto.copyFrom(loaded);
        assertEquals("copyFrom 带着走", 50, onto.batchMaxRows);
        assertEquals("copyFrom 带着走", 0L, onto.batchRowTimeoutMs);
        assertEquals("copyFrom 带着走", 1, onto.batchRetries);
        String old = json.replaceAll(",?\\s*\"batch(MaxRows|RowTimeoutMs|Retries)\":\\s*-?\\d+", "");
        assertFalse(old, old.contains("batchMaxRows") || old.contains("batchRowTimeoutMs") || old.contains("batchRetries"));
        Files.write(d.resolve("tools.json"), old.getBytes(StandardCharsets.UTF_8));
        BrowserConfig fromOld = ToolStore.load(d).browserConfig();
        assertEquals("旧版本的 tools.json（没有这三个键）：按出厂值", 500, fromOld.batchMaxRows);
        assertEquals(600000L, fromOld.batchRowTimeoutMs);
        assertEquals(0, fromOld.batchRetries);
        String nonsense = old.replace("\"screencast\": true", "\"screencast\": true,\n  \"batchMaxRows\": -3,\n  \"batchRowTimeoutMs\": -1,\n  \"batchRetries\": -2");
        Files.write(d.resolve("tools.json"), nonsense.getBytes(StandardCharsets.UTF_8));
        BrowserConfig fixed = ToolStore.load(d).browserConfig();
        assertEquals("行数 0 / 负数没有意义：按出厂值", 500, fixed.batchMaxRows);
        assertEquals("单行时限负数按不限", 0L, fixed.batchRowTimeoutMs);
        assertEquals("重试负数按 0", 0, fixed.batchRetries);
    }

    @Test
    public void loadCorruptFileBacksUpAndRebuilds() throws Exception {
        Path d = dir();
        Path f = d.resolve("tools.json");
        Files.write(f, "{ 这不是合法 JSON".getBytes(StandardCharsets.UTF_8));

        ToolStore s = ToolStore.load(d);
        assertTrue("损坏文件应备份为 .bak", Files.exists(d.resolve("tools.json.bak")));
        assertTrue("损坏文件重建后同样使用新的浏览器默认", s.browserConfig().enabled);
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

    /** P2-2 桌面操控边框开关：tools.json 的 computerUse 段，出厂默认开；显式 false 原样往返；旧文件缺键仍按出厂值开 */
    @Test
    public void borderOverlayIsOnByDefaultAndRoundTrips() throws Exception {
        Path d = dir();
        ToolStore s = ToolStore.load(d);
        assertTrue("边框提示出厂默认开", s.computerUseConfig().borderOverlayEnabled);
        String json = new String(Files.readAllBytes(d.resolve("tools.json")), StandardCharsets.UTF_8);
        assertTrue("生成文件里写入默认值: " + json, json.contains("\"borderOverlayEnabled\": true"));
        s.computerUseConfig().borderOverlayEnabled = false;
        s.save();
        assertFalse("写了 false 原样往返", ToolStore.load(d).computerUseConfig().borderOverlayEnabled);
        String old = new String(Files.readAllBytes(d.resolve("tools.json")), StandardCharsets.UTF_8)
                .replaceAll(",\\s*\"borderOverlayEnabled\":\\s*(true|false)", "");
        assertFalse(old, old.contains("borderOverlayEnabled"));
        Files.write(d.resolve("tools.json"), old.getBytes(StandardCharsets.UTF_8));
        assertTrue("旧版 tools.json 缺这个键：按出厂值开", ToolStore.load(d).computerUseConfig().borderOverlayEnabled);
    }
}
