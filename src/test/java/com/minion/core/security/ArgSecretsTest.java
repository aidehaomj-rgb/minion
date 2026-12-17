package com.minion.core.security;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 启动参数里的凭据认法（{@link ArgSecrets}，2026-12-17 审计）：名单里的选项（等号、冒号、下一个参数三种写法）、凭据类的头、
 * {@code --auth} 后面的凭据和认证方式、带凭据的地址 / 连接串；普通参数里有 key、有 token、有 password 字样的键都不动
 */
public class ArgSecretsTest {

    private static List<String> list(String... args) { return Arrays.asList(args); }

    private static ArgSecrets.Spot spot(String... args) { return ArgSecrets.find(list(args), 0); }

    private static void assertSpot(int index, int from, String option, ArgSecrets.Spot spot) {
        assertNotNull("应当认出一处凭据", spot);
        assertEquals("值在第几个参数", index, spot.index);
        assertEquals("值从第几个字符起", from, spot.from);
        assertEquals(option, spot.option);
    }

    @Test public void secretOptionsAcceptTheEqualsTheColonAndTheNextArgumentForms() {
        assertEquals("api-key", ArgSecrets.secretOption("--api-key"));
        assertEquals("api-key", ArgSecrets.secretOption("--api-key=v"));
        assertEquals("api-key", ArgSecrets.secretOption("--api-key:v"));
        assertEquals("api-key", ArgSecrets.secretOption("-ApiKey:V"));
        assertEquals("token", ArgSecrets.secretOption("--TOKEN"));
        for (String ordinary : new String[]{"--key", "--keyring", "--keyboard-layout", "--private-key-file", "--token-file", "--api-keys",
                "--auth", "--auth-mode", "--header", "-H", "-v", "-", "serve", "C:\\keys\\x", "", "--monkey", "--public-key"})
            assertNull(ordinary, ArgSecrets.secretOption(ordinary));
        assertNull(ArgSecrets.secretOption(null));
        assertSpot(0, "--api-key=".length(), "api-key", spot("--api-key=v"));
        assertSpot(0, "--api-key:".length(), "api-key", spot("--api-key:v"));
        assertSpot(2, 0, "token", spot("serve", "--token", "tok"));
        assertNull("选项没有给值", spot("serve", "--token"));
        assertNull("下一个像又一个选项：前一个没有给值", spot("serve", "--token", "--verbose"));
        assertNull("空参数不当值", spot("serve", "--token", null));
        assertNull(spot("serve", "--keyring", "C:/keys"));
    }

    @Test public void headerOptionsCountOnlyWhenTheHeaderItselfIsACredential() {
        assertEquals("headers", ArgSecrets.headerOption("--headers"));
        assertEquals("header", ArgSecrets.headerOption("--header=Authorization: Bearer x"));
        assertNull(ArgSecrets.headerOption("-H"));
        assertEquals(15, ArgSecrets.headerValueStart("Authorization: Bearer abc"));
        assertEquals("冒号后面不留空格也认", 14, ArgSecrets.headerValueStart("authorization:Bearer x"));
        assertEquals("头的值是空的也认出位置", 14, ArgSecrets.headerValueStart("Authorization:"));
        assertTrue(ArgSecrets.headerValueStart("X-Goog-Api-Key: k") > 0);
        assertTrue(ArgSecrets.headerValueStart("Cookie: sid=1") > 0);
        assertTrue(ArgSecrets.headerValueStart("Set-Cookie: sid=1") > 0);
        assertTrue(ArgSecrets.headerValueStart("Proxy-Authorization: Basic x") > 0);
        for (String ordinary : new String[]{"X-Tenant: acme", "Host: example.com", "Authorization", "Bearer abc", "Autho rization: x", "", "--header"})
            assertEquals(ordinary, -1, ArgSecrets.headerValueStart(ordinary));
        assertEquals(-1, ArgSecrets.headerValueStart(null));
        assertSpot(1, 15, "header", spot("--header", "Authorization: Bearer abc"));
        assertSpot(0, "--header=".length() + 15, "header", spot("--header=Authorization: Bearer abc"));
        assertSpot(1, 15, "headers", spot("--headers", "Authorization: Bearer abc"));
        assertNull("不是凭据的头：整个参数不动", spot("--header", "X-Tenant: acme"));
        assertNull("头的选项没有给值", spot("--header"));
    }

    @Test public void authOptionsAreCredentialsOnlyWhenTheValueIsNotAMode() {
        assertEquals("auth", ArgSecrets.authOption("--auth"));
        assertEquals("authorization", ArgSecrets.authOption("--authorization"));
        for (String mode : new String[]{"none", "oauth", "OAuth2", " basic ", "bearer", "Bearer", "basic"})
            assertTrue(mode, ArgSecrets.isAuthMode(mode));
        for (String notMode : new String[]{"Bearer abc", "", "sk-123", "tok-1", null, "  "})
            assertFalse(String.valueOf(notMode), ArgSecrets.isAuthMode(notMode));
        assertSpot(1, 0, "auth", spot("--auth", "tok-1"));
        assertSpot(0, "--auth=".length(), "auth", spot("--auth=Bearer tok-1"));
        assertSpot(1, 0, "authorization", spot("--authorization", "tok-1"));
        assertNull("认证方式不是凭据", spot("--auth", "none"));
        assertNull("认证方式不是凭据（等号写法）", spot("--authorization=basic"));
        assertNull("方式后面跟着的普通参数不动（分不清那是不是凭据）", spot("--auth", "none", "serve"));
        assertNull("方式名后面跟着的参数同样不动", spot("--auth", "Bearer", "tok-1"));
        assertNull(ArgSecrets.find(null, 0));
        assertNull(ArgSecrets.find(list("serve"), 5));
    }

    @Test public void credentialedAddressesAndConnectionStringsAreWholeArgumentCredentials() {
        assertSpot(1, 0, null, spot("serve", "postgres://ro:pw@db.internal:5432/app"));
        assertSpot(0, 0, null, spot("Host=h;User Id=u;Password=pw;"));
        assertSpot(1, 0, null, spot("serve", "host=h user=u password=pw"));
        assertSpot(0, 0, null, spot("secret:cred.mcp.gw.a.4-pw"));   // 已经是引用：留着的占位
        assertSpot(0, "Authorization: ".length(), "header", spot("Authorization: "));   // 头的值解不开时剩下的残缺
        for (String ordinary : new String[]{"serve", "Mode=read;Timeout=30", "user=app", "https://plain.internal/x?mode=fast", "", "token-count=5"})
            assertNull(ordinary, spot(ordinary));
    }

    @Test public void theFirstCredentialIsFoundAndTheScanCanContinueAfterIt() {
        List<String> args = list("--verbose", "--token", "first", "--port", "8080", "--api-key:second");
        ArgSecrets.Spot first = ArgSecrets.find(args, 0);
        assertSpot(2, 0, "token", first);
        assertSpot(5, "--api-key:".length(), "api-key", ArgSecrets.find(args, first.index + 1));
        assertNull(ArgSecrets.find(args, 6));
    }

    @Test public void connectionStringsAreMaskedOnlyWhereASecretKeyCarriesAValue() {
        assertEquals("Host=h;User Id=u;Password=***;", ArgSecrets.redactPairs("Host=h;User Id=u;Password=pw;"));
        assertEquals("Host=h;Password=\"***\";", ArgSecrets.redactPairs("Host=h;Password=\"a b;c\";"));
        assertEquals("host=h user=u password=***", ArgSecrets.redactPairs("host=h user=u password=pw"));
        assertEquals("AccountName=n;AccountKey=***", ArgSecrets.redactPairs("AccountName=n;AccountKey=k"));
        assertEquals("aws_secret_access_key=*** region=cn", ArgSecrets.redactPairs("aws_secret_access_key=s region=cn"));
        assertEquals("两个凭据各打各的码", "AccessKey=***;SecretKey=***;", ArgSecrets.redactPairs("AccessKey=a;SecretKey=s;"));
        assertEquals("值里的等号不会被当成下一个键：整个值一起打码", "Password=***;", ArgSecrets.redactPairs("Password=abc==;"));
        for (String ordinary : new String[]{"Mode=read;Timeout=30", "user=app", "host=h port=5432", "TokenCount=5", "AccessKeyId=id",
                "User Id=u", "C:\\keys=x", "", "Password=", "password=\"\"", "keyword=a", "--password=pw", "{\"password\":\"x\"}",
                "https://h/x?mode=fast"})
            assertNull(ordinary, ArgSecrets.redactPairs(ordinary));
        assertNull(ArgSecrets.redactPairs(null));
    }

    @Test public void aWordOfAStoredSummaryCarriesASecretInEveryWriting() {
        String[] carried = {"--api-key=k", "--api-key:k", "--token", "--auth", "Authorization:Bearer", "X-Api-Key:", "Cookie:",
                "Proxy-Authorization:", "Password=pw", "https://u:p@h/x", "jdbc:mysql://root:pw@h/db"};
        for (String token : carried) assertTrue(token, ArgSecrets.carriesSecret(token));
        // host=h 单独一个词不带凭据（连接串里的 password 在另一个词里）
        String[] ordinary = {"npx", "-y", "mcp-remote", "https://x/mcp", "--header", "--auth-mode", "X-Tenant:", "Bearer", "user=app",
                "host=h", "Mode=read;Timeout=30", "", "  "};
        for (String token : ordinary) assertFalse(token, ArgSecrets.carriesSecret(token));
        assertFalse(ArgSecrets.carriesSecret(null));
    }
}
