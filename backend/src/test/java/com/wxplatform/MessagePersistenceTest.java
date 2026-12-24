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
    com.fasterxml.jackson.databind.ObjectMapper mapper;
    @Autowired
    com.wxplatform.message.WxCursorMapper cursorMapper;
    @Autowired
    com.wxplatform.group.GroupService groupService;
    @Autowired
    com.wxplatform.ai.AiReplyQueue replyQueue;

    @BeforeEach
    void clean() {
        jdbc.update("DELETE FROM wx_attachment");
        jdbc.update("DELETE FROM wx_message");
        jdbc.update("DELETE FROM wx_cursor");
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
        // conversation_id longer than VARCHAR(191) forces a DB write failure.
        ParsedMessage broken = new ParsedMessage(
                "acct_test", 204, "1", "x".repeat(300), "wxid_sender1", "unknown",
                1, null, "boom", TestMessages.text(204, "boom"), null, "STORED", null);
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
    void restartResumesFromPersistedCursor() {
        persistence.save(parser.parse(TestMessages.text(207, "a"), null, null));
        persistence.save(parser.parse(TestMessages.text(208, "b"), null, null));
        // A fresh service instance (simulating restart) sees the same cursor.
        MessagePersistenceService restarted = new MessagePersistenceService(
                messageMapper, cursorMapper, attachmentMapper, groupService, replyQueue);
        assertEquals(208, restarted.currentCursor("acct_test", 0));
        assertEquals(0, restarted.currentCursor("never_seen_account", 0));
    }
}
