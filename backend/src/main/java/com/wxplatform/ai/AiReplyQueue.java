package com.wxplatform.ai;

import tools.jackson.databind.JsonNode;
import com.wxplatform.common.Db;
import com.wxplatform.group.GroupService;
import com.wxplatform.message.EventKind;
import com.wxplatform.message.ParsedMessage;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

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

    /** 首次收到时的回复判定，保存在 wx_message.reply_reason，便于说明为什么没有回复。 */
    public enum Reason {
        QUEUED, NOT_LIVE, NOT_TEXT, DISABLED, WAITING_AUTHOR, SELF, NOT_MENTIONED, EXPIRED
    }

    /** Runs in the transaction that stores the message. */
    public Reason enqueue(ParsedMessage message, long messageId, EventKind kind) {
        Reason reason = decide(message, kind);
        if (reason != Reason.QUEUED
                // 已软删除的任务也算存在，避免清空后重投递重新排队。
                || db.exists("SELECT id FROM wx_ai_reply_job WHERE message_id = ?", messageId)) {
            return reason;
        }
        LocalDateTime now = LocalDateTime.now();
        try {
            db.update("INSERT INTO wx_ai_reply_job (message_id, status, attempt_count, available_at, "
                    + "created_at, updated_at) VALUES (?, 'queued', 0, ?, ?, ?)", messageId, now, now, now);
        } catch (DuplicateKeyException ignored) {
            // Another writer queued the same message first.
        }
        return reason;
    }

    private Reason decide(ParsedMessage message, EventKind kind) {
        if (kind != EventKind.LIVE) {
            return Reason.NOT_LIVE;
        }
        // 引用卡片（49/57）的正文是发言人这次新写的文字，被引用的内容只作资料。
        boolean text = message.messageType() == 1 || (message.messageType() == 49
                && Integer.valueOf(57).equals(message.appSubtype())
                && !db.parse(message.rawJson()).at("/quote/reply_text").asString("").isBlank());
        if (!text || message.contentText() == null) {
            return Reason.NOT_TEXT;
        }
        AiSettings current = settings.current();
        if (!current.canReply() || !groups.isCollecting(message.accountId(), message.conversationId())) {
            return Reason.DISABLED;
        }
        JsonNode mentions = db.parse(message.rawJson()).path("mentions");
        if (message.senderId() == null || !VERIFIED.equals(message.senderSource())
                || !VERIFIED.equals(mentions.path("source").asString())) {
            return Reason.WAITING_AUTHOR;
        }
        if (message.senderId().equals(current.botWechatId())) {
            return Reason.SELF;
        }
        return mentionsBot(current, message.senderId(), mentions) ? Reason.QUEUED : Reason.NOT_MENTIONED;
    }

    /** True when the verified mentions name the bot and the bot is not the sender. */
    public static boolean mentionsBot(AiSettings settings, String senderId, JsonNode mentions) {
        if (!settings.canReply() || senderId == null || senderId.equals(settings.botWechatId())
                || !VERIFIED.equals(mentions.path("source").asString())) {
            return false;
        }
        for (JsonNode id : mentions.path("member_ids")) {
            if (settings.botWechatId().equals(id.asString())) {
                return true;
            }
        }
        return false;
    }
}
