package com.minion.core.plugins;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;

/**
 * 企业离线验签（2026-12-07 内网效能升级 W8）：只用 JDK 8 自带的 RSA / EC，不引第三方库。
 *
 * <p>签的是 {@code .minion-plugin/plugin.json} 的原始字节；签名的结果放在 {@code .minion-plugin/signature.sig}
 * （DER 原始签名，或 Base64 文本 / PEM 都行）。公钥放 {@code <jarDir>/.minion/trusted-keys/*.pub}，每个文件一把
 * （X.509 SubjectPublicKeyInfo，DER 或 PEM），任意一把验得过就算通过。清单里带着覆盖全部文件的 integrity 时，
 * 验签等于把整个包都盖住了——所以带签名的包必须同时带 integrity 清单（见 {@link PluginPackageVerifier}）。
 *
 * <p>内网用 openssl 签发与导出公钥（管理员在自己的机器上做，私钥不出内网）：
 * <pre>
 *   openssl dgst -sha256 -sign vendor.pem -out .minion-plugin/signature.sig .minion-plugin/plugin.json
 *   openssl pkey -in vendor.pem -pubout -out &lt;jarDir&gt;/.minion/trusted-keys/vendor.pub
 * </pre>
 */
final class PluginSignature {
    private PluginSignature() { }

    static final String FILE = "signature.sig";
    /** 仓库里能接受的公钥文件扩展名 */
    private static final String[] KEY_EXTENSIONS = {".pub", ".pem"};
    private static final int MAX_KEY_BYTES = 64 * 1024, MAX_SIGNATURE_BYTES = 64 * 1024;

    /** 验签结论 */
    static final class Status {
        static final int ABSENT = 0, VERIFIED = 1, INVALID = 2;
        final int state;
        /** 验过的那把公钥的文件名，或失败原因 */
        final String detail;

        private Status(int state, String detail) {
            this.state = state;
            this.detail = detail;
        }

        static final Status absent() { return new Status(ABSENT, "无数字签名"); }

        boolean verified() { return state == VERIFIED; }
        boolean present() { return state != ABSENT; }
    }

    /**
     * 核对一个包的签名。找不到 {@link #FILE} = ABSENT；找到就一定要有一把受信公钥验得过，否则 INVALID
     * （声称签了名却验不过的包，无论是否强制验签都按被篡改处理）。
     */
    static Status verify(Path packageDir, Path trustedKeysDir) {
        byte[] signed;
        try {
            signed = Files.readAllBytes(packageDir.resolve(".minion-plugin").resolve("plugin.json"));
        } catch (IOException unreadable) {
            return new Status(Status.INVALID, "plugin.json 读不出来");
        }
        Path file = signatureFile(packageDir);
        if (file == null) return Status.absent();
        byte[] raw;
        try {
            if (Files.size(file) > MAX_SIGNATURE_BYTES) return new Status(Status.INVALID, "signature.sig 过大");
            raw = Files.readAllBytes(file);
        } catch (IOException unreadable) {
            return new Status(Status.INVALID, "signature.sig 读不出来");
        }
        byte[] signature = decodeSignature(raw);
        if (signature == null || signature.length == 0) return new Status(Status.INVALID, "signature.sig 不是 DER 签名也不是 Base64");
        List<Path> keys = trustedKeys(trustedKeysDir);
        if (keys.isEmpty()) return new Status(Status.INVALID, "受信公钥目录里没有公钥（" + trustedKeysDir + "）");
        String failure = null;
        for (Path key : keys) {
            PublicKey publicKey = readKey(key);
            if (publicKey == null) {
                failure = key.getFileName() + " 不是合法的 RSA / EC 公钥";
                continue;
            }
            String algorithm = "RSA".equals(publicKey.getAlgorithm()) ? "SHA256withRSA"
                    : "EC".equals(publicKey.getAlgorithm()) ? "SHA256withECDSA" : null;
            if (algorithm == null) {
                failure = key.getFileName() + " 的密钥类型不支持: " + publicKey.getAlgorithm();
                continue;
            }
            try {
                Signature verifier = Signature.getInstance(algorithm);
                verifier.initVerify(publicKey);
                verifier.update(signed);
                if (verifier.verify(signature)) return new Status(Status.VERIFIED, key.getFileName().toString());
                failure = key.getFileName() + " 验签不通过";
            } catch (Exception error) {
                failure = key.getFileName() + " 验签出错: " + error.getMessage();
            }
        }
        return new Status(Status.INVALID, failure == null ? "没有受信公钥" : failure);
    }

    /** 签名文件：约定在 .minion-plugin/signature.sig；发包时放在包根的 signature.sig 也认 */
    static Path signatureFile(Path packageDir) {
        Path canonical = packageDir.resolve(".minion-plugin").resolve(FILE);
        if (Files.isRegularFile(canonical)) return canonical;
        Path root = packageDir.resolve(FILE);
        return Files.isRegularFile(root) ? root : null;
    }

    /** 受信公钥目录里的全部公钥文件（*.pub / *.pem，按文件名排序；目录不存在 = 空） */
    static List<Path> trustedKeys(Path trustedKeysDir) {
        List<Path> out = new ArrayList<Path>();
        if (trustedKeysDir == null || !Files.isDirectory(trustedKeysDir)) return out;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(trustedKeysDir)) {
            for (Path file : stream) {
                if (!Files.isRegularFile(file)) continue;
                String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
                for (String extension : KEY_EXTENSIONS) if (name.endsWith(extension)) { out.add(file); break; }
            }
        } catch (IOException ignored) {
        }
        return out;
    }

    /** X.509 SubjectPublicKeyInfo：DER 原始字节或 PEM（-----BEGIN PUBLIC KEY-----）；读不了返回 null */
    static PublicKey readKey(Path file) {
        try {
            if (Files.size(file) > MAX_KEY_BYTES) return null;
            return parseKey(Files.readAllBytes(file));
        } catch (Exception notAKey) {
            return null;
        }
    }

    static PublicKey parseKey(byte[] content) {
        byte[] der = unwrapPem(content);
        if (der == null) der = content;   // 不是文本编码：本身就是 DER
        for (String algorithm : new String[]{"RSA", "EC"}) {
            try {
                return KeyFactory.getInstance(algorithm).generatePublic(new X509EncodedKeySpec(der));
            } catch (Exception wrongType) {
                // 不是这种密钥，试下一种
            }
        }
        return null;
    }

    /** 签名文件内容 → DER 签名字节：PEM / Base64 文本就解掉包装，否则当 DER 原样用；解不出返回 null */
    static byte[] decodeSignature(byte[] raw) {
        byte[] der = unwrapPem(raw);
        if (der != null) return der;
        return raw;
    }

    /** PEM（去 armor）或纯 Base64 文本 → 原始字节；不是文本编码（DER）就返回 null */
    private static byte[] unwrapPem(byte[] content) {
        StringBuilder sb = new StringBuilder();
        for (String line : new String(content, StandardCharsets.ISO_8859_1).split("\r?\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("-----")) continue;   // PEM 的 armor 行
            sb.append(trimmed);
        }
        String text = sb.toString();
        if (text.isEmpty() || !text.matches("[A-Za-z0-9+/]+={0,2}")) return null;
        try {
            return Base64.getMimeDecoder().decode(text);
        } catch (IllegalArgumentException notBase64) {
            return null;
        }
    }

    /** 签名文件的文本形式（测试与文档用）：DER → Base64 单行 */
    static String toBase64(byte[] der) {
        return new String(Base64.getEncoder().encode(der), StandardCharsets.US_ASCII);
    }
}
