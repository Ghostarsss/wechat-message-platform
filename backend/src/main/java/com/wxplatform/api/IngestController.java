package com.wxplatform.api;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.wxplatform.common.Db;
import com.wxplatform.common.ApiException;
import com.wxplatform.common.Inputs;
import com.wxplatform.collector.CollectorService;
import com.wxplatform.media.AttachmentService;
import com.wxplatform.media.MediaJobService;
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

    private final CollectorService collectors;
    private final MediaJobService media;
    private final MessagePersistenceService persistence;
    private final MessageReceiver receiver;
    private final AttachmentService attachmentService;
    private final WxMessageMapper messageMapper;
    private final WxAttachmentMapper attachmentMapper;
    private final ObjectMapper objectMapper;
    private final OutboxService outbox;

    public IngestController(CollectorService collectors,
                            MediaJobService media,
                            MessagePersistenceService persistence,
                            MessageReceiver receiver,
                            AttachmentService attachmentService,
                            WxMessageMapper messageMapper,
                            WxAttachmentMapper attachmentMapper,
                            ObjectMapper objectMapper,
                            OutboxService outbox) {
        this.collectors = collectors;
        this.media = media;
        this.persistence = persistence;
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
        CollectorService.Identity who = sender(ingestKey, accountId, null);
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
        CollectorService.Identity who = sender(ingestKey, body.path("account_id").asString(""),
                body.path("source_instance").asString(null));
        String accountId = who.accountId();
        OutboxService.Delivery send = outbox.claim(accountId, "collector:" + who.instance(), true);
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
        sender(ingestKey, accountId, null);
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
        sender(ingestKey, accountId, null);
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
        CollectorService.Identity who = collectors.require(ingestKey, body.path("account_id").asString(null),
                body.path("source_instance").asString(null));
        JsonNode event = body.path("event");
        if (!event.isObject()) {
            return ResponseEntity.badRequest()
                    .body(Map.of("code", "BAD_REQUEST", "message", "event object is required"));
        }
        Long position = body.hasNonNull("position") ? body.get("position").asLong() : null;
        String rawJson = objectMapper.writeValueAsString(event);
        MessagePersistenceService.SaveResult result = receiver.receive(rawJson, position, who.accountId(),
                who.instance(), receivedAt(body));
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
        CollectorService.Identity who = collectors.require(ingestKey, accountId, sourceInstance);
        if (!mediaKind.equals("IMAGE") && !mediaKind.equals("FILE")
                && !mediaKind.equals("VIDEO") && !mediaKind.equals("VOICE")) {
            return ResponseEntity.badRequest()
                    .body(Map.of("code", "BAD_REQUEST", "message", "unsupported media_kind"));
        }
        WxMessage message = messageMapper.selectBySource(who.accountId(), who.instance(), position);
        if (message != null && message.getDeletedAt() != null) {
            // 消息已软删除：附件不再接收，避免清空后又把文件写回来。采集端按已处理推进。
            return ResponseEntity.ok(Map.of(
                    "stored", false, "duplicate", true, "attachmentId", -1));
        }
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
        if (!attachmentService.receive(attachment, file.getOriginalFilename(), file.getContentType(),
                file.getInputStream())) {
            return ResponseEntity.ok(Map.of("stored", false, "duplicate", false,
                    "attachmentId", attachment.getId()));
        }
        log.info("attachment received via collector id={} kind={} position={} bytes={}",
                attachment.getId(), mediaKind, position, attachment.getSizeBytes());
        return ResponseEntity.ok(Map.of("stored", true, "duplicate", false,
                "attachmentId", attachment.getId()));
    }

    /** 旧采集端不带时间，按服务器收到的时间计算。 */
    private static Instant receivedAt(JsonNode body) {
        try {
            return body.hasNonNull("received_at")
                    ? OffsetDateTime.parse(body.get("received_at").asString()).toInstant() : Instant.now();
        } catch (DateTimeException e) {
            throw new IllegalArgumentException("invalid received_at");
        }
    }

    private CollectorService.Identity sender(String key, String accountId, String instance) {
        CollectorService.Identity who = collectors.require(key, accountId, instance);
        if (!who.canSend()) {
            throw new ApiException(403, "SEND_NOT_ALLOWED", "这个采集端没有发送权限");
        }
        return who;
    }

    /** 用一次性绑定码换取凭据。Body: {"code":"..."} */
    @PostMapping("/bind")
    public Map<String, Object> bind(@RequestBody JsonNode body) {
        return collectors.bind(Inputs.text(body, "code", "绑定码", 64));
    }

    /** 采集范围和能力。 */
    @GetMapping("/config")
    public Map<String, Object> config(
            @RequestHeader(value = "X-Ingest-Key", required = false) String ingestKey,
            @RequestParam(value = "account_id", required = false) String accountId) {
        return collectors.config(collectors.require(ingestKey, accountId, null));
    }

    @PostMapping("/heartbeat")
    public Map<String, Object> heartbeat(
            @RequestHeader(value = "X-Ingest-Key", required = false) String ingestKey,
            @RequestBody JsonNode body) {
        return collectors.heartbeat(collectors.require(ingestKey, body.path("account_id").asString(null), null), body);
    }

    /** 采集端无法解析、因而无法确认范围的消息。只登记位置，不上传内容。 */
    @PostMapping("/quarantine")
    public Map<String, Object> quarantine(
            @RequestHeader(value = "X-Ingest-Key", required = false) String ingestKey,
            @RequestBody JsonNode body) {
        CollectorService.Identity who = collectors.require(ingestKey, body.path("account_id").asString(null), null);
        persistence.quarantine(who.accountId(), who.instance(), Inputs.id(body.path("position"), "位置"),
                null, "PARSE_FAILED", "采集端无法解析这条消息，内容没有上传", null);
        return Map.of("recorded", true);
    }

    /** 领取一项附件任务，没有时返回 204。 */
    @PostMapping("/media/claim")
    public ResponseEntity<Map<String, Object>> claimMedia(
            @RequestHeader(value = "X-Ingest-Key", required = false) String ingestKey,
            @RequestBody JsonNode body) {
        CollectorService.Identity who = collectors.require(ingestKey, body.path("account_id").asString(null), null);
        Map<String, Object> job = media.claim(who.accountId(), who.instance(), "collector:" + who.instance(),
                body.path("voice").isBoolean() ? body.path("voice").asBoolean() : null);
        return job == null ? ResponseEntity.noContent().build() : ResponseEntity.ok(job);
    }

    @PostMapping("/media/{id}/content")
    public Map<String, Object> mediaContent(
            @RequestHeader(value = "X-Ingest-Key", required = false) String ingestKey,
            @PathVariable long id,
            @RequestParam("account_id") String accountId,
            @RequestParam("lease_epoch") long epoch,
            @RequestParam("file") MultipartFile file) throws IOException {
        CollectorService.Identity who = collectors.require(ingestKey, accountId, null);
        return Map.of("stored", media.store(id, who.accountId(), epoch, file.getOriginalFilename(),
                file.getContentType(), file.getInputStream()));
    }

    /** Body: {"account_id","lease_epoch","transcript"} 或 {"account_id","lease_epoch","error","permanent"} */
    @PostMapping("/media/{id}/result")
    public Map<String, Object> mediaResult(
            @RequestHeader(value = "X-Ingest-Key", required = false) String ingestKey,
            @PathVariable long id,
            @RequestBody JsonNode body) {
        CollectorService.Identity who = collectors.require(ingestKey, body.path("account_id").asString(null), null);
        long epoch = Inputs.id(body.path("lease_epoch"), "领取编号");
        if (body.has("transcript")) {
            media.transcript(id, who.accountId(), epoch, body.path("transcript").asString(""));
        } else {
            media.fail(id, who.accountId(), epoch, body.path("error").asString("未说明原因"),
                    body.path("permanent").asBoolean(false));
        }
        return Map.of("recorded", true);
    }
}
