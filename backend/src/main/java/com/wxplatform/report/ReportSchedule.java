package com.wxplatform.report;

import com.fasterxml.jackson.databind.JsonNode;
import com.wxplatform.common.ApiException;
import com.wxplatform.common.Inputs;

import java.time.DateTimeException;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;

/** Report schedule. Empty groupIds means every registered group that is enabled. */
public record ReportSchedule(boolean dailyEnabled, String dailyTime,
                             boolean weeklyEnabled, int weeklyDay, String weeklyTime,
                             String timeZone, List<Long> groupIds) {

    public static ReportSchedule read(JsonNode node) {
        String daily = node.path("dailyTime").asText("18:00");
        String weekly = node.path("weeklyTime").asText("18:00");
        String zone = node.path("timeZone").asText("Asia/Shanghai");
        int day = node.path("weeklyDay").asInt(5);
        Inputs.check(day >= 1 && day <= 7, "周报日期应为星期一到星期日");
        try {
            LocalTime.parse(daily);
            LocalTime.parse(weekly);
            ZoneId.of(zone);
        } catch (DateTimeException e) {
            throw ApiException.badRequest("报告时间或时区格式无效");
        }
        return new ReportSchedule(Inputs.flag(node, "dailyEnabled", false), daily,
                Inputs.flag(node, "weeklyEnabled", false), day, weekly, zone,
                node.has("groupIds") ? Inputs.ids(node.get("groupIds"), "群") : List.of());
    }
}
