package com.minion.core.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;

/**
 * 配置文件里的凭据引用（2026-12-07 W4）：磁盘上写 {@code secret:<密钥名>}，读进来换成明文。
 * 密钥名里只有字母、数字和 {@code . _ -}，与 {@link SecretStore} 的命名规则一致。
 */
public final class SecretRef {

    public static final String PREFIX = "secret:";

    /** 由配置文件自动管理的密钥名前缀（tools.json / mcp.json 里的凭据）；Secrets 工具不碰这些条目 */
    public static final String MANAGED_PREFIX = "cred.";

    private static final int MAX_NAME = 80;
    /** 可读片段的长度上限：留出哈希和前后缀的余量，拼出来的密钥名不超过 80 个字符 */
    private static final int READABLE = 24;

    private SecretRef() { }

    /** 值是不是引用；是则返回密钥名，否则返回 null */
    public static String parse(String value) {
        if (value == null || !value.startsWith(PREFIX)) return null;
        String name = value.substring(PREFIX.length()).trim();
        return name.isEmpty() ? null : name;
    }

    public static String format(String name) {
        return PREFIX + name;
    }

    /** 这条密钥是不是配置文件自动管理的 */
    public static boolean isManaged(String name) {
        return name != null && name.startsWith(MANAGED_PREFIX);
    }

    /** 哪些 header / env 的值当凭据：鉴权头，以及名字里带 token / secret / key / password 的（不分大小写） */
    public static boolean isSecretKey(String key) {
        String name = key == null ? "" : key.toLowerCase(Locale.ROOT);
        return name.equals("authorization") || name.contains("token") || name.contains("secret")
                || name.contains("key") || name.contains("password");
    }

    /**
     * 条目名的可读片段加短哈希，总长不超过 31：中文名、空格被换成下划线；a b 与 a_b 这类换完撞车的，
     * 由哈希区分。数据源、连接、MCP 服务器改名后密钥名随之改变（旧名下的条目由存储方回收）。
     */
    public static String slug(String text) {
        String source = text == null ? "" : text.trim();
        StringBuilder readable = new StringBuilder();
        for (int i = 0; i < source.length() && readable.length() < READABLE; i++) {
            char c = source.charAt(i);
            boolean plain = c < 0x80 && (Character.isLetterOrDigit(c) || c == '_' || c == '-');
            readable.append(plain ? Character.toLowerCase(c) : '_');
        }
        return readable.append('-').append(shortHash(source)).toString();
    }

    /** 拼密钥名：各段用点连接。超长或含非法字符说明调用方拼错了，直接抛，不留到落盘时才炸 */
    public static String name(String... parts) {
        StringBuilder out = new StringBuilder();
        for (String part : parts) {
            if (out.length() > 0) out.append('.');
            out.append(part);
        }
        String name = out.toString();
        if (!name.matches("[A-Za-z0-9._-]{1," + MAX_NAME + "}"))
            throw new IllegalArgumentException("密钥名不合法: " + name);
        return name;
    }

    private static String shortHash(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < 3; i++) out.append(String.format("%02x", digest[i] & 0xff));
            return out.toString();
        } catch (NoSuchAlgorithmException missing) {
            throw new IllegalStateException("JDK 缺少 SHA-256", missing);
        }
    }
}
