package com.minion.core.agent;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;

/**
 * 专用子进程夹具 main（供 P0ReceiptLossRecoveryTest 进程退出故障注入 fork）：
 * 只访问 127.0.0.1 的注入 URL，显式 Proxy.NO_PROXY，向共享账本写预记与派发后阻塞等待 HTTP 响应。
 * 主进程在服务端 awaitCommitted 后将其强杀，模拟「落库后客户端进程退出」。
 */
public final class P0ChildPostClient {
    private P0ChildPostClient() { }

    public static void main(String[] args) throws Exception {
        System.clearProperty("http.proxyHost");
        System.clearProperty("http.proxyPort");
        System.clearProperty("https.proxyHost");
        System.clearProperty("https.proxyPort");
        System.clearProperty("socksProxyHost");
        System.clearProperty("socksProxyPort");

        URL url = new URL(args[0]);
        if (!"127.0.0.1".equals(url.getHost()) || !InetAddress.getByName(url.getHost()).isLoopbackAddress()) {
            System.err.println("拒绝非 loopback 地址");
            System.exit(2);
        }
        String actionId = args[1];
        long rev = Long.parseLong(args[2]);
        String ledgerFile = args[3];
        String sessionId = args[4];
        String grantRef = args[5];

        ActionLedger ledger = new ActionLedger(Paths.get(ledgerFile), sessionId);
        ledger.recordIntentWithId(sessionId, actionId, rev, grantRef, "form_submit",
                "{\"source\":\"child\"}", false, false, "child-tool-call", "child-turn");
        ledger.markDispatched(actionId, false);

        String body = "{\"actionId\":\"" + actionId + "\",\"taskRevision\":" + rev
                + ",\"payload\":\"from-child-" + actionId + "\"}";
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setConnectTimeout(3000);
        conn.setReadTimeout(60000);
        conn.setFixedLengthStreamingMode(bytes.length);
        conn.setRequestProperty("Content-Type", "application/json;charset=UTF-8");
        conn.setRequestProperty("Connection", "close");
        System.out.println("DISPATCHED actionId=" + actionId);
        System.out.flush();
        OutputStream out = conn.getOutputStream();
        out.write(bytes);
        out.flush();
        out.close();
        int code = conn.getResponseCode();
        InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        if (in != null) {
            byte[] tmp = new byte[1024];
            int n;
            while ((n = in.read(tmp)) >= 0) buf.write(tmp, 0, n);
            in.close();
        }
        // 正常情况下子进程在收到完整响应后、向账本写 VERIFIED 前就被主进程杀掉；若真走到这里也只写 OBSERVED
        ledger.recordReceiptObserved(actionId, "child 收到响应 code=" + code + " len=" + buf.size(), false);
        System.out.println("RESPONSE code=" + code);
        System.out.flush();
    }
}
