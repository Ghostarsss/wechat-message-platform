package com.wxplatform.message;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.LocalDateTime;

@TableName("wx_message")
public class WxMessage {

    @TableId(type = IdType.AUTO)
    private Long id;
    private String accountId;
    private String sourceInstance;
    /** WeRC native message position (SSE event id). */
    private Long position;
    private String nativeMessageId;
    /** 统一为无符号十进制的原生编号，用于识别历史导入的同一条消息。 */
    private String nativeKey;
    private String conversationId;
    private String senderId;
    private String senderSource;
    private Integer messageType;
    private Integer appSubtype;
    private String contentText;
    /** Complete original WeRC row JSON. */
    private String rawJson;
    private LocalDateTime messageTime;
    /** STORED / UNSUPPORTED_PENDING (voice in phase 1). */
    private String processingStatus;
    private LocalDateTime createdAt;
    private String eventKind;
    private String replyReason;
    /** 发言时间，UTC。 */
    private LocalDateTime occurredAtUtc;
    private String timeQuality;
    /** 采集端补读行的稳定 id，重复返回时靠它合并；非补读来源为 NULL。 */
    private String recoveredId;
    /** 补读行 content_digest；id 相同而摘要不同表示本机内容被改过，不覆盖原文。 */
    private String recoveredDigest;
    /** 软删除时间。非空时所有查询默认排除，行和附件文件保留，可由数据库恢复。 */
    @TableLogic(value = "null", delval = "now()")
    private LocalDateTime deletedAt;

    /** 页面显示用的发言时间，带时区。 */
    public String getOccurredAt() {
        return occurredAtUtc == null ? null : occurredAtUtc.atOffset(java.time.ZoneOffset.UTC)
                .atZoneSameInstant(java.time.ZoneId.systemDefault())
                .format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    }

    public String getNativeKey() { return nativeKey; }
    public void setNativeKey(String nativeKey) { this.nativeKey = nativeKey; }
    public String getSourceInstance() { return sourceInstance; }
    public void setSourceInstance(String sourceInstance) { this.sourceInstance = sourceInstance; }
    public String getEventKind() { return eventKind; }
    public void setEventKind(String eventKind) { this.eventKind = eventKind; }
    public String getReplyReason() { return replyReason; }
    public void setReplyReason(String replyReason) { this.replyReason = replyReason; }
    public LocalDateTime getOccurredAtUtc() { return occurredAtUtc; }
    public void setOccurredAtUtc(LocalDateTime occurredAtUtc) { this.occurredAtUtc = occurredAtUtc; }
    public String getTimeQuality() { return timeQuality; }
    public void setTimeQuality(String timeQuality) { this.timeQuality = timeQuality; }
    public String getRecoveredId() { return recoveredId; }
    public void setRecoveredId(String recoveredId) { this.recoveredId = recoveredId; }
    public String getRecoveredDigest() { return recoveredDigest; }
    public void setRecoveredDigest(String recoveredDigest) { this.recoveredDigest = recoveredDigest; }
    public LocalDateTime getDeletedAt() { return deletedAt; }
    public void setDeletedAt(LocalDateTime deletedAt) { this.deletedAt = deletedAt; }
    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getAccountId() { return accountId; }
    public void setAccountId(String accountId) { this.accountId = accountId; }
    public Long getPosition() { return position; }
    public void setPosition(Long position) { this.position = position; }
    public String getNativeMessageId() { return nativeMessageId; }
    public void setNativeMessageId(String nativeMessageId) { this.nativeMessageId = nativeMessageId; }
    public String getConversationId() { return conversationId; }
    public void setConversationId(String conversationId) { this.conversationId = conversationId; }
    public String getSenderId() { return senderId; }
    public void setSenderId(String senderId) { this.senderId = senderId; }
    public String getSenderSource() { return senderSource; }
    public void setSenderSource(String senderSource) { this.senderSource = senderSource; }
    public Integer getMessageType() { return messageType; }
    public void setMessageType(Integer messageType) { this.messageType = messageType; }
    public Integer getAppSubtype() { return appSubtype; }
    public void setAppSubtype(Integer appSubtype) { this.appSubtype = appSubtype; }
    public String getContentText() { return contentText; }
    public void setContentText(String contentText) { this.contentText = contentText; }
    public String getRawJson() { return rawJson; }
    public void setRawJson(String rawJson) { this.rawJson = rawJson; }
    public LocalDateTime getMessageTime() { return messageTime; }
    public void setMessageTime(LocalDateTime messageTime) { this.messageTime = messageTime; }
    public String getProcessingStatus() { return processingStatus; }
    public void setProcessingStatus(String processingStatus) { this.processingStatus = processingStatus; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
}
