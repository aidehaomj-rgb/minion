package com.minion.core.plugins;

/** 离线插件依赖使用的语义化版本约束：*、精确版本、比较符、^、~ 及空格分隔的 AND。 */
final class PluginVersion {
    private PluginVersion() { }

    static boolean satisfies(String version, String constraint) {
        if (constraint == null || constraint.trim().isEmpty() || "*".equals(constraint.trim())
                || "latest".equalsIgnoreCase(constraint.trim())) return valid(version);
        if (!valid(version)) return false;
        String[] alternatives = constraint.trim().split("\\|\\|");
        for (String alternative : alternatives) {
            if (matchesAll(version, alternative.trim())) return true;
        }
        return false;
    }

    static String describeError(String version, String constraint) {
        return "版本 " + version + " 不满足约束 " + constraint;
    }

    private static boolean matchesAll(String version, String expression) {
        if (expression.isEmpty()) return false;
        String normalized = expression.replaceAll("([<>=~^])\\s+", "$1");
        String[] terms = normalized.trim().split("\\s+");
        for (String term : terms) {
            if (term.isEmpty()) continue;
            if ("*".equals(term) || "x".equalsIgnoreCase(term)) continue;
            if (term.matches("[0-9]+(?:\\.[0-9]+)?\\.(?:x|X|\\*)")) {
                String base = term.substring(0, term.lastIndexOf('.'));
                int[] v = parts(version), b = parts(base);
                int segments = base.split("\\.").length;
                if (v[0] != b[0] || (segments == 2 && v[1] != b[1])) return false;
                continue;
            }
            char prefix = term.charAt(0);
            if (prefix == '^' || prefix == '~') {
                String base = term.substring(1);
                if (!valid(base) || compare(version, base) < 0) return false;
                int[] v = parts(version), b = parts(base);
                if (prefix == '^') {
                    if (b[0] > 0 && (v[0] != b[0])) return false;
                    if (b[0] == 0 && b[1] > 0 && (v[0] != 0 || v[1] != b[1])) return false;
                    if (b[0] == 0 && b[1] == 0
                            && (v[0] != 0 || v[1] != 0 || v[2] != b[2])) return false;
                } else if (v[0] != b[0] || v[1] != b[1]) return false;
                continue;
            }
            String operator = "=";
            String required = term;
            if (term.startsWith(">=") || term.startsWith("<=")) {
                operator = term.substring(0, 2); required = term.substring(2);
            } else if (prefix == '>' || prefix == '<' || prefix == '=') {
                operator = term.substring(0, 1); required = term.substring(1);
            }
            if (!valid(required)) return false;
            int cmp = compare(version, required);
            if (">".equals(operator) && cmp <= 0) return false;
            if (">=".equals(operator) && cmp < 0) return false;
            if ("<".equals(operator) && cmp >= 0) return false;
            if ("<=".equals(operator) && cmp > 0) return false;
            if ("=".equals(operator) && cmp != 0) return false;
        }
        return true;
    }

    static boolean valid(String version) {
        if (version == null) return false;
        String v = version.trim();
        return v.matches("[0-9]+(?:\\.[0-9]+){0,2}(?:-[0-9A-Za-z.-]+)?(?:\\+[0-9A-Za-z.-]+)?");
    }

    static int compare(String left, String right) {
        String a = left.trim(), b = right.trim();
        int aPlus = a.indexOf('+'), bPlus = b.indexOf('+');
        if (aPlus >= 0) a = a.substring(0, aPlus);
        if (bPlus >= 0) b = b.substring(0, bPlus);
        int aDash = a.indexOf('-'), bDash = b.indexOf('-');
        String aPre = aDash >= 0 ? a.substring(aDash + 1) : null;
        String bPre = bDash >= 0 ? b.substring(bDash + 1) : null;
        if (aDash >= 0) a = a.substring(0, aDash);
        if (bDash >= 0) b = b.substring(0, bDash);
        int[] av = parts(a), bv = parts(b);
        for (int i = 0; i < 3; i++) if (av[i] != bv[i]) return av[i] < bv[i] ? -1 : 1;
        if (aPre == null && bPre != null) return 1;
        if (aPre != null && bPre == null) return -1;
        if (aPre == null) return 0;
        String[] as = aPre.split("\\."), bs = bPre.split("\\.");
        for (int i = 0; i < Math.max(as.length, bs.length); i++) {
            if (i >= as.length) return -1;
            if (i >= bs.length) return 1;
            boolean an = as[i].matches("[0-9]+"), bn = bs[i].matches("[0-9]+");
            if (an && bn) {
                int cmp = Integer.valueOf(as[i]).compareTo(Integer.valueOf(bs[i]));
                if (cmp != 0) return cmp;
            } else if (an != bn) return an ? -1 : 1;
            else {
                int cmp = as[i].compareTo(bs[i]);
                if (cmp != 0) return cmp;
            }
        }
        return 0;
    }

    private static int[] parts(String version) {
        String core = version.trim().split("[-+]", 2)[0];
        String[] values = core.split("\\.");
        int[] result = new int[3];
        for (int i = 0; i < values.length && i < 3; i++) result[i] = Integer.parseInt(values[i]);
        return result;
    }
}
