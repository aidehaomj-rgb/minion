package com.minion.core.tools.plugin;

import com.minion.core.tools.Tool;
import com.minion.core.tools.Workspace;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/** 浏览器插件：状态文案三分支、工具产出、启用开关触发落盘、配置变更触发重建 */
public class BrowserPluginTest {

    private static class CountingSaver implements Runnable {
        int count;
        @Override public void run() { count++; }
    }

    private static BrowserPlugin plugin(BrowserConfig c, CountingSaver saver) {
        return new BrowserPlugin(c, new BrowserManager(c), saver);
    }

    @Test
    public void idAndDisplayName() {
        BrowserPlugin p = plugin(new BrowserConfig(), new CountingSaver());
        assertEquals("browser", p.id());
        assertEquals("浏览器操作", p.displayName());
        assertTrue("浏览器控制出厂启用", p.enabled());
    }

    @Test
    public void statusTextWithoutPath() {
        assertEquals("默认启用；首次使用自动探测 Chrome", plugin(new BrowserConfig(), new CountingSaver()).statusText());
    }

    /** 未配置浏览器路径时不能点启用（工具页勾选框禁用）；配置后放行 */
    @Test
    public void canEnableRequiresPath() {
        BrowserConfig c = new BrowserConfig();
        assertFalse(plugin(c, new CountingSaver()).canEnable());
        c.path = "C:\\chrome.exe";
        assertTrue(plugin(c, new CountingSaver()).canEnable());
    }

    @Test
    public void statusTextShowsPortOnly() {
        BrowserConfig c = new BrowserConfig();
        c.path = "C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe";
        c.port = 9333;
        assertEquals("端口 9333", plugin(c, new CountingSaver()).statusText());
        c.headless = true;   // 有头/无头不再进工具页文案
        assertEquals("端口 9333", plugin(c, new CountingSaver()).statusText());
    }

    /** 审计由插件建工具时挂上（内网浏览器方案 BR8）：指向程序目录下的 .minion/browser/audit.jsonl；挂上不碰磁盘 */
    @Test
    public void createToolsBindsTheAuditUnderTheProgramDirectoryWithoutTouchingTheDisk() {
        BrowserConfig c = new BrowserConfig();
        BrowserManager manager = new BrowserManager(c);
        new BrowserPlugin(c, manager, null).createTools(new ToolContext(new Workspace("."), "./skills", null, null));
        com.minion.core.tools.browser.BrowserAudit audit = manager.boundAudit();
        assertNotNull(audit);
        assertTrue(audit.file().toString(), audit.file().toString().replace('\\', '/')
                .endsWith(com.minion.core.config.Config.jarDir().resolve(".minion").resolve("browser").resolve("audit.jsonl").toString().replace('\\', '/')));
        assertSame("开关默认开：该往这儿记", audit, manager.audit());
        c.auditEnabled = false;
        assertNull(manager.audit());
    }

    @Test
    public void createsFiveBrowserToolsByDefaultAndEvalIsAnOptInHighRiskTool() {
        BrowserConfig c = new BrowserConfig();
        c.path = "C:\\chrome.exe";
        ToolContext ctx = new ToolContext(new Workspace("."), "./skills", null, null);
        List<Tool> tools = plugin(c, new CountingSaver()).createTools(ctx);
        assertEquals(5, tools.size());
        List<String> names = new ArrayList<String>();
        for (Tool t : tools) names.add(t.name());
        assertEquals("[Browser, BrowserScreenshot, BrowserDebug, BrowserAction, BrowserBatch]", names.toString());
        c.evalEnabled = true;
        tools = plugin(c, new CountingSaver()).createTools(ctx);
        assertEquals(6, tools.size());
        Tool eval = tools.get(1);
        assertEquals("BrowserEval", eval.name());
        assertTrue(eval.isHighRisk(new com.google.gson.JsonObject()));
    }

    @Test
    public void toolsCreatedEvenWhenDisabledOrPathBlank() {
        // 工具无条件创建，启停由 ToolRegistry 的 gate 过滤（拉模式）
        ToolContext ctx = new ToolContext(new Workspace("."), "./skills", null, null);
        assertEquals(5, plugin(new BrowserConfig(), new CountingSaver()).createTools(ctx).size());
    }

    @Test
    public void setEnabledPersistsViaSaver() {
        BrowserConfig c = new BrowserConfig();
        CountingSaver saver = new CountingSaver();
        BrowserPlugin p = plugin(c, saver);
        p.setEnabled(true);
        assertTrue(c.enabled);
        assertEquals(1, saver.count);
    }

    @Test
    public void onConfigChangedRebuildsSession() {
        BrowserConfig c = new BrowserConfig();
        c.path = "C:\\a\\chrome.exe";
        CountingSaver saver = new CountingSaver();
        BrowserPlugin p = plugin(c, saver);
        assertNotNull(p.manager().session());
        c.path = "C:\\b\\chrome.exe";
        p.onConfigChanged();
        // 重建后是新对象（旧 session 已丢弃）
        assertNotNull(p.manager().session());
        assertEquals("C:\\b\\chrome.exe", p.manager().config().path);
    }

    @Test
    public void setEnabledWorksWithoutSaver() {
        BrowserPlugin p = plugin(new BrowserConfig(), null);
        p.setEnabled(true);       // 不抛 NPE
        assertTrue(p.enabled());
    }

    /** 内网浏览器方案 BR11：路径空着时点「启用」先探测——探到就填上路径（没探到只在状态文案里指路）；已有路径 / 附着模式不动 */
    @Test
    public void fillPathByDetectionFillsThePathOrSaysChromeWasNotFound() {
        CountingSaver saver = new CountingSaver();
        BrowserPlugin p = plugin(new BrowserConfig(), saver);
        assertEquals("C:\\Chrome\\chrome.exe",
                p.fillPathByDetection(() -> com.minion.core.tools.browser.ChromeLauncher.Detection.known("C:\\Chrome\\chrome.exe", "109.0.1")).path);
        assertEquals("C:\\Chrome\\chrome.exe", p.config().path);
        assertTrue("填上之后就能启用", p.canEnable());
        assertEquals("探测本身不落盘（启用时才落）", 0, saver.count);
        assertEquals("端口 9222", p.statusText());
        // 没探到：路径还空着，状态文案指路，还是不能直接启用
        BrowserPlugin q = plugin(new BrowserConfig(), new CountingSaver());
        assertFalse(q.fillPathByDetection(() -> com.minion.core.tools.browser.ChromeLauncher.Detection.NONE).found());
        assertEquals("", q.config().path);
        assertFalse(q.canEnable());
        assertTrue(q.statusText(), q.statusText().contains("没探测到 Chrome") && q.statusText().contains("配置"));
        // 探测函数自己出错：按没探到处理，不往上抛
        try {
            assertFalse(q.fillPathByDetection(() -> { throw new IllegalStateException("reg.exe 读不了"); }).found());
        } catch (RuntimeException blownUp) {
            fail("探测自己出错应该按没探到处理，不该往上抛：" + blownUp);
        }
        assertTrue(q.statusText().contains("没探测到 Chrome"));
        // 已经有路径、或者是附着模式：不探测（探测函数被调到就让用例失败）
        BrowserConfig configured = new BrowserConfig();
        configured.path = "D:\\chrome.exe";
        assertFalse(plugin(configured, new CountingSaver()).fillPathByDetection(() -> { fail("有路径就不该探测"); return null; }).found());
        BrowserConfig attach = new BrowserConfig();
        attach.attach = true;
        assertFalse(plugin(attach, new CountingSaver()).fillPathByDetection(() -> { fail("附着模式不该探测"); return null; }).found());
        // 路径之后被填上：「没探到」的提示消失
        q.config().path = "D:\\chrome.exe";
        assertEquals("端口 9222", q.statusText());
    }
}
