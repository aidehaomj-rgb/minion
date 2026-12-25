package com.minion.core.tools.browser;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 站点档案（内网浏览器方案 BR15，2026-12-16）：一个内网站点「怎么走」的说明——它是哪几个源、从哪进、常用路径、常用选择器、
 * 哪些字样的按钮不要点、登录方式，和一段给人 / 给模型看的备注。存在 {@code <程序目录>/.minion/browser/sites/<id>.json}（全局、跨项目），
 * 读写和按地址匹配在 {@link BrowserSiteStore}。
 *
 * <p>这一份是纯数据 + 校验（{@link #problems}）+ 规范化（{@link #normalized}），不碰文件。字段都是公开的，由 Gson 直接读写。</p>
 */
public final class BrowserSite {
    /** id：小写字母、数字、下划线、连字符，开头是字母或数字（和存放处的文件名是同一个规矩） */
    static final Pattern ID = BrowserJsonStore.ID;
    static final int MAX_NAME = 80, MAX_NOTES = 4000, MAX_ENTRIES = 50, MAX_KEY = 40, MAX_PATH = 300, MAX_SELECTOR = 200,
            MAX_DENY = 40, MAX_LOGIN_ITEM = 120, MAX_LOGIN_ENTRIES = 20, MAX_MODE = 20, MAX_TIMEOUTS = 20;
    /** 站点默认超时（毫秒）的合法范围：再短区分不出「没找到」和网络抖动，再长不如让模型显式传 timeoutMs */
    public static final long MIN_TIMEOUT_MS = 1000L, MAX_TIMEOUT_MS = 120000L;
    /** timeouts 里给所有定位 / 等待类动作兜底的那一项；别的键是动作名（wait_text / paginate / download_wait …）或给人看的说明 */
    public static final String DEFAULT_LOCATOR_TIMEOUT = "defaultLocatorMs";

    public String id = "", name = "", entryUrl = "", notes = "", updatedAt = "";
    /** 这个站点包含的源（scheme://host[:port]，已规范化：默认端口不写）；至少一个 */
    public List<String> origins = new ArrayList<String>();
    /** 这些字样（小写）出现在要点的按钮 / 链接文字里就是危险动作：和 browser.dangerousPatterns 同一道确认，卡片上写明是这个站点的规矩 */
    public List<String> denyClickText = new ArrayList<String>();
    /** 常用路径的名字 → 站内路径（以 / 开头） */
    public Map<String, String> paths = new LinkedHashMap<String, String>();
    /** 常用控件的名字 → CSS 选择器 */
    public Map<String, String> selectors = new LinkedHashMap<String, String>();
    /**
     * 这个站点的默认超时（毫秒，1000–120000）：动作没带 timeoutMs 时用它。键是动作名（wait_text / paginate / download_wait …）、
     * {@link #DEFAULT_LOCATOR_TIMEOUT}（所有定位 / 等待类动作的兜底），或者只是记下来的说明（sqlRunMs / exportMs 这类）。
     * 读它的是 BrowserActionTool（browser.siteTimeoutsEnabled）
     */
    public Map<String, Long> timeouts = new LinkedHashMap<String, Long>();
    public Login login;

    /** 登录方式：sso / form / ukey / none；只是记下来给人看，登录检测仍按 BR9 自己的规则 */
    public static final class Login {
        public String mode = "";
        public List<String> urlPatterns = new ArrayList<String>();
        public List<String> successHints = new ArrayList<String>();
    }

    /** 这个站点包含不包含这个地址：按源比（规范化之后），地址解析不出来、不是 http / https、空白页都不算 */
    public boolean covers(String url) {
        String origin = BrowserPolicy.originOf(url);
        return !origin.isEmpty() && origins != null && origins.contains(origin);
    }

    /**
     * 这个动作在这个站点上的默认超时（毫秒）：先找以动作名为键的那一项，再找 {@link #DEFAULT_LOCATOR_TIMEOUT}；都没记 = 0。
     * 只读表，不改任何东西
     */
    public long timeoutMs(String action) {
        Map<String, Long> table = timeouts;
        if (table == null || action == null || action.isEmpty()) return 0L;
        Long byAction = table.get(action);
        if (byAction != null) return byAction;
        Long generic = table.get(DEFAULT_LOCATOR_TIMEOUT);
        return generic == null ? 0L : generic;
    }

    /** 一份深拷贝（改它不影响原来那份） */
    public BrowserSite copy() {
        BrowserSite out = new BrowserSite();
        out.id = id; out.name = name; out.entryUrl = entryUrl; out.notes = notes; out.updatedAt = updatedAt;
        out.origins = new ArrayList<String>(origins == null ? new ArrayList<String>() : origins);
        out.denyClickText = new ArrayList<String>(denyClickText == null ? new ArrayList<String>() : denyClickText);
        out.paths = new LinkedHashMap<String, String>(paths == null ? new LinkedHashMap<String, String>() : paths);
        out.selectors = new LinkedHashMap<String, String>(selectors == null ? new LinkedHashMap<String, String>() : selectors);
        out.timeouts = new LinkedHashMap<String, Long>(timeouts == null ? new LinkedHashMap<String, Long>() : timeouts);
        if (login != null) {
            out.login = new Login();
            out.login.mode = login.mode;
            out.login.urlPatterns = new ArrayList<String>(login.urlPatterns == null ? new ArrayList<String>() : login.urlPatterns);
            out.login.successHints = new ArrayList<String>(login.successHints == null ? new ArrayList<String>() : login.successHints);
        }
        return out;
    }

    /**
     * 校验这份档案：返回问题清单（给模型 / 用户看的一句话一条），空 = 没问题。null 也算问题。
     * 判的是去掉各项首尾空白之后的样子——手写档案里多一个空格不算错（{@link #normalized} 存之前会去掉）
     */
    public static List<String> problems(BrowserSite site) {
        List<String> out = new ArrayList<String>();
        if (site == null) { out.add("档案是空的"); return out; }
        BrowserSite s = trimmed(site);
        if (!ID.matcher(s.id).matches()) out.add("id 只能是小写字母、数字、下划线、连字符，开头是字母或数字，最长 40 个字符（现在是「" + s.id + "」）");
        if (s.name.isEmpty()) out.add("name 不能为空");
        else if (s.name.length() > MAX_NAME) out.add("name 最长 " + MAX_NAME + " 个字符");
        if (s.origins.isEmpty()) out.add("origins 至少要有一个（scheme://host[:port]）");
        else {
            int i = 0;
            for (String origin : s.origins) {
                i++;
                if (BrowserPolicy.originOf(origin).isEmpty()) out.add("origins 第 " + i + " 项「" + brief(origin) + "」不是合法的 http / https 地址");
            }
        }
        if (!s.entryUrl.isEmpty()) {
            String entry = BrowserPolicy.originOf(s.entryUrl);
            if (entry.isEmpty()) out.add("entryUrl「" + brief(s.entryUrl) + "」不是合法的 http / https 地址");
            else if (!coversOrigin(s.origins, entry)) out.add("entryUrl 的源（" + entry + "）不在 origins 里");
        }
        if (s.notes.length() > MAX_NOTES) out.add("notes 最长 " + MAX_NOTES + " 个字符（现在 " + s.notes.length() + "）");
        out.addAll(mapProblems("paths", s.paths, MAX_PATH, true));
        out.addAll(mapProblems("selectors", s.selectors, MAX_SELECTOR, false));
        out.addAll(timeoutProblems(s.timeouts));
        if (s.denyClickText.size() > MAX_ENTRIES) out.add("denyClickText 最多 " + MAX_ENTRIES + " 项");
        int i = 0;
        for (String word : s.denyClickText) {
            i++;
            if (word.isEmpty()) out.add("denyClickText 第 " + i + " 项是空的");
            else if (word.length() > MAX_DENY) out.add("denyClickText 第 " + i + " 项最长 " + MAX_DENY + " 个字符");
        }
        if (s.login != null) {
            if (s.login.mode.length() > MAX_MODE) out.add("login.mode 最长 " + MAX_MODE + " 个字符");
            out.addAll(listProblems("login.urlPatterns", s.login.urlPatterns));
            out.addAll(listProblems("login.successHints", s.login.successHints));
        }
        return out;
    }

    /** origins 里有没有这个源（各项规范化之后再比：写的时候带不带默认端口、大小写都算同一个） */
    private static boolean coversOrigin(List<String> origins, String origin) {
        for (String one : origins) if (origin.equals(BrowserPolicy.originOf(one))) return true;
        return false;
    }

    /** 各项都已去空白、都不为 null */
    private static List<String> mapProblems(String field, Map<String, String> map, int maxValue, boolean pathValue) {
        List<String> out = new ArrayList<String>();
        if (map.size() > MAX_ENTRIES) out.add(field + " 最多 " + MAX_ENTRIES + " 项");
        int i = 0;
        for (Map.Entry<String, String> e : map.entrySet()) {
            i++;
            String key = e.getKey(), value = e.getValue();
            if (key.isEmpty()) out.add(field + " 第 " + i + " 项的名字是空的");
            else if (key.length() > MAX_KEY) out.add(field + " 第 " + i + " 项的名字最长 " + MAX_KEY + " 个字符");
            if (value.isEmpty()) out.add(field + "「" + brief(key) + "」的值是空的");
            else {
                if (value.length() > maxValue) out.add(field + "「" + brief(key) + "」的值最长 " + maxValue + " 个字符");
                if (pathValue && !value.startsWith("/")) out.add(field + "「" + brief(key) + "」的值要以 / 开头（站内路径）");
            }
        }
        return out;
    }

    /** 超出 1000–120000 毫秒的不让存：档案里的默认值悄悄把动作等上几分钟，比报错更难发现。各项都已去空白、都不为 null */
    private static List<String> timeoutProblems(Map<String, Long> timeouts) {
        List<String> out = new ArrayList<String>();
        if (timeouts.size() > MAX_TIMEOUTS) out.add("timeouts 最多 " + MAX_TIMEOUTS + " 项");
        int i = 0;
        for (Map.Entry<String, Long> e : timeouts.entrySet()) {
            i++;
            String key = e.getKey();
            Long value = e.getValue();
            if (key.isEmpty()) out.add("timeouts 第 " + i + " 项的名字是空的");
            else if (key.length() > MAX_KEY) out.add("timeouts 第 " + i + " 项的名字最长 " + MAX_KEY + " 个字符");
            if (value == null) out.add("timeouts「" + brief(key) + "」的值是空的");
            else if (value < MIN_TIMEOUT_MS || value > MAX_TIMEOUT_MS)
                out.add("timeouts「" + brief(key) + "」的值得在 " + MIN_TIMEOUT_MS + "–" + MAX_TIMEOUT_MS + " 之间（毫秒，现在是 " + value + "）");
        }
        return out;
    }

    /** 各项都已去空白、都不为 null */
    private static List<String> listProblems(String field, List<String> list) {
        List<String> out = new ArrayList<String>();
        if (list.size() > MAX_LOGIN_ENTRIES) out.add(field + " 最多 " + MAX_LOGIN_ENTRIES + " 项");
        int i = 0;
        for (String item : list) {
            i++;
            if (item.isEmpty()) out.add(field + " 第 " + i + " 项是空的");
            else if (item.length() > MAX_LOGIN_ITEM) out.add(field + " 第 " + i + " 项最长 " + MAX_LOGIN_ITEM + " 个字符");
        }
        return out;
    }

    /**
     * 规范化（不改传入的那份）：各项去掉首尾空白、null 当成空的；源去默认端口、转小写、去重；denyClickText 转小写、去重。
     * 有问题（{@link #problems}）的档案只去空白就返回——调用方要先看 problems
     */
    public static BrowserSite normalized(BrowserSite site) {
        if (site == null) return null;
        BrowserSite out = trimmed(site);
        if (!problems(site).isEmpty()) return out;
        LinkedHashSet<String> origins = new LinkedHashSet<String>();
        for (String origin : out.origins) origins.add(BrowserPolicy.originOf(origin));
        out.origins = new ArrayList<String>(origins);
        LinkedHashSet<String> deny = new LinkedHashSet<String>();
        for (String word : out.denyClickText) deny.add(word.toLowerCase(Locale.ROOT));
        out.denyClickText = new ArrayList<String>(deny);
        return out;
    }

    /** 去掉各项首尾空白的拷贝（备注不动，只把 null 当成空的）；表 / 字段是 null 也当成空的 */
    private static BrowserSite trimmed(BrowserSite in) {
        BrowserSite out = new BrowserSite();
        out.id = cut(in.id); out.name = cut(in.name); out.entryUrl = cut(in.entryUrl); out.updatedAt = cut(in.updatedAt);
        out.notes = in.notes == null ? "" : in.notes;
        out.origins = cutAll(in.origins);
        out.denyClickText = cutAll(in.denyClickText);
        out.paths = cutMap(in.paths);
        out.selectors = cutMap(in.selectors);
        out.timeouts = new LinkedHashMap<String, Long>();
        if (in.timeouts != null) for (Map.Entry<String, Long> e : in.timeouts.entrySet()) out.timeouts.put(cut(e.getKey()), e.getValue());
        if (in.login != null) {
            out.login = new Login();
            out.login.mode = cut(in.login.mode);
            out.login.urlPatterns = cutAll(in.login.urlPatterns);
            out.login.successHints = cutAll(in.login.successHints);
        }
        return out;
    }

    private static String cut(String s) { return s == null ? "" : s.trim(); }

    private static List<String> cutAll(List<String> in) {
        List<String> out = new ArrayList<String>();
        if (in != null) for (String s : in) out.add(cut(s));
        return out;
    }

    private static Map<String, String> cutMap(Map<String, String> in) {
        Map<String, String> out = new LinkedHashMap<String, String>();
        if (in != null) for (Map.Entry<String, String> e : in.entrySet()) out.put(cut(e.getKey()), cut(e.getValue()));
        return out;
    }

    /** 给确认卡 / 列表用的一行：「办公OA（oa）」 */
    public String title() { return (name == null ? "" : name) + "（" + id + "）"; }

    /** 备注给模型 / 面板看的摘要：压成一行、截到 max 个字符 */
    public String briefNotes(int max) {
        String one = notes == null ? "" : notes.replaceAll("\\s+", " ").trim();
        return one.length() <= max ? one : one.substring(0, max) + "…";
    }

    private static String brief(String s) { return s == null ? "" : s.length() <= 60 ? s : s.substring(0, 60) + "…"; }

    /** 快捷构造（测试用；别的包里的测试也用它） */
    public static BrowserSite of(String id, String name, String... origins) {
        BrowserSite s = new BrowserSite();
        s.id = id; s.name = name; s.origins = new ArrayList<String>(Arrays.asList(origins));
        return s;
    }
}
