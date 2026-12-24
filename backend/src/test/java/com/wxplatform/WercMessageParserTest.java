package com.wxplatform;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wxplatform.message.ParsedMessage;
import com.wxplatform.message.WercMessageParser;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class WercMessageParserTest {

    private final WercMessageParser parser = new WercMessageParser(new ObjectMapper());

    @Test
    void parsesTextMessage() {
        ParsedMessage parsed = parser.parse(TestMessages.text(101, "客户说周五交付"), 101L, "acct_test");
        assertEquals(101, parsed.position());
        assertEquals("acct_test", parsed.accountId());
        assertEquals("group1@chatroom", parsed.conversationId());
        assertEquals("wxid_sender1", parsed.senderId());
        assertEquals(1, parsed.messageType());
        assertEquals("客户说周五交付", parsed.contentText());
        assertEquals("9007199254741999", parsed.nativeMessageId());
        assertNotNull(parsed.messageTime());
        assertNull(parsed.attachment());
        assertEquals("STORED", parsed.processingStatus());
    }

    @Test
    void parsesImageFileVideoAttachmentHints() {
        assertEquals("IMAGE", parser.parse(TestMessages.image(102), null, null)
                .attachment().mediaKind());
        ParsedMessage file = parser.parse(TestMessages.file(103, "合同.pdf", 1234), null, null);
        assertEquals("FILE", file.attachment().mediaKind());
        assertEquals("合同.pdf", file.attachment().originalName());
        assertEquals(1234, file.attachment().sizeBytes());
        assertEquals("VIDEO", parser.parse(TestMessages.video(104), null, null)
                .attachment().mediaKind());
    }

    @Test
    void voiceIsStoredWithVoiceAttachment() {
        ParsedMessage voice = parser.parse(TestMessages.voice(105), null, null);
        assertEquals("STORED", voice.processingStatus());
        assertEquals("VOICE", voice.attachment().mediaKind());
    }

    @Test
    void unknownTypeKeepsRawJson() {
        String raw = TestMessages.unknownType(106);
        ParsedMessage parsed = parser.parse(raw, null, null);
        assertEquals(10002, parsed.messageType());
        assertEquals(raw, parsed.rawJson());
    }

    @Test
    void rejectsPositionMismatchAndWrongAccount() {
        assertThrows(IllegalArgumentException.class,
                () -> parser.parse(TestMessages.text(107, "x"), 108L, "acct_test"));
        assertThrows(IllegalArgumentException.class,
                () -> parser.parse(TestMessages.text(107, "x"), 107L, "other_account"));
        assertThrows(IllegalArgumentException.class,
                () -> parser.parse("not json", null, null));
    }
}
