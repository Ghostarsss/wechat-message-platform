package com.wxplatform.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.wxplatform.common.Db;
import com.wxplatform.group.GroupService;
import com.wxplatform.message.ParsedMessage;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.Map;

/** Decides which messages get an AI reply and queues one job per message. */
@Component
public class AiReplyQueue {

    /** Only WeRC's own reading of the message database is trusted, never the text. */
    public static final String VERIFIED = "wechat_message_database";

    private final Db db;
    private final AiSettingsService settings;
    private final GroupService groups;

    public AiReplyQueue(Db db, AiSettingsService settings, GroupService groups) {
        this.db = db;
        this.settings = settings;
        this.groups = groups;
    }

    /** Runs in the transaction that stores the message. */
    public void enqueue(ParsedMessage message, long messageId) {
        if (message.messageType() != 1 || message.contentText() == null) {
            return;
        }
        JsonNode mentions = db.parse(message.rawJson()).path("mentions");
        if (mentions.path("member_ids").isEmpty()
                || !mentionsBot(settings.current(), message.senderId(), mentions)) {
            return;
        }
        Map<String, Object> group = groups.find(message.accountId(), message.conversationId());
        if (group == null || !Db.flag(group, "collectionEnabled")
                || db.exists("SELECT id FROM wx_ai_reply_job WHERE message_id = ?", messageId)) {
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        try {
            db.update("INSERT INTO wx_ai_reply_job (message_id, status, attempt_count, available_at, "
                    + "created_at, updated_at) VALUES (?, 'queued', 0, ?, ?, ?)", messageId, now, now, now);
        } catch (DuplicateKeyException ignored) {
            // Another writer queued the same message first.
        }
    }

    /** True when the verified mentions name the bot and the bot is not the sender. */
    public static boolean mentionsBot(AiSettings settings, String senderId, JsonNode mentions) {
        if (!settings.canReply() || senderId == null || senderId.equals(settings.botWechatId())
                || !VERIFIED.equals(mentions.path("source").asText())) {
            return false;
        }
        for (JsonNode id : mentions.path("member_ids")) {
            if (settings.botWechatId().equals(id.asText())) {
                return true;
            }
        }
        return false;
    }
}
