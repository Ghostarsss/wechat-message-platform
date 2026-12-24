package com.wxplatform.message;

import com.wxplatform.ai.AiReplyQueue;
import com.wxplatform.group.GroupService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

/**
 * The reliability core: message insert + attachment metadata + cursor advance
 * happen in ONE database transaction.
 *
 * <ul>
 *   <li>Insert succeeds, cursor update fails -&gt; whole transaction rolls
 *       back, the message is redelivered after reconnect and stored then.</li>
 *   <li>Message already stored (redelivery) -&gt; no duplicate row (unique key
 *       account_id+position), cursor still advances past it.</li>
 *   <li>Redelivery with a confirmed sender -&gt; completes the stored row.</li>
 *   <li>DB write fails -&gt; exception propagates, cursor does not move, the
 *       SSE client reconnects from the persisted cursor.</li>
 * </ul>
 */
@Service
public class MessagePersistenceService {

    private static final Logger log = LoggerFactory.getLogger(MessagePersistenceService.class);

    private final WxMessageMapper messageMapper;
    private final WxCursorMapper cursorMapper;
    private final WxAttachmentMapper attachmentMapper;
    private final GroupService groupService;
    private final AiReplyQueue replyQueue;

    public MessagePersistenceService(WxMessageMapper messageMapper,
                                     WxCursorMapper cursorMapper,
                                     WxAttachmentMapper attachmentMapper,
                                     GroupService groupService,
                                     AiReplyQueue replyQueue) {
        this.messageMapper = messageMapper;
        this.cursorMapper = cursorMapper;
        this.attachmentMapper = attachmentMapper;
        this.groupService = groupService;
        this.replyQueue = replyQueue;
    }

    /** messageId is null when the group is paused or the message was purged. */
    public record SaveResult(boolean inserted, Long messageId, Long attachmentId) {
    }

    @Transactional(rollbackFor = Exception.class)
    public SaveResult save(ParsedMessage parsed) {
        Long existingId = messageMapper.selectIdByAccountAndPosition(
                parsed.accountId(), parsed.position());
        boolean inserted = false;
        Long messageId = existingId;
        Long attachmentId = null;

        if (existingId == null && !groupService.accepts(
                parsed.accountId(), parsed.conversationId(), parsed.position())) {
            advanceCursor(parsed.accountId(), parsed.position());
            return new SaveResult(false, null, null);
        }

        if (existingId == null) {
            WxMessage entity = new WxMessage();
            entity.setAccountId(parsed.accountId());
            entity.setPosition(parsed.position());
            entity.setNativeMessageId(parsed.nativeMessageId());
            entity.setConversationId(parsed.conversationId());
            entity.setSenderId(parsed.senderId());
            entity.setSenderSource(parsed.senderSource());
            entity.setMessageType(parsed.messageType());
            entity.setAppSubtype(parsed.appSubtype());
            entity.setContentText(parsed.contentText());
            entity.setRawJson(parsed.rawJson());
            entity.setMessageTime(parsed.messageTime());
            entity.setProcessingStatus(parsed.processingStatus());
            entity.setCreatedAt(LocalDateTime.now());
            try {
                messageMapper.insert(entity);
                inserted = true;
                messageId = entity.getId();
            } catch (DuplicateKeyException race) {
                // Another writer (e.g. collector push racing the SSE client)
                // stored it first. Treat as redelivery, do not fail.
                messageId = messageMapper.selectIdByAccountAndPosition(
                        parsed.accountId(), parsed.position());
                if (messageId == null) {
                    throw race;
                }
            }

            if (inserted && parsed.attachment() != null) {
                WxAttachment attachment = new WxAttachment();
                attachment.setMessageId(messageId);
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
        } else if (parsed.senderId() != null
                && AiReplyQueue.VERIFIED.equals(parsed.senderSource())) {
            messageMapper.updateAuthor(existingId, parsed.senderId(),
                    parsed.senderSource(), parsed.rawJson());
        }
        replyQueue.enqueue(parsed, messageId);

        advanceCursor(parsed.accountId(), parsed.position());

        if (inserted) {
            // Never log message bodies or tokens; ids/positions only.
            log.debug("stored message account={} position={} type={} conversation={}",
                    parsed.accountId(), parsed.position(),
                    parsed.messageType(), parsed.conversationId());
        }
        return new SaveResult(inserted, messageId, attachmentId);
    }

    private void advanceCursor(String accountId, long position) {
        int updated = cursorMapper.advance(accountId, position);
        if (updated == 0) {
            WxCursor existing = cursorMapper.selectById(accountId);
            if (existing == null) {
                WxCursor cursor = new WxCursor();
                cursor.setAccountId(accountId);
                cursor.setLastPosition(position);
                cursor.setUpdatedAt(LocalDateTime.now());
                try {
                    cursorMapper.insert(cursor);
                } catch (DuplicateKeyException race) {
                    cursorMapper.advance(accountId, position);
                }
            }
            // else: cursor already >= position, nothing to do (monotonic).
        }
    }

    /** Persisted cursor for an account, or {@code fallback} on first run. */
    public long currentCursor(String accountId, long fallback) {
        WxCursor cursor = cursorMapper.selectById(accountId);
        if (cursor == null || cursor.getLastPosition() == null) {
            return fallback;
        }
        return cursor.getLastPosition();
    }
}
