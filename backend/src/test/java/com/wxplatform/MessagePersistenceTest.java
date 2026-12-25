package com.wxplatform;

import com.wxplatform.message.MessagePersistenceService;
import com.wxplatform.message.ParsedMessage;
import com.wxplatform.message.WercMessageParser;
import com.wxplatform.message.WxAttachmentMapper;
import com.wxplatform.message.WxMessage;
import com.wxplatform.message.WxMessageMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
@ActiveProfiles("test")
class MessagePersistenceTest {

    @Autowired
    MessagePersistenceService persistence;
    @Autowired
    WercMessageParser parser;
    @Autowired
    WxMessageMapper messageMapper;
    @Autowired
    WxAttachmentMapper attachmentMapper;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    tools.jackson.databind.ObjectMapper mapper;
    @Autowired
    com.wxplatform.message.WxCursorMapper cursorMapper;
    @Autowired
    com.wxplatform.group.GroupService groupService;
    @Autowired
    com.wxplatform.ai.AiReplyQueue replyQueue;
    @Autowired
    com.wxplatform.common.Db db;
    @Autowired
    com.wxplatform.config.AppProperties properties;
    @org.springframework.beans.factory.annotation.Autowired
    com.wxplatform.retrieval.SearchQueue searchQueue;

    @BeforeEach
    void clean() {
        jdbc.update("DELETE FROM wx_attachment");
        jdbc.update("DELETE FROM wx_message");
        jdbc.update("DELETE FROM wx_cursor");
        jdbc.update("DELETE FROM wx_quarantine");
        TestMessages.register(jdbc);
    }

    @Test
    void savesMessageRawJsonAndAdvancesCursor() throws Exception {
        String raw = TestMessages.text(201, "第一条");
        MessagePersistenceService.SaveResult result =
                persistence.save(parser.parse(raw, 201L, "acct_test"));
        assertTrue(result.inserted());
        WxMessage saved = messageMapper.selectById(result.messageId());
        // MySQL 的 JSON 列会重排空格和键顺序，内容必须一致。
        assertEquals(mapper.readTree(raw), mapper.readTree(saved.getRawJson()));
        assertEquals(201, persistence.currentCursor("acct_test", 0));
    }

    @Test
    void duplicateDeliveryDoesNotInsertTwiceButAdvancesCursor() {
        ParsedMessage parsed = parser.parse(TestMessages.text(202, "重复"), null, null);
        assertTrue(persistence.save(parsed).inserted());
        // Simulate: insert committed earlier but cursor was lost; redelivery
        // must not duplicate and must move the cursor forward again.
        jdbc.update("UPDATE wx_cursor SET last_position = 0 WHERE account_id = 'acct_test'");
        MessagePersistenceService.SaveResult second = persistence.save(parsed);
        assertFalse(second.inserted());
        assertEquals(1, messageMapper.selectCount(null));
        assertEquals(202, persistence.currentCursor("acct_test", 0));
    }

    @Test
    void dbFailureRollsBackAndDoesNotAdvanceCursor() {
        persistence.save(parser.parse(TestMessages.text(203, "正常"), null, null));
        assertEquals(203, persistence.currentCursor("acct_test", 0));
        // native_message_id longer than VARCHAR(64) forces a DB write failure.
        ParsedMessage broken = parser.parse(TestMessages.text(204, "boom")
                .replace("9007199254741999", "9".repeat(80)), null, null);
        assertThrows(RuntimeException.class, () -> persistence.save(broken));
        assertEquals(203, persistence.currentCursor("acct_test", 0));
        assertEquals(1, messageMapper.selectCount(null));
    }

    @Test
    void voiceAndAttachmentMetadataAreStored() {
        MessagePersistenceService.SaveResult voice =
                persistence.save(parser.parse(TestMessages.voice(205), null, null));
        assertEquals("STORED",
                messageMapper.selectById(voice.messageId()).getProcessingStatus());

        MessagePersistenceService.SaveResult file = persistence.save(
                parser.parse(TestMessages.file(206, "报价单.pdf", 999), null, null));
        assertNotNull(file.attachmentId());
        assertEquals("PENDING", attachmentMapper.selectById(file.attachmentId()).getStatus());
        assertEquals("报价单.pdf",
                attachmentMapper.selectById(file.attachmentId()).getOriginalName());
        assertEquals(206, persistence.currentCursor("acct_test", 0));
    }

    @Test
    void anotherMessageAtTheSamePositionNeverOverwrites() {
        long id = persistence.save(parser.parse(TestMessages.text(220, "原文"), null, null)).messageId();
        MessagePersistenceService.SaveResult conflict = persistence.save(parser.parse(
                TestMessages.text(220, "另一条").replace("9007199254741999", "42")
                        .replace("wxid_sender1", "wxid_other"), null, null));
        assertEquals(MessagePersistenceService.Outcome.QUARANTINED, conflict.outcome());
        assertEquals("原文", messageMapper.selectById(id).getContentText());
        assertEquals("wxid_sender1", messageMapper.selectById(id).getSenderId());
        // 新安装实例的相同位置是另一条消息。
        assertTrue(persistence.save(parser.parse(TestMessages.text(220, "新实例"), null, null),
                "pc2", com.wxplatform.message.EventKind.CATCH_UP).inserted());
        assertEquals(0, persistence.currentCursor("acct_test", "pc3", 0));
    }

    @Test
    void tooManyBadMessagesStopTheStream() {
        for (int i = 0; i < 20; i++) {
            persistence.quarantine("acct_test", "default", 230 + i, null, "PARSE_FAILED", "x", "{}");
        }
        assertThrows(RuntimeException.class, () -> persistence.quarantine(
                "acct_test", "default", 250, null, "PARSE_FAILED", "x", "{}"));
        assertEquals(249, persistence.currentCursor("acct_test", 0));
        // 未确认属于登记群的内容不保存。
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM wx_quarantine WHERE event_json IS NOT NULL", Integer.class));
    }

    @Test
    void speakingTimeDoesNotDependOnTheServerTimeZone() {
        java.util.TimeZone original = java.util.TimeZone.getDefault();
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"));
            ParsedMessage parsed = parser.parse(TestMessages.text(260, "时间"), null, null);
            assertEquals(java.time.LocalDateTime.of(2026, 12, 14, 12, 0), parsed.occurred().utc());
            assertEquals("ORIGINAL", parsed.occurred().quality());
        } finally {
            java.util.TimeZone.setDefault(original);
        }
    }

    @Test
    void restartResumesFromPersistedCursor() {
        persistence.save(parser.parse(TestMessages.text(207, "a"), null, null));
        persistence.save(parser.parse(TestMessages.text(208, "b"), null, null));
        // A fresh service instance (simulating restart) sees the same cursor.
        MessagePersistenceService restarted = new MessagePersistenceService(
                messageMapper, cursorMapper, attachmentMapper, groupService, replyQueue,
                db, properties, searchQueue);
        assertEquals(208, restarted.currentCursor("acct_test", 0));
        assertEquals(0, restarted.currentCursor("never_seen_account", 0));
    }
}
