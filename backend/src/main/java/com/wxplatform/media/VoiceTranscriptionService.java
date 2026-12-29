package com.wxplatform.media;

import com.wxplatform.collector.WercClient;
import com.wxplatform.common.Db;
import com.wxplatform.common.Inputs;
import com.wxplatform.config.WercProperties;
import com.wxplatform.message.WxMessageMapper;
import com.wxplatform.retrieval.SearchQueue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 语音转写状态，以及直连模式下调用 WeRC 本机离线识别。
 * 转写只是补充，失败不影响已保存的消息和音频。
 */
@Service
public class VoiceTranscriptionService {
    private static final Logger log = LoggerFactory.getLogger(VoiceTranscriptionService.class);
    private static final int MAX_ATTEMPTS = 3;

    private final WercClient wercClient;
    private final WercProperties properties;
    private final WxMessageMapper messageMapper;
    private final Db db;
    private final SearchQueue search;
    private final Set<Long> queued = ConcurrentHashMap.newKeySet();
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "voice-transcription");
        t.setDaemon(true);
        return t;
    });

    public VoiceTranscriptionService(WercClient wercClient, WercProperties properties,
                                     WxMessageMapper messageMapper, Db db, SearchQueue search) {
        this.wercClient = wercClient;
        this.properties = properties;
        this.messageMapper = messageMapper;
        this.db = db;
        this.search = search;
    }

    public void transcribeAsync(long messageId, long position) {
        if (!properties.isEnabled() || !properties.isConfigured()
                || !properties.getMedia().isDownloadEnabled() || !queued.add(messageId)) return;
        executor.submit(() -> {
            try {
                done(messageId, wercClient.transcribeReceivedVoice(position).block());
            } catch (RuntimeException e) {
                log.warn("voice transcription failed position={}: {}", position, e.getMessage());
                failed(messageId, e.getMessage(), e instanceof AsrUnavailableException);
            } finally {
                queued.remove(messageId);
            }
        });
    }

    /** 直连模式：继续处理重启前没有完成或需要重试的转写。 */
    @Scheduled(initialDelayString = "${app.worker-initial-delay-ms:5000}", fixedDelay = 60_000)
    public void retryPending() {
        if (!properties.isEnabled() || !properties.isConfigured()) {
            return;
        }
        for (Map<String, Object> row : db.rows("SELECT a.message_id, a.position FROM wx_attachment a "
                        + "JOIN wx_message m ON m.id = a.message_id WHERE a.deleted_at IS NULL AND m.deleted_at IS NULL "
                        + "AND a.transcript_status = 'PENDING' "
                        + "AND a.status = 'SUCCESS' AND a.position IS NOT NULL AND a.account_id = ? "
                        + "AND m.source_instance = ? AND (a.next_retry_at IS NULL OR a.next_retry_at <= ?) "
                        + "ORDER BY a.id DESC LIMIT 20",
                properties.getAccountId(), properties.getSourceInstance(), LocalDateTime.now())) {
            transcribeAsync(Db.number(row, "messageId"), Db.number(row, "position"));
        }
    }

    public void done(long messageId, String text) {
        if (text == null || text.isBlank()) {
            failed(messageId, "没有识别出文字", false);
            return;
        }
        messageMapper.updateVoiceTranscript(messageId, text);
        search.message(messageId);
        db.update("UPDATE wx_attachment SET transcript_status = 'DONE', transcript_error = NULL, "
                + "next_retry_at = NULL WHERE message_id = ? AND media_kind = 'VOICE' AND deleted_at IS NULL", messageId);
    }

    /** @param unavailable 桌面端没有可用的识别模型，重试没有意义 */
    public void failed(long messageId, String error, boolean unavailable) {
        // MySQL 按顺序赋值，后面的 CASE 使用加 1 之后的次数。
        db.update("UPDATE wx_attachment SET transcript_attempts = transcript_attempts + 1, "
                        + "transcript_status = CASE WHEN ? THEN 'UNAVAILABLE' WHEN transcript_attempts >= ? "
                        + "THEN 'FAILED' ELSE 'PENDING' END, transcript_error = ?, next_retry_at = ? "
                        + "WHERE message_id = ? AND media_kind = 'VOICE' AND deleted_at IS NULL",
                unavailable, MAX_ATTEMPTS, Inputs.cut(error, 500), LocalDateTime.now().plusMinutes(1), messageId);
    }

    /** 管理员要求重新转写。 */
    void restart(long messageId, Long position) {
        db.update("UPDATE wx_attachment SET transcript_status = 'PENDING', transcript_attempts = 0, "
                + "transcript_error = NULL, next_retry_at = NULL WHERE message_id = ? AND media_kind = 'VOICE' "
                + "AND deleted_at IS NULL",
                messageId);
        if (position != null) {
            transcribeAsync(messageId, position);
        }
    }

    /** WeRC 没有安装离线识别模型。 */
    public static class AsrUnavailableException extends IllegalStateException {
        public AsrUnavailableException(String message) {
            super(message);
        }
    }
}
