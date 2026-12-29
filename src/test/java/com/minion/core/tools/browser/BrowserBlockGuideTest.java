package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 阻断分类（规格 35 的 A2）：每一类都要有证据才下结论，普通超时、找不到元素一律 unknown；
 * 人工验证 / 频控 / 权限 / 登录都不允许自动重试。真实 Chrome 上从生产错误入口进的那一路见 {@link BrowserActionBlockGuideRealTest}。
 */
public class BrowserBlockGuideTest {
    private static JsonObject scene(String url, String title, String text, boolean authRequired) {
        JsonObject out = new JsonObject();
        out.addProperty("url", url); out.addProperty("title", title); out.addProperty("text", text);
        out.addProperty("authRequired", authRequired);
        return out;
    }

    private static String code(String url, JsonObject scene, String error) {
        return BrowserBlockGuide.classify(url, scene, error).code;
    }

    @Test public void humanChecksAreRecognisedAndNeverRetriedAutomatically() {
        BlockGuidance slider = BrowserBlockGuide.classify("http://oa.corp/app", scene("http://oa.corp/app", "安全验证", "请拖动滑块完成验证", false), null);
        assertEquals(BrowserBlockGuide.CAPTCHA, slider.code);
        assertFalse(slider.automaticRetryAllowed);
        assertTrue(slider.nextAction.contains("保留当前页") && slider.nextAction.contains("resume") && slider.nextAction.contains("不要自动重试"));

        assertEquals(BrowserBlockGuide.CAPTCHA, code("", scene("http://oa.corp/app", "", "请输入验证码", false), null));
        assertEquals(BrowserBlockGuide.CAPTCHA, code("", null, "请完成 captcha 后继续"));
        assertEquals("登录页上的验证码输入框归登录，不另算一类", BrowserBlockGuide.LOGIN_REQUIRED,
                code("http://oa.corp/login", scene("http://oa.corp/login", "登录", "账号 密码 验证码", true), null));
        assertEquals("带滑块的登录页按人工验证算", BrowserBlockGuide.CAPTCHA,
                code("http://oa.corp/login", scene("http://oa.corp/login", "登录", "账号 密码 滑块验证", true), null));
    }

    @Test public void rateLimitingComesFromThePageOrTheErrorAndStopsRetries() {
        BlockGuidance limited = BrowserBlockGuide.classify("http://oa.corp/list", scene("http://oa.corp/list", "提示", "访问过于频繁，请稍后再试", false), "等待 #next 超时");
        assertEquals(BrowserBlockGuide.RATE_LIMITED, limited.code);
        assertFalse(limited.automaticRetryAllowed);
        assertEquals(BrowserBlockGuide.RATE_LIMITED, code("", null, "导航失败：HTTP 429 Too Many Requests"));
        assertEquals(BrowserBlockGuide.RATE_LIMITED, code("", scene("http://oa.corp/x", "", "You have exceeded the rate limit", false), null));
    }

    @Test public void permissionDeniedPointsAtTheSiteListOrTheAccountInsteadOfAWayAround() {
        BlockGuidance denied = BrowserBlockGuide.classify("http://oa.corp/admin", scene("http://oa.corp/admin", "403", "Forbidden: 您没有权限访问该页面", false), null);
        assertEquals(BrowserBlockGuide.PERMISSION_DENIED, denied.code);
        assertFalse(denied.automaticRetryAllowed);
        assertTrue(denied.nextAction.contains("站点清单") && denied.nextAction.contains("不要换路径绕过"));
        assertEquals(BrowserBlockGuide.PERMISSION_DENIED, code("", null, "HTTP 403 Forbidden"));
    }

    @Test public void anUnreachableSiteIsNotMistakenForAntiAutomation() {
        assertEquals(BrowserBlockGuide.SITE_UNAVAILABLE, code("", scene("http://oa.corp/", "503", "Service Unavailable 系统维护中", false), null));
        assertEquals(BrowserBlockGuide.SITE_UNAVAILABLE, code("", null, "net::ERR_NAME_NOT_RESOLVED"));
        assertEquals(BrowserBlockGuide.SITE_UNAVAILABLE, code("", null, "502 Bad Gateway"));
        BlockGuidance down = BrowserBlockGuide.classify("", null, "net::ERR_CONNECTION_REFUSED");
        assertTrue("站点恢复后可以接着做，不算反自动化", down.automaticRetryAllowed);
    }

    @Test public void loginIsTheExistingLoginDetectionPlusWhatTheErrorSays() {
        assertEquals(BrowserBlockGuide.LOGIN_REQUIRED, code("https://sso.corp/auth", null, null));
        assertEquals(BrowserBlockGuide.LOGIN_REQUIRED, code("http://oa.corp/app", scene("http://oa.corp/app", "", "", true), null));
        assertEquals(BrowserBlockGuide.LOGIN_REQUIRED, code("", null, "动作后登录失效/验证码"));
        assertEquals(BrowserBlockGuide.LOGIN_REQUIRED, code("", null, "检测到可见登录/验证码控件，需要人工接管"));
        BlockGuidance login = BrowserBlockGuide.classify("http://oa.corp/login", null, null);
        assertFalse(login.automaticRetryAllowed);
        assertTrue(login.nextAction.contains("人工登录") && login.nextAction.contains("resume"));
    }

    @Test public void ordinaryFailuresStayUnknownAndKeepTheOldError() {
        assertEquals(BrowserBlockGuide.UNKNOWN, code("http://oa.corp/list", scene("http://oa.corp/list", "列表", "共 200 条", false), "等待元素 #next 超时"));
        assertEquals(BrowserBlockGuide.UNKNOWN, code("", null, "元素未找到"));
        assertEquals(BrowserBlockGuide.UNKNOWN, code("", null, "net::ERR_TIMED_OUT"));
        assertEquals(BrowserBlockGuide.UNKNOWN, code("", null, "该标签页正忙，本次未执行；稍后重试"));
        assertEquals(BrowserBlockGuide.UNKNOWN, code(null, null, null));
        BlockGuidance unknown = BrowserBlockGuide.classify("", null, "x");
        assertTrue(unknown.automaticRetryAllowed);
    }

    @Test public void aNormalPageThatOnlyMentionsBlockingIsNotABlockedPage() {
        StringBuilder document = new StringBuilder();
        for (int i = 0; i < 200; i++) document.append("这是一段普通的说明文字，讲的是接口限流和验证码该怎么设计。");
        String longPage = document.toString() + " 访问过于频繁";
        assertEquals("长页面的正文里提到频控 / 验证码，不说明这一步被拦了", BrowserBlockGuide.UNKNOWN,
                code("http://oa.corp/doc", scene("http://oa.corp/doc", "接口设计说明", longPage, false), "等待元素 #next 超时"));
        assertEquals("报错文字里说的仍然算", BrowserBlockGuide.RATE_LIMITED,
                code("http://oa.corp/doc", scene("http://oa.corp/doc", "接口设计说明", longPage, false), "访问过于频繁"));
        assertEquals("标题里的字总是算", BrowserBlockGuide.RATE_LIMITED,
                code("", scene("http://oa.corp/", "请求过于频繁", longPage, false), null));
    }

    @Test public void theGuidanceLineAndJsonCarryTheCode() {
        BlockGuidance g = BrowserBlockGuide.classify("", scene("http://oa.corp/a", "", "请求过于频繁", false), null);
        assertTrue(g.line().startsWith(BrowserBlockGuide.MARK + BrowserBlockGuide.RATE_LIMITED + "】"));
        assertTrue(g.line().contains("automaticRetryAllowed=false"));
        JsonObject json = g.toJson();
        assertEquals(BrowserBlockGuide.RATE_LIMITED, json.get("code").getAsString());
        assertFalse(json.get("automaticRetryAllowed").getAsBoolean());
        assertEquals(4, json.entrySet().size());
    }

    @Test public void thePageProbeIsPlainEs5AndReadOnly() {
        String script = BrowserBlockGuide.sceneScript();
        assertTrue(script.startsWith("(function(){"));
        for (String modern : new String[]{"let ", "const ", "=>", "`", ".includes(", "async "})
            assertFalse(modern, script.contains(modern));
        for (String write : new String[]{"scrollTop", ".click(", "dispatchEvent", "remove(", "innerHTML =", "fetch("})
            assertFalse(write, script.contains(write));
    }
}
