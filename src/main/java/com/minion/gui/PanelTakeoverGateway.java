package com.minion.gui;

import com.google.gson.JsonObject;
import com.minion.core.tools.browser.BrowserSession;
import com.minion.core.tools.browser.BrowserTabHandle;
import com.minion.core.tools.plugin.BrowserManager;

import java.io.IOException;

/**
 * 面板「接管 / 继续」和浏览器内核之间的口子（浏览器对标 P0-6，2026-12-25）。面板只管按钮和状态行；现在是什么状态、能不能恢复、
 * 恢复之后是什么状态，都问它。生产用 {@link ReflectivePanelTakeoverGateway}（内核有新入口就用新的，没有就退回它原来的公开方法），
 * 测试换成假的。
 *
 * <p>这几个方法都在后台线程上调，会等会话的锁：界面线程只负责发请求、收到结果再画。</p>
 *
 * <p>状态视图（{@link #status} 给的对象）：</p>
 * <ul>
 *   <li>{@code state}：{@link #IDLE} / {@link #USER_TAKEOVER} / {@link #PAUSED_LOGIN} / {@link #UNCERTAIN_WRITE} / {@link #PAUSED_OTHER}；</li>
 *   <li>{@code latchState}：内核给的、给面板状态行用的一句话（没有就空串）；</li>
 *   <li>{@code userTakeover}：用户此刻在接管；</li>
 *   <li>{@code panelApi}：内核有没有面板专用的恢复入口（没有时只有「用户接管」是面板能解除的）；</li>
 *   <li>{@code reason}：暂停原因（基线内核才有）。</li>
 * </ul>
 * <p>恢复的结果（{@link #resume} 给的对象）：{@code ok}、{@code message}、{@code state}（恢复之后的状态；内核没说就空串）。</p>
 */
public interface PanelTakeoverGateway {
    /** 没有在等谁：模型可以直接操作 */
    String IDLE = "IDLE";
    /** 用户在面板上点了「接管」 */
    String USER_TAKEOVER = "USER_TAKEOVER";
    /** 页签停在登录 / 验证码上，等用户处理 */
    String PAUSED_LOGIN = "PAUSED_LOGIN";
    /** 上一个写动作发出去了、结果没核实，等用户核对 */
    String UNCERTAIN_WRITE = "UNCERTAIN_WRITE";
    /** 别的暂停（模型自己请人接手之类） */
    String PAUSED_OTHER = "PAUSED_OTHER";

    /** 恢复时不带额外口径（用户接管 / 其它暂停）；登录暂停先试它，内核要确认再给 {@code confirm_login} */
    String RESUME = "";
    /** 用户确认动作已经生效 */
    String APPLIED = "applied";
    /** 用户确认动作没有生效 */
    String NOT_APPLIED = "not_applied";
    /** 用户确认已经登录 / 验证码处理完了 */
    String CONFIRM_LOGIN = "confirm_login";

    /** 这个会话（tab 是它绑定的页签句柄，可以为 null）现在的接管 / 暂停状态 */
    JsonObject status(BrowserSession session, BrowserTabHandle tab);

    /** 用户在面板上点了「继续」：按 resolution 恢复。内核拒绝时返回 {@code ok=false} 和原因；内核自己出的事故抛 IOException */
    JsonObject resume(BrowserSession session, BrowserTabHandle tab, String resolution) throws IOException;

    /** 用户在面板上点了「接管」：暂停这个会话的模型动作（只置位这一次），返回当时的闩锁状态 */
    JsonObject requestTakeover(BrowserManager manager, String sessionId) throws IOException;
}
