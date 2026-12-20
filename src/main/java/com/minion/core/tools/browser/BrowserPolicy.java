package com.minion.core.tools.browser;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * 站点策略（内网浏览器方案 BR8，2026-12-15）：哪些站点可以操作（允许清单 / 拒绝清单，按「源」比较）、哪些动作算危险动作
 * （可见文字里含哪些字样、哪些 CSS 选择器）。tools.json 的 browser 段三个键：
 * <pre>
 *   allowedOrigins     "http://oa.corp, http://sso.corp:8080"（或 JSON 数组）；非空 = 只操作列出来的站点
 *   deniedOrigins      同上；列出来的站点一律不操作（和允许清单都列了的按拒绝）
 *   dangerousPatterns  "删除, 作废, css=button.danger"（或 JSON 数组）；命中的点击要模型带 userConfirmed=true 并经用户在确认卡上点头
 * </pre>
 * 三个都空（默认）= 没有任何限制，行为和以前一样。站点清单写错了不算「没配」：按全部拒绝处理，直到改对
 * （{@link #problem} 说明哪里错了）；危险动作清单写错了只挡点击（{@link #dangerProblem}），不影响站点放行。
 *
 * <p>纯逻辑，不碰浏览器；页面那一侧的探测脚本也放在这里（{@link #DANGER_ON_NODE} / {@link #dangerBody}），两条点击路径用同一段。</p>
 */
public final class BrowserPolicy {
    /** 一次判定：放不放行、按哪个源判的、不放行的原因（给模型和用户看的那句话） */
    public static final class Decision {
        public final boolean allowed;
        /** 判定时用的源（scheme://host[:port]）；地址解析不出来时为空 */
        public final String origin;
        public final String reason;
        Decision(boolean allowed, String origin, String reason) { this.allowed = allowed; this.origin = origin; this.reason = reason; }
    }

    private static final BrowserPolicy NONE = new BrowserPolicy(
            Collections.<String>emptyList(), Collections.<String>emptyList(), Collections.<String>emptyList(),
            Collections.<String>emptyList(), "", "");
    /** css= 开头的是选择器，其余是可见文字里要找的字样 */
    static final String CSS_PREFIX = "css=";

    private final List<String> allowed, denied, texts, selectors;
    /** 站点清单哪里写错了；没写错是空串 */
    private final String problem;
    /** 危险动作清单哪里写错了；没写错是空串 */
    private final String dangerProblem;

    private BrowserPolicy(List<String> allowed, List<String> denied, List<String> texts, List<String> selectors,
                          String problem, String dangerProblem) {
        this.allowed = allowed; this.denied = denied; this.texts = texts; this.selectors = selectors;
        this.problem = problem; this.dangerProblem = dangerProblem;
    }

    /** 什么都没限制的策略（默认） */
    public static BrowserPolicy none() { return NONE; }

    /** 按 tools.json 里三个键的原文解析。参数为 null 按空串处理 */
    public static BrowserPolicy parse(String allowedOrigins, String deniedOrigins, String dangerousPatterns) {
        String a = allowedOrigins == null ? "" : allowedOrigins, d = deniedOrigins == null ? "" : deniedOrigins,
                g = dangerousPatterns == null ? "" : dangerousPatterns;
        if (a.trim().isEmpty() && d.trim().isEmpty() && g.trim().isEmpty()) return NONE;
        List<String> badOrigins = new ArrayList<String>(), badDanger = new ArrayList<String>();
        List<String> allowedList = origins(split("allowedOrigins", a, badOrigins), "allowedOrigins", badOrigins);
        List<String> deniedList = origins(split("deniedOrigins", d, badOrigins), "deniedOrigins", badOrigins);
        List<String> texts = new ArrayList<String>(), selectors = new ArrayList<String>();
        for (String item : split("dangerousPatterns", g, badDanger)) {
            if (item.startsWith(CSS_PREFIX)) {
                String selector = item.substring(CSS_PREFIX.length()).trim();
                if (selector.isEmpty()) badDanger.add("browser.dangerousPatterns 里 css= 后面没有选择器");
                else selectors.add(selector);
            } else texts.add(item.toLowerCase(Locale.ROOT));
        }
        // 拒绝清单优先于允许清单：两边都列了的站点从允许清单里拿掉
        for (String deniedOrigin : deniedList) allowedList.remove(deniedOrigin);
        return new BrowserPolicy(Collections.unmodifiableList(allowedList), Collections.unmodifiableList(deniedList),
                Collections.unmodifiableList(texts), Collections.unmodifiableList(selectors),
                badOrigins.isEmpty() ? "" : join(badOrigins), badDanger.isEmpty() ? "" : join(badDanger));
    }

    /** 配了站点清单（包括写错的情况）：会话要按它把关 */
    public boolean restricted() { return !allowed.isEmpty() || !denied.isEmpty() || !problem.isEmpty(); }

    /** 配了危险动作（包括写错的情况：写错了也算，点击会被挡下来说明原因） */
    public boolean hasDanger() { return !texts.isEmpty() || !selectors.isEmpty() || !dangerProblem.isEmpty(); }

    /** 站点清单哪里写错了；没写错是空串 */
    public String problem() { return problem; }

    /** 危险动作清单哪里写错了；没写错是空串 */
    public String dangerProblem() { return dangerProblem; }

    public List<String> allowedOrigins() { return allowed; }
    public List<String> deniedOrigins() { return denied; }
    /** 可见文字里要找的字样（已经转成小写） */
    public List<String> dangerousTexts() { return texts; }
    public List<String> dangerousSelectors() { return selectors; }

    /**
     * 一个地址放不放行。没配清单 = 都放行。子 frame 不在这里管（会话按页签主框架的地址判）。
     * about:blank 是空白页，不算站点：附着模式下 minion 自己开的页签一开始就是它。
     */
    public Decision check(String url) {
        String raw = url == null ? "" : url.trim();
        if (!restricted()) return new Decision(true, "", "");
        // 空白页不算站点（附着模式下 minion 自己开的页签一开始就是它）：清单写错了也放行，status / 诊断才连得上、看得到哪里写错了
        URI uri = parse(raw);
        if (uri != null && "about".equals(lower(uri.getScheme())) && raw.startsWith("about:blank")) return new Decision(true, "", "");
        if (!problem.isEmpty()) return new Decision(false, "", "browser.allowedOrigins / deniedOrigins 配置有误，站点策略按全部拒绝处理：" + problem);
        if (uri == null) return new Decision(false, "", "站点策略拒绝：地址无法解析（" + brief(raw) + "）");
        String scheme = lower(uri.getScheme());
        if ("about".equals(scheme) && raw.startsWith("about:blank")) return new Decision(true, "", "");
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            // 只配了拒绝清单：清单里写不了别的协议（只认 http / https 的源），其余照旧不限制。允许清单非空才算「只放行清单里的」
            if (allowed.isEmpty()) return new Decision(true, "", "");
            return new Decision(false, "", "站点策略拒绝：只允许 http / https 页面（当前是 " + brief(raw) + "）");
        }
        String origin = originOf(uri);
        if (origin.isEmpty()) return new Decision(false, "", "站点策略拒绝：地址里没有主机名（" + brief(raw) + "）");
        if (denied.contains(origin)) return new Decision(false, origin, "站点策略拒绝：当前站点 " + origin + " 在 browser.deniedOrigins 里");
        if (!allowed.isEmpty() && !allowed.contains(origin))
            return new Decision(false, origin, "站点策略拒绝：当前站点 " + origin + " 不在 browser.allowedOrigins 里（允许的是 " + join(allowed) + "）");
        return new Decision(true, origin, "");
    }

    /** 地址的源（scheme://host[:port]，主机小写，默认端口不写）；不是 http / https 或者解析不出来 = 空串 */
    public String origin(String url) {
        URI uri = parse(url == null ? "" : url.trim());
        if (uri == null) return "";
        String scheme = lower(uri.getScheme());
        return "http".equals(scheme) || "https".equals(scheme) ? originOf(uri) : "";
    }

    /** 同上，不依赖某一份策略（站点档案按源匹配时用——内网浏览器方案 BR15） */
    public static String originOf(String url) { return NONE.origin(url); }

    /**
     * 在这份策略的危险动作之外再多认几个可见文字里的字样（内网浏览器方案 BR15：当前页面所属站点的 denyClickText）。
     * 返回一份新的策略，站点清单和原来那几项原样带着；多出来的字样转小写、去重。null / 空表 = 原样的一份拷贝
     */
    public BrowserPolicy plusDangerTexts(List<String> extra) {
        List<String> texts = new ArrayList<String>(this.texts);
        if (extra != null) for (String word : extra) {
            String clean = word == null ? "" : word.trim().toLowerCase(Locale.ROOT);
            if (!clean.isEmpty() && !texts.contains(clean)) texts.add(clean);
        }
        return new BrowserPolicy(allowed, denied, Collections.unmodifiableList(texts), selectors, problem, dangerProblem);
    }

    /** 页面上一段可见文字里有没有危险字样（英文不分大小写） */
    public boolean textMatches(String visibleText) {
        if (visibleText == null || visibleText.isEmpty()) return false;
        String hay = visibleText.toLowerCase(Locale.ROOT);
        for (String text : texts) if (hay.contains(text)) return true;
        return false;
    }

    // ===================== 解析 =====================

    /** 一段配置拆成各项：[...] 按 JSON 数组，其余按逗号 / 分号 / 换行拆。JSON 写错了记进 bad */
    private static List<String> split(String key, String raw, List<String> bad) {
        String text = raw.trim();
        List<String> out = new ArrayList<String>();
        if (text.isEmpty()) return out;
        if (text.startsWith("[")) {
            try {
                for (JsonElement e : new JsonParser().parseString(text).getAsJsonArray()) {
                    if (e.isJsonPrimitive() && e.getAsJsonPrimitive().isString()) out.add(e.getAsString().trim());
                    else bad.add("browser." + key + " 里只能是字符串：" + e);
                }
            } catch (RuntimeException notJson) {
                bad.add("browser." + key + " 不是合法的 JSON 数组（各项用逗号分隔，或写成 [\"a\",\"b\"]）");
            }
        } else {
            for (String item : text.split("[,;\\r\\n]+")) out.add(item.trim());
        }
        for (int i = out.size() - 1; i >= 0; i--) if (out.get(i).isEmpty()) out.remove(i);
        return out;
    }

    /** 清单里的每一项都必须是一个源：http / https、有主机名、不带路径；写错的记进 bad，不猜成别的站点 */
    private static List<String> origins(List<String> entries, String key, List<String> bad) {
        List<String> out = new ArrayList<String>();
        for (int i = 0; i < entries.size(); i++) {
            String entry = entries.get(i);
            String why = null;
            URI uri = parse(entry);
            if (uri == null) why = "不是地址";
            else {
                String scheme = lower(uri.getScheme());
                if (!"http".equals(scheme) && !"https".equals(scheme)) why = "只认 http / https（写的是 " + (scheme.isEmpty() ? "没有协议" : scheme) + "）";
                else if (originOf(uri).isEmpty()) why = "没有主机名";
                else if (uri.getUserInfo() != null) why = "不要带用户名密码";
                else if (uri.getRawQuery() != null || uri.getRawFragment() != null
                        || (uri.getPath() != null && !uri.getPath().isEmpty() && !"/".equals(uri.getPath()))) why = "只能写源，不要带路径 / 参数";
            }
            if (why != null) bad.add("browser." + key + " 第 " + (i + 1) + " 项「" + brief(entry) + "」" + why + "；要写成 scheme://host[:port]，比如 http://oa.corp");
            else out.add(originOf(uri));
        }
        for (int i = 0; i < out.size(); i++) for (int j = out.size() - 1; j > i; j--) if (out.get(j).equals(out.get(i))) out.remove(j);
        return out;
    }

    private static URI parse(String url) {
        if (url == null || url.isEmpty()) return null;
        try { return new URI(url.trim()); } catch (URISyntaxException | RuntimeException invalid) { return null; }
    }

    private static String originOf(URI uri) {
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (host.isEmpty()) return "";
        int port = uri.getPort();
        String scheme = lower(uri.getScheme());
        if (port == -1 || "http".equals(scheme) && port == 80 || "https".equals(scheme) && port == 443) return scheme + "://" + host;
        return scheme + "://" + host + ":" + port;
    }

    private static String lower(String s) { return s == null ? "" : s.toLowerCase(Locale.ROOT); }

    private static String brief(String s) { return s.length() <= 80 ? s : s.substring(0, 80) + "…"; }

    private static String join(List<String> items) {
        StringBuilder sb = new StringBuilder();
        for (String item : items) { if (sb.length() > 0) sb.append("、"); sb.append(item); }
        return sb.toString();
    }

    // ===================== 页面那一侧：这个点击目标算不算危险动作 =====================

    /**
     * 在点击目标上跑（this 是那个元素）。两个参数都是字符串：危险字样的 JSON 数组（小写）、选择器的 JSON 数组。只读，不点任何东西。
     * <p>看的「控件」是元素自己，或者往上最近的 button / a / role=button / menuitem / option / input / label / summary（图标按钮的文字在外层按钮上）。
     * 文字类字样只看渲染出来的文字（innerText、input 的 value、aria-label、title）并且控件得是显示着的；选择器不看显示不显示。
     * 选择器不合法时回 executed=false + error，由调用方按「配置有误」拒绝。</p>
     */
    static final String DANGER_ON_NODE = "function(texts,sels){texts=JSON.parse(texts);sels=JSON.parse(sels);"
            + "function up(n){if(!n)return null;var p=n.parentElement||null;if(p)return p;"
            + "try{var r=n.getRootNode&&n.getRootNode();if(r&&r.host)return r.host;}catch(e){}return null;}"
            + "var el=this,control=null,node=el,stop='button,a,[role=button],[role=menuitem],[role=option],input,label,summary';"
            + "for(var i=0;node&&i<10;i++,node=up(node)){if(node.matches&&node.matches(stop)){control=node;break;}}"
            + "var target=control||el,doc=target.ownerDocument||document,cs=doc.defaultView.getComputedStyle(target),shown=cs.display!=='none'&&cs.visibility!=='hidden'&&cs.visibility!=='collapse';"
            + "var words=[];if(shown){var t=String(target.innerText||'').replace(/\\s+/g,' ').trim();if(t)words.push(t);"
            + "if(target.tagName==='INPUT'&&target.type!=='password'&&target.type!=='hidden'){var v=String(target.value||'').trim();if(v)words.push(v);}"
            + "var al=target.getAttribute('aria-label');if(al&&al.trim())words.push(al.trim());var ti=target.getAttribute('title');if(ti&&ti.trim())words.push(ti.trim());}"
            + "var hitText='';for(var a=0;a<texts.length&&!hitText;a++){for(var b=0;b<words.length;b++){if(words[b].toLowerCase().indexOf(texts[a])>=0){hitText=texts[a];break;}}}"
            + "var hitSelector='';for(var k=0;k<sels.length;k++){var m=false;try{m=!!(el.matches&&el.matches(sels[k])||control&&control.matches(sels[k]));}catch(x){return {executed:false,error:'selector:'+sels[k]};}if(m){hitSelector=sels[k];break;}}"
            + "var submission=false,tn=target.tagName,ty=String(target.type||'').toLowerCase();"
            + "if(target.form&&((tn==='INPUT'&&(ty==='submit'||ty==='image'))||(tn==='BUTTON'&&(ty==='submit'||!target.hasAttribute('type')))))submission=true;"
            + "return {executed:true,text:words.join(' | ').slice(0,200),hitText:hitText,hitSelector:hitSelector,submission:submission,tag:target.tagName};}";

    /** 选择器路径用的：拼在 {@link BrowserReliability#script} 的 body 位置（e 是选中的那个元素，可能为 null）。按值返回 {@link #DANGER_ON_NODE} 的结果 */
    String dangerBody() {
        return "if(!e)return {executed:false,error:'no element'};return (" + DANGER_ON_NODE + ").call(e,"
                + BrowserReliability.js(textsJson()) + "," + BrowserReliability.js(selectorsJson()) + ");";
    }

    /** 引用路径用的：在节点对象上跑 {@link BrowserReliability#callOn}，两个参数原样传进去 */
    static String dangerFunction() { return "function(a,b){return (" + DANGER_ON_NODE + ").call(this,a,b);}"; }

    String textsJson() { return new com.google.gson.Gson().toJson(texts); }
    String selectorsJson() { return new com.google.gson.Gson().toJson(selectors); }
}
