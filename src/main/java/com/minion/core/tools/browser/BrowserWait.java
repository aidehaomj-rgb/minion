package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * 等待类动作里不碰浏览器的部分（内网浏览器方案 BR6，2026-12-15）：参数检查、地址匹配、页面脚本里「这一轮看到了什么」的那一段。
 * 轮询、超时和登录控件暂停在 {@link BrowserReliability#waitAction}。
 *
 * <p>三种探测脚本各带回一个 {@code kind}（wait_url / wait_text / wait_gone）、地址、标题、页面版本，不带页面文字：
 * 结果、日志和 trace 里只留这些摘要。</p>
 */
final class BrowserWait {
    private BrowserWait() { }

    static final String KIND_URL = "wait_url", KIND_TEXT = "wait_text", KIND_GONE = "wait_gone";
    /** 正则是模型给的串：限长，不拿它去压 JVM */
    static final int MAX_REGEX = 300;

    /** wait / wait_selector 的 state：没给是空串（走原来的行为）；给了只能是 visible / enabled / gone，而且不能再带 interactive */
    static String state(JsonObject args) throws IOException {
        String state = BrowserReliability.text(args, "state").trim().toLowerCase(Locale.ROOT);
        if (state.isEmpty()) return "";
        if (args.has("interactive") && !args.get("interactive").isJsonNull()) throw new IOException("state 和 interactive 只能给一个");
        if (!"visible".equals(state) && !"enabled".equals(state) && !"gone".equals(state))
            throw new IOException("不认识的 state: " + state + "（只能是 visible / enabled / gone）");
        return state;
    }

    /** wait_url 的匹配器：不带 regex 是「地址里包含这段文字」（区分大小写），回 null；regex=true 是正则，按「找得到」算命中（要整串相等自己写 ^ 和 $） */
    static Pattern urlPattern(String value, boolean regex) throws IOException {
        if (value.trim().isEmpty()) throw new IOException("wait_url 需要 value：地址里要包含的文字（regex=true 时是正则）");
        if (!regex) return null;
        if (value.length() > MAX_REGEX) throw new IOException("wait_url 的正则太长（最多 " + MAX_REGEX + " 个字符）");
        try { return Pattern.compile(value); }
        catch (PatternSyntaxException bad) { throw new IOException("wait_url 的正则不合法: " + bad.getDescription()); }
    }

    static boolean urlMatches(String url, String value, Pattern regex) {
        if (regex == null) return url.contains(value);
        return regex.matcher(url).find();
    }

    /** 导航中途的报错（文档换了、执行上下文没了、旧的节点对象找不到了）：不是失败，下一轮再看 */
    static boolean navigating(String message) {
        if (message == null) return false;
        return message.contains("Execution context was destroyed") || message.contains("Cannot find context")
                || message.contains("Cannot find default context") || message.contains("Inspected target navigated or closed")
                || message.contains("No node with given id") || message.contains("Could not find node");
    }

    private static final String SUMMARY = "url:info.url,title:info.title,pageVersion:info.pageVersion,authRequired:info.authRequired,readyState:String(d.readyState)";

    /** wait_url 每一轮带回来的：地址、标题、页面版本、有没有登录控件、文档状态 */
    static final String URL_BODY = "return {kind:'" + KIND_URL + "'," + SUMMARY + "};";

    /** wait_text：在这一份文档渲染出来的文字里找（看不见的文字不算出现）。要等的文字按 JSON 写进脚本，只回「找到没」 */
    static String textBody(String text) {
        return "var bodyText=d.body?String(d.body.innerText):'';"
                + "if(d.body&&typeof deepShadowText==='function'){var st=deepShadowText(d.body);if(st)bodyText+='\\n'+st;}"
                + "return {kind:'" + KIND_TEXT + "',found:bodyText.indexOf(" + BrowserReliability.js(text) + ")>=0," + SUMMARY + "};";
    }

    /**
     * wait_gone：按 selector 查到的元素里，还看得见的还有几个。看得见 = 在文档里、占位置、不是 display:none / visibility:hidden / 透明
     * （和探针的 visible 同一口径，只是不看它在不在视口里：滚出视口不算消失）。nodes 是探测脚本主体里按 selector 查到的那一组。
     */
    static final String GONE_BODY = "function shown(x){if(!x||!x.isConnected||!x.getClientRects().length)return false;"
            + "var w=x.ownerDocument.defaultView;for(var n=x;n&&n.nodeType===1;n=deepParent(n)){var s=w.getComputedStyle(n);"
            + "if(s.display==='none'||s.visibility==='hidden'||s.visibility==='collapse'||Number(s.opacity)===0)return false;}return true;}"
            + "var left=0;for(var i=0;i<nodes.length;i++)if(shown(nodes[i]))left++;"
            + "return {kind:'" + KIND_GONE + "',matches:nodes.length,shown:left," + SUMMARY + "};";
}
