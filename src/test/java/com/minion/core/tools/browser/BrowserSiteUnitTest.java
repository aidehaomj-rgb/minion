package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;

import static org.junit.Assert.*;

/**
 * 站点档案里不碰浏览器、也不碰文件的那部分（内网浏览器方案 BR15）：denyClickText 怎么并进危险动作清单（只多认几个可见文字里的字样，
 * 站点清单、选择器、配置里的错都原样带着）、确认卡上要说清命中的是哪一份清单、按主机名推档案 id、工具说明和参数表里的站点动作。
 * 文件读写和校验在 {@link BrowserSiteStoreTest}；真实 Chrome 上的确认链在 {@link BrowserSiteRealTest}。
 */
public class BrowserSiteUnitTest {

    @Test public void theSitesWordsJoinTheDangerTextsNextToTheConfiguredOnes() {
        BrowserPolicy base = BrowserPolicy.parse("", "", "删除, css=.danger");
        BrowserPolicy plus = base.plusDangerTexts(Arrays.asList(" 保存 ", "删除", "DELETE", "", null));
        assertEquals("去空白、转小写、和已有的不重复", Arrays.asList("删除", "保存", "delete"), plus.dangerousTexts());
        assertEquals("选择器原样", Arrays.asList(".danger"), plus.dangerousSelectors());
        assertTrue(plus.textMatches("点了保存再说"));
        assertTrue(plus.textMatches("点 Delete"));
        assertFalse(plus.textMatches("普通按钮"));
        assertEquals("原来的那份不变", Arrays.asList("删除"), base.dangerousTexts());
        assertEquals("", plus.dangerProblem());
    }

    @Test public void siteListsAndConfigurationProblemsAreCarriedOverUnchanged() {
        BrowserPolicy restricted = BrowserPolicy.parse("http://oa", "http://bad", "删除").plusDangerTexts(Arrays.asList("保存"));
        assertTrue(restricted.restricted());
        assertEquals(Arrays.asList("http://oa"), restricted.allowedOrigins());
        assertEquals(Arrays.asList("http://bad"), restricted.deniedOrigins());
        assertFalse("拒绝清单里的站点照样拒绝", restricted.check("http://bad/x").allowed);
        assertFalse("站点清单没变：不在清单里的还是不放行", restricted.check("http://other/").allowed);
        assertTrue(restricted.check("http://oa/x").allowed);
        BrowserPolicy broken = BrowserPolicy.parse("", "", "css=");
        BrowserPolicy brokenPlus = broken.plusDangerTexts(Arrays.asList("保存"));
        assertEquals("配置里的错要留着：点击时要说清", broken.dangerProblem(), brokenPlus.dangerProblem());
    }

    @Test public void withNoConfiguredPatternsASiteAloneMakesClicksNeedConfirmation() {
        BrowserSite site = BrowserSite.of("oa", "办公OA", "http://oa");
        assertTrue("默认什么都没有", !BrowserPolicy.none().hasDanger());
        assertTrue("null / 空表 = 还是没有", !BrowserPolicy.none().plusDangerTexts(null).hasDanger());
        assertTrue(!BrowserPolicy.none().plusDangerTexts(new ArrayList<String>()).hasDanger());
        assertTrue(!BrowserPolicy.none().plusDangerTexts(Arrays.asList("", "  ", null)).hasDanger());
        site.denyClickText.add("保存");
        BrowserPolicy withSite = BrowserPolicy.none().plusDangerTexts(site.denyClickText);
        assertTrue(withSite.hasDanger());
        assertTrue(withSite.textMatches("保存并提交"));
        assertFalse("没配站点清单的不会因为档案而变成受限", withSite.restricted());
        assertTrue(withSite.allowedOrigins().isEmpty());
    }

    @Test public void theConfirmationNamesWhichListTheWordCameFrom() {
        BrowserSite site = BrowserSite.of("oa", "办公OA", "http://oa");
        site.denyClickText = Arrays.asList("保存", "作废");
        String fromSite = "站点档案「办公OA（oa）」的 denyClickText";
        assertEquals(fromSite, BrowserDanger.sourceOf(new BrowserDanger.Hit("保存", "保存", false), site));
        assertEquals(fromSite, BrowserDanger.sourceOf(new BrowserDanger.Hit("暂存并保存", "保存", false), site));
        assertEquals("档案里没有这个字样：算配置清单的", "browser.dangerousPatterns",
                BrowserDanger.sourceOf(new BrowserDanger.Hit("删除", "删除", false), site));
        assertEquals("选择器命中的总是配置清单的（档案里只写字样）", "browser.dangerousPatterns",
                BrowserDanger.sourceOf(new BrowserDanger.Hit("提交", "#submit", true), site));
        assertEquals("页面不属于任何站点", "browser.dangerousPatterns", BrowserDanger.sourceOf(new BrowserDanger.Hit("保存", "保存", false), null));
        BrowserSite mixedCase = BrowserSite.of("oa", "办公OA", "http://oa");
        mixedCase.denyClickText = Arrays.asList("Delete");
        assertEquals("英文不分大小写（存下去的会是小写，这里挡的是手写文件）", fromSite,
                BrowserDanger.sourceOf(new BrowserDanger.Hit("Delete", "delete", false), mixedCase));
        assertEquals("browser.dangerousPatterns", BrowserDanger.sourceOf(null, site));
    }

    /** 关卡上说的话（真实 Chrome 上的确认链在 BrowserSiteRealTest；这里只看没带 userConfirmed 时拒绝的话里写没写清是哪一份清单） */
    @Test public void theRefusalAndTheCardSayWhichListWasHit() throws Exception {
        String fromSite = "站点档案「办公OA（oa）」的 denyClickText";
        try {
            BrowserDanger.guard("http://oa.corp.local/todo", new BrowserDanger.Hit("保存", "保存", false), new JsonObject(), null, fromSite);
            fail("没带 userConfirmed 就该拒绝");
        } catch (IOException refused) {
            assertTrue(refused.getMessage(), refused.getMessage().contains(
                    "在 http://oa.corp.local/todo 点击「保存」（命中 " + fromSite + " 的字样「保存」）"));
            assertTrue(refused.getMessage(), refused.getMessage().contains("userConfirmed"));
        }
        JsonObject selector = new JsonObject();
        selector.addProperty("userConfirmed", true);
        try {
            BrowserDanger.guard("http://oa.corp.local/todo", new BrowserDanger.Hit("提交", "#submit", true), selector, null, "browser.dangerousPatterns");
            fail("没有确认门就该拒绝");
        } catch (IOException refused) {
            assertTrue(refused.getMessage(), refused.getMessage().contains("（命中 browser.dangerousPatterns 的选择器「#submit」）"));
            assertTrue(refused.getMessage(), refused.getMessage().contains("没有用户确认通道"));
        }
        JsonObject yes = new JsonObject();
        yes.addProperty("userConfirmed", true);
        // 确认卡上代表这次操作的那一件「工具」：高危、写明是什么事、不执行
        com.minion.core.tools.Tool card = BrowserDanger.card("新建站点档案「办公OA（oa）」");
        assertEquals("BrowserAction", card.name());
        assertTrue(card.isHighRisk(yes));
        assertEquals("新建站点档案「办公OA（oa）」", card.riskDetail(yes));
    }

    /** 新站点不带 id 时按当前页面的主机名推：主机名的第一段；点分十进制的地址整个算；推不出合法 id 的给空串 */
    @Test public void theIdIsDerivedFromTheHostName() {
        assertEquals("oa", BrowserActionTool.hostLabel("http://oa.corp.local/workflow/todo?x=1"));
        assertEquals("oa", BrowserActionTool.hostLabel("http://OA"));
        assertEquals("点分十进制的地址整个算，端口不算", "10-1-2-3", BrowserActionTool.hostLabel("http://10.1.2.3:8080/x"));
        assertEquals("10-1-2-3", BrowserActionTool.hostLabel("https://10.1.2.3/"));
        assertEquals("myhost-01", BrowserActionTool.hostLabel("http://myhost-01.example"));
        assertEquals("IPv6 字面量推不出合法的 id", "", BrowserActionTool.hostLabel("http://[::1]:8080/x"));
        assertEquals("", BrowserActionTool.hostLabel("http://[2001:db8::1]:9/"));
        assertEquals("空白页没有主机名", "", BrowserActionTool.hostLabel("about:blank"));
        assertEquals("", BrowserActionTool.hostLabel(""));
        assertEquals("", BrowserActionTool.hostLabel(null));
        assertEquals("", BrowserActionTool.hostLabel("file:///C:/x.html"));
    }

    /** 工具说明里讲了站点档案这三个动作；参数表里有 site（对象）和 siteId */
    @Test public void theToolDescribesTheSiteActionsAndTheirParameters() {
        BrowserActionTool tool = new BrowserActionTool((BrowserSession) null);
        String description = BrowserActionTool.helpText("site");
        for (String point : new String[]{"站点档案", "site_list", "site_get", "site_save", "denyClickText", "userConfirmed", ".minion/browser/sites"})
            assertTrue("站点档案帮助要点：" + point, description.contains(point));
        JsonObject properties = tool.schema().getAsJsonObject("properties");
        assertTrue(properties.has("siteId"));
        assertTrue("参数表里有 site（对象）", properties.has("site"));
        assertEquals("object", properties.getAsJsonObject("site").get("type").getAsString());
        assertTrue(properties.getAsJsonObject("site").get("description").getAsString().contains("site_save"));
    }
}
