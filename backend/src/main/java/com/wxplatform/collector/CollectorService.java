package com.wxplatform.collector;

import com.wxplatform.common.Actor;
import com.wxplatform.common.ApiException;
import com.wxplatform.common.Db;
import com.wxplatform.common.Inputs;
import com.wxplatform.common.Secrets;
import com.wxplatform.config.AppProperties;
import com.wxplatform.config.WercProperties;
import com.wxplatform.group.GroupService;
import com.wxplatform.message.MessagePersistenceService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/** Windows 采集端的登记、绑定、鉴权和心跳。 */
@Service
public class CollectorService {

    /** 超过该时间没有心跳显示为离线。 */
    private static final int OFFLINE_SECONDS = 90;
    private static final int BIND_MINUTES = 30;
    private static final int MAX_HEARTBEAT = 16_000;
    /** 去掉容易看错的 0、1、I、O。 */
    private static final String CODE_CHARS = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ";

    private final Db db;
    private final AppProperties properties;
    private final WercProperties werc;
    private final GroupService groups;
    private final SecureRandom random = new SecureRandom();

    public CollectorService(Db db, AppProperties properties, WercProperties werc, GroupService groups) {
        this.db = db;
        this.properties = properties;
        this.werc = werc;
        this.groups = groups;
    }

    /** @param id 0 表示使用 APP_INGEST_KEY 的旧采集端 */
    public record Identity(long id, String accountId, String instance, boolean canSend) {
    }

    /**
     * 校验采集凭据。独立凭据只能访问自己绑定的账号，来源实例以登记为准；
     * APP_INGEST_KEY 供旧采集端过渡使用，留空即停用。
     */
    public Identity require(String key, String accountId, String instance) {
        Map<String, Object> row = key == null || key.isBlank() ? null
                : db.one("SELECT id, account_id, source_instance, can_send FROM collector_instance "
                + "WHERE key_hash = ? AND enabled = ?", Db.hash(key), true);
        if (row != null) {
            if (accountId != null && !accountId.isBlank() && !accountId.equals(row.get("accountId"))) {
                throw new ApiException(403, "ACCOUNT_MISMATCH", "采集凭据与账号不匹配");
            }
            return new Identity(Db.number(row, "id"), (String) row.get("accountId"),
                    (String) row.get("sourceInstance"), Db.flag(row, "canSend"));
        }
        if (Secrets.matches(properties.getIngestKey(), key)) {
            return new Identity(0, accountId, checkInstance(instance), true);
        }
        throw new ApiException(401, "UNAUTHORIZED", "missing or invalid X-Ingest-Key");
    }

    static String checkInstance(String value) {
        if (value == null || value.isBlank()) {
            return MessagePersistenceService.DEFAULT_INSTANCE;
        }
        Inputs.check(value.matches("[A-Za-z0-9_-]{1,64}"), "来源实例只能用字母、数字、- 和 _，最多 64 个字符");
        return value;
    }

    public List<Map<String, Object>> list() {
        LocalDateTime online = LocalDateTime.now().minusSeconds(OFFLINE_SECONDS);
        List<Map<String, Object>> rows = db.rows("SELECT id, name, account_id, source_instance, can_send, enabled, "
                + "key_hash IS NOT NULL AS bound, bind_expires_at, last_seen_at, heartbeat_json, created_at "
                + "FROM collector_instance ORDER BY id");
        for (Map<String, Object> row : rows) {
            for (String field : List.of("canSend", "enabled", "bound")) {
                row.put(field, Db.flag(row, field));
            }
            row.put("online", row.get("lastSeenAt") != null
                    && ((LocalDateTime) row.get("lastSeenAt")).isAfter(online));
            row.put("heartbeat", db.parse(row.remove("heartbeatJson")));
        }
        return rows;
    }

    /** 登记一个安装实例并返回绑定码。绑定码只显示这一次。 */
    @Transactional
    public Map<String, Object> create(String name, String accountId, String instance, boolean canSend) {
        String source = checkInstance(instance);
        if (db.exists("SELECT id FROM collector_instance WHERE account_id = ? AND source_instance = ?",
                accountId, source)) {
            throw ApiException.conflict("这个账号已经登记过同名的来源实例");
        }
        long id = db.insert("INSERT INTO collector_instance (name, account_id, source_instance, can_send, "
                        + "created_by, created_at) VALUES (?, ?, ?, ?, ?, ?)",
                name, accountId, source, canSend, Actor.name(), LocalDateTime.now());
        db.audit("collector_created", Actor.name(), Db.map("collectorId", id, "canSend", canSend));
        return newCode(id);
    }

    /** 重新绑定：旧凭据在新电脑绑定成功时失效。 */
    @Transactional
    public Map<String, Object> newCode(long id) {
        StringBuilder code = new StringBuilder();
        for (int i = 0; i < 12; i++) {
            code.append(CODE_CHARS.charAt(random.nextInt(CODE_CHARS.length())));
        }
        LocalDateTime expires = LocalDateTime.now().plusMinutes(BIND_MINUTES);
        if (db.update("UPDATE collector_instance SET bind_code_hash = ?, bind_expires_at = ? WHERE id = ?",
                Db.hash(code.toString()), expires, id) == 0) {
            throw ApiException.notFound("采集端不存在");
        }
        db.audit("collector_code_created", Actor.name(), Db.map("collectorId", id));
        return Db.map("id", id, "code", code.toString(), "expiresAt", expires);
    }

    @Transactional
    public void update(long id, boolean enabled, boolean canSend) {
        if (db.update("UPDATE collector_instance SET enabled = ?, can_send = ? WHERE id = ?",
                enabled, canSend, id) == 0) {
            throw ApiException.notFound("采集端不存在");
        }
        db.audit("collector_updated", Actor.name(),
                Db.map("collectorId", id, "enabled", enabled, "canSend", canSend));
    }

    /** 用绑定码换取长期凭据。凭据只返回这一次，服务器只保存散列。 */
    @Transactional
    public Map<String, Object> bind(String code) {
        Map<String, Object> row = db.one("SELECT id, account_id, source_instance FROM collector_instance "
                        + "WHERE bind_code_hash = ? AND bind_expires_at > ? AND enabled = ? FOR UPDATE",
                Db.hash(code.trim().toUpperCase().replace("-", "")), LocalDateTime.now(), true);
        if (row == null) {
            throw new ApiException(401, "BIND_CODE_INVALID", "绑定码无效或已过期，请在管理后台重新生成");
        }
        String key = Secrets.random();
        db.update("UPDATE collector_instance SET key_hash = ?, bind_code_hash = NULL, bind_expires_at = NULL "
                + "WHERE id = ?", Db.hash(key), row.get("id"));
        db.audit("collector_bound", "采集端", Db.map("collectorId", row.get("id")));
        return Db.map("key", key, "account_id", row.get("accountId"), "source_instance", row.get("sourceInstance"));
    }

    /** 采集范围。没有登记群时为空列表，采集端不上传任何消息。 */
    public Map<String, Object> config(Identity who) {
        List<Object> allowed = db.rows("SELECT conversation_id FROM wx_group WHERE account_id = ? "
                        + "AND collection_enabled = ? ORDER BY conversation_id", who.accountId(), true)
                .stream().map(row -> row.get("conversationId")).toList();
        Map<String, Object> config = Db.map("account_id", who.accountId(), "source_instance", who.instance(),
                "groups", allowed, "discovery", groups.discoveryEnabled(), "send_allowed", who.canSend(),
                "max_upload_bytes", werc.getMedia().getMaxFileSizeMb() * 1024L * 1024L);
        config.put("version", Db.hash(db.json(config)).substring(0, 16));
        return config;
    }

    /** 保存心跳，返回当前配置版本，采集端发现变化后重新读取配置。 */
    @Transactional
    public Map<String, Object> heartbeat(Identity who, JsonNode body) {
        if (body.path("seen").isObject()) {
            body.path("seen").properties().stream().limit(200).forEach(entry ->
                    groups.remember(who.accountId(), entry.getKey(), Math.max(1, entry.getValue().asLong(1))));
        }
        if (who.id() > 0) {
            String json = db.json(body.path("status"));
            Inputs.check(json.length() <= MAX_HEARTBEAT, "心跳内容过长");
            db.update("UPDATE collector_instance SET last_seen_at = ?, heartbeat_json = ? WHERE id = ?",
                    LocalDateTime.now(), json, who.id());
        }
        return Db.map("config_version", config(who).get("version"));
    }
}
