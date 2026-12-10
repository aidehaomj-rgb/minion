package com.minion.core.mcp;

import okio.Buffer;
import org.junit.After;
import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/** MCP 的 SSE 报文解析：data 多行接成一条、注释跳过、空行分发；单行有上限（2026-12-10 审计 P2） */
public class McpSseTest {
    @After public void restoreLimit() { McpSse.maxLineBytes = 16L * 1024 * 1024; }

    private static List<String> read(String stream, List<String> out) throws IOException {
        McpSse.read(new Buffer().writeUtf8(stream), (type, data) -> out.add(type + "|" + data));
        return out;
    }

    @Test public void multiLineDataCommentsAndATrailingEventWithoutTheBlankLineAreAllRead() throws Exception {
        List<String> out = read(": heartbeat\nevent: message\ndata: {\ndata: \"id\":1}\n\n"
                + "data: standalone\n\nevent: notice\ndata: bye", new ArrayList<String>());
        assertEquals("多行 data 接成一条；注释跳过；流在最后一个事件后面直接结束（没有空行）的也交出去——有的网关就这么发",
                Arrays.asList("message|{\n\"id\":1}", "|standalone", "notice|bye"), out);
    }

    /** 对端一直发、不出换行：以前 readUtf8Line 会一直攒到内存吃光。现在到了上限按断流处理，之前的事件照常交出去 */
    @Test public void aLineThatNeverEndsStopsAtTheLimitInsteadOfEatingAllMemory() throws Exception {
        McpSse.maxLineBytes = 4096;
        StringBuilder endless = new StringBuilder("data: {\"partial\":\"");
        for (int i = 0; i < 8000; i++) endless.append('x');
        List<String> out = new ArrayList<String>();
        try {
            read("event: message\ndata: {\"ok\":1}\n\n" + endless, out);
            fail("到了上限还没见换行的单行应当断流");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("SSE 单行"));
        }
        assertEquals("上限之前的事件照常交出去", Arrays.asList("message|{\"ok\":1}"), out);
    }

    @Test public void aLongButLegalLineUnderTheLimitIsReadWhole() throws Exception {
        McpSse.maxLineBytes = 4096;
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 3000; i++) big.append('y');
        List<String> out = read("data: " + big + "\n\n", new ArrayList<String>());
        assertEquals(1, out.size());
        assertEquals(3000, out.get(0).length() - "|".length());
    }
}
