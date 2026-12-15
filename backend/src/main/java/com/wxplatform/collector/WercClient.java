package com.wxplatform.collector;

import com.wxplatform.config.WercProperties;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;

/**
 * Thin client for the WeRC local HTTP API. Only read endpoints are used:
 * this platform never sends WeChat messages.
 *
 * Contract (WeRC docs/bot-client.md + contracts/openapi.json):
 * <ul>
 *   <li>SSE:  GET /api/v1/messages/native/stream?account_id=&amp;after=
 *       event message.received, id = product message position;
 *       Last-Event-ID header overrides after on reconnect.</li>
 *   <li>Poll: GET /api/v1/messages/native?account_id=&amp;after=&amp;limit=
 *       returns {data:[rows], next_cursor}.</li>
 *   <li>Media: POST /api/v1/messages/native/{position}/{image|file|video}
 *       ?account_id= prepares an encrypted cache (needs media:write),
 *       then GET on the same path reads the bytes (needs media:read).
 *       Cache lives 24h in WeRC, so download promptly after ingest.</li>
 * </ul>
 * Auth: Authorization: Bearer &lt;token&gt; on every request.
 */
@Component
public class WercClient {

    private final WercProperties properties;
    private final WebClient webClient;

    public WercClient(WercProperties properties) {
        this.properties = properties;
        this.webClient = WebClient.builder()
                .baseUrl(properties.normalizedBaseUrl())
                .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + properties.getToken())
                .codecs(configurer -> configurer.defaultCodecs()
                        .maxInMemorySize(4 * 1024 * 1024))
                .build();
    }

    public Flux<ServerSentEvent<String>> streamMessages(long after) {
        return webClient.get()
                .uri(uriBuilder -> uriBuilder
                        .path("/api/v1/messages/native/stream")
                        .queryParam("account_id", properties.getAccountId())
                        .queryParam("after", after)
                        .build())
                .header("Last-Event-ID", Long.toString(after))
                .accept(MediaType.TEXT_EVENT_STREAM)
                .retrieve()
                .onStatus(HttpStatusCode::isError, this::toError)
                .bodyToFlux(new ParameterizedTypeReference<ServerSentEvent<String>>() {
                });
    }

    public Mono<String> pollMessages(long after, int limit) {
        return webClient.get()
                .uri(uriBuilder -> uriBuilder
                        .path("/api/v1/messages/native")
                        .queryParam("account_id", properties.getAccountId())
                        .queryParam("after", after)
                        .queryParam("limit", Math.min(Math.max(limit, 1), 100))
                        .build())
                .accept(MediaType.APPLICATION_JSON)
                .retrieve()
                .onStatus(HttpStatusCode::isError, this::toError)
                .bodyToMono(String.class)
                .timeout(Duration.ofSeconds(30));
    }

    /** Step 1 of media retrieval: ask WeRC to download + cache the body. */
    public Mono<Void> prepareMedia(String mediaKind, long position) {
        return webClient.post()
                .uri(uriBuilder -> uriBuilder
                        .path("/api/v1/messages/native/{position}/{kind}")
                        .queryParam("account_id", properties.getAccountId())
                        .build(position, mediaPath(mediaKind)))
                .retrieve()
                .onStatus(HttpStatusCode::isError, this::toError)
                .bodyToMono(String.class)
                .timeout(Duration.ofMinutes(3))
                .then();
    }

    public record MediaDownload(HttpHeaders headers, Flux<DataBuffer> body) {
    }

    /** Step 2 of media retrieval: read the cached bytes. Caller must consume. */
    public Mono<MediaDownload> downloadMedia(String mediaKind, long position) {
        return webClient.get()
                .uri(uriBuilder -> uriBuilder
                        .path("/api/v1/messages/native/{position}/{kind}")
                        .queryParam("account_id", properties.getAccountId())
                        .build(position, mediaPath(mediaKind)))
                .accept(MediaType.APPLICATION_OCTET_STREAM, MediaType.ALL)
                .exchangeToMono(response -> {
                    if (response.statusCode().isError()) {
                        return toError(response).flatMap(Mono::error);
                    }
                    return Mono.just(new MediaDownload(
                            response.headers().asHttpHeaders(),
                            response.bodyToFlux(DataBuffer.class)));
                });
    }

    private String mediaPath(String mediaKind) {
        return switch (mediaKind) {
            case "IMAGE" -> "image";
            case "FILE" -> "file";
            case "VIDEO" -> "video";
            default -> throw new IllegalArgumentException("unsupported media kind: " + mediaKind);
        };
    }

    private Mono<? extends Throwable> toError(ClientResponse response) {
        int status = response.statusCode().value();
        return response.bodyToMono(String.class)
                .defaultIfEmpty("")
                .map(body -> {
                    String snippet = body.length() > 300 ? body.substring(0, 300) : body;
                    // 422 RECEIVED_MEDIA_INVALID is explicitly non-retryable per
                    // WeRC docs; 401/403 will not heal by fast retrying either,
                    // but the collector still retries slowly in case the user
                    // re-authorizes. 429 = another media download in progress.
                    boolean retryable = status != 422 && status != 404;
                    return new WercApiException(status,
                            "WeRC HTTP " + status + ": " + snippet, retryable);
                });
    }
}
