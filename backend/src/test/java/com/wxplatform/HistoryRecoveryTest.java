package com.wxplatform;

import com.wxplatform.collector.TestWercClients;
import com.wxplatform.collector.WercClient;
import com.wxplatform.common.Db;
import com.wxplatform.config.WercProperties;
import com.wxplatform.group.GroupService;
import com.wxplatform.history.HistoryRecoveryService;
import com.wxplatform.message.MessagePersistenceService;
import com.wxplatform.message.RecoveredMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 自动加载历史数据：分页游标断点续拉、只入已注册群（私聊/未注册过滤）、
 * id 与原生编号去重、主动补读恢复软删除、指定群扫描不推进共享游标。
 * 采集端用桩 WebClient 按 recovered 接口形态返回。
 */
@SpringBootTest
@ActiveProfiles("test")
class HistoryRecoveryTest {

    private static final long JAN_2 = 1767312000L; // 2026-01-02 08:00 +08:00
    private static final String STATUS = "{\"source_count\":1,\"pending_sources\":0,\"pages\":3,"
            + "\"rows\":8,\"observed_through\":" + JAN_2 + ",\"errors\":[],\"historical_complete\":false}";

    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    Db db;
    @Autowired
    GroupService groups;
    @Autowired
    MessagePersistenceService persistence;
    @Autowired
    TransactionTemplate transaction;

    private final List<String> requests = Collections.synchronizedList(new ArrayList<>());
    private HistoryRecoveryService recovery;

    @BeforeEach
    void setUp() {
        clean();
        TestMessages.register(jdbc);
        // 已被实时收到的同一条消息，补读返回时应合并而不是新增。
        jdbc.update("INSERT INTO wx_message (account_id, source_instance, position, native_message_id, "
                        + "native_key, conversation_id, sender_id, message_type, content_text, raw_json, "
                        + "event_kind, reply_reason, processing_status, created_at) VALUES "
                        + "('acct_test', 'default', 9, '222', '222', 'group1@chatroom', 'wxid_a', 1, "
                        + "'实时已有', '{}', 'LIVE', 'NOT_MENTIONED', 'STORED', NOW())");
        WercProperties properties = new WercProperties();
        properties.setAccountId("acct_test");
        properties.setToken("test-token");
        WebClient webClient = WebClient.builder()
                .baseUrl("http://127.0.0.1:5031")
                .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer test-token")
                .exchangeFunction(stub())
                .build();
        WercClient client = TestWercClients.create(properties, webClient);
        recovery = new HistoryRecoveryService(db, client, properties, groups, persistence, transaction);
    }

    @AfterEach
    void clean() {
        for (String table : new String[]{"history_recovery_job", "history_recovery_state",
                "wx_attachment", "wx_ai_reply_job", "wx_message", "wx_group"}) {
            jdbc.update("DELETE FROM " + table);
        }
        requests.clear();
    }

    private static String row(String id, String digest, String conversation, String serverId,
                              String type, String text, String extra) {
        return "{\"id\":\"" + id + "\",\"content_digest\":\"" + digest + "\",\"username\":\""
                + conversation + "\",\"author\":{\"id\":\"wxid_a\",\"source\":\"wechat_message_database\"},"
                + "\"mentions\":{\"member_ids\":[],\"all\":false,\"source\":\"wechat_message_database\"}"
                + (extra == null ? "" : "," + extra)
                + ",\"message\":{\"local_id\":\"1\",\"server_id\":\"" + serverId + "\",\"timestamp\":"
                + JAN_2 + ",\"message_type\":\"" + type + "\",\"text\":"
                + (text == null ? "null" : "\"" + text + "\"")
                + ",\"sender_username\":\"wxid_a\",\"content_status\":\"text\"}}";
    }

    private static String batch(long position, String... rows) {
        return "{\"position\":" + position + ",\"source_id\":\"src\",\"observed_at\":\"2026-01-02T00:00:00Z\","
                + "\"from\":null,\"until\":" + JAN_2 + ",\"rows\":[" + String.join(",", rows) + "]}";
    }

    private ExchangeFunction stub() {
        String a = row("rec-a", "d-a", "group1@chatroom", "111", "1", "历史你好", null);
        String personal = row("rec-b", "d-b", "wxid_friend", "112", "1", "私聊不采", null);
        String unregistered = row("rec-c", "d-c", "other@chatroom", "113", "1", "未注册群", null);
        // 文件消息：子类型 6 在 message_type 高 32 位，只有元数据。
        String file = row("rec-d", "d-d", "group1@chatroom", "114", "25769803825", null,
                "\"file\":{\"name\":\"report.pdf\",\"size_bytes\":123,\"extension\":\"pdf\"}");
        String invalid = row("rec-e", "d-e", "group1@chatroom", "115", "1", "坏时间", null)
                .replace(Long.toString(JAN_2), "100");
        String merged = row("rec-f", "d-f", "group1@chatroom", "222", "1", "实时已有", null);
        String second = row("rec-g", "d-g", "group1@chatroom", "116", "1", "第二条历史", null);
        return request -> {
            String url = request.url().toString();
            requests.add(url);
            String body;
            if (url.contains("/messages/recovered/status")) {
                body = STATUS;
            } else if (url.contains("after=0")) {
                body = "{\"data\":[" + batch(1, a, personal, unregistered) + ","
                        + batch(2, a, file) + "],\"next\":2,\"has_more\":true,\"status\":" + STATUS + "}";
            } else if (url.contains("after=2")) {
                body = "{\"data\":[" + batch(3, invalid, merged, second)
                        + "],\"next\":3,\"has_more\":false,\"status\":" + STATUS + "}";
            } else {
                body = "{\"data\":[],\"next\":3,\"has_more\":false,\"status\":" + STATUS + "}";
            }
            return Mono.just(ClientResponse.create(HttpStatus.OK)
                    .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                    .body(body).build());
        };
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> awaitDone() throws Exception {
        for (int i = 0; i < 150; i++) {
            Map<String, Object> status = recovery.status();
            Map<String, Object> job = (Map<String, Object>) status.get("job");
            if (job != null && !"RUNNING".equals(job.get("status"))) {
                assertEquals("DONE", job.get("status"), String.valueOf(job.get("errorMessage")));
                return job;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("history recovery did not finish");
    }

    private static long num(Map<String, Object> job, String key) {
        return Db.number(job, key);
    }

    @Test
    void loadsRegisteredGroupsOnlyWithDedupAndCursorResume() throws Exception {
        recovery.start(null, false);
        Map<String, Object> job = awaitDone();
        assertEquals(8, num(job, "fetched"));
        assertEquals(3, num(job, "inserted")); // A、文件 D、第二条 G
        assertEquals(2, num(job, "duplicates")); // A 重复返回、F 与实时已有合并
        assertEquals(1, num(job, "failed"));
        assertEquals(1, num(job, "skippedUnregistered"));
        assertEquals(1, num(job, "skippedPersonal"));
        assertEquals(3, num(job, "cursorAfter"));
        assertEquals(3, Db.number(recovery.status(), "cursor"));
        assertTrue(requests.stream().anyMatch(u -> u.contains("/messages/recovered/status")
                && u.contains("account_id=acct_test")));
        assertTrue(requests.stream().anyMatch(u -> u.contains("after=0") && u.contains("limit=5")));
        assertTrue(requests.stream().anyMatch(u -> u.contains("after=2")));

        // 只存档：HISTORY + NOT_LIVE，不排回复任务；私聊和未注册群没有入库。
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM wx_message "
                + "WHERE event_kind = 'HISTORY' AND reply_reason = 'NOT_LIVE' AND position IS NULL",
                Long.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM wx_message "
                + "WHERE conversation_id IN ('wxid_friend', 'other@chatroom')", Long.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM wx_ai_reply_job", Long.class));
        // 与实时已有合并：没有新增行，补读身份补到了已有行上。
        assertEquals("rec-f", jdbc.queryForObject("SELECT recovered_id FROM wx_message "
                + "WHERE native_key = '222'", String.class));
        // 附件只有元数据：UNSUPPORTED，不进下载队列。
        Map<String, Object> attachment = db.one("SELECT a.status, a.original_name, a.position "
                + "FROM wx_attachment a JOIN wx_message m ON m.id = a.message_id "
                + "WHERE m.recovered_id = 'rec-d'");
        assertEquals("UNSUPPORTED", attachment.get("status"));
        assertEquals("report.pdf", attachment.get("originalName"));
        assertNull(attachment.get("position"));

        // 断点续拉：第二次从游标 3 开始，没有新批次时全部为 0。
        requests.clear();
        recovery.start(null, false);
        Map<String, Object> resumed = awaitDone();
        assertEquals(0, num(resumed, "fetched"));
        assertTrue(requests.stream().anyMatch(u -> u.contains("after=3")));
    }

    @Test
    void restartRestoresDeletedOnceAndGroupScanKeepsCursor() throws Exception {
        recovery.start(null, false);
        awaitDone();
        jdbc.update("UPDATE wx_message SET deleted_at = NOW() WHERE recovered_id IN ('rec-a','rec-d','rec-f')");
        jdbc.update("UPDATE wx_attachment a JOIN wx_message m ON m.id = a.message_id SET a.deleted_at = m.deleted_at");
        jdbc.update("UPDATE wx_message SET recovered_id = NULL WHERE native_key = '222'");
        long before = jdbc.queryForObject("SELECT COUNT(*) FROM wx_message", Long.class);

        // 按补读 ID 和原生编号原位恢复，重复返回的 A 只恢复一次。
        recovery.start(null, true);
        Map<String, Object> restarted = awaitDone();
        assertEquals(0, num(restarted, "inserted"));
        assertEquals(3, num(restarted, "restored"));
        assertEquals(2, num(restarted, "duplicates"));
        assertEquals(before, jdbc.queryForObject("SELECT COUNT(*) FROM wx_message", Long.class));
        assertEquals(4, jdbc.queryForObject("SELECT COUNT(*) FROM wx_message WHERE deleted_at IS NULL "
                + "AND event_kind='HISTORY' AND reply_reason='NOT_LIVE'", Long.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM wx_attachment WHERE deleted_at IS NULL", Long.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM wx_ai_reply_job", Long.class));

        // id 相同但摘要变化（本机改过）：不覆盖已保存原文。
        var changed = persistence.saveRecovered("acct_test", RecoveredMessage.parse(db.parse(
                row("rec-g", "d-g2", "group1@chatroom", "116", "1", "被改过的正文", null))));
        assertEquals(MessagePersistenceService.Outcome.DUPLICATE, changed.outcome());
        assertEquals("DIGEST_CHANGED", changed.reason());
        assertEquals("第二条历史", jdbc.queryForObject("SELECT content_text FROM wx_message "
                + "WHERE recovered_id = 'rec-g'", String.class));

        // 指定群从头扫描只入该群，不推进共享游标。
        Long groupId = jdbc.queryForObject("SELECT id FROM wx_group", Long.class);
        requests.clear();
        recovery.start(groupId, false);
        Map<String, Object> groupJob = awaitDone();
        assertEquals(groupId, groupJob.get("groupId"));
        assertEquals(0, num(groupJob, "restored"));
        assertEquals(5, num(groupJob, "duplicates"));
        assertEquals(1, num(groupJob, "skippedOther")); // other@chatroom 在指定群之外
        assertTrue(requests.stream().anyMatch(u -> u.contains("after=0")));
        assertEquals(3, Db.number(recovery.status(), "cursor"));
    }
}
