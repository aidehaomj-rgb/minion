package com.minion.core.tools.browser;

import com.google.gson.JsonObject;

import java.util.Locale;
import java.util.regex.Pattern;

/** 一次阻断分类的结论：是什么、下一步怎么办、能不能自动重试 */
final class BlockGuidance {
    final String code, summary, nextAction;
    /** false = 这一类必须由人处理，模型重发同一个动作没有意义（会话也已经停在那里等人） */
    final boolean automaticRetryAllowed;

    BlockGuidance(String code, String summary, String nextAction, boolean automaticRetryAllowed) {
        this.code = code; this.summary = summary; this.nextAction = nextAction;
        this.automaticRetryAllowed = automaticRetryAllowed;
    }

    JsonObject toJson() {
        JsonObject out = new JsonObject();
        out.addProperty("code", code); out.addProperty("summary", summary);
        out.addProperty("nextAction", nextAction); out.addProperty("automaticRetryAllowed", automaticRetryAllowed);
        return out;
    }

    /** 接在错误文字后面的一行 */
    String line() {
        return "【阻断分类 code=" + code + "】" + summary + "。" + nextAction + "。automaticRetryAllowed=" + automaticRetryAllowed + "。";
    }

    @Override public String toString() { return "BlockGuidance{" + code + "}"; }
}

/**
 * 反自动化 / 访问受阻页面的分类（规格 35 的 A2）。纯函数：只看传进来的地址、页面探测和错误文字，不碰浏览器、不发请求、不重试。
 *
 * <p>只认有证据的情况，证据不够一律 {@code unknown}（保留原来的错误，不下结论）：</p>
 * <ul>
 * <li>{@code captcha_or_human_check}：页面上有滑块 / 人机验证 / captcha 的字样（验证码三个字只在不是登录页时才算，登录页上的验证码输入框归登录）</li>
 * <li>{@code rate_limited}：页面或报错里写着访问 / 请求过于频繁、too many requests、被限流</li>
 * <li>{@code permission_denied}：拒绝访问、没有权限、403</li>
 * <li>{@code site_unavailable}：维护中、502 / 503 / 504、域名解析不了、连接被拒</li>
 * <li>{@code login_required}：地址像登录页、页面上有可见的登录控件（沿用 {@link BrowserLogin}），或者报错里说没登录</li>
 * </ul>
 * 普通的超时、元素找不到不归到以上任何一类。
 */
final class BrowserBlockGuide {
    private BrowserBlockGuide() { }

    static final String LOGIN_REQUIRED = "login_required", CAPTCHA = "captcha_or_human_check", RATE_LIMITED = "rate_limited",
            PERMISSION_DENIED = "permission_denied", SITE_UNAVAILABLE = "site_unavailable", UNKNOWN = "unknown";
    /** 结论行在错误文字里的记号：已经带过的不再加第二条 */
    static final String MARK = "【阻断分类 code=";
    /** 正文不超过这个字数才拿来当证据 */
    static final int SHORT_PAGE_CHARS = 2000;

    static final BlockGuidance UNKNOWN_GUIDANCE = new BlockGuidance(UNKNOWN, "没有认出是哪一类阻断", "按原错误信息处理", true);

    private static final Pattern CAPTCHA_WORDS = Pattern.compile("滑块|人机验证|安全验证|拖动验证|行为验证|机器人验证|图形验证|验证码|captcha|verify you are human|are you a robot|human verification|human check|security check",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern RATE = Pattern.compile("访问过于频繁|请求过于频繁|操作过于频繁|访问频繁|请求频繁|操作频繁|过于频繁|频繁[，, ]*请稍后|too many requests|rate limit|rate-limited|rate limited|throttl|被限流|限流|http(?:s)?[^ ]* 429",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern DENIED = Pattern.compile("拒绝访问|无权访问|没有权限|无权限|权限不足|未授权|禁止访问|不允许访问|access denied|forbidden|permission denied|not authorized|unauthori[sz]ed|http(?:s)?[^ ]* 403",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern UNAVAILABLE = Pattern.compile("服务暂不可用|服务不可用|暂时不可用|系统维护|维护中|bad gateway|service unavailable|gateway timeout|internal server error|http(?:s)?[^ ]* 50[234]|ERR_NAME_NOT_RESOLVED|ERR_CONNECTION_REFUSED|ERR_CONNECTION_CLOSED|ERR_ADDRESS_UNREACHABLE|ERR_SSL_PROTOCOL_ERROR",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern LOGIN = Pattern.compile("登录页|需要登录|请先登录|未登录|登录\\s*/\\s*验证码|登录失效|登录已过期|登录过期|登录超时|login required|not logged in|session expired|http(?:s)?[^ ]* 401",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    /** 只凭这几个字就认定是人工验证；「验证码」三个字要另看是不是登录页 */
    private static final Pattern CAPTCHA_STRONG = Pattern.compile("滑块|人机验证|安全验证|拖动验证|行为验证|机器人验证|图形验证|captcha|verify you are human|are you a robot|human verification|human check|security check",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    /**
     * 分类。{@code url} 是这个页签当前的地址（可以是空串，那就用探测结果里的）；{@code scene} 是一次页面探测
     * （{@link #sceneScript} 的结果，带 {@code url} / {@code title} / {@code text} / {@code authRequired}），拿不到时传 null；{@code error} 是错误文字。
     */
    static BlockGuidance classify(String url, JsonObject scene, String error) {
        String body = scene == null ? "" : BrowserReliability.text(scene, "text");
        // 正文只在页面很短时才算证据：拦截页都很短；正常页面的正文里提到「限流」「验证码」不说明这一步被拦了
        String page = scene == null ? "" : BrowserReliability.text(scene, "title") + "\n" + (body.length() <= SHORT_PAGE_CHARS ? body : "");
        String said = page + "\n" + (error == null ? "" : error);
        boolean loginContext = BrowserLogin.problem(url, scene) != null || (scene == null && LOGIN.matcher(error == null ? "" : error).find());
        if (CAPTCHA_STRONG.matcher(said).find() || (!loginContext && scene != null && CAPTCHA_WORDS.matcher(page).find()))
            return new BlockGuidance(CAPTCHA, "页面要求人工验证（滑块 / 验证码 / 人机验证）", "保留当前页，人工完成验证后从现有接管 / resume 继续；不要自动重试，不要换路径绕过", false);
        if (RATE.matcher(said).find())
            return new BlockGuidance(RATE_LIMITED, "站点限制了访问频率", "保留当前页，等待限制解除或放慢节奏后从现有接管 / resume 继续；不要自动重试", false);
        if (DENIED.matcher(said).find())
            return new BlockGuidance(PERMISSION_DENIED, "站点或账号不允许访问这里", "检查站点清单（site_list / site_get）或账号权限；不要换路径绕过", false);
        if (UNAVAILABLE.matcher(said).find())
            return new BlockGuidance(SITE_UNAVAILABLE, "站点暂时不可用（维护、网关错误或连不上）", "稍后用 status 确认站点恢复再继续；不要连续重试", true);
        if (loginContext || (scene != null && BrowserReliability.bool(scene, "authRequired")) || LOGIN.matcher(error == null ? "" : error).find())
            return new BlockGuidance(LOGIN_REQUIRED, "这一步需要先登录", "保留当前页，请人工登录后从现有接管 / resume 继续；不要猜测凭据或换地址绕过", false);
        return UNKNOWN_GUIDANCE;
    }

    /** 探测当前页面用的一段（纯 ES5）：地址、标题、正文前 4000 字、有没有可见的登录 / 验证码控件。只读，不改页面 */
    static String sceneScript() {
        return "(function(){var d=document,b=d&&d.body;"
                + "var pws=b?b.querySelectorAll('input[type=password]'):[];var auth=false;"
                + "for(var i=0;i<pws.length;i++){var s=window.getComputedStyle(pws[i]);"
                + "if(s&&s.display!=='none'&&s.visibility!=='hidden'&&pws[i].getClientRects().length>0){auth=true;break;}}"
                + "return {url:d?d.location.href:'',title:d?String(d.title||''):'',"
                + "text:b?String(b.innerText||b.textContent||'').replace(/\\s+/g,' ').slice(0,4000):'',authRequired:auth};})()";
    }
}
