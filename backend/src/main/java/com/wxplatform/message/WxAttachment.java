package com.wxplatform.message;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.LocalDateTime;

@TableName("wx_attachment")
public class WxAttachment {

    @TableId(type = IdType.AUTO)
    private Long id;
    private Long messageId;
    private String accountId;
    private Long position;
    /** IMAGE / FILE / VIDEO */
    private String mediaKind;
    private String originalName;
    private String extension;
    private Long sizeBytes;
    private String contentType;
    /** Relative path under app.storage-dir; null until the body is stored. */
    private String storagePath;
    private String sha256;
    /** PENDING / SUCCESS / FAILED / UNSUPPORTED */
    private String status;
    private Integer retryCount;
    // 重试成功后要能清空，默认策略会跳过 null。
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private LocalDateTime nextRetryAt;
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String lastError;
    /** 语音转写：PENDING / DONE / FAILED / UNAVAILABLE */
    private String transcriptStatus;
    private String transcriptError;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    /** 软删除时间。非空时查询、下载和待处理任务默认排除，文件保留。 */
    @TableLogic(value = "null", delval = "now()")
    private LocalDateTime deletedAt;

    public String getTranscriptStatus() { return transcriptStatus; }
    public void setTranscriptStatus(String transcriptStatus) { this.transcriptStatus = transcriptStatus; }
    public String getTranscriptError() { return transcriptError; }
    public void setTranscriptError(String transcriptError) { this.transcriptError = transcriptError; }
    public LocalDateTime getDeletedAt() { return deletedAt; }
    public void setDeletedAt(LocalDateTime deletedAt) { this.deletedAt = deletedAt; }
    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getMessageId() { return messageId; }
    public void setMessageId(Long messageId) { this.messageId = messageId; }
    public String getAccountId() { return accountId; }
    public void setAccountId(String accountId) { this.accountId = accountId; }
    public Long getPosition() { return position; }
    public void setPosition(Long position) { this.position = position; }
    public String getMediaKind() { return mediaKind; }
    public void setMediaKind(String mediaKind) { this.mediaKind = mediaKind; }
    public String getOriginalName() { return originalName; }
    public void setOriginalName(String originalName) { this.originalName = originalName; }
    public String getExtension() { return extension; }
    public void setExtension(String extension) { this.extension = extension; }
    public Long getSizeBytes() { return sizeBytes; }
    public void setSizeBytes(Long sizeBytes) { this.sizeBytes = sizeBytes; }
    public String getContentType() { return contentType; }
    public void setContentType(String contentType) { this.contentType = contentType; }
    public String getStoragePath() { return storagePath; }
    public void setStoragePath(String storagePath) { this.storagePath = storagePath; }
    public String getSha256() { return sha256; }
    public void setSha256(String sha256) { this.sha256 = sha256; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public Integer getRetryCount() { return retryCount; }
    public void setRetryCount(Integer retryCount) { this.retryCount = retryCount; }
    public LocalDateTime getNextRetryAt() { return nextRetryAt; }
    public void setNextRetryAt(LocalDateTime nextRetryAt) { this.nextRetryAt = nextRetryAt; }
    public String getLastError() { return lastError; }
    public void setLastError(String lastError) { this.lastError = lastError; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}
