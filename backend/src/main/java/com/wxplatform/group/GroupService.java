package com.wxplatform.group;

import com.wxplatform.common.ApiException;
import com.wxplatform.common.Db;
import com.wxplatform.message.ParsedMessage;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.Map;

/** Registered WeChat groups and their collection policy. */
@Service
public class GroupService {

    private static final String DISCOVERY = "group_discovery";

    private final Db db;

    public GroupService(Db db) {
        this.db = db;
    }

    /** The registered group, or null when the conversation is not registered. */
    public Map<String, Object> find(String accountId, String conversationId) {
        if (accountId == null || conversationId == null) {
            return null;
        }
        return db.one("SELECT * FROM wx_group WHERE account_id = ? AND conversation_id = ?",
                accountId, conversationId);
    }

    public Map<String, Object> require(long groupId) {
        Map<String, Object> group = db.one("SELECT * FROM wx_group WHERE id = ?", groupId);
        if (group == null) {
            throw ApiException.notFound("群不存在");
        }
        return group;
    }

    /** Same as {@link #require}, and holds the row until the transaction ends. */
    public Map<String, Object> lock(long groupId) {
        Map<String, Object> group = db.one("SELECT * FROM wx_group WHERE id = ? FOR UPDATE", groupId);
        if (group == null) {
            throw ApiException.notFound("群不存在");
        }
        return group;
    }

    public boolean isCollecting(String accountId, String conversationId) {
        Map<String, Object> group = find(accountId, conversationId);
        return group != null && Db.flag(group, "collectionEnabled");
    }

    /**
     * 不保存这条消息的原因，允许保存时返回 null。只采集已登记且开启的群，私聊和未登记的群
     * 一律不保存；已清理区间内的消息重新推送时也不再入库。
     */
    public String refusal(ParsedMessage message) {
        Map<String, Object> group = find(message.accountId(), message.conversationId());
        if (group == null) {
            remember(message.accountId(), message.conversationId(), 1);
            return "NOT_REGISTERED";
        }
        if (!Db.flag(group, "collectionEnabled")) {
            return "PAUSED";
        }
        boolean oldPosition = message.position() <= Db.number(group, "purgeBeforePosition");
        LocalDateTime purged = time(group.get("purgeBeforeUtc"));
        LocalDateTime occurred = message.occurred().utc();
        boolean deleted = purged == null ? oldPosition
                : occurred.isBefore(purged) || (occurred.equals(purged) && oldPosition);
        return deleted ? "PURGED" : null;
    }

    /** 是否允许记录未登记群的 ID，默认关闭。 */
    public boolean discoveryEnabled() {
        return db.setting(DISCOVERY).path("enabled").asBoolean(false);
    }

    public void setDiscovery(boolean enabled) {
        db.saveSetting(DISCOVERY, Db.map("enabled", enabled));
        if (!enabled) {
            db.update("DELETE FROM wx_group_candidate");
        }
    }

    /** 只记录群 ID 和次数，不记录名称、成员和正文。私聊从不记录。 */
    public void remember(String accountId, String conversationId, long count) {
        if (conversationId == null || !conversationId.endsWith("@chatroom")
                || conversationId.length() > 191 || !discoveryEnabled()) {
            return;
        }
        db.update("INSERT INTO wx_group_candidate (account_id, conversation_id, seen_count, last_seen_at) "
                        + "VALUES (?, ?, ?, ?) AS fresh ON DUPLICATE KEY UPDATE "
                        + "seen_count = wx_group_candidate.seen_count + fresh.seen_count, "
                        + "last_seen_at = fresh.last_seen_at",
                accountId, conversationId, count, LocalDateTime.now());
    }

    private static LocalDateTime time(Object value) {
        return value instanceof Timestamp timestamp ? timestamp.toLocalDateTime() : (LocalDateTime) value;
    }
}
