package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;

/**
 * 站点能力包（P2-1）：一份带 RSA 签名的 JSON，里面是一个站点的档案字段。离线验签通过之后，它变成一份只含白名单字段的补丁，
 * 交给 {@link BrowserActionTool} 的 site_save 原来的那一段去合并、校验、确认、写盘——这里不写档案、不弹确认卡，也不认识档案库。
 *
 * <p>包的格式：{@code {"format":"minion-site-pack-v1","site":{…},"signature":"…"}}。签名原文是 {@link #canonicalSiteBytes} 对 site 子对象的输出，
 * 算法 SHA256withRSA；验签的公钥是 tools.json 的 {@code browser.siteManifestPublicKey}（X.509 SubjectPublicKeyInfo 的 Base64）。</p>
 *
 * <p>site 里只认 {@code id name entryUrl notes origins paths selectors timeouts}。{@code login} 和脚本、命令、凭据这类字段出现就拒绝；
 * 别的不认识的字段（{@code denyClickText} 也在内）忽略、原名记进 ignoredFields——{@code denyClickText} 决定以后在这个站点上哪些点击要确认，
 * 只能手写、永远不从包里读。</p>
 */
final class SiteManifest {
    static final String FORMAT = "minion-site-pack-v1";
    static final String DISABLED = "manifest_disabled";
    static final String REJECTED = "manifest_rejected";
    static final String KEY_MISSING = "manifest_public_key_missing";
    static final String BAD_SIGNATURE = "signature_invalid";

    /** site 里认的字段；id 必带，其余几个按这个顺序进 appliedFields */
    private static final String[] FIELDS = {"id", "name", "entryUrl", "notes", "origins", "paths", "selectors", "timeouts"};
    private static final List<String> KNOWN = Arrays.asList(FIELDS);
    /** 出现就拒绝的字段名：登录方式、脚本命令、凭据都不从包里读。比较不看大小写、首尾空白和中间的下划线 / 连字符 / 空格（两边都按 sensitiveForm 归一），清单里写的是归一之后的样子 */
    private static final List<String> SENSITIVE = Collections.unmodifiableList(Arrays.asList(
            "login", "script", "scripts", "command", "commands", "credential", "credentials", "password", "passwd", "token", "cookie", "cookies",
            "header", "headers", "javascript", "eval", "execute", "exec", "shell", "bash", "secret", "secrets", "apikey", "authorization"));
    /** SENSITIVE 的每一项归一之后的样子；比较只认它 */
    private static final List<String> SENSITIVE_FORMS = sensitiveForms();
    /** 档案最多三层（site → timeouts → 数值）：再深的一定不是档案。解析器是递归的，几万层「[[[[」会把线程栈打穿，所以解析之前先数 */
    private static final int MAX_DEPTH = 32;
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private SiteManifest() { }

    /** 验不过、格式不对、带了不该带的字段：{@link #code} 是给程序看的那个，说明是一句中文 */
    static final class Rejected extends Exception {
        final String code;

        Rejected(String code, String message) {
            super(message);
            this.code = code;
        }
    }

    /** 验签通过之后可以从包里取的东西：补丁只含白名单字段（id 在内） */
    static final class Verified {
        final JsonObject patch = new JsonObject();
        final List<String> appliedFields = new ArrayList<String>();
        final List<String> ignoredFields = new ArrayList<String>();

        private Verified() { }

        /** 包里的 id（已去首尾空白） */
        String siteId() { return patch.get("id").getAsString().trim(); }
    }

    /**
     * 确定性规范化：递归；对象的键按 {@link String#compareTo} 排序；紧凑输出，没有空白；数字用原始字面量；
     * 字符串转义引号、反斜杠和控制字符（小于 0x20 的写成「反斜杠 u 加四位十六进制」，换行 / 回车 / 制表用短写法），非 ASCII 字符原样输出。
     * 产出 UTF-8 字节；签名和验签都只调这一个方法。
     */
    static byte[] canonicalSiteBytes(JsonObject site) {
        StringBuilder out = new StringBuilder();
        write(site, out);
        return out.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static void write(JsonElement element, StringBuilder out) {
        if (element == null || element.isJsonNull()) {
            out.append("null");
        } else if (element.isJsonPrimitive()) {
            JsonPrimitive primitive = element.getAsJsonPrimitive();
            if (primitive.isBoolean()) out.append(primitive.getAsBoolean());
            else if (primitive.isNumber()) out.append(primitive.getAsNumber().toString());
            else quote(primitive.getAsString(), out);
        } else if (element.isJsonArray()) {
            out.append('[');
            boolean first = true;
            for (JsonElement item : element.getAsJsonArray()) {
                if (!first) out.append(',');
                first = false;
                write(item, out);
            }
            out.append(']');
        } else if (element.isJsonObject()) {
            JsonObject object = element.getAsJsonObject();
            out.append('{');
            boolean first = true;
            for (String key : new TreeSet<String>(object.keySet())) {
                if (!first) out.append(',');
                first = false;
                quote(key, out);
                out.append(':');
                write(object.get(key), out);
            }
            out.append('}');
        } else {
            throw new IllegalStateException("不认识的 JSON 元素");
        }
    }

    /** 逐个 UTF-16 单元转义。落单的代理项写成转义序列：直接交给 UTF-8 编码会变成「?」，那样两个不同的串会得到同一份字节、同一把签名验得过 */
    private static void quote(String text, StringBuilder out) {
        out.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '"') out.append("\\\"");
            else if (c == '\\') out.append("\\\\");
            else if (c == '\n') out.append("\\n");
            else if (c == '\r') out.append("\\r");
            else if (c == '\t') out.append("\\t");
            else if (c < 0x20) unicode(out, c);
            else if (Character.isHighSurrogate(c) && i + 1 < text.length() && Character.isLowSurrogate(text.charAt(i + 1))) {
                out.append(c).append(text.charAt(++i));
            } else if (Character.isSurrogate(c)) unicode(out, c);
            else out.append(c);
        }
        out.append('"');
    }

    private static void unicode(StringBuilder out, char c) {
        out.append("\\u");
        for (int shift = 12; shift >= 0; shift -= 4) out.append(HEX[(c >>> shift) & 0xF]);
    }

    /** 公钥配置去掉全部空白（粘贴进来常带换行）；空的 = 没配 */
    static String publicKeyText(String configured) {
        return configured == null ? "" : configured.replaceAll("\\s+", "");
    }

    /**
     * 解析、检查、验签。顺序是先查到的先报：JSON 解析与格式 → 敏感字段 → 验签 → id → 字段类型。
     *
     * @throws Rejected 任何不通过
     */
    static Verified load(byte[] manifestBytes, String publicKeyBase64) throws IOException, Rejected {
        if (tooDeep(manifestBytes)) throw new Rejected(REJECTED, "能力包嵌套太深，不是一份站点档案");
        JsonElement root;
        try {
            root = JsonParser.parseString(new String(manifestBytes, StandardCharsets.UTF_8));
        } catch (RuntimeException broken) {
            throw new Rejected(REJECTED, "能力包不是合法的 JSON（要 UTF-8 的 JSON 对象）");
        }
        if (!root.isJsonObject()) throw new Rejected(REJECTED, "能力包的顶层要是一个 JSON 对象");
        JsonObject pack = root.getAsJsonObject();
        JsonElement format = pack.get("format");
        if (format == null || !isString(format) || !FORMAT.equals(format.getAsString()))
            throw new Rejected(REJECTED, "能力包的 format 要是 " + FORMAT);
        JsonElement siteElement = pack.get("site");
        if (siteElement == null || !siteElement.isJsonObject()) throw new Rejected(REJECTED, "能力包里要有 site（一个对象：站点的档案字段）");
        JsonObject site = siteElement.getAsJsonObject();
        String field = sensitiveKey(site);
        if (field == null) field = sensitiveKey(pack);
        if (field != null)
            throw new Rejected(REJECTED, "能力包里带了不许出现的字段「" + field + "」：登录方式、脚本命令、凭据这类内容不从包里读");
        verify(site, signatureBytes(pack.get("signature")), publicKey(publicKeyText(publicKeyBase64)));
        return whitelist(site);
    }

    private static boolean tooDeep(byte[] bytes) {
        int depth = 0;
        boolean inString = false, escaped = false;
        for (byte b : bytes) {
            if (inString) {
                if (escaped) escaped = false;
                else if (b == '\\') escaped = true;
                else if (b == '"') inString = false;
            } else if (b == '"') {
                inString = true;
            } else if (b == '{' || b == '[') {
                if (++depth > MAX_DEPTH) return true;
            } else if (b == '}' || b == ']') {
                if (depth > 0) depth--;
            }
        }
        return false;
    }

    private static byte[] signatureBytes(JsonElement signature) throws Rejected {
        if (signature == null || !isString(signature)) throw new Rejected(BAD_SIGNATURE, "能力包里没有 signature（Base64 的 SHA256withRSA 签名）");
        try {
            return Base64.getDecoder().decode(signature.getAsString());
        } catch (IllegalArgumentException notBase64) {
            throw new Rejected(BAD_SIGNATURE, "能力包的 signature 不是合法的 Base64");
        }
    }

    private static PublicKey publicKey(String base64) throws Rejected {
        if (base64.isEmpty()) throw new Rejected(KEY_MISSING, "没有配验签的公钥（tools.json 的 browser.siteManifestPublicKey）");
        byte[] encoded;
        try {
            encoded = Base64.getDecoder().decode(base64);
        } catch (IllegalArgumentException notBase64) {
            throw new Rejected(BAD_SIGNATURE, "browser.siteManifestPublicKey 不是合法的 Base64（要 X.509 SubjectPublicKeyInfo 的 Base64，不带 PEM 的起止行）");
        }
        try {
            return KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(encoded));
        } catch (GeneralSecurityException notRsa) {
            throw new Rejected(BAD_SIGNATURE, "browser.siteManifestPublicKey 解析不出 RSA 公钥（要 X.509 SubjectPublicKeyInfo 的 Base64）");
        }
    }

    private static void verify(JsonObject site, byte[] signatureBytes, PublicKey publicKey) throws Rejected {
        boolean matches;
        try {
            Signature signature = Signature.getInstance("SHA256withRSA");
            signature.initVerify(publicKey);
            signature.update(canonicalSiteBytes(site));
            matches = signature.verify(signatureBytes);
        } catch (GeneralSecurityException broken) {
            throw new Rejected(BAD_SIGNATURE, "能力包验签失败：签名和公钥对不上");
        }
        if (!matches) throw new Rejected(BAD_SIGNATURE, "能力包的签名和 site 的内容对不上（内容被改过，或者不是这把公钥签的）");
    }

    /** 只取白名单字段；其余的（denyClickText 也在内）忽略，原名记进 ignoredFields */
    private static Verified whitelist(JsonObject site) throws Rejected {
        Verified out = new Verified();
        for (String field : FIELDS) {
            if (!site.has(field)) continue;
            checkType(field, site.get(field));
            out.patch.add(field, site.get(field));
            if (!"id".equals(field)) out.appliedFields.add(field);
        }
        if (!out.patch.has("id") || !BrowserSite.ID.matcher(out.siteId()).matches())
            throw new Rejected(REJECTED, "能力包 site 里的 id 要有，而且只能是小写字母、数字、下划线、连字符（开头是字母或数字，最长 40 个字符）");
        for (Map.Entry<String, JsonElement> entry : site.entrySet())
            if (!KNOWN.contains(entry.getKey())) out.ignoredFields.add(entry.getKey());
        return out;
    }

    private static void checkType(String field, JsonElement value) throws Rejected {
        String problem = null;
        if ("id".equals(field) || "name".equals(field) || "entryUrl".equals(field) || "notes".equals(field)) {
            if (!isString(value)) problem = field + " 要是字符串";
        } else if ("origins".equals(field)) {
            JsonArray array = value.isJsonArray() ? value.getAsJsonArray() : null;
            if (array == null || array.size() == 0 || !allStrings(array)) problem = "origins 要是非空的字符串数组（scheme://host[:port]）";
        } else if ("paths".equals(field) || "selectors".equals(field)) {
            if (!value.isJsonObject() || !allStrings(value.getAsJsonObject())) problem = field + " 要是对象（名字和值都是字符串）";
        } else {
            if (!value.isJsonObject() || !allWholeNumbers(value.getAsJsonObject())) problem = "timeouts 要是对象（动作名 → 整数毫秒）";
        }
        if (problem != null) throw new Rejected(REJECTED, "能力包 site 里的 " + problem);
    }

    /** 敏感字段的名字（原文）；没有 = null。键名和清单都按 sensitiveForm 归一之后才比：api_key、Api-Key、pass word 和 apikey 是同一个 */
    private static String sensitiveKey(JsonObject object) {
        for (Map.Entry<String, JsonElement> entry : object.entrySet()) {
            if (SENSITIVE_FORMS.contains(sensitiveForm(entry.getKey()))) return entry.getKey();
        }
        return null;
    }

    /** 字段名的归一形式：小写、去首尾空白，再去掉全部下划线 / 连字符 / 空格 */
    private static String sensitiveForm(String key) {
        return key.trim().toLowerCase(Locale.ROOT).replaceAll("[_\\- ]", "");
    }

    private static List<String> sensitiveForms() {
        List<String> out = new ArrayList<String>();
        for (String name : SENSITIVE) out.add(sensitiveForm(name));
        return Collections.unmodifiableList(out);
    }

    private static boolean isString(JsonElement value) {
        return value.isJsonPrimitive() && value.getAsJsonPrimitive().isString();
    }

    private static boolean allStrings(JsonArray array) {
        for (JsonElement item : array) if (!isString(item)) return false;
        return true;
    }

    private static boolean allStrings(JsonObject object) {
        for (Map.Entry<String, JsonElement> entry : object.entrySet()) if (!isString(entry.getValue())) return false;
        return true;
    }

    /** 值都得是整数毫秒：小数、超出 long 的、写成字符串的都不算（范围 1000–120000 由 BrowserSite.problems 判） */
    private static boolean allWholeNumbers(JsonObject object) {
        for (Map.Entry<String, JsonElement> entry : object.entrySet()) {
            JsonElement value = entry.getValue();
            if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) return false;
            try {
                new BigDecimal(value.getAsString()).longValueExact();
            } catch (NumberFormatException | ArithmeticException notWhole) {
                return false;
            }
        }
        return true;
    }
}
