package com.minion.core.replay;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 测试夹具共用的最小 HTTP/1.1 loopback 服务：仅绑 127.0.0.1 随机端口，
 * 原始 Socket 读写以便精确控制「落库后不发响应断开 / 半头断开 / 挂起并检测客户端断开」。
 */
final class LoopbackHttpSupport {

    interface ConnectionHandler {
        void handle(Request req, Socket socket) throws Exception;
    }

    static final class Request {
        final long sequence;
        final long arrivedAtMillis;
        final long arrivedAtNanos;
        final String method;
        final String rawTarget;
        final String path;
        final Map<String, String> query;
        final Map<String, String> headers;
        final byte[] body;
        final int remotePort;

        Request(long sequence, String method, String rawTarget, String path, Map<String, String> query,
                Map<String, String> headers, byte[] body, int remotePort) {
            this.sequence = sequence;
            this.arrivedAtMillis = System.currentTimeMillis();
            this.arrivedAtNanos = System.nanoTime();
            this.method = method;
            this.rawTarget = rawTarget;
            this.path = path;
            this.query = Collections.unmodifiableMap(query);
            this.headers = Collections.unmodifiableMap(headers);
            this.body = body;
            this.remotePort = remotePort;
        }

        String bodyUtf8() {
            return new String(body, StandardCharsets.UTF_8);
        }

        String firstHeader(String name) {
            return headers.get(name.toLowerCase(Locale.ROOT));
        }
    }

    private final ServerSocket serverSocket;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicLong sequence = new AtomicLong(0L);
    private final Set<Socket> openSockets = Collections.newSetFromMap(new ConcurrentHashMap<Socket, Boolean>());
    private final ExecutorService pool;
    private final Thread acceptThread;
    private final ConnectionHandler handler;
    private volatile int readTimeoutMillis = 10_000;

    LoopbackHttpSupport(String threadPrefix, ConnectionHandler handler) throws IOException {
        this.handler = handler;
        this.serverSocket = new ServerSocket();
        this.serverSocket.setReuseAddress(true);
        this.serverSocket.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
        this.pool = Executors.newCachedThreadPool(daemonFactory(threadPrefix + "-conn-"));
        final int port = serverSocket.getLocalPort();
        this.acceptThread = new Thread(new Runnable() {
            @Override public void run() {
                acceptLoop();
            }
        }, threadPrefix + "-accept-" + port);
        this.acceptThread.setDaemon(true);
        this.acceptThread.start();
    }

    private static ThreadFactory daemonFactory(final String prefix) {
        return new ThreadFactory() {
            private final AtomicLong seq = new AtomicLong(0L);
            @Override public Thread newThread(Runnable r) {
                Thread t = new Thread(r, prefix + seq.incrementAndGet());
                t.setDaemon(true);
                return t;
            }
        };
    }
    int port() {
        return serverSocket.getLocalPort();
    }

    String baseUrl() {
        return "http://127.0.0.1:" + serverSocket.getLocalPort();
    }

    boolean isRunning() {
        return !closed.get() && !serverSocket.isClosed();
    }

    void setReadTimeoutMillis(int readTimeoutMillis) {
        this.readTimeoutMillis = readTimeoutMillis;
    }

    private void acceptLoop() {
        while (!closed.get() && !serverSocket.isClosed()) {
            try {
                final Socket socket = serverSocket.accept();
                openSockets.add(socket);
                try {
                    pool.execute(new Runnable() {
                        @Override public void run() {
                            serveConnection(socket);
                        }
                    });
                } catch (RuntimeException rejected) {
                    openSockets.remove(socket);
                    closeQuietly(socket);
                }
            } catch (SocketException e) {
                if (closed.get() || serverSocket.isClosed()) return;
            } catch (IOException ignored) {
                if (closed.get()) return;
            }
        }
    }

    private void serveConnection(Socket socket) {
        try {
            socket.setSoTimeout(readTimeoutMillis);
            socket.setTcpNoDelay(true);
            Request req = readRequest(socket, sequence.incrementAndGet());
            if (req == null) return;
            handler.handle(req, socket);
        } catch (Exception ignored) {
            // 连接异常由客户端侧断言观察；服务端绝不因单连接异常退出 accept 循环
        } finally {
            openSockets.remove(socket);
            closeQuietly(socket);
        }
    }

    /** 落库后模拟进程崩溃：立刻 RST 关闭监听 socket 与全部已打开连接。 */
    void crashNow() {
        closed.set(true);
        try {
            serverSocket.close();
        } catch (IOException ignored) { }
        for (Socket s : openSockets) {
            resetAndClose(s);
        }
        openSockets.clear();
        pool.shutdownNow();
    }

    void close() {
        if (!closed.compareAndSet(false, true)) return;
        try {
            serverSocket.close();
        } catch (IOException ignored) { }
        for (Socket s : openSockets) {
            closeQuietly(s);
        }
        openSockets.clear();
        pool.shutdownNow();
        if (Thread.currentThread() != acceptThread) {
            try {
                acceptThread.join(2000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    static void closeQuietly(Socket s) {
        if (s == null) return;
        try { s.close(); } catch (IOException ignored) { }
    }

    static void resetAndClose(Socket s) {
        if (s == null) return;
        try { s.setSoLinger(true, 0); } catch (Exception ignored) { }
        closeQuietly(s);
    }

    private static Request readRequest(Socket socket, long seq) throws IOException {
        InputStream in = new BufferedInputStream(socket.getInputStream());
        String requestLine = readLine(in, 16 * 1024);
        if (requestLine == null || requestLine.trim().isEmpty()) return null;
        String[] parts = requestLine.split(" ");
        if (parts.length < 2) throw new IOException("非法请求行");
        String method = parts[0].toUpperCase(Locale.ROOT);
        String rawTarget = parts[1];

        Map<String, String> headers = new LinkedHashMap<String, String>();
        int headerBytes = 0;
        while (true) {
            String line = readLine(in, 32 * 1024);
            if (line == null) throw new EOFException("请求头未读完连接关闭");
            headerBytes += line.length();
            if (headerBytes > 64 * 1024) throw new IOException("请求头过大");
            if (line.isEmpty()) break;
            int colon = line.indexOf(':');
            if (colon > 0) {
                String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                String value = line.substring(colon + 1).trim();
                headers.put(name, value);
            }
        }

        byte[] body = new byte[0];
        String te = headers.get("transfer-encoding");
        if (te != null && te.toLowerCase(Locale.ROOT).contains("chunked")) {
            body = readChunkedBody(in);
        } else {
            String cl = headers.get("content-length");
            if (cl != null) {
                long len;
                try { len = Long.parseLong(cl.trim()); }
                catch (NumberFormatException e) { throw new IOException("非法 Content-Length"); }
                if (len < 0 || len > 32L * 1024L * 1024L) throw new IOException("请求体超限");
                body = readFully(in, (int) len);
            }
        }

        String path = rawTarget;
        String rawQuery = "";
        int q = rawTarget.indexOf('?');
        if (q >= 0) {
            path = rawTarget.substring(0, q);
            rawQuery = rawTarget.substring(q + 1);
        }
        Map<String, String> query = parseQuery(rawQuery);
        return new Request(seq, method, rawTarget, path, query, headers, body, socket.getPort());
    }

    private static byte[] readChunkedBody(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (true) {
            String sizeLine = readLine(in, 1024);
            if (sizeLine == null) throw new EOFException("chunk 长度未读到 EOF");
            int semi = sizeLine.indexOf(';');
            String hex = (semi >= 0 ? sizeLine.substring(0, semi) : sizeLine).trim();
            int size = Integer.parseInt(hex, 16);
            if (size == 0) {
                while (true) {
                    String trailer = readLine(in, 8192);
                    if (trailer == null || trailer.isEmpty()) break;
                }
                return out.toByteArray();
            }
            if (size < 0 || out.size() + size > 32 * 1024 * 1024) throw new IOException("chunk 过大");
            out.write(readFully(in, size));
            readLine(in, 16); // 消费 chunk 末尾 CRLF
        }
    }

    private static byte[] readFully(InputStream in, int len) throws IOException {
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) throw new EOFException("请求体未读完连接关闭");
            off += n;
        }
        return buf;
    }

    private static String readLine(InputStream in, int maxLen) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(64);
        while (true) {
            int b = in.read();
            if (b < 0) {
                if (buf.size() == 0) return null;
                break;
            }
            if (b == '\n') break;
            if (b != '\r') buf.write(b);
            if (buf.size() > maxLen) throw new IOException("行过长");
        }
        return new String(buf.toByteArray(), StandardCharsets.UTF_8);
    }

    private static Map<String, String> parseQuery(String rawQuery) throws IOException {
        Map<String, String> map = new LinkedHashMap<String, String>();
        if (rawQuery == null || rawQuery.isEmpty()) return map;
        String[] pairs = rawQuery.split("&");
        for (String p : pairs) {
            if (p.isEmpty()) continue;
            int eq = p.indexOf('=');
            String k = eq >= 0 ? p.substring(0, eq) : p;
            String v = eq >= 0 ? p.substring(eq + 1) : "";
            map.put(URLDecoder.decode(k, "UTF-8"), URLDecoder.decode(v, "UTF-8"));
        }
        return map;
    }

    static void sendResponse(Socket socket, int status, String contentType, Map<String, String> extraHeaders,
                             byte[] body) throws IOException {
        sendResponseInternal(socket, status, contentType, extraHeaders, body, body.length);
    }

    /** 声明完整长度但只写前半段后关闭，制造确定的「响应中途断流」unexpected EOF。 */
    static void sendPartialThenClose(Socket socket, int status, String contentType,
                                     byte[] partialBody, int declaredTotalLength) throws IOException {
        sendResponseInternal(socket, status, contentType, null, partialBody, declaredTotalLength);
    }

    private static void sendResponseInternal(Socket socket, int status, String contentType,
                                             Map<String, String> extraHeaders, byte[] body,
                                             int declaredLength) throws IOException {
        StringBuilder head = new StringBuilder();
        head.append("HTTP/1.1 ").append(status).append(' ').append(reasonPhrase(status)).append("\r\n");
        if (contentType != null && !contentType.isEmpty()) {
            head.append("Content-Type: ").append(contentType).append("\r\n");
        }
        head.append("Content-Length: ").append(declaredLength).append("\r\n");
        head.append("Connection: close\r\n");
        if (extraHeaders != null) {
            for (Map.Entry<String, String> e : extraHeaders.entrySet()) {
                String key = e.getKey();
                if (key.equalsIgnoreCase("Content-Length") || key.equalsIgnoreCase("Connection")
                        || key.equalsIgnoreCase("Content-Type")) continue;
                head.append(key).append(": ").append(e.getValue()).append("\r\n");
            }
        }
        head.append("\r\n");
        OutputStream out = socket.getOutputStream();
        out.write(head.toString().getBytes(StandardCharsets.UTF_8));
        if (body != null && body.length > 0) out.write(body);
        out.flush();
    }

    /** 只写原始字节（例如不完整响应头）后由调用方关闭 socket。 */
    static void writeRaw(Socket socket, String raw) throws IOException {
        OutputStream out = socket.getOutputStream();
        out.write(raw.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    /**
     * 等待客户端断开（EOF / RST）或到达有界超时，或服务器 close 唤醒退出；不永久占用线程。
     * 返回退出原因描述：client_closed / client_reset / max_hang_elapsed / server_closed。
     */
    String awaitClientGoneOrTimeout(Socket socket, long maxMillis) {
        long deadline = System.nanoTime() + Math.max(1L, maxMillis) * 1_000_000L;
        byte[] one = new byte[1];
        InputStream in;
        try {
            in = socket.getInputStream();
        } catch (IOException e) {
            return "server_closed";
        }
        while (isRunning() && !socket.isClosed()) {
            long remainMillis = (deadline - System.nanoTime()) / 1_000_000L;
            if (remainMillis <= 0L) return "max_hang_elapsed";
            try {
                socket.setSoTimeout((int) Math.max(20L, Math.min(100L, remainMillis)));
                int r = in.read(one);
                if (r < 0) return "client_closed";
                // 忽略挂起期间客户端多写的字节，继续等断开
            } catch (SocketTimeoutException e) {
                // 继续条件循环
            } catch (IOException e) {
                if (!isRunning()) return "server_closed";
                return "client_reset";
            }
        }
        return "server_closed";
    }

    /** 慢响应前等待：期间若客户端已断开则提前返回 false（调用方据此不再写响应）。 */
    boolean awaitDelayUnlessDisconnected(Socket socket, long delayMillis) {
        long deadline = System.nanoTime() + Math.max(0L, delayMillis) * 1_000_000L;
        byte[] one = new byte[1];
        InputStream in;
        try {
            in = socket.getInputStream();
        } catch (IOException e) {
            return false;
        }
        while (isRunning()) {
            long remainMillis = (deadline - System.nanoTime()) / 1_000_000L;
            if (remainMillis <= 0L) return true;
            try {
                socket.setSoTimeout((int) Math.max(20L, Math.min(50L, remainMillis)));
                int r = in.read(one);
                if (r < 0) return false;
            } catch (SocketTimeoutException e) {
                // 到点继续
            } catch (IOException e) {
                return false;
            }
        }
        return false;
    }

    private static String reasonPhrase(int status) {
        switch (status) {
            case 200: return "OK";
            case 201: return "Created";
            case 202: return "Accepted";
            case 204: return "No Content";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 409: return "Conflict";
            case 429: return "Too Many Requests";
            case 500: return "Internal Server Error";
            case 502: return "Bad Gateway";
            case 503: return "Service Unavailable";
            case 504: return "Gateway Timeout";
            default: return "Status";
        }
    }
}
