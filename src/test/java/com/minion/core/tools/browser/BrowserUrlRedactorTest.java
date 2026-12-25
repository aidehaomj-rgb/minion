package com.minion.core.tools.browser;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * 地址里敏感参数值的脱敏（浏览器对标 P1-4）：只换查询串里敏感参数的值，主机、路径、不敏感的参数、# 后面的片段原样保留；
 * 参数名按编码解码后认（{@code %73essionid}）；不是地址、没有查询串、编码是坏的都安全处理，不抛异常。不要 Chrome。
 */
public class BrowserUrlRedactorTest {
    private static String redacted(String url) { return BrowserUrlRedactor.redact(url); }

    @Test public void sensitiveValuesAreReplacedAndEverythingElseStays() {
        assertEquals("https://oa.corp:8443/report/view?token=[REDACTED]&view=sql&password=[REDACTED]",
                redacted("https://oa.corp:8443/report/view?token=abc&view=sql&password=x"));
        assertEquals("http://oa.corp/flow?id=7&name=%E5%BC%A0%E4%B8%89", redacted("http://oa.corp/flow?id=7&name=%E5%BC%A0%E4%B8%89"));
        assertEquals("http://oa.corp/oauth#access_token=abc.def&x=1", redacted("http://oa.corp/oauth#access_token=abc.def&x=1"));   // 只管查询串
        assertEquals("http://oa.corp/flow/list", redacted("http://oa.corp/flow/list"));
        assertEquals("http://oa.corp", redacted("http://oa.corp"));
        assertEquals("http://oa.corp/flow?", redacted("http://oa.corp/flow?"));
        assertEquals("http://oa.corp/cas?locale=zh_CN", redacted("http://oa.corp/cas?locale=zh_CN"));
    }

    @Test public void everyNameOnTheSensitiveListIsRecognized() {
        for (String name : new String[]{"access_token", "id_token", "refresh_token", "client_secret", "api_key", "apikey", "token",
                "password", "passwd", "pwd", "sessionid", "jsessionid", "csrf_token", "cas_token", "ticket"}) {
            assertTrue("参数名 " + name, BrowserUrlRedactor.isSensitiveName(name));
            assertEquals("参数名 " + name, "http://h/p?" + name + "=[REDACTED]&view=sql", redacted("http://h/p?" + name + "=s3cret&view=sql"));
        }
        for (String name : new String[]{"view", "id", "page", "pageNo", "tokenize", "secretary", "password_policy", "tickets", "coding", "keyword"}) {
            assertFalse("不是敏感参数名 " + name, BrowserUrlRedactor.isSensitiveName(name));
        }
        assertEquals("http://h/p?coding=utf8&keyword=abc", redacted("http://h/p?coding=utf8&keyword=abc"));
    }

    @Test public void namesEndingInASensitiveWordCountTooRegardlessOfSeparatorsAndCase() {
        for (String name : new String[]{"X-Auth-Token", "user_password", "myapikey", "auth_token", "x-api-key", "cas_ticket", "app_session_id",
                "X-SECRET", "loginPwd", "Token", "PASSWORD", "SessionId", "token[]", "ACCESS_TOKEN"}) {
            assertTrue("参数名 " + name, BrowserUrlRedactor.isSensitiveName(name));
            assertEquals("参数名 " + name, "http://h/p?" + name + "=[REDACTED]&view=sql", redacted("http://h/p?" + name + "=s3cret&view=sql"));
        }
    }

    @Test public void percentEncodedNamesAreRecognizedButLeftWrittenTheWayTheyWere() {
        assertEquals("https://sso.corp:8443/cas?%73essionid=[REDACTED]&locale=zh_CN", redacted("https://sso.corp:8443/cas?%73essionid=AAAA&locale=zh_CN"));
        assertEquals("http://h/p?to%6ben=[REDACTED]&view=sql", redacted("http://h/p?to%6ben=abc&view=sql"));
        assertEquals("http://h/p?%74OKEN=[REDACTED]", redacted("http://h/p?%74OKEN=abc"));
        assertEquals("http://h/p?access%5Ftoken=[REDACTED]&x=1", redacted("http://h/p?access%5Ftoken=abc&x=1"));
        assertEquals("编码过的普通参数名不动", "http://h/p?%76iew=sql", redacted("http://h/p?%76iew=sql"));
    }

    @Test public void multipleParametersSeparatorsAndASecondQuestionMarkAreHandled() {
        assertEquals("http://h/p?a=1;b=2;token=[REDACTED];c=3", redacted("http://h/p?a=1;b=2;token=abc;c=3"));
        assertEquals("http://h/p?token=[REDACTED]&a=1&&b=2&", redacted("http://h/p?token=abc&a=1&&b=2&"));
        assertEquals("值里还带着一条查询串（第二个问号）：整段值不记", "http://h/p?next=[REDACTED]", redacted("http://h/p?next=/home?token=abc"));
        assertEquals("回跳地址里嵌着敏感参数", "http://h/p?redirect=[REDACTED]&view=sql", redacted("http://h/p?redirect=http://x/cb?ticket=ST-1&view=sql"));
        assertEquals("回跳地址里没有敏感参数：原样保留", "http://h/p?service=http%3A%2F%2Foa.corp%2F", redacted("http://h/p?service=http%3A%2F%2Foa.corp%2F"));
        assertEquals("http://h/p?back=/oa/list?id=7", redacted("http://h/p?back=/oa/list?id=7"));
    }

    @Test public void valuesWithoutContentAndValuesAlreadyRedactedAreLeftAlone() {
        assertEquals("http://h/p?token", redacted("http://h/p?token"));
        assertEquals("http://h/p?token=", redacted("http://h/p?token="));
        assertEquals("没有名字的那一项不动", "http://h/p?=abc&token", redacted("http://h/p?=abc&token"));
        assertEquals("http://h/p?token=[REDACTED]&view=sql", redacted("http://h/p?token=[REDACTED]&view=sql"));
        assertEquals("http://h/p?token=%5BREDACTED%5D", redacted("http://h/p?token=%5BREDACTED%5D"));
    }

    @Test public void chineseValuesAndMalformedPercentEncodingAreSafe() {
        assertEquals("http://oa.corp/流程/list?name=张三&view=sql&token=[REDACTED]",
                redacted("http://oa.corp/流程/list?name=张三&view=sql&token=abc"));
        String malformed = "http://oa.corp/p?bad=%E4%BD&to%zzken=abc&view=sql";
        assertEquals("编码是坏的：认不出的参数名原样留着，不抛异常", malformed, redacted(malformed));
        assertEquals("http://oa.corp/p?token=[REDACTED]", redacted("http://oa.corp/p?token=%E4%B8%AD%"));
        assertEquals("敏感的参数名后面跟着编码坏了的值：照样换掉", "http://oa.corp/p?%73essionid=[REDACTED]", redacted("http://oa.corp/p?%73essionid=%ZZ"));
        assertEquals("# 在 ? 前面：后面那段是片段，不算查询串", "http://h/p#/?token=abc", redacted("http://h/p#/?token=abc"));
    }

    @Test public void anythingThatIsNotAnHttpAddressIsReturnedAsIs() {
        for (String notAnAddress : new String[]{"", "not a url at", "chrome-extension://abc/popup.html?token=1", "file:///C:/tmp/x.html?token=1",
                "about:blank", "ws://127.0.0.1:9222/devtools/page/1?token=1", "HTTP://", "/relative/path?token=1"}) {
            assertEquals(notAnAddress, notAnAddress, redacted(notAnAddress));
        }
        assertNull(redacted(null));
        String untouched = "http://oa.corp/flow/list?id=7";
        assertSame("没有要换的原样返回（同一个对象）", untouched, redacted(untouched));
    }

    @Test public void textWithSeveralAddressesIsRedactedInPlaceAndOtherTextStays() {
        assertEquals("GET https://oa.corp/api?ticket=[REDACTED]&view=sql → 200, 12ms [requestId=100.1]\nPOST http://oa.corp/login → 500",
                BrowserUrlRedactor.redactInText("GET https://oa.corp/api?ticket=ST-9&view=sql → 200, 12ms [requestId=100.1]\nPOST http://oa.corp/login → 500"));
        assertEquals("见 https://oa.corp/p?token=[REDACTED]。", BrowserUrlRedactor.redactInText("见 https://oa.corp/p?token=abc。"));
        assertEquals("当前页面: 报表 | http://oa.corp/r?name=%E5%BC%A0&id=7", BrowserUrlRedactor.redactInText("当前页面: 报表 | http://oa.corp/r?name=%E5%BC%A0&id=7"));
        assertEquals("当前页面: 报表 | http://oa.corp/r#access_token=abc", BrowserUrlRedactor.redactInText("当前页面: 报表 | http://oa.corp/r#access_token=abc"));
        String none = "暂无 console 日志\nGET /api 200";
        assertSame("没有地址：原样返回", none, BrowserUrlRedactor.redactInText(none));
        assertNull(BrowserUrlRedactor.redactInText(null));
    }

    @Test public void adversarialInputNeverThrows() {
        String[] hostile = {
                "http://h/p?" + repeat("token=abc&", 2000),
                "http://h/p?" + repeat("%", 500) + "=" + repeat("x", 2000),
                "http://h/p?a=" + repeat("&", 3000),
                "http://h/?" + repeat("é", 500),
                "http://[::1]:8080/p?password=x", "http://h/p?token=" + repeat("[REDACTED]&", 300),
                "http://h/p#?" + repeat("token=x", 200)};
        for (String url : hostile) {
            String out = redacted(url);
            assertFalse(out, out.contains("token=abc") || out.contains("password=x"));
        }
        String text = repeat("GET http://h/p?token=abc。", 500);
        assertFalse(BrowserUrlRedactor.redactInText(text).contains("token=abc"));
    }

    private static String repeat(String part, int times) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < times; i++) out.append(part);
        return out.toString();
    }
}
