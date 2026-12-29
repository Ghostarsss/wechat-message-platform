package com.wxplatform.collector;

import tools.jackson.databind.JsonNode;
import com.wxplatform.ai.AiReplyQueue;
import com.wxplatform.common.Db;
import com.wxplatform.config.WercProperties;
import com.wxplatform.message.EventKind;
import com.wxplatform.message.MessagePersistenceService;
import com.wxplatform.message.WercMessageParser;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Component;
import reactor.core.scheduler.Schedulers;

import java.util.Map;

/**
 * Direct mode: WeRC may deliver a message before it has confirmed the sender
 * and the mentions, and announces them later as receive.author_updated. The
 * row is read again and the stored message completed, which also lets a late
 * confirmed mention reach the AI reply queue.
 */
@Component
public class WercEventListener {

    private static final Logger log = LoggerFactory.getLogger(WercEventListener.class);

    private final WercProperties properties;
    private final WercClient client;
    private final WercMessageParser parser;
    private final MessagePersistenceService persistence;
    private final Db db;
    private volatile boolean running;
    private Thread thread;

    public WercEventListener(WercProperties properties, WercClient client, WercMessageParser parser,
                             MessagePersistenceService persistence, Db db) {
        this.properties = properties;
        this.client = client;
        this.parser = parser;
        this.persistence = persistence;
        this.db = db;
    }

    @EventListener(ApplicationReadyEvent.class)
    public synchronized void start() {
        if (running || !properties.isEnabled() || !properties.isConfigured()) {
            return;
        }
        running = true;
        thread = new Thread(this::listen, "werc-events");
        thread.setDaemon(true);
        thread.start();
    }

    @PreDestroy
    public synchronized void stop() {
        running = false;
        if (thread != null) {
            thread.interrupt();
        }
    }

    private void listen() {
        long delay = 2;
        while (running) {
            long started = System.currentTimeMillis();
            try {
                client.streamEvents(db.setting(cursorKey()).path("eventId").asLong(0))
                        .publishOn(Schedulers.boundedElastic(), 1)
                        .doOnNext(this::handle)
                        .blockLast();
            } catch (RuntimeException e) {
                if (!running) {
                    return;
                }
                log.warn("WeRC event stream failed (events:read is required): {}", e.getMessage());
            }
            delay = System.currentTimeMillis() - started > 60_000 ? 2 : Math.min(300, delay * 2);
            pause(delay * 1000);
        }
    }

    private void handle(ServerSentEvent<String> event) {
        if (event.id() == null || event.id().isBlank()) {
            return;
        }
        long eventId = Long.parseLong(event.id().trim());
        if ("receive.author_updated".equals(event.event())) {
            refresh(db.parse(event.data()).at("/payload/position").asLong(0));
        }
        db.saveSetting(cursorKey(), Db.map("eventId", eventId));
    }

    private void refresh(long position) {
        String account = properties.getAccountId();
        String instance = properties.getSourceInstance();
        // The message stream may not have stored this row yet; saving it from
        // here would move the message cursor past rows that are still missing.
        while (running && position > persistence.currentCursor(account, instance, properties.getInitialPosition())) {
            pause(1000);
        }
        Map<String, Object> stored = db.one("SELECT sender_source, raw_json FROM wx_message "
                + "WHERE deleted_at IS NULL AND account_id = ? AND source_instance = ? AND position = ?", account, instance, position);
        if (!running || stored == null || (AiReplyQueue.VERIFIED.equals(stored.get("senderSource"))
                && AiReplyQueue.VERIFIED.equals(
                        db.parse(stored.get("rawJson")).at("/mentions/source").asString()))) {
            return;
        }
        JsonNode row = db.parse(client.pollMessages(position - 1, 1).block()).at("/data/0");
        if (row.path("position").asLong() == position) {
            // 是否还能补上回复由首次保存的判定决定，这里只补作者。
            persistence.save(parser.parse(db.json(row), position, account), instance, EventKind.CATCH_UP);
        }
    }

    private String cursorKey() {
        return "werc_events:" + Db.hash(properties.getAccountId()).substring(0, 16)
                // 默认实例沿用升级前的键，避免重复读取旧事件。
                + (MessagePersistenceService.DEFAULT_INSTANCE.equals(properties.getSourceInstance())
                ? "" : ":" + properties.getSourceInstance());
    }

    private void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("event listener stopped", e);
        }
    }
}
