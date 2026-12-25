package com.minion.gui;

import com.google.gson.JsonObject;
import com.minion.core.diagnostics.DiagnosticLog;
import com.minion.core.tools.browser.BrowserSession;
import com.minion.core.tools.browser.BrowserTabHandle;
import com.minion.core.tools.plugin.BrowserManager;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * {@link PanelTakeoverGateway} 的生产实现：按方法名去调内核（{@link BrowserSession}）上的面板入口，面板和内核可以分开合入——
 * 内核已经有了就用新的，还没有就退回它原来的公开方法，面板两边都能用。调的两个方法名是和内核那一边约定的：
 * <ul>
 *   <li>{@code public JsonObject panelTakeoverStatus()}：{state, latchState, userTakeover}；</li>
 *   <li>{@code public JsonObject resumeFromPanel(String resolution)}：resolution 是 "" / applied / not_applied / confirm_login，返回 {ok, message, state}。</li>
 * </ul>
 *
 * <p>内核还没有这两个方法、或者调用方显式以 {@link UnsupportedOperationException} 声明不支持面板入口时（基线 / 兼容回退）：状态由基线公开的方法拼出来——先问 {@link BrowserSession#needsYouLabel}（纯内存、不拿会话的锁），
 * 没有人在等就到此为止；有人在等再读 {@link BrowserSession#latchState}（只读内存里的闩锁，不探页面）分清是哪一种。
 * 恢复只有「用户接管」一种基线做得到：在这个会话绑定的页签上调原来的 {@link BrowserSession#resumeFromUserTakeover()}；
 * 登录暂停、结果不确定基线没有给面板留口子（要模型按规矩 resume），如实告诉用户，不去乱碰。</p>
 *
 * <p>这里的方法都在后台线程上调。</p>
 */
public final class ReflectivePanelTakeoverGateway implements PanelTakeoverGateway {
    /** 内核上的两个入口的名字（约定好的，不要改） */
    static final String STATUS_METHOD = "panelTakeoverStatus";
    static final String RESUME_METHOD = "resumeFromPanel";
    private static final Set<String> STATES = new HashSet<String>(Arrays.asList(
            IDLE, USER_TAKEOVER, PAUSED_LOGIN, UNCERTAIN_WRITE, PAUSED_OTHER));

    /** 内核有没有面板专用的状态入口 */
    public static boolean hasPanelApi(BrowserSession session) {
        if (session == null) return false;
        try {
            session.getClass().getMethod(STATUS_METHOD);
            return true;
        } catch (NoSuchMethodException | RuntimeException notThere) { return false; }
    }

    @Override public JsonObject status(BrowserSession session, BrowserTabHandle tab) {
        if (session == null) return view(IDLE, "", false, false, "");
        Method entry;
        try {
            entry = session.getClass().getMethod(STATUS_METHOD);
        } catch (NoSuchMethodException baselineKernel) {
            return baselineStatus(session, tab);
        } catch (RuntimeException cannotLook) {
            return baselineStatus(session, tab);
        }
        try {
            Object out = invoke(entry, session);
            if (out instanceof JsonObject) return normalize((JsonObject) out);
        } catch (InvocationTargetException | RuntimeException kernelFailed) {
            DiagnosticLog.info("browser", "panelTakeoverStatus 没有给出结果，退回基线状态: " + kernelFailed.getMessage());
        } catch (ReflectiveOperationException cannotCall) {
            DiagnosticLog.info("browser", "panelTakeoverStatus 调不了，退回基线状态: " + cannotCall.getMessage());
        }
        return baselineStatus(session, tab);
    }

    @Override public JsonObject resume(BrowserSession session, BrowserTabHandle tab, String resolution) throws IOException {
        if (session == null) return result(false, "浏览器插件没有配置", "");
        Method entry;
        try {
            entry = session.getClass().getMethod(RESUME_METHOD, String.class);
        } catch (NoSuchMethodException baselineKernel) {
            return baselineResume(session, tab);
        } catch (RuntimeException cannotLook) {
            return baselineResume(session, tab);
        }
        try {
            Object out = invoke(entry, session, resolution == null ? "" : resolution);
            return out instanceof JsonObject ? (JsonObject) out : result(true, "", "");
        } catch (InvocationTargetException kernelRefused) {
            Throwable cause = kernelRefused.getCause();
            // 显式声明不支持面板恢复（如只提供基线入口的内核 / 替身）：退回基线恢复，不当成内核事故抛给面板
            if (cause instanceof UnsupportedOperationException) {
                DiagnosticLog.info("browser", "resumeFromPanel 不支持，退回基线恢复");
                return baselineResume(session, tab);
            }
            if (cause instanceof IOException) throw (IOException) cause;
            throw new IOException(cause == null || cause.getMessage() == null ? String.valueOf(cause) : cause.getMessage());
        } catch (ReflectiveOperationException cannotCall) {
            DiagnosticLog.info("browser", "resumeFromPanel 调不了，退回基线恢复: " + cannotCall.getMessage());
            return baselineResume(session, tab);
        }
    }

    /** 面板点「接管」只走这一条：按会话走管理器（它知道这个会话绑的是哪个页签），只置位一次 */
    @Override public JsonObject requestTakeover(BrowserManager manager, String sessionId) throws IOException {
        if (manager == null) throw new IOException("浏览器插件没有配置");
        return manager.pauseForUserTakeover(sessionId);
    }

    /** 会话是别的包里的非公开子类、方法自己声明的那种：放行再调一次（同一个进程里，不涉及模块） */
    private static Object invoke(Method method, Object target, Object... args) throws ReflectiveOperationException {
        try {
            return method.invoke(target, args);
        } catch (IllegalAccessException notAccessible) {
            method.setAccessible(true);
            return method.invoke(target, args);
        }
    }

    /** 内核给的状态：认不出的 state 不当成空闲（按「别的暂停」算，多说一句、不乱放行） */
    static JsonObject normalize(JsonObject kernel) {
        JsonObject out = kernel.deepCopy();
        String state = text(out, "state");
        if (!STATES.contains(state)) state = bool(out, "userTakeover") ? USER_TAKEOVER : PAUSED_OTHER;
        out.addProperty("state", state);
        if (!out.has("latchState") || !out.get("latchState").isJsonPrimitive()) out.addProperty("latchState", "");
        if (!out.has("userTakeover") || !out.get("userTakeover").isJsonPrimitive()) out.addProperty("userTakeover", USER_TAKEOVER.equals(state));
        out.addProperty("panelApi", true);
        if (!out.has("reason") || !out.get("reason").isJsonPrimitive()) out.addProperty("reason", "");
        return out;
    }

    /** 基线内核：用它原来就公开的方法拼状态。不连浏览器、不探页面 */
    static JsonObject baselineStatus(BrowserSession session, BrowserTabHandle tab) {
        try {
            String target = tab != null && tab.bound() ? tab.targetId() : null;
            if (session.needsYouLabel(target) == null) return view(IDLE, "", false, false, "");
            String state = classify(session.latchState(), false);
            if (IDLE.equals(state)) state = PAUSED_OTHER;   // 在等的是这个会话绑定的那个页签，不是浏览器会话此刻的当前页签：说不出是哪一种
            return view(state, "", USER_TAKEOVER.equals(state), false, "");
        } catch (RuntimeException unreadable) {
            return view(PAUSED_OTHER, "", false, false, "状态读不出来：" + unreadable.getMessage());
        }
    }

    /** 基线内核：只有「用户接管」是面板能解除的；在这个会话绑定的页签上调（和原来的管理器入口同一个口径） */
    private static JsonObject baselineResume(BrowserSession session, BrowserTabHandle tab) {
        try {
            JsonObject latch = tab != null && tab.bound()
                    ? session.withHandle(tab, () -> session.resumeFromUserTakeover())
                    : session.resumeFromUserTakeover();
            return result(true, "", classify(latch, true));
        } catch (IOException | RuntimeException refused) {
            return result(false, refused.getMessage() == null ? refused.toString() : refused.getMessage(), "");
        }
    }

    /** 闩锁状态 → 四类之一。{@code justResumed}：用户接管已经清掉了（恢复成功那一刻拍的快照，里面还带着 userTakeover） */
    static String classify(JsonObject latch, boolean justResumed) {
        boolean takeover = !justResumed && bool(latch, "userTakeover");
        if (takeover) return USER_TAKEOVER;
        if (!text(latch, "uncertainAction").isEmpty()) return UNCERTAIN_WRITE;
        if ("waiting_user".equals(text(latch, "status"))) return looksLikeLoginPause(text(latch, "reason")) ? PAUSED_LOGIN : PAUSED_OTHER;
        return IDLE;
    }

    /** 暂停原因看着是登录 / 验证码那一种（基线内核只给得出原因文字） */
    static boolean looksLikeLoginPause(String reason) {
        return reason.contains("登录") || reason.contains("验证码") || reason.contains("登录态");
    }

    private static JsonObject view(String state, String latchState, boolean takeover, boolean panelApi, String reason) {
        JsonObject out = new JsonObject();
        out.addProperty("state", state);
        out.addProperty("latchState", latchState == null ? "" : latchState);
        out.addProperty("userTakeover", takeover);
        out.addProperty("panelApi", panelApi);
        out.addProperty("reason", reason == null ? "" : reason);
        return out;
    }

    private static JsonObject result(boolean ok, String message, String state) {
        JsonObject out = new JsonObject();
        out.addProperty("ok", ok);
        out.addProperty("message", message == null ? "" : message);
        out.addProperty("state", state == null ? "" : state);
        return out;
    }

    static String text(JsonObject object, String key) {
        try {
            return object != null && object.has(key) && object.get(key).isJsonPrimitive() ? object.get(key).getAsString() : "";
        } catch (RuntimeException notText) { return ""; }
    }

    static boolean bool(JsonObject object, String key) {
        try {
            return object != null && object.has(key) && object.get(key).isJsonPrimitive() && object.get(key).getAsBoolean();
        } catch (RuntimeException notBoolean) { return false; }
    }
}
