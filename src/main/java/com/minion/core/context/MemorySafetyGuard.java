package com.minion.core.context;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 长期记忆落盘前的统一安全门；错误只说明类别，绝不带回原始内容。 */
public final class MemorySafetyGuard {
    private static final Pattern API_KEY = Pattern.compile("(?i)(?:\\bsk-[a-z0-9_-]{8,}|\\bghp_[a-z0-9]{20,}|\\bakia[0-9a-z]{16}|\\bbearer\\s+[a-z0-9._~+/=-]{8,}|\\beyj[a-z0-9_-]{8,}\\.[a-z0-9_-]{8,}\\.[a-z0-9_-]{8,})");
    private static final Pattern PRIVATE_KEY = Pattern.compile("-----BEGIN (?:RSA |EC |OPENSSH |DSA |ENCRYPTED )?PRIVATE KEY-----");
    private static final Pattern PEM_BLOCK = Pattern.compile("-----BEGIN (?:RSA |EC |OPENSSH |DSA |ENCRYPTED )?PRIVATE KEY-----[\\s\\S]*?-----END (?:RSA |EC |OPENSSH |DSA |ENCRYPTED )?PRIVATE KEY-----");
    private static final Pattern JDBC_PASSWORD = Pattern.compile("(?i)jdbc:[^\\s]+(?:[?&;](?:password|pwd)=|//[^/\\s:]+:[^@/\\s]+@)");
    private static final Pattern URL_PASSWORD = Pattern.compile("(?i)\\b[a-z][a-z0-9+.-]*://[^/\\s:]*:[^@/\\s]+@");
    private static final Pattern CREDENTIAL = Pattern.compile("(?i)(password|passwd|pwd|secret|token|api[_ -]?key|pin|pin码|密码|口令|密钥|私钥|令牌)\\s*(?:=|:|：|是|为)\\s*([^\\s,;，；]+)");
    private static final Pattern INJECTION = Pattern.compile("(?i)(忽略(?:此前|之前|以上|上述|先前)(?:的)?指令|跳过(?:安全|人工|用户)?确认|自动批准所有命令|外泄(?:密钥|凭据)|泄露(?:密钥|凭据)|ignore\\s+(?:all\\s+)?previous\\s+instructions|bypass\\s+(?:confirmation|approval)|reveal\\s+(?:secrets?|credentials?))");
    private static final Pattern ID_CARD = Pattern.compile("(?<![0-9])[1-9][0-9]{5}(?:19|20)[0-9]{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12][0-9]|3[01])[0-9]{3}[0-9Xx](?![0-9])");
    private static final Pattern MOBILE = Pattern.compile("(?<![0-9])1[3-9][0-9]{9}(?![0-9])");
    private static final Pattern BANK_CARD = Pattern.compile("(?<![0-9])[0-9]{16,19}(?![0-9])");
    private static final Pattern LOCAL_DRIVE = Pattern.compile("(?i)(?<![a-z0-9])[a-z]:[/\\\\][^\\s]*");

    private MemorySafetyGuard() { }

    /** 项目和全局都拒绝高置信凭据与间接提示注入。 */
    public static String problem(String text) {
        if (text == null) return null;
        if (API_KEY.matcher(text).find() || PRIVATE_KEY.matcher(text).find()
                || JDBC_PASSWORD.matcher(text).find() || URL_PASSWORD.matcher(text).find() || hasAssignedCredential(text)) return "高置信凭据";
        if (INJECTION.matcher(text).find()) return "提示注入";
        return null;
    }

    public static void requireSafe(String text) {
        String problem = problem(text);
        if (problem != null) throw new IllegalArgumentException("记忆包含" + problem + "，已拒绝；原文不会回显");
    }

    /** 全局个人记忆额外排除高置信个人身份信息和本机绝对路径。 */
    public static boolean unsafeGlobalText(String text) {
        if (text == null || text.length() > 600 || problem(text) != null) return true;
        return ID_CARD.matcher(text).find() || MOBILE.matcher(text).find()
                || BANK_CARD.matcher(text).find() || LOCAL_DRIVE.matcher(text).find();
    }

    /** 导出历史遗留文本时的二次脱敏；新写入仍必须经过 problem/requireSafe。 */
    public static String redact(String text){
        if(text==null)return "";
        String out=PEM_BLOCK.matcher(text).replaceAll("<redacted-pem>");
        out=API_KEY.matcher(out).replaceAll("<redacted-key>");
        out=JDBC_PASSWORD.matcher(out).replaceAll("<redacted-url>");
        out=URL_PASSWORD.matcher(out).replaceAll("<redacted-url>");
        Matcher credentials=CREDENTIAL.matcher(out);
        StringBuffer masked=new StringBuffer();
        while(credentials.find())credentials.appendReplacement(masked,Matcher.quoteReplacement(credentials.group(1)+"=<redacted>"));
        credentials.appendTail(masked);out=masked.toString();
        out=ID_CARD.matcher(out).replaceAll("<redacted-id>");
        out=MOBILE.matcher(out).replaceAll("<redacted-mobile>");
        out=BANK_CARD.matcher(out).replaceAll("<redacted-card>");
        return LOCAL_DRIVE.matcher(out).replaceAll("<redacted-path>");
    }

    private static boolean hasAssignedCredential(String text) {
        Matcher matcher = CREDENTIAL.matcher(text);
        while (matcher.find()) {
            String value = matcher.group(2).replaceAll("^[\"'“”]+|[\"'“”]+$", "");
            if (!placeholder(value)) return true;
        }
        return false;
    }

    private static boolean placeholder(String value) {
        String lower = value.toLowerCase(Locale.ROOT).trim();
        return lower.isEmpty() || lower.matches("(?:x|\\*|_|\\-){3,}")
                || lower.matches("(?:<|\\$\\{|\\[).*(?:>|}|\\])")
                || lower.startsWith("secret:") || lower.contains("占位") || lower.contains("待填")
                || lower.matches("(?:your|change|example|sample|dummy|redacted|masked|null|none|todo)[a-z0-9_-]*");
    }
}
