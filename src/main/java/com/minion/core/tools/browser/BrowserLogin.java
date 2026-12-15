package com.minion.core.tools.browser;

import com.google.gson.JsonObject;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 登录态的通用判定（内网浏览器方案 BR9，2026-12-15）。没有站点档案之前只按两条通用规则：地址看着像登录页，或者页面上有可见的登录 / 验证码控件
 * （后者是 {@link BrowserReliability#core} 探测脚本里的 {@code authRequired}）。纯逻辑，不碰浏览器。
 *
 * <p>「像登录页」的地址：路径里有一段是 login / logon / signin / sign-in / sso / cas（后面可以跟数字或扩展名，如 login.html、login2.do、sso、cas/login），
 * 或者主机名的第一段是 sso / cas / passport / idp / login / logon / signin（如 sso.corp）。故意收得紧：login-log、loginlog、castle、case 这类不算，
 * 免得业务页面被当成登录页、所有动作都停掉。站点自己的规则（站点档案的 login.urlPatterns / successHints）在 P3。</p>
 */
final class BrowserLogin {
    private BrowserLogin() { }

    /** 路径里的一段：关键字，后面可选数字（login2）或扩展名（login.html、login.do） */
    static final Pattern PATH_SEGMENT = Pattern.compile("^(login|logon|sign[-_]?in|sso|cas)([0-9]+|[.][a-z0-9]{1,6})?$");
    /** 主机名的第一段：关键字，后面可选数字 */
    static final Pattern HOST_LABEL = Pattern.compile("^(sso|cas|passport|idp|login|logon|signin)([0-9]+)?$");

    /** 这个地址看着像不像登录页；像的话说为什么（给模型和用户看的那一句），不像返回 null。不是 http / https、或者取不出主机名也返回 null */
    static String loginPageReason(String url) {
        if (url == null) return null;
        Matcher address = ADDRESS.matcher(url.trim());
        if (!address.find()) return null;
        String authority = address.group(1), path = address.group(2);
        String host = authority.substring(authority.lastIndexOf('@') + 1);   // 去掉 userinfo
        int colon = host.indexOf(':');
        if (colon >= 0) host = host.substring(0, colon);                     // 去掉端口（IPv6 取不出主机名，不参与这条规则）
        int dot = host.indexOf('.');
        if (dot > 0) {
            Matcher label = HOST_LABEL.matcher(host.toLowerCase(Locale.ROOT).substring(0, dot));
            if (label.matches()) return "主机名以 " + label.group(1) + " 开头";
        }
        for (String piece : path.split("/")) {
            String segment = piece.toLowerCase(Locale.ROOT);
            if (segment.isEmpty()) continue;
            Matcher m = PATH_SEGMENT.matcher(segment);
            if (m.matches()) return "路径里有一段是 " + m.group(1);
        }
        return null;
    }

    /**
     * 是不是没登录。{@code scene} 是一次页面探测（{@link BrowserReliability#core} 的 info：{@code authRequired} / {@code url}），探不到时可以是 null
     * （那就只按地址判）；看着是登录了返回 null，否则是原因。{@code url} 为空时用探测结果里的地址
     */
    static String problem(String url, JsonObject scene) {
        String probed = scene == null ? "" : BrowserReliability.text(scene, "url");
        String where = url == null || url.trim().isEmpty() ? probed : url.trim();
        String loginPage = loginPageReason(where);
        boolean loginControls = scene != null && BrowserReliability.bool(scene, "authRequired");
        if (loginPage == null && !loginControls) return null;
        if (loginPage == null) return "页面有可见的登录 / 验证码控件";
        return "当前在登录页（" + loginPage + "）" + (loginControls ? "，页面有可见的登录 / 验证码控件" : "");
    }

    /**
     * 动作之后页面落到了登录页上（点了一下，被服务器带到 SSO / 登录页）：回执等不到也不用再等到超时，直接说清是跳到了登录页。
     * {@code after} 是动作后的一次页面探测（带 {@code url}）；落到了返回那一句话，没落到返回 null。只看地址——
     * 没有密码框的 SSO 页靠探针里的 {@code authRequired} 认不出来，结果照样按「不确定」处理，不在这里判动作做没做成
     */
    static String landedOnLoginPage(JsonObject after) {
        String reason = loginPageReason(BrowserReliability.text(after, "url"));
        return reason == null ? null : "动作后页面跳到了登录页（" + reason + "），需要登录";
    }

    /** http / https 地址的主机部分和路径部分（不严格解析：地址里带空格、中文也能认出主机和路径） */
    private static final Pattern ADDRESS = Pattern.compile("^(?i)https?://([^/?#]*)([^?#]*)");
}
