package com.minion.core.tools.browser;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.FileSystemException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 站点能力包的离线签名打包工具：生成 RSA 密钥对，把一份站点档案（site.json）规范化、签名，写成 minion 能验签导入的能力包。
 *
 * <p>只依赖 JDK，不引用 Gson 和 minion 的任何别的类：随 fat JAR 用 {@code java -cp <jar>} 带上本类的全名运行，
 * 也可以单独 {@code javac -encoding UTF-8 SitePackSigner.java} 编译以后拷到离线机器上用。
 * 也正因为这样，规范化这一段和验签那一边的 SiteManifest.canonicalSiteBytes 是两份实现，规则必须逐字节保持一致
 * （键按自然顺序排、紧凑输出、数字用原始写法、字符串逐个 UTF-16 单元转义），改动任何一边都要同步另一边。</p>
 */
public final class SitePackSigner {
    /** 能力包的格式名，要和 minion 验签那一边认的完全相同 */
    static final String FORMAT = "minion-site-pack-v1";
    private static final String PUBLIC_KEY_FILE = "public-key.txt";
    private static final String PRIVATE_KEY_FILE = "private-key-pkcs8.txt";
    /** 嵌套的上限，和 minion 读包时的口径相同：最外层算第 1 层 */
    private static final int MAX_DEPTH = 32;
    private static final char[] HEX = "0123456789abcdef".toCharArray();
    private static final String USAGE = "用法：\n"
            + "  SitePackSigner genkey <输出目录> [--force]\n"
            + "      生成 RSA 2048 密钥对：public-key.txt（公钥）、private-key-pkcs8.txt（私钥）\n"
            + "  SitePackSigner sign <私钥文件> <输入 site.json> <输出能力包.json>\n"
            + "      对 site.json 规范化以后签名，写出能力包；输出文件已经有了就覆盖\n";

    private SitePackSigner() { }

    /** 读入一份 JSON（最外层必须是对象），按签名原文的规则规范化，返回 UTF-8 字节；解析不了、最外层不是对象都报错 */
    public static byte[] canonicalize(byte[] utf8Json) throws IOException {
        if (utf8Json == null) throw new IOException("没有读到 JSON 文本：最外层必须是一个对象");
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(utf8Json)).toString();
        } catch (CharacterCodingException notUtf8) {
            throw new IOException("不是合法的 UTF-8 编码：请把 site.json 按 UTF-8 保存");
        }
        StringBuilder out = new StringBuilder();
        write(new Parser(text).document(), out);
        return out.toString().getBytes(StandardCharsets.UTF_8);
    }

    /**
     * 生成 RSA 2048 密钥对：公钥（X.509）写到 public-key.txt，私钥（PKCS#8）写到 private-key-pkcs8.txt，都是单行的 Base64。
     * 两个文件里任何一个已经存在、又不带 force：报错，一个文件都不写。
     */
    public static void generateKeyPair(Path dir, boolean force) throws IOException {
        Path publicFile = dir.resolve(PUBLIC_KEY_FILE), privateFile = dir.resolve(PRIVATE_KEY_FILE);
        if (!force) {
            if (Files.exists(publicFile, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("已经有 " + publicFile + "，不覆盖（要换一对密钥，带上 --force）");
            if (Files.exists(privateFile, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("已经有 " + privateFile + "，不覆盖（要换一对密钥，带上 --force）");
        }
        KeyPair pair;
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            pair = generator.generateKeyPair();
        } catch (GeneralSecurityException unavailable) {
            throw new IOException("这台机器上的 Java 生成不了 RSA 2048 密钥对：" + unavailable);
        }
        Files.createDirectories(dir);
        write(publicFile, Base64.getEncoder().encodeToString(pair.getPublic().getEncoded()).getBytes(StandardCharsets.UTF_8), "公钥文件");
        write(privateFile, Base64.getEncoder().encodeToString(pair.getPrivate().getEncoded()).getBytes(StandardCharsets.UTF_8), "私钥文件");
    }

    /** 读入站点档案，规范化，用私钥签名，写出能力包；输出文件已经有了就覆盖，中间任何一步出错都不留输出文件 */
    public static void sign(Path privateKeyFile, Path inputSiteJson, Path outputPackJson) throws IOException {
        PrivateKey privateKey = privateKey(read(privateKeyFile, "私钥文件"));
        byte[] canonical = canonicalize(read(inputSiteJson, "site.json"));
        byte[] signature;
        try {
            Signature signer = Signature.getInstance("SHA256withRSA");
            signer.initSign(privateKey);
            signer.update(canonical);
            signature = signer.sign();
        } catch (GeneralSecurityException broken) {
            throw new IOException("签名没有做成：" + broken.getMessage());
        }
        // site 那一段直接接上签过名的那份字节，不再转一遍字符串
        ByteArrayOutputStream pack = new ByteArrayOutputStream();
        pack.write(("{\"format\":\"" + FORMAT + "\",\"site\":").getBytes(StandardCharsets.UTF_8));
        pack.write(canonical);
        pack.write((",\"signature\":\"" + Base64.getEncoder().encodeToString(signature) + "\"}").getBytes(StandardCharsets.UTF_8));
        write(outputPackJson, pack.toByteArray(), "能力包");
    }

    public static void main(String[] args) { System.exit(run(args)); }

    /** 退出码：成功 0；用法不对 2；没做成 1 */
    static int run(String[] args) { return run(args, System.out, System.err); }

    static int run(String[] args, PrintStream out, PrintStream err) {
        String[] a = args == null ? new String[0] : args;
        try {
            if (a.length >= 1 && "genkey".equals(a[0])) {
                boolean force = a.length == 3 && "--force".equals(a[2]);
                if ((a.length != 2 && !force) || a.length > 3) { err.print(USAGE); return 2; }
                Path dir = Paths.get(a[1]);
                generateKeyPair(dir, force);
                out.println("已生成 RSA 2048 密钥对：");
                out.println("  公钥：" + dir.resolve(PUBLIC_KEY_FILE));
                out.println("    把这个文件的内容整行填进 tools.json 的 browser.siteManifestPublicKey（JSON 字符串里不要换行）。");
                out.println("  私钥：" + dir.resolve(PRIVATE_KEY_FILE));
                out.println("    私钥务必妥善保管：不要外发，不要提交到代码库。要导入能力包的机器只需要公钥。");
                return 0;
            }
            if (a.length == 4 && "sign".equals(a[0])) {
                Path output = Paths.get(a[3]);
                sign(Paths.get(a[1]), Paths.get(a[2]), output);
                out.println("能力包已生成：" + output);
                out.println("  签名原文是 site 规范化以后的 UTF-8 字节，包里 site 那一段就是它：改动一个字符就验不过。");
                out.println("  把它放进工作空间目录，再用 site_save 带 siteManifestPath 导入。");
                return 0;
            }
        } catch (IOException | RuntimeException failed) {
            String reason = failed.getMessage();
            err.println("错误：" + (reason == null || reason.trim().isEmpty() ? failed.getClass().getSimpleName() : reason));
            return 1;
        }
        err.print(USAGE);
        return 2;
    }

    // ==================== 规范化输出（规则同验签那一边的 SiteManifest.canonicalSiteBytes） ====================

    @SuppressWarnings("unchecked")
    private static void write(Object value, StringBuilder out) {
        if (value == null) out.append("null");
        else if (value instanceof Boolean) out.append(((Boolean) value).booleanValue());
        else if (value instanceof Num) out.append(((Num) value).raw);
        else if (value instanceof String) quote((String) value, out);
        else if (value instanceof TreeMap) {
            out.append('{');
            boolean first = true;
            for (Map.Entry<String, Object> entry : ((TreeMap<String, Object>) value).entrySet()) {
                if (!first) out.append(',');
                first = false;
                quote(entry.getKey(), out);
                out.append(':');
                write(entry.getValue(), out);
            }
            out.append('}');
        } else {
            out.append('[');
            boolean first = true;
            for (Object item : (List<Object>) value) {
                if (!first) out.append(',');
                first = false;
                write(item, out);
            }
            out.append(']');
        }
    }

    /** 逐个 UTF-16 单元转义：引号、反斜杠、换行 / 回车 / 制表用短写法，其余控制字符和落单的代理项写成反斜杠 u 加四位小写十六进制，别的原样 */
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

    /** JSON 里的数字：只留它的原始写法，不换成浮点数再转回来 */
    private static final class Num {
        final String raw;
        Num(String raw) { this.raw = raw; }
    }

    // ==================== 自带的 JSON 解析器 ====================

    /** 解析结果：对象是按键的自然顺序排的 TreeMap，数组是 List，字符串是 String，数字是 Num，另有 Boolean 和 null */
    private static final class Parser {
        private final String text;
        private int pos;

        Parser(String text) { this.text = text; }

        /** 整份文档：前后只许有空白，最外层必须是一个对象 */
        Object document() throws IOException {
            ws();
            if (peek() == '\uFEFF') throw fail(pos, "文件开头有 UTF-8 的 BOM 标记，请把 site.json 另存成不带 BOM 的 UTF-8");
            if (pos >= text.length()) throw fail(pos, "JSON 文本是空的，最外层必须是一个对象");
            Object root = value(1);
            ws();
            if (pos < text.length()) throw fail(pos, "JSON 对象结束以后还有多余的内容");
            if (!(root instanceof TreeMap)) throw fail(pos, "最外层必须是一个 JSON 对象（站点的档案字段）");
            return root;
        }

        private Object value(int depth) throws IOException {
            int c = peek();
            if (c == '{') return object(depth);
            if (c == '[') return array(depth);
            if (c == '"') return string();
            if (c == 't') { literal("true"); return Boolean.TRUE; }
            if (c == 'f') { literal("false"); return Boolean.FALSE; }
            if (c == 'n') { literal("null"); return null; }
            if (c == '-' || digit(c)) return new Num(number());
            throw fail(pos, "这里不是合法的 JSON 值");
        }

        private TreeMap<String, Object> object(int depth) throws IOException {
            enter(depth);
            TreeMap<String, Object> out = new TreeMap<String, Object>();
            pos++;
            ws();
            if (peek() == '}') { pos++; return out; }
            while (true) {
                ws();
                int keyAt = pos;
                if (peek() != '"') throw fail(pos, "对象里的键必须是用双引号引起来的字符串");
                String key = string();
                ws();
                if (peek() != ':') throw fail(pos, "键的后面要有冒号");
                pos++;
                ws();
                Object value = value(depth + 1);
                if (out.containsKey(key)) throw fail(keyAt, "对象里出现了重复的键「" + shown(key) + "」");
                out.put(key, value);
                ws();
                int c = peek();
                if (c == ',') { pos++; continue; }
                if (c == '}') { pos++; return out; }
                throw fail(pos, "值的后面要有逗号或者右花括号");
            }
        }

        private List<Object> array(int depth) throws IOException {
            enter(depth);
            List<Object> out = new ArrayList<Object>();
            pos++;
            ws();
            if (peek() == ']') { pos++; return out; }
            while (true) {
                ws();
                out.add(value(depth + 1));
                ws();
                int c = peek();
                if (c == ',') { pos++; continue; }
                if (c == ']') { pos++; return out; }
                throw fail(pos, "值的后面要有逗号或者右方括号");
            }
        }

        private String string() throws IOException {
            pos++;
            StringBuilder out = new StringBuilder();
            while (true) {
                int c = peek();
                if (c == '"') { pos++; return out.toString(); }
                if (c == '\\') {
                    pos++;
                    int e = peek();
                    if (e == '"') out.append('"');
                    else if (e == '\\') out.append('\\');
                    else if (e == '/') out.append('/');
                    else if (e == 'b') out.append('\b');
                    else if (e == 'f') out.append('\f');
                    else if (e == 'n') out.append('\n');
                    else if (e == 'r') out.append('\r');
                    else if (e == 't') out.append('\t');
                    else if (e == 'u') {
                        pos++;
                        out.append(hex4());
                        continue;
                    } else throw fail(pos, "不是合法的转义序列");
                    pos++;
                } else if (c < 0) {
                    throw fail(pos, "字符串没有收尾的双引号");
                } else if (c < 0x20) {
                    throw fail(pos, "字符串里有没转义的控制字符");
                } else {
                    out.append((char) c);
                    pos++;
                }
            }
        }

        private char hex4() throws IOException {
            int value = 0;
            for (int i = 0; i < 4; i++) {
                int c = peek();
                int d = digit(c) ? c - '0' : c >= 'a' && c <= 'f' ? c - 'a' + 10 : c >= 'A' && c <= 'F' ? c - 'A' + 10 : -1;
                if (d < 0) throw fail(pos, "转义序列里的 u 后面要跟四位十六进制数");
                value = value * 16 + d;
                pos++;
            }
            return (char) value;
        }

        /** 按 JSON 的语法读一个数字，返回它的原始写法 */
        private String number() throws IOException {
            int start = pos;
            if (peek() == '-') pos++;
            if (peek() == '0') {
                pos++;
                if (digit(peek())) throw fail(pos, "0 的后面不能再跟数字");
            } else if (digit(peek())) {
                while (digit(peek())) pos++;
            } else throw fail(pos, "这里不是合法的数字");
            if (peek() == '.') {
                pos++;
                if (!digit(peek())) throw fail(pos, "小数点的后面要有数字");
                while (digit(peek())) pos++;
            }
            int c = peek();
            if (c == 'e' || c == 'E') {
                pos++;
                if (peek() == '+' || peek() == '-') pos++;
                if (!digit(peek())) throw fail(pos, "指数的后面要有数字");
                while (digit(peek())) pos++;
            }
            return text.substring(start, pos);
        }

        private void literal(String word) throws IOException {
            if (!text.regionMatches(pos, word, 0, word.length())) throw fail(pos, "这里不是合法的 JSON 值");
            pos += word.length();
        }

        private void enter(int depth) throws IOException {
            if (depth > MAX_DEPTH) throw fail(pos, "嵌套超过了 " + MAX_DEPTH + " 层，不是一份站点档案");
        }

        private int peek() { return pos < text.length() ? text.charAt(pos) : -1; }

        /** 空白只认空格、制表、换行、回车 */
        private void ws() {
            int c = peek();
            while (c == ' ' || c == '\t' || c == '\n' || c == '\r') { pos++; c = peek(); }
        }

        /** 带上行列号的异常，说明用中文写清原因 */
        private IOException fail(int at, String reason) {
            int line = 1, column = 1;
            for (int i = 0; i < at && i < text.length(); i++)
                if (text.charAt(i) == '\n') { line++; column = 1; } else column++;
            return new IOException("site.json 第 " + line + " 行第 " + column + " 列：" + reason);
        }

        /** 回显键名给人看：控制字符、代理项换成问号，最长 40 个 */
        private static String shown(String key) {
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < key.length() && out.length() < 40; i++) {
                char c = key.charAt(i);
                out.append(c < 0x20 || c == 0x7F || Character.isSurrogate(c) ? '?' : c);
            }
            if (key.length() > 40) out.append("…");
            return out.toString();
        }

        private static boolean digit(int c) { return c >= '0' && c <= '9'; }
    }

    // ==================== 文件和密钥 ====================

    /** 私钥文件：去掉全部空白（换行、空格、开头可能有的 BOM）以后按 Base64 解码，恢复成 RSA 私钥；说明里不带文件内容 */
    private static PrivateKey privateKey(byte[] fileBytes) throws IOException {
        String text = new String(fileBytes, StandardCharsets.UTF_8);
        StringBuilder base64 = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (!Character.isWhitespace(c) && !Character.isSpaceChar(c) && c != '\uFEFF') base64.append(c);
        }
        byte[] encoded;
        try {
            encoded = Base64.getDecoder().decode(base64.toString());
        } catch (IllegalArgumentException notBase64) {
            throw new IOException("私钥文件不是合法的 Base64 文本（应当是 genkey 生成的 " + PRIVATE_KEY_FILE + "）");
        }
        try {
            return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(encoded));
        } catch (GeneralSecurityException notRsa) {
            throw new IOException("私钥文件里不是 RSA 私钥（应当是 genkey 生成的 " + PRIVATE_KEY_FILE + "）");
        }
    }

    /** 读整个文件：输入流加缓冲循环；读不了时报出是哪个文件（what 是它在这条命令里的身份） */
    private static byte[] read(Path file, String what) throws IOException {
        try {
            InputStream in = new BufferedInputStream(Files.newInputStream(file));
            try {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                int count;
                while ((count = in.read(buffer)) != -1) out.write(buffer, 0, count);
                return out.toByteArray();
            } finally {
                in.close();
            }
        } catch (IOException unreadable) {
            throw new IOException("读不了" + what + "：" + file + why(unreadable));
        }
    }

    private static void write(Path file, byte[] bytes, String what) throws IOException {
        try {
            OutputStream out = Files.newOutputStream(file);
            try {
                out.write(bytes);
            } finally {
                out.close();
            }
        } catch (IOException unwritable) {
            throw new IOException("写不了" + what + "：" + file + why(unwritable));
        }
    }

    /** 系统给的那半句原因（比如「系统找不到指定的文件。」），有就带在后面 */
    private static String why(IOException failure) {
        String reason = failure instanceof FileSystemException ? ((FileSystemException) failure).getReason() : null;
        return reason == null ? "" : "（" + reason + "）";
    }
}
