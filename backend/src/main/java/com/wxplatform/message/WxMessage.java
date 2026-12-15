package com.wxplatform.message;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.LocalDateTime;

@TableName("wx_message")
public class WxMessage {

    @TableId(type = IdType.AUTO)
    private Long id;
    private String accountId;
    /** WeRC native message position (SSE event id). */
    private Long position;
    private String nativeMessageId;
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
