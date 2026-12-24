package com.wxplatform.api;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wxplatform.common.Secrets;
import com.wxplatform.config.AppProperties;
import com.wxplatform.media.AttachmentService;
import com.wxplatform.message.MessagePersistenceService;
import com.wxplatform.message.ParsedMessage;
import com.wxplatform.message.WercMessageParser;
import com.wxplatform.message.WxAttachment;
import com.wxplatform.message.WxAttachmentMapper;
import com.wxplatform.message.WxMessageMapper;
import com.wxplatform.outbox.OutboxService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.Map;

/**
 * Cross-machine mode receiver. The standalone collector on the Windows host
 * subscribes to the local WeRC SSE stream and pushes each raw message row
 * here over HTTPS. Auth: X-Ingest-Key must equal app.ingest-key; when the key
 * is not configured these endpoints are disabled (503).
 *
 * Idempotency: the same (account_id, position) unique key + cursor
 * transaction as direct mode, so collector retries are safe. The collector
 * only advances its local position file after a 200 from here.
 */
@RestController
@RequestMapping("/api/ingest")
public class IngestController {

    private static final Logger log = LoggerFactory.getLogger(IngestController.class);

    private final AppProperties appProperties;
    private final WercMessageParser parser;
    private final MessagePersistenceService persistence;
    private final AttachmentService attachmentService;
    private final WxMessageMapper messageMapper;
    private final WxAttachmentMapper attachmentMapper;
    private final ObjectMapper objectMapper;
    private final OutboxService outbox;

    public IngestController(AppProperties appProperties,
                            WercMessageParser parser,
                            MessagePersistenceService persistence,
                            AttachmentService attachmentService,
                            WxMessageMapper messageMapper,
                            WxAttachmentMapper attachmentMapper,
                            ObjectMapper objectMapper,
                            OutboxService outbox) {
        this.appProperties = appProperties;
        this.parser = parser;
        this.persistence = persistence;
        this.attachmentService = attachmentService;
        this.messageMapper = messageMapper;
        this.attachmentMapper = attachmentMapper;
        this.objectMapper = objectMapper;
        this.outbox = outbox;
    }

    /**
     * Next approved message for the collector to send. The body is the exact
     * WeRC send-text request; 204 means nothing is waiting.
     */
    @GetMapping("/outbox/next")
    public ResponseEntity<?> nextOutbox(
            @RequestHeader(value = "X-Ingest-Key", required = false) String ingestKey,
            @RequestParam("account_id") String accountId) {
        ResponseEntity<Map<String, Object>> authError = checkKey(ingestKey);
        if (authError != null) {
            return authError;
        }
        OutboxService.Delivery delivery = outbox.next(accountId);
        if (delivery == null) {
            return ResponseEntity.noContent().build();
        }
        return ResponseEntity.ok()
                .header("X-Outbox-Id", Long.toString(delivery.id()))
                .header("X-Delivery-Key", delivery.deliveryKey())
                .contentType(new MediaType("application", "json", java.nio.charset.StandardCharsets.UTF_8))
                .body(delivery.requestBody());
    }

    /** WeRC's unmodified answer; werc_status 0 means WeRC was unreachable. */
    @PostMapping("/outbox/{itemId}/result")
    public ResponseEntity<Map<String, Object>> outboxResult(
            @RequestHeader(value = "X-Ingest-Key", required = false) String ingestKey,
            @PathVariable long itemId,
            @RequestParam("account_id") String accountId,
            @RequestParam("werc_status") int wercStatus,
            @RequestBody(required = false) String body) {
        ResponseEntity<Map<String, Object>> authError = checkKey(ingestKey);
        if (authError != null) {
            return authError;
        }
        outbox.report(itemId, accountId, wercStatus, body);
        return ResponseEntity.ok(Map.of("recorded", true));
    }

    /**
     * Body: {"account_id":"...","position":123,"event":{ ...raw WeRC row... }}
     * The raw row is stored verbatim; position/account are cross-checked.
     */
    @PostMapping("/messages")
    public ResponseEntity<Map<String, Object>> ingestMessage(
            @RequestHeader(value = "X-Ingest-Key", required = false) String ingestKey,
            @RequestBody JsonNode body) throws IOException {
        ResponseEntity<Map<String, Object>> authError = checkKey(ingestKey);
        if (authError != null) {
            return authError;
        }
        JsonNode event = body.path("event");
        if (!event.isObject()) {
            return ResponseEntity.badRequest()
                    .body(Map.of("code", "BAD_REQUEST", "message", "event object is required"));
        }
        String accountId = body.path("account_id").asText(null);
        Long position = body.hasNonNull("position") ? body.get("position").asLong() : null;
        String rawJson = objectMapper.writeValueAsString(event);
        ParsedMessage parsed = parser.parse(rawJson, position, accountId);
        MessagePersistenceService.SaveResult result = persistence.save(parsed);
        return ResponseEntity.ok(Map.of(
                "inserted", result.inserted(),
                "messageId", result.messageId() == null ? -1 : result.messageId(),
                "position", parsed.position(),
                "attachmentId", result.attachmentId() == null ? -1 : result.attachmentId()));
    }

    /**
     * Attachment body upload from the collector (it downloaded the body from
     * its local WeRC). Form fields: account_id, position, media_kind, file.
     */
    @PostMapping("/attachments")
    public ResponseEntity<Map<String, Object>> ingestAttachment(
            @RequestHeader(value = "X-Ingest-Key", required = false) String ingestKey,
            @RequestParam("account_id") String accountId,
            @RequestParam("position") long position,
            @RequestParam("media_kind") String mediaKind,
            @RequestParam("file") MultipartFile file) throws IOException {
        ResponseEntity<Map<String, Object>> authError = checkKey(ingestKey);
        if (authError != null) {
            return authError;
        }
        if (!mediaKind.equals("IMAGE") && !mediaKind.equals("FILE")
                && !mediaKind.equals("VIDEO")) {
            return ResponseEntity.badRequest()
                    .body(Map.of("code", "BAD_REQUEST", "message", "unsupported media_kind"));
        }
        Long messageId = messageMapper.selectIdByAccountAndPosition(accountId, position);
        if (messageId == null) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                    "code", "MESSAGE_NOT_FOUND",
                    "message", "push the message before its attachment"));
        }
        WxAttachment attachment = attachmentMapper.selectOne(
                new LambdaQueryWrapper<WxAttachment>()
                        .eq(WxAttachment::getMessageId, messageId)
                        .eq(WxAttachment::getMediaKind, mediaKind));
        if (attachment == null) {
            attachment = new WxAttachment();
            attachment.setMessageId(messageId);
            attachment.setAccountId(accountId);
            attachment.setPosition(position);
            attachment.setMediaKind(mediaKind);
            attachment.setStatus("PENDING");
            attachment.setRetryCount(0);
            attachment.setCreatedAt(LocalDateTime.now());
            attachment.setUpdatedAt(LocalDateTime.now());
            attachmentMapper.insert(attachment);
        }
        if ("SUCCESS".equals(attachment.getStatus())) {
            return ResponseEntity.ok(Map.of("stored", true, "duplicate", true,
                    "attachmentId", attachment.getId()));
        }
        AttachmentService.StoredFile stored = attachmentService.storeUpload(
                attachment, file.getOriginalFilename(), file.getContentType(),
                file.getInputStream());
        attachment.setOriginalName(stored.originalName());
        attachment.setExtension(stored.extension());
        attachment.setSizeBytes(stored.sizeBytes());
        attachment.setContentType(stored.contentType());
        attachment.setStoragePath(stored.relativePath());
        attachment.setSha256(stored.sha256());
        attachment.setStatus("SUCCESS");
        attachment.setLastError(null);
        attachment.setNextRetryAt(null);
        attachment.setUpdatedAt(LocalDateTime.now());
        if (attachmentMapper.updateById(attachment) == 0) {
            attachmentService.discard(stored);
            return ResponseEntity.ok(Map.of("stored", false, "duplicate", false,
                    "attachmentId", attachment.getId()));
        }
        log.info("attachment received via collector id={} kind={} position={} bytes={}",
                attachment.getId(), mediaKind, position, stored.sizeBytes());
        return ResponseEntity.ok(Map.of("stored", true, "duplicate", false,
                "attachmentId", attachment.getId()));
    }

    private ResponseEntity<Map<String, Object>> checkKey(String provided) {
        String expected = appProperties.getIngestKey();
        if (expected == null || expected.isBlank()) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of(
                    "code", "INGEST_DISABLED",
                    "message", "app.ingest-key (APP_INGEST_KEY) is not configured"));
        }
        if (!Secrets.matches(expected, provided)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of(
                    "code", "UNAUTHORIZED", "message", "missing or invalid X-Ingest-Key"));
        }
        return null;
    }
}
