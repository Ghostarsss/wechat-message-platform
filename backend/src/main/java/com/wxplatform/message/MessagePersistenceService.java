package com.wxplatform.message;

import com.wxplatform.ai.AiReplyQueue;
import com.wxplatform.common.ApiException;
import com.wxplatform.common.Db;
import com.wxplatform.common.Inputs;
import com.wxplatform.config.AppProperties;
import com.wxplatform.group.GroupService;
import com.wxplatform.retrieval.SearchQueue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.Objects;

/**
 * The reliability core: message insert + attachment metadata + cursor advance
 * happen in ONE database transaction.
 *
 * <ul>
 *   <li>Insert succeeds, cursor update fails -&gt; whole transaction rolls
 *       back, the message is redelivered after reconnect and stored then.</li>
 *   <li>Message already stored (redelivery) -&gt; no duplicate row, cursor
 *       still advances past it.</li>
 *   <li>Redelivery with a confirmed sender -&gt; completes the stored row, but
 *       only when it is the same message. A different message at the same
 *       position is quarantined and never overwrites the stored one.</li>
 *   <li>DB write fails -&gt; exception propagates, cursor does not move, the
 *       SSE client reconnects from the persisted cursor.</li>
 * </ul>
 */
@Service
public class MessagePersistenceService {

    private static final Logger log = LoggerFactory.getLogger(MessagePersistenceService.class);

    public static final String DEFAULT_INSTANCE = "default";
    /** 短时间内隔离过多，说明是整体故障而不是个别坏消息，应停下来等人处理。 */
    private static final int QUARANTINE_LIMIT = 20;
    private static final int QUARANTINE_WINDOW_MINUTES = 10;
    /** 作者确认晚到时，仍可补发回复的最长时间。 */
    private static final int AUTHOR_WAIT_MINUTES = 10;

    private final WxMessageMapper messageMapper;
    private final WxCursorMapper cursorMapper;
    private final WxAttachmentMapper attachmentMapper;
    private final GroupService groupService;
    private final AiReplyQueue replyQueue;
    private final Db db;
    private final AppProperties properties;
    private final SearchQueue search;

    public MessagePersistenceService(WxMessageMapper messageMapper,
                                     WxCursorMapper cursorMapper,
                                     WxAttachmentMapper attachmentMapper,
                                     GroupService groupService,
                                     AiReplyQueue replyQueue,
                                     Db db,
                                     AppProperties properties,
                                     SearchQueue search) {
        this.messageMapper = messageMapper;
        this.cursorMapper = cursorMapper;
        this.attachmentMapper = attachmentMapper;
        this.groupService = groupService;
        this.replyQueue = replyQueue;
        this.db = db;
        this.properties = properties;
        this.search = search;
    }

    public enum Outcome {
        STORED, RESTORED, DUPLICATE, SKIPPED, QUARANTINED
    }

    /** messageId is null when the message was skipped or quarantined. */
    public record SaveResult(Outcome outcome, String reason, Long messageId, Long attachmentId) {

        public boolean inserted() {
            return outcome == Outcome.STORED;
        }
    }

    /** 默认实例、以服务器当前时间判断是否实时。 */
    @Transactional(rollbackFor = Exception.class)
    public SaveResult save(ParsedMessage parsed) {
        return save(parsed, DEFAULT_INSTANCE, kindOf(parsed, Instant.now()));
    }

    /**
     * 发言时间与采集端收到的时间足够接近才算实时。首次接入从头回放、断线后补收的
     * 消息因此都只存档。时间没有时区时无法证明是实时，也按补收处理。
     *
     * @param receivedAt 采集端时钟的当前时间，与 WeRC 在同一台电脑，不受服务器时钟偏差影响
     */
    public EventKind kindOf(ParsedMessage parsed, Instant receivedAt) {
        if (!"ORIGINAL".equals(parsed.occurred().quality())) {
            return EventKind.CATCH_UP;
        }
        long age = Duration.between(parsed.occurred().instant(), receivedAt).toSeconds();
        return age >= -60 && age <= properties.getLiveWindowSeconds() ? EventKind.LIVE : EventKind.CATCH_UP;
    }

    @Transactional(rollbackFor = Exception.class)
    public SaveResult save(ParsedMessage parsed, String instance, EventKind kind) {
        if ("EMPTY_APP_OBSERVATION".equals(parsed.processingStatus())) {
            cursorMapper.advance(parsed.accountId(), instance, parsed.position());
            return new SaveResult(Outcome.SKIPPED, "EMPTY_APP_OBSERVATION", null, null);
        }
        WxMessage existing = messageMapper.selectBySource(parsed.accountId(), instance, parsed.position());
        if (existing == null) {
            String refused = groupService.refusal(parsed);
            if (refused != null) {
                cursorMapper.advance(parsed.accountId(), instance, parsed.position());
                return new SaveResult(Outcome.SKIPPED, refused, null, null);
            }
            try {
                return insert(parsed, instance, kind);
            } catch (DuplicateKeyException race) {
                // Another writer (e.g. collector push racing the SSE client)
                // stored it first. Treat as redelivery, do not fail.
                existing = messageMapper.selectLatestBySource(
                        parsed.accountId(), instance, parsed.position());
                if (existing == null) {
                    throw race;
                }
            }
        }
        if (existing.getDeletedAt() != null) {
            // 已软删除的消息重投递只推进游标：不恢复、不补作者、不触发回复，也不隔离保存原文。
            cursorMapper.advance(parsed.accountId(), instance, parsed.position());
            return new SaveResult(Outcome.DUPLICATE, null, existing.getId(), null);
        }
        String difference = difference(existing, parsed);
        if (difference != null) {
            return quarantine(parsed.accountId(), instance, parsed.position(), parsed.conversationId(),
                    "POSITION_CONFLICT", "已保存消息 #" + existing.getId() + "，不同的字段：" + difference,
                    parsed.rawJson());
        }
        if (parsed.senderId() != null && AiReplyQueue.VERIFIED.equals(parsed.senderSource())) {
            messageMapper.updateAuthor(existing.getId(), parsed.senderId(),
                    parsed.senderSource(), parsed.rawJson());
            completeReply(existing, parsed);
        }
        cursorMapper.advance(parsed.accountId(), instance, parsed.position());
        return new SaveResult(Outcome.DUPLICATE, null, existing.getId(), null);
    }

    /** 补读入库的来源实例名。批 position 不是消息 position，行内 position 保持 NULL。 */
    public static final String RECOVERED_INSTANCE = "recovered";

    /**
     * 保存一条自动补读的历史消息：只存档和检索（HISTORY + NOT_LIVE），
     * 不触发回复、提醒或订阅，附件只有元数据、不进下载队列。
     *
     * <p>去重顺序：补读稳定 id → 原生编号（与实时/导入的同一条合并，并把
     * recovered_id 补到已有行上）。主动补读可原位恢复软删除行；
     * id 相同但 content_digest 不同（本机改过）也不覆盖已保存的原文。
     * 调用方负责先按已注册群过滤（私聊和未注册群不进这里）。
     */
    @Transactional(rollbackFor = Exception.class)
    public SaveResult saveRecovered(String accountId, RecoveredMessage row) {
        Map<String, Object> byRecovered = db.one(
                "SELECT id, conversation_id, recovered_digest, deleted_at FROM wx_message "
                        + "WHERE account_id = ? AND recovered_id = ? FOR UPDATE",
                accountId, row.recoveredId());
        if (byRecovered != null && (byRecovered.get("deletedAt") == null
                || !row.conversationId().equals(byRecovered.get("conversationId")))) {
            boolean changed = !row.contentDigest().equals(byRecovered.get("recoveredDigest"));
            return new SaveResult(Outcome.DUPLICATE, changed ? "DIGEST_CHANGED" : null,
                    Db.number(byRecovered, "id"), null);
        }
        if (row.nativeKey() != null) {
            Map<String, Object> existing = db.one(
                    "SELECT id, deleted_at FROM wx_message WHERE account_id = ? "
                            + "AND conversation_id = ? AND native_key = ? AND message_type = ? "
                            + "ORDER BY deleted_at IS NULL DESC, id LIMIT 1 FOR UPDATE",
                    accountId, row.conversationId(), row.nativeKey(), row.messageType());
            if (existing != null) {
                long messageId = Db.number(existing, "id");
                // JSONL 可能已重新导入同一条消息，优先保留可见行，避免恢复出第二份。
                if (existing.get("deletedAt") != null) {
                    return restoreRecovered(byRecovered != null ? byRecovered : existing, row);
                }
                if (byRecovered == null) {
                    // 把补读身份补到已有行，下次重复返回直接按 id 合并；
                    // 发言人缺失时一并补齐（来自本机消息库，可信）。
                    try {
                        // MySQL 按从左到右求值赋值：先判旧 sender_id，再补 sender_id。
                        db.update("UPDATE wx_message SET recovered_id = ?, recovered_digest = ?, "
                                        + "sender_source = CASE WHEN sender_id IS NULL THEN ? "
                                        + "ELSE sender_source END, "
                                        + "sender_id = COALESCE(sender_id, ?) "
                                        + "WHERE id = ? AND recovered_id IS NULL AND deleted_at IS NULL",
                                row.recoveredId(), row.contentDigest(), row.senderSource(),
                                row.senderId(), messageId);
                    } catch (DuplicateKeyException race) {
                        // 另一行已登记同一 recovered_id，仍是重复，不新建。
                    }
                }
                return new SaveResult(Outcome.DUPLICATE, null, messageId, null);
            }
        }
        if (byRecovered != null) {
            return restoreRecovered(byRecovered, row);
        }
        WxMessage entity = new WxMessage();
        entity.setAccountId(accountId);
        entity.setSourceInstance(RECOVERED_INSTANCE);
        entity.setPosition(null);
        entity.setNativeMessageId(row.nativeMessageId());
        entity.setNativeKey(row.nativeKey());
        entity.setConversationId(row.conversationId());
        entity.setSenderId(row.senderId());
        entity.setSenderSource(row.senderSource());
        entity.setMessageType(row.messageType());
        entity.setAppSubtype(row.appSubtype());
        entity.setContentText(row.contentText());
        entity.setRawJson(row.rawJson());
        entity.setMessageTime(MessageTime.toLocal(row.occurred().utc()));
        entity.setOccurredAtUtc(row.occurred().utc());
        entity.setTimeQuality(row.occurred().quality());
        entity.setEventKind(EventKind.HISTORY.name());
        entity.setReplyReason(AiReplyQueue.Reason.NOT_LIVE.name());
        entity.setProcessingStatus(row.original() ? "STORED" : "CHANGED_LOCALLY");
        entity.setRecoveredId(row.recoveredId());
        entity.setRecoveredDigest(row.contentDigest());
        entity.setCreatedAt(LocalDateTime.now());
        try {
            messageMapper.insert(entity);
        } catch (DuplicateKeyException race) {
            // 并发重复返回同一行：唯一键挡住，按重复处理。
            return new SaveResult(Outcome.DUPLICATE, null, null, null);
        }
        Long attachmentId = null;
        if (row.attachment() != null) {
            WxAttachment attachment = new WxAttachment();
            attachment.setMessageId(entity.getId());
            attachment.setAccountId(accountId);
            attachment.setPosition(null);
            attachment.setMediaKind(row.attachment().mediaKind());
            attachment.setOriginalName(row.attachment().originalName());
            attachment.setExtension(row.attachment().extension());
            attachment.setSizeBytes(row.attachment().sizeBytes());
            // 只有元数据、没有本体可下载，不能进 PENDING 下载队列。
            attachment.setStatus("UNSUPPORTED");
            attachment.setRetryCount(0);
            attachment.setLastError("历史补读只有文件元数据，没有原文件");
            attachment.setCreatedAt(LocalDateTime.now());
            attachment.setUpdatedAt(LocalDateTime.now());
            attachmentMapper.insert(attachment);
            attachmentId = attachment.getId();
        }
        if (entity.getContentText() != null) {
            search.message(entity.getId());
        }
        log.debug("stored recovered message account={} type={} conversation={}",
                accountId, row.messageType(), row.conversationId());
        return new SaveResult(Outcome.STORED, null, entity.getId(), attachmentId);
    }

    /** 仅用于主动补读，调用方已锁定消息。只恢复同批清空的资料，不重启回复和投递任务。 */
    private SaveResult restoreRecovered(Map<String, Object> existing, RecoveredMessage row) {
        long id = Db.number(existing, "id");
        Object deletedAt = existing.get("deletedAt");
        db.update("UPDATE wx_message SET deleted_at = NULL, event_kind = 'HISTORY', reply_reason = 'NOT_LIVE', "
                        + "recovered_digest = IF(recovered_id IS NULL, ?, recovered_digest), "
                        + "recovered_id = COALESCE(recovered_id, ?) WHERE id = ?",
                row.contentDigest(), row.recoveredId(), id);
        for (String table : java.util.List.of("wx_attachment", "wx_message_project")) {
            db.update("UPDATE " + table + " SET deleted_at = NULL WHERE message_id = ? AND deleted_at = ?",
                    id, deletedAt);
        }
        for (Map<String, Object> version : db.rows("SELECT id FROM kb_version "
                + "WHERE message_id = ? AND deleted_at = ? FOR UPDATE", id, deletedAt)) {
            long versionId = Db.number(version, "id");
            db.update("UPDATE kb_version SET deleted_at = NULL WHERE id = ?", versionId);
            search.version(versionId);
        }
        search.message(id);
        return new SaveResult(Outcome.RESTORED, null, id, null);
    }

    private SaveResult insert(ParsedMessage parsed, String instance, EventKind kind) {
        WxMessage entity = new WxMessage();
        entity.setAccountId(parsed.accountId());
        entity.setSourceInstance(instance);
        entity.setPosition(parsed.position());
        entity.setNativeMessageId(parsed.nativeMessageId());
        entity.setNativeKey(NativeId.key(parsed.nativeMessageId()));
        entity.setConversationId(parsed.conversationId());
        entity.setSenderId(parsed.senderId());
        entity.setSenderSource(parsed.senderSource());
        entity.setMessageType(parsed.messageType());
        entity.setAppSubtype(parsed.appSubtype());
        entity.setContentText(parsed.contentText());
        entity.setRawJson(parsed.rawJson());
        entity.setMessageTime(parsed.messageTime());
        entity.setOccurredAtUtc(parsed.occurred().utc());
        entity.setTimeQuality(parsed.occurred().quality());
        entity.setEventKind(kind.name());
        entity.setProcessingStatus(parsed.processingStatus());
        entity.setCreatedAt(LocalDateTime.now());
        // 已由历史导入保存过的同一条消息，补上实时来源，不再新增一行。
        Map<String, Object> imported = entity.getNativeKey() == null ? null
                : db.one("SELECT id, deleted_at FROM wx_message WHERE account_id = ? AND conversation_id = ? AND native_key = ? "
                        + "AND event_kind = 'HISTORY' AND position IS NULL AND message_type = ? ORDER BY id LIMIT 1 "
                        + "FOR UPDATE",
                parsed.accountId(), parsed.conversationId(), entity.getNativeKey(), parsed.messageType());
        if (imported != null && imported.get("deletedAt") != null) {
            // 实时重投递命中已软删除的历史导入行：不新建、不恢复，只推进游标。
            cursorMapper.advance(parsed.accountId(), instance, parsed.position());
            return new SaveResult(Outcome.DUPLICATE, null, Db.number(imported, "id"), null);
        }
        if (imported == null) {
            messageMapper.insert(entity);
        } else {
            entity.setId(Db.number(imported, "id"));
            messageMapper.updateById(entity);
        }

        Long attachmentId = null;
        if (parsed.attachment() != null) {
            WxAttachment attachment = new WxAttachment();
            attachment.setMessageId(entity.getId());
            attachment.setAccountId(parsed.accountId());
            attachment.setPosition(parsed.position());
            attachment.setMediaKind(parsed.attachment().mediaKind());
            attachment.setOriginalName(parsed.attachment().originalName());
            attachment.setExtension(parsed.attachment().extension());
            attachment.setSizeBytes(parsed.attachment().sizeBytes());
            attachment.setStatus("PENDING");
            attachment.setRetryCount(0);
            attachment.setCreatedAt(LocalDateTime.now());
            attachment.setUpdatedAt(LocalDateTime.now());
            attachmentMapper.insert(attachment);
            attachmentId = attachment.getId();
        }
        if (entity.getContentText() != null) {
            search.message(entity.getId());
        }
        messageMapper.updateReplyReason(entity.getId(),
                replyQueue.enqueue(parsed, entity.getId(), kind).name());
        cursorMapper.advance(parsed.accountId(), instance, parsed.position());
        // Never log message bodies or tokens; ids/positions only.
        log.debug("stored message account={} position={} type={} conversation={} kind={}",
                parsed.accountId(), parsed.position(), parsed.messageType(), parsed.conversationId(), kind);
        return new SaveResult(Outcome.STORED, null, entity.getId(), attachmentId);
    }

    /** 只有首次收到时就在等待作者确认的实时消息，才能在确认后补上回复。 */
    private void completeReply(WxMessage existing, ParsedMessage parsed) {
        if (!EventKind.LIVE.name().equals(existing.getEventKind())
                || !AiReplyQueue.Reason.WAITING_AUTHOR.name().equals(existing.getReplyReason())) {
            return;
        }
        AiReplyQueue.Reason reason = existing.getCreatedAt()
                .isBefore(LocalDateTime.now().minusMinutes(AUTHOR_WAIT_MINUTES))
                ? AiReplyQueue.Reason.EXPIRED
                : replyQueue.enqueue(parsed, existing.getId(), EventKind.LIVE);
        messageMapper.updateReplyReason(existing.getId(), reason.name());
    }

    /** 两边都有值且不同才算冲突，缺失的字段可能稍后补齐。 */
    private static String difference(WxMessage stored, ParsedMessage incoming) {
        if (differs(stored.getConversationId(), incoming.conversationId())) {
            return "会话";
        }
        if (differs(stored.getNativeMessageId(), incoming.nativeMessageId())) {
            return "原生消息 ID";
        }
        return Objects.equals(stored.getMessageType(), incoming.messageType()) ? null : "消息类型";
    }

    private static boolean differs(String a, String b) {
        return a != null && b != null && !a.equals(b);
    }

    /**
     * 隔离一条消息并继续处理后面的消息。只有确认属于已登记且采集中的群才保存原始事件。
     * 短时间内隔离过多时抛出异常，位置不推进，由采集端等待重试。
     */
    @Transactional(rollbackFor = Exception.class)
    public SaveResult quarantine(String accountId, String instance, long position, String conversationId,
                                 String reason, String detail, String rawJson) {
        boolean allowed = groupService.isCollecting(accountId, conversationId);
        LocalDateTime now = LocalDateTime.now();
        int added = db.update("INSERT IGNORE INTO wx_quarantine (account_id, source_instance, position, "
                        + "conversation_id, reason, detail, event_json, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                accountId, instance, position, allowed ? conversationId : null, reason,
                Inputs.cut(detail, 500), allowed ? rawJson : null, now);
        long recent = Db.number(db.one("SELECT COUNT(*) AS total FROM wx_quarantine WHERE account_id = ? "
                + "AND source_instance = ? AND status = 'OPEN' AND deleted_at IS NULL AND created_at >= ?",
                accountId, instance, now.minusMinutes(QUARANTINE_WINDOW_MINUTES)), "total");
        if (recent > QUARANTINE_LIMIT) {
            throw new ApiException(503, "QUARANTINE_LIMIT", "短时间内隔离的消息过多，已暂停接收。"
                    + "请在“采集状态”查看原因；如果重装过桌面端，请为采集端设置新的实例名");
        }
        cursorMapper.advance(accountId, instance, position);
        if (added > 0) {
            log.warn("message quarantined account={} position={} reason={}", accountId, position, reason);
        }
        return new SaveResult(Outcome.QUARANTINED, reason, null, null);
    }

    /** Persisted cursor for an account, or {@code fallback} on first run. */
    public long currentCursor(String accountId, long fallback) {
        return currentCursor(accountId, DEFAULT_INSTANCE, fallback);
    }

    public long currentCursor(String accountId, String instance, long fallback) {
        Long position = cursorMapper.find(accountId, instance);
        return position == null ? fallback : position;
    }
}
