package com.wxplatform.collector;

import com.wxplatform.config.WercProperties;
import com.wxplatform.media.VoiceTranscriptionService;
import org.springframework.core.ParameterizedTypeReference;
import tools.jackson.databind.JsonNode;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.beans.factory.annotation.Autowired;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

/**
 * Thin client for the WeRC local HTTP API. Sending uses messages/send-text
 * and messages/send/quote, only for messages approved in the outbox.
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
 *   <li>History recovery: GET /api/v1/messages/recovered/status and
 *       GET /api/v1/messages/recovered?account_id=&amp;after=&amp;limit=
 *       (limit 1-10 batches, not rows) page through the messages WeRC
 *       backfilled from this machine's saved data. Needs messages:read
 *       plus account authorization; no live view_id. Rows cover private
 *       chats too, so callers must filter before storing.</li>
 * </ul>
 * Auth: Authorization: Bearer &lt;token&gt; on every request.
 */
@Component
public class WercClient {

    private static final Logger log = LoggerFactory.getLogger(WercClient.class);

    private final WercProperties properties;
    private final WebClient webClient;

    @Autowired
    public WercClient(WercProperties properties) {
        this(properties, WebClient.builder()
                .baseUrl(properties.normalizedBaseUrl())
                .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + properties.getToken())
                .codecs(configurer -> configurer.defaultCodecs()
                        // 补读一批可能含很多行，4 MB 不够；媒体走流式下载，不受此限。
                        .maxInMemorySize(16 * 1024 * 1024))
                .build());
    }

    WercClient(WercProperties properties, WebClient webClient) {
        this.properties = properties;
        this.webClient = webClient;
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

    /** Product events, e.g. receive.author_updated. Needs events:read. */
    public Flux<ServerSentEvent<String>> streamEvents(long after) {
        return webClient.get()
                .uri(uriBuilder -> uriBuilder
                        .path("/api/v1/events/stream")
                        .queryParam("account_id", properties.getAccountId())
                        .queryParam("after", after)
                        .build())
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

    /**
     * 自动补读进度：{source_count, pending_sources, pages, rows,
     * observed_through, errors, historical_complete}。historical_complete
     * 恒为 false，只覆盖本机已保存的记录。需要 messages:read + 账号授权。
     */
    public Mono<JsonNode> recoveredStatus() {
        return webClient.get()
                .uri(uriBuilder -> uriBuilder
                        .path("/api/v1/messages/recovered/status")
                        .queryParam("account_id", properties.getAccountId())
                        .build())
                .accept(MediaType.APPLICATION_JSON)
                .retrieve()
                .onStatus(HttpStatusCode::isError, this::toError)
                .bodyToMono(JsonNode.class)
                .timeout(Duration.ofSeconds(60));
    }

    /**
     * 一页补读批次：{data:[{position, source_id, observed_at, from, until,
     * rows[]}], next, has_more, status}。after 是批 position 游标，
     * limit 是批数（1-10），不是行数；after 超过已保存批数时采集端
     * 返回 CURSOR_STALE。行含私聊，入库前必须按已注册群过滤。
     */
    public Mono<JsonNode> recoveredPage(long after, int limit) {
        return webClient.get()
                .uri(uriBuilder -> uriBuilder
                        .path("/api/v1/messages/recovered")
                        .queryParam("account_id", properties.getAccountId())
                        .queryParam("after", Math.max(after, 0))
                        .queryParam("limit", Math.min(Math.max(limit, 1), 10))
                        .build())
                .accept(MediaType.APPLICATION_JSON)
                .retrieve()
                .onStatus(HttpStatusCode::isError, this::toError)
                .bodyToMono(JsonNode.class)
                .timeout(Duration.ofMinutes(2));
    }

    /** Step 1 of media retrieval: ask WeRC to download + cache the body. */
    public Mono<Void> prepareMedia(String mediaKind, long position) {
        String path = mediaPath(mediaKind);
        log.info("WeRC media prepare POST /api/v1/messages/native/{}/{} account_id={}",
                position, path, maskAccount(properties.getAccountId()));
        return webClient.post()
                .uri(uriBuilder -> uriBuilder
                        .path("/api/v1/messages/native/{position}/{kind}")
                        .queryParam("account_id", properties.getAccountId())
                        .build(position, path))
                .exchangeToMono(response -> {
                    log.info("WeRC media prepare response position={} kind={} status={} "
                                    + "contentType={} contentLength={}",
                            position, mediaKind, response.statusCode().value(),
                            response.headers().contentType().orElse(null),
                            response.headers().contentLength().orElse(-1L));
                    if (response.statusCode().isError()) {
                        return toError(response).flatMap(Mono::error);
                    }
                    return response.bodyToMono(String.class)
                            .defaultIfEmpty("")
                            .doOnNext(body -> log.info(
                                    "WeRC media prepare body position={} kind={} bytes={}",
                                    position, mediaKind,
                                    body.getBytes(java.nio.charset.StandardCharsets.UTF_8).length))
                            .then();
                })
                .timeout(Duration.ofMinutes(3));
    }

    public record MediaDownload(HttpHeaders headers, Flux<DataBuffer> body) {
    }

    /**
     * Step 2 of media retrieval: read the cached bytes.
     *
     * The body MUST be consumed inside the exchangeToMono handler: WebClient
     * releases the response connection when the handler Mono completes, so
     * returning the body Flux to be subscribed later (the previous
     * implementation) yields an empty body with HTTP 200. The handler runs
     * on boundedElastic because it blocks while streaming to disk.
     */
    public <T> Mono<T> downloadMedia(String mediaKind, long position,
                                     Function<MediaDownload, T> handler) {
        String path = mediaPath(mediaKind);
        log.info("WeRC media read GET /api/v1/messages/native/{}/{} account_id={}",
                position, path, maskAccount(properties.getAccountId()));
        return webClient.get()
                .uri(uriBuilder -> uriBuilder
                        .path("/api/v1/messages/native/{position}/{kind}")
                        .queryParam("account_id", properties.getAccountId())
                        .build(position, path))
                .accept(MediaType.APPLICATION_OCTET_STREAM, MediaType.ALL)
                .exchangeToMono(response -> {
                    log.info("WeRC media read response position={} kind={} status={} "
                                    + "contentType={} contentLength={}",
                            position, mediaKind, response.statusCode().value(),
                            response.headers().contentType().orElse(null),
                            response.headers().contentLength().orElse(-1L));
                    if (response.statusCode().isError()) {
                        return toError(response).flatMap(Mono::error);
                    }
                    MediaDownload download = new MediaDownload(
                            response.headers().asHttpHeaders(),
                            response.bodyToFlux(DataBuffer.class));
                    return Mono.fromCallable(() -> handler.apply(download))
                            .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic());
                })
                .timeout(Duration.ofMinutes(3));
    }

    /**
     * Read an incoming voice message from WeRC's dedicated voice endpoint.
     * Unlike image/file/video, this endpoint has no POST prepare step: WeRC
     * returns the cached voice after decoding SILK to a playable WAV.
     */
    public <T> Mono<T> downloadVoice(long position,
                                     Function<MediaDownload, T> handler) {
        log.info("WeRC voice read GET /api/v1/messages/native/{}/voice account_id={}",
                position, maskAccount(properties.getAccountId()));
        return webClient.get()
                .uri(uriBuilder -> uriBuilder
                        .path("/api/v1/messages/native/{position}/voice")
                        .queryParam("account_id", properties.getAccountId())
                        .build(position))
                .accept(MediaType.parseMediaType("audio/wav"), MediaType.APPLICATION_OCTET_STREAM)
                .exchangeToMono(response -> {
                    log.info("WeRC voice read response position={} status={} contentType={} contentLength={}",
                            position, response.statusCode().value(),
                            response.headers().contentType().orElse(null),
                            response.headers().contentLength().orElse(-1L));
                    if (response.statusCode().isError()) {
                        // WeRC caches received voices in the background a few
                        // seconds after the message, so 404 means "not yet".
                        return toError(response, true).flatMap(Mono::error);
                    }
                    MediaDownload download = new MediaDownload(
                            response.headers().asHttpHeaders(),
                            response.bodyToFlux(DataBuffer.class));
                    return Mono.fromCallable(() -> handler.apply(download))
                            .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic());
                })
                .timeout(Duration.ofMinutes(3));
    }

    /**
     * Runs WeChatBot's local offline ASR against an already received voice.
     * The recognition runs on the Windows WeChatBot machine; no audio is uploaded.
     */
    public Mono<String> transcribeReceivedVoice(long position) {
        return webClient.get()
                .uri("/api/v1/audio/asr-status")
                .accept(MediaType.APPLICATION_JSON)
                .retrieve()
                .onStatus(HttpStatusCode::isError, this::toError)
                .bodyToMono(JsonNode.class)
                .flatMap(status -> {
                    JsonNode models = status.path("models");
                    if (!status.path("available").asBoolean(false)
                            || !models.isArray() || models.isEmpty()) {
                        return Mono.error(new VoiceTranscriptionService.AsrUnavailableException(
                                "WeChatBot 离线语音识别不可用或尚未安装模型"));
                    }
                    String model = models.get(0).asString();
                    Map<String, Object> body = Map.of(
                            "account_id", properties.getAccountId(),
                            "source", Map.of("kind", "received", "position", position),
                            "model", model,
                            "language", "zh",
                            "request_id", UUID.randomUUID().toString());
                    return webClient.post()
                            .uri("/api/v1/audio/transcribe")
                            .contentType(MediaType.APPLICATION_JSON)
                            .bodyValue(body)
                            .retrieve()
                            .onStatus(HttpStatusCode::isError, this::toError)
                            .bodyToMono(JsonNode.class)
                            .timeout(Duration.ofMinutes(11))
                            .map(result -> result.path("text").asString(""));
                })
                .timeout(Duration.ofMinutes(12));
    }

    public record SendReply(int status, String body) {
    }

    /**
     * Send one approved text or quote. WeRC treats a repeated Idempotency-Key as the
     * same task and returns its state, so a retry never sends twice. HTTP
     * errors are returned, not thrown; only connection problems throw.
     */
    public Mono<SendReply> send(String path, String idempotencyKey, String requestBody) {
        return webClient.post()
                .uri(path)
                .header("Idempotency-Key", idempotencyKey)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(requestBody)
                .exchangeToMono(WercClient::toReply)
                .timeout(Duration.ofSeconds(30));
    }

    /** 读取发送任务的状态。reconcile 让 WeRC 先向微信回查，用于结果未知的任务。 */
    public Mono<SendReply> sendStatus(String operationId, boolean reconcile) {
        Mono<SendReply> reply = reconcile
                ? webClient.post().uri("/api/v1/outbox/{id}/reconcile", operationId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(Map.of("account_id", properties.getAccountId()))
                        .exchangeToMono(WercClient::toReply)
                : webClient.get().uri(uri -> uri.path("/api/v1/outbox/{id}")
                                .queryParam("account_id", properties.getAccountId()).build(operationId))
                        .exchangeToMono(WercClient::toReply);
        return reply.timeout(Duration.ofSeconds(30));
    }

    private static Mono<SendReply> toReply(ClientResponse response) {
        return response.bodyToMono(String.class).defaultIfEmpty("")
                .map(body -> new SendReply(response.statusCode().value(), body));
    }

    /** Collector error code from a JSON error body, e.g. VOICE_NOT_FOUND. */
    static String errorCode(String body) {
        if (body == null) {
            return null;
        }
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\"code\"\\s*:\\s*\"([A-Z][A-Z0-9_]{2,80})\"")
                .matcher(body);
        return m.find() ? m.group(1) : null;
    }

    /**
     * Moments query mirroring the collector MomentQuery. id filters one
     * moment; authorEnterpriseOnly keeps only enterprise-WeChat contacts
     * (username ends with @openim). Null fields are omitted.
     */
    public record MomentQuery(String text, String author, Long from, Long until,
                              Integer contentType, String id, boolean authorEnterpriseOnly) {
        Map<String, Object> toBody() {
            Map<String, Object> query = new LinkedHashMap<>();
            query.put("text", text == null ? "" : text);
            query.put("author", author);
            query.put("from", from);
            query.put("until", until);
            query.put("content_type", contentType);
            query.put("id", id);
            query.put("author_enterprise_only", authorEnterpriseOnly);
            return query;
        }
    }

    /**
     * One page of the local moments cache. Requires moments:read on the
     * collector token and a view_id from a live window (see
     * {@link #prepareLiveView()}); the collector does not fetch from
     * WeChat servers.
     */
    public Mono<JsonNode> momentsPage(String viewId, String cursor, MomentQuery query) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("account_id", properties.getAccountId());
        body.put("view_id", viewId);
        body.put("cursor", cursor);
        body.put("query", cursor == null && query != null ? query.toBody() : null);
        body.put("request_id", UUID.randomUUID().toString());
        return postJson("/api/v1/moments/live", body);
    }

    /** One moment by sns id from the local cache; 404 when not cached. */
    public Mono<JsonNode> momentDetail(String viewId, String snsId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("account_id", properties.getAccountId());
        body.put("view_id", viewId);
        body.put("sns_id", snsId);
        body.put("request_id", UUID.randomUUID().toString());
        return postJson("/api/v1/moments/live/detail", body);
    }

    /** A live-read window opened on the collector; usable until {@code usableUntil}. */
    public record LiveView(String viewId, String mode, Instant usableUntil) {
    }

    private volatile LiveView cachedView;

    /**
     * Open (or reuse) a live-read window via POST /api/v1/live/prepare.
     * Needs moments:read or sessions:read on the collector token. The
     * collector window lives ~120s; the cache is dropped 60s before
     * expiry so callers never ride a nearly-dead view. Blocking: callers
     * here already block on collector reads.
     */
    public synchronized LiveView prepareLiveView() {
        LiveView cached = cachedView;
        if (cached != null && Instant.now().isBefore(cached.usableUntil())) {
            return cached;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("account_id", properties.getAccountId());
        body.put("request_id", UUID.randomUUID().toString());
        body.put("single", false);
        JsonNode result = postJson("/api/v1/live/prepare", body).block();
        String viewId = result == null ? "" : result.path("view_id").asString("");
        if (viewId.isBlank()) {
            throw new WercApiException(502, "采集端没有返回实时窗口 view_id", true,
                    "COLLECTOR_EMPTY");
        }
        long expires = result.path("expires_in_seconds").asLong(0);
        // 提前 60 秒失效；窗口本身不足 60 秒时用一半寿命，避免每次调用都重开。
        long usable = expires > 60 ? expires - 60 : Math.max(1, expires / 2);
        LiveView view = new LiveView(viewId, result.path("mode").asString(""),
                Instant.now().plusSeconds(usable));
        cachedView = view;
        log.info("WeRC live view prepared mode={} expiresInSeconds={} usableSeconds={}",
                view.mode(), expires, usable);
        return view;
    }

    /** Drop the cached window, e.g. after the collector reports it stale. */
    public synchronized void invalidateLiveView() {
        cachedView = null;
    }

    private static boolean isStaleView(Throwable error) {
        return error instanceof WercApiException api
                && "CURSOR_STALE".equals(api.getCode());
    }

    /**
     * Moments page with an auto-prepared view. On a stale-view error the
     * cache is cleared and the first page is retried once with a fresh
     * window; a cursor is bound to its original window, so cursor pages
     * are not retried (the caller restarts from the first page).
     */
    public JsonNode momentsPageAuto(String cursor, MomentQuery query) {
        try {
            return momentsPage(prepareLiveView().viewId(), cursor, query).block();
        } catch (RuntimeException e) {
            if (!isStaleView(e)) {
                throw e;
            }
            invalidateLiveView();
            if (cursor != null) {
                throw e;
            }
            log.info("WeRC live view stale, repreparing and retrying moments page once");
            return momentsPage(prepareLiveView().viewId(), null, query).block();
        }
    }

    /** Moment detail with an auto-prepared view; retries once on stale view. */
    public JsonNode momentDetailAuto(String snsId) {
        try {
            return momentDetail(prepareLiveView().viewId(), snsId).block();
        } catch (RuntimeException e) {
            if (!isStaleView(e)) {
                throw e;
            }
            invalidateLiveView();
            log.info("WeRC live view stale, repreparing and retrying moment detail once");
            return momentDetail(prepareLiveView().viewId(), snsId).block();
        }
    }

    private Map<String, String> friendNames = Map.of();
    private Instant friendNamesUntil = Instant.MIN;

    /** 当前采集账号的好友备注优先。目录不可用时不阻断朋友圈，也不继续使用过期备注。 */
    synchronized Map<String, String> friendNames() {
        if (Instant.now().isBefore(friendNamesUntil)) {
            return friendNames;
        }
        try {
            JsonNode result = webClient.get()
                    .uri(builder -> builder.path("/api/v1/contacts/friends")
                            .queryParam("account_id", properties.getAccountId()).build())
                    .retrieve().onStatus(HttpStatusCode::isError, this::toError)
                    .bodyToMono(JsonNode.class).block(Duration.ofSeconds(3));
            if (result == null || !result.path("data").isArray()
                    || !result.path("account_id").asString("").equals(properties.getAccountId())) {
                throw new IllegalStateException("Invalid friend directory");
            }
            Map<String, String> names = new LinkedHashMap<>();
            for (JsonNode friend : result.path("data")) {
                String user = friend.path("username").asString("");
                String name = friend.path("remark").asString("").strip();
                if (name.isEmpty()) name = friend.path("nickname").asString("").strip();
                if (!user.isBlank() && !name.isEmpty()) names.put(user, name);
            }
            friendNames = Map.copyOf(names);
            friendNamesUntil = Instant.now().plusSeconds(300);
        } catch (RuntimeException e) {
            log.warn("朋友圈无法读取好友备注，请检查 friends:read 权限和采集端状态：{}",
                    e instanceof WercApiException api ? api.getStatus() : e.getClass().getSimpleName());
            friendNames = Map.of();
            friendNamesUntil = Instant.now().plusSeconds(30);
        }
        return friendNames;
    }

    /** Author candidate aggregated from cached moments. */
    public record MomentAuthor(String username, String nickname, boolean enterprise,
                               long count) {
    }

    public record MomentAuthors(List<MomentAuthor> authors, long scanned, boolean complete) {
    }

    static void collectNicknames(JsonNode row, Map<String, String> nicknames) {
        JsonNode details = row.path("content").path("details");
        for (String kind : List.of("likes", "comments")) {
            for (JsonNode interaction : details.path(kind)) {
                String user = interaction.path("username").asString("");
                String nickname = interaction.path("nickname").asString("").strip();
                if (!user.isBlank() && !nickname.isEmpty() && !nickname.equals(user)) {
                    nicknames.putIfAbsent(user, nickname);
                }
            }
        }
    }

    /** Only list authors present in the cache, with interaction nicknames as fallback. */
    public MomentAuthors momentAuthors(int maxPages) {
        Map<String, Long> counts = new LinkedHashMap<>();
        Map<String, String> nicknames = new LinkedHashMap<>();
        long scanned = 0;
        boolean complete = false;
        String cursor = null;
        for (int page = 0; page < Math.max(1, maxPages); page++) {
            JsonNode result = momentsPageAuto(cursor, null);
            if (result == null) {
                break;
            }
            scanned += result.path("scanned").asLong(0);
            for (JsonNode row : result.path("rows")) {
                String username = row.path("anchor").path("username").asString("");
                if (!username.isBlank()) {
                    counts.merge(username, 1L, Long::sum);
                }
                collectNicknames(row, nicknames);
            }
            cursor = result.path("next").isString() ? result.path("next").asString() : null;
            if (cursor == null || cursor.isBlank()) {
                complete = true;
                break;
            }
        }
        List<MomentAuthor> authors = new ArrayList<>();
        counts.forEach((username, count) -> authors.add(new MomentAuthor(username,
                nicknames.get(username), username.endsWith("@openim"), count)));
        authors.sort(Comparator.comparingLong(MomentAuthor::count).reversed()
                .thenComparing(MomentAuthor::username));
        return new MomentAuthors(authors, scanned, complete);
    }

    /** 朋友圈媒体 manifest：采集端按 anchor+slot+variant 载入/复用缓存后返回。 */
    public record MomentMedia(String id, String mime, String fileName, long size) {
    }

    /**
     * Load one moments media item on the collector (POST /moments/media).
     * Needs moments:read + media:read on the token. The selection anchor
     * comes from a LiveMoment row (id/row_id/username); variant is
     * original/thumbnail/live_video. Retries once with a fresh view when
     * the cached window went stale.
     */
    public MomentMedia momentMedia(String snsId, String rowId, String username,
                                   int slot, String variant) {
        try {
            return momentMediaOnce(prepareLiveView().viewId(), snsId, rowId, username, slot, variant);
        } catch (RuntimeException e) {
            if (!isStaleView(e)) {
                throw e;
            }
            invalidateLiveView();
            return momentMediaOnce(prepareLiveView().viewId(), snsId, rowId, username, slot, variant);
        }
    }

    private MomentMedia momentMediaOnce(String viewId, String snsId, String rowId,
                                        String username, int slot, String variant) {
        Map<String, Object> anchor = new LinkedHashMap<>();
        anchor.put("id", snsId);
        anchor.put("row_id", rowId);
        anchor.put("username", username);
        Map<String, Object> selection = new LinkedHashMap<>();
        selection.put("anchor", anchor);
        selection.put("slot", slot);
        selection.put("variant", variant);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("account_id", properties.getAccountId());
        body.put("view_id", viewId);
        body.put("selection", selection);
        body.put("request_id", UUID.randomUUID().toString());
        JsonNode result = postJson("/api/v1/moments/media", body).block();
        String id = result == null ? "" : result.path("id").asString("");
        if (id.isBlank()) {
            throw new WercApiException(502, "采集端没有返回朋友圈媒体标识", true,
                    "COLLECTOR_EMPTY");
        }
        return new MomentMedia(id, result.path("mime").asString("application/octet-stream"),
                result.path("file_name").asString("moment-media"),
                result.path("size").asLong(0));
    }

    /**
     * Stream moments media bytes (POST /moments/media/content). Same
     * consume-inside-handler rule as {@link #downloadMedia}.
     */
    public <T> Mono<T> downloadMomentMedia(String mediaId,
                                           Function<MediaDownload, T> handler) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("account_id", properties.getAccountId());
        body.put("id", mediaId);
        return webClient.post()
                .uri("/api/v1/moments/media/content")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body)
                .accept(MediaType.ALL)
                .exchangeToMono(response -> {
                    if (response.statusCode().isError()) {
                        return toError(response).flatMap(Mono::error);
                    }
                    MediaDownload download = new MediaDownload(
                            response.headers().asHttpHeaders(),
                            response.bodyToFlux(DataBuffer.class));
                    return Mono.fromCallable(() -> handler.apply(download))
                            .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic());
                })
                .timeout(Duration.ofMinutes(5));
    }

    private Mono<JsonNode> postJson(String path, Map<String, Object> body) {
        return webClient.post()
                .uri(path)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body)
                .retrieve()
                .onStatus(HttpStatusCode::isError, this::toError)
                .bodyToMono(JsonNode.class)
                .timeout(Duration.ofSeconds(60));
    }

    private static String maskAccount(String accountId) {
        if (accountId == null || accountId.length() <= 4) {
            return "****";
        }
        return accountId.substring(0, 4) + "****";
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
        return toError(response, false);
    }

    private Mono<? extends Throwable> toError(ClientResponse response, boolean notFoundRetryable) {
        int status = response.statusCode().value();
        return response.bodyToMono(String.class)
                .defaultIfEmpty("")
                .map(body -> {
                    String snippet = body.length() > 300 ? body.substring(0, 300) : body;
                    // 422 RECEIVED_MEDIA_INVALID is explicitly non-retryable per
                    // WeRC docs; 401/403 will not heal by fast retrying either,
                    // but the collector still retries slowly in case the user
                    // re-authorizes. 429 = another media download in progress.
                    boolean retryable = status != 422 && (status != 404 || notFoundRetryable);
                    String code = errorCode(body);
                    String label = code == null ? "" : " [" + code + "]";
                    return new WercApiException(status,
                            "WeRC HTTP " + status + label + ": " + snippet, retryable, code);
                });
    }
}
