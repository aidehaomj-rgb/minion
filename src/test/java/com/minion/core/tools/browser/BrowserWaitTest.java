package com.minion.core.tools.browser;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import org.junit.Test;

import java.io.IOException;
import java.util.regex.Pattern;

import static org.junit.Assert.*;

/** 等待类动作里不碰浏览器的部分（内网浏览器方案 BR6）：地址匹配、state 参数、哪些报错算「还在导航」、页面脚本里回什么 */
public class BrowserWaitTest {
    private static JsonObject args(String... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) o.addProperty(pairs[i], pairs[i + 1]);
        return o;
    }

    @Test public void anAddressMatchesByExactTextUnlessARegexIsAskedFor() throws Exception {
        String url = "http://oa.example.corp/OA/list?page=3";
        assertTrue(BrowserWait.urlMatches(url, "OA/list", null));
        assertFalse("区分大小写", BrowserWait.urlMatches(url, "oa/list", null));
        assertFalse(BrowserWait.urlMatches(url, "detail", null));
        assertTrue("正则按「找得到」算命中", BrowserWait.urlMatches(url, "page=[0-9]+", BrowserWait.urlPattern("page=[0-9]+", true)));
        assertFalse("带了 ^ 就得从头比", BrowserWait.urlMatches(url, "^list", BrowserWait.urlPattern("^list", true)));
        assertTrue(BrowserWait.urlMatches(url, "list", BrowserWait.urlPattern("^http://oa\\.example\\.corp/OA/list\\?page=3$", true)));
    }

    @Test public void aBadAddressPatternIsRefusedWithAReason() throws Exception {
        try { BrowserWait.urlPattern(" ", false); fail("空的 value 应该拒绝"); } catch (IOException e) { assertTrue(e.getMessage(), e.getMessage().contains("wait_url 需要 value")); }
        try { BrowserWait.urlPattern("[", true); fail("不合法的正则应该拒绝"); } catch (IOException e) { assertTrue(e.getMessage(), e.getMessage().contains("正则不合法")); }
        StringBuilder tooLong = new StringBuilder();
        for (int i = 0; i < BrowserWait.MAX_REGEX + 1; i++) tooLong.append('a');
        try { BrowserWait.urlPattern(tooLong.toString(), true); fail("太长的正则应该拒绝"); } catch (IOException e) { assertTrue(e.getMessage(), e.getMessage().contains("太长")); }
        assertNull("不带 regex 时按文字包含，没有匹配器", BrowserWait.urlPattern("OA", false));
    }

    @Test public void stateIsEmptyValidatedAndExclusiveWithInteractive() throws Exception {
        assertEquals("", BrowserWait.state(args()));
        assertEquals("", BrowserWait.state(args("selector", "#a")));
        assertEquals("enabled", BrowserWait.state(args("state", " Enabled ")));
        assertEquals("gone", BrowserWait.state(args("state", "GONE")));
        try { BrowserWait.state(args("state", "hidden")); fail("不认识的 state 应该拒绝"); } catch (IOException e) { assertTrue(e.getMessage(), e.getMessage().contains("visible / enabled / gone")); }
        try { BrowserWait.state(args("state", "gone", "interactive", "false")); fail("和 interactive 一起给应该拒绝"); } catch (IOException e) { assertTrue(e.getMessage(), e.getMessage().contains("只能给一个")); }
    }

    @Test public void onlyNavigationErrorsCountAsStillNavigating() {
        assertTrue(BrowserWait.navigating("Execution context was destroyed"));
        assertTrue(BrowserWait.navigating("JS 异常: Cannot find default context"));
        assertTrue(BrowserWait.navigating("Cannot find context with specified id"));
        assertTrue(BrowserWait.navigating("Inspected target navigated or closed"));
        assertTrue(BrowserWait.navigating("No node with given id found"));
        assertFalse("页面脚本自己出错不是导航", BrowserWait.navigating("JS 异常: TypeError: x is undefined"));
        assertFalse("没连上不是导航", BrowserWait.navigating("浏览器未连接,请先执行 Browser 工具"));
        assertFalse(BrowserWait.navigating(null));
    }

    @Test public void theTextToWaitForIsEmbeddedAsJsonAndThePageOnlyReportsWhetherItWasFound() {
        String text = "提交\"成功'\n</script>\\路径";
        String body = BrowserWait.textBody(text);
        assertTrue(body, body.contains("found:bodyText.indexOf(" + new Gson().toJson(text) + ")>=0"));
        assertTrue(body, body.startsWith("var bodyText=d.body?String(d.body.innerText):'';"));
        assertTrue("在渲染出来的文字里找", body.contains("d.body.innerText"));
        assertTrue(body.contains("kind:'wait_text'") && body.contains("readyState:String(d.readyState)") && body.contains("pageVersion:info.pageVersion"));
    }

    @Test public void theGoneProbeCountsShownElementsWithoutLookingAtTheViewport() {
        assertTrue(BrowserWait.GONE_BODY.contains("kind:'wait_gone'"));
        assertTrue(BrowserWait.GONE_BODY.contains("if(shown(nodes[i]))left++"));
        assertTrue("不占位置 / display:none / visibility:hidden / 透明算消失", BrowserWait.GONE_BODY.contains(
                "if(!x||!x.isConnected||!x.getClientRects().length)return false;") && BrowserWait.GONE_BODY.contains(
                "if(s.display==='none'||s.visibility==='hidden'||s.visibility==='collapse'||Number(s.opacity)===0)return false;"));
        assertFalse("滚出视口不算消失", BrowserWait.GONE_BODY.contains("innerWidth") || BrowserWait.GONE_BODY.contains("innerHeight"));
        assertTrue(BrowserWait.URL_BODY.contains("kind:'wait_url'") && BrowserWait.URL_BODY.contains("url:info.url"));
        assertFalse("探测结果不带页面文字", BrowserWait.URL_BODY.contains("innerText") || BrowserWait.GONE_BODY.contains("innerText"));
    }
}
