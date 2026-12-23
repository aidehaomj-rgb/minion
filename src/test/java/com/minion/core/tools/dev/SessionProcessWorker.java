package com.minion.core.tools.dev;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.security.MessageDigest;

/** 确定性本地子进程夹具：只用 JDK 自身与 stdout/stderr/stdin，不连网络。 */
public final class SessionProcessWorker {
    private SessionProcessWorker() { }

    public static void main(String[] args) throws Exception {
        String mode = args.length > 0 ? args[0] : "exitNow";
        if ("flood".equals(mode)) {
            int total = 1_200_000;
            byte[] out = new byte[8192];
            byte[] err = new byte[8192];
            int pos = 0;
            while (pos < total) {
                for (int i = 0; i < out.length; i++) out[i] = (byte) ('A' + ((pos + i) % 26));
                for (int i = 0; i < err.length; i++) err[i] = (byte) ('0' + ((pos + i) % 10));
                int n = Math.min(out.length, total - pos);
                System.out.write(out, 0, n);
                System.out.flush();
                System.err.write(err, 0, n);
                System.err.flush();
                pos += n;
            }
            return;
        }
        if ("stdinEcho".equals(mode)) {
            System.out.print("READY\n");
            System.out.flush();
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            InputStream in = System.in;
            int b;
            while ((b = in.read()) != -1) {
                if (b == '\n') {
                    byte[] data = line.toByteArray();
                    line.reset();
                    System.out.print("LINE " + data.length + " " + sha256(data) + "\n");
                    System.out.flush();
                } else if (b != '\r') {
                    line.write(b);
                }
            }
            return;
        }
        if ("stdinSlow".equals(mode)) {
            System.out.print("SLOW_READY\n");
            System.out.flush();
            Thread.sleep(60_000L);
            return;
        }
        if ("lateOutput".equals(mode)) {
            System.out.print("first-chunk\n");
            System.out.flush();
            Thread.sleep(900L);
            System.out.print("second-chunk\n");
            System.out.flush();
            System.err.print("err-later\n");
            System.err.flush();
            Thread.sleep(200L);
            return;
        }
        if ("processTimeout".equals(mode)) {
            System.out.print("before-timeout\n");
            System.out.flush();
            Thread.sleep(60_000L);
            return;
        }
        System.out.print("bye\n");
        System.out.flush();
        System.exit(3);
    }

    private static String sha256(byte[] data) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-256").digest(data);
        StringBuilder sb = new StringBuilder();
        for (byte b : d) sb.append(String.format(java.util.Locale.ROOT, "%02x", b & 0xff));
        return sb.toString();
    }
}
