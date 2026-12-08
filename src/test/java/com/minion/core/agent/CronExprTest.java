package com.minion.core.agent;

import org.junit.Test;

import java.time.ZoneId;
import java.time.ZonedDateTime;

import static org.junit.Assert.*;

/**
 * W14 标准 5 字段 Cron 时间表：分 时 日 月 周。星期 0 / 7 都是周日、英文缩写、步长、跨零点区间、
 * 日 与 周都写了时按标准 cron 的口径（任意一个命中就触发）；写错了一律报错，不猜。
 */
public class CronExprTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    /** 2026-12-08 是周二：12 日周六、13 日周日、14 日周一、18 日周五 */
    private static long at(int month, int day, int hour, int minute) {
        return ZonedDateTime.of(2026, month, day, hour, minute, 0, 0, ZONE).toInstant().toEpochMilli();
    }

    @Test public void workdayScheduleSkipsWeekendsAndNeverFiresTwice() {
        CronExpr workday = CronExpr.parse("0 9 * * 1-5");
        long fire = workday.nextAfter(at(12, 12, 10, 0), ZONE);
        assertEquals("周六之后是下周一 9 点", at(12, 14, 9, 0), fire);
        assertEquals("刚触发过的那一次不算，下一次是周二", at(12, 15, 9, 0), workday.nextAfter(fire + 60_000L, ZONE));
        assertEquals("周五 9 点刚过：跳过周末到下周一", at(12, 21, 9, 0), workday.nextAfter(at(12, 18, 9, 0), ZONE));
        assertTrue(workday.matches(at(12, 17, 9, 0), ZONE));           // 周四 9:00
        assertFalse("周日不触发", workday.matches(at(12, 13, 9, 0), ZONE));
        assertFalse("9:01 不是触发点", workday.matches(at(12, 17, 9, 1), ZONE));
    }

    @Test public void fieldsAcceptStepsListsWrappedRangesAndEnglishNames() {
        CronExpr quarter = CronExpr.parse("*/15 * * * *");
        assertTrue(quarter.matches(at(12, 14, 0, 15), ZONE));
        assertTrue(quarter.matches(at(12, 14, 23, 45), ZONE));
        assertFalse(quarter.matches(at(12, 14, 0, 10), ZONE));
        assertEquals("*/15 = 每小时的 0、15、30、45 分", at(12, 14, 0, 30), quarter.nextAfter(at(12, 14, 0, 16), ZONE));

        CronExpr night = CronExpr.parse("0 22-2 * * *");                // 跨零点的区间
        assertTrue(night.matches(at(12, 14, 22, 0), ZONE));
        assertTrue(night.matches(at(12, 14, 0, 0), ZONE));
        assertTrue(night.matches(at(12, 14, 2, 0), ZONE));
        assertFalse(night.matches(at(12, 14, 3, 0), ZONE));
        assertFalse(night.matches(at(12, 14, 21, 0), ZONE));

        CronExpr twice = CronExpr.parse("30 8,17 * * *");
        assertTrue(twice.matches(at(12, 14, 8, 30), ZONE));
        assertTrue(twice.matches(at(12, 14, 17, 30), ZONE));
        assertFalse(twice.matches(at(12, 14, 12, 30), ZONE));

        assertEquals("mon-fri 与 1-5 等价", at(12, 14, 9, 0), CronExpr.parse("0 9 * * mon-fri").nextAfter(at(12, 12, 10, 0), ZONE));
        assertEquals("月份也能写英文缩写：1 月 1 日零点",
                ZonedDateTime.of(2027, 1, 1, 0, 0, 0, 0, ZONE).toInstant().toEpochMilli(),
                CronExpr.parse("0 0 1 jan *").nextAfter(at(12, 8, 9, 0), ZONE));
        assertEquals("5/20 = 从 5 分起每隔 20 分", at(12, 14, 9, 25), CronExpr.parse("5/20 9 * * *").nextAfter(at(12, 14, 9, 6), ZONE));
        assertEquals("原始写法原样留着", "0 9 * * mon-fri", CronExpr.parse("0 9 * * mon-fri").text());
    }

    /** 标准 cron 的口径：日 和 周都写了，任意一个命中就触发（0 0 13 * 5 = 每月 13 号和每周五） */
    @Test public void dayOfMonthAndWeekdayBothWrittenMeansEitherOne() {
        CronExpr thirteenthOrFriday = CronExpr.parse("0 0 13 * 5");
        long thirteenth = ZonedDateTime.of(2027, 1, 13, 0, 0, 0, 0, ZONE).toInstant().toEpochMilli();   // 周三
        long friday = ZonedDateTime.of(2027, 1, 1, 0, 0, 0, 0, ZONE).toInstant().toEpochMilli();       // 1 号，周五
        long thursday = ZonedDateTime.of(2027, 1, 14, 0, 0, 0, 0, ZONE).toInstant().toEpochMilli();
        assertTrue("13 号不是周五也触发", thirteenthOrFriday.matches(thirteenth, ZONE));
        assertTrue("周五不是 13 号也触发", thirteenthOrFriday.matches(friday, ZONE));
        assertFalse(thirteenthOrFriday.matches(thursday, ZONE));
        assertEquals("周五之后是下一个周五",
                ZonedDateTime.of(2027, 1, 8, 0, 0, 0, 0, ZONE).toInstant().toEpochMilli(),
                thirteenthOrFriday.nextAfter(friday + 3_600_000L, ZONE));
    }

    @Test public void sevenAndZeroAreBothSunday() {
        assertTrue(CronExpr.parse("0 9 * * 7").matches(at(12, 13, 9, 0), ZONE));
        assertTrue(CronExpr.parse("0 9 * * 0").matches(at(12, 13, 9, 0), ZONE));
        assertFalse(CronExpr.parse("0 9 * * 7").matches(at(12, 14, 9, 0), ZONE));
    }

    @Test public void mistakesAreReportedNotGuessed() {
        assertTrue(message("9 * * *").contains("5 个字段"));
        assertTrue(message("60 * * * *").contains("分"));
        assertTrue(message("60 * * * *").contains("0-59"));
        assertTrue(message("* 24 * * *").contains("0-23"));
        assertTrue(message("* * 0 * *").contains("1-31"));
        assertTrue(message("* * * 13 *").contains("1-12"));
        assertTrue(message("* * * * 8").contains("0-7"));
        assertTrue(message("* * * * L"), message("* * * * L").contains("不支持 L W # ?"));
        assertTrue(message("* * * * 1#2").contains("不支持 L W # ?"));
        assertTrue(message("* * * ? *").contains("不支持 L W # ?"));
        assertTrue(message("*/0 * * * *").contains("步长要 ≥1"));
        assertTrue(message("1,,2 * * * *").contains("空段"));
        assertTrue(message("").contains("不能为空"));
        assertEquals("2 月没有 30 号：永远等不到", -1, CronExpr.nextAfter("0 0 30 2 *", at(12, 8, 9, 0)));
        assertEquals("4 月只有 30 天", -1, CronExpr.nextAfter("0 0 31 4 *", at(12, 8, 9, 0)));
    }

    private static String message(String text) {
        try { CronExpr.parse(text); fail("应当报错: " + text); return ""; }
        catch (IllegalArgumentException expected) { return expected.getMessage(); }
    }

    /** 连着往后推：9 点和 10 点两个钟头里每 10 分钟一次（到 10:50），跨日、跨周末都不乱 */
    @Test public void repeatedNextWalksTheScheduleInOrder() {
        CronExpr everyTen = CronExpr.parse("*/10 9-10 * * 1-5");
        long[] fires = new long[61];
        long t = at(12, 14, 9, 5);
        for (int i = 0; i < fires.length; i++) { t = everyTen.nextAfter(t, ZONE); fires[i] = t; }
        assertEquals("周一 9:10", at(12, 14, 9, 10), fires[0]);
        assertEquals(at(12, 14, 10, 0), fires[5]);
        assertEquals("10 点这个钟头里照样每 10 分钟", at(12, 14, 10, 10), fires[6]);
        assertEquals("周一最后一次 10:50", at(12, 14, 10, 50), fires[10]);
        assertEquals("第二天从 9:00 开始", at(12, 15, 9, 0), fires[11]);
        assertEquals("周五最后一次 10:50", at(12, 18, 10, 50), fires[58]);
        assertEquals("跳过周末", at(12, 21, 9, 0), fires[59]);
        assertEquals(at(12, 21, 9, 10), fires[60]);
        for (int i = 1; i < fires.length; i++) assertTrue("第 " + i + " 次要晚于前一次", fires[i] > fires[i - 1]);
    }

    /** 账本用的那个入口：按系统时区算，结果严格晚于给定时刻 */
    @Test public void systemZoneEntryPointAgreesWithTheZonedOne() {
        long justAfterNine = at(12, 14, 9, 0);
        long next = CronExpr.nextAfter("0 9 * * *", justAfterNine);
        assertTrue(next > justAfterNine);
        assertEquals(CronExpr.parse("0 9 * * *").nextAfter(justAfterNine, ZoneId.systemDefault()), next);
    }
}
