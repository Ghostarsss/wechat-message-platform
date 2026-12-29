package com.wxplatform.media;

import com.wxplatform.common.ApiException;
import com.wxplatform.common.Db;
import com.wxplatform.common.Inputs;
import com.wxplatform.config.WercProperties;
import com.wxplatform.message.WxAttachment;
import com.wxplatform.message.WxAttachmentMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.InputStream;
import java.time.LocalDateTime;
import java.util.Map;

/**
 * 跨机模式的附件任务：任务保存在服务器，Windows 采集端领取、下载并上传。
 * 语音先下载音频，再领取一次转写。
 */
@Service
public class MediaJobService {

    private static final int LEASE_MINUTES = 12;

    private final Db db;
    private final WercProperties properties;
    private final WxAttachmentMapper attachments;
    private final VoiceTranscriptionService voices;
    private final AttachmentService storage;

    public MediaJobService(Db db, WercProperties properties, WxAttachmentMapper attachments,
                           VoiceTranscriptionService voices, AttachmentService storage) {
        this.db = db;
        this.properties = properties;
        this.attachments = attachments;
        this.voices = voices;
        this.storage = storage;
    }

    /**
     * 领取一项任务，没有则返回 null。
     *
     * @param voice true 只领语音，false 只领其他附件，null 不限
     */
    // 语音缓存时间短，优先处理；大视频放在最后。
    @Transactional
    public Map<String, Object> claim(String accountId, String instance, String owner, Boolean voice) {
        LocalDateTime now = LocalDateTime.now();
        Map<String, Object> row = db.one("SELECT a.id, a.position, a.media_kind, a.status, a.lease_epoch "
                        + "FROM wx_attachment a JOIN wx_message m ON m.id = a.message_id "
                        + "JOIN wx_group g ON g.account_id = m.account_id AND g.conversation_id = m.conversation_id "
                        + "WHERE a.deleted_at IS NULL AND m.deleted_at IS NULL AND a.account_id = ? "
                        + "AND m.source_instance = ? AND a.position IS NOT NULL "
                        + "AND g.collection_enabled = ? AND (a.lease_until IS NULL OR a.lease_until <= ?) "
                        + "AND ((a.status IN ('PENDING', 'FAILED') AND a.retry_count < ? "
                        + "AND (a.next_retry_at IS NULL OR a.next_retry_at <= ?)) "
                        + "OR (a.status = 'SUCCESS' AND a.transcript_status = 'PENDING' "
                        + "AND (a.next_retry_at IS NULL OR a.next_retry_at <= ?))) "
                        + (voice == null ? "" : voice ? "AND a.media_kind = 'VOICE' " : "AND a.media_kind <> 'VOICE' ")
                        + "ORDER BY CASE a.media_kind WHEN 'VOICE' THEN 0 WHEN 'IMAGE' THEN 1 WHEN 'FILE' THEN 2 "
                        + "ELSE 3 END, a.id DESC LIMIT 1 FOR UPDATE OF a SKIP LOCKED",
                accountId, instance, true, now, properties.getMedia().getMaxRetries(), now, now);
        if (row == null) {
            return null;
        }
        long epoch = Db.number(row, "leaseEpoch") + 1;
        db.update("UPDATE wx_attachment SET lease_owner = ?, lease_until = ?, lease_epoch = ? WHERE id = ?",
                owner, now.plusMinutes(LEASE_MINUTES), epoch, row.get("id"));
        return Db.map("id", row.get("id"), "lease_epoch", epoch, "position", row.get("position"),
                "media_kind", row.get("mediaKind"),
                "action", "SUCCESS".equals(row.get("status")) ? "TRANSCRIBE" : "DOWNLOAD");
    }

    /** 保存上传的文件。领取已过期时返回 false，采集端丢弃即可。 */
    public boolean store(long id, String accountId, long epoch, String name, String contentType, InputStream body) {
        WxAttachment attachment = leased(id, accountId, epoch);
        if (attachment == null) {
            return false;
        }
        storage.receive(attachment, name, contentType, body);
        release(id);
        return true;
    }

    public void fail(long id, String accountId, long epoch, String error, boolean permanent) {
        WxAttachment attachment = leased(id, accountId, epoch);
        if (attachment == null) {
            return;
        }
        if ("SUCCESS".equals(attachment.getStatus())) {
            voices.failed(attachment.getMessageId(), error, permanent);
        } else {
            storage.recordFailure(attachment, Inputs.cut(error, 500), permanent);
        }
        release(id);
    }

    public void transcript(long id, String accountId, long epoch, String text) {
        WxAttachment attachment = leased(id, accountId, epoch);
        if (attachment == null) {
            return;
        }
        voices.done(attachment.getMessageId(), text);
        release(id);
    }

    private WxAttachment leased(long id, String accountId, long epoch) {
        if (!db.exists("SELECT id FROM wx_attachment WHERE id = ? AND account_id = ? AND deleted_at IS NULL", id, accountId)) {
            throw ApiException.notFound("附件不存在");
        }
        return db.exists("SELECT id FROM wx_attachment WHERE id = ? AND deleted_at IS NULL AND lease_epoch = ? "
                + "AND lease_until IS NOT NULL", id, epoch) ? attachments.selectById(id) : null;
    }

    private void release(long id) {
        db.update("UPDATE wx_attachment SET lease_owner = NULL, lease_until = NULL WHERE id = ?", id);
    }
}
