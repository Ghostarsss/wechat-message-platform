package com.wxplatform.api;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wxplatform.common.Db;
import com.wxplatform.common.Secrets;
import com.wxplatform.config.AppProperties;
import com.wxplatform.media.AttachmentService;
import com.wxplatform.message.MessagePersistenceService;
import com.wxplatform.message.MessageReceiver;
import com.wxplatform.message.WxAttachment;
import com.wxplatform.message.WxAttachmentMapper;
import com.wxplatform.message.WxMessage;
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
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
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
    private final MessageReceiver receiver;
    private final AttachmentService attachmentService;
    private final WxMessageMapper messageMapper;
    private final WxAttachmentMapper attachmentMapper;
    private final ObjectMapper objectMapper;
    private final OutboxService outbox;

    public IngestController(AppProperties appProperties,
                            MessageReceiver receiver,
                            AttachmentService attachmentService,
                            WxMessageMapper messageMapper,
                            WxAttachmentMapper attachmentMapper,
                            ObjectMapper objectMapper,
                            OutboxService outbox) {
        this.appProperties = appProperties;
        this.receiver = receiver;
        this.attachmentService = attachmentService;
        this.messageMapper = messageMapper;
        this.attachmentMapper = attachmentMapper;
        this.objectMapper = objectMapper;
        this.outbox = outbox;
    }

    /**
     * Next approved message for the collector to send. The body is the exact
     * WeRC send-text request; 204 means nothing is waiting.
     * 仅供旧采集端使用，领取不到引用回复。新采集端使用 POST /outbox/claim。
     */
    @GetMapping("/outbox/next")
    public ResponseEntity<?> nextOutbox(
            @RequestHeader(value = "X-Ingest-Key", required = false) String ingestKey,
            @RequestParam("account_id") String accountId) {
        ResponseEntity<Map<String, Object>> authError = checkKey(ingestKey);
        if (authError != null) {
            return authError;
        }
        OutboxService.Delivery delivery = outbox.claim(accountId, "legacy-collector", false);
        if (delivery == null) {
            return ResponseEntity.noContent().build();
        }
        return ResponseEntity.ok()
                .header("X-Outbox-Id", Long.toString(delivery.id()))
                .header("X-Delivery-Key", delivery.deliveryKey())
                .contentType(new MediaType("application", "json", java.nio.charset.StandardCharsets.UTF_8))
                .body(delivery.requestBody());
    }

    /** 领取一条发送任务和需要查询结果的任务。Body: {"account_id":"...","source_instance":"..."} */
    @PostMapping("/outbox/claim")
    public ResponseEntity<Map<String, Object>> claimOutbox(
            @RequestHeader(value = "X-Ingest-Key", required = false) String ingestKey,
            @RequestBody JsonNode body) {
        ResponseEntity<Map<String, Object>> authError = checkKey(ingestKey);
        if (authError != null) {
            return authError;
        }
        String accountId = body.path("account_id").asText("");
        OutboxService.Delivery send = outbox.claim(accountId,
                "collector:" + instance(body.path("source_instance").asText(null)), true);
        return ResponseEntity.ok(Db.map(
                "send", send == null ? null : Db.map("id", send.id(), "lease_epoch", send.epoch(),
                        "path", send.path(), "delivery_key", send.deliveryKey(), "body", send.requestBody()),
                "checks", outbox.checks(accountId).stream().map(check -> Db.map("id", check.id(),
                        "operation_id", check.operationId(), "reconcile", check.reconcile())).toList()));
    }

    /** 已提交任务的查询结果，body 是 WeRC 的原始答复。 */
    @PostMapping("/outbox/{itemId}/check")
    public ResponseEntity<Map<String, Object>> outboxCheck(
            @RequestHeader(value = "X-Ingest-Key", required = false) String ingestKey,
            @PathVariable long itemId,
            @RequestParam("account_id") String accountId,
            @RequestParam("werc_status") int wercStatus,
            @RequestBody(required = false) String body) {
        ResponseEntity<Map<String, Object>> authError = checkKey(ingestKey);
        if (authError != null) {
            return authError;
        }
        outbox.reportCheck(itemId, accountId, wercStatus, body);
        return ResponseEntity.ok(Map.of("recorded", true));
    }

    /** WeRC's unmodified answer; werc_status 0 means WeRC was unreachable. */
    @PostMapping("/outbox/{itemId}/result")
    public ResponseEntity<Map<String, Object>> outboxResult(
            @RequestHeader(value = "X-Ingest-Key", required = false) String ingestKey,
            @PathVariable long itemId,
            @RequestParam("account_id") String accountId,
            @RequestParam("werc_status") int wercStatus,
            @RequestParam(value = "lease_epoch", required = false) Integer leaseEpoch,
            @RequestBody(required = false) String body) {
        ResponseEntity<Map<String, Object>> authError = checkKey(ingestKey);
        if (authError != null) {
            return authError;
        }
        outbox.report(itemId, accountId, leaseEpoch, wercStatus, body);
        return ResponseEntity.ok(Map.of("recorded", true));
    }

    /**
     * Body: {"account_id":"...","position":123,"event":{ ...raw WeRC row... }}
     * The raw row is stored verbatim; position/account are cross-checked.
     * 可选 source_instance（安装实例）和 received_at（采集端收到的时间，带时区）。
     * outcome 为 STORED、DUPLICATE、SKIPPED 或 QUARANTINED，四种都可以推进位置。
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
        MessagePersistenceService.SaveResult result = receiver.receive(rawJson, position, accountId,
                instance(body.path("source_instance").asText(null)), receivedAt(body));
        return ResponseEntity.ok(Map.of(
                "outcome", result.outcome().name(),
                "reason", result.reason() == null ? "" : result.reason(),
                "inserted", result.inserted(),
                "messageId", result.messageId() == null ? -1 : result.messageId(),
                "position", position == null ? event.path("position").asLong() : position,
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
            @RequestParam(value = "source_instance", required = false) String sourceInstance,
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
        WxMessage message = messageMapper.selectBySource(accountId, instance(sourceInstance), position);
        if (message == null) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                    "code", "MESSAGE_NOT_FOUND",
                    "message", "push the message before its attachment"));
        }
        Long messageId = message.getId();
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

    private static String instance(String value) {
        if (value == null || value.isBlank()) {
            return MessagePersistenceService.DEFAULT_INSTANCE;
        }
        if (!value.matches("[A-Za-z0-9_-]{1,64}")) {
            throw new IllegalArgumentException("invalid source_instance");
        }
        return value;
    }

    /** 旧采集端不带时间，按服务器收到的时间计算。 */
    private static Instant receivedAt(JsonNode body) {
        try {
            return body.hasNonNull("received_at")
                    ? OffsetDateTime.parse(body.get("received_at").asText()).toInstant() : Instant.now();
        } catch (DateTimeException e) {
            throw new IllegalArgumentException("invalid received_at");
        }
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
