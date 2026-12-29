package com.wxplatform.media;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.wxplatform.collector.WercApiException;
import com.wxplatform.collector.WercClient;
import com.wxplatform.config.AppProperties;
import com.wxplatform.config.WercProperties;
import com.wxplatform.message.WxAttachment;
import com.wxplatform.message.WxAttachmentMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Downloads attachment bodies from WeRC (POST prepare + GET read) into local
 * disk and keeps metadata in MySQL. A failed download NEVER deletes the
 * message; the attachment row stays FAILED/PENDING and is retried with
 * backoff. WeRC media caches expire after 24h, so the first attempt happens
 * immediately after the message is stored.
 */
@Service
public class AttachmentService {

    private static final Logger log = LoggerFactory.getLogger(AttachmentService.class);

    private static final int FAST_VOICE_RETRIES = 5;

    private final WercClient wercClient;
    private final WercProperties wercProperties;
    private final AppProperties appProperties;
    private final WxAttachmentMapper attachmentMapper;
    private final VoiceTranscriptionService voiceTranscriptionService;
    private final ScheduledExecutorService downloadExecutor;
    private final AtomicBoolean retryScanRunning = new AtomicBoolean(false);

    public AttachmentService(WercClient wercClient,
                             WercProperties wercProperties,
                             AppProperties appProperties,
                             WxAttachmentMapper attachmentMapper,
                             VoiceTranscriptionService voiceTranscriptionService) {
        this.wercClient = wercClient;
        this.wercProperties = wercProperties;
        this.appProperties = appProperties;
        this.attachmentMapper = attachmentMapper;
        this.voiceTranscriptionService = voiceTranscriptionService;
        // WeRC allows one media download at a time per profile (HTTP 429
        // otherwise), so downloads are serialized on a single thread.
        this.downloadExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "attachment-download");
            t.setDaemon(true);
            return t;
        });
    }

    public Path storageRoot() {
        return Path.of(appProperties.getStorageDir()).toAbsolutePath().normalize();
    }

    /** Fire-and-forget first attempt right after ingest. */
    public void downloadAsync(Long attachmentId) {
        if (attachmentId == null || !directDownloadAvailable()) {
            return;
        }
        downloadExecutor.submit(() -> downloadQuietly(attachmentId));
    }

    private void downloadQuietly(Long attachmentId) {
        try {
            downloadOne(attachmentId);
        } catch (RuntimeException e) {
            log.warn("attachment {} download attempt failed: {}", attachmentId, e.getMessage());
        }
    }

    private boolean directDownloadAvailable() {
        return wercProperties.isEnabled() && wercProperties.isConfigured()
                && wercProperties.getMedia().isDownloadEnabled();
    }

    /** Periodic retry of due PENDING/FAILED attachments. */
    @Scheduled(fixedDelayString = "${werc.media.retry-scan-seconds:60}000",
            initialDelayString = "30000")
    public void retryDueAttachments() {
        if (!directDownloadAvailable() || !retryScanRunning.compareAndSet(false, true)) {
            return;
        }
        try {
            List<WxAttachment> due = attachmentMapper.selectDueForRetry(
                    LocalDateTime.now(), wercProperties.getMedia().getMaxRetries(), 20);
            for (WxAttachment attachment : due) {
                downloadExecutor.submit(() -> downloadQuietly(attachment.getId()));
            }
        } finally {
            retryScanRunning.set(false);
        }
    }

    /**
     * One download attempt. Returns true on success. All failure modes are
     * recorded on the attachment row; the message row is untouched.
     */
    public boolean downloadOne(Long attachmentId) {
        WxAttachment attachment = attachmentMapper.selectById(attachmentId);
        if (attachment == null || "SUCCESS".equals(attachment.getStatus())
                || "UNSUPPORTED".equals(attachment.getStatus())) {
            return attachment != null && "SUCCESS".equals(attachment.getStatus());
        }
        try {
            // Incoming voice uses WeRC's dedicated GET endpoint. It has no
            // prepare step and returns decoded audio/wav. Other media retain
            // the existing POST-prepare + GET-read contract.
            StoredFile stored;
            if ("VOICE".equals(attachment.getMediaKind())) {
                stored = wercClient.downloadVoice(
                        attachment.getPosition(),
                        download -> storeStream(attachment, download.headers(), download.body()))
                        .block();
            } else {
                wercClient.prepareMedia(
                        attachment.getMediaKind(), attachment.getPosition()).block();
                stored = wercClient.downloadMedia(
                        attachment.getMediaKind(), attachment.getPosition(),
                        download -> storeStream(attachment, download.headers(), download.body()))
                        .block();
            }
            if (stored == null) {
                throw new IllegalStateException("empty media response");
            }
            if (!save(attachment, stored)) {
                return false;
            }
            log.info("attachment stored id={} kind={} position={} bytes={}",
                    attachment.getId(), attachment.getMediaKind(),
                    attachment.getPosition(), stored.sizeBytes());
            if ("VOICE".equals(attachment.getMediaKind())) {
                voiceTranscriptionService.transcribeAsync(attachment.getMessageId(), attachment.getPosition());
            }
            return true;
        } catch (RuntimeException e) {
            recordFailure(attachment, e);
            return false;
        }
    }

    /** 记录文件信息。语音同时排队转写。消息已被删除时丢弃文件并返回 false。 */
    boolean save(WxAttachment attachment, StoredFile stored) {
        attachment.setOriginalName(stored.originalName());
        attachment.setExtension(stored.extension());
        attachment.setSizeBytes(stored.sizeBytes());
        attachment.setContentType(stored.contentType());
        attachment.setStoragePath(stored.relativePath());
        attachment.setSha256(stored.sha256());
        attachment.setStatus("SUCCESS");
        if ("VOICE".equals(attachment.getMediaKind())) {
            attachment.setTranscriptStatus("PENDING");
        }
        attachment.setLastError(null);
        attachment.setNextRetryAt(null);
        attachment.setUpdatedAt(LocalDateTime.now());
        if (attachmentMapper.updateById(attachment) == 0) {
            discard(stored);
            return false;
        }
        return true;
    }

    /** 采集端上传。已保存过的文件不重复写入。 */
    public boolean receive(WxAttachment attachment, String name, String contentType, InputStream body) {
        return save(attachment, storeUpload(attachment, name, contentType, body));
    }

    private void recordFailure(WxAttachment attachment, RuntimeException e) {
        recordFailure(attachment, e.getMessage() == null ? e.toString() : e.getMessage(),
                e instanceof WercApiException api && !api.isRetryable());
    }

    void recordFailure(WxAttachment attachment, String message, boolean nonRetryable) {
        int retries = (attachment.getRetryCount() == null ? 0 : attachment.getRetryCount()) + 1;
        attachment.setRetryCount(retries);
        attachment.setStatus(nonRetryable ? "UNSUPPORTED" : "FAILED");
        attachment.setLastError(message.length() > 1000 ? message.substring(0, 1000) : message);
        if (!nonRetryable && retries < wercProperties.getMedia().getMaxRetries()) {
            // A new voice becomes readable a few seconds after its message.
            long delaySeconds = "VOICE".equals(attachment.getMediaKind()) && retries <= FAST_VOICE_RETRIES
                    ? 3L * retries : Math.min(3600L, 30L << Math.min(retries, 7));
            attachment.setNextRetryAt(LocalDateTime.now().plusSeconds(delaySeconds));
        } else {
            attachment.setNextRetryAt(null);
        }
        attachment.setUpdatedAt(LocalDateTime.now());
        attachmentMapper.updateById(attachment);
        log.warn("attachment download failed id={} kind={} position={} retry={} status={}: {}",
                attachment.getId(), attachment.getMediaKind(), attachment.getPosition(),
                retries, attachment.getStatus(), message);
        // A new voice becomes readable a few seconds after its message; do not
        // wait for the periodic scan during the first attempts.
        if (!nonRetryable && "VOICE".equals(attachment.getMediaKind())
                && retries <= FAST_VOICE_RETRIES && directDownloadAvailable()) {
            downloadExecutor.schedule(() -> downloadQuietly(attachment.getId()),
                    3L * retries, TimeUnit.SECONDS);
        }
    }

    public record StoredFile(String originalName, String extension, long sizeBytes,
                             String contentType, String relativePath, String sha256) {
    }

    /**
     * Stores an uploaded/downloaded body under
     * storage/yyyy/MM/{account}/m{messageId}-{kind}.{ext} with size limit,
     * filename sanitization and path-traversal protection. Used both for
     * direct WeRC downloads and collector uploads.
     */
    public StoredFile storeStream(WxAttachment attachment, HttpHeaders headers,
                                  Flux<DataBuffer> body) {
        String originalName = resolveOriginalName(attachment, headers);
        String extension = resolveExtension(attachment, originalName);
        String contentType = headers.getContentType() == null
                ? ("VOICE".equals(attachment.getMediaKind()) ? "audio/wav" : null)
                : headers.getContentType().toString();
        Path target = targetPath(attachment, extension);
        long maxBytes = wercProperties.getMedia().getMaxFileSizeMb() * 1024L * 1024L;
        try {
            Files.createDirectories(target.getParent());
            Path temp = Files.createTempFile(target.getParent(), ".tmp-", ".part");
            try {
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                long[] total = {0};
                try (OutputStream out = Files.newOutputStream(temp)) {
                    body.toStream().forEach(buffer -> {
                        try {
                            int readable = buffer.readableByteCount();
                            total[0] += readable;
                            if (total[0] > maxBytes) {
                                throw new IllegalStateException(
                                        "attachment exceeds size limit " + maxBytes + " bytes");
                            }
                            byte[] bytes = new byte[readable];
                            buffer.read(bytes);
                            digest.update(bytes);
                            out.write(bytes);
                        } catch (IOException io) {
                            throw new IllegalStateException("write attachment failed", io);
                        } finally {
                            DataBufferUtils.release(buffer);
                        }
                    });
                }
                if (total[0] == 0) {
                    throw new IllegalStateException("attachment body is empty"
                            + " (contentType=" + contentType
                            + ", contentLength=" + headers.getContentLength() + ")");
                }
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
                String relative = storageRoot().relativize(target).toString()
                        .replace('\\', '/');
                return new StoredFile(originalName, extension, total[0], contentType,
                        relative, HexFormat.of().formatHex(digest.digest()));
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException | java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("store attachment failed: " + e.getMessage(), e);
        }
    }

    /** The message was deleted while its body was being stored. */
    public void discard(StoredFile stored) {
        try {
            Files.deleteIfExists(resolveStoredPath(stored.relativePath()));
        } catch (IOException e) {
            log.warn("cannot delete orphaned attachment file {}: {}", stored.relativePath(), e.toString());
        }
    }

    /** Same as {@link #storeStream} for a plain InputStream (collector upload). */
    public StoredFile storeUpload(WxAttachment attachment, String originalName,
                                  String contentType, InputStream input) {
        HttpHeaders headers = new HttpHeaders();
        if (contentType != null && !contentType.isBlank()) {
            headers.set(HttpHeaders.CONTENT_TYPE, contentType);
        }
        if (originalName != null && !originalName.isBlank()) {
            headers.setContentDisposition(ContentDisposition.attachment()
                    .filename(originalName, StandardCharsets.UTF_8).build());
        }
        Flux<DataBuffer> body = DataBufferUtils.readInputStream(
                () -> input,
                new org.springframework.core.io.buffer.DefaultDataBufferFactory(),
                64 * 1024);
        return storeStream(attachment, headers, body);
    }

    /** Resolve a stored relative path safely (no traversal outside storage). */
    public Path resolveStoredPath(String relativePath) {
        if (relativePath == null || relativePath.isBlank()) {
            return null;
        }
        Path resolved = storageRoot().resolve(relativePath).normalize();
        if (!resolved.startsWith(storageRoot())) {
            throw new IllegalArgumentException("illegal storage path");
        }
        return resolved;
    }

    public List<WxAttachment> listByMessageId(Long messageId) {
        return attachmentMapper.selectList(new LambdaQueryWrapper<WxAttachment>()
                .eq(WxAttachment::getMessageId, messageId)
                .isNull(WxAttachment::getDeletedAt)
                .apply("EXISTS (SELECT 1 FROM wx_message m WHERE m.id = wx_attachment.message_id "
                        + "AND m.deleted_at IS NULL)")
                .orderByAsc(WxAttachment::getId));
    }

    /** Manual retry: reset backoff and try now (direct mode). */
    public void requestRetry(Long attachmentId) {
        WxAttachment attachment = attachmentMapper.selectById(attachmentId);
        if (attachment == null) {
            throw new IllegalArgumentException("attachment not found");
        }
        if ("SUCCESS".equals(attachment.getStatus())) {
            // 文件已经保存，语音可以单独重新转写。
            if ("VOICE".equals(attachment.getMediaKind()) && !"DONE".equals(attachment.getTranscriptStatus())) {
                voiceTranscriptionService.restart(attachment.getMessageId(), attachment.getPosition());
            }
            return;
        }
        attachment.setStatus("PENDING");
        attachment.setRetryCount(0);
        attachment.setNextRetryAt(null);
        attachment.setUpdatedAt(LocalDateTime.now());
        attachmentMapper.updateById(attachment);
        downloadAsync(attachmentId);
    }

    private Path targetPath(WxAttachment attachment, String extension) {
        String month = LocalDate.now().format(DateTimeFormatter.ofPattern("yyyy/MM"));
        String safeAccount = sanitizeSegment(attachment.getAccountId());
        // 用消息主键命名：重装桌面端后位置会重复，不能让新文件覆盖旧文件。
        String fileName = "m" + attachment.getMessageId() + "-"
                + attachment.getMediaKind().toLowerCase()
                + (extension == null || extension.isBlank() ? "" : "." + extension);
        Path target = storageRoot().resolve(month).resolve(safeAccount)
                .resolve(fileName).normalize();
        if (!target.startsWith(storageRoot())) {
            throw new IllegalArgumentException("illegal storage path");
        }
        return target;
    }

    private String resolveOriginalName(WxAttachment attachment, HttpHeaders headers) {
        String fromHeader = null;
        try {
            ContentDisposition disposition = headers.getContentDisposition();
            if (disposition != null) {
                fromHeader = disposition.getFilename();
            }
        } catch (RuntimeException ignored) {
            // malformed header: fall back to metadata
        }
        String name = firstNonBlank(fromHeader, attachment.getOriginalName());
        if (name == null) {
            String ext = resolveExtension(attachment, null);
            name = attachment.getMessageId() + "-" + attachment.getMediaKind().toLowerCase()
                    + (ext == null ? "" : "." + ext);
        }
        // Strip any directory part a sender may have embedded.
        name = name.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1).trim();
        if (name.isBlank() || name.equals(".") || name.equals("..")) {
            name = attachment.getMessageId() + "-" + attachment.getMediaKind().toLowerCase();
        }
        return name.length() > 255 ? name.substring(0, 255) : name;
    }

    private String resolveExtension(WxAttachment attachment, String originalName) {
        String ext = attachment.getExtension();
        if ((ext == null || ext.isBlank()) && originalName != null) {
            int dot = originalName.lastIndexOf('.');
            if (dot > 0 && dot < originalName.length() - 1) {
                ext = originalName.substring(dot + 1);
            }
        }
        if (ext == null || ext.isBlank()) {
            ext = switch (attachment.getMediaKind()) {
                case "IMAGE" -> "png";   // WeRC normalizes received images to PNG
                case "VIDEO" -> "mp4";   // WeRC returns MP4 for type 43/62
                case "VOICE" -> "wav";   // Dedicated voice endpoint decodes SILK to WAV
                default -> null;
            };
        }
        if (ext == null) {
            return null;
        }
        ext = ext.toLowerCase().replaceAll("[^a-z0-9]", "");
        return ext.isBlank() || ext.length() > 16 ? null : ext;
    }

    private static String sanitizeSegment(String value) {
        if (value == null || value.isBlank()) {
            return "unknown";
        }
        String cleaned = value.replaceAll("[^A-Za-z0-9._-]", "_");
        return cleaned.equals(".") || cleaned.equals("..") ? "unknown" : cleaned;
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a;
        }
        return (b == null || b.isBlank()) ? null : b;
    }
}
