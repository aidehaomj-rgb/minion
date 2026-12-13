package com.minion.core.agent;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Locale;

/**
 * 标准 5 字段 Cron 时间表（W14，自动化任务用）：分 时 日 月 周。
 *
 * <p>支持 {@code *}、{@code ,}、{@code -}、{@code /}、月份与星期的英文缩写（jan / mon）、星期 0 和 7 都是周日、
 * 跨零点的区间（22-2 表示 22、23、0、1、2 点）。日 和 周 都不是 {@code *} 时按标准 cron 的口径：
 * 任意一个命中就触发（{@code 0 0 13 * 5} = 每月 13 号和每周五）。不支持 L / W / # / ?——写了一律报错，不猜。
 * 纯函数，不依赖界面；按给定时区计算，默认系统时区。
 */
public final class CronExpr {
    private static final String[] MONTHS = {"jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec"};
    private static final String[] WEEKDAYS = {"sun", "mon", "tue", "wed", "thu", "fri", "sat"};
    /** 最多往后找这么多天（约 5 年）：还没有就当永远等不到 */
    private static final int SEARCH_DAYS = 366 * 5;

    private final boolean[] minute = new boolean[60], hour = new boolean[24], day = new boolean[32], month = new boolean[13];
    /** 下标 0–6 = 周日到周六；7 只是入口，解析时并到 0 */
    private final boolean[] week = new boolean[8];
    private final boolean anyDay, anyWeekday;
    private final String text;

    private CronExpr(String text, boolean anyDay, boolean anyWeekday) {
        this.text = text;
        this.anyDay = anyDay;
        this.anyWeekday = anyWeekday;
    }

    public String text() { return text; }

    public static CronExpr parse(String text) {
        if (text == null || text.trim().isEmpty()) throw new IllegalArgumentException("Cron 时间表不能为空");
        String[] fields = text.trim().split("\\s+");
        if (fields.length != 5)
            throw new IllegalArgumentException("Cron 时间表要有 5 个字段（分 时 日 月 周），现在是 " + fields.length + " 个: " + text.trim());
        CronExpr out = new CronExpr(text.trim(), "*".equals(fields[2]), "*".equals(fields[4]));
        out.fill(fields[0], 0, 59, out.minute, null, "分");
        out.fill(fields[1], 0, 23, out.hour, null, "时");
        out.fill(fields[2], 1, 31, out.day, null, "日");
        out.fill(fields[3], 1, 12, out.month, MONTHS, "月");
        out.fill(fields[4], 0, 7, out.week, WEEKDAYS, "周");
        if (out.week[7]) out.week[0] = true;                       // 7 也是周日
        if (!any(out.minute) || !any(out.hour) || !any(out.day) || !any(out.month) || !any(out.week))
            throw new IllegalArgumentException("Cron 时间表里有字段什么值都不匹配: " + text.trim());
        return out;
    }

    /** after 之后（不含）的第一次触发时刻，系统时区；永远等不到（如 2 月 30 日）返回 -1 */
    public static long nextAfter(String text, long after) {
        return parse(text).nextAfter(after, ZoneId.systemDefault());
    }

    /** after 之后（不含）的第一次触发时刻，按给定时区（WP14：任务上写的时区）；永远等不到返回 -1 */
    public static long nextAfter(String text, long after, ZoneId zone) {
        return parse(text).nextAfter(after, zone);
    }

    /** after 之后（不含）的第一次触发时刻，按给定时区；永远等不到返回 -1 */
    public long nextAfter(long after, ZoneId zone) {
        ZonedDateTime t = Instant.ofEpochMilli(after).atZone(zone).truncatedTo(ChronoUnit.MINUTES).plusMinutes(1);
        for (int searched = 0; searched <= SEARCH_DAYS; searched++) {
            if (month[t.getMonthValue()] && dayMatches(t)) {
                for (int h = first(hour); h >= 0; h = next(hour, h)) {
                    if (h < t.getHour()) continue;
                    for (int m = first(minute); m >= 0; m = next(minute, m)) {
                        if (h == t.getHour() && m < t.getMinute()) continue;
                        return t.withHour(h).withMinute(m).withSecond(0).withNano(0).toInstant().toEpochMilli();
                    }
                }
            }
            t = t.toLocalDate().plusDays(1).atStartOfDay(zone);
        }
        return -1;
    }

    /** 某个时刻（毫秒）是不是触发点：调度器补判与测试用 */
    public boolean matches(long instant, ZoneId zone) {
        ZonedDateTime t = Instant.ofEpochMilli(instant).atZone(zone);
        return minute[t.getMinute()] && hour[t.getHour()] && month[t.getMonthValue()] && dayMatches(t);
    }

    private boolean dayMatches(ZonedDateTime t) {
        int dayOfMonth = t.getDayOfMonth(), weekday = t.getDayOfWeek().getValue() % 7;   // 周日 = 0
        if (anyDay && anyWeekday) return true;
        if (anyDay) return week[weekday];
        if (anyWeekday) return day[dayOfMonth];
        return day[dayOfMonth] || week[weekday];
    }

    /** 往一个字段里填值：* / a / a-b / a-b/n / a/n / 逗号分隔的多段 */
    private void fill(String field, int min, int max, boolean[] slots, String[] names, String label) {
        for (String part : field.split(",", -1)) {
            if (part.isEmpty()) throw new IllegalArgumentException("Cron 的「" + label + "」字段有空段: " + text);
            int step = 1;
            int slash = part.indexOf('/');
            if (slash >= 0) {
                step = number(part.substring(slash + 1), names, label);
                if (step < 1) throw new IllegalArgumentException("Cron 的「" + label + "」字段的步长要 ≥1: " + text);
                part = part.substring(0, slash);
            }
            int from, to;
            if (part.equals("*")) { from = min; to = max; }
            else {
                int dash = part.indexOf('-');
                if (dash >= 0) {
                    from = number(part.substring(0, dash), names, label);
                    to = number(part.substring(dash + 1), names, label);
                } else {
                    from = to = number(part, names, label);
                    if (slash >= 0) to = max;                     // a/n：从 a 起每隔 n
                }
            }
            if (from < min || from > max || to < min || to > max)
                throw new IllegalArgumentException("Cron 的「" + label + "」字段超出范围 " + min + "-" + max + ": " + text);
            if (from <= to) for (int v = from; v <= to; v += step) slots[v] = true;
            else {                                                // 跨零点的区间（22-2）
                for (int v = from; v <= max; v += step) slots[v] = true;
                for (int v = min; v <= to; v += step) slots[v] = true;
            }
        }
    }

    /** 一个数字，或月份 / 星期的三字母英文缩写（jan = 1、mon = 1、sun = 0） */
    private int number(String raw, String[] names, String label) {
        String value = raw.trim().toLowerCase(Locale.ROOT);
        if (value.isEmpty()) throw new IllegalArgumentException("Cron 的「" + label + "」字段有空的值: " + text);
        if (!value.isEmpty() && value.chars().allMatch(Character::isDigit)) {
            try { return Integer.parseInt(value); }
            catch (NumberFormatException tooLong) { throw new IllegalArgumentException("Cron 的「" + label + "」字段的值太大: " + text); }
        }
        if (names != null && value.length() == 3)
            for (int i = 0; i < names.length; i++)
                if (names[i].equals(value)) return names == MONTHS ? i + 1 : i;
        throw new IllegalArgumentException("Cron 的「" + label + "」字段里有不认识的写法「" + raw.trim() + "」"
                + "（只支持数字、* , - / 和 jan / mon 这样的英文缩写，不支持 L W # ?）: " + text);
    }

    private static boolean any(boolean[] slots) {
        for (boolean slot : slots) if (slot) return true;
        return false;
    }

    private static int first(boolean[] slots) { return next(slots, -1); }

    /** slots 里 v 之后第一个为 true 的下标；没有了返回 -1 */
    private static int next(boolean[] slots, int v) {
        for (int i = v + 1; i < slots.length; i++) if (slots[i]) return i;
        return -1;
    }
}
