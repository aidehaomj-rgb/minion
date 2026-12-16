package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 可复用流程的存放处（内网浏览器方案 BR16）：一个流程一个 {@code <id>.json}，存之前校验（含「关联的站点档案存不存在」）、规范化，
 * 手改的文件不用重启就看得到，读不出来的文件跳过并说清是哪个、为什么。目录看管的那一段在 {@link BrowserJsonStore}，
 * 站点档案（{@link BrowserSiteStoreTest}）和流程共用同一份代码——这里看的是流程自己的部分。
 *
 * <p>全部在测试自己的临时目录里，不碰 {@code <程序目录>/.minion}（共用的那一份只核对目录位置和「只读不建目录」）。</p>
 */
public class BrowserFlowStoreTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private Path dir, siteDir;
    private BrowserSiteStore sites;
    private BrowserFlowStore store;

    @Before public void setUp() {
        dir = tmp.getRoot().toPath().resolve(".minion").resolve("browser").resolve("flows");
        siteDir = tmp.getRoot().toPath().resolve(".minion").resolve("browser").resolve("sites");
        sites = new BrowserSiteStore(siteDir);
        store = new BrowserFlowStore(dir, sites);
    }

    private void hasSite(String id) throws IOException { sites.save(BrowserSite.of(id, "办公" + id, "http://" + id + ".corp.local")); }

    private static BrowserFlow leave() {
        BrowserFlow f = BrowserFlow.of("oa-leave", "OA请假记录导出");
        f.site = "oa";
        f.notes = "左侧菜单『流程』→『请假查询』";
        f.steps.add(new com.google.gson.JsonParser().parse("{\"action\":\"open\",\"url\":\" ${site.entryUrl}/leave \"}"));
        f.steps.add(new com.google.gson.JsonParser().parse("{\"action\":\"ax_snapshot\",\"name\":\"snap\"}"));
        f.steps.add(new com.google.gson.JsonParser().parse("{\"action\":\"type\",\"selector\":\"#month\",\"value\":\"${month}\"}"));
        f.inputs.add(input("month", true));
        f.outputs.put("file", "${out}/leave-${month}.csv");
        return f;
    }

    private static BrowserFlow.Input input(String name, boolean required) {
        BrowserFlow.Input in = new BrowserFlow.Input();
        in.name = name; in.required = required; in.description = "yyyy-MM";
        return in;
    }

    private String read(Path file) throws IOException { return new String(Files.readAllBytes(file), StandardCharsets.UTF_8); }

    private void write(String name, String body) throws IOException {
        Files.createDirectories(dir);
        Files.write(dir.resolve(name), body.getBytes(StandardCharsets.UTF_8));
    }

    private static String repeat(char c, int n) { char[] a = new char[n]; java.util.Arrays.fill(a, c); return new String(a); }

    private static final String LEAVE_JSON = "{\"id\":\"oa-leave\",\"name\":\"OA请假记录导出\",\"site\":\"oa\","
            + "\"inputs\":[{\"name\":\"month\",\"required\":true,\"description\":\"yyyy-MM\"}],"
            + "\"steps\":[{\"action\":\"open\",\"url\":\"${site.entryUrl}/leave\"},{\"action\":\"ax_snapshot\",\"name\":\"snap\"},"
            + "{\"action\":\"click\",\"ref\":\"${snap.ref.button.查询}\",\"expectedVersion\":\"${snap.snapshotVersion}\",\"receiptSelector\":\"#result\"}],\"outputs\":{\"file\":\"${out}/leave.csv\"}}";

    // ==================== 存 / 读 ====================

    @Test public void savingWritesOneJsonFilePerFlowAndListReadsItBack() throws Exception {
        hasSite("oa");
        store.save(leave());
        Path file = dir.resolve("oa-leave.json");
        assertEquals(file, store.fileOf("oa-leave"));
        assertTrue("一个流程一个文件", Files.isRegularFile(file));
        String json = read(file);
        assertTrue(json, json.contains("\"id\": \"oa-leave\"") && json.contains("\"name\": \"OA请假记录导出\"") && json.contains("\"site\": \"oa\""));
        assertTrue("文件里就是规范化之后的样子：参数去掉首尾空白、导航那一步写明 tool", json.contains("\"name\": \"month\"") && json.contains("\"tool\": \"Browser\""));
        assertTrue(json, json.contains("\"url\": \"${site.entryUrl}/leave\"") && json.contains("\"${out}/leave-${month}.csv\""));
        List<BrowserFlow> all = store.list();
        assertEquals(1, all.size());
        BrowserFlow back = all.get(0);
        assertEquals("oa-leave", back.id);
        assertEquals("oa", back.site);
        assertEquals(3, back.steps.size());
        JsonObject first = back.steps.get(0).getAsJsonObject();
        assertEquals("Browser", first.get("tool").getAsString());
        assertEquals("${site.entryUrl}/leave", first.get("url").getAsString());
        assertEquals("页面动作那一步不写 tool", 2, back.steps.get(1).getAsJsonObject().entrySet().size());
        assertFalse(back.steps.get(1).getAsJsonObject().has("tool"));
        assertEquals("snap", back.steps.get(1).getAsJsonObject().get("name").getAsString());
        assertEquals(1, back.inputs.size());
        assertEquals("month", back.inputs.get(0).name);
        assertTrue(back.inputs.get(0).required);
        assertEquals("${out}/leave-${month}.csv", back.outputs.get("file"));
        assertTrue("盖了更新时间：" + back.updatedAt, back.updatedAt.matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}"));
        assertTrue("存进去的没有问题", store.problems().isEmpty());
        assertEquals(128 * 1024, BrowserFlowStore.MAX_FILE_BYTES);
    }

    @Test public void savingDoesNotChangeTheObjectThatWasHandedIn() throws Exception {
        hasSite("oa");
        BrowserFlow f = leave();
        store.save(f);
        assertEquals("更新时间只盖在存下去的那份上", "", f.updatedAt);
        assertFalse("传进来的那一步还是没写 tool", f.steps.get(0).getAsJsonObject().has("tool"));
        assertEquals("传进来的参数值还是带着空白", " ${site.entryUrl}/leave ", f.steps.get(0).getAsJsonObject().get("url").getAsString());
    }

    @Test public void listAndGetNeverCreateTheDirectory() {
        assertTrue(store.list().isEmpty());
        assertTrue(store.problems().isEmpty());
        assertNull(store.get("oa-leave"));
        assertFalse("只读的方法不建目录", Files.exists(dir));
    }

    @Test public void anInvalidFlowIsRefusedAndNothingIsWritten() throws Exception {
        hasSite("oa");
        BrowserFlow f = leave();
        f.steps = new com.google.gson.JsonArray();
        try {
            store.save(f);
            fail("没有步骤的流程不该存");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().startsWith("流程不合规，没有保存：\n- "));
            assertTrue(expected.getMessage(), expected.getMessage().contains("steps 至少要有一步"));
        }
        assertFalse("没有写任何文件", Files.exists(dir));
    }

    @Test public void noDirectoryMeansNoSaving() throws Exception {
        BrowserFlowStore nowhere = new BrowserFlowStore(null);
        assertNull(nowhere.dir());
        assertNull(nowhere.fileOf("oa-leave"));
        assertTrue(nowhere.list().isEmpty());
        try {
            nowhere.save(leave());
            fail("没有目录不该能存");
        } catch (IOException expected) {
            assertEquals("没有流程目录：这份工具不是由插件建出来的", expected.getMessage());
        }
    }

    @Test public void aFlowMayOnlyBeSavedWithASiteProfileThatExists() throws Exception {
        hasSite("oa");
        BrowserFlow f = leave();
        f.site = "hr";
        try {
            store.save(f);
            fail("关联了不存在的站点档案不该存");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("site「hr」没有对应的站点档案"));
        }
        f.site = "oa";
        store.save(f);
        assertEquals("oa", store.get("oa-leave").site);
        // 不关联站点也行（只要步骤里没用到 ${site.…}）
        BrowserFlow plain = BrowserFlow.of("plain", "不关联站点");
        plain.steps.add(new com.google.gson.JsonParser().parse("{\"action\":\"status\"}"));
        plain.site = "hr";
        try {
            store.save(plain);
            fail("关联了不存在的站点档案不该存");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("site「hr」没有对应的站点档案"));
        }
        plain.site = "";
        store.save(plain);
        assertEquals("", store.get("plain").site);
        // 没给站点档案目录的那一份不核对（它没法核对）
        BrowserFlowStore unchecked = new BrowserFlowStore(dir.resolve("unchecked"));
        unchecked.save(plain);
        assertEquals("", unchecked.get("plain").site);
        f.site = "hr";
        unchecked.save(f);
        assertEquals("hr", unchecked.get("oa-leave").site);
    }

    /** 删掉目录里最后一个文件之后，下一次 list() 要重读（空目录的指纹也是空串，不能当成「和上次一样」） */
    @Test public void removingTheLastFlowIsSeenByTheNextList() throws Exception {
        store.save(plain());
        assertEquals(1, store.list().size());
        assertTrue(store.remove("plain"));
        assertTrue("删掉最后一个之后列表要空", store.list().isEmpty());
        assertNull(store.get("plain"));
        assertTrue(store.problems().isEmpty());
        assertFalse(Files.exists(dir.resolve("plain.json")));
    }

    private static BrowserFlow plain() {
        BrowserFlow f = BrowserFlow.of("plain", "不关联站点");
        f.steps.add(new com.google.gson.JsonParser().parse("{\"action\":\"status\"}"));
        return f;
    }

    /**
     * 只是这一回没读到（这里用线程的中断标志制造：JDK 8 里带着中断标志读文件会抛 ClosedByInterruptException；别的程序占着文件时一样），
     * 不是文件坏了：说不清原因可以，但不能记住「读不出来」——中断清掉之后下一次 list() 要重新读到它
     */
    @Test public void aTransientReadFailureIsReportedButNotRemembered() throws Exception {
        store.save(plain());
        // 另一个存放处对象（还没读过）：第一次读正好赶上线程被打断
        BrowserFlowStore other = new BrowserFlowStore(dir, sites);
        Thread.currentThread().interrupt();
        try {
            assertTrue("这一回没读到：" + other.list(), other.list().isEmpty());
            assertEquals("说清是哪个文件、为什么", 1, other.problems().size());
            assertTrue(other.problems().get(0), other.problems().get(0).startsWith("plain.json: 读不出来（"));
        } finally { Thread.interrupted(); }   // 不把这个标志留给同一个线程上的后面用例
        BrowserFlow again = other.get("plain");
        assertNotNull("中断清掉之后重新读到", again);
        assertEquals("plain", again.id);
        assertTrue("不再说它读不出来", other.problems().isEmpty());
        // 内容坏的文件是另一回事：照旧说清原因
        write("bad.json", "{\"id\":\"bad\",\"name\":\"没有步骤\",\"steps\":[]}");
        assertEquals(1, other.list().size());
        assertTrue(other.problems().get(0), other.problems().get(0).startsWith("bad.json: ") && other.problems().get(0).contains("steps 至少要有一步"));
    }

    /**
     * 存完之后下一次 list() 一定重读——就算目录看上去没变（文件名、大小、修改时间都一样：修改时间粒度粗的文件系统上、或者同一刻写的两份一样长的内容）。
     * 目录的指纹靠「把修改时间拨回去」做成不变，不靠睡觉
     */
    @Test public void aSaveIsSeenByTheNextListEvenIfTheFileLooksUnchanged() throws Exception {
        store.save(plain());
        assertEquals("不关联站点", store.get("plain").name);
        Path file = store.fileOf("plain");
        java.nio.file.attribute.FileTime before = Files.getLastModifiedTime(file);
        long size = Files.size(file);
        BrowserFlow renamed = plain();
        renamed.name = "不关联站档";   // 一样长
        store.save(renamed);
        assertEquals("两次写的一样长（不然目录的指纹本来就会变）", size, Files.size(file));
        Files.setLastModifiedTime(file, before);
        assertEquals("存完了就看得见新的内容，不看目录的指纹", "不关联站档", store.get("plain").name);
        assertEquals("还是一份", 1, store.list().size());
    }

    @Test public void aFlowWhoseSiteProfileWasDeletedIsStillListed() throws Exception {
        hasSite("oa");
        store.save(leave());
        assertTrue(sites.remove("oa"));
        List<BrowserFlow> all = store.list();
        assertEquals("站点档案删了，流程不该悄悄不见", 1, all.size());
        assertEquals("oa", all.get(0).site);
        assertTrue("也不算读不出来", store.problems().isEmpty());
        try {
            store.save(all.get(0));
            fail("再存一遍要提醒站点档案没了");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("site「oa」没有对应的站点档案"));
        }
    }

    // ==================== 手改的文件 ====================

    @Test public void handEditedFilesAreSeenWithoutRestart() throws Exception {
        write("oa-leave.json", LEAVE_JSON);
        BrowserFlow first = store.get("oa-leave");
        assertNotNull(first);
        assertEquals("OA请假记录导出", first.name);
        assertNull("别的文件（不是 .json）不看", store.get("notes"));
        write("oa-leave.json", LEAVE_JSON.replace("OA请假记录导出", "请假导出（改过）"));
        BrowserFlow second = store.get("oa-leave");
        assertEquals("改了文件名没变、内容变了：重读", "请假导出（改过）", second.name);
        assertEquals("步骤还是三步", 3, second.steps.size());
        write("other.json", LEAVE_JSON.replace("oa-leave", "other"));
        assertEquals("按 id 排序", java.util.Arrays.asList("oa-leave", "other"), ids(store.list()));
        Files.delete(dir.resolve("other.json"));
        assertEquals("删了就没了", java.util.Arrays.asList("oa-leave"), ids(store.list()));
    }

    private static List<String> ids(List<BrowserFlow> flows) {
        List<String> out = new java.util.ArrayList<String>();
        for (BrowserFlow f : flows) out.add(f.id);
        return out;
    }

    @Test public void filesThatCannotBeReadAreSkippedAndNamed() throws Exception {
        write("broken.json", "{ 这不是 JSON");
        write("big.json", repeat('x', (int) BrowserFlowStore.MAX_FILE_BYTES + 1));
        write("oa.json", LEAVE_JSON.replace("oa-leave", "other"));       // id 和文件名对不上
        write("bad.json", "{\"id\":\"bad\",\"name\":\"没有步骤\",\"steps\":[]}");
        write("ok.json", LEAVE_JSON.replace("oa-leave", "ok"));
        assertEquals("只有读得出来的那一份", java.util.Arrays.asList("ok"), ids(store.list()));
        List<String> problems = store.problems();
        assertEquals(problems.toString(), 4, problems.size());
        assertTrue(problems.toString(), problems.get(0).startsWith("bad.json: ") && problems.get(0).contains("steps 至少要有一步"));
        assertTrue(problems.toString(), problems.get(1).startsWith("big.json: 超过 128 KB"));
        assertEquals("话里说清是哪一类东西", "big.json: 超过 128 KB，不是一份流程", problems.get(1));
        assertTrue(problems.toString(), problems.get(2).startsWith("broken.json: 读不出来"));
        assertTrue(problems.toString(), problems.get(3).startsWith("oa.json: ") && problems.get(3).contains("里面的 id 是「other」"));
        assertNull(store.get("bad"));
        assertNull(store.get("other"));
    }

    @Test public void theImpliedToolIsWrittenDownWhenTheFileIsRead() throws Exception {
        write("nav.json", "{\"id\":\"nav\",\"name\":\"导航\",\"steps\":[{\"action\":\"open\",\"url\":\"http://oa/\"},{\"action\":\"refresh\"},{\"action\":\"back\"},"
                + "{\"tool\":\"BrowserScreenshot\",\"path\":\"a.png\"},{\"action\":\"status\"}]}");
        List<com.google.gson.JsonObject> steps = new java.util.ArrayList<com.google.gson.JsonObject>();
        for (com.google.gson.JsonElement e : store.get("nav").steps) steps.add(e.getAsJsonObject());
        assertEquals(5, steps.size());
        assertTrue("导航那三步的 tool 写下来了：" + steps.get(0), steps.get(0).has("tool") && steps.get(1).has("tool") && steps.get(2).has("tool"));
        assertEquals("Browser", steps.get(0).get("tool").getAsString());
        assertEquals("Browser", steps.get(1).get("tool").getAsString());
        assertEquals("Browser", steps.get(2).get("tool").getAsString());
        assertEquals("BrowserScreenshot", steps.get(3).get("tool").getAsString());
        assertFalse("页面动作不写 tool（就是 BrowserAction）", steps.get(4).has("tool"));
    }

    // ==================== 删 ====================

    @Test public void removingADeletesOnlyThatFile() throws Exception {
        hasSite("oa");
        store.save(leave());
        BrowserFlow other = leave();
        other.id = "oa-report";
        store.save(other);
        assertTrue(store.remove("oa-leave"));
        assertFalse("已经删了", store.remove("oa-leave"));
        assertFalse("从来没有过", store.remove("nope"));
        assertEquals(java.util.Arrays.asList("oa-report"), ids(store.list()));
        assertFalse("id 不合法的不去碰文件（拼不出安全的文件名）", store.remove("../../sites/oa"));
        assertTrue("站点档案目录没有被动", Files.isRegularFile(siteDir.resolve("oa.json")));
    }

    // ==================== 共用的那一份 ====================

    @Test public void sharedPointsAtTheProgramDirectory() throws Exception {
        assertSame("整个 minion 共用一个对象", BrowserFlowStore.shared(), BrowserFlowStore.shared());
        assertEquals(Config.jarDir().resolve(".minion").resolve("browser").resolve("flows").toString(), BrowserFlowStore.shared().dir().toString());
        assertTrue(BrowserFlowStore.shared().dir().toString().replace('\\', '/').endsWith("/.minion/browser/flows"));
        assertSame("按共用的站点档案核对 site", BrowserSiteStore.shared(), BrowserFlowStore.shared().sites());
        BrowserFlowStore.shared().list();
        BrowserFlowStore.shared().problems();
    }
}
