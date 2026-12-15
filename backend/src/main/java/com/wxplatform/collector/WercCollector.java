package com.wxplatform.collector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wxplatform.config.WercProperties;
import com.wxplatform.media.AttachmentService;
import com.wxplatform.message.MessagePersistenceService;
import com.wxplatform.message.ParsedMessage;
import com.wxplatform.message.WercMessageParser;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Instant;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Owns the WeRC subscription lifecycle: connect, consume sequentially,
 * reconnect with exponential backoff from the DB-persisted cursor.
 *
 * Guarantees:
 * <ul>
 *   <li>At most one live subscription (guarded start + generation counter,
 *       stale reconnect timers are ignored).</li>
 *   <li>Messages are handled one at a time, in stream order
 *       (concatMap onto a bounded-elastic scheduler for blocking JDBC).</li>
 *   <li>If persisting a message fails, the stream is torn down and
 *       reconnected from the persisted cursor instead of skipping it.</li>
 *   <li>Reconnect delay is bounded (initial..max seconds + jitter), so a
 *       down WeRC is never hammered.</li>
 *   <li>Shutdown disposes the subscription and the scheduler.</li>
 * </ul>
 */
@Component
public class WercCollector {

    private static final Logger log = LoggerFactory.getLogger(WercCollector.class);

    private final WercProperties properties;
    private final WercClient client;
    private final WercMessageParser parser;
    private final MessagePersistenceService persistence;
    private final AttachmentService attachmentService;
    private final ObjectMapper objectMapper;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicReference<Disposable> subscription = new AtomicReference<>();
    private final AtomicInteger generation = new AtomicInteger(0);
    private final AtomicInteger reconnectAttempts = new AtomicInteger(0);
    private final AtomicLong receivedCount = new AtomicLong(0);
    private final AtomicReference<String> state = new AtomicReference<>("STOPPED");
    private final AtomicReference<String> lastError = new AtomicReference<>();
    private final AtomicReference<Instant> lastEventAt = new AtomicReference<>();
    private final AtomicReference<Instant> connectedAt = new AtomicReference<>();
    private ScheduledExecutorService scheduler;

    public WercCollector(WercProperties properties,
                         WercClient client,
                         WercMessageParser parser,
                         MessagePersistenceService persistence,
                         AttachmentService attachmentService,
                         ObjectMapper objectMapper) {
        this.properties = properties;
        this.client = client;
        this.parser = parser;
        this.persistence = persistence;
        this.attachmentService = attachmentService;
        this.objectMapper = objectMapper;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (!properties.isEnabled()) {
            state.set("DISABLED");
            log.info("WeRC direct collection disabled (werc.enabled=false); "
                    + "waiting for collector pushes on /api/ingest/**");
            return;
        }
        if (!properties.isConfigured()) {
            state.set("NOT_CONFIGURED");
            log.warn("WeRC account-id/token not configured; direct collection not started. "
                    + "Set WERC_ACCOUNT_ID and WERC_TOKEN (see README). "
                    + "Query APIs still work.");
            return;
        }
        if (!running.compareAndSet(false, true)) {
            log.debug("collector already running, ignoring duplicate start");
            return;
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "werc-collector");
            t.setDaemon(true);
            return t;
        });
        log.info("starting WeRC collector mode={} baseUrl={} account={}",
                properties.getMode(), properties.normalizedBaseUrl(), properties.getAccountId());
        connect();
    }

    @PreDestroy
    public void stop() {
        running.set(false);
        generation.incrementAndGet();
        Disposable disposable = subscription.getAndSet(null);
        if (disposable != null && !disposable.isDisposed()) {
            disposable.dispose();
        }
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
        state.set("STOPPED");
        log.info("WeRC collector stopped");
    }

    private void connect() {
        if (!running.get()) {
            return;
        }
        int gen = generation.incrementAndGet();
        long after = persistence.currentCursor(
                properties.getAccountId(), properties.getInitialPosition());
        state.set("CONNECTING");
        if (properties.isPollingMode()) {
            scheduler.submit(() -> pollLoop(gen, after));
        } else {
            connectSse(gen, after);
        }
    }

    private void connectSse(int gen, long after) {
        log.info("connecting WeRC SSE stream after position={} (attempt {})",
                after, reconnectAttempts.get() + 1);
        Disposable disposable = client.streamMessages(after)
                .concatMap(event -> Mono.fromRunnable(() -> handleEvent(event))
                        .subscribeOn(Schedulers.boundedElastic()))
                .subscribe(
                        ignored -> {
                        },
                        error -> onStreamEnded(gen, error),
                        () -> onStreamEnded(gen, null));
        subscription.set(disposable);
    }

    private void handleEvent(ServerSentEvent<String> event) {
        String type = event.event() == null ? "message" : event.event();
        lastEventAt.set(Instant.now());
        switch (type) {
            case "message.received" -> {
                markConnected();
                Long ssePosition = parsePosition(event.id());
                ParsedMessage parsed = parser.parse(
                        event.data(), ssePosition, properties.getAccountId());
                MessagePersistenceService.SaveResult result = persistence.save(parsed);
                receivedCount.incrementAndGet();
                if (result.inserted() && result.attachmentId() != null) {
                    attachmentService.downloadAsync(result.attachmentId());
                }
            }
            case "receive.status" -> {
                markConnected();
                log.debug("WeRC receive.status: {}", abbreviate(event.data()));
            }
            case "stream.closed" -> {
                // Auth/read failure reported by WeRC; the stream then ends and
                // the normal reconnect path (with backoff) takes over.
                log.warn("WeRC stream.closed: {}", abbreviate(event.data()));
                lastError.set("stream.closed " + abbreviate(event.data()));
            }
            default -> log.debug("ignoring SSE event type={}", type);
        }
    }

    private void pollLoop(int gen, long after) {
        long cursor = after;
        int failures = 0;
        while (running.get() && generation.get() == gen) {
            try {
                state.set("POLLING");
                String pageJson = client.pollMessages(
                        cursor, properties.getPolling().getLimit()).block();
                markConnected();
                failures = 0;
                JsonNode page = objectMapper.readTree(pageJson);
                JsonNode data = page.path("data");
                int count = 0;
                if (data.isArray()) {
                    for (JsonNode row : data) {
                        ParsedMessage parsed = parser.parse(
                                objectMapper.writeValueAsString(row), null,
                                properties.getAccountId());
                        MessagePersistenceService.SaveResult result = persistence.save(parsed);
                        receivedCount.incrementAndGet();
                        count++;
                        if (result.inserted() && result.attachmentId() != null) {
                            attachmentService.downloadAsync(result.attachmentId());
                        }
                    }
                }
                long next = page.path("next_cursor").asLong(cursor);
                cursor = Math.max(cursor, next);
                if (count == 0) {
                    sleepQuietly(properties.getPolling().getIntervalSeconds() * 1000L);
                }
            } catch (Exception e) {
                if (!running.get() || generation.get() != gen) {
                    return;
                }
                failures++;
                lastError.set(e.getMessage());
                long delay = backoffSeconds(failures);
                state.set("RECONNECT_WAIT");
                log.warn("WeRC polling failed ({}), retry in {}s: {}",
                        failures, delay, e.getMessage());
                // Re-read the persisted cursor: it is the only source of truth.
                cursor = persistence.currentCursor(
                        properties.getAccountId(), properties.getInitialPosition());
                sleepQuietly(delay * 1000L);
            }
        }
    }

    private void onStreamEnded(int gen, Throwable error) {
        if (!running.get() || generation.get() != gen) {
            return;
        }
        subscription.set(null);
        int attempt = reconnectAttempts.incrementAndGet();
        long delay = backoffSeconds(attempt);
        state.set("RECONNECT_WAIT");
        if (error != null) {
            lastError.set(error.getMessage());
            log.warn("WeRC SSE disconnected ({}), reconnect in {}s from persisted cursor",
                    error.getMessage(), delay);
        } else {
            log.warn("WeRC SSE stream ended, reconnect in {}s from persisted cursor", delay);
        }
        scheduler.schedule(() -> {
            if (running.get() && generation.get() == gen) {
                connect();
            }
        }, delay, TimeUnit.SECONDS);
    }

    private void markConnected() {
        if (!"CONNECTED".equals(state.get())) {
            state.set("CONNECTED");
            connectedAt.set(Instant.now());
            reconnectAttempts.set(0);
            log.info("WeRC collector connected");
        }
    }

    private long backoffSeconds(int attempt) {
        long initial = Math.max(1, properties.getReconnect().getInitialDelaySeconds());
        long max = Math.max(initial, properties.getReconnect().getMaxDelaySeconds());
        long delay = Math.min(max, initial << Math.min(attempt - 1, 10));
        long jitter = ThreadLocalRandom.current().nextLong(0, 1000);
        return delay + (jitter / 1000);
    }

    private void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private Long parsePosition(String id) {
        if (id == null || id.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(id.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("SSE id is not a numeric position: " + id);
        }
    }

    private String abbreviate(String value) {
        if (value == null) {
            return "";
        }
        return value.length() > 200 ? value.substring(0, 200) + "..." : value;
    }

    public record Status(String state, String mode, String accountId,
                         long persistedPosition, long receivedCount,
                         int reconnectAttempts, String lastError,
                         Instant connectedAt, Instant lastEventAt) {
    }

    public Status status() {
        long position = 0;
        try {
            if (properties.getAccountId() != null && !properties.getAccountId().isBlank()) {
                position = persistence.currentCursor(
                        properties.getAccountId(), properties.getInitialPosition());
            }
        } catch (RuntimeException e) {
            lastError.set("cursor read failed: " + e.getMessage());
        }
        return new Status(state.get(), properties.getMode(), properties.getAccountId(),
                position, receivedCount.get(), reconnectAttempts.get(),
                lastError.get(), connectedAt.get(), lastEventAt.get());
    }
}
