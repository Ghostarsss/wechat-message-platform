package com.wxplatform.api;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.wxplatform.collector.WercCollector;
import com.wxplatform.media.AttachmentService;
import com.wxplatform.message.MessageTime;
import com.wxplatform.message.WxAttachment;
import com.wxplatform.message.WxAttachmentMapper;
import com.wxplatform.message.WxMessage;
import com.wxplatform.message.WxMessageMapper;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/** Read-only query APIs + attachment download + collector status. */
@RestController
@RequestMapping("/api")
@Validated
public class MessageQueryController {

    private final WxMessageMapper messageMapper;
    private final WxAttachmentMapper attachmentMapper;
    private final AttachmentService attachmentService;
    private final WercCollector collector;

    public MessageQueryController(WxMessageMapper messageMapper,
                                  WxAttachmentMapper attachmentMapper,
                                  AttachmentService attachmentService,
                                  WercCollector collector) {
        this.messageMapper = messageMapper;
        this.attachmentMapper = attachmentMapper;
        this.attachmentService = attachmentService;
        this.collector = collector;
    }

    @GetMapping("/health")
    public Map<String, Object> health() {
        return Map.of("status", "UP");
    }

    @GetMapping("/collector/status")
    public WercCollector.Status collectorStatus() {
        return collector.status();
    }

    @GetMapping("/conversations")
    public List<Map<String, Object>> conversations() {
        return messageMapper.selectConversations();
    }

    public record MessagePage(long total, long page, long size, List<WxMessage> records) {
    }

    /**
     * Paged message query. Filters: conversationId, senderId, messageType,
     * keyword (content_text LIKE), projectId (classified messages),
     * from/to（服务器业务时区）按发言时间筛选。
     * List rows omit raw_json to keep responses small; use detail for raw.
     */
    @GetMapping("/messages")
    public MessagePage messages(
            @RequestParam(defaultValue = "1") @Min(1) long page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(200) long size,
            @RequestParam(required = false) String conversationId,
            @RequestParam(required = false) String senderId,
            @RequestParam(required = false) Integer messageType,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) Long projectId,
            @RequestParam(required = false)
            @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime from,
            @RequestParam(required = false)
            @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime to) {
        LambdaQueryWrapper<WxMessage> query = new LambdaQueryWrapper<>();
        query.isNull(WxMessage::getDeletedAt);
        query.select(WxMessage::getId, WxMessage::getAccountId, WxMessage::getPosition,
                        WxMessage::getNativeMessageId, WxMessage::getConversationId,
                        WxMessage::getSenderId, WxMessage::getSenderSource,
                        WxMessage::getMessageType, WxMessage::getAppSubtype,
                        WxMessage::getContentText, WxMessage::getMessageTime,
                        WxMessage::getProcessingStatus, WxMessage::getCreatedAt,
                        WxMessage::getEventKind, WxMessage::getReplyReason,
                        WxMessage::getOccurredAtUtc, WxMessage::getTimeQuality)
                .eq(notBlank(conversationId), WxMessage::getConversationId, conversationId)
                .eq(notBlank(senderId), WxMessage::getSenderId, senderId)
                .eq(messageType != null, WxMessage::getMessageType, messageType)
                .like(notBlank(keyword), WxMessage::getContentText, keyword)
                .apply(projectId != null, "EXISTS (SELECT 1 FROM wx_message_project mp "
                        + "WHERE mp.message_id = wx_message.id AND mp.project_id = {0} "
                        + "AND mp.deleted_at IS NULL)", projectId)
                .ge(from != null, WxMessage::getOccurredAtUtc, MessageTime.toUtc(from))
                .le(to != null, WxMessage::getOccurredAtUtc, MessageTime.toUtc(to))
                .orderByDesc(WxMessage::getOccurredAtUtc)
                .orderByDesc(WxMessage::getId);
        Page<WxMessage> result = messageMapper.selectPage(new Page<>(page, size), query);
        return new MessagePage(result.getTotal(), result.getCurrent(),
                result.getSize(), result.getRecords());
    }

    @GetMapping("/messages/{id}")
    public ResponseEntity<WxMessage> messageDetail(@PathVariable Long id) {
        WxMessage message = messageMapper.selectById(id);
        return message == null ? ResponseEntity.notFound().build()
                : ResponseEntity.ok(message);
    }

    @GetMapping("/messages/{id}/attachments")
    public List<WxAttachment> messageAttachments(@PathVariable Long id) {
        return attachmentService.listByMessageId(id);
    }

    @PostMapping("/attachments/{id}/retry")
    public ResponseEntity<Map<String, Object>> retryAttachment(@PathVariable Long id) {
        attachmentService.requestRetry(id);
        return ResponseEntity.accepted().body(Map.of("accepted", true, "attachmentId", id));
    }

    @GetMapping("/attachments/{id}/download")
    public ResponseEntity<Resource> downloadAttachment(
            @PathVariable Long id,
            @RequestParam(defaultValue = "false") boolean inline) {
        WxAttachment attachment = attachmentMapper.selectById(id);
        if (attachment == null || messageMapper.selectById(attachment.getMessageId()) == null
                || !"SUCCESS".equals(attachment.getStatus())
                || attachment.getStoragePath() == null) {
            return ResponseEntity.notFound().build();
        }
        Path file = attachmentService.resolveStoredPath(attachment.getStoragePath());
        if (file == null || !Files.isRegularFile(file)) {
            return ResponseEntity.notFound().build();
        }
        String fileName = attachment.getOriginalName() == null
                ? file.getFileName().toString() : attachment.getOriginalName();
        String encoded = URLEncoder.encode(fileName, StandardCharsets.UTF_8)
                .replace("+", "%20");
        MediaType mediaType = MediaType.APPLICATION_OCTET_STREAM;
        if (attachment.getContentType() != null) {
            try {
                mediaType = MediaType.parseMediaType(attachment.getContentType());
            } catch (IllegalArgumentException ignored) {
                // Bad upstream MIME metadata must not make a valid file undownloadable.
            }
        }
        return ResponseEntity.ok()
                .contentType(mediaType)
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        (inline ? "inline" : "attachment") + "; filename*=UTF-8''" + encoded)
                .header("X-Content-Type-Options", "nosniff")
                .body(new FileSystemResource(file));
    }

    private boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }
}
