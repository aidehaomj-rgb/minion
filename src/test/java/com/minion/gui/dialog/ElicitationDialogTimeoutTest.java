package com.minion.gui.dialog;

import com.minion.core.mcp.McpElicitation;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.stage.Stage;
import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Test;

import java.lang.reflect.Constructor;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/**
 * Elicitation 表单的后台入口超时（2026-12-09 审计 P1 #19）：等待方按 cancel 收场的时候，窗口要跟着关掉——
 * 以前只是这边不等了，模态窗还留在界面上挡着输入。窗口换成不显示的替身（真窗口会往桌面上弹）。
 */
public class ElicitationDialogTimeoutTest {

    @BeforeClass public static void toolkit() throws Exception {
        javax.swing.SwingUtilities.invokeAndWait(() -> new JFXPanel());
        Platform.setImplicitExit(false);
    }

    @After public void restoreWindow() {
        ElicitationDialog.WINDOW = Stage::new;
    }

    private static <T> T fx(Callable<T> c) throws Exception {
        FutureTask<T> f = new FutureTask<T>(c);
        Platform.runLater(f);
        try {
            return f.get(30, TimeUnit.SECONDS);
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof AssertionError) throw (AssertionError) cause;
            if (cause instanceof Exception) throw (Exception) cause;
            throw e;
        }
    }

    /**
     * 窗口的替身：不显示，只记“开始等”“被关掉”。真窗口的 showAndWait 进的是嵌套事件循环（界面线程照常跑排着的任务），
     * 这里也进一个：JavaFX 8 上这个入口在 Toolkit 上（Platform.enterNestedEventLoop 要到 9 才公开）
     */
    private static final class FakeStage extends Stage {
        volatile boolean waiting, closed;
        @Override public void showAndWait() {
            com.sun.javafx.tk.Toolkit toolkit = com.sun.javafx.tk.Toolkit.getToolkit();
            waiting = true;
            try {
                while (!closed) toolkit.enterNestedEventLoop(this);
            } finally {
                waiting = false;
            }
        }
        @Override public void close() {
            closed = true;
            if (waiting) com.sun.javafx.tk.Toolkit.getToolkit().exitNestedEventLoop(this, null);
        }
    }

    private static McpElicitation.Request request() throws Exception {
        Constructor<McpElicitation.Request> constructor = McpElicitation.Request.class
                .getDeclaredConstructor(String.class, String.class, McpElicitation.Field[].class);
        constructor.setAccessible(true);
        return constructor.newInstance("demo", "请填写发票号", new McpElicitation.Field[0]);
    }

    /** 在别的线程上走一遍后台入口，答复放进 answer */
    private static Thread ask(final AtomicReference<McpElicitation.Response> answer, final long timeoutMs) {
        Thread caller = new Thread(() -> {
            try {
                answer.set(ElicitationDialog.await(request(), timeoutMs));
            } catch (Exception unexpected) {
                throw new RuntimeException(unexpected);
            }
        }, "elicitation-test-caller");
        caller.start();
        return caller;
    }

    @Test public void aTimedOutRequestTakesItsWindowWithIt() throws Exception {
        final AtomicReference<FakeStage> shown = new AtomicReference<FakeStage>();
        ElicitationDialog.WINDOW = () -> {
            FakeStage stage = new FakeStage();
            shown.set(stage);
            return stage;
        };
        AtomicReference<McpElicitation.Response> answer = new AtomicReference<McpElicitation.Response>();
        Thread caller = ask(answer, 1_500);
        try {
            // 等窗口弹出来（界面线程进了 showAndWait），再等超时
            long deadline = System.currentTimeMillis() + 15_000;
            while (shown.get() == null || !shown.get().waiting) {
                if (System.currentTimeMillis() > deadline) fail("表单没有在 15 秒内弹出来");
                Thread.sleep(20);
            }
            caller.join(15_000);
            assertFalse("等待方超时后必须回来", caller.isAlive());
            assertEquals("超时 = cancel", "cancel", answer.get().action);
            // 关窗是在界面线程上做的：排到它后面去看
            fx(() -> {
                FakeStage stage = shown.get();
                assertFalse("超时之后窗口还开着（showAndWait 没有返回）", stage.waiting);
                assertTrue("超时的时候要把窗口关掉", stage.closed);
                return null;
            });
        } finally {
            fx(() -> {
                if (shown.get() != null) shown.get().close();   // 旧实现留着的窗口在这里收掉，不然界面线程一直卡在嵌套循环里
                return null;
            });
        }
    }

    /** 等待方被中断（断连 / 关停）：窗口同样跟着关，中断标记留给调用方。以前只有超时才关窗，这条路模态窗一直挡着输入 */
    @Test public void anInterruptedCallerTakesItsWindowWithIt() throws Exception {
        final AtomicReference<FakeStage> shown = new AtomicReference<FakeStage>();
        ElicitationDialog.WINDOW = () -> {
            FakeStage stage = new FakeStage();
            shown.set(stage);
            return stage;
        };
        final AtomicReference<McpElicitation.Response> answer = new AtomicReference<McpElicitation.Response>();
        final AtomicReference<Boolean> interruptLeft = new AtomicReference<Boolean>();
        Thread caller = new Thread(() -> {
            try {
                answer.set(ElicitationDialog.await(request(), 60_000));
            } catch (Exception unexpected) {
                throw new RuntimeException(unexpected);
            } finally {
                interruptLeft.set(Thread.currentThread().isInterrupted());
            }
        }, "elicitation-test-caller-interrupted");
        caller.start();
        try {
            long deadline = System.currentTimeMillis() + 15_000;
            while (shown.get() == null || !shown.get().waiting) {
                if (System.currentTimeMillis() > deadline) fail("表单没有在 15 秒内弹出来");
                Thread.sleep(20);
            }
            caller.interrupt();
            caller.join(15_000);
            assertFalse("等待方被中断后必须回来", caller.isAlive());
            assertEquals("中断 = cancel", "cancel", answer.get().action);
            assertTrue("中断标记要还给调用方", interruptLeft.get());
            fx(() -> {
                FakeStage stage = shown.get();
                assertFalse("等待方都走了，窗口还开着（showAndWait 没有返回）", stage.waiting);
                assertTrue("被中断的时候要把窗口关掉", stage.closed);
                return null;
            });
        } finally {
            fx(() -> {
                if (shown.get() != null) shown.get().close();   // 旧实现留着的窗口在这里收掉，不然界面线程一直卡在嵌套循环里
                return null;
            });
        }
    }

    /** 等待方超时的时候“弹表单”还没排到界面线程上：那就不再弹了 */
    @Test public void aWindowThatHasNotOpenedYetIsNeverOpened() throws Exception {
        final AtomicReference<FakeStage> created = new AtomicReference<FakeStage>();
        ElicitationDialog.WINDOW = () -> {
            FakeStage stage = new FakeStage();
            created.set(stage);
            return stage;
        };
        Platform.runLater(() -> {
            try { Thread.sleep(1_200); } catch (InterruptedException ignored) { }   // 界面线程先被别的事占住
        });
        AtomicReference<McpElicitation.Response> answer = new AtomicReference<McpElicitation.Response>();
        Thread caller = ask(answer, 300);
        try {
            caller.join(15_000);
            assertFalse("等待方超时后必须回来", caller.isAlive());
            assertEquals("超时 = cancel", "cancel", answer.get().action);
            fx(() -> {
                assertNull("等待方都已经走了，表单不该再弹出来", created.get());
                return null;
            });
        } finally {
            fx(() -> {
                if (created.get() != null) created.get().close();
                return null;
            });
        }
    }
}
