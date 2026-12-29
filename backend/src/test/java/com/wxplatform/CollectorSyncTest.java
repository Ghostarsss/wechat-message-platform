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

import java.util.ArrayList;
import java.util.List;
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

    private static ClientResponse json(HttpStatus status, String body) {
        return ClientResponse.create(status)
                .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .body(body)
                .build();
    }

    @Test
    void liveViewIsPreparedOnceAndCached() {
        WercProperties properties = new WercProperties();
        properties.setAccountId("acct_test");
        List<String> paths = new ArrayList<>();
        WebClient webClient = WebClient.builder()
                .baseUrl("http://collector.test")
                .exchangeFunction(request -> {
                    paths.add(request.url().getPath());
                    return Mono.just(json(HttpStatus.OK,
                            "{\"view_id\":\"view-1\",\"expires_in_seconds\":120,"
                                    + "\"mode\":\"live_bounded_result_view\"}"));
                })
                .build();
        WercClient client = TestWercClients.create(properties, webClient);
        assertEquals("view-1", client.prepareLiveView().viewId());
        assertEquals("view-1", client.prepareLiveView().viewId());
        assertEquals(List.of("/api/v1/live/prepare"), paths);
    }

    @Test
    void staleViewIsRepreparedAndRetriedOnce() {
        WercProperties properties = new WercProperties();
        properties.setAccountId("acct_test");
        List<String> paths = new ArrayList<>();
        int[] prepares = {0};
        WebClient webClient = WebClient.builder()
                .baseUrl("http://collector.test")
                .exchangeFunction(request -> {
                    String path = request.url().getPath();
                    paths.add(path);
                    if (path.endsWith("/live/prepare")) {
                        return Mono.just(json(HttpStatus.OK,
                                "{\"view_id\":\"view-" + (++prepares[0])
                                        + "\",\"expires_in_seconds\":120,\"mode\":\"m\"}"));
                    }
                    if (prepares[0] == 1) {
                        return Mono.just(json(HttpStatus.CONFLICT,
                                "{\"error\":{\"code\":\"CURSOR_STALE\","
                                        + "\"message\":\"stale\",\"retryable\":true}}"));
                    }
                    return Mono.just(json(HttpStatus.OK, "{\"rows\":[],\"next\":null}"));
                })
                .build();
        WercClient client = TestWercClients.create(properties, webClient);
        assertEquals(0, client.momentsPageAuto(null, null).path("rows").size());
        assertEquals(List.of("/api/v1/live/prepare", "/api/v1/moments/live",
                "/api/v1/live/prepare", "/api/v1/moments/live"), paths);
    }

    @Test
    void momentAuthorsAggregateCountsEnterpriseAndNickname() {
        WercProperties properties = new WercProperties();
        properties.setAccountId("acct_test");
        WebClient webClient = WebClient.builder()
                .baseUrl("http://collector.test")
                .exchangeFunction(request -> {
                    if (request.url().getPath().endsWith("/live/prepare")) {
                        return Mono.just(json(HttpStatus.OK,
                                "{\"view_id\":\"view-1\",\"expires_in_seconds\":120,"
                                        + "\"mode\":\"m\"}"));
                    }
                    return Mono.just(json(HttpStatus.OK, """
                            {"rows":[
                              {"anchor":{"username":"alice"},
                               "content":{"details":{"likes":[
                                 {"username":"alice","nickname":"Alice L"}],
                                 "comments":[]}}},
                              {"anchor":{"username":"bob@openim"},"content":null},
                              {"anchor":{"username":"alice"},"content":null}],
                             "next":null,"scanned":3}"""));
                })
                .build();
        WercClient client = TestWercClients.create(properties, webClient);
        WercClient.MomentAuthors result = client.momentAuthors(20);
        assertTrue(result.complete());
        assertEquals(3, result.scanned());
        assertEquals(2, result.authors().size());
        assertEquals("alice", result.authors().get(0).username());
        assertEquals("Alice L", result.authors().get(0).nickname());
        assertEquals(2, result.authors().get(0).count());
        assertFalse(result.authors().get(0).enterprise());
        assertEquals("bob@openim", result.authors().get(1).username());
        assertTrue(result.authors().get(1).enterprise());
        assertNull(result.authors().get(1).nickname());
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
