package com.minion.core.tools.browser;

import com.minion.core.config.Config;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 站点档案的数据模型和存放处（内网浏览器方案 BR15）：一个站点一个 {@code <id>.json}，存之前校验、规范化，
 * 按源匹配，手改的文件不用重启就看得到，读不出来的文件跳过并说清是哪个、为什么。
 *
 * <p>全部在测试自己的临时目录里，不碰 {@code <程序目录>/.minion}（共用的那一份只核对目录位置和「只读不建目录」）。</p>
 */
public class BrowserSiteStoreTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private Path dir;
    private BrowserSiteStore store;

    @Before public void setUp() {
        dir = tmp.getRoot().toPath().resolve(".minion").resolve("browser").resolve("sites");
        store = new BrowserSiteStore(dir);
    }

    private static BrowserSite oa() {
        BrowserSite s = BrowserSite.of("oa", "办公OA", "http://OA.Corp.Local:80/", "https://oa.corp.local");
        s.entryUrl = "http://oa.corp.local/login";
        s.notes = "  待办在左侧第二个菜单；\n明细要点开才看得到  ";
        s.denyClickText = new ArrayList<String>(Arrays.asList(" 保存 ", "删除", "删除", "Delete"));
        s.paths.put(" 待办 ", " /todo ");
        s.selectors.put("用户名", "#user");
        s.login = new BrowserSite.Login();
        s.login.mode = "sso";
        s.login.urlPatterns.add("/sso");
        return s;
    }

    private String read(Path file) throws IOException { return new String(Files.readAllBytes(file), StandardCharsets.UTF_8); }

    private void write(String name, String body) throws IOException {
        Files.createDirectories(dir);
        Files.write(dir.resolve(name), body.getBytes(StandardCharsets.UTF_8));
    }

    private static String repeat(char c, int n) { char[] a = new char[n]; Arrays.fill(a, c); return new String(a); }

    // ==================== 存 / 读 ====================

    @Test public void savingWritesOneJsonFilePerSiteAndListReadsItBack() throws Exception {
        store.save(oa());
        Path file = dir.resolve("oa.json");
        assertEquals(file, store.fileOf("oa"));
        assertTrue("一个站点一个文件", Files.isRegularFile(file));
        String json = read(file);
        assertTrue(json, json.contains("\"id\": \"oa\"") && json.contains("\"name\": \"办公OA\"") && json.contains("\"mode\": \"sso\""));
        assertTrue("文件里就是规范化之后的样子（人打开看得懂、不用再猜）：源不带默认端口、主机小写",
                json.contains("\"http://oa.corp.local\"") && json.contains("\"https://oa.corp.local\""));
        assertFalse(json, json.contains("OA.Corp.Local") || json.contains(":80/"));
        assertTrue("不要点的字样存成小写、去过重", json.contains("\"保存\"") && json.contains("\"delete\""));
        assertFalse(json, json.contains("\"Delete\""));
        List<BrowserSite> all = store.list();
        assertEquals(1, all.size());
        BrowserSite back = all.get(0);
        assertEquals("oa", back.id);
        assertEquals("办公OA", back.name);
        assertEquals("源规范化：主机小写、默认端口不写", Arrays.asList("http://oa.corp.local", "https://oa.corp.local"), back.origins);
        assertEquals("不要点的字样：去空白、转小写、去重", Arrays.asList("保存", "删除", "delete"), back.denyClickText);
        assertEquals("站内路径去掉首尾空白", "/todo", back.paths.get("待办"));
        assertEquals("#user", back.selectors.get("用户名"));
        assertEquals("http://oa.corp.local/login", back.entryUrl);
        assertNotNull(back.login);
        assertEquals("sso", back.login.mode);
        assertTrue("盖了更新时间：" + back.updatedAt, back.updatedAt.matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}"));
        assertTrue("备注原样存着（压成一行是给摘要用的，存下去的还带着换行）", back.notes.contains("\n"));
        assertTrue("存进去的没有问题", store.problems().isEmpty());
    }

    @Test public void savingDoesNotChangeTheObjectThatWasHandedIn() throws Exception {
        BrowserSite s = oa();
        store.save(s);
        assertEquals("传进来的那份还是原样", Arrays.asList("http://OA.Corp.Local:80/", "https://oa.corp.local"), s.origins);
        assertEquals("更新时间只盖在存下去的那份上", "", s.updatedAt);
    }

    @Test public void listAndMatchNeverCreateTheDirectory() {
        assertTrue(store.list().isEmpty());
        assertTrue(store.problems().isEmpty());
        assertNull(store.get("oa"));
        assertNull(store.match("http://oa.corp.local/"));
        assertFalse("只读的方法不建目录", Files.exists(dir));
        assertEquals("id 合法就拼得出文件位置（文件还不存在）", dir.resolve("oa.json"), store.fileOf("oa"));
    }

    @Test public void theDirectoryIsRememberedAbsoluteAndNormalized() throws Exception {
        assertEquals(dir.toAbsolutePath().normalize(), store.dir());
        BrowserSiteStore dotted = new BrowserSiteStore(dir.resolve("..").resolve("sites"));
        dotted.save(oa());
        assertEquals("带 .. 的写法解析成同一个目录", "oa", store.get("oa").id);
    }

    // ==================== 按源匹配 ====================

    @Test public void aSiteIsMatchedByTheOriginOfTheAddress() throws Exception {
        store.save(oa());
        BrowserSite other = BrowserSite.of("hr", "人事", "http://hr:8080");
        store.save(other);
        assertEquals("oa", matched("https://oa.corp.local/todo/list?x=1#top").id);
        assertEquals("oa", matched("http://oa.corp.local:80/").id);
        assertEquals("hr", matched("http://HR:8080/").id);
        assertNull("协议不同就是另一个源", store.match("https://oa.corp.local:8443/"));
        assertNull("别的端口", store.match("http://oa.corp.local:8080/"));
        assertNull("空白页", store.match("about:blank"));
        assertNull("本地文件", store.match("file:///C:/x.html"));
        assertNull("解析不出来", store.match("not a url"));
        assertNull(store.match(null));
        assertNull(store.match(""));
        assertEquals("按 id 取", "hr", store.get("hr").id);
        assertNull(store.get("nope"));
        assertNull(store.get(null));
        BrowserSite site = store.get("oa");
        assertNotNull(site);
        assertTrue(site.covers("https://oa.corp.local/x"));
        assertFalse(site.covers("http://other/"));
        assertFalse(new BrowserSite().covers("http://oa/"));
    }

    /** 这个地址属于哪个档案；不属于就是用例失败（不是后面的空指针） */
    private BrowserSite matched(String url) {
        BrowserSite site = store.match(url);
        assertNotNull("没有档案认领 " + url, site);
        return site;
    }

    @Test public void originsThatNormalizeToTheSameThingAreStoredOnce() throws Exception {
        BrowserSite s = BrowserSite.of("oa", "办公OA", "http://OA.Corp.Local:80/", "http://oa.corp.local", "https://OA.corp.local:443/");
        assertTrue(BrowserSite.problems(s).isEmpty());
        store.save(s);
        assertEquals("写法不同、规范化之后相同的源只留一个；协议不同的是两个源，都留着",
                Arrays.asList("http://oa.corp.local", "https://oa.corp.local"), store.get("oa").origins);
        assertEquals("oa", matched("https://oa.corp.local:443/x").id);
        assertNull("规范化之后的清单里没有别的端口", store.match("http://oa.corp.local:8080/"));
    }

    // ==================== 手改文件 ====================

    @Test public void handWrittenFilesShowUpWithoutRestart() throws Exception {
        write("oa.json", "{\"id\":\"oa\",\"name\":\"手写的OA\",\"origins\":[\"http://oa.corp.local:80\"],\"denyClickText\":[\"作废\"]}");
        List<BrowserSite> first = store.list();
        assertEquals(1, first.size());
        assertEquals("手写的OA", first.get(0).name);
        assertEquals("读进来也规范化", Arrays.asList("http://oa.corp.local"), first.get(0).origins);
        assertEquals(Arrays.asList("作废"), first.get(0).denyClickText);
        // 再手写一份、改一份、删一份：每一次 list() 都先看目录有没有变
        write("hr.json", "{\"id\":\"hr\",\"name\":\"人事\",\"origins\":[\"http://hr\"]}");
        assertEquals(2, store.list().size());
        write("oa.json", "{\"id\":\"oa\",\"name\":\"改过的OA\",\"origins\":[\"http://oa.corp.local:80\"],\"notes\":\"改过了\"}");
        assertEquals("改过的OA", store.get("oa").name);
        assertEquals("改过了", store.get("oa").briefNotes(100));
        Files.delete(dir.resolve("hr.json"));
        assertEquals(1, store.list().size());
        assertEquals("oa", store.list().get(0).id);
    }

    @Test public void aFileSavedByAnotherWindowIsSeenByThisOne() throws Exception {
        BrowserSiteStore windowOne = new BrowserSiteStore(dir), windowTwo = new BrowserSiteStore(dir);
        assertTrue(windowTwo.list().isEmpty());
        windowOne.save(oa());
        assertEquals("另一个窗口存了，这边不用重建", "oa", windowTwo.get("oa").id);
        windowTwo.save(BrowserSite.of("hr", "人事", "http://hr"));
        assertEquals("反过来也一样", 2, windowOne.list().size());
    }

    @Test public void filesThatAreNotJsonAreIgnored() throws Exception {
        write("oa.json", "{\"id\":\"oa\",\"name\":\"OA\",\"origins\":[\"http://oa\"]}");
        write("notes.txt", "不是档案");
        write("oa.json.bak", "也不是");
        assertEquals(1, store.list().size());
        assertTrue(store.problems().isEmpty());
    }

    // ==================== 校验 ====================

    private static BrowserSite bad() {
        BrowserSite s = BrowserSite.of("OA", "", "not a url");
        s.entryUrl = "ftp://x/";
        s.paths.put("a", "no-slash");
        s.denyClickText = new ArrayList<String>(Arrays.asList("", "x"));
        return s;
    }

    @Test public void anInvalidSiteIsNotSavedAndEveryProblemIsListed() throws Exception {
        try {
            store.save(bad());
            fail("不合规的档案不该存进去");
        } catch (IOException expected) {
            String message = expected.getMessage();
            assertTrue(message, message.startsWith("站点档案不合规，没有保存："));
            for (String problem : new String[]{"id 只能是小写字母", "name 不能为空", "origins 第 1 项「not a url」不是合法的 http / https 地址",
                    "entryUrl「ftp://x/」不是合法的 http / https 地址", "paths「a」的值要以 / 开头", "denyClickText 第 1 项是空的"})
                assertTrue("问题清单缺：" + problem + "\n" + message, message.contains(problem));
            assertTrue("一条一行：" + message, message.contains("\n- "));
        } catch (RuntimeException blown) {
            // 校验被绕过时会一路写到「拼文件名」那一步才空指针：那也是没拦住，按断言失败报出来（不是一句 NullPointerException）
            fail("不合规的档案不该存进去，更不该存到一半抛异常：" + blown);
        }
        assertTrue(store.list().isEmpty());
        assertFalse("没写文件，也没建目录", Files.exists(dir));
    }

    @Test public void problemsIsTheSameListWithoutSaving() {
        List<String> wrong = BrowserSite.problems(bad());
        assertFalse(wrong.isEmpty());
        assertEquals(6, wrong.size());
        assertTrue("没问题的档案是空表", BrowserSite.problems(oa()).isEmpty());
        assertTrue(BrowserSite.problems(null).contains("档案是空的"));
    }

    @Test public void entryUrlHasToBeOnOneOfTheSitesOrigins() {
        BrowserSite s = BrowserSite.of("oa", "OA", "http://oa");
        assertTrue(BrowserSite.problems(s).isEmpty());
        s.entryUrl = "http://other/login";
        assertTrue(BrowserSite.problems(s).toString(), BrowserSite.problems(s).get(0).contains("entryUrl 的源（http://other）不在 origins 里"));
        s.entryUrl = "";
        assertTrue("入口可以不填", BrowserSite.problems(s).isEmpty());
    }

    @Test public void sizesAreBounded() {
        BrowserSite s = BrowserSite.of("oa", "OA", "http://oa");
        s.notes = repeat('字', BrowserSite.MAX_NOTES);
        assertTrue("刚好到上限可以", BrowserSite.problems(s).isEmpty());
        s.notes = s.notes + "字";
        assertTrue(has(s, "notes 最长 4000 个字符（现在 4001）"));
        s.notes = "";

        s.name = repeat('名', 81);
        assertTrue(has(s, "name 最长 80 个字符"));
        s.name = "OA";

        List<String> deny = new ArrayList<String>();
        for (int i = 0; i < BrowserSite.MAX_ENTRIES + 1; i++) deny.add("词" + i);
        s.denyClickText = deny;
        assertTrue(has(s, "denyClickText 最多 50 项"));
        s.denyClickText = Arrays.asList(repeat('长', BrowserSite.MAX_DENY + 1));
        assertTrue(has(s, "denyClickText 第 1 项最长 40 个字符"));

        s.denyClickText = new ArrayList<String>();
        for (int i = 0; i < BrowserSite.MAX_ENTRIES + 1; i++) s.paths.put("p" + i, "/p" + i);
        assertTrue(has(s, "paths 最多 50 项"));
        s.paths = new java.util.LinkedHashMap<String, String>();
        s.paths.put(repeat('k', BrowserSite.MAX_KEY + 1), "/x");
        assertTrue(has(s, "paths 第 1 项的名字最长 40 个字符"));
        s.paths.put("long", "/" + repeat('p', BrowserSite.MAX_PATH));
        assertTrue(has(s, "paths「long」的值最长 300 个字符"));
        s.paths.put("empty", " ");
        assertTrue(has(s, "paths「empty」的值是空的"));

        s.paths = new java.util.LinkedHashMap<String, String>();
        s.selectors.put("s", repeat('.', BrowserSite.MAX_SELECTOR + 1));
        assertTrue(has(s, "selectors「s」的值最长 200 个字符"));
        s.selectors = new java.util.LinkedHashMap<String, String>();

        s.login = new BrowserSite.Login();
        s.login.mode = repeat('m', BrowserSite.MAX_MODE + 1);
        assertTrue(has(s, "login.mode 最长 20 个字符"));
        for (int i = 0; i < BrowserSite.MAX_LOGIN_ENTRIES + 1; i++) s.login.urlPatterns.add("/p" + i);
        assertTrue(has(s, "login.urlPatterns 最多 20 项"));
        s.login.successHints.add(repeat('h', BrowserSite.MAX_LOGIN_ITEM + 1));
        assertTrue(has(s, "login.successHints 第 1 项最长 120 个字符"));
        // 任何一项不合规，文件都存不进去
        try { store.save(s); fail("超限的档案不该存进去"); } catch (IOException expected) { assertTrue(expected.getMessage().startsWith("站点档案不合规")); }
        assertTrue(store.list().isEmpty());
    }

    private static boolean has(BrowserSite s, String problem) {
        for (String p : BrowserSite.problems(s)) if (p.contains(problem)) return true;
        return false;
    }

    @Test public void normalizingLeavesTheOriginalAlone() {
        BrowserSite s = oa();
        BrowserSite clean = BrowserSite.normalized(s);
        assertEquals("http://oa.corp.local", clean.origins.get(0));
        assertEquals("http://OA.Corp.Local:80/", s.origins.get(0));
        assertNotSame(s, clean);
        assertNotSame(s.origins, clean.origins);
        assertEquals("保存", clean.denyClickText.get(0));
        assertEquals("备注只截不压：briefNotes 才压成一行", "待办在左侧第二个菜单； 明细要点开才看得到", clean.briefNotes(100));
        assertEquals("办公OA（oa）", s.title());
        assertEquals("不超上限时不加省略号", 21, s.briefNotes(60).length());
        assertEquals("超了截到上限再加省略号", 11, s.briefNotes(10).length());
        assertTrue(s.briefNotes(10).endsWith("…"));
        assertEquals("", new BrowserSite().briefNotes(10));
    }

    // ==================== 读不出来的文件 ====================

    @Test public void brokenOversizedOrMismatchedFilesAreSkippedAndReported() throws Exception {
        write("ok.json", "{\"id\":\"ok\",\"name\":\"好的\",\"origins\":[\"http://ok\"]}");
        write("broken.json", "{ 这不是 JSON");
        write("empty.json", "");
        write("null.json", "null");
        write("mismatch.json", "{\"id\":\"other\",\"name\":\"对不上\",\"origins\":[\"http://other\"]}");
        write("bad.json", "{\"id\":\"bad\",\"name\":\"清单是错的\",\"origins\":[\"http://bad\"],\"paths\":{\"a\":\"没有斜杠\"}}");
        write("big.json", "{\"id\":\"big\",\"name\":\"太大\",\"origins\":[\"http://big\"],\"notes\":\"" + repeat('字', 66000) + "\"}");
        assertTrue("超过 64 KB", Files.size(dir.resolve("big.json")) > BrowserSiteStore.MAX_FILE_BYTES);

        List<BrowserSite> all = store.list();
        assertEquals("只有好的那一份进清单", 1, all.size());
        assertEquals("ok", all.get(0).id);
        List<String> problems = store.problems();
        assertEquals(problems.toString(), 6, problems.size());
        assertTrue(problems.toString(), problems.get(0).startsWith("bad.json: ") && problems.get(0).contains("paths「a」的值要以 / 开头"));
        assertTrue(problems.toString(), problems.get(1).startsWith("big.json: 超过 64 KB"));
        assertTrue(problems.toString(), problems.get(2).startsWith("broken.json: 读不出来"));
        assertTrue(problems.toString(), problems.get(3).startsWith("empty.json: "));
        assertTrue(problems.toString(), problems.get(4).startsWith("mismatch.json: ") && problems.get(4).contains("文件名是 mismatch.json，里面的 id 是「other」"));
        assertTrue(problems.toString(), problems.get(5).startsWith("null.json: "));
        // 读不出来的文件修好了，下一次 list() 就认
        write("broken.json", "{\"id\":\"broken\",\"name\":\"修好了\",\"origins\":[\"http://broken\"]}");
        assertEquals(2, store.list().size());
        assertEquals(5, store.problems().size());
    }

    // ==================== 删 ====================

    @Test public void removeDeletesOnlyThatOneFile() throws Exception {
        store.save(oa());
        store.save(BrowserSite.of("hr", "人事", "http://hr"));
        assertTrue(store.remove("oa"));
        assertEquals("hr", store.list().get(0).id);
        assertFalse("再删一次 = 没有这份", removing(store, "oa"));
        assertFalse("拼不出安全文件名的 id 不删任何东西", store.remove("../hr"));
        assertFalse(store.remove(null));
        assertFalse(store.remove(""));
        assertEquals("hr 那份还在", 1, store.list().size());
    }

    /** remove 时抛了异常 = 没有挡住「删一份不存在的」，按断言失败报出来（不是一句 NoSuchFileException） */
    private static boolean removing(BrowserSiteStore store, String id) {
        try { return store.remove(id); }
        catch (IOException | RuntimeException blown) { fail("remove(" + id + ") 抛了 " + blown); return false; }
    }

    /**
     * 删掉目录里最后一份之后，下一次 list() 要重读（BR16 写流程的存放处时发现：空目录的指纹也是空串，BR15 拿空串当「还没读过」，
     * 于是只有一份档案时 /sites remove 之后列表里它还在）。目录看管挪到了 BrowserJsonStore，这里留住这一条回归
     */
    @Test public void removingTheLastProfileIsSeenByTheNextList() throws Exception {
        store.save(oa());
        assertEquals("oa", store.list().get(0).id);
        assertTrue(store.remove("oa"));
        assertTrue("删掉最后一份之后列表要空", store.list().isEmpty());
        assertNull(store.get("oa"));
        assertNull("按源也找不到了", store.match("http://oa.corp.local/todo"));
        assertTrue(store.problems().isEmpty());
        // 再存一份：又看得到（上一步的「空」不能被记住）
        store.save(BrowserSite.of("hr", "人事", "http://hr"));
        assertEquals("hr", store.list().get(0).id);
    }

    /** id 最长 40 个字符：校验用的正则和存放处拼文件名用的是同一条（BR16 把它挪到了 BrowserJsonStore，两边必须一致） */
    @Test public void anIdLongerThanFortyCharactersIsNotAProfile() {
        BrowserSite s = oa();
        s.id = repeat('a', 41);
        assertEquals(store.fileOf(s.id), null);
        assertFalse("41 个字符不合规：" + BrowserSite.problems(s), BrowserSite.problems(s).isEmpty());
        assertTrue(BrowserSite.problems(s).toString(), BrowserSite.problems(s).get(0).startsWith("id 只能是小写字母"));
        s.id = repeat('a', 40);
        assertTrue("40 个正好：" + BrowserSite.problems(s), BrowserSite.problems(s).isEmpty());
    }

    /** 文件里是 null：按「是空的」说清（不是一句读不出来） */
    @Test public void aFileThatHoldsNullIsReportedAsEmpty() throws Exception {
        write("oa.json", "null");
        assertTrue(store.list().isEmpty());
        assertEquals(store.problems().toString(), 1, store.problems().size());
        assertEquals("oa.json: 是空的", store.problems().get(0));
    }

    @Test public void fileOfRefusesIdsThatAreNotSafeFileNames() {
        assertNull(store.fileOf("../x"));
        assertNull(store.fileOf("A"));
        assertNull(store.fileOf("a/b"));
        assertNull(store.fileOf("a\\b"));
        assertNull(store.fileOf(""));
        assertNull(store.fileOf(repeat('a', 41)));
        assertNull(store.fileOf(null));
        assertEquals(dir.resolve("a-b_9.json"), store.fileOf("a-b_9"));
    }

    @Test public void aStoreWithoutADirectoryCannotSaveButReadsAsEmpty() throws Exception {
        BrowserSiteStore none = new BrowserSiteStore(null);
        assertTrue(none.list().isEmpty());
        assertNull(none.dir());
        assertNull(none.match("http://oa/"));
        assertFalse(none.remove("oa"));
        try { none.save(oa()); fail("没有目录不该存"); }
        catch (IOException expected) { assertTrue(expected.getMessage(), expected.getMessage().contains("没有站点档案目录")); }
        catch (RuntimeException blown) { fail("没有目录不该存，更不该存到一半抛异常：" + blown); }
    }

    // ==================== 共用的那一份 ====================

    @Test public void theSharedStoreLivesUnderTheProgramDirAndReadingItCreatesNothing() {
        Path expected = Config.jarDir().resolve(".minion").resolve("browser").resolve("sites");
        assertSame("整个 minion 共用一个对象", BrowserSiteStore.shared(), BrowserSiteStore.shared());
        assertEquals(expected.toString(), BrowserSiteStore.shared().dir().toString());
        assertTrue(BrowserSiteStore.shared().dir().toString().replace('\\', '/').endsWith("/.minion/browser/sites"));
        boolean existed = Files.exists(expected);
        BrowserSiteStore.shared().list();
        if (!existed) assertFalse("只读不建目录", Files.exists(expected));
        // 按 tools.json 建出来的管理器默认就用这一份（会话从管理器那里拿；测试里换成自己的临时目录）
        com.minion.core.tools.plugin.BrowserManager plain =
                new com.minion.core.tools.plugin.BrowserManager(new com.minion.core.tools.plugin.BrowserConfig());
        BrowserSiteStore viaManager = plain.sites();
        assertNotNull("管理器默认带着共用的那一份", viaManager);
        assertEquals(expected.toString(), viaManager.dir().toString());
    }
}
