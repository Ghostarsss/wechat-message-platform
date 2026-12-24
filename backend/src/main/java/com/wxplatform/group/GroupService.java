package com.wxplatform.group;

import com.wxplatform.common.ApiException;
import com.wxplatform.common.Db;
import org.springframework.stereotype.Service;

import java.util.Map;

/** Registered WeChat groups and their collection policy. */
@Service
public class GroupService {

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

    /**
     * Whether a message should be stored. Conversations that are not
     * registered keep the original behaviour and are always stored; a
     * registered group can be paused, and messages at or before its purge
     * watermark are not stored again.
     */
    public boolean accepts(String accountId, String conversationId, long position) {
        Map<String, Object> group = find(accountId, conversationId);
        return group == null || (Db.flag(group, "collectionEnabled")
                && position > Db.number(group, "purgeBeforePosition"));
    }
}
