package com.minion.core.tools.browser;

import com.google.gson.*;
import com.minion.core.tools.dev.ArtifactVerifier;
import com.minion.core.tools.ToolArguments;
import com.minion.core.tools.browser.cursor.BrowserAgentActionEvent;
import com.minion.core.tools.browser.cursor.BrowserAgentActionHub;
import java.io.IOException;
import java.util.*;
import java.util.regex.Pattern;

/**
 * 一个页签的闩锁与语义定位。整次操作在调用方拿到的页签临界区里跑
 * （{@link BrowserSession#locked}：收窄时是这个页签的条带，旧路径是会话监视器）。
 *
 * <p>浏览器对标优化（2026-12-25）：等待类循环每一轮开头都问一句 {@link BrowserSession#checkWait}——运行中引导的协作中止、
 * 用户在面板上点「接管」，正在等的循环立刻退出；选择器动作的「观察过期」按文档代次 + 目标元素指纹判（browser.scopedPageVersion）；
 * 普通点击的回执超时可以软降级成「已执行、回执未核实」（browser.receiptTimeoutPause=false）。</p>
 */
final class BrowserReliability {
    private final BrowserSession session;
    private volatile String pauseReason = "", token = "", uncertain = "";
    /** 这一次暂停是哪一类（面板的「继续」据此分流）：login = 登录 / 验证码；interrupted = 被弹窗打断的动作没核对；空串 = 按原因文字认 */
    private volatile String pauseKind = "";
    /** 这个页签停下来时认出的阻断类别（规格 35 的 A2，{@link BlockGuidance#code}）；空串 = 没认出来，标签和状态与原来一样 */
    volatile String blockCode = "";
    static final String PAUSE_LOGIN = "login", PAUSE_INTERRUPTED = "interrupted";
    /** 上一次「已执行、回执未核实」的点击（软降级留下的）：同一个目标在一点没变的页面上不重放 */
    private volatile String unverifiedSelector = "", unverifiedPageVersion = "";
    /** 最近一次真正发出去的点击：目标、回执条件、那时页面的比对键（{@link #noteClickDispatched}；严格模式的业务回执没确认时靠它认出页面上那条回执是哪一下留下的） */
    private volatile String[] dispatchedClick = null;
    /**
     * 严格模式为它暂停的那一次点击（{@link #failedUncertainOnReceipt}）：发是发出去了，业务回执却没确认。页面上那条回执是它留下的，
     * 证明不了下一次要做的提交已经做过：人工核对恢复（resume / 面板「继续」）之后，同一个目标、同一个回执条件、页面和目标一点没变时的点击
     * 照常发出一次（{@link #leftByUnconfirmedClick}）；用过，或者再点时回执已经不在了，就作废。别的暂停（登录、弹窗、结果不确定）不记它
     */
    private volatile String[] unconfirmedClick = null;
    /** 这一次暂停是为了登录时记下的锚点（登录成功后才有的元素，ensure_login 给的）：resume 不带 selector 就用它（内网浏览器方案 BR9） */
    private String loginAnchor = "";
    private final JsonArray receipts = new JsonArray();
    BrowserReliability(BrowserSession session) { this.session = session; }

    /** 闸口：动作还没发出去就拒绝，带 NotDispatched（工具层据此回 noSideEffect，不看报错文字） */
    void assertAutomaticAllowed() throws IOException {
        if (!pauseReason.isEmpty() || !uncertain.isEmpty())
            throw new BrowserSession.NotDispatched("waiting_user: " + pauseReason + (uncertain.isEmpty() ? "" : "；动作回执不确定: " + uncertain)
                    + "；禁止自动重放，请执行 BrowserAction status / resume 核对");
    }

    /** 只读无锁快照：这个页签是否在等人（暂停 / 不确定）；Needs You 聚合用，不读正文 */
    boolean waitingForUser() {
        return !pauseReason.isEmpty() || !uncertain.isEmpty();
    }

    JsonObject pause(String reason) { return pause(reason, null); }

    /** 同上；{@code anchor} 不为 null 时记下这次的登录锚点（null = 保留原来记着的） */
    JsonObject pause(String reason, String anchor) { return pause(reason, anchor, ""); }

    /** 同上；{@code kind} 是这一类暂停（{@link #PAUSE_LOGIN} / {@link #PAUSE_INTERRUPTED}），空串 = 按原因文字认 */
    JsonObject pause(String reason, String anchor, String kind) {
        pauseReason = reason == null || reason.isEmpty() ? "需要人工完成登录/验证码/结果核对" : reason;
        pauseKind = kind == null ? "" : kind;
        if (token.isEmpty()) token = UUID.randomUUID().toString();
        if (anchor != null) loginAnchor = anchor;
        JsonObject out = state(); out.addProperty("resumeToken", token); return out;
    }

    /**
     * 动作失败后认出了阻断类别（规格 35 的 A2）。人工验证 / 频控 / 权限这几类重发同一个动作没有意义：页签还没停住时就停住等人，
     * 和登录暂停一样由人工接管 / resume 恢复，之后的自动动作都被 waiting_user 挡回。登录不在这里另起暂停（动作里认出登录控件的那一路已经停了），
     * 只在已经停着时记下类别。站点不可用可以等恢复后再试，不停
     */
    void stopForBlock(BlockGuidance guidance) {
        if (guidance == null || guidance.automaticRetryAllowed) return;
        if (waitingForUser()) {
            if (blockCode.isEmpty()) blockCode = guidance.code;
            return;
        }
        if (BrowserBlockGuide.LOGIN_REQUIRED.equals(guidance.code)) return;
        pause("【阻断分类 code=" + guidance.code + "】" + guidance.summary + "；" + guidance.nextAction, null,
                BrowserBlockGuide.CAPTCHA.equals(guidance.code) ? PAUSE_LOGIN : "");
        blockCode = guidance.code;
    }

    /** 现在的暂停原因；没暂停是空串 */
    String pauseReasonText() { return pauseReason; }

    /** 结果还没核对的那个动作；没有是空串 */
    String uncertainAction() { return uncertain; }

    /** 这一次暂停是不是「等登录 / 验证码」：记了类别的按类别，没记的按原因文字认 */
    boolean loginPause() {
        if (PAUSE_LOGIN.equals(pauseKind)) return true;
        return pauseKind.isEmpty() && (pauseReason.contains("登录") || pauseReason.contains("验证码"));
    }

    /** 只读内存的摘要（不带回执清单、不拿任何锁）：面板状态行、点「接管」时的返回都用它 */
    JsonObject briefState() {
        JsonObject out = new JsonObject();
        out.addProperty("status", pauseReason.isEmpty() && uncertain.isEmpty() ? "ready" : "waiting_user");
        out.addProperty("reason", pauseReason); out.addProperty("uncertainAction", uncertain);
        out.addProperty("pauseKind", pauseKind);
        if (!blockCode.isEmpty()) out.addProperty("blockCode", blockCode);
        if (!token.isEmpty()) out.addProperty("resumeToken", token);
        return out;
    }

    /** 这一次暂停记下的登录锚点；没有是空串 */
    String loginAnchor() { return loginAnchor; }

    JsonObject state() {
        JsonObject out = new JsonObject(); out.addProperty("status", pauseReason.isEmpty() && uncertain.isEmpty() ? "ready" : "waiting_user");
        out.addProperty("reason", pauseReason); out.addProperty("uncertainAction", uncertain); out.addProperty("pauseKind", pauseKind);
        if (!blockCode.isEmpty()) out.addProperty("blockCode", blockCode);
        out.add("interactionReceipts", receipts.deepCopy());
        if (!token.isEmpty()) out.addProperty("resumeToken", token);
        return out;
    }

    JsonObject resume(JsonObject args) throws IOException {
        // 用户正在面板上接管（内网浏览器方案 BR13）：只能由用户点「继续」解除，模型拿不到这个口子
        if (session.userTakeover()) throw new IOException(TAKEOVER_REASON + "；只能由用户在右侧面板上点「继续」，不要用 resume");
        if (!ToolArguments.bool(args, "userConfirmed", false)
                || token.isEmpty() || !token.equals(text(args, "resumeToken")))
            throw new IOException("需要用户确认及当前 resumeToken，禁止模型自行推断已登录");
        String anchor = text(args, "selector");
        if (anchor.isEmpty()) anchor = loginAnchor;   // 登录暂停：ensure_login 给过的锚点（内网浏览器方案 BR9）
        if (anchor.isEmpty()) throw new IOException("resume 需要登录后/结果核对后的唯一可见 selector");
        JsonObject scene = probe(anchor, text(args, "frameSelector"), false);
        if (bool(scene, "authRequired") || !bool(scene, "visible")) throw new IOException("人工核对未完成：锚点不可见或仍有登录/验证码");
        String onLoginPage = BrowserLogin.loginPageReason(text(scene, "url"));   // 锚点可见但人还停在登录页上：不算登录完成
        if (onLoginPage != null) throw new IOException("人工核对未完成：当前仍在登录页（" + onLoginPage + "）");
        if (!uncertain.isEmpty() && !Arrays.asList("applied", "not_applied").contains(text(args, "resolution")))
            throw new IOException("不确定动作需人工明确 resolution=applied/not_applied；不会自动重放");
        JsonObject receipt = new JsonObject(); receipt.addProperty("kind", "human_reconciliation");
        receipt.addProperty("uncertainAction", uncertain); receipt.addProperty("resolution", text(args, "resolution"));
        receipt.add("page", scene); addReceipt(receipt);
        pauseReason = ""; uncertain = ""; token = ""; loginAnchor = ""; pauseKind = ""; unverifiedSelector = ""; blockCode = "";
        // unconfirmedClick 不在这里清：人核对的就是那一下业务没确认的点击，恢复之后正要靠它让下一下发得出去（leftByUnconfirmedClick）
        JsonObject out = state(); out.add("page", scene); return out;
    }

    // ==================== 用户在面板上接管 / 继续（内网浏览器方案 BR13） ====================

    /**
     * 「用户接管」的原因。标记本身按整个浏览器记在 {@link BrowserSession}（{@code userTakeover}）：暂停 / 不确定是按页签记的，
     * 用户接管却是整个浏览器的事——用户在动手期间，模型的动作落到哪个页签上都要停。这里只放模型那句原因和「继续」时对这个页签的核对。
     */
    static final String TAKEOVER_REASON = "用户正在接管浏览器（右侧面板上点了「接管」）；用户点「继续」之前不要操作页面";

    /**
     * 用户点了「继续」、对这个页签的核对（用户亲自点的就算用户确认，不让模型猜 token）：先看当前页稳不稳——还在跳转、停在登录页、
     * 页面上还有登录 / 验证码控件时拒绝，说清原因；稳就记一条回执（模型下次 status / 动作结果里看得到「用户已接管完成」），返回当前页的探测。
     * 这个页签原来的登录暂停 / 「不确定动作」的闩锁不动：照旧要模型按各自的规矩 resume，不会自动重放。「用户接管」标记由调用方清。
     */
    JsonObject userTakeoverFinished() throws IOException {
        JsonObject scene = stableScene();
        String onLoginPage = BrowserLogin.loginPageReason(text(scene, "url"));
        if (onLoginPage != null) throw new IOException("还在登录页上（" + onLoginPage + "）：登录完成后再点「继续」");
        if (bool(scene, "authRequired")) throw new IOException("页面上还有可见的登录 / 验证码控件：处理完再点「继续」");
        JsonObject receipt = new JsonObject(); receipt.addProperty("kind", "user_takeover");
        receipt.addProperty("note", "用户已在面板上接管并点了「继续」"); receipt.add("page", scene);
        addReceipt(receipt);
        return scene;
    }

    /**
     * 面板「继续」的人工核对（浏览器对标优化 P0-6）：用户亲手点的就算用户确认，不让模型猜 token。
     * 页面稳、不在登录页、没有可见的登录 / 验证码控件；这次暂停登记过锚点（ensure_login 给的）时锚点要可见。
     * 不过抛 IOException 说清原因（接管 / 暂停保持不动），过了返回这一页的探测
     */
    JsonObject panelVerified() throws IOException {
        JsonObject scene = stableScene();
        String onLoginPage = BrowserLogin.loginPageReason(text(scene, "url"));
        if (onLoginPage != null) throw new IOException("还在登录页上（" + onLoginPage + "）：登录完成后再点「继续」");
        if (bool(scene, "authRequired")) throw new IOException("页面上还有可见的登录 / 验证码控件：处理完再点「继续」");
        if (!loginAnchor.isEmpty() && !bool(probe(loginAnchor, "", false), "visible"))
            throw new IOException("登录锚点「" + loginAnchor + "」还不可见：确认已经登录成功后再点「继续」");
        return scene;
    }

    /** 这一页现在的样子，探不到回空对象（只给回执里记一笔用，不拿它下结论） */
    JsonObject quietScene() {
        try { return probe("", "", false); }
        catch (IOException | RuntimeException unavailable) { return new JsonObject(); }
    }

    /**
     * 人工核对之后解开这个页签的闩锁，记一条人工回执（kind=human_reconciliation、source=panel；模型下次 status / 动作结果里看得到）。
     * 只有两个地方调：面板的「继续」（BrowserSession.resumeFromPanel），和模型那条 resume 的规矩走完之后
     */
    void clearAfterHuman(String note, JsonObject scene, String resolution) {
        JsonObject receipt = new JsonObject(); receipt.addProperty("kind", "human_reconciliation"); receipt.addProperty("source", "panel");
        receipt.addProperty("note", note);
        if (resolution != null && !resolution.isEmpty()) receipt.addProperty("resolution", resolution);
        receipt.addProperty("uncertainAction", uncertain); receipt.add("page", scene);
        addReceipt(receipt);
        pauseReason = ""; uncertain = ""; token = ""; loginAnchor = ""; pauseKind = ""; unverifiedSelector = ""; blockCode = "";
        // unconfirmedClick 不在这里清：同 resume——那一下业务没确认的点击留下的回执，不能再挡住下一下
    }

    /** 当前页的一次探测；正在跳转时（文档换了之类）有上限地再探，到上限还探不到就报「页面正在跳转」 */
    private JsonObject stableScene() throws IOException {
        JsonObject last = null; String failure = "";
        long end = System.nanoTime() + 3_000_000_000L;
        do {
            try { return probe("", "", false); }
            catch (IOException navigating) {
                if (!BrowserWait.navigating(navigating.getMessage())) throw navigating;
                last = null; failure = navigating.getMessage();
            }
            ArtifactVerifier.pause(100);
        } while (System.nanoTime() < end);
        throw new IOException("页面正在跳转，还没稳下来：" + failure);
    }

    JsonObject probe(String selector, String frame, boolean interactive) throws IOException {
        return object(session.inspect(script(frame, selector, interactive, "return info;")));
    }

    /**
     * 这次调用要不要按「文档代次 + 目标指纹」判观察过没过期（tools.json 的 browser.scopedPageVersion）：
     * {@link BrowserSession} 在调用进来时按会话的配置设上、出去时清掉。探针脚本据此决定带选择器的探测要不要把目标指纹接在
     * pageVersion 后面——页面里和 Java 这边是同一个口径：谁拿探测到的 pageVersion 去页面上比（翻页点击之前那道核对）都对得上
     */
    private static final ThreadLocal<Boolean> SCOPED_VERSION = new ThreadLocal<Boolean>();

    static void scopedPageVersion(boolean scoped) {
        if (scoped) SCOPED_VERSION.set(Boolean.TRUE);
        else SCOPED_VERSION.remove();
    }

    static boolean scopedPageVersion() { return Boolean.TRUE.equals(SCOPED_VERSION.get()); }

    /**
     * 到指定的 frame 文档里探测（ref 动作的回执可能在它所在的 iframe 里）。
     * 跨进程 iframe 有自己的会话，直接在它里面求值；进程内 frame 借它的 iframe 元素对象
     * （this.contentDocument 就是 frame 当前的文档，frame 导航后也跟得上），跨域进不去就报错。
     * 跨进程 iframe 里再嵌的进程内 iframe 跟外层共用会话，但文档是自己的：直接在那个会话上求值会跑进外层的根文档，
     * 所以它也走 iframe 元素对象，只是查元素要用它所在的那个会话。
     */
    JsonObject probeIn(AccessibilitySnapshot.Frame frame, String selector, boolean interactive) throws IOException {
        if (frame.sessionId != null && frame.sessionRoot) {
            JsonObject params = new JsonObject();
            params.addProperty("expression", script("", selector, interactive, "return info;"));
            params.addProperty("returnByValue", true);
            JsonObject r = session.cmdInFrame(frame.sessionId, "Runtime.evaluate", params);
            if (r.has("exceptionDetails")) throw new IOException("JS 异常: " + text(r.getAsJsonObject("exceptionDetails"), "text"));
            return object(r.has("result") ? r.getAsJsonObject("result").get("value") : null);
        }
        String owner = session.frameOwnerObject(frame.sessionId, frame.frameId);
        JsonObject wrapped = session.callOn("minion-probe", frame.sessionId, owner,
                "function(sel){" + ownerDocumentScript() + core(null, interactive, "", scopedPageVersion()) + "return {info:info};}", selector.isEmpty() ? "" : selector);
        return wrapped.has("info") && wrapped.get("info").isJsonObject() ? wrapped.getAsJsonObject("info") : new JsonObject();
    }

    JsonObject waitFor(String selector, String frame, boolean interactive, int timeout) throws IOException {
        long end = deadline(timeout); JsonObject last = null;
        do {
            session.checkWait(false);   // 还在等目标，动作没有发出
            last = probeAcrossNavigation(selector, frame, interactive);
            if (last != null) {
                if (bool(last, "authRequired")) { pause("检测到可见登录/验证码控件，需要人工接管", null, PAUSE_LOGIN); throw new IOException(state().toString()); }
                if (bool(last, interactive ? "interactive" : "visible")) return last;
            }
            ArtifactVerifier.pause(100);
        } while (System.nanoTime() < end);
        throw new IOException("等待真正可见/可交互元素超时: " + last);
    }

    /**
     * 一次探测。导航中途的报错（文档换了、执行上下文没了、旧的节点对象找不到了）不当失败，回 null，调用方接着等到超时
     * （内网浏览器方案 BR6：点了菜单整页跳走之后接着等新页面上的元素；以前这里把浏览器的那句报错原样抛出去）。
     */
    private JsonObject probeAcrossNavigation(String selector, String frame, boolean interactive) throws IOException {
        try { return probe(selector, frame, interactive); }
        catch (IOException navigating) {
            if (!BrowserWait.navigating(navigating.getMessage())) throw navigating;
            return null;
        }
    }

    /** 一次等待里「这一轮怎么探」和「算不算等到了」（内网浏览器方案 BR6） */
    private interface Scene { JsonObject read() throws IOException; }
    private interface Until {
        boolean met(JsonObject scene) throws IOException;
        /** 超时的时候：现在是什么样（写进报错） */
        String still(JsonObject scene);
    }

    /**
     * 等待类动作共用的轮询：每 100 ms 探一次，等到条件成立就回这一轮的探测结果（带 action / status / elapsedMs）。
     * 等出现的动作（stopOnLogin）在条件还没成立时看到可见的登录/验证码控件，就像 wait 一样立刻暂停会话；导航中途的报错不当失败。
     * 超时是普通的失败，不暂停。
     */
    private JsonObject poll(Scene scene, Until until, boolean stopOnLogin, int timeout, String action, String what) throws IOException {
        long start = System.nanoTime(), end = deadline(timeout);
        JsonObject last = null; String failure = "";
        do {
            session.checkWait(false);   // 等待类动作是只读的：被中止、被接管就停，什么都没发出
            try {
                last = scene.read(); failure = "";
                if (until.met(last)) {
                    last.addProperty("action", action); last.addProperty("status", "passed");
                    last.addProperty("elapsedMs", (System.nanoTime() - start) / 1000000L);
                    return last;
                }
                // 暂停记在会话当前页签的那一份上：这个 this 可能是连接之前取到的空壳（还没有页签时的那一个）
                if (stopOnLogin && bool(last, "authRequired")) {
                    session.reliability().pause("检测到可见登录/验证码控件，需要人工接管", null, PAUSE_LOGIN);
                    throw new IOException(session.reliability().state().toString());
                }
            } catch (IOException e) {
                if (!BrowserWait.navigating(e.getMessage())) throw e;
                failure = e.getMessage();
            }
            ArtifactVerifier.pause(100);
        } while (System.nanoTime() < end);
        throw new IOException("等待超时（" + timeout + " ms）：" + what + (last == null ? "；页面一直在导航中（" + failure + "）"
                : "；" + until.still(last) + "；当前页面 " + text(last, "url") + (text(last, "title").isEmpty() ? "" : "（" + text(last, "title") + "）")));
    }

    /** 等待类动作的探测：脚本主体 + 这一种等待回的那一段（{@link BrowserWait}） */
    private JsonObject waitScene(String selector, String frame, String body) throws IOException {
        return object(session.inspect(script(frame, selector, false, body)));
    }

    /**
     * 等待类动作（内网浏览器方案 BR6）：wait_text（等文字出现，gone=true 等它消失）、wait_url（等地址包含 / 正则匹配，gone=true 等它不再匹配）、
     * wait_gone（等 selector 从页面上消失），以及 wait / wait_selector 带了 state（visible / enabled / gone）的时候。
     * 不带 state 的 wait / wait_selector 还是 {@link #waitFor} 原来的行为。
     */
    JsonObject waitAction(String action, JsonObject args) throws IOException {
        assertAutomaticAllowed();
        final String selector = text(args, "selector"), frame = text(args, "frameSelector"), value = text(args, "value");
        final int timeout = Math.max(100, Math.min(integer(args, "timeoutMs", defaultTimeoutMs()), 60000));
        final boolean gone = bool(args, "gone");
        String state = BrowserWait.state(args);
        JsonObject out;
        if ("wait_url".equals(action)) {
            final Pattern regex = BrowserWait.urlPattern(value, bool(args, "regex"));
            out = poll(() -> waitScene("", frame, BrowserWait.URL_BODY), new Until() {
                @Override public boolean met(JsonObject scene) { return BrowserWait.urlMatches(text(scene, "url"), value, regex) != gone; }
                @Override public String still(JsonObject scene) { return (gone ? "地址一直是 " : "地址里没有它，现在是 ") + text(scene, "url"); }
            }, false, timeout, action, "地址" + (gone ? "不再" : "") + (regex == null ? "包含「" + value + "」" : "匹配正则「" + value + "」"));
        } else if ("wait_text".equals(action)) {
            if (value.isEmpty()) throw new IOException("wait_text 需要 value：要等的文字（gone=true 是等它消失）");
            out = poll(() -> waitScene("", frame, BrowserWait.textBody(value)), new Until() {
                @Override public boolean met(JsonObject scene) { return bool(scene, "found") != gone; }
                @Override public String still(JsonObject scene) { return gone ? "页面上的「" + value + "」一直在" : "页面上一直没有出现「" + value + "」"; }
            }, !gone, timeout, action, "页面文字" + (gone ? "里消失「" : "里出现「") + value + "」");
        } else if ("wait_gone".equals(action) || "gone".equals(state)) {
            // selector 为空的在工具层就挡掉了（「需要 selector 参数」），走到这里的一定有
            out = poll(() -> waitScene(selector, frame, BrowserWait.GONE_BODY), new Until() {
                @Override public boolean met(JsonObject scene) { return integer(scene, "shown", 0) == 0; }
                @Override public String still(JsonObject scene) {
                    return selector + " 还在页面上（匹配 " + integer(scene, "matches", 0) + " 个，看得见 " + integer(scene, "shown", 0) + " 个）"
                            + (bool(scene, "authRequired") ? "，页面有可见的登录/验证码控件" : "");
                }
            }, false, timeout, action, selector + " 从页面上消失");
        } else if ("visible".equals(state) || "enabled".equals(state)) {
            if (selector.isEmpty()) throw new IOException(action + " 需要 selector 参数");
            final boolean enabled = "enabled".equals(state);
            out = poll(() -> probe(selector, frame, false), new Until() {
                @Override public boolean met(JsonObject scene) { return bool(scene, "visible") && (!enabled || !bool(scene, "disabled")); }
                @Override public String still(JsonObject scene) {
                    return selector + " 现在是 visible=" + bool(scene, "visible") + " disabled=" + bool(scene, "disabled")
                            + (bool(scene, "authRequired") ? "，页面有可见的登录/验证码控件" : "");
                }
            }, true, timeout, action, selector + " 变成 " + state);
        } else throw new IOException("未知等待动作: " + action);
        if ("wait_url".equals(action) || "wait_text".equals(action)) { out.addProperty("value", value); out.addProperty("gone", gone); }
        if (!state.isEmpty()) out.addProperty("state", state);
        return out;
    }

    JsonObject act(String action, JsonObject args) throws IOException { return act(action, args, -1); }

    /**
     * 定位预算与回执预算分开的 act：locatorBudgetMs 是工具层按「显式 timeoutMs > 站点档案 timeouts > 快超时统一默认」算好的定位预算
     * （负值表示用 {@link #defaultTimeoutMs()}）。模型没显式传 timeoutMs 时，发出去之后等回执 / 弹窗恢复的预算仍是 10000ms，不被定位短超时缩掉。
     */
    JsonObject act(String action, JsonObject args, int locatorBudgetMs) throws IOException { return act(action, args, locatorBudgetMs, null); }

    /**
     * 带一段「发出前一刻」回调的 act：定位等到了、写前预检都过了，真正把动作发到页面上之前运行它一次（业务回执在这里取事件游标，
     * 定位等待和预检期间页面自己的后台轮询就不混进这一次的候选）。动作没发出去（写前被拒、回执已经满足）时不运行；
     * 回调抛出的 RuntimeException 不往外传，不拦动作。
     */
    JsonObject act(String action, JsonObject args, int locatorBudgetMs, Runnable beforeDispatch) throws IOException {
        assertAutomaticAllowed();
        String selector = text(args, "selector"), frame = text(args, "frameSelector");
        boolean explicitTimeout = args.has("timeoutMs") && args.get("timeoutMs").isJsonPrimitive();
        int timeout = explicitTimeout ? integer(args, "timeoutMs", 10000)
                : (locatorBudgetMs >= 100 ? locatorBudgetMs : defaultTimeoutMs());
        int receiptWaitMs = explicitTimeout ? timeout : 10000;
        JsonObject before;
        try { before = waitFor(selector, frame, true, timeout); }
        catch (IOException notReady) { throw new BrowserSession.NotDispatched(notReady.getMessage()); }   // 目标没等到 / 登录控件拦下 / 被中止：动作还没发出去
        // 这一段（到下面「发送前上锁」之前）都是写前预检：拒绝一律带 NotDispatched
        String expected = text(args, "expectedVersion");
        if ("click".equals(action) && expected.isEmpty()) throw new BrowserSession.NotDispatched("click 需要 status/wait 返回的 expectedVersion 和 receiptSelector；未执行");
        if (!expected.isEmpty() && !sameObservation(expected, before)) throw new BrowserSession.StaleObservation("stale_page: 页面版本改变，请重新观察；未执行");
        if (BrowserSession.FORM_ACTIONS.contains(action)) { runBeforeDispatch(beforeDispatch); return formAction(action, args, before, timeout); }
        // type 的 mode / submit（2026-12-20 对标优化）：写法不对在动任何东西之前拒绝；日期 / 时间框只能整段替换
        boolean appending = false, submitting = false;
        if ("type".equals(action)) {
            String mode = BrowserSession.typeMode(args);
            if (mode == null) throw new BrowserSession.NotDispatched("type 的 mode 只能是 replace（整段换掉，默认）或 append（接在已有内容后面）；未执行");
            appending = "append".equals(mode);
            if (appending && BrowserForm.isDateType(text(before, "inputType")))
                throw new BrowserSession.NotDispatched("日期 / 时间框的值是整体的，只能整段替换（不带 mode 或 mode=replace）；未执行");
            submitting = BrowserSession.submits(args);
        }
        if ("type".equals(action) && BrowserForm.isDateType(text(before, "inputType"))) {
            // 格式不对的日期浏览器会静默清空：发出去之前就拦下
            try { BrowserForm.checkDate(text(before, "inputType"), text(args, "value")); }
            catch (IOException badDate) { throw new BrowserSession.NotDispatched(badDate.getMessage()); }
        }
        String receiptSelector = text(args, "receiptSelector");
        if ("click".equals(action)) {
            // 在新窗口打开的链接 / 表单：这里的点击是脚本点击（e.click()），点了也不会有反应。动作还没发出去，明确说清楚（内网浏览器方案 BR4）
            String newWindow = session.newWindowTarget(selector, frame);
            if (!newWindow.isEmpty()) throw new BrowserSession.NotDispatched("这个链接会在新窗口打开（target=_blank）：" + newWindow
                    + "。选择器 click 是脚本点击，带不动新窗口；未执行。请改用 ax_snapshot + ax_click（原生点击）");
            if (receiptSelector.isEmpty()) throw new BrowserSession.NotDispatched("click 必须指定动作后 receiptSelector，禁止无回执提交");
            JsonObject prior = probe(receiptSelector, frame, false);
            boolean holds = matches(prior, text(args, "receiptText"));
            // 回执还在，但它可能是严格模式那次业务没确认的点击留下的（unconfirmedClick）：人核对恢复之后，同一个目标、同一个回执条件、
            // 页面和目标一点没变时，这一下照常发出；回执已经不在了，那一次的机会也就作废
            if (holds && !leftByUnconfirmedClick(selector, "", frame, receiptSelector, text(args, "receiptText"), before)) {
                unverifiedSelector = "";
                JsonObject out = new JsonObject(); out.addProperty("status", "already_satisfied");
                out.addProperty("actionExecuted", false); out.add("receipt", prior); return out;
            }
            if (!holds) leftByUnconfirmedClick(selector, "", frame, receiptSelector, text(args, "receiptText"), before);
            // 上一次点击已经执行、回执还没核实，而页面和目标一点没变：同一下不重放（回执出来过、页面变过就不算重放）
            if (selector.equals(unverifiedSelector) && unverifiedVersionKey(before).equals(unverifiedPageVersion))
                throw new BrowserSession.NotDispatched("上一次对 " + selector + " 的点击已经执行、回执还没有核实（executed_receipt_unverified）；"
                        + "这次没有再点。先观察核对（BrowserAction status / ax_snapshot），不要重放");
        }
        String operation;
        if ("click".equals(action)) operation = "e.click();";
        else if ("type".equals(action) && appending) operation = "var ce=!!(e.isContentEditable||e.getAttribute('contenteditable')!==null);e.focus();"
                // append：contenteditable 把选区折叠到末尾、由调用方接着用原生 insertText 接在后面；输入框直接把新文字接在原值后面
                + "if(ce){var sw=d.defaultView.getSelection();if(sw){var rg=d.createRange();rg.selectNodeContents(e);rg.collapse(false);sw.removeAllRanges();sw.addRange(rg);}"
                + "return {executed:true,contentEditable:true,before:String(e.textContent||'').slice(-300)};}"
                + "var pd=Object.getOwnPropertyDescriptor(Object.getPrototypeOf(e),'value');var nv=String(e.value==null?'':e.value)+"+js(text(args,"value"))+";if(pd&&pd.set)pd.set.call(e,nv);else e.value=nv;"
                + "e.dispatchEvent(new d.defaultView.Event('input',{bubbles:true}));e.dispatchEvent(new d.defaultView.Event('change',{bubbles:true}));";
        // contenteditable 先全选内容、由调用方接着用原生 insertText 换掉整段文字（脚本只挂得上属性、写不进文字——BR5 修的 bug）
        else if ("type".equals(action)) operation = "var ce=!!(e.isContentEditable||e.getAttribute('contenteditable')!==null);e.focus();"
                + "if(ce){var sw=d.defaultView.getSelection();if(sw&&sw.selectAllChildren)sw.selectAllChildren(e);return {executed:true,contentEditable:true,before:String(e.textContent||'').slice(0,300)};}"
                + "var pd=Object.getOwnPropertyDescriptor(Object.getPrototypeOf(e),'value');if(pd&&pd.set)pd.set.call(e,"+js(text(args,"value"))+");else e.value="+js(text(args,"value"))+";e.dispatchEvent(new d.defaultView.Event('input',{bubbles:true}));e.dispatchEvent(new d.defaultView.Event('change',{bubbles:true}));";
        else if ("select".equals(action)) operation = "if(e.tagName!=='SELECT')throw Error('不是select控件');e.value="+js(text(args,"value"))+";if(e.value!=="+js(text(args,"value"))+")throw Error('选项不存在');e.dispatchEvent(new d.defaultView.Event('change',{bubbles:true}));";
        else throw new IOException("未知语义动作");
        // 在发送前上锁，即使 CDP 响应丢失，也绝不自动再次提交。
        uncertain = UUID.randomUUID().toString() + ":" + action + ":" + selector;
        if ("click".equals(action)) noteClickDispatched(selector, "", frame, receiptSelector, text(args, "receiptText"), before);
        int dialogMark = session.dialogMark();
        BrowserSession.PopupWatch popupWatch = "click".equals(action) ? session.beforeClick() : null;   // 之后据此认出新窗口 / 被拦的 window.open
        BrowserAgentActionHub.Action cursorWas = session.cursorBegin(action);
        cursorAimAtElement(frame, before);
        runBeforeDispatch(beforeDispatch);
        try {
            JsonObject result = object(session.inspect(script(frame, selector, true,
                    "if(!info.interactive||info.authRequired)throw Error('元素不可交互或登录失效');"
                    + dispatchGuard(before)
                    + operation + "return {executed:true,before:info};")));
            if (result.has("refused")) {
                // 页面里的最后一道核对没过、脚本在发动作之前就返回了（browser.scopedPageVersion）：动作没有发出。
                // 按「绑定的是过期观察」处理——没执行、不挂闩锁、可以受控重观察
                throw new BrowserSession.StaleObservation(text(result, "refused") + ": 发动作之前文档 / 目标变了（或者目标不再唯一），请重新观察；未执行");
            }
            if (!bool(result, "executed")) throw new IOException("动作未收到明确执行回执");
            JsonObject finished = null;
            if ("type".equals(action) && !bool(result, "contentEditable"))
                session.cursor().status(BrowserAgentActionEvent.PHASE_TYPING, "输入");   // 脚本写进去的；contenteditable 那条走 session.insertText
            if ("type".equals(action) && bool(result, "contentEditable")) {
                session.insertText(text(args, "value"));   // 整段内容换成要写的文字（isTrusted 的 input 事件）；append 时接在后面
                if (appending) {
                    // 接上去之后核对结尾：「原内容的最后 300 字 + 新文字」要原样在末尾（原内容再长也不用整段传回来）
                    String tail = text(result, "before") + text(args, "value");
                    finished = run(frame, selector, "appendFinish", tail.substring(Math.max(0, tail.length() - 400)), "");
                } else finished = run(frame, selector, "typeFinish", text(args, "value"), "");
                if (!bool(finished, "executed") || (text(args, "value").trim().length() > 0 && text(finished, "value").trim().isEmpty()))
                    throw new BrowserSession.FormFailure("文字没有写进这块可编辑区域（回读是空的）；只试了一次，没有重试");
            }
            // submit=true：输完按一次回车。回车可能提交表单，所以 BrowserActionTool.isHighRisk 对它和 press_key Enter 一样要确认
            if (submitting) session.pressEnterOnCurrentTab();
            JsonObject after;
            if ("click".equals(action)) after = waitReceipt(receiptSelector, frame, text(args, "receiptText"), receiptWaitMs);
            else after = probe(selector, frame, false);
            JsonObject receipt = new JsonObject(); receipt.addProperty("status", "passed"); receipt.addProperty("action", action);
            receipt.addProperty("selector", selector);
            if ("type".equals(action)) { receipt.addProperty("mode", appending ? "append" : "replace"); receipt.addProperty("submitted", submitting); }
            receipt.add("before", before); receipt.add("after", after);
            // 回读（BR5）：type / select 把值带回去；页面改写过输入的内容时标出来
            if (finished != null) { receipt.addProperty("value", text(finished, "value")); receipt.addProperty("matchesValue", bool(finished, "matches")); }
            else if ("type".equals(action) || "select".equals(action)) receipt.addProperty("value", text(after, "value"));
            if (("type".equals(action) || "select".equals(action)) && !text(after, "inputType").isEmpty()) receipt.addProperty("inputType", text(after, "inputType"));
            receipt.addProperty("observedAt", System.currentTimeMillis());
            session.notePopups(popupWatch, receipt, false);   // 开没开新窗口、有没有 window.open 被拦
            JsonArray dialogs = session.dialogsSince(dialogMark);
            if (dialogs.size() > 0) receipt.add("dialogsHandled", dialogs);   // 策略是 accept / dismiss 时这次动作里替用户处理掉的弹窗
            session.markFocusStale();
            session.broadcastActivity(BrowserActivity.fromSelectorProbe(action, before, selector, session.currentTabId()));
            addReceipt(receipt); uncertain = ""; unverifiedSelector = "";
            session.cursor().result(true, false, BrowserSession.CURSOR_VERIFIED);
            return receipt;
        } catch (ReceiptTimeout receiptTimeout) {
            // 回执在限时内没等到。browser.receiptTimeoutPause=false（默认）：普通点击按「已执行、回执未核实」返回，不挂暂停；
            // 危险点击（命中危险字样 / 选择器、清单写错）和开着旧口径的照旧暂停、等人工核对——不替用户猜
            BrowserPolicy danger = session.dangerPolicy();
            boolean soft = !session.cfg().receiptTimeoutPause && "click".equals(action)
                    && danger.dangerProblem().isEmpty() && danger.dangerousSelectors().isEmpty() && !danger.textMatches(text(before, "text"));
            if (!soft) {
                pause("动作后回执等待超时，结果不确定，禁止重试；请人工核对页面/服务端回执: " + receiptTimeout.getMessage());
                session.cursor().result(false, false, BrowserSession.CURSOR_UNCERTAIN);
                throw new IOException(state().toString(), receiptTimeout);
            }
            uncertain = "";
            unverifiedSelector = selector; unverifiedPageVersion = unverifiedVersionKey(before);
            JsonObject receipt = new JsonObject(); receipt.addProperty("status", "executed_receipt_unverified");
            receipt.addProperty("action", action); receipt.addProperty("selector", selector); receipt.addProperty("actionExecuted", true);
            receipt.addProperty("needsVerification", true);
            receipt.add("before", before);
            if (receiptTimeout.last != null) receipt.add("receiptSeen", receiptTimeout.last);
            receipt.addProperty("observedAt", System.currentTimeMillis());
            receipt.addProperty("hint", "点击已经发出（页面给了执行回执），但回执没有在限时内出现：先重新观察（BrowserAction status / ax_snapshot）核对结果，不要直接重放");
            addReceipt(receipt);
            session.markFocusStale();
            session.cursor().result(false, false, BrowserSession.CURSOR_UNVERIFIED);
            return receipt;
        } catch (CdpClient.DialogInterrupted opened) {
            // 动作已经发出去了（上面那句 evaluate 里的 e.click()）：页面停在它自己弹出的对话框上。不算「结果不确定」，
            // 记下来，不确定闩锁先留着，等 dialog_accept / dialog_dismiss 之后接着核对回执（BrowserSession.resumeInterrupted）
            session.noteInterrupted(action, args, receiptSelector, frame, receiptWaitMs, opened);
            session.cursor().result(false, false, BrowserSession.CURSOR_DIALOG);
            return BrowserSession.waitingForDialog(opened.dialog, "selector_" + action);
        } catch (BrowserSession.DialogPending stuck) {
            // 动作发出去了、核对回执时又弹出别的对话框：同上
            session.noteInterrupted(action, args, receiptSelector, frame, receiptWaitMs,
                    new CdpClient.DialogInterrupted("", stuck.dialog, -1, ""));
            session.cursor().result(false, false, BrowserSession.CURSOR_DIALOG);
            return BrowserSession.waitingForDialog(stuck.dialog, "selector_" + action);
        } catch (BrowserSession.FormFailure known) {
            uncertain = "";
            session.cursor().result(false, true, "未达成");   // 原因里可能带着页面上的文字，不往外带
            throw known;   // 结果是明确的（文字没写进去）：不暂停、不重试
        } catch (IOException e) {
            pause("动作结果不确定，禁止重试；请人工核对页面/服务端回执: " + e.getMessage());
            session.cursor().result(false, false, BrowserSession.CURSOR_UNCERTAIN);
            throw new IOException(state().toString(), e);
        } finally {
            session.cursorEnd(cursorWas);
        }
    }

    /** 在选择器选中的元素上跑页面里那段表单函数（BrowserForm.FN）的某一步，按值返回 */
    private JsonObject run(String frame, String selector, String what, String... args) throws IOException {
        return object(session.inspect(BrowserForm.script(frame, selector, false, what,
                args.length > 0 ? args[0] : "", args.length > 1 ? args[1] : "")));
    }

    /** 发出前一刻的那段回调（业务回执在这里取事件游标）：它自己出错不往外传，不拦住已经过了写前预检的动作 */
    private static void runBeforeDispatch(Runnable beforeDispatch) {
        if (beforeDispatch == null) return;
        try { beforeDispatch.run(); } catch (RuntimeException callbackFailed) { /* 游标读不出来不算动作的错 */ }
    }

    /**
     * 可视化光标（2026-12-23）：选择器路径的动作是脚本做的，没有真实的计划点。目标框拿得到就报框中心的估算点
     * （RECT_CENTER_ESTIMATE，不是精确计划坐标）；目标在子 frame 里时，页面上量到的框是那个 frame 自己的坐标，
     * 换算不成主视口的，不带坐标；没有框也不带。原生鼠标的点击（clickCenter / clickAt）报的是真实计划点，不在这里。
     */
    private void cursorAimAtElement(String frame, JsonObject before) {
        if (before == null || !frame.isEmpty() || !hasRect(before)) return;
        JsonObject rect = before.getAsJsonObject("rect");
        double cx = rect.get("x").getAsDouble() + rect.get("width").getAsDouble() / 2;
        double cy = rect.get("y").getAsDouble() + rect.get("height").getAsDouble() / 2;
        session.noteCursorCss(cx, cy);
        session.cursor().aim(cx, cy, BrowserAgentActionEvent.RECT_CENTER_ESTIMATE);
    }

    private static boolean hasRect(JsonObject o) {
        return o.has("rect") && o.get("rect").isJsonObject() && o.getAsJsonObject("rect").get("width").getAsDouble() > 0
                && o.getAsJsonObject("rect").get("height").getAsDouble() > 0;
    }

    private static void clickCenter(BrowserSession session, JsonObject o) throws IOException {
        JsonObject rect = o.getAsJsonObject("rect");
        session.clickAt(rect.get("x").getAsDouble() + rect.get("width").getAsDouble() / 2, rect.get("y").getAsDouble() + rect.get("height").getAsDouble() / 2);
    }

    private static String describe(JsonObject toggle) {
        String role = text(toggle, "role"), type = text(toggle, "type");
        return text(toggle, "tag") + (role.isEmpty() ? "" : " role=" + role) + (type.isEmpty() ? "" : " type=" + type);
    }

    /**
     * 选择器路径的富表单动作（内网浏览器方案 BR5）：页面里的操作都走 {@link BrowserForm#FN} 那一段函数。自定义下拉的展开、点选，
     * 以及复选框的点击，在主文档里拿得到位置、命中测试过得去就用原生鼠标，否则脚本 click（子 frame 的坐标要换算，不发原生鼠标）。
     * before 为 null = 没有目标（只有 press_key 可以：按键发给当前聚焦的元素）。
     */
    /** 软降级防重放比对键：scopedPageVersion 开着时按文档代次 + 目标指纹（不受动态页全量 rev 变化干扰）；关着时回整串 pageVersion */
    private String unverifiedVersionKey(JsonObject before) {
        if (session.cfg().scopedPageVersion && !text(before, "docEpoch").isEmpty())
            return "doc:" + text(before, "docEpoch") + "|" + text(before, "targetStamp");
        return "pv:" + text(before, "pageVersion");
    }

    JsonObject formAction(String action, JsonObject args, JsonObject before, int timeout) throws IOException {
        assertAutomaticAllowed();
        String selector = before == null ? "" : text(args, "selector"), frame = before == null ? "" : text(args, "frameSelector");
        // 这一段（到下面上不确定闩锁之前）都是写前预检：拒绝一律带 NotDispatched，动作还没发出去
        if (before == null && !"press_key".equals(action)) throw new BrowserSession.NotDispatched(action + " 需要 selector 参数");
        String value = text(args, "value");
        int index = integer(args, "index", 0);
        boolean want = "check".equals(action);
        BrowserKeys.Press press = "press_key".equals(action) ? BrowserKeys.parse(text(args, "key"), text(args, "modifiers")) : null;   // 不认识的按键：还没发出去就报错
        if (want || "uncheck".equals(action)) {
            JsonObject toggle = run(frame, selector, "toggle");
            if (!bool(toggle, "executed")) throw new BrowserSession.NotDispatched("这个元素不是复选框 / 单选框（" + describe(toggle) + "）；未执行");
            if (!want && bool(toggle, "radio")) throw new BrowserSession.NotDispatched("单选框取消不了勾选；要换选项请对另一个单选框 check；未执行");
            if (bool(toggle, "checked") == want) {   // 已经是想要的状态：不点
                JsonObject out = new JsonObject();
                out.addProperty("status", "already_satisfied"); out.addProperty("actionExecuted", false);
                out.addProperty("action", action); out.addProperty("selector", selector); out.addProperty("checked", want);
                return out;
            }
        }
        List<BrowserForm.Option> nativeOptions = null;
        BrowserForm.Pick nativePick = null;
        if ("select_option".equals(action)) {
            JsonObject element = run(frame, selector, "kind");
            if (!bool(element, "select") && !bool(element, "marked") && !bool(args, "custom"))
                throw new BrowserSession.NotDispatched("这个元素不是原生 select，也不带下拉语义（没有 aria-haspopup / aria-expanded / role=combobox，"
                        + "class 里也没有 select / dropdown / picker / combo）；确定它是自定义下拉就带 custom=true；未执行");
            if (bool(element, "select")) {   // 原生 select 的选项现成就有：找不到就什么都还没发出去
                nativeOptions = BrowserForm.options(run(frame, selector, "nativeOptions"));
                nativePick = BrowserForm.pick(nativeOptions, value, index);
                if (nativeOptions.get(nativePick.at).disabled)
                    throw new BrowserSession.NotDispatched("选项「" + nativeOptions.get(nativePick.at).text + "」是禁用的；没有点它");
            }
        }
        int dialogMark = session.dialogMark();
        BrowserAgentActionHub.Action cursorWas = session.cursorBegin(action);
        cursorAimAtElement(frame, before);
        // 发键路径的不确定窗口只在真正 dispatchKey 之前开启（见下面 press != null 分支）；
        // 其余表单动作保持原来的边界（它们从第一步就会改页面）。
        if (press == null) uncertain = UUID.randomUUID().toString() + ":" + action + ":" + selector;
        boolean keyAttempted = false;
        try {
            JsonObject done = new JsonObject();
            if (press != null) {
                if (!selector.isEmpty() && !bool(run(frame, selector, "focus"), "focused"))
                    throw new BrowserSession.NotDispatched("聚焦不到这个元素，按键没有发出去；未执行");
                if (BrowserActionTool.enterExemptionFor(args)) {
                    // 阶段二：免确认放行之后，发键之前再按活 DOM 复核真实落焦元素（防快照后焦点漂移，TOCTOU）
                    try {
                        JsonObject active = before == null ? run(frame, "", "active") : null;
                        if (active == null) active = run(frame, "", "active");
                        BrowserActionTool.verifyLiveEnter(active, session.dangerPolicyForUrl(session.currentPageUrl()));
                    } catch (BrowserSession.EnterReviewFailure review) {
                        throw review;
                    } catch (IOException | RuntimeException probeFailure) {
                        String detail = probeFailure.getMessage() == null || probeFailure.getMessage().isEmpty()
                                ? probeFailure.getClass().getSimpleName() : probeFailure.getMessage();
                        throw new BrowserSession.EnterReviewFailure("实时焦点复核探针失败，已阻止免确认回车：" + detail);
                    }
                } else if (before == null) {
                    run(frame, "", "active");   // 没有目标：先看一眼现在聚焦的是谁（顺带把连接建起来）
                }
                keyAttempted = true;
                uncertain = UUID.randomUUID().toString() + ":" + action + ":" + selector;
                session.dispatchKey(press);
                done = BrowserSession.keyReceipt(press, run(frame, "", "active"));
            } else if ("clear".equals(action)) {
                done = run(frame, selector, "clear");
                if (!bool(done, "executed")) throw new BrowserSession.FormFailure("清空之后值还是「" + text(done, "value") + "」（页面可能不让清空）；只试了一次，没有重试");
                done.remove("executed"); done.addProperty("cleared", true); done.addProperty("input", "js");
            } else if (want || "uncheck".equals(action)) {
                JsonObject element = run(frame, selector, "kind");
                if (frame.isEmpty() && bool(element, "hit") && hasRect(element)) { clickCenter(session, element); done.addProperty("input", "native"); }
                else {
                    session.inspect(script(frame, selector, true, "e.click();return {executed:true};"));
                    done.addProperty("input", "js");
                }
                JsonObject after = run(frame, selector, "toggle");
                if (bool(after, "checked") != want)
                    throw new BrowserSession.FormFailure("点了之后" + (want ? "没有勾上" : "没有取消勾选") + "（页面可能拦下了点击，或是要先展开的自定义控件）；只点了一次，没有重试");
                done.addProperty("checked", want);
                done.addProperty("changed", true);
                done.addProperty("toggle", bool(after, "native") ? "native" : "aria");
            } else {
                JsonObject element = run(frame, selector, "kind");
                if (nativePick != null) {
                    BrowserForm.Option chosen = nativeOptions.get(nativePick.at);
                    done = run(frame, selector, "nativeSet", String.valueOf(nativePick.at));
                    if (!bool(done, "executed")) throw new BrowserSession.FormFailure("原生下拉没有接受第 " + chosen.index + " 个选项；没有改成别的选项");
                    done.remove("executed");
                    done.addProperty("kind", "native_select"); done.addProperty("input", "js"); done.addProperty("matchedBy", nativePick.by);
                } else {
                    String nonce = UUID.randomUUID().toString(), expandInput = "js";
                    // aria-expanded=true 是已经开着：不再点（点了反而是收起）；没报 expanded 的一律点一下
                    boolean open = bool(element, "expanded");
                    if (!open) {
                        run(frame, selector, "tag", "", nonce);   // 展开之前：把现在看得见的 li / dd 打上记号
                        if (frame.isEmpty() && bool(element, "hit") && hasRect(element)) { clickCenter(session, element); expandInput = "native"; }
                        else session.inspect(script(frame, selector, true, "e.click();return {executed:true};"));
                    }
                    int wait = Math.max(200, Math.min(timeout, BrowserSession.DROPDOWN_WAIT_MS));
                    long end = deadline(wait);
                    List<BrowserForm.Option> options;
                    do {
                        options = BrowserForm.options(run(frame, selector, "options", "", nonce));
                        if (!options.isEmpty()) break;
                        ArtifactVerifier.pause(50);
                    } while (System.nanoTime() < end);
                    if (options.isEmpty())
                        throw new BrowserSession.FormFailure("点了展开，但没有等到选项出现（最多等了 " + wait + " 毫秒；只认 role=option，或者展开之后才出现的 li / dd）；"
                                + "没有点任何选项。这类控件请按「click 展开 → ax_snapshot 取选项 → click 目标」一步步操作");
                    // 找不到要的那一项：结果是明确的（只点了展开），不按「结果不确定」暂停
                    BrowserForm.Pick pick;
                    try { pick = BrowserForm.pick(options, value, index); }
                    catch (IOException notFound) { throw new BrowserSession.FormFailure(notFound.getMessage() + "；只点了展开，没有点任何选项"); }
                    BrowserForm.Option chosen = options.get(pick.at);
                    if (chosen.disabled) throw new BrowserSession.FormFailure("选项「" + chosen.text + "」是禁用的；没有点它");
                    String optionInput = "js";
                    if (frame.isEmpty() && chosen.hit && chosen.width > 0 && chosen.height > 0) {
                        session.clickAt(chosen.x + chosen.width / 2, chosen.y + chosen.height / 2);
                        optionInput = "native";
                    } else {
                        JsonObject clicked = run(frame, selector, "clickAt", String.valueOf(chosen.index), nonce);
                        if (!bool(clicked, "executed"))
                            throw new BrowserSession.FormFailure("选项「" + chosen.text + "」还没点就不在了（列表变了）；没有点任何选项，请重新 ax_snapshot");
                    }
                    JsonObject face = run(frame, selector, "face");
                    done.addProperty("kind", "custom");
                    done.addProperty("input", optionInput);
                    done.addProperty("expandInput", expandInput);
                    done.addProperty("matchedBy", pick.by);
                    JsonObject option = new JsonObject();
                    option.addProperty("text", chosen.text); option.addProperty("value", chosen.value); option.addProperty("index", chosen.index);
                    done.add("option", option);
                    done.addProperty("display", text(face, "display"));
                    if (face.has("expanded") && !face.get("expanded").isJsonNull()) done.addProperty("expanded", bool(face, "expanded"));
                }
            }
            JsonObject after = selector.isEmpty() ? null : probe(selector, frame, false);
            JsonObject receipt = new JsonObject(); receipt.addProperty("status", "passed"); receipt.addProperty("action", action);
            receipt.addProperty("selector", selector);
            for (Map.Entry<String, JsonElement> field : done.entrySet()) receipt.add(field.getKey(), field.getValue());
            if (before != null) receipt.add("before", before);
            if (after != null) receipt.add("after", after);
            receipt.addProperty("observedAt", System.currentTimeMillis());
            JsonArray dialogs = session.dialogsSince(dialogMark);
            if (dialogs.size() > 0) receipt.add("dialogsHandled", dialogs);   // 策略是 accept / dismiss 时这次动作里替用户处理掉的弹窗
            session.markFocusStale();
            session.broadcastActivity(before != null
                    ? BrowserActivity.fromSelectorProbe(action, before, selector, session.currentTabId())
                    : BrowserActivity.page(action, "当前焦点", session.currentTabId()));
            addReceipt(receipt); uncertain = "";
            session.cursor().result(true, false, BrowserSession.CURSOR_VERIFIED);
            return receipt;
        } catch (CdpClient.DialogInterrupted opened) {
            session.noteInterrupted(action, args, "", frame, timeout, opened);
            session.cursor().result(false, false, BrowserSession.CURSOR_DIALOG);
            return BrowserSession.waitingForDialog(opened.dialog, "selector_" + action);
        } catch (BrowserSession.DialogPending stuck) {
            session.noteInterrupted(action, args, "", frame, timeout, new CdpClient.DialogInterrupted("", stuck.dialog, -1, ""));
            session.cursor().result(false, false, BrowserSession.CURSOR_DIALOG);
            return BrowserSession.waitingForDialog(stuck.dialog, "selector_" + action);
        } catch (BrowserSession.FormFailure known) {
            uncertain = "";
            session.cursor().result(false, true, "未达成");   // 含 NotDispatched 的预检拒绝；原因里可能带着页面上的文字，不往外带
            throw known;   // 结果是明确的：不暂停、不重试
        } catch (IOException e) {
            if (press != null && !keyAttempted) {
                uncertain = "";   // 还没走到发键：确定未执行，不挂不确定闩锁
                session.cursor().result(false, true, "未执行");
                throw new BrowserSession.FormFailure("按键没有发出去：" + (e.getMessage() == null ? e.toString() : e.getMessage()));
            }
            pause("动作结果不确定，禁止重试；请人工核对页面/服务端回执: " + e.getMessage());
            session.cursor().result(false, false, BrowserSession.CURSOR_UNCERTAIN);
            throw new IOException(state().toString(), e);
        } finally {
            if (press != null && !keyAttempted) uncertain = "";   // 未走到发键就退出：不留不确定闩锁
            session.cursorEnd(cursorWas);
        }
    }

    /** click 之后的回执：等到真正可见、文字对得上为止；对不上就明确报超时，不当成成功。整页跳走途中接着等（导航中途的报错不当失败） */
    private JsonObject waitReceipt(String receiptSelector, String frame, String receiptText, int timeout) throws IOException {
        long end = deadline(timeout); JsonObject after = null;
        do {
            session.checkWait(true);   // 点击已经发出去了
            after = probeAcrossNavigation(receiptSelector, frame, false);
            if (after != null) {
                if (bool(after, "authRequired")) throw new IOException("动作后登录失效/验证码");
                String landed = BrowserLogin.landedOnLoginPage(after);   // 没有密码框的登录页只凭地址认：不用等到回执超时（内网浏览器方案 BR9）
                if (landed != null) throw new IOException(landed);
                if (matches(after, receiptText)) return after;
            }
            ArtifactVerifier.pause(100);
        } while (System.nanoTime() < end);
        throw new ReceiptTimeout(after);
    }

    /** 动作发出去了、回执在限时内没等到。和别的失败分开：普通点击可以按「已执行、回执未核实」返回（browser.receiptTimeoutPause=false） */
    static final class ReceiptTimeout extends IOException {
        private static final long serialVersionUID = 1L;
        final JsonObject last;
        ReceiptTimeout(JsonObject last) { super("动作后回执等待超时: " + last); this.last = last; }
    }

    void beginUncertain(String action) throws IOException { assertAutomaticAllowed(); uncertain = action + ":" + UUID.randomUUID(); }
    void finishUncertain() { uncertain = ""; }
    void failedUncertain(String reason) { pause(reason); }
    /** 点击马上要发出去了（写前预检都过了）：记下目标、回执条件和那时页面的比对键（{@link #dispatchedClick}） */
    void noteClickDispatched(String selector, String ref, String frame, String receiptSelector, String receiptText, JsonObject before) {
        dispatchedClick = new String[]{selector, ref, frame, receiptSelector, receiptText, unverifiedVersionKey(before)};
    }

    /**
     * 严格模式的业务回执没确认（BrowserActionTool）：按 failedUncertain 暂停；刚发出去的是点击的话，记下它留下的回执条件
     * （{@link #unconfirmedClick}）。选择器点击和 ref 点击各按各的目标认
     */
    void failedUncertainOnReceipt(String reason, String selector, String ref, String frame, String receiptSelector, String receiptText) {
        pause(reason);
        String[] d = dispatchedClick;
        if (d != null && sameClick(d, selector, ref, frame, receiptSelector, receiptText)) unconfirmedClick = d;
    }

    /**
     * 页面上现在成立的那条回执，是不是严格模式那次业务没确认的点击留下的、而且人已经核对恢复过（能走到这里的点击都没被暂停挡着）：
     * 是的话这一次不按「回执已满足」挡下。只对同一个目标、同一个回执条件、页面和目标一点没变的点击成立；
     * 只要点的还是那个目标和回执条件，这次机会问过就没了（回执已经不在了的情形由调用方再问一次，把它作废）
     */
    boolean leftByUnconfirmedClick(String selector, String ref, String frame, String receiptSelector, String receiptText, JsonObject before) {
        String[] u = unconfirmedClick;
        if (u == null || !sameClick(u, selector, ref, frame, receiptSelector, receiptText)) return false;
        unconfirmedClick = null;
        return unverifiedVersionKey(before).equals(u[5]);
    }

    private static boolean sameClick(String[] k, String selector, String ref, String frame, String receiptSelector, String receiptText) {
        return k[0].equals(selector) && k[1].equals(ref) && k[2].equals(frame) && k[3].equals(receiptSelector) && k[4].equals(receiptText);
    }
    /** 没暂停、也没有结果不确定的动作 */
    boolean idle() { return pauseReason.isEmpty() && uncertain.isEmpty(); }
    void addReceipt(JsonObject r) { if (receipts.size() >= 50) receipts.remove(0); receipts.add(r); }

    static boolean matches(JsonObject probe, String expectedText) {
        return probe != null && bool(probe, "visible") && (expectedText.isEmpty() || text(probe,"text").contains(expectedText));
    }

    /** 仅选择一个明确 frame；跨域/OOPIF 不可读时报错，而不是静默操作顶层。 */
    static String documentScript(String frame) {
        StringBuilder out=new StringBuilder(BrowserDom.DEEP_JS).append("var topDoc=document,d=document,frameEl=null;");
        if(frame.isEmpty())return out.toString();
        String[] chain=frame.split("\\s*>>\\s*",-1);
        if(chain.length>8)throw new IllegalArgumentException("iframe 链最多 8 层");
        for(int i=0;i<chain.length;i++) {
            if(chain[i].trim().isEmpty())throw new IllegalArgumentException("iframe 链包含空选择器");
            out.append("var ff").append(i).append("=deepQueryAll(d,").append(js(chain[i])).append(");")
                    .append("if(ff").append(i).append(".length!==1)throw Error('frame必须唯一');")
                    .append("if(!/^(IFRAME|FRAME)$/.test(ff").append(i).append("[0].tagName))throw Error('选择器不是frame');")
                    .append("frameEl=ff").append(i).append("[0];try{d=frameEl.contentDocument;if(!d||!d.documentElement)throw Error('unavailable');}")
                    .append("catch(x){throw Error('跨域或未就绪frame，禁止回退顶层');}");
        }
        return out.toString();
    }

    /** 借 iframe 元素对象调用时的开头：this 是那个元素，它的 contentDocument 就是 frame 当前的文档（frame 导航后也跟得上） */
    private static String ownerDocumentScript() {
        return BrowserDom.DEEP_JS + "var topDoc=document,d=this.contentDocument,frameEl=this;if(!d||!d.documentElement)throw Error('跨域或未就绪frame，禁止回退顶层');";
    }

    static String script(String frame, String selector, boolean interactive, String body) {
        return "(function(){" + documentScript(frame) + core(selector, interactive, body, scopedPageVersion()) + "})()";
    }

    /** 同下，不带目标指纹（pageVersion 和 2.4.40 一模一样） */
    static String core(String selector, boolean interactive, String body) { return core(selector, interactive, body, false); }

    /**
     * 探测脚本主体（文档定位之后）：版本、可见性、命中、登录控件、info 对象，最后拼接调用方给的 body。selector 为 null 时由参数 sel 传入。
     * {@code scoped}（browser.scopedPageVersion）：带选择器、且唯一命中一个元素时，把目标元素的指纹接在 pageVersion 后面
     * （{@code 页面版本#选择器的指纹.目标的指纹}）——模型把它原样当 expectedVersion 传回来，动作前就知道「还是这个页面、还是这个目标」，
     * 页面别处无关的变化（修订号）不再让它对不上；不带选择器的（整页快照）和不唯一的照旧没有指纹
     */
    static String core(String selector, boolean interactive, String body, boolean scoped) {
        String hasSelector = selector == null ? "!!sel" : selector.isEmpty() ? "false" : "true";
        String selectorSource = selector == null ? "sel" : js(selector);
        String versionSuffix = scoped ? "+((e&&" + hasSelector + ")?'#'+stamp(e," + selectorSource + "):'')" : "";
        return "function version(x){if(!x.__minionVersion){x.__minionVersion={id:Date.now()+'-'+Math.random(),rev:0};"
            + "var ob=new x.defaultView.MutationObserver(function(){x.__minionVersion.rev++});ob.observe(x,{subtree:true,childList:true,attributes:true,characterData:true});x.__minionVersion.ob=ob;}"
            + "return x.__minionVersion.id+'|'+x.location.href+'|'+x.__minionVersion.rev;}"
            // 文档代次（文档 id + 地址，不含修订号）和目标元素指纹：页面别处的无关变化不改变它们
            + "function epoch(x){version(x);return x.__minionVersion.id+'|'+x.location.href;}"
            // 目标指纹 = 选择器的指纹 + 目标元素的指纹（标记 / id / name / type / role / aria-label / href / value / title / 文字）：
            // 页面别处的变化不改变它们；同一个选择器下目标自己变了、或者换了元素，指纹就变
            + "function hash(s){var h1=5381,h2=52711;for(var i=0;i<s.length;i++){var c=s.charCodeAt(i);h1=(h1*33+c)>>>0;h2=(h2*31+c)>>>0;}return h1.toString(36)+'_'+h2.toString(36);}"
            + "function stamp(el,sel){if(!el)return '';function at(n){try{return String(el.getAttribute(n)||'');}catch(e){return '';}}var t='';"
            + "try{t=String(el.innerText||el.textContent||'');}catch(e){}t=t.replace(/\\s+/g,' ').trim().slice(0,200);"
            + "var s=String(el.tagName||'')+'|'+at('id')+'|'+at('name')+'|'+at('type')+'|'+at('role')+'|'+at('aria-label')+'|'+at('href')+'|'+at('value')+'|'+at('title')+'|'+t;"
            + "return hash(sel)+'.'+hash(s);}"
            + "function visible(x){if(!x||!x.isConnected||!x.getClientRects().length)return false;var w=x.ownerDocument.defaultView;for(var n=x;n&&n.nodeType===1;n=deepParent(n)){var s=w.getComputedStyle(n);if(s.display==='none'||s.visibility==='hidden'||s.visibility==='collapse'||Number(s.opacity)===0)return false;}var r=x.getBoundingClientRect();return r.width>0&&r.height>0&&r.right>0&&r.bottom>0&&r.left<w.innerWidth&&r.top<w.innerHeight;}"
            + "var nodes=" + (selector == null ? "sel?deepQueryAll(d,sel):[d.documentElement]" : selector.isEmpty() ? "[d.documentElement]" : "deepQueryAll(d,"+js(selector)+")") + ";var e=nodes.length===1?nodes[0]:null;"
            + (interactive ? "if(e&&e.isConnected&&e.getClientRects().length)e.scrollIntoView({block:'center',inline:'nearest'});" : "")
            + "var v=visible(e)&&(!frameEl||visible(frameEl)),r=e?e.getBoundingClientRect():{left:0,top:0,width:0,height:0};var hit=v?deepHit(d,r.left+r.width/2,r.top+r.height/2):null;"
            + "if(frameEl&&v){var fr=frameEl.getBoundingClientRect(),fh=deepHit(topDoc,fr.left+r.left+r.width/2,fr.top+r.top+r.height/2);if(fh!==frameEl)hit=null;}"
            + "var disabled=!!(e&&(e.disabled||e.matches(':disabled')||e.closest('[inert],[aria-disabled=true]')||e.getAttribute('aria-disabled')==='true'));"
            + "var auth=Array.prototype.some.call(deepQueryAll(d,'input[type=password],iframe[src*=recaptcha],iframe[src*=hcaptcha],[data-sitekey],input[autocomplete=one-time-code]'),visible);"
            + "var info={pageVersion:version(topDoc)+'::'+version(d)" + versionSuffix + ",url:d.location.href,title:d.title,matches:nodes.length,visible:v,interactive:v&&!disabled&&!!hit&&(e===hit||deepContains(e,hit)),disabled:disabled,authRequired:auth,text:e?String(e.innerText||e.textContent||'').slice(0,8000):''};"
            + "info.scrollX=Number(topDoc.defaultView.scrollX||0);info.scrollY=Number(topDoc.defaultView.scrollY||0);"
            + "info.viewportWidth=Number(topDoc.defaultView.innerWidth||0);info.viewportHeight=Number(topDoc.defaultView.innerHeight||0);"
            + "info.docEpoch=epoch(topDoc)+'::'+epoch(d);info.targetStamp=(e&&" + hasSelector + ")?stamp(e," + selectorSource + "):'';"
            // 富表单动作要用的几样（内网浏览器方案 BR5）：是什么控件、值是多少（密码框只回 ***，contenteditable 回文字）、勾没勾、位置
            + "var it=e&&e.tagName==='INPUT'?String(e.type||'').toLowerCase():'';"
            + "info.tag=e?String(e.tagName||''):'';info.role=e?String(e.getAttribute('role')||''):'';info.inputType=it;"
            + "info.value=e?(it==='password'?(e.value?'***':''):String(e.isContentEditable?(e.textContent||''):(e.value!==undefined&&e.value!==null?e.value:'')).slice(0,300)):'';"
            + "info.checked=e&&typeof e.checked==='boolean'?e.checked:null;"
            + "info.contentEditable=!!(e&&(e.isContentEditable||e.getAttribute('contenteditable')!==null));"
            + "info.rect={x:r.left,y:r.top,width:r.width,height:r.height};"
            + body;
    }

    /** 没带 timeoutMs 时定位的默认等待时长（browser.reliabilityFastTimeout 与 fastLocatorTimeout 都为 true（默认）时 3000 毫秒，定位不到快失败、模型换办法；任一为 false 回 10000）；
     *  只管定位——动作发出去之后等回执的缺省时长一直是 10000 */
    private int defaultTimeoutMs() { return session.cfg().fastLocatorTimeoutEnabled() ? 3000 : 10000; }

    /**
     * 模型给的 expectedVersion 和刚探到的还是不是同一份观察。scopedPageVersion=false：整串相等。
     * 开着：换过文档（文档 id + 地址变了——导航、重载）才算过期；对方传回来过目标指纹（{@code 页面版本#指纹}）时指纹也要一样
     */
    boolean sameObservation(String expected, JsonObject now) {
        String version = text(now, "pageVersion");
        if (!session.cfg().scopedPageVersion) return expected.equals(version);
        if (expected.equals(version)) return true;
        String nowEpoch = text(now, "docEpoch").isEmpty() ? documentEpoch(stripStamp(version)) : text(now, "docEpoch");
        String expectedEpoch = documentEpoch(stripStamp(expected));
        if (expectedEpoch.isEmpty() || !expectedEpoch.equals(nowEpoch)) return false;
        String expectedStamp = stampOf(expected), nowStamp = text(now, "targetStamp");
        if (expectedStamp.isEmpty() || nowStamp.isEmpty() || expectedStamp.equals(nowStamp)) return true;
        // 指纹是「选择器的指纹.目标的指纹」：观察的是同一个选择器、目标却变了，才算过期；观察的是别的目标（拿选择器 A 的版本去动 B）
        // 只按页面判——文档代次上面已经核过，和 2.4.40 里换一个选择器还能用同一个版本一样
        return !splitStamp(expectedStamp)[0].equals(splitStamp(nowStamp)[0]);
    }

    /**
     * 发动作之前的最后一道核对（在页面脚本里、动作的紧前面）。scopedPageVersion=false：整串 pageVersion 相等，不过就抛 stale_page（2.4.40 原样）。
     * 开着：文档代次、目标元素指纹、命中唯一——页面别处的变化不让它误报，换了文档 / 换了目标 / 不再唯一才拦；
     * 拦下时脚本带着 {@code {refused: 原因}} 返回（动作还没发出，调用方按过期观察处理）
     */
    String dispatchGuard(JsonObject before) {
        String legacy = "if(info.pageVersion!==" + js(text(before, "pageVersion")) + ")throw Error('stale_page');";
        if (!session.cfg().scopedPageVersion) return legacy;
        String epoch = text(before, "docEpoch"), stamp = text(before, "targetStamp");
        if (epoch.isEmpty()) return legacy;   // 探针没给文档代次（测试替身之类）：退回整串相等
        return "if(info.docEpoch!==" + js(epoch) + ")return {refused:'stale_page'};"
                + (stamp.isEmpty() ? "" : "if(info.targetStamp!==" + js(stamp) + ")return {refused:'stale_target'};")
                + "if(info.matches!==1)return {refused:'stale_target'};";
    }

    /**
     * 从 pageVersion / frameVersion 里取「文档代次」：每一段去掉最后的 |修订号（MutationObserver 的计数），只剩文档 id + 地址。
     * 认不出格式的（测试替身给的任意字符串）原样返回
     */
    static String documentEpoch(String version) {
        if (version == null) return "";
        String[] parts = version.split("::", -1);
        StringBuilder out = new StringBuilder();
        for (String part : parts) {
            int revision = part.lastIndexOf('|');
            boolean counted = revision > 0 && revision + 1 < part.length();
            if (counted) for (int i = revision + 1; i < part.length(); i++) if (!Character.isDigit(part.charAt(i))) { counted = false; break; }
            if (out.length() > 0) out.append("::");
            out.append(counted ? part.substring(0, revision) : part);
        }
        return out.toString();
    }

    /** 指纹的两段：选择器的指纹、目标元素的指纹（认不出的格式两段都按原样算） */
    static String[] splitStamp(String stamp) {
        int dot = stamp.indexOf('.');
        return dot > 0 && dot < stamp.length() - 1 ? new String[]{stamp.substring(0, dot), stamp.substring(dot + 1)} : new String[]{"", stamp};
    }

    /** pageVersion 末尾的目标元素指纹（{@code 页面版本#选择器的指纹.目标的指纹}）；没有是空串 */
    static String stampOf(String version) {
        if (version == null) return "";
        int hash = version.lastIndexOf('#');
        return hash > 0 && version.substring(0, hash).matches("(?s).*\\|\\d+") ? version.substring(hash + 1) : "";
    }

    private static String stripStamp(String version) {
        String stamp = stampOf(version);
        return stamp.isEmpty() ? version : version.substring(0, version.length() - stamp.length() - 1);
    }

    static JsonObject object(String raw) throws IOException {
        try { return object((JsonElement) JsonParser.parseString(raw)); }
        catch (RuntimeException e) { throw new IOException("浏览器未返回结构化证据: " + raw, e); }
    }
    /** returnByValue 求值拿到的值：字符串再解析一层，对象直接用 */
    static JsonObject object(JsonElement value) throws IOException {
        try {
            JsonElement e = value;
            if (e == null) throw new IllegalStateException("null");
            if (e.isJsonPrimitive() && e.getAsJsonPrimitive().isString()) e = JsonParser.parseString(e.getAsString());
            return e.getAsJsonObject();
        } catch (Exception ex) { throw new IOException("浏览器未返回结构化证据: " + value); }
    }
    static String js(String s) { return new Gson().toJson(s == null ? "" : s); }
    static String text(JsonObject o,String k) {
        if (o == null || !o.has(k)) return "";
        JsonElement v = o.get(k);
        if (v == null || v.isJsonNull() || !v.isJsonPrimitive()) return "";
        try { return v.getAsString(); } catch (RuntimeException invalid) { return ""; }
    }
    static boolean bool(JsonObject o,String k) { return ToolArguments.bool(o, k, false); }
    static int integer(JsonObject o,String k,int d) { return o.has(k)?o.get(k).getAsInt():d; }
    static long deadline(int ms) { return System.nanoTime()+Math.max(100,Math.min(ms,60000))*1000000L; }
}
