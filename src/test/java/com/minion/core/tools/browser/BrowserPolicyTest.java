package com.minion.core.tools.browser;

import org.junit.Test;

import java.util.Arrays;

import static org.junit.Assert.*;

/**
 * 站点策略（内网浏览器方案 BR8）：允许 / 拒绝清单怎么解析、一个地址放不放行、危险动作怎么配。
 * 纯逻辑，不要 Chrome。
 */
public class BrowserPolicyTest {
    private static BrowserPolicy policy(String allowed, String denied, String dangerous) {
        return BrowserPolicy.parse(allowed, denied, dangerous);
    }

    // ===================== 清单的写法 =====================

    @Test public void nothingConfiguredMeansNothingRestricted() {
        BrowserPolicy p = policy("", "", "");
        assertFalse(p.restricted());
        assertTrue(p.check("http://oa.corp/dept?id=1").allowed);
        assertTrue(p.check("chrome://settings").allowed);
        assertTrue(p.check("file:///C:/Windows/win.ini").allowed);
        assertTrue(p.check("").allowed);
        assertFalse(p.hasDanger());
        assertEquals("", p.problem());
    }

    @Test public void listsAcceptCommaNewlineAndJsonArrayForms() {
        for (String form : new String[]{"http://a.corp, http://b.corp:8080", "http://a.corp\nhttp://b.corp:8080", "http://a.corp;http://b.corp:8080",
                "[\"http://a.corp\", \"http://b.corp:8080\"]"}) {
            BrowserPolicy p = policy(form, "", "");
            assertTrue(form, p.check("http://a.corp/x").allowed && p.check("http://b.corp:8080/x").allowed);
            assertEquals(form, 2, p.allowedOrigins().size());
        }
        BrowserPolicy denied = policy("", "http://evil.corp", "");
        assertFalse(denied.check("http://evil.corp/").allowed);
        assertTrue(denied.check("http://evil.corp:8080/").allowed);
        assertEquals(Arrays.asList("http://evil.corp"), denied.deniedOrigins());
    }

    @Test public void originsAreComparedAsOriginsNotAsStrings() {
        BrowserPolicy p = policy("http://OA.Corp", "", "");
        assertTrue(p.check("http://oa.corp").allowed);
        assertTrue("默认端口和没写端口是一回事", p.check("http://oa.corp:80/app/list").allowed);
        assertTrue(p.check("http://oa.corp/app/list?x=1#frag").allowed);
        assertFalse("协议不同就是另一个源", p.check("https://oa.corp/").allowed);
        assertFalse(p.check("http://oa.corp:8080/").allowed);
        assertFalse("子域不算", p.check("http://sub.oa.corp/").allowed);
        assertFalse("地址里带着这个字样不算", p.check("http://evil.corp/?u=http://oa.corp").allowed);
        assertEquals(Arrays.asList("http://oa.corp"), p.allowedOrigins());
        assertEquals("http://oa.corp", p.origin("HTTP://OA.CORP:80/x?y#z"));
    }

    @Test public void emptyIgnoresWhitespaceAndDuplicates() {
        BrowserPolicy p = policy(" http://a.corp , http://a.corp/ ,", "", "");
        assertEquals(Arrays.asList("http://a.corp"), p.allowedOrigins());
    }

    @Test public void anAllowListAdmitsOnlyListedOrigins() {
        BrowserPolicy p = policy("http://oa.corp", "http://bad.corp", "");
        assertTrue(p.check("http://oa.corp/").allowed);
        assertFalse(p.check("http://other.corp/").allowed);
        assertFalse(p.check("chrome://settings/").allowed);
        assertFalse(p.check("file:///C:/Windows/win.ini").allowed);
        assertFalse(p.check("data:text/html,hello").allowed);
        assertFalse(p.check("javascript:alert(1)").allowed);
        assertTrue("空白页不算站点", p.check("about:blank").allowed);
        assertFalse(p.check("").allowed);
        assertEquals("", p.problem());
    }

    @Test public void reasonsSayWhichListAndWhichOrigin() {
        BrowserPolicy allow = policy("http://oa.corp", "", "");
        BrowserPolicy.Decision other = allow.check("http://other.corp/x");
        assertFalse(other.allowed);
        assertEquals("http://other.corp", other.origin);
        assertTrue(other.reason, other.reason.contains("http://other.corp") && other.reason.contains("allowedOrigins"));
        BrowserPolicy.Decision chrome = allow.check("chrome://settings/");
        assertFalse(chrome.allowed);
        assertTrue(chrome.reason, chrome.reason.contains("chrome://") && chrome.reason.contains("http"));
        BrowserPolicy deny = policy("", "http://bad.corp", "");
        BrowserPolicy.Decision bad = deny.check("http://bad.corp/x");
        assertFalse(bad.allowed);
        assertTrue(bad.reason, bad.reason.contains("http://bad.corp") && bad.reason.contains("deniedOrigins"));
        assertTrue("拒绝清单之外的照常放行", deny.check("http://any.corp/").allowed);
        assertTrue("只配了拒绝清单时不限制别的协议（清单里只写得下 http / https 的源）", deny.check("chrome://settings/").allowed && deny.check("file:///C:/x").allowed);
    }

    @Test public void aBrokenListRefusesEverythingUntilItIsFixed() {
        BrowserPolicy p = policy("oa.corp", "", "");
        assertTrue(p.restricted());
        assertTrue(p.problem(), p.problem().contains("oa.corp") && p.problem().contains("allowedOrigins"));
        for (String url : new String[]{"http://oa.corp/", "http://other.corp/", "chrome://settings/"})
            assertFalse(url, p.check(url).allowed);
        assertTrue(p.check("http://oa.corp/").reason, p.check("http://oa.corp/").reason.endsWith(p.problem()));
        assertTrue("空白页不算站点：清单写错了也放行，诊断才连得上", p.check("about:blank").allowed);
        assertTrue(policy("", "oa.corp", "").problem().contains("deniedOrigins"));
        assertTrue(policy("", "", "").problem().isEmpty());
    }

    @Test public void brokenJsonAndUnknownSchemesAreReportedNotGuessed() {
        assertTrue(policy("[\"http://a.corp\"", "", "").problem().contains("JSON"));
        assertTrue(policy("", "", "").check("http://oa.corp").allowed);
        assertTrue(policy("ftp://a.corp", "", "").problem().contains("ftp"));
        assertTrue(policy("http://", "", "").problem().length() > 0);
        assertTrue(policy("http://a.corp/path", "", "").problem().contains("path"));
        assertTrue(policy("http://a.corp?x=1", "", "").problem().contains("路径"));
        assertFalse(policy("", "", "").restricted());
    }

    @Test public void ipv6AndNumericHostsAreOriginsToo() {
        BrowserPolicy p = policy("http://[::1]:8080, http://10.0.0.5", "", "");
        assertEquals("", p.problem());
        assertTrue(p.check("http://[::1]:8080/x").allowed);
        assertTrue(p.check("http://10.0.0.5:80/x").allowed);
        assertFalse(p.check("http://[::1]:8081/x").allowed);
        assertFalse(p.check("http://10.0.0.6/x").allowed);
        assertEquals(Arrays.asList("http://[::1]:8080", "http://10.0.0.5"), p.allowedOrigins());
    }

    @Test public void denyListWinsOverAllowListForTheSameOrigin() {
        BrowserPolicy p = policy("http://a.corp, http://b.corp", "http://a.corp", "");
        assertEquals("", p.problem());
        assertFalse(p.check("http://a.corp/x").allowed);
        assertTrue(p.check("http://b.corp/x").allowed);
        assertEquals(Arrays.asList("http://b.corp"), p.allowedOrigins());
    }

    // ===================== 危险动作 =====================

    @Test public void aBrokenDangerListOnlyBlocksClicksNotSites() {
        BrowserPolicy p = policy("", "", "css=");
        assertFalse("危险动作清单写错不影响站点放行", p.restricted());
        assertTrue(p.check("http://oa.corp/").allowed);
        assertTrue("但算配了危险动作：点击会被挡下来说明原因", p.hasDanger());
        assertTrue(p.dangerProblem(), p.dangerProblem().contains("css="));
        assertEquals("", p.problem());
    }
    @Test public void dangerousPatternsSplitIntoTextsAndCssSelectors() {
        BrowserPolicy p = policy("", "", "删除, 作废 , css=button.danger, css=[data-act=remove]");
        assertTrue(p.hasDanger());
        assertEquals(Arrays.asList("删除", "作废"), p.dangerousTexts());
        assertEquals(Arrays.asList("button.danger", "[data-act=remove]"), p.dangerousSelectors());
        BrowserPolicy none = policy("", "", " , ");
        assertFalse(none.hasDanger());
        assertEquals("", none.problem());
    }

    @Test public void dangerousPatternsAcceptJsonArrayAndNewlines() {
        BrowserPolicy p = policy("", "", "[\"删除\",\"css=a.del\"]");
        assertEquals(Arrays.asList("删除"), p.dangerousTexts());
        assertEquals(Arrays.asList("a.del"), p.dangerousSelectors());
        BrowserPolicy lines = policy("", "", "删除\n提交");
        assertEquals(Arrays.asList("删除", "提交"), lines.dangerousTexts());
    }

    @Test public void textPatternsMatchVisibleTextIgnoringLatinCase() {
        BrowserPolicy p = policy("", "", "删除, submit");
        assertTrue(p.textMatches("删除订单"));
        assertTrue(p.textMatches("批量删除"));
        assertTrue("英文不分大小写", p.textMatches("Submit order") && p.textMatches("SUBMIT"));
        assertFalse(p.textMatches("保存"));
        assertFalse(p.textMatches(""));
        BrowserPolicy empty = policy("", "", "");
        assertFalse(empty.textMatches("删除"));
    }
}
