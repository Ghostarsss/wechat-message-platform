package com.wxplatform.message;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class WercMessageParserVoiceTest {

    @Test
    void parsesIncomingVoiceAsPlayableWavAttachment() {
        WercMessageParser parser = new WercMessageParser(new ObjectMapper());
        String json = """
                {
                  "position": 42,
                  "message_type": 34,
                  "payload": {
                    "account_id": "acct-test",
                    "observed_at": "2026-12-16T12:00:00Z",
                    "route": {"conversation": "test-room@chatroom"},
                    "message": {
                      "native_message_id": "voice-message-42",
                      "message_type": 34
                    }
                  }
                }
                """;

        ParsedMessage parsed = parser.parse(json, null, "acct-test");

        assertEquals(34, parsed.messageType());
        assertEquals("STORED", parsed.processingStatus());
        assertNotNull(parsed.attachment());
        assertEquals("VOICE", parsed.attachment().mediaKind());
        assertEquals("wav", parsed.attachment().extension());
        assertEquals("voice-42.wav", parsed.attachment().originalName());
    }
}
