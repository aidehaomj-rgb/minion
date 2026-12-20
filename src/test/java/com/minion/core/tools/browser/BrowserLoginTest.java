package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import org.junit.Test;

import static org.junit.Assert.*;

/** 登录页地址规则和「是不是没登录」的判定（内网浏览器方案 BR9）：纯函数，不要浏览器 */
public class BrowserLoginTest {
    private static JsonObject scene(String url, boolean authRequired) {
        JsonObject o = new JsonObject();
        o.addProperty("url", url);
        o.addProperty("authRequired", authRequired);
        return o;
    }

    @Test public void loginLikePathsAreRecognised() {
        String[][] yes = {{"http://oa.corp/login", "login"}, {"http://oa.corp/Login.html", "login"}, {"http://oa.corp/user/login.do", "login"},
                {"http://oa.corp/login2", "login"}, {"http://oa.corp/sso/login?service=http://oa/", "sso"}, {"https://oa.corp/cas", "cas"},
                {"https://oa.corp/cas/", "cas"}, {"http://oa.corp/SIGN-IN", "sign-in"}, {"http://oa.corp/signin.aspx", "signin"},
                {"http://oa.corp/logon", "logon"}, {"http://oa.corp:8080/sso/authorize?x=1#y", "sso"},
                {"http://oa.corp/login.jspx?back=http://oa/我的页面", "login"}};
        for (String[] c : yes) {
            String reason = BrowserLogin.loginPageReason(c[0]);
            assertTrue(c[0], reason != null && reason.contains(c[1]));
        }
        assertEquals("路径里有一段是 login", BrowserLogin.loginPageReason("http://oa.corp/login.html"));
    }

    @Test public void businessPagesThatMerelyContainTheWordsAreNotLoginPages() {
        for (String url : new String[]{"http://oa.corp/login-log", "http://oa.corp/loginlog/list", "http://oa.corp/castle", "http://oa.corp/case/detail",
                "http://oa.corp/ssort", "http://oa.corp/workflow/login-log.html", "http://oa.corp/login-help", "http://oa.corp/api/sso-bind",
                "http://oa.corp/app?redirect=/login", "http://oa.corp/", "http://oa.corp"})
            assertNull(url, BrowserLogin.loginPageReason(url));
    }

    @Test public void ssoStyleHostsAreLoginSitesEvenWithoutALoginPath() {
        assertEquals("主机名以 sso 开头", BrowserLogin.loginPageReason("https://sso.corp/"));
        assertEquals("主机名以 cas 开头", BrowserLogin.loginPageReason("http://cas.example.cn:8443/anything"));
        assertTrue(BrowserLogin.loginPageReason("http://passport.corp").contains("passport"));
        assertTrue("后面跟数字也算", BrowserLogin.loginPageReason("http://idp2.corp/x").contains("idp"));
        assertNull("业务主机名里带着这几个字母不算", BrowserLogin.loginPageReason("http://oa-sso.corp/"));
        assertNull(BrowserLogin.loginPageReason("http://mycas.corp/"));
        assertNull("只有一个词的主机名不参与这条规则", BrowserLogin.loginPageReason("http://sso/"));
    }

    @Test public void onlyHttpAddressesCount() {
        assertNull(BrowserLogin.loginPageReason(null));
        assertNull(BrowserLogin.loginPageReason(""));
        assertNull(BrowserLogin.loginPageReason("about:blank"));
        assertNull(BrowserLogin.loginPageReason("chrome://login/"));
        assertNull(BrowserLogin.loginPageReason("file:///C:/login.html"));
        assertNull(BrowserLogin.loginPageReason("login"));
    }

    @Test public void problemJoinsTheAddressAndTheVisibleLoginControls() {
        assertNull("普通页面、没有登录控件", BrowserLogin.problem("http://oa.corp/app", scene("http://oa.corp/app", false)));
        assertEquals("页面有可见的登录 / 验证码控件", BrowserLogin.problem("http://oa.corp/app", scene("http://oa.corp/app", true)));
        assertEquals("当前在登录页（路径里有一段是 login）", BrowserLogin.problem("http://oa.corp/login", scene("http://oa.corp/login", false)));
        assertEquals("当前在登录页（路径里有一段是 login），页面有可见的登录 / 验证码控件",
                BrowserLogin.problem("", scene("http://oa.corp/login", true)));
        assertEquals("地址空着就用探测结果里的地址", "页面有可见的登录 / 验证码控件", BrowserLogin.problem("", scene("http://oa.corp/app", true)));
        assertNull("探不到页面：只按地址判", BrowserLogin.problem("http://oa.corp/app", null));
        assertEquals("当前在登录页（路径里有一段是 login）", BrowserLogin.problem("http://oa.corp/login", null));
    }

    /** 动作之后落到登录页：只凭探测结果里的地址说一句（SSO 页没有密码框，authRequired 认不出来）；没落到是 null */
    @Test public void landingOnALoginPageAfterAnActionIsReportedByTheAddressAlone() {
        assertEquals("动作后页面跳到了登录页（路径里有一段是 sso），需要登录", BrowserLogin.landedOnLoginPage(scene("http://oa.corp/sso.html", false)));
        assertEquals("动作后页面跳到了登录页（主机名以 cas 开头），需要登录", BrowserLogin.landedOnLoginPage(scene("https://cas.corp/auth?service=oa", false)));
        assertNull("业务页", BrowserLogin.landedOnLoginPage(scene("http://oa.corp/login-log.html", false)));
        assertNull("探测结果里没有地址", BrowserLogin.landedOnLoginPage(new JsonObject()));
    }

    /** 工具说明里讲清了 ensure_login、登录由人来、登录后 resume（模型只看得到说明） */
    @Test public void theToolDescriptionExplainsEnsureLoginAndResumingAfterTheHumanLogsIn() {
        BrowserActionTool tool = new BrowserActionTool((BrowserSession) null);
        assertTrue("常驻说明保留登录入口", tool.description().contains("ensure_login") && tool.description().contains("登录/验证码由人处理"));
        String description = BrowserActionTool.helpText("login");
        assertTrue(description, description.contains("ensure_login") && description.contains("selector=登录成功后才有的唯一可见元素"));
        assertTrue(description, description.contains("resumeToken") && description.contains("不要替用户填账号密码") && description.contains("不要处理验证码"));
    }
}
