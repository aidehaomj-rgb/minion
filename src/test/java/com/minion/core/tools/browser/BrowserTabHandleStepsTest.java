package com.minion.core.tools.browser;

import com.minion.core.tools.ToolResult;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;

import static org.junit.Assert.*;

/**
 * 内网浏览器方案 BR14 / P2-4：运行面板要看得到「这个会话的浏览器正在做哪一步、最近做过什么」。
 * 步骤记在会话的页签句柄上：5 个浏览器工具每次调用都经 {@link BrowserTabHandle#around} 进出——进来记一步、出去不管成败都结束它。
 * 只记动作名、成败、用时，不记参数值；都在内存里。不要 Chrome。
 */
public class BrowserTabHandleStepsTest {
    private static ToolResult ok() { return ToolResult.success("done"); }

    /** 进来的时候句柄上挂着这一步，出去就结束；做过的一步留一行「动作 ✓ 用时」 */
    @Test public void aToolCallIsAStepFromEnterToExit() throws Exception {
        final BrowserTabHandle handle = new BrowserTabHandle();
        final List<String> seen = new ArrayList<String>();
        assertNull("还没动过：没有正在跑的一步", handle.inFlight());
        assertTrue("也没做过什么", handle.recentSteps().isEmpty());
        ToolResult out = BrowserTabHandle.around(handle, "click", new Callable<ToolResult>() {
            @Override public ToolResult call() {
                BrowserTabHandle.Step step = handle.inFlight();
                seen.add(step == null ? "none" : step.label());
                return ok();
            }
        });
        assertTrue(out.ok);
        assertEquals("跑的时候看得到正在做什么", Arrays.asList("click"), seen);
        assertNull("出来这一步就结束", handle.inFlight());
        assertEquals(1, handle.recentSteps().size());
        String line = handle.recentSteps().get(0);
        assertTrue(line, line.startsWith("click ✓ ") && line.endsWith("s"));
    }

    /** 工具回一个失败、或者直接抛异常，这一步都记成没成、也都结束；异常照原样抛给调用方 */
    @Test public void aFailedCallAndAThrowingCallBothEndTheirStep() throws Exception {
        final BrowserTabHandle handle = new BrowserTabHandle();
        assertFalse(BrowserTabHandle.around(handle, "type", new Callable<ToolResult>() {
            @Override public ToolResult call() { return ToolResult.error("没找到这个元素"); }
        }).ok);
        try {
            BrowserTabHandle.around(handle, "open", new Callable<ToolResult>() {
                @Override public ToolResult call() throws IOException { throw new IOException("连接断了"); }
            });
            fail("异常照原样抛出去");
        } catch (IOException expected) { assertEquals("连接断了", expected.getMessage()); }
        assertNull(handle.inFlight());
        List<String> steps = handle.recentSteps();
        assertEquals(2, steps.size());
        assertTrue(steps.get(0), steps.get(0).startsWith("type ✗ "));
        assertTrue(steps.get(1), steps.get(1).startsWith("open ✗ "));
    }

    /** 被「停止」打断的那一步（线程带着中断标志结束的）写明是中断，不混成一般的失败 */
    @Test public void aStepCutByTheStopButtonSaysSo() throws Exception {
        final BrowserTabHandle handle = new BrowserTabHandle();
        try {
            BrowserTabHandle.around(handle, "wait_text", new Callable<ToolResult>() {
                @Override public ToolResult call() { Thread.currentThread().interrupt(); return ToolResult.error("等待页面已取消"); }
            });
        } finally { Thread.interrupted(); }   // 不把这个标志留给同一个线程上的后面用例
        assertNull(handle.inFlight());
        assertTrue(handle.recentSteps().get(0), handle.recentSteps().get(0).startsWith("wait_text ✗ 已中断 "));
    }

    /** 成了的那一步即使线程带着中断标志也只是成（动作做完了才被停），不算中断 */
    @Test public void aStepThatSucceededBeforeTheStopIsStillASuccess() throws Exception {
        final BrowserTabHandle handle = new BrowserTabHandle();
        try {
            BrowserTabHandle.around(handle, "status", new Callable<ToolResult>() {
                @Override public ToolResult call() { Thread.currentThread().interrupt(); return ok(); }
            });
        } finally { Thread.interrupted(); }
        assertTrue(handle.recentSteps().get(0), handle.recentSteps().get(0).startsWith("status ✓ "));
    }

    /**
     * 流程里的步骤套在 flow_run 里面（内网浏览器方案 BR16）：里面那一步跑的时候看得到它（名字带上外面的「flow_run > click」），
     * 它结束之后——成的、败的、抛异常的都一样——回到 flow_run：流程还在跑，面板上不能显示成空闲
     */
    @Test public void aStepInsideAFlowRunGoesBackToTheFlowRunWhenItEnds() throws Exception {
        final BrowserTabHandle handle = new BrowserTabHandle();
        final List<String> seen = new ArrayList<String>();
        BrowserTabHandle.around(handle, "flow_run", new Callable<ToolResult>() {
            @Override public ToolResult call() throws Exception {
                seen.add(label(handle));
                BrowserTabHandle.around(handle, "click", new Callable<ToolResult>() {
                    @Override public ToolResult call() { seen.add(label(handle)); return ok(); }
                });
                seen.add("成的那一步做完：" + label(handle));
                BrowserTabHandle.around(handle, "type", new Callable<ToolResult>() {
                    @Override public ToolResult call() { return ToolResult.error("没找到这个元素"); }
                });
                seen.add("败的那一步做完：" + label(handle));
                try {
                    BrowserTabHandle.around(handle, "open", new Callable<ToolResult>() {
                        @Override public ToolResult call() throws IOException { throw new IOException("连接断了"); }
                    });
                    fail("异常照原样抛出来");
                } catch (IOException expected) {
                    seen.add("抛异常的那一步做完：" + label(handle));
                }
                return ok();
            }
        });
        assertEquals(Arrays.asList("flow_run", "flow_run > click", "成的那一步做完：flow_run", "败的那一步做完：flow_run", "抛异常的那一步做完：flow_run"), seen);
        assertNull("最外面的一步结束才是没有在跑的", handle.inFlight());
        List<String> steps = handle.recentSteps();
        assertEquals(4, steps.size());
        assertTrue(steps.get(0), steps.get(0).startsWith("flow_run > click ✓ "));
        assertTrue(steps.get(1), steps.get(1).startsWith("flow_run > type ✗ "));
        assertTrue(steps.get(2), steps.get(2).startsWith("flow_run > open ✗ "));
        assertTrue(steps.get(3), steps.get(3).startsWith("flow_run ✓ "));
    }

    private static String label(BrowserTabHandle handle) {
        BrowserTabHandle.Step step = handle.inFlight();
        return step == null ? "none" : step.label();
    }

    @Test public void onlyTheLastTwentyStepsAreKeptAndCallersGetACopy() throws Exception {
        final BrowserTabHandle handle = new BrowserTabHandle();
        for (int i = 1; i <= 25; i++) {
            final String label = "s" + i;
            BrowserTabHandle.around(handle, label, new Callable<ToolResult>() {
                @Override public ToolResult call() { return ok(); }
            });
        }
        List<String> steps = handle.recentSteps();
        assertEquals(BrowserTabHandle.RECENT_STEPS, steps.size());
        assertTrue(steps.get(0), steps.get(0).startsWith("s6 "));
        assertTrue(steps.get(steps.size() - 1), steps.get(steps.size() - 1).startsWith("s25 "));
        steps.clear();
        assertEquals("改拿到的这份不影响句柄里的", BrowserTabHandle.RECENT_STEPS, handle.recentSteps().size());
    }

    /** 动作名是模型给的一串字：只留小写字母、数字、下划线，最长 24 个字符，别的字符都扔掉，扔空了叫 other */
    @Test public void actionNamesAreCutDownToShortSafeWords() {
        assertEquals("click", BrowserTabHandle.safeLabel("Click"));
        assertEquals("wait_text", BrowserTabHandle.safeLabel("wait_text"));
        assertEquals("abc", BrowserTabHandle.safeLabel("a-b c?\n"));
        assertEquals("other", BrowserTabHandle.safeLabel(""));
        assertEquals("other", BrowserTabHandle.safeLabel(null));
        assertEquals("other", BrowserTabHandle.safeLabel("点击"));
        assertEquals(24, BrowserTabHandle.safeLabel("abcdefghijklmnopqrstuvwxyz").length());
    }

    /** 没有句柄（测试里的固定用法、旧的构造）：原样调，什么都不记 */
    @Test public void withoutAHandleTheCallJustRuns() throws Exception {
        assertTrue(BrowserTabHandle.around(null, "click", new Callable<ToolResult>() {
            @Override public ToolResult call() { return ok(); }
        }).ok);
    }

    /** 管理器按会话 id 回答「这个会话正在做哪一步、最近做过什么」；没登记句柄的会话什么都看不到 */
    @Test public void theManagerAnswersForTheSessionThatRegisteredTheHandle() throws Exception {
        final BrowserManager manager = new BrowserManager(new BrowserConfig());
        final BrowserTabHandle handle = new BrowserTabHandle();
        assertNull(manager.inFlightBrowserAction("s1"));
        assertTrue(manager.recentBrowserSteps("s1").isEmpty());
        manager.bindTabHandle("s1", handle);
        BrowserTabHandle.around(handle, "ax_snapshot", new Callable<ToolResult>() {
            @Override public ToolResult call() {
                BrowserTabHandle.Step step = manager.inFlightBrowserAction("s1");
                assertEquals("跑的时候管理器答得出这一步", "ax_snapshot", step == null ? "没有在跑的一步" : step.label());
                return ok();
            }
        });
        assertNull(manager.inFlightBrowserAction("s1"));
        assertNull("别的会话看不到这一步", manager.inFlightBrowserAction("s2"));
        assertNull(manager.inFlightBrowserAction(null));
        assertEquals(1, manager.recentBrowserSteps("s1").size());
        assertTrue(manager.recentBrowserSteps("s2").isEmpty());
        manager.shutdown();
    }
}
