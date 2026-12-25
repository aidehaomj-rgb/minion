package com.minion.core.tools.browser;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.minion.core.tools.plugin.BrowserManager;

import java.io.IOException;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 内存里的假浏览器（浏览器对标优化 A 组的测试夹具，2026-12-25）：不连网络、不弹窗口。
 * 测试替身的老办法——继承 {@link CdpClient}，把带会话号的 {@code command(sessionId, method, params)} 整个接过来：
 * 页签各有自己的会话，{@link BrowserSession} 连上来是扁平模式（浏览器级端点），和真实 Chrome 上一样走 Target.attachToTarget 那一套。
 *
 * <p>页面状态按页签记：地址、readyState、文档 id、修订号（MutationObserver 的计数）、几个选择器对应的元素（文字、可见、可交互、命中数）。
 * 探针脚本、动作脚本不真的执行，按脚本里带的常量模拟：{@code Runtime.evaluate} 的表达式里写着选择器和「发动作之前的核对常量」，
 * 这里核对不过就回 {@code exceptionDetails: Error: stale_page / stale_target}，和页面里抛的一样。</p>
 */
public class FakeBrowserCdp extends CdpClient {
    /** 一个页面上的一个元素（按选择器找） */
    public static final class Element {
        public String tag = "BUTTON", id = "", name = "", text = "save";
        public boolean visible = true, interactive = true, disabled;
        /** 这个选择器命中几个：1 = 唯一 */
        public int matches = 1;
        /** 只在「动作脚本执行的那一刻」生效的覆盖（<0 / null = 和平时一样）：模拟探测之后、发动作之前页面变了 */
        public volatile int matchesAtClick = -1;
        public volatile String textAtClick;
        public Element() { }
        public Element(String text) { this.text = text; }
    }

    /** 一个页签：它自己的 CDP 会话和页面状态 */
    public static final class Page {
        public final String targetId, sessionId;
        public volatile String url = "about:blank", title = "", readyState = "complete", loaderId = "L0";
        /** 导航之后真正落地的地址（重定向）；null = 就是要去的那个 */
        public volatile String landsOn;
        /** 文档 id（换了文档才变）和修订号（任何 DOM 变化都加一） */
        public volatile String docId = "doc-" + System.nanoTime();
        public final AtomicLong rev = new AtomicLong();
        public volatile int domNodes = 0;
        public volatile String bodyText = "";
        public volatile boolean passwordVisible;
        /** 点了几下「提交」 */
        public final AtomicInteger clicks = new AtomicInteger();
        /** 这个页签上求值的延迟（毫秒）：模拟慢页面 */
        public volatile long evaluateDelayMs = 0;
        public final AtomicLong evaluates = new AtomicLong();
        /** 选择器 → 元素 */
        public final Map<String, Element> elements = Collections.synchronizedMap(new LinkedHashMap<String, Element>());
        Page(String targetId, String sessionId) { this.targetId = targetId; this.sessionId = sessionId; }
        public Element element(String selector) { return elements.get(selector); }
        public Element put(String selector, Element element) { elements.put(selector, element); return element; }
        /** 文档代次：文档 id + 地址（顶层文档和目标所在的文档是同一个） */
        public String docEpoch() { return docId + "|" + url + "::" + docId + "|" + url; }
        public String pageVersion() { long r = rev.get(); return docId + "|" + url + "|" + r + "::" + docId + "|" + url + "|" + r; }
        /** 导航：换文档、修订号归零 */
        public void navigate(String to) { url = landsOn == null ? to : landsOn; docId = "doc-" + System.nanoTime(); rev.set(0); loaderId = "L" + System.nanoTime(); }
    }

    private static final Pattern SELECTOR = Pattern.compile("deepQueryAll\\(d,(\"(?:[^\"\\\\]|\\\\.)*\")\\)");
    private static final Pattern EPOCH_GUARD = Pattern.compile("info\\.docEpoch!==((?:\"(?:[^\"\\\\]|\\\\.)*\"))");
    private static final Pattern STAMP_GUARD = Pattern.compile("info\\.targetStamp!==((?:\"(?:[^\"\\\\]|\\\\.)*\"))");
    private static final Pattern VERSION_GUARD = Pattern.compile("info\\.pageVersion!==((?:\"(?:[^\"\\\\]|\\\\.)*\"))");

    public final Map<String, Page> pages = new ConcurrentHashMap<String, Page>();
    private final Map<String, Page> bySession = new ConcurrentHashMap<String, Page>();
    /** 收到的命令：「会话号|方法」（浏览器级命令的会话号是空串） */
    public final List<String> commands = new CopyOnWriteArrayList<String>();
    /** 只发不等的命令（Page.stopLoading 这类）：「会话号|方法」 */
    public final List<String> notified = new CopyOnWriteArrayList<String>();
    /** 每条求值：「会话号>表达式」，按收到的顺序 */
    public final List<String> expressions = new CopyOnWriteArrayList<String>();
    public volatile boolean connected;
    /** 新开出来的页签一开始的样子（readyState、求值延迟）：模拟「新页签打开慢」 */
    public volatile String newTabReadyState = "complete";
    public volatile long newTabEvaluateDelayMs = 0;
    /** 最近一次 Target.createTarget 开出来的页签 */
    public volatile Page newest;
    /** true = 新页签上的每条求值都卡到 {@link #ungate}（模拟卡死的慢命令：不轮询，协作中止停不下来，只能靠硬中断） */
    public volatile boolean holdEvaluates;
    public final java.util.concurrent.CountDownLatch ungate = new java.util.concurrent.CountDownLatch(1);
    public final java.util.concurrent.CountDownLatch evaluating = new java.util.concurrent.CountDownLatch(1);
    private int seq = 0;

    public FakeBrowserCdp(String... targetIds) {
        super(1000, 5000);
        if (targetIds.length == 0) targetIds = new String[]{"P1"};
        for (String id : targetIds) addPage(id, "about:blank");
    }

    public synchronized Page addPage(String targetId, String url) {
        Page page = new Page(targetId, "S-" + targetId);
        page.url = url;
        pages.put(targetId, page);
        bySession.put(page.sessionId, page);
        return page;
    }

    /** 连到这个假浏览器的启动器（扁平模式：browserEndpoint 给浏览器级端点，/json 列出全部页签） */
    public ChromeLauncher launcher() {
        final FakeBrowserCdp self = this;
        return new ChromeLauncher("", 1, Paths.get("."), false, 1000) {
            @Override public String browserEndpoint() { return "ws://127.0.0.1:1/devtools/browser/fake"; }
            @Override public String pageEndpoint() { return "ws://127.0.0.1:1/devtools/page/fake"; }
            @Override public String pagesJson() {
                JsonArray out = new JsonArray();
                for (Page page : self.pages.values()) {
                    JsonObject p = new JsonObject();
                    p.addProperty("id", page.targetId); p.addProperty("type", "page"); p.addProperty("url", page.url); p.addProperty("title", page.title);
                    out.add(p);
                }
                return out.toString();
            }
        };
    }

    /** 连着这个假浏览器的会话 */
    public BrowserSession session() { return new BrowserSession(launcher(), this); }

    /** 包着一个现成会话的管理器（配置就一份：改 manager.config() 上的字段，会话每次取用都按它算） */
    public static BrowserManager manager(BrowserSession session) { return BrowserManager.ofSession(session); }

    @Override public void connect(String wsUrl) { connected = true; }
    @Override public boolean isConnected() { return connected; }
    @Override public void disconnect() { connected = false; }

    @Override public boolean notify(String sessionId, String method, JsonObject params) {
        notified.add((sessionId == null ? "" : sessionId) + "|" + method);
        return connected;
    }

    @Override public JsonObject command(String sessionId, String method, JsonObject params) throws IOException {
        if (sessionId == null) return command(method, params);   // 直连模式：消息不带会话号，和真实 CdpClient 的分派一样
        String sid = sessionId;
        commands.add(sid + "|" + method);
        Page page = bySession.get(sid);
        if ("Runtime.evaluate".equals(method))
            expressions.add(sid + ">" + (params != null && params.has("expression") ? params.get("expression").getAsString() : ""));
        if (page == null && !sid.isEmpty() && !method.startsWith("Target."))
            throw new IOException("CDP 命令失败 " + method + ": Session with given id not found");   // 真实 Chrome：页签关了，它的会话就没了
        if (holdEvaluates && "Runtime.evaluate".equals(method) && page != null && page != pages.get("P1")) {
            evaluating.countDown();
            try { ungate.await(30, TimeUnit.SECONDS); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IOException("命令等待被中断: " + method); }
        }
        if ("Runtime.evaluate".equals(method) && page != null && page.evaluateDelayMs > 0) {
            try { Thread.sleep(page.evaluateDelayMs); }
            catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("命令等待被中断: " + method);   // 真实 CdpClient 被硬中断时的那句话
            }
        }
        return answer(sid, page, method, params == null ? new JsonObject() : params);
    }

    private static JsonObject historyEntry(int id, String url) {
        JsonObject e = new JsonObject(); e.addProperty("id", id); e.addProperty("url", url); e.addProperty("title", "");
        return e;
    }

    /** 直连模式（连的是单个页面的调试端点）：消息不带会话号，都算落在 P1 上 */
    @Override public JsonObject command(String method, JsonObject params) throws IOException { return command("S-P1", method, params); }

    /** 直连模式用的启动器：没有浏览器级端点，只有页面端点 */
    public ChromeLauncher directLauncher() {
        return new ChromeLauncher("", 1, Paths.get("."), false, 1000) {
            @Override public String browserEndpoint() { return null; }
            @Override public String pageEndpoint() { return "ws://127.0.0.1:1/devtools/page/P1"; }
            @Override public String pagesJson() { return "[]"; }
        };
    }

    private JsonObject answer(String sid, Page page, String method, JsonObject p) throws IOException {
        JsonObject r = new JsonObject();
        if ("Target.getTargets".equals(method)) {
            JsonArray infos = new JsonArray();
            for (Page each : pages.values()) {
                JsonObject info = new JsonObject();
                info.addProperty("targetId", each.targetId); info.addProperty("type", "page"); info.addProperty("url", each.url);
                infos.add(info);
            }
            r.add("targetInfos", infos);
        } else if ("Target.createTarget".equals(method)) {
            synchronized (this) {
                String id = "T" + (++seq);
                Page created = addPage(id, text(p, "url").isEmpty() ? "about:blank" : text(p, "url"));
                created.readyState = newTabReadyState; created.evaluateDelayMs = newTabEvaluateDelayMs;
                newest = created;
                r.addProperty("targetId", id);
            }
        } else if ("Target.attachToTarget".equals(method)) {
            Page target = pages.get(text(p, "targetId"));
            if (target == null) throw new IOException("CDP 命令失败 Target.attachToTarget: No target with given id found");
            r.addProperty("sessionId", target.sessionId);
        } else if ("Target.closeTarget".equals(method)) {
            r.addProperty("success", true);
        } else if ("Page.navigate".equals(method) || "Page.navigateToHistoryEntry".equals(method) || "Page.reload".equals(method)) {
            if (page != null) page.navigate("Page.navigate".equals(method) ? text(p, "url") : page.url);
            r.addProperty("frameId", "F-main"); r.addProperty("loaderId", page == null ? "L1" : page.loaderId);
        } else if ("Page.getFrameTree".equals(method)) {
            JsonObject frame = new JsonObject();
            frame.addProperty("id", "F-main"); frame.addProperty("loaderId", page == null ? "L1" : page.loaderId);
            frame.addProperty("url", page == null ? "" : page.url);
            JsonObject tree = new JsonObject(); tree.add("frame", frame);
            r.add("frameTree", tree);
        } else if ("Page.getNavigationHistory".equals(method)) {
            JsonArray entries = new JsonArray();
            entries.add(historyEntry(1, page == null ? "" : page.url)); entries.add(historyEntry(2, page == null ? "" : page.url));
            r.addProperty("currentIndex", 1); r.add("entries", entries);   // 能后退一步、不能前进
        } else if ("Runtime.evaluate".equals(method)) {
            if (page != null) {
                page.evaluates.incrementAndGet();
                JsonObject outcome = evaluate(page, text(p, "expression"));
                if (outcome.has("exceptionDetails")) r.add("exceptionDetails", outcome.getAsJsonObject("exceptionDetails"));
                else r.add("result", outcome);
            }
        } else if ("Accessibility.getFullAXTree".equals(method)) {
            r.add("nodes", new JsonArray());
        }
        return r;
    }

    /** 一次求值：回 RemoteObject（{value: …}），或者 {exceptionDetails}（页面脚本里抛的） */
    private JsonObject evaluate(Page page, String expression) {
        JsonObject result = new JsonObject();
        if (expression.contains("document.readyState")) {
            result.addProperty("value", page.readyState);
        } else if (expression.contains("bodyTextChars") && expression.contains("getElementsByTagName")) {
            JsonObject landing = new JsonObject();
            landing.addProperty("url", page.url); landing.addProperty("title", page.title); landing.addProperty("readyState", page.readyState);
            landing.addProperty("domNodes", page.domNodes); landing.addProperty("bodyTextChars", page.bodyText.trim().length());
            landing.addProperty("bodyPreview", ""); landing.addProperty("childElementCount", 0);
            result.add("value", landing);
        } else if (expression.contains("location.href") && !expression.contains("info={pageVersion:")) {
            result.addProperty("value", page.url);
        } else if (expression.contains("e.click();")) {
            return click(page, expression);
        } else if (expression.contains("pd.set.call(e,")) {
            return type(page, expression);
        } else if (expression.contains("info={pageVersion:")) {
            result.add("value", probe(page, expression));
        }
        return result;
    }

    private String selectorOf(String expression) {
        Matcher m = SELECTOR.matcher(expression);
        return m.find() ? new Gson().fromJson(m.group(1), String.class) : "";
    }

    /** 目标元素指纹（和页面脚本同一个意思）：选择器的指纹 + 目标元素的指纹（标签 / id / name / 文字） */
    private String stampOf(String selector, Element e) {
        return e == null ? "" : Integer.toHexString(selector.hashCode()) + "." + e.tag + "|" + e.id + "|" + e.name + "|" + e.text;
    }

    /** 探测脚本的 info：版本（文档 id + 地址 + 修订号）、文档代次、目标指纹、可见 / 可交互、命中数 */
    private JsonObject probe(Page page, String expression) {
        String selector = selectorOf(expression);
        Element found = selector.isEmpty() ? new Element("") : page.elements.get(selector);
        int matches = selector.isEmpty() ? 1 : found == null ? 0 : found.matches;
        Element target = matches == 1 ? found : null;
        boolean visible = target != null && target.visible;
        JsonObject info = new JsonObject();
        // 和真实探针脚本同一个口径：这次调用开了 scopedPageVersion、且唯一命中时，版本串后面接目标指纹
        String stamp = selector.isEmpty() ? "" : stampOf(selector, target);
        info.addProperty("pageVersion", page.pageVersion() + (BrowserReliability.scopedPageVersion() && !stamp.isEmpty() ? "#" + stamp : ""));
        info.addProperty("docEpoch", page.docEpoch());
        info.addProperty("targetStamp", stamp);
        info.addProperty("url", page.url); info.addProperty("title", page.title);
        info.addProperty("matches", matches); info.addProperty("visible", visible);
        info.addProperty("interactive", visible && !target.disabled);
        info.addProperty("disabled", target != null && target.disabled);
        info.addProperty("authRequired", page.passwordVisible);
        info.addProperty("text", target == null ? "" : target.text);
        JsonObject rect = new JsonObject();
        rect.addProperty("x", 10); rect.addProperty("y", 10); rect.addProperty("width", 120); rect.addProperty("height", 24);
        info.add("rect", rect);
        return info;
    }

    /** 新口径的核对是带着 {refused: 原因} 返回的（动作还没发出） */
    private JsonObject refused(String error) {
        JsonObject value = new JsonObject();
        value.addProperty("refused", error);
        JsonObject out = new JsonObject();
        out.add("value", value);
        return out;
    }

    /** 2.4.40 的核对是在页面里抛错 */
    private JsonObject thrown(String error) {
        JsonObject detail = new JsonObject();
        detail.addProperty("text", "Error: " + error);
        JsonObject out = new JsonObject();
        out.add("exceptionDetails", detail);
        return out;
    }

    /** 点击脚本：先按脚本里带的核对常量比一遍（文档代次、目标指纹、唯一命中），过了才算发出去 */
    private JsonObject click(Page page, String expression) {
        String selector = selectorOf(expression);
        Element e = page.elements.get(selector);
        int matches = selector.isEmpty() ? 1 : e == null ? 0 : e.matchesAtClick >= 0 ? e.matchesAtClick : e.matches;
        if (e != null && e.textAtClick != null) { e = new Element(e.textAtClick); e.id = page.elements.get(selector).id; e.matches = matches; }
        Element target = matches == 1 ? e : null;
        Matcher epoch = EPOCH_GUARD.matcher(expression);
        if (epoch.find() && !page.docEpoch().equals(new Gson().fromJson(epoch.group(1), String.class))) return refused("stale_page");
        Matcher version = VERSION_GUARD.matcher(expression);
        if (version.find() && !page.pageVersion().equals(new Gson().fromJson(version.group(1), String.class))) return thrown("stale_page");
        Matcher stamp = STAMP_GUARD.matcher(expression);
        if (stamp.find() && !stampOf(selector, target).equals(new Gson().fromJson(stamp.group(1), String.class))) return refused("stale_target");
        if (expression.contains("info.matches!==1") && matches != 1) return refused("stale_target");
        page.clicks.incrementAndGet();
        page.rev.incrementAndGet();
        Element receipt = page.elements.get("#done");
        if (receipt != null) { receipt.visible = true; receipt.text = "saved"; receipt.matches = 1; }
        JsonObject info = new JsonObject();
        info.addProperty("executed", true);
        JsonObject result = new JsonObject();
        result.add("value", info);
        return result;
    }

    private JsonObject type(Page page, String expression) {
        String selector = selectorOf(expression);
        Element e = page.elements.get(selector);
        JsonObject info = new JsonObject();
        if (e == null || e.matches != 1) { info.addProperty("executed", false); info.addProperty("reason", "not_found"); }
        else { info.addProperty("executed", true); info.addProperty("contentEditable", false); page.rev.incrementAndGet(); }
        JsonObject result = new JsonObject();
        result.add("value", info);
        return result;
    }

    private static String text(JsonObject o, String key) {
        return o != null && o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : "";
    }

    /** 页签关掉了：从假浏览器里拿掉，并告诉会话（和 CDP 的 Target.targetDestroyed 一样） */
    public void closePage(String targetId) {
        Page page = pages.remove(targetId);
        if (page == null) return;
        bySession.remove(page.sessionId);
        JsonObject detached = new JsonObject();
        detached.addProperty("method", "Target.detachedFromTarget");
        JsonObject d = new JsonObject(); d.addProperty("sessionId", page.sessionId); d.addProperty("targetId", targetId);
        detached.add("params", d);
        onMessage(null, detached.toString());
        JsonObject event = new JsonObject();
        event.addProperty("method", "Target.targetDestroyed");
        JsonObject p = new JsonObject(); p.addProperty("targetId", targetId);
        event.add("params", p);
        onMessage(null, event.toString());
    }

    /** 某个方法收到了几次 */
    public int count(String method) {
        int n = 0;
        for (String c : commands) if (c.endsWith("|" + method)) n++;
        return n;
    }

    /** 某条会话上、含某个片段的求值有几条；断言「发给了哪个页签」用 */
    public int evaluatesOn(String sessionId, String needle) {
        int n = 0;
        for (String e : expressions) if (e.startsWith(sessionId + ">") && e.contains(needle)) n++;
        return n;
    }

    public boolean notified(String sessionId, String method) { return notified.contains(sessionId + "|" + method); }

    /** 某条会话上某个方法收到了几次 */
    public int commandsOn(String sessionId, String method) { return java.util.Collections.frequency(commands, sessionId + "|" + method); }

}
