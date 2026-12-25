package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.plugin.BrowserConfig;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

/**
 * 2026-12-25 对标优化 B 组 P1-1 / P2-3：动作没带 timeoutMs 时用哪个超时。
 * 显式传了的以它为准 → 站点档案的 timeouts（动作名，其次 defaultLocatorMs；browser.siteTimeoutsEnabled）→ 全局默认
 * （browser.fastLocatorTimeout 开着 3000、关着 10000）。等待类动作超时的报错里写着实际用的毫秒数，拿它对。
 */
public class BrowserGroupBTimeoutTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private GroupBRig rig;

    @After public void disconnect() throws Exception { if (rig != null) rig.close(); }

    private void assertTimedOut(ToolResult out, int ms) {
        assertFalse(out.output, out.ok);
        assertTrue(out.output, out.output.contains("等待超时（" + ms + " ms）"));
    }

    private ToolResult waitText() {
        return rig.tool(null).execute(GroupBRig.json("action", "wait_text", "value", "不会出现的文字"));
    }

    /** 先连上（不带句柄的工具不会自己建连接）：连上之后会话才知道自己停在哪个页面上、属于哪个站点档案 */
    private void warmUp() {
        assertTrue(rig.tool(null).execute(GroupBRig.json("action", "status")).ok);
    }

    private void site(long waitText, long waitUrl) throws Exception {
        BrowserSite site = BrowserSite.of("oa", "办公OA", "http://oa");
        site.timeouts.put("wait_text", waitText);
        site.timeouts.put("wait_url", waitUrl);
        rig.session.setSites(new BrowserSiteStore(tmp.getRoot().toPath().resolve("sites")));
        rig.session.sites().save(site);
    }

    /** 纯计算的那一张表：动作、站点档案、两个开关 */
    @Test public void theDefaultTimeoutIsAPureFunctionOfTheActionTheSiteAndTheSwitches() {
        BrowserConfig on = new BrowserConfig(), off = new BrowserConfig();
        off.fastLocatorTimeout = false;
        assertEquals(3000, BrowserActionTool.defaultTimeout("wait", null, on));
        assertEquals(3000, BrowserActionTool.defaultTimeout("click", null, on));
        assertEquals("关掉 fastLocatorTimeout 回 10000", 10000, BrowserActionTool.defaultTimeout("wait", null, off));
        BrowserSite byAction = BrowserSite.of("oa", "办公OA", "http://oa");
        byAction.timeouts.put("wait_text", 20000L);
        assertEquals("站点给这个动作记了就用它", 20000, BrowserActionTool.defaultTimeout("wait_text", byAction, on));
        assertEquals("没给 click 记：还是全局默认", 3000, BrowserActionTool.defaultTimeout("click", byAction, on));
        BrowserSite generic = BrowserSite.of("oa", "办公OA", "http://oa");
        generic.timeouts.put("defaultLocatorMs", 5000L);
        assertEquals("defaultLocatorMs 给所有动作兜底", 5000, BrowserActionTool.defaultTimeout("click", generic, on));
        generic.timeouts.put("wait_text", 20000L);
        assertEquals("动作名优先于 defaultLocatorMs", 20000, BrowserActionTool.defaultTimeout("wait_text", generic, on));
        on.siteTimeoutsEnabled = false;
        assertEquals("关掉 siteTimeoutsEnabled 就忽略档案里的", 3000, BrowserActionTool.defaultTimeout("wait_text", byAction, on));
        assertEquals("短超时关着 + 档案记了：档案优先", 20000, BrowserActionTool.defaultTimeout("wait_text", byAction, off));
        off.siteTimeoutsEnabled = false;
        assertEquals("两个开关都关着：10000，不看档案", 10000, BrowserActionTool.defaultTimeout("wait_text", byAction, off));
        BrowserConfig onlyAOff = new BrowserConfig();
        onlyAOff.reliabilityFastTimeout = false;
        assertEquals("只关 reliabilityFastTimeout 也回 10000（AND 配套）", 10000, BrowserActionTool.defaultTimeout("wait_text", null, onlyAOff));
        onlyAOff.reliabilityFastTimeout = true;
        onlyAOff.fastLocatorTimeout = false;
        assertEquals("只关 fastLocatorTimeout 也回 10000（AND 配套）", 10000, BrowserActionTool.defaultTimeout("wait_text", null, onlyAOff));
        BrowserSite broken = BrowserSite.of("oa", "办公OA", "http://oa");
        broken.timeouts.put("wait_text", 10L);
        assertEquals("不在合法范围里的不当默认值", 3000, BrowserActionTool.defaultTimeout("wait_text", broken, on));
        assertEquals("没有动作名也退回全局默认", 3000, BrowserActionTool.defaultTimeout(null, byAction, on));
    }

    /** 出厂：没带 timeoutMs 的等待用 3000 毫秒的短超时（不再干等 10 秒） */
    @Test public void withoutTimeoutMsAWaitUsesTheFastDefault() throws Exception {
        rig = new GroupBRig(tmp, "P1", "http://oa/one");
        warmUp();
        long started = System.currentTimeMillis();
        assertTimedOut(waitText(), 3000);
        long elapsed = System.currentTimeMillis() - started;
        assertTrue("没有按原来的 10000 等：实际 " + elapsed + " 毫秒", elapsed < 9000);
    }

    /** 显式传了 timeoutMs：以它为准，站点档案和全局默认都不插手 */
    @Test public void anExplicitTimeoutMsAlwaysWins() throws Exception {
        rig = new GroupBRig(tmp, "P1", "http://oa/one");
        warmUp();
        site(20000, 20000);
        assertTimedOut(rig.tool(null).execute(GroupBRig.json("action", "wait_text", "value", "不会出现的文字", "timeoutMs", 400)), 400);
    }

    /** 站点档案里记了这个动作的默认超时：没带 timeoutMs 就按它等（按动作名记） */
    @Test public void theSitesOwnTimeoutIsUsedWhenTheCallerGaveNone() throws Exception {
        rig = new GroupBRig(tmp, "P1", "http://oa/one");
        warmUp();
        site(1500, 1300);
        assertEquals("页面在这个档案的站点上", "oa", rig.session.currentSite().id);
        assertTimedOut(waitText(), 1500);
        assertTimedOut(rig.tool(null).execute(GroupBRig.json("action", "wait_url", "value", "从不出现")), 1300);
    }

    /** 关掉 siteTimeoutsEnabled：忽略档案里的 timeouts，用全局默认 */
    @Test public void theSiteTimeoutsAreIgnoredWhenTheSwitchIsOff() throws Exception {
        rig = new GroupBRig(tmp, "P1", "http://oa/one");
        warmUp();
        site(1500, 1300);
        rig.config.siteTimeoutsEnabled = false;
        assertTimedOut(waitText(), 3000);
    }

    /** 关掉 fastLocatorTimeout：没带 timeoutMs 的等待回到 10000 毫秒 */
    @Test public void withFastLocatorTimeoutOffTheOldDefaultIsBack() throws Exception {
        rig = new GroupBRig(tmp, "P1", "http://oa/one");
        warmUp();
        rig.config.fastLocatorTimeout = false;
        assertTimedOut(waitText(), 10000);
    }
}
