package com.minion.core.tools.browser;

import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Future;

/**
 * 运行中引导打断时，浏览器调用的「先协作中止、再硬中断」（浏览器对标优化 P1-3，2026-12-25）。
 * {@code AgentLoop.cancelInFlightTools} 只认这一个类，不直接碰浏览器工具。
 *
 * <p>映射关系：按这个对话自己的工具注册表找 {@link BrowserTool}——同一个对话的 5 个浏览器工具共用它那个页签句柄，
 * 所以「中止这个句柄在飞的调用」正好就是「中止这个对话的浏览器调用」；别的对话在同一浏览器里的调用不动，没有浏览器工具的对话什么都不发生。</p>
 *
 * <p>时序：先置中止标记（不拿任何锁、调用线程在下一个轮询周期自己退出来，带回结构化的中止状态），
 * 给最多 {@code browser.steerAbortGraceMs} 毫秒的软退出窗口；窗口里没退出的，到点照旧 {@code f.cancel(true)}。
 * 等窗口的那一段放在一条守护线程上：调用方（可能是界面线程）不等，也不会阻塞着工具 Future 造成死锁。</p>
 */
public final class BrowserSteerAbort {
    /** 守卫按浏览器调用上锁的那几个工具 */
    private static final List<String> BROWSER_TOOLS = Collections.unmodifiableList(Arrays.asList(
            "Browser", "BrowserAction", "BrowserEval", "BrowserDebug", "BrowserScreenshot", "BrowserBatch"));

    /** 追加在「结果未确认」后面的那句面板核对提示 */
    static final String PANEL_HINT = "如果之后浏览器状态是 waiting_user（暂停，或动作结果不确定），那是这次打断留下的："
            + "请在右侧浏览器面板上核对并点「继续 / 确认结果」，不要自行猜 resumeToken 反复调 resume。";

    private BrowserSteerAbort() { }

    /** 这个工具调不调浏览器 */
    public static boolean browserTool(String name) { return name != null && BROWSER_TOOLS.contains(name); }

    /** 这些工具里那个 BrowserTool（开关和句柄的来源）；这个对话没有浏览器工具为 null */
    private static BrowserTool source(List<Tool> tools) {
        if (tools == null) return null;
        for (Tool tool : tools) if (tool instanceof BrowserTool) return (BrowserTool) tool;
        return null;
    }

    /** 这个对话开没开协作中止（browser.steerGracefulAbort；没有浏览器工具、或者没配浏览器 = 没开） */
    public static boolean gracefulAbortEnabled(List<Tool> tools) {
        BrowserTool tool = source(tools);
        return tool != null && tool.steerGracefulAbort();
    }

    /**
     * 取消这一批在飞的浏览器调用。没开协作中止、没有在飞的浏览器调用、窗口是 0：立刻硬中断（2.4.40 的原路径）。
     * 开着：先协作中止，软退出窗口在守护线程上等，到点对还没退出的硬中断。调用方不等
     */
    public static void cancelBrowserFutures(List<Future<ToolResult>> browserFutures, List<Tool> tools) {
        if (browserFutures == null || browserFutures.isEmpty()) return;
        BrowserTool tool = source(tools);
        BrowserSession.AbortTicket ticket = null;
        int grace = 0;
        if (tool != null && tool.steerGracefulAbort() && (grace = tool.steerAbortGraceMs()) > 0) {
            ticket = tool.requestInFlightAbort();   // 只置中止标记，不拿锁
        }
        if (ticket == null || ticket.count() == 0) { hardCancel(browserFutures); return; }
        final List<Future<ToolResult>> futures = new ArrayList<Future<ToolResult>>(browserFutures);
        final int window = grace;
        Thread waiter = new Thread(new Runnable() {
            @Override public void run() {
                long end = System.currentTimeMillis() + window;
                // 以工具 Future 真正完成为准：退出页锁后还要做闭环回读 / 重观察 / 审计，只看页锁 CallScope 退出会误判已完成而漏掉硬中断
                while (!allDone(futures) && System.currentTimeMillis() < end) {
                    try { Thread.sleep(10); }
                    catch (InterruptedException done) { Thread.currentThread().interrupt(); return; }
                }
                if (allDone(futures)) return;
                hardCancel(futures);   // 到点还没 Future.isDone() 的：照旧硬中断
            }
        }, "minion-browser-steer-abort");
        waiter.setDaemon(true);
        waiter.start();
    }

    /** 「结果未确认」后面要不要加面板核对提示：这个对话有浏览器工具、而且开着协作中止才加 */
    public static String panelHint(List<Tool> tools) {
        return gracefulAbortEnabled(tools) ? PANEL_HINT : "";
    }

    private static boolean allDone(List<Future<ToolResult>> futures) {
        for (Future<ToolResult> f : futures) if (f != null && !f.isDone()) return false;
        return true;
    }

    static void hardCancel(List<Future<ToolResult>> futures) {
        for (Future<ToolResult> f : new ArrayList<Future<ToolResult>>(futures)) if (f != null && !f.isDone()) f.cancel(true);
    }
}
