package com.minion.core.mcp;

import java.io.IOException;

import okhttp3.Response;
import okio.BufferedSource;

/** MCP 的 HTTP 传输共用的 SSE 报文解析（2026-12-07 W10）：data 多行接成一条，空行分发，冒号开头的注释跳过 */
final class McpSse {

    /** 收到一个事件：type（没有 = 空串）与 data */
    interface Sink {
        void event(String type, String data);
    }

    private McpSse() { }

    /** 单行上限（字节）：一条事件的 data 再大也到不了这个数。超过说明对端发坏了、或者在灌——readUtf8Line 会一直攒到
     *  内存吃光（内网机只有 8GB），所以到了上限就按断流处理（2026-12-10 审计 P2）。测试可以调小 */
    static volatile long maxLineBytes = 16L * 1024 * 1024;

    /** 逐事件读到底（流结束才返回）。读出错把 IOException 抛给调用方 */
    static void read(BufferedSource source, Sink sink) throws IOException {
        StringBuilder data = new StringBuilder();
        String type = "";
        String line;
        while ((line = readBoundedLine(source)) != null) {
            if (line.isEmpty()) {                       // 空行：事件结束
                if (data.length() > 0) sink.event(type, data.toString());
                data.setLength(0);
                type = "";
                continue;
            }
            if (line.startsWith(":")) continue;         // 注释 / 心跳行
            int colon = line.indexOf(':');
            String field = colon < 0 ? line : line.substring(0, colon);
            String value = colon < 0 ? "" : line.substring(colon + 1);
            if (value.startsWith(" ")) value = value.substring(1);
            if ("data".equals(field)) {
                if (data.length() > 0) data.append('\n');
                data.append(value);
            } else if ("event".equals(field)) {
                type = value;
            }
        }
        if (data.length() > 0) sink.event(type, data.toString());   // 流在事件中途断了：手上这条还是要交出去
    }

    /** 读一行；一行攒到上限还没见换行就抛 IOException。先在上限之内找换行，找的时候最多多读一段（8KB），不会先把整行读进来 */
    private static String readBoundedLine(BufferedSource source) throws IOException {
        long newline = source.indexOf((byte) '\n', 0, maxLineBytes);
        if (newline < 0 && source.getBuffer().size() >= maxLineBytes)
            throw new IOException("SSE 单行超过 " + maxLineBytes + " 字节，按断流处理");
        return source.readUtf8Line();
    }

    /** 响应体是不是事件流 */
    static boolean isEventStream(Response response) {
        return response.body() != null && response.body().contentType() != null
                && "text".equals(response.body().contentType().type())
                && "event-stream".equals(response.body().contentType().subtype());
    }

    /** 出错时放进原因里的报文片段 */
    static String snippet(Response response) {
        if (response.body() == null) return "";
        try {
            String text = response.body().string();
            if (text.length() > 300) text = text.substring(0, 300) + "…";
            return text;
        } catch (IOException unreadable) {
            return "";
        }
    }
}
