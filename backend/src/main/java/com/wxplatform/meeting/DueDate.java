package com.wxplatform.meeting;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 由程序换算日期说法，不让模型计算。“尽快”“下班前”等不明确的说法返回 null，由负责人填写。 */
final class DueDate {

    private static final Pattern FULL = Pattern.compile("(\\d{4})[-/年.](\\d{1,2})[-/月.](\\d{1,2})");
    private static final Pattern MONTH_DAY = Pattern.compile("(\\d{1,2})\\s*[月/]\\s*(\\d{1,2})\\s*[日号]?");
    private static final Pattern WEEK_DAY = Pattern.compile("(下下|下|这|本)?(?:个)?(?:周|星期|礼拜)([一二三四五六日天])");
    private static final Map<String, Integer> RELATIVE = Map.of("今天", 0, "今日", 0, "明天", 1, "明日", 1, "后天", 2, "大后天", 3);

    private DueDate() {
    }

    static LocalDate parse(String text, LocalDate said) {
        if (text == null) {
            return null;
        }
        try {
            Matcher full = FULL.matcher(text);
            if (full.find()) {
                return LocalDate.of(number(full, 1), number(full, 2), number(full, 3));
            }
            Matcher monthDay = MONTH_DAY.matcher(text);
            if (monthDay.find()) {
                LocalDate date = LocalDate.of(said.getYear(), number(monthDay, 1), number(monthDay, 2));
                // 年底说“1 月 5 日”指下一年。
                return date.isBefore(said.minusMonths(6)) ? date.plusYears(1) : date;
            }
        } catch (DateTimeException e) {
            return null;
        }
        Matcher weekDay = WEEK_DAY.matcher(text);
        if (weekDay.find()) {
            int day = "一二三四五六日".indexOf(weekDay.group(2).replace('天', '日')) + 1;
            LocalDate monday = said.minusDays(said.getDayOfWeek().getValue() - 1L);
            String prefix = weekDay.group(1);
            if (prefix == null) {
                // 单说“周三”取当天或之后最近的一天。
                LocalDate date = monday.plusDays(day - 1L);
                return date.isBefore(said) ? date.plusWeeks(1) : date;
            }
            return monday.plusWeeks(prefix.equals("下下") ? 2 : prefix.equals("下") ? 1 : 0).plusDays(day - 1L);
        }
        if (text.contains("大后天")) {
            return said.plusDays(3);
        }
        return RELATIVE.entrySet().stream().filter(entry -> text.contains(entry.getKey())).findFirst()
                .map(entry -> said.plusDays(entry.getValue())).orElse(null);
    }

    private static int number(Matcher matcher, int group) {
        return Integer.parseInt(matcher.group(group));
    }
}
