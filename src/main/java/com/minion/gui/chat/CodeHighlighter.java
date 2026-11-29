package com.minion.gui.chat;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Small dependency-free lexer used by the Markdown code card. */
public final class CodeHighlighter {

    public enum Kind {
        PLAIN, KEYWORD, TYPE, STRING, NUMBER, COMMENT, ANNOTATION,
        FUNCTION, OPERATOR, DIFF_ADD, DIFF_DEL
    }

    public static final class Token {
        public final Kind kind;
        public final String text;
        Token(Kind kind, String text) {
            this.kind = kind;
            this.text = text;
        }
    }

    public static final class Result {
        public final List<Token> tokens;
        public final boolean simplified;
        Result(List<Token> tokens, boolean simplified) {
            this.tokens = tokens;
            this.simplified = simplified;
        }
    }

    private static final Set<String> COMMON = words(
            "if else for while do switch case default return break continue try catch finally throw throws new class interface enum extends implements import package public private protected static final abstract synchronized volatile transient native instanceof this super null true false void");
    private static final Set<String> JAVA_TYPES = words(
            "String Integer Long Double Float Boolean Object List Map Set Path Exception IOException JsonObject JsonArray");
    private static final Set<String> PYTHON = words(
            "and as assert async await break class continue def del elif else except False finally for from global if import in is lambda None nonlocal not or pass raise return True try while with yield match case");
    private static final Set<String> SQL = words(
            "select from where join left right inner outer on group by order having insert into values update set delete create alter drop table view index and or not null as distinct union all limit offset case when then else end exists in like between primary key foreign references");
    private static final Set<String> JS = words(
            "var let const function return if else for while do switch case break continue new class extends import export from default async await try catch finally throw typeof instanceof this null true false undefined");
    private static final Set<String> SHELL = words(
            "if then else elif fi for while do done case esac function in export local readonly unset source alias cd echo printf read set trap exit return");
    private static final Set<String> POWERSHELL = words(
            "if elseif else switch foreach for while do until try catch finally throw return function param begin process end in");

    private CodeHighlighter() { }

    public static Result highlight(String lang, String source) {
        String code = source == null ? "" : source;
        String language = normalize(lang);
        if (code.length() > 60000 || lineCount(code) > 400 || !supported(language)) {
            return new Result(single(Kind.PLAIN, code), true);
        }
        if ("diff".equals(language)) return new Result(diff(code), false);
        List<Token> raw = scan(language, code);
        List<Token> compact = compact(raw);
        if (compact.size() > 2500) return new Result(single(Kind.PLAIN, code), true);
        return new Result(compact, false);
    }

    private static List<Token> scan(String language, String code) {
        List<Token> out = new ArrayList<Token>();
        int i = 0;
        while (i < code.length()) {
            char c = code.charAt(i);
            if (Character.isWhitespace(c)) {
                int j = i + 1;
                while (j < code.length() && Character.isWhitespace(code.charAt(j))) j++;
                out.add(new Token(Kind.PLAIN, code.substring(i, j)));
                i = j;
                continue;
            }
            if (starts(code, i, "<!--") && allowsHtmlComment(language)) {
                int end = code.indexOf("-->", i + 4);
                end = end < 0 ? code.length() : end + 3;
                out.add(new Token(Kind.COMMENT, code.substring(i, end)));
                i = end;
                continue;
            }
            if (starts(code, i, "/*") && allowsBlockComment(language)) {
                int end = code.indexOf("*/", i + 2);
                end = end < 0 ? code.length() : end + 2;
                out.add(new Token(Kind.COMMENT, code.substring(i, end)));
                i = end;
                continue;
            }
            if (starts(code, i, "//") && allowsSlashComment(language)) {
                int end = code.indexOf('\n', i + 2);
                end = end < 0 ? code.length() : end;
                out.add(new Token(Kind.COMMENT, code.substring(i, end)));
                i = end;
                continue;
            }
            if (starts(code, i, "--") && "sql".equals(language)) {
                int end = code.indexOf('\n', i + 2);
                end = end < 0 ? code.length() : end;
                out.add(new Token(Kind.COMMENT, code.substring(i, end)));
                i = end;
                continue;
            }
            if (c == '#' && hashComment(language)) {
                int end = code.indexOf('\n', i + 1);
                end = end < 0 ? code.length() : end;
                out.add(new Token(Kind.COMMENT, code.substring(i, end)));
                i = end;
                continue;
            }
            if (allowsQuote(language, c) && (i == 0 || !ident(code.charAt(i - 1)))) {
                int end = stringEnd(code, i, c);
                out.add(new Token(Kind.STRING, code.substring(i, end)));
                i = end;
                continue;
            }
            if (c == '@' && ("java".equals(language) || "python".equals(language)
                    || "powershell".equals(language))) {
                int j = i + 1;
                while (j < code.length() && ident(code.charAt(j))) j++;
                out.add(new Token(Kind.ANNOTATION, code.substring(i, j)));
                i = j;
                continue;
            }
            if (Character.isDigit(c)) {
                int j = i + 1;
                while (j < code.length() && (Character.isDigit(code.charAt(j))
                        || code.charAt(j) == '.' || code.charAt(j) == '_'
                        || code.charAt(j) == 'x' || code.charAt(j) == 'X'
                        || (code.charAt(j) >= 'a' && code.charAt(j) <= 'f')
                        || (code.charAt(j) >= 'A' && code.charAt(j) <= 'F'))) j++;
                out.add(new Token(Kind.NUMBER, code.substring(i, j)));
                i = j;
                continue;
            }
            if (ident(c)) {
                int j = i + 1;
                while (j < code.length() && ident(code.charAt(j))) j++;
                String word = code.substring(i, j);
                int k = j;
                while (k < code.length() && Character.isWhitespace(code.charAt(k))) k++;
                Kind kind = keyword(language, word) ? Kind.KEYWORD
                        : type(language, word) ? Kind.TYPE
                        : k < code.length() && code.charAt(k) == '(' ? Kind.FUNCTION : Kind.PLAIN;
                out.add(new Token(kind, word));
                i = j;
                continue;
            }
            out.add(new Token(Kind.OPERATOR, String.valueOf(c)));
            i++;
        }
        return out;
    }

    private static List<Token> diff(String code) {
        List<Token> out = new ArrayList<Token>();
        for (String line : code.split("(?<=\\n)", -1)) {
            if (line.isEmpty()) continue;
            Kind kind = line.startsWith("+") && !line.startsWith("+++") ? Kind.DIFF_ADD
                    : line.startsWith("-") && !line.startsWith("---") ? Kind.DIFF_DEL
                    : line.startsWith("@@") ? Kind.ANNOTATION : Kind.PLAIN;
            out.add(new Token(kind, line));
        }
        return out;
    }

    private static List<Token> compact(List<Token> input) {
        List<Token> out = new ArrayList<Token>();
        for (Token token : input) {
            if (token.text.isEmpty()) continue;
            if (!out.isEmpty() && out.get(out.size() - 1).kind == token.kind) {
                Token last = out.remove(out.size() - 1);
                out.add(new Token(last.kind, last.text + token.text));
            } else {
                out.add(token);
            }
        }
        return out;
    }

    private static List<Token> single(Kind kind, String text) {
        List<Token> out = new ArrayList<Token>();
        if (text != null && !text.isEmpty()) out.add(new Token(kind, text));
        return out;
    }

    private static boolean keyword(String language, String word) {
        String lower = word.toLowerCase(Locale.ROOT);
        if ("python".equals(language)) return PYTHON.contains(word);
        if ("sql".equals(language)) return SQL.contains(lower);
        if ("javascript".equals(language) || "typescript".equals(language)) return JS.contains(word);
        if ("bash".equals(language) || "shell".equals(language)) return SHELL.contains(word);
        if ("powershell".equals(language)) return POWERSHELL.contains(lower);
        return COMMON.contains(word);
    }

    private static boolean type(String language, String word) {
        return "java".equals(language) && JAVA_TYPES.contains(word);
    }

    private static String normalize(String lang) {
        String value = lang == null ? "" : lang.trim().toLowerCase(Locale.ROOT);
        if ("js".equals(value)) return "javascript";
        if ("ts".equals(value)) return "typescript";
        if ("py".equals(value)) return "python";
        if ("sh".equals(value) || "zsh".equals(value)) return "bash";
        if ("ps1".equals(value)) return "powershell";
        if ("htm".equals(value)) return "html";
        if ("yml".equals(value)) return "yaml";
        return value;
    }

    private static boolean supported(String language) {
        return Arrays.asList("java", "python", "sql", "javascript", "typescript", "json",
                "yaml", "xml", "html", "diff", "markdown", "bash", "shell", "powershell")
                .contains(language);
    }

    private static boolean hashComment(String language) {
        return Arrays.asList("python", "bash", "shell", "powershell", "yaml", "markdown").contains(language);
    }

    private static boolean allowsSlashComment(String language) {
        return Arrays.asList("java", "javascript", "typescript", "json").contains(language);
    }

    private static boolean allowsBlockComment(String language) {
        return Arrays.asList("java", "javascript", "typescript", "sql").contains(language);
    }

    private static boolean allowsHtmlComment(String language) {
        return Arrays.asList("xml", "html", "markdown").contains(language);
    }

    private static boolean allowsQuote(String language, char quote) {
        if (quote == '"') return !"markdown".equals(language);
        if (quote == '\'') return !Arrays.asList("json", "markdown").contains(language);
        return quote == '`' && Arrays.asList("javascript", "typescript", "bash", "shell").contains(language);
    }

    private static boolean starts(String text, int at, String token) {
        return text.regionMatches(at, token, 0, token.length());
    }

    private static boolean ident(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$';
    }

    private static int stringEnd(String code, int start, char quote) {
        int i = start + 1;
        boolean escaped = false;
        while (i < code.length()) {
            char c = code.charAt(i++);
            if (escaped) {
                escaped = false;
            } else if (c == '\\') {
                escaped = true;
            } else if (c == quote) {
                break;
            } else if (c == '\n' && quote != '`') {
                break;
            }
        }
        return i;
    }

    private static int lineCount(String text) {
        int count = 1;
        for (int i = 0; i < text.length(); i++) if (text.charAt(i) == '\n') count++;
        return count;
    }

    private static Set<String> words(String text) {
        return new HashSet<String>(Arrays.asList(text.split("\\s+")));
    }
}
