package com.minion.core.agent;

import com.minion.core.tools.AtomicFiles;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 计划任务扩展授权的封条（2026-12-10 审计 P1 #28）。jobs.json 在工作区里，模型用写文件工具或 shell 就能改一行；
 * 「只读数据库查询、内网站点检索、写交付目录」却只能是用户在确认卡上点过“允许”才有的。所以带授权的记录盖一个
 * HMAC-SHA256（盖在整条任务定义上，见 {@link LocalJobs} 的 sealedText），密钥是安装目录下的一串随机字节
 * （{jarDir}/.minion/automation.key，工作区之外），第一次要盖的时候才生成。账本加载时对不上的，授权收回。
 *
 * <p>密钥文件只用来防篡改，不是秘密凭据：它挡的是「只改工作区里的文件就给自己加授权」这条路；
 * 能在安装目录里读写的人本来就不在这道防线的范围内。
 */
public final class GrantSeal {
    public static final int KEY_BYTES = 32;

    public enum Verdict { VALID, INVALID, KEY_UNAVAILABLE }

    /** 同一个密钥文件只生成一次：两个会话同时第一次用的时候，后到的读先写的那份 */
    private static final Object CREATE_LOCK = new Object();
    private static final SecureRandom RANDOM = new SecureRandom();
    private final Path keyFile;
    private byte[] key;

    public GrantSeal(Path keyFile) { this.keyFile = keyFile.toAbsolutePath().normalize(); }

    /** 安装目录下那一个（{jarDir}/.minion/automation.key） */
    public static GrantSeal forHome(Path jarDir) { return new GrantSeal(jarDir.resolve(".minion").resolve("automation.key")); }

    Path keyFile() { return keyFile; }

    /** 盖封条；密钥还没有就生成一个 */
    public String sign(String text) throws IOException {
        try { return hex(mac(load(true), text)); }
        catch (GeneralSecurityException unavailable) { throw new IOException("本机没有 HmacSHA256，扩展授权保存不了", unavailable); }
    }

    /**
     * 封条对不对。密钥文件在、却一时读不出来（被别的程序占着之类）算 KEY_UNAVAILABLE——调用方这时不要没收授权，
     * 等下次启动再说；文件内容不对长度则算 INVALID（换一把新密钥也验不了旧封条，留着没有意义）。
     */
    public Verdict verify(String text, String proof) {
        if (proof == null || proof.isEmpty()) return Verdict.INVALID;
        byte[] key;
        try { key = load(false); }
        catch (CorruptKeyException corrupt) { return Verdict.INVALID; }
        catch (IOException unreadable) { return Verdict.KEY_UNAVAILABLE; }
        if (key == null) return Verdict.INVALID;             // 还没有密钥：带封条的记录不是这个安装盖的
        try {
            return MessageDigest.isEqual(hex(mac(key, text)).getBytes(StandardCharsets.US_ASCII),
                    proof.getBytes(StandardCharsets.US_ASCII)) ? Verdict.VALID : Verdict.INVALID;
        } catch (GeneralSecurityException unavailable) { return Verdict.INVALID; }
    }

    /** 读密钥；create=true 且还没有就生成一个。不生成又没有时返回 null */
    private byte[] load(boolean create) throws IOException {
        synchronized (CREATE_LOCK) {
            if (key != null) return key;
            byte[] loaded = null;
            if (Files.exists(keyFile)) loaded = Files.readAllBytes(keyFile);
            else if (create) {
                loaded = new byte[KEY_BYTES];
                RANDOM.nextBytes(loaded);
                AtomicFiles.writeBytes(keyFile, loaded);
            }
            if (loaded != null && loaded.length != KEY_BYTES)
                throw new CorruptKeyException("扩展授权的密钥文件不是 " + KEY_BYTES + " 字节: " + keyFile
                        + "；删除它之后重新启动，已经授予的扩展授权需要重新授一次");
            key = loaded;
            return key;
        }
    }

    private static byte[] mac(byte[] key, String text) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(text.getBytes(StandardCharsets.UTF_8));
    }

    private static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) out.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
        return out.toString();
    }

    private static final class CorruptKeyException extends IOException {
        private static final long serialVersionUID = 1L;
        CorruptKeyException(String message) { super(message); }
    }
}
