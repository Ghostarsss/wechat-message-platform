package com.wxplatform;

import com.wxplatform.collector.TestWercClients;
import com.wxplatform.collector.WercClient;
import com.wxplatform.config.WercProperties;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Media retrieval contract: POST prepare then GET read on the same path,
 * account_id query + Bearer auth, and the GET body is consumed inside the
 * exchange handler (regression test for the empty-body bug where the body
 * Flux was subscribed after the exchange Mono had completed).
 */
class WercClientMediaTest {

    @Test
    void prepareThenDownloadConsumesBodyInsideExchange() {
        WercProperties properties = new WercProperties();
        properties.setAccountId("acct_test");
        properties.setToken("secret-token");

        List<ClientRequest> requests = new ArrayList<>();
        byte[] png = "fake-png-bytes".getBytes(StandardCharsets.UTF_8);
        ExchangeFunction exchange = request -> {
            requests.add(request);
            if (request.method() == HttpMethod.POST) {
                return Mono.just(ClientResponse.create(HttpStatus.OK)
                        .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                        .body("{\"data\":{},\"sent\":false}")
                        .build());
            }
            DefaultDataBufferFactory factory = new DefaultDataBufferFactory();
            DataBuffer buffer = factory.allocateBuffer(png.length);
            buffer.write(png);
            return Mono.just(ClientResponse.create(HttpStatus.OK)
                    .header(HttpHeaders.CONTENT_TYPE, "image/png")
                    .header(HttpHeaders.CONTENT_LENGTH, Integer.toString(png.length))
                    .body(Flux.just(buffer))
                    .build());
        };
        WebClient webClient = WebClient.builder()
                .baseUrl("http://127.0.0.1:5031")
                .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer secret-token")
                .exchangeFunction(exchange)
                .build();
        WercClient client = TestWercClients.create(properties, webClient);

        client.prepareMedia("IMAGE", 20).block();
        AtomicReference<Long> bytes = new AtomicReference<>();
        Long total = client.downloadMedia("IMAGE", 20, download -> {
            long sum = 0;
            for (DataBuffer buffer : download.body().toIterable()) {
                sum += buffer.readableByteCount();
                DataBufferUtils.release(buffer);
            }
            bytes.set(sum);
            return sum;
        }).block();

        assertEquals(png.length, total);
        assertEquals(png.length, bytes.get());
        assertEquals(2, requests.size());
        assertEquals(HttpMethod.POST, requests.get(0).method());
        assertEquals(HttpMethod.GET, requests.get(1).method());
        for (ClientRequest request : requests) {
            assertEquals("/api/v1/messages/native/20/image", request.url().getPath());
            assertTrue(request.url().getQuery().contains("account_id=acct_test"),
                    request.url().toString());
            assertEquals("Bearer secret-token",
                    request.headers().getFirst(HttpHeaders.AUTHORIZATION));
        }
    }
}
