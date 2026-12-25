package com.wxplatform.ai;

/** AI configuration. encryptedKey is only readable through {@link SecretVault}. */
public record AiSettings(String baseUrl, String chatModel, String imageModel, String codeModel,
                         String botWechatId, boolean replyEnabled, boolean requireApproval,
                         String encryptedKey) {

    public boolean hasKey() {
        return encryptedKey != null && !encryptedKey.isBlank();
    }

    public boolean canReply() {
        return replyEnabled && hasKey() && !botWechatId.isBlank();
    }
}
