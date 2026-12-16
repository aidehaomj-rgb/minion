package com.minion.core.plugins;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

/**
 * 能力补齐 WP18：签名与发布手册（{@code docs/PLUGIN-AUTHORING-AND-SIGNING.md}）里的 openssl 命令照原文跑一遍——
 * 生成私钥、导出公钥、签名、验签；minion 自己的包体检认这份签名；轮换（新钥并存、旧钥撤下）和撤销（拿掉公钥）的效果。
 * 私钥只在测试的临时目录里（出临时目录即销毁），不进包、不进输出；这台机器上找不到 openssl 时跳过。
 * 手册里写的命令和这里跑的命令逐条对得上（手册改了命令、这里没改，或者反过来，都过不了）。
 */
public class PluginSigningHandbookTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    /** 手册里的命令（原文；{…} 是测试里替换掉的那几个路径） */
    static final String GENKEY = "openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:3072 -out vendor-2027.pem";
    static final String PUBOUT = "openssl pkey -in vendor-2027.pem -pubout -out vendor-2027.pub";
    static final String SIGN = "openssl dgst -sha256 -sign vendor-2027.pem -out .minion-plugin/signature.sig .minion-plugin/plugin.json";
    static final String VERIFY = "openssl dgst -sha256 -verify vendor-2027.pub -signature .minion-plugin/signature.sig .minion-plugin/plugin.json";

    private static String openssl() {
        for (String candidate : new String[]{"openssl", "C:\\Program Files\\Git\\usr\\bin\\openssl.exe",
                "C:\\Program Files (x86)\\Git\\usr\\bin\\openssl.exe", "C:\\msys64\\ucrt64\\bin\\openssl.exe"}) {
            try {
                Process process = new ProcessBuilder(candidate, "version").redirectErrorStream(true).start();
                if (!process.waitFor(20, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    continue;
                }
                return process.exitValue() == 0 ? candidate : null;
            } catch (IOException notThere) {
                // 这一个路径上没有 openssl，试下一个
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        return null;
    }

    /** 在 dir 下跑一条 openssl 命令；返回输出（出错时把 openssl 的话带进断言——里面不会有私钥） */
    private static String openssl(String executable, Path dir, String... arguments) throws Exception {
        List<String> command = new ArrayList<String>(Arrays.asList(executable));
        command.addAll(Arrays.asList(arguments));
        Process process = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).start();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (InputStream in = process.getInputStream()) {
            byte[] buffer = new byte[4096];
            int read;
            while ((read = in.read(buffer)) >= 0) output.write(buffer, 0, read);
        }
        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            fail("openssl 没有按时结束: " + String.join(" ", arguments));
        }
        String text = new String(output.toByteArray(), StandardCharsets.UTF_8);
        assertEquals("openssl " + String.join(" ", arguments) + " 的输出: " + text, 0, process.exitValue());
        return text;
    }

    private static PluginValidator.Report validate(Path jar, Path plugin, boolean requireSignature) {
        return PluginValidator.validate(new PluginInstaller(jar, new PluginMarketplace(jar), requireSignature), true, plugin);
    }

    private static boolean mentions(Iterable<String> lines, String needle) {
        for (String line : lines) if (line.contains(needle)) return true;
        return false;
    }

    @Test public void theHandbookCommandsProduceASignatureThatMinionVerifiesRotatesAndRevokes() throws Exception {
        String openssl = openssl();
        assumeTrue("这台机器上没有 openssl（手册的命令没法实测）", openssl != null);
        Path jar = tmp.newFolder("jar").toPath();
        Path work = tmp.newFolder("work").toPath();
        Path keys = Files.createDirectories(work.resolve("keys"));                 // 管理员的机器：私钥单独放，不在包里
        Path plugin = GoldenPlugin.sealed(work.resolve(GoldenPlugin.NAME));       // 先封好 integrity，最后才签
        Path trusted = jar.resolve(".minion").resolve("trusted-keys");

        // ===== 手册 1–2：生成私钥、导出公钥、下发到每台 minion 的 trusted-keys =====
        openssl(openssl, keys, "genpkey", "-algorithm", "RSA", "-pkeyopt", "rsa_keygen_bits:3072", "-out", "vendor-2027.pem");
        openssl(openssl, keys, "pkey", "-in", "vendor-2027.pem", "-pubout", "-out", "vendor-2027.pub");
        Files.createDirectories(trusted);
        Files.copy(keys.resolve("vendor-2027.pub"), trusted.resolve("vendor-2027.pub"));

        // ===== 手册 3–4：签 plugin.json、用公钥验一遍 =====
        openssl(openssl, plugin, "dgst", "-sha256", "-sign", keys.resolve("vendor-2027.pem").toString(),
                "-out", ".minion-plugin/signature.sig", ".minion-plugin/plugin.json");
        assertTrue(openssl(openssl, plugin, "dgst", "-sha256", "-verify", keys.resolve("vendor-2027.pub").toString(),
                "-signature", ".minion-plugin/signature.sig", ".minion-plugin/plugin.json").contains("Verified OK"));

        // ===== 手册 5：minion 自己认这份签名；强制验签的环境里也装得上 =====
        PluginValidator.Report verified = validate(jar, plugin, false);
        assertTrue(verified.text(), verified.valid());
        assertTrue(verified.text(), mentions(verified.facts(), "数字签名验过了（公钥 vendor-2027.pub）"));
        assertFalse(verified.text(), mentions(verified.notices(), "没有数字签名"));
        assertTrue(validate(jar, plugin, true).valid());

        // ===== 轮换：新私钥、新公钥先下发（两把并存），包改用新钥签名 =====
        openssl(openssl, keys, "genpkey", "-algorithm", "RSA", "-pkeyopt", "rsa_keygen_bits:3072", "-out", "vendor-2028.pem");
        openssl(openssl, keys, "pkey", "-in", "vendor-2028.pem", "-pubout", "-out", "vendor-2028.pub");
        Files.copy(keys.resolve("vendor-2028.pub"), trusted.resolve("vendor-2028.pub"));
        String signWith = "dgst", sha256 = "-sha256", sign = "-sign", out = "-out", signature = ".minion-plugin/signature.sig",
                manifest = ".minion-plugin/plugin.json";
        openssl(openssl, plugin, signWith, sha256, sign, keys.resolve("vendor-2028.pem").toString(), out, signature, manifest);
        PluginValidator.Report rotated = validate(jar, plugin, true);
        assertTrue(rotated.text(), rotated.valid());
        assertTrue(rotated.text(), mentions(rotated.facts(), "数字签名验过了（公钥 vendor-2028.pub）"));

        // 每台 minion 都有了新公钥之后，旧公钥撤下：新钥签的包照常；再用旧钥签的包不再被信任
        Files.delete(trusted.resolve("vendor-2027.pub"));
        assertTrue("新钥签的包：旧钥撤下之后照常", validate(jar, plugin, true).valid());
        openssl(openssl, plugin, signWith, sha256, sign, keys.resolve("vendor-2027.pem").toString(), out, signature, manifest);
        PluginValidator.Report retired = validate(jar, plugin, false);
        assertFalse("只用旧钥签的包：旧钥撤下之后按签名无效处理，不管强不强制验签", retired.valid());
        assertTrue(retired.text(), mentions(retired.errors(), "插件包的数字签名无效"));

        // ===== 撤销：把公钥从 trusted-keys 里拿掉就是撤销这把钥 =====
        openssl(openssl, plugin, signWith, sha256, sign, keys.resolve("vendor-2028.pem").toString(), out, signature, manifest);
        assertTrue(validate(jar, plugin, false).valid());
        Files.delete(trusted.resolve("vendor-2028.pub"));
        PluginValidator.Report revoked = validate(jar, plugin, false);
        assertFalse(revoked.text(), revoked.valid());
        assertTrue(revoked.text(), mentions(revoked.errors(), "插件包的数字签名无效"));

        // ===== 私钥不在包里，也不在离线包里 =====
        Path zip = GoldenPlugin.zip(plugin, work.resolve("golden-demo-1.0.0.zip"));
        List<String> entries = new ArrayList<String>();
        try (ZipFile archive = new ZipFile(zip.toFile())) {
            for (java.util.Enumeration<? extends ZipEntry> e = archive.entries(); e.hasMoreElements(); ) entries.add(e.nextElement().getName());
        }
        for (String entry : entries) assertFalse("离线包里不该有私钥: " + entry, entry.endsWith(".pem"));
        assertTrue(entries.contains(GoldenPlugin.NAME + "/.minion-plugin/signature.sig"));
    }

    @Test public void theHandbookListsExactlyTheCommandsThisTestRuns() throws Exception {
        Path handbook = Paths.get("docs", "PLUGIN-AUTHORING-AND-SIGNING.md");
        assertTrue("手册不在仓库里: " + handbook.toAbsolutePath(), Files.isRegularFile(handbook));
        String text = new String(Files.readAllBytes(handbook), StandardCharsets.UTF_8).replace("\r\n", "\n");
        for (String command : new String[]{GENKEY, PUBOUT, SIGN, VERIFY})
            assertTrue("手册里没有这条命令（测试跑的和手册写的对不上）: " + command, text.contains(command));
        assertTrue(text, text.contains("plugins.requireSignature=true"));
        assertTrue(text, text.contains("minion plugin validate"));
        // 命令正文的参数占位符：golden 第一版写错过，手册里要写明
        assertTrue(text, text.contains("不要写 `${ARGUMENTS}`") && text.contains("用 `$ARGUMENTS`"));
    }
}
