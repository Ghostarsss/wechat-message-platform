package com.wxplatform;

import com.wxplatform.archive.MessageClearService;
import com.wxplatform.media.AttachmentService;
import com.wxplatform.message.MessagePersistenceService;
import com.wxplatform.message.WercMessageParser;
import com.wxplatform.message.WxAttachmentMapper;
import com.wxplatform.message.WxMessageMapper;
import com.wxplatform.retrieval.SourceReader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
@ActiveProfiles("test")
class MessageClearTest {

    private static final String FILE = "clear-test/951-image.png";

    @Autowired
    MessageClearService clear;
    @Autowired
    MessagePersistenceService persistence;
    @Autowired
    WercMessageParser parser;
    @Autowired
    WxMessageMapper messageMapper;
    @Autowired
    WxAttachmentMapper attachmentMapper;
    @Autowired
    AttachmentService attachments;
    @Autowired
    SourceReader sources;
    @Autowired
    JdbcTemplate jdbc;

    long groupId;
    long textId;
    long imageId;
    long attachmentId;
    long blockId;
    Path file;

    @BeforeEach
    void setUp() throws Exception {
        clean();
        TestMessages.register(jdbc);
        groupId = jdbc.queryForObject("SELECT id FROM wx_group", Long.class);
        textId = persistence.save(parser.parse(TestMessages.text(951, "要清空的原文"), null, null)).messageId();
        MessagePersistenceService.SaveResult image =
                persistence.save(parser.parse(TestMessages.image(952), null, null));
        imageId = image.messageId();
        attachmentId = image.attachmentId();
        file = attachments.resolveStoredPath(FILE);
        Files.createDirectories(file.getParent());
        Files.writeString(file, "x");
        jdbc.update("UPDATE wx_attachment SET storage_path = ?, size_bytes = 1, status = 'SUCCESS'", FILE);

        jdbc.update("INSERT INTO wx_project (code, name) VALUES ('clear-test', '清空测试')");
        long projectId = jdbc.queryForObject("SELECT id FROM wx_project", Long.class);
        jdbc.update("INSERT INTO wx_message_project (message_id, project_id, assigned_by) VALUES (?, ?, 'test')",
                textId, projectId);
        jdbc.update("INSERT INTO wx_ai_reply_job (message_id, status, available_at, created_at, updated_at) "
                + "VALUES (?, 'queued', NOW(), NOW(), NOW())", textId);
        // 回应消息的待审核草稿应清空；手工草稿和已发送的保留。
        jdbc.update("INSERT INTO wx_outbox (group_id, source_message_id, body, status, delivery_key, "
                + "next_attempt_at, created_by) VALUES (?, ?, '回复草稿', 'pending_review', 'clear-reply', NOW(), 'test')",
                groupId, textId);
        jdbc.update("INSERT INTO wx_outbox (group_id, body, status, delivery_key, next_attempt_at, created_by) "
                + "VALUES (?, '手工草稿', 'pending_review', 'clear-manual', NOW(), 'test')", groupId);
        jdbc.update("INSERT INTO wx_outbox (group_id, source_message_id, body, status, delivery_key, "
                + "next_attempt_at, created_by, delivered_at) "
                + "VALUES (?, ?, '已发送', 'sent', 'clear-sent', NOW(), 'test', NOW())", groupId, textId);
        long replyId = jdbc.queryForObject(
                "SELECT id FROM wx_outbox WHERE delivery_key = 'clear-reply'", Long.class);
        jdbc.update("INSERT INTO outbox_evidence (outbox_id, seq, kind, object_id, title, excerpt, cited) "
                + "VALUES (?, 1, 'MESSAGE', ?, '原文', '要清空的原文', 1)", replyId, textId);
        jdbc.update("INSERT INTO wx_quarantine (account_id, source_instance, position, conversation_id, reason, "
                        + "event_json, created_at) VALUES ('acct_test', 'default', 953, 'group1@chatroom', "
                        + "'PARSE_FAILED', '{}', NOW())");
        jdbc.update("INSERT INTO import_batch (group_id, file_name, size_bytes, provider, range_from_utc, "
                        + "range_until_utc, status, created_by, created_at, updated_at) VALUES (?, 'a.jsonl', 1, 'test', "
                        + "NOW(), NOW(), 'COMMITTED', 'test', NOW(), NOW())", groupId);
        long batchId = jdbc.queryForObject("SELECT id FROM import_batch", Long.class);
        jdbc.update("INSERT INTO import_message (batch_id, line_no, message_id) VALUES (?, 1, ?)", batchId, textId);
        jdbc.update("INSERT INTO kb_document (title, category, group_id, name_key, audience, created_by, created_at) "
                + "VALUES ('群文件', 'GROUP_FILE', ?, 'a.xlsx', 'GROUPS', 'test', NOW())", groupId);
        long documentId = jdbc.queryForObject("SELECT id FROM kb_document", Long.class);
        jdbc.update("INSERT INTO kb_version (document_id, version_no, status, file_name, storage_path, sha256, "
                        + "size_bytes, message_id, attachment_id, parse_status, created_by, created_at) "
                        + "VALUES (?, 1, 'RECEIVED', 'a.xlsx', ?, REPEAT('a', 64), 1, ?, ?, 'PARSED', 'test', NOW())",
                documentId, FILE, imageId, attachmentId);
        long versionId = jdbc.queryForObject("SELECT id FROM kb_version", Long.class);
        jdbc.update("INSERT INTO kb_block (version_id, seq, location, body) VALUES (?, 1, '第 1 行', '群文件原文')",
                versionId);
        blockId = jdbc.queryForObject("SELECT id FROM kb_block", Long.class);
        jdbc.update("INSERT INTO subscription (template, group_id, params_json, max_runs_per_day, created_by, "
                + "created_at) VALUES ('KEYWORD_ALERT', ?, '{}', 10, 'test', NOW())", groupId);
        long subscriptionId = jdbc.queryForObject("SELECT id FROM subscription", Long.class);
        jdbc.update("INSERT INTO subscription_run (subscription_id, message_id, status, output, created_at) "
                + "VALUES (?, ?, 'DONE', '要清空的原文', NOW())", subscriptionId, textId);
        jdbc.update("INSERT INTO wx_report (report_type, group_id, period_start, period_end, status, body) "
                + "VALUES ('daily', ?, NOW(), NOW(), 'generated', '日报保留')", groupId);
        jdbc.update("DELETE FROM search_change");
    }

    @AfterEach
    void clean() {
        for (String table : new String[]{"wx_outbox", "wx_ai_reply_job", "subscription", "kb_document",
                "wiki_claim", "import_batch", "wx_message_project", "wx_project", "wx_report", "search_change",
                "wx_attachment", "wx_message", "wx_cursor", "wx_quarantine", "wx_group"}) {
            jdbc.update("DELETE FROM " + table);
        }
        jdbc.update("DELETE FROM wx_audit_event WHERE event_type = 'messages_cleared'");
    }

    private int count(String sql) {
        return jdbc.queryForObject(sql, Integer.class);
    }

    @Test
    void clearSoftDeletesEverythingAndQueriesExcludeIt() {
        Map<String, Object> result = clear.clear();

        assertEquals(2, result.get("messages"));
        assertEquals(1, result.get("attachments"));
        assertEquals(1, result.get("messageProjects"));
        assertEquals(1, result.get("aiReplyJobs"));
        assertEquals(1, result.get("outbox"));
        assertEquals(1, result.get("quarantine"));
        assertEquals(1, result.get("importMessages"));
        assertEquals(1, result.get("knowledgeVersions"));
        assertEquals(1, result.get("subscriptionRuns"));
        assertEquals(1, result.get("evidenceExcerpts"));
        // 两条消息 + 一个群文件版本都要从检索索引移除。
        assertEquals(3, result.get("searchChanges"));
        assertEquals(3, count("SELECT COUNT(*) FROM search_change"));

        // 行和文件都还在，只是 deleted_at 非空。
        assertEquals(2, count("SELECT COUNT(*) FROM wx_message WHERE deleted_at IS NOT NULL"));
        assertEquals(1, count("SELECT COUNT(*) FROM wx_attachment WHERE deleted_at IS NOT NULL"));
        assertTrue(Files.isRegularFile(file));
        // 手工草稿、已发送、日报保留。
        assertEquals(2, count("SELECT COUNT(*) FROM wx_outbox WHERE deleted_at IS NULL"));
        assertEquals(1, count("SELECT COUNT(*) FROM wx_report"));
        assertEquals("（原消息已清理）", jdbc.queryForObject(
                "SELECT excerpt FROM outbox_evidence", String.class));
        assertEquals(1, count("SELECT COUNT(*) FROM wx_audit_event WHERE event_type = 'messages_cleared'"));

        // 查询默认排除：详情、计数、会话列表、附件列表、检索原文和群文件片段。
        assertNull(messageMapper.selectById(textId));
        assertEquals(0, messageMapper.selectCount(null));
        assertTrue(messageMapper.selectConversations().isEmpty());
        assertNull(attachmentMapper.selectById(attachmentId));
        assertTrue(attachments.listByMessageId(imageId).isEmpty());
        assertNull(sources.read("MESSAGE", textId, null));
        assertNull(sources.read("BLOCK", blockId, null));
    }

    @Test
    void clearingAgainReturnsZeros() {
        clear.clear();
        Map<String, Object> second = clear.clear();
        second.forEach((key, value) -> {
            if (value instanceof Number number) {
                assertEquals(0, number.intValue(), key);
            }
        });
    }

    @Test
    void newMessagesStillArriveAndDeletedRedeliveryDoesNotRevive() {
        clear.clear();

        MessagePersistenceService.SaveResult fresh =
                persistence.save(parser.parse(TestMessages.text(960, "清空后的新消息"), null, null));
        assertTrue(fresh.inserted());
        assertEquals(1, messageMapper.selectCount(null));

        // 已软删除的位置重投递：只推进游标，不恢复、不新增行、不重新排回复。
        MessagePersistenceService.SaveResult again =
                persistence.save(parser.parse(TestMessages.text(951, "要清空的原文"), null, null));
        assertFalse(again.inserted());
        assertEquals(MessagePersistenceService.Outcome.DUPLICATE, again.outcome());
        assertEquals(1, messageMapper.selectCount(null));
        assertEquals(2, count("SELECT COUNT(*) FROM wx_message WHERE deleted_at IS NOT NULL"));
        assertEquals(1, count("SELECT COUNT(*) FROM wx_ai_reply_job WHERE deleted_at IS NOT NULL"));
        assertEquals(960, persistence.currentCursor("acct_test", 0));
    }
}
