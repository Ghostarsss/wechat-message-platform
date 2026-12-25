package com.wxplatform.message;

/**
 * Normalized view of one WeRC native message row. The complete original JSON
 * is always kept in {@link #rawJson}; normalization never discards data.
 *
 * WeRC row shape (contracts/openapi.json NativeReceivedPage item, also the
 * SSE message.received data):
 * <pre>
 * {position, message_type, app_subtype?, author{id,source}, mentions,
 *  file?{name,size_bytes,extension}, quote?, card?,
 *  payload{schema_version, account_id, id, sender_id, target_id, observed_at,
 *          route?{sender,receiver,conversation},
 *          message{sequence, native_message_id, text, message_type?, metadata?}}}
 * </pre>
 */
public record ParsedMessage(
        String accountId,
        long position,
        String nativeMessageId,
        String conversationId,
        String senderId,
        String senderSource,
        int messageType,
        Integer appSubtype,
        String contentText,
        String rawJson,
        java.time.LocalDateTime messageTime,
        MessageTime occurred,
        String processingStatus,
        AttachmentHint attachment
) {
    /** Attachment metadata known before the body is downloaded. */
    public record AttachmentHint(String mediaKind, String originalName,
                                 String extension, Long sizeBytes) {
    }

    public boolean isVoice() {
        return messageType == 34;
    }
}
