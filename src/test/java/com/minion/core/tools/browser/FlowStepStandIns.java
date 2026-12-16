package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;

import java.util.List;

/**
 * 流程步骤工具的替身（测试用，BR16）：还是那三个类（流程只认这三个），只是 {@code execute} 换成「记一笔、回成功」——不连 Chrome。
 * 构造参数都给 null：这几个构造只是存一下字段。
 */
public final class FlowStepStandIns {
    private FlowStepStandIns() { }

    private static ToolResult ran(List<String> trace, String name, JsonObject args) {
        trace.add("run " + name + " " + args);
        return ToolResult.success("{\"ok\":true}");
    }

    public static final class Browser extends BrowserTool {
        private final List<String> trace;
        public Browser(List<String> trace) { super(null, null, null); this.trace = trace; }
        @Override public ToolResult execute(JsonObject args) { return ran(trace, name(), args); }
    }

    public static final class Shot extends BrowserScreenshotTool {
        private final List<String> trace;
        public Shot(List<String> trace) { super(null, null, null); this.trace = trace; }
        @Override public ToolResult execute(JsonObject args) { return ran(trace, name(), args); }
    }

    public static final class Debug extends BrowserDebugTool {
        private final List<String> trace;
        public Debug(List<String> trace) { super(null); this.trace = trace; }
        @Override public ToolResult execute(JsonObject args) { return ran(trace, name(), args); }
    }
}
