package com.wxplatform;

import com.wxplatform.collector.TestWercClients;
import com.wxplatform.collector.WercApiException;
import com.wxplatform.collector.WercClient;
import com.wxplatform.config.WercProperties;
import com.wxplatform.message.ParsedMessage;
import com.wxplatform.message.WercMessageParser;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import tools.jackson.databind.ObjectMapper;

import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** WeChat-Reception 新增能力在后台的对齐：朋友圈、语音错误码、空文件防御。 */
class CollectorSyncTest {

    @Test
    void momentsDetailSendsCollectorContract() {
        WercProperties properties = new WercProperties();
        properties.setAccountId("acct_test");
        AtomicReference<ClientRequest> seen = new AtomicReference<>();
        WebClient webClient = WebClient.builder()
                .baseUrl("http://collector.test")
                .exchangeFunction(request -> {
                    seen.set(request);
                    return Mono.just(ClientResponse.create(HttpStatus.OK)
                            .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                            .body("{\"anchor\":{\"id\":\"123\"}}")
                            .build());
                })
                .build();
        WercClient client = TestWercClients.create(properties, webClient);
        assertEquals("123", client.momentDetail("view-1", "123").block()
                .path("anchor").path("id").asString());
        assertEquals("/api/v1/moments/live/detail", seen.get().url().getPath());
    }

    @Test
    void voiceErrorCodesDriveRetryability() {
        assertTrue(new WercApiException(404, "x", false, "VOICE_NOT_FOUND").isRetryable());
        assertTrue(new WercApiException(404, "x", false, "VOICE_MEDIA_DB_NOT_FOUND").isRetryable());
        assertFalse(new WercApiException(422, "x", true, "VOICE_SILK_INVALID").isRetryable());
        assertFalse(new WercApiException(500, "x", true, "VOICE_DB_SCHEMA_UNSUPPORTED").isRetryable());
        assertEquals("VOICE_NOT_FOUND",
                new WercApiException(404, "x", false, "VOICE_NOT_FOUND").getCode());
    }

    @Test
    void emptyFileObservationIsMarkedAndHasNoAttachment() {
        WercMessageParser parser = new WercMessageParser(new ObjectMapper());
        String raw = TestMessages.file(201, "合同.pdf", 10)
                .replace("\"file\":{\"name\":\"合同.pdf\",\"size_bytes\":10,\"extension\":\"pdf\"},", "");
        ParsedMessage parsed = parser.parse(raw, null, null);
        assertEquals("EMPTY_APP_OBSERVATION", parsed.processingStatus());
        assertNull(parsed.attachment());
        // 完整文件不受影响
        assertEquals("STORED", parser.parse(TestMessages.file(202, "合同.pdf", 10), null, null)
                .processingStatus());
    }
}
