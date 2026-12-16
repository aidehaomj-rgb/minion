package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 批量作业测试用的步骤工具替身（内网浏览器方案 BR17；不要 Chrome）：三个真的工具类的子类，构造时什么都不接（super(null, …)），
 * 只记一笔。{@link Shot} 可以让某一次失败、让某一次等到有人放行（可被中断）；{@link Stuck} 不理会中断（卡住的浏览器命令就是这个样子）。
 * 状态是静态的：每个用例开跑前 {@link #reset()}。
 */
final class BatchStandIns {
    private BatchStandIns() { }

    /** 截图替身一共跑过几次（别的线程要看的数，不走 trace） */
    static final AtomicInteger RUNS = new AtomicInteger();
    static volatile String failOn = "", blockOn = "";
    /** 放行的闸门：blockOn 命中的那一次等到它开（上个用例收尾时开过的不能带过来，所以每次 reset 换新的） */
    static volatile CountDownLatch release = new CountDownLatch(1);
    static volatile boolean stuckStop;

    static void reset() {
        failOn = "";
        blockOn = "";
        release = new CountDownLatch(1);
        RUNS.set(0);
        stuckStop = false;
    }

    static void tearDown() {
        stuckStop = true;
        release.countDown();
    }

    static final class Browser extends BrowserTool {
        private final List<String> trace;
        Browser(List<String> trace) { super(null, null, null); this.trace = trace; }
        @Override public ToolResult execute(JsonObject args) { trace.add("Browser open"); return ToolResult.success("{\"ok\":true}"); }
    }

    /** 截图替身：路径里带 failOn 的那一次失败；路径里带 blockOn 的那一次等到有人放行（可被中断） */
    static final class Shot extends BrowserScreenshotTool {
        private final List<String> trace;
        Shot(List<String> trace) { super(null, null, null); this.trace = trace; }
        @Override public ToolResult execute(JsonObject args) {
            String path = args.get("path").getAsString();
            trace.add("Screenshot " + path);
            RUNS.incrementAndGet();
            if (!failOn.isEmpty() && path.contains(failOn)) return ToolResult.error("截图失败：" + path);
            if (!blockOn.isEmpty() && path.contains(blockOn)) {
                try { release.await(); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return ToolResult.error("interrupted"); }
            }
            return ToolResult.success("{\"ok\":true}");
        }
    }

    static final class Debug extends BrowserDebugTool {
        private final List<String> trace;
        Debug(List<String> trace) { super(null); this.trace = trace; }
        @Override public ToolResult execute(JsonObject args) { trace.add("Debug " + args); return ToolResult.success("{\"ok\":true}"); }
    }

    /** 不理会中断的替身：只有测试把 stuckStop 置真（或者 30 秒到了）才退出 */
    static final class Stuck extends BrowserTool {
        Stuck() { super(null, null, null); }
        @Override public ToolResult execute(JsonObject args) {
            long end = System.currentTimeMillis() + 30000;
            while (!stuckStop && System.currentTimeMillis() < end) {
                try { Thread.sleep(20); } catch (InterruptedException ignored) { /* 就是不理 */ }
            }
            return ToolResult.success("{\"ok\":true}");
        }
    }
}
