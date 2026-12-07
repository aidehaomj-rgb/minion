package com.minion.core.mcp;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Collection;
import java.util.Enumeration;
import java.util.Locale;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/**
 * 企业根证书（{@code mcp.ssl.trustStore}，2026-12-07 W10）：内网 MCP 服务器多用企业 CA 自签的证书，
 * JVM 默认信任库里没有，HTTPS 握手过不去。这里把企业根证书<b>叠加</b>在 JVM 默认信任之上（不是替换——
 * 公网证书照常能用），只给 MCP 的 HTTP 传输用，不影响模型 API 等其它连接。
 *
 * <p>支持的文件：JKS / PKCS12 密钥库（只要证书条目；口令见 {@code mcp.ssl.trustStorePassword}），
 * 或 PEM / DER 编码的证书文件（.pem / .crt / .cer，可以一个文件里放多张）。只用 JDK 自带的加密库。
 */
public final class McpSsl {

    /** 没配口令时按 keytool 的默认口令试（企业信任库多数就是它） */
    public static final String DEFAULT_STORE_PASSWORD = "changeit";

    private McpSsl() { }

    /**
     * 读企业信任库，得到「默认信任 + 企业根」的信任管理器。
     *
     * @param storePath 信任库文件路径；空 = 没配，返回 null（用 JVM 默认信任）
     * @return 给 OkHttp 的 sslSocketFactory 用的信任管理器
     * @throws Exception 文件不存在、口令不对、格式不认——原因写清楚，连接失败时看得见
     */
    public static X509TrustManager trustManager(String storePath, String password) throws Exception {
        if (storePath == null || storePath.trim().isEmpty()) return null;
        File file = new File(storePath.trim());
        if (!file.isFile())
            throw new Exception("mcp.ssl.trustStore 指向的文件不存在: " + file.getAbsolutePath());
        KeyStore extra = load(file, password == null || password.isEmpty() ? DEFAULT_STORE_PASSWORD : password);
        TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(extra);
        X509TrustManager enterprise = first(factory);
        if (enterprise == null) throw new Exception("mcp.ssl.trustStore 里没有可用的证书: " + file.getAbsolutePath());
        return new Combined(defaultTrustManager(), enterprise);
    }

    /** 信任管理器 → SSL 上下文（给 OkHttp 的 sslSocketFactory 用） */
    public static SSLContext context(X509TrustManager trustManager) throws java.security.GeneralSecurityException {
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[]{trustManager}, null);
        return context;
    }

    private static KeyStore load(File file, String password) throws Exception {
        String name = file.getName().toLowerCase(Locale.ROOT);
        if (name.endsWith(".pem") || name.endsWith(".crt") || name.endsWith(".cer") || name.endsWith(".cert"))
            return certificates(file);
        Exception last = null;
        for (String type : new String[]{KeyStore.getDefaultType(), "PKCS12", "JKS"}) {
            try {
                KeyStore store = KeyStore.getInstance(type);
                try (InputStream in = new FileInputStream(file)) {
                    store.load(in, password.toCharArray());
                }
                if (store.size() == 0) throw new Exception("信任库是空的: " + file.getAbsolutePath());
                return store;
            } catch (Exception attempt) {
                last = attempt;   // 换下一种类型再试
            }
        }
        throw new Exception("mcp.ssl.trustStore 读不了（不是认得的密钥库格式，或口令不对）: "
                + file.getAbsolutePath() + (last == null ? "" : " — " + last.getMessage()));
    }

    /** PEM / DER 证书文件 → 内存里的密钥库 */
    private static KeyStore certificates(File file) throws Exception {
        Collection<? extends Certificate> certs;
        try (InputStream in = new FileInputStream(file)) {
            certs = CertificateFactory.getInstance("X.509").generateCertificates(in);
        }
        if (certs == null || certs.isEmpty()) throw new Exception("证书文件里没有证书: " + file.getAbsolutePath());
        KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
        store.load(null, null);
        int i = 0;
        for (Certificate cert : certs) store.setCertificateEntry("mcp-" + (i++), cert);
        return store;
    }

    private static X509TrustManager defaultTrustManager() throws Exception {
        TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init((KeyStore) null);
        return first(factory);
    }

    private static X509TrustManager first(TrustManagerFactory factory) {
        for (TrustManager manager : factory.getTrustManagers())
            if (manager instanceof X509TrustManager) return (X509TrustManager) manager;
        return null;
    }

    /** 先按 JVM 默认信任验，不过再按企业根验；任何一步出错都算不信任 */
    private static final class Combined implements X509TrustManager {
        private final X509TrustManager system;
        private final X509TrustManager enterprise;

        Combined(X509TrustManager system, X509TrustManager enterprise) {
            this.system = system;
            this.enterprise = enterprise;
        }

        @Override public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            system.checkClientTrusted(chain, authType);
        }

        @Override public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            try {
                system.checkServerTrusted(chain, authType);
            } catch (CertificateException notPublic) {
                enterprise.checkServerTrusted(chain, authType);
            }
        }

        @Override public X509Certificate[] getAcceptedIssuers() {
            X509Certificate[] a = system.getAcceptedIssuers();
            X509Certificate[] b = enterprise.getAcceptedIssuers();
            X509Certificate[] all = new X509Certificate[a.length + b.length];
            System.arraycopy(a, 0, all, 0, a.length);
            System.arraycopy(b, 0, all, a.length, b.length);
            return all;
        }
    }

    /** 信任库里有几张证书（/doctor 与设置页展示用）；读不了返回 -1 */
    public static int certificateCount(String storePath, String password) {
        try {
            KeyStore store = load(new File(storePath.trim()), password == null || password.isEmpty()
                    ? DEFAULT_STORE_PASSWORD : password);
            int count = 0;
            for (Enumeration<String> e = store.aliases(); e.hasMoreElements(); )
                if (store.isCertificateEntry(e.nextElement())) count++;
            return count;
        } catch (Exception unreadable) {
            return -1;
        }
    }
}
