package com.wxplatform.report;

import tools.jackson.databind.ObjectMapper;
import com.wxplatform.ai.AiClient;
import com.wxplatform.common.ApiException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SpringBootTest
@ActiveProfiles("test")
class ReportServiceTest {

    @Autowired
    ReportService reports;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    ObjectMapper mapper;
    @MockitoBean
    AiClient aiClient;

    final LocalDateTime end = LocalDateTime.of(2026, 12, 18, 18, 0);

    @BeforeEach
    void setUp() {
        clean();
        jdbc.update("INSERT INTO wx_group (account_id, conversation_id, display_name) "
                + "VALUES ('acct_test', 'group1@chatroom', '有消息的群')");
        jdbc.update("INSERT INTO wx_group (account_id, conversation_id, display_name) "
                + "VALUES ('acct_test', 'group2@chatroom', '没有消息的群')");
        message(801, end.minusHours(23), "前一晚的消息");
        message(802, end.minusHours(25), "更早的消息");
    }

    @AfterEach
    void clean() {
        for (String table : new String[]{"wx_report", "wx_attachment", "wx_message", "wx_group", "wx_setting"}) {
            jdbc.update("DELETE FROM " + table);
        }
    }

    private void message(long position, LocalDateTime time, String text) {
        jdbc.update("INSERT INTO wx_message (account_id, position, conversation_id, message_type, "
                + "content_text, raw_json, message_time, occurred_at_utc, processing_status, created_at) "
                + "VALUES ('acct_test', ?, 'group1@chatroom', 1, ?, '{}', ?, ?, 'STORED', ?)",
                position, text, time, com.wxplatform.message.MessageTime.toUtc(time), time);
    }

    private String status(String group) {
        return jdbc.queryForObject("SELECT r.status FROM wx_report r JOIN wx_group g ON g.id = r.group_id "
                + "WHERE g.display_name = ?", String.class, group);
    }

    @Test
    void dailyReportCoversThePrevious24HoursOnce() {
        when(aiClient.complete(any(), any(), any(), any())).thenReturn("日报内容");
        ZonedDateTime until = end.atZone(ZoneId.systemDefault());
        reports.generate("daily", until, "test");
        reports.generate("daily", until, "test");
        verify(aiClient, times(1)).complete(any(), any(), contains("前一晚的消息"), any());
        assertEquals("generated", status("有消息的群"));
        assertEquals("no_messages", status("没有消息的群"));
    }

    @Test
    void failureIsRecorded() {
        when(aiClient.complete(any(), any(), any(), any()))
                .thenThrow(new ApiException(502, "AI_FAILED", "AI 服务返回 HTTP 500"));
        reports.generate("weekly", end.atZone(ZoneId.systemDefault()), "test");
        assertEquals("failed", status("有消息的群"));
    }

    @Test
    void scheduleRunsOncePerDay() throws Exception {
        ReportSchedule schedule = new ReportSchedule(true, "18:00", true, 5, "18:00", "Asia/Shanghai", List.of());
        ZonedDateTime friday = end.atZone(ZoneId.of("Asia/Shanghai"));
        assertEquals(List.of(), ReportService.dueReports(schedule, friday.minusMinutes(1), mapper.readTree("{}")));
        assertEquals(List.of("daily", "weekly"),
                ReportService.dueReports(schedule, friday, mapper.readTree("{}")));
        assertEquals(List.of("weekly"), ReportService.dueReports(schedule, friday.plusHours(1),
                mapper.readTree("{\"daily\":\"2026-12-18\"}")));
        assertEquals(List.of("daily"),
                ReportService.dueReports(schedule, friday.plusDays(1), mapper.readTree("{}")));
    }
}
