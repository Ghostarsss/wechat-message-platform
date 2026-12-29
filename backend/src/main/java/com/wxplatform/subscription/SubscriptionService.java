package com.wxplatform.subscription;

import com.wxplatform.ai.AiSettingsService;
import com.wxplatform.common.Actor;
import com.wxplatform.common.ApiException;
import com.wxplatform.common.Db;
import com.wxplatform.common.Inputs;
import com.wxplatform.knowledge.KnowledgeService;
import com.wxplatform.message.MessageTime;
import com.wxplatform.outbox.OutboxService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;

/**
 * 固定模板的自动提醒。只执行已登记的步骤：比较文件或匹配关键词，结果显示在后台。
 * 需要回复群时只生成待审核内容，不会自动发送。文件和消息里写的要求不会变成新动作。
 */
@Service
public class SubscriptionService {

    private static final Logger log = LoggerFactory.getLogger(SubscriptionService.class);
    private static final Set<String> TEMPLATES = Set.of("DOCUMENT_CHANGE", "KEYWORD_ALERT");
    /** 停机恢复后只处理最近一天的内容。 */
    private static final int MAX_AGE_HOURS = 24;

    private final Db db;
    private final KnowledgeService knowledge;
    private final OutboxService outbox;
    private final AiSettingsService aiSettings;
    private final TransactionTemplate transaction;

    public SubscriptionService(Db db, KnowledgeService knowledge, OutboxService outbox, AiSettingsService aiSettings,
                               TransactionTemplate transaction) {
        this.db = db;
        this.knowledge = knowledge;
        this.outbox = outbox;
        this.aiSettings = aiSettings;
        this.transaction = transaction;
    }

    public Map<String, Object> view() {
        List<Map<String, Object>> items = db.rows("SELECT s.*, g.display_name AS group_name FROM subscription s "
                + "JOIN wx_group g ON g.id = s.group_id ORDER BY s.id");
        for (Map<String, Object> item : items) {
            item.put("enabled", Db.flag(item, "enabled"));
            item.put("params", db.parse(item.remove("paramsJson")));
        }
        List<Map<String, Object>> runs = db.rows("SELECT r.id, r.status, r.output, r.outbox_id, r.seen, r.created_at, "
                + "s.template, g.display_name AS group_name FROM subscription_run r JOIN subscription s "
                + "ON s.id = r.subscription_id JOIN wx_group g ON g.id = s.group_id "
                + "JOIN wx_message m ON m.id = r.message_id AND m.deleted_at IS NULL "
                + "WHERE r.deleted_at IS NULL ORDER BY r.id DESC LIMIT 100");
        runs.forEach(run -> run.put("seen", Db.flag(run, "seen")));
        return Db.map("items", items, "runs", runs);
    }

    @Transactional
    public long create(JsonNode body) {
        String template = Inputs.text(body, "template", "类型", 32);
        Inputs.check(TEMPLATES.contains(template), "类型无效");
        long group = Inputs.id(body.path("groupId"), "群");
        Inputs.check(db.exists("SELECT id FROM wx_group WHERE id = ?", group), "群不存在");
        long limit = Inputs.id(body.path("maxRunsPerDay"), "每天次数");
        Inputs.check(limit <= 200, "每天次数不能超过 200");
        Map<String, Object> params;
        if (template.equals("DOCUMENT_CHANGE")) {
            params = Db.map("keyColumn", Inputs.optionalText(body, "keyColumn", "业务编号列", 100),
                    "draft", Inputs.flag(body, "draft", false));
        } else {
            List<String> keywords = new ArrayList<>();
            for (String word : Inputs.text(body, "keywords", "关键词", 500).split("[,，、\\s]+")) {
                if (!word.isBlank() && !keywords.contains(word)) {
                    keywords.add(word);
                }
            }
            Inputs.check(!keywords.isEmpty() && keywords.size() <= 20, "请填写 1 到 20 个关键词");
            params = Db.map("keywords", keywords);
        }
        // 新建后默认停用，确认无误再启用。
        long id = db.insert("INSERT INTO subscription (template, group_id, params_json, max_runs_per_day, created_by, "
                + "created_at) VALUES (?, ?, ?, ?, ?, ?)", template, group, db.json(params), limit, Actor.name(), LocalDateTime.now());
        db.audit("subscription_created", Actor.name(), Db.map("subscriptionId", id, "template", template));
        return id;
    }

    @Transactional
    public void enable(long id, boolean enabled) {
        if (db.update("UPDATE subscription SET enabled = ?, enabled_at = ? WHERE id = ?", enabled,
                enabled ? LocalDateTime.now() : null, id) == 0) {
            throw ApiException.notFound("自动提醒不存在");
        }
        db.audit("subscription_enabled_changed", Actor.name(), Db.map("subscriptionId", id, "enabled", enabled));
    }

    @Transactional
    public void delete(long id) {
        db.update("DELETE FROM subscription WHERE id = ?", id);
        db.audit("subscription_deleted", Actor.name(), Db.map("subscriptionId", id));
    }

    public void markSeen() {
        db.update("UPDATE subscription_run SET seen = 1 WHERE seen = 0 AND deleted_at IS NULL");
    }

    /** 失败的记录删除后，下一次检查会重新处理。 */
    public void retry(long runId) {
        Inputs.check(db.update("DELETE FROM subscription_run WHERE id = ? AND deleted_at IS NULL AND status = 'FAILED'", runId) == 1,
                "只能重试失败的记录");
    }

    @Scheduled(initialDelayString = "${app.worker-initial-delay-ms:5000}", fixedDelay = 15_000)
    public void run() {
        for (Map<String, Object> item : db.rows("SELECT s.*, g.account_id, g.conversation_id, g.display_name "
                + "FROM subscription s JOIN wx_group g ON g.id = s.group_id WHERE s.enabled = 1 "
                + "AND g.collection_enabled = 1 ORDER BY s.id")) {
            LocalDateTime from = (LocalDateTime) item.get("enabledAt");
            LocalDateTime oldest = LocalDateTime.now().minusHours(MAX_AGE_HOURS);
            LocalDateTime since = MessageTime.toUtc(from.isBefore(oldest) ? oldest : from);
            boolean files = "DOCUMENT_CHANGE".equals(item.get("template"));
            for (Map<String, Object> hit : files ? files(item, since) : keywords(item, since)) {
                try {
                    transaction.executeWithoutResult(status -> handle(item, hit, files));
                } catch (RuntimeException e) {
                    log.warn("subscription {} failed", item.get("id"), e);
                    record(item, hit, "FAILED", e instanceof ApiException ? e.getMessage() : "处理异常，详情见服务日志", null);
                }
            }
        }
    }

    /** 启用之后收到、已解析、且有上一版的表格。 */
    private List<Map<String, Object>> files(Map<String, Object> item, LocalDateTime since) {
        return db.rows("SELECT m.id AS message_id, v.id AS version_id, d.title, (SELECT o.id FROM kb_version o "
                + "WHERE o.document_id = v.document_id AND o.version_no < v.version_no AND o.deleted_at IS NULL "
                + "AND o.parse_status = 'PARSED' "
                + "ORDER BY o.version_no DESC LIMIT 1) AS before_id FROM kb_version v "
                + "JOIN kb_document d ON d.id = v.document_id JOIN wx_message m ON m.id = v.message_id "
                + "WHERE d.group_id = ? AND v.deleted_at IS NULL AND m.deleted_at IS NULL "
                + "AND v.parse_status = 'PARSED' AND m.occurred_at_utc >= ? "
                + "AND LOWER(SUBSTRING_INDEX(v.file_name, '.', -1)) IN ('xlsx', 'xls', 'csv') "
                + "AND NOT EXISTS (SELECT 1 FROM subscription_run r WHERE r.subscription_id = ? AND r.message_id = m.id) "
                + "HAVING before_id IS NOT NULL ORDER BY v.id LIMIT 20", item.get("groupId"), since, item.get("id"));
    }

    private List<Map<String, Object>> keywords(Map<String, Object> item, LocalDateTime since) {
        List<Object> params = new ArrayList<>(List.of(item.get("accountId"), item.get("conversationId"), since,
                aiSettings.current().botWechatId(), item.get("id")));
        StringJoiner any = new StringJoiner(" OR ", "(", ")");
        for (JsonNode word : db.parse(item.get("paramsJson")).path("keywords")) {
            any.add("LOCATE(?, m.content_text) > 0");
            params.add(word.asString());
        }
        return params.size() == 5 ? List.of() : db.rows("SELECT m.id AS message_id, m.content_text, m.sender_id, "
                + "m.occurred_at_utc, p.display_name FROM wx_message m LEFT JOIN wx_member p ON p.account_id = m.account_id "
                + "AND p.wechat_id = m.sender_id WHERE m.deleted_at IS NULL AND m.account_id = ? "
                + "AND m.conversation_id = ? AND m.occurred_at_utc >= ? "
                + "AND COALESCE(m.sender_id, '') <> ? AND COALESCE(m.event_kind, '') <> 'HISTORY' AND NOT EXISTS (SELECT 1 "
                + "FROM subscription_run r WHERE r.subscription_id = ? AND r.message_id = m.id) AND " + any
                + " ORDER BY m.id LIMIT 50", params.toArray());
    }

    private void handle(Map<String, Object> item, Map<String, Object> hit, boolean file) {
        // 锁住提醒本身，停用后不再处理，也保证次数统计准确。
        Map<String, Object> current = db.one("SELECT enabled, max_runs_per_day FROM subscription WHERE id = ? FOR UPDATE",
                item.get("id"));
        if (current == null || !Db.flag(current, "enabled")) {
            return;
        }
        long today = Db.number(db.one("SELECT COUNT(*) AS total FROM subscription_run WHERE deleted_at IS NULL "
                + "AND subscription_id = ? "
                + "AND status <> 'SKIPPED' AND created_at >= ?", item.get("id"), LocalDate.now().atStartOfDay()), "total");
        if (today >= Db.number(current, "maxRunsPerDay")) {
            record(item, hit, "SKIPPED", "已达到每天次数上限，没有处理", null);
            return;
        }
        if (!file) {
            Object author = hit.get("displayName") != null ? hit.get("displayName") : hit.get("senderId");
            record(item, hit, "DONE", MessageTime.toLocal((LocalDateTime) hit.get("occurredAtUtc")) + " "
                    + (author == null ? "未知发言人" : author) + "：" + Inputs.cut((String) hit.get("contentText"), 2000), null);
            return;
        }
        JsonNode params = db.parse(item.get("paramsJson"));
        JsonNode diff = db.parse(db.json(knowledge.compare(Db.number(hit, "beforeId"), Db.number(hit, "versionId"),
                params.path("keyColumn").asString(null))));
        String text = describe((String) hit.get("title"), diff);
        Long draft = null;
        if (params.path("draft").asBoolean(false) && diff.path("total").asInt() > 0) {
            String key = Db.hash("subscription:" + item.get("id") + ":message:" + hit.get("messageId"));
            outbox.createReply(Db.number(item, "groupId"), Db.number(hit, "messageId"), text + "\n请确认以上变化。", key,
                    "自动提醒", false);
            draft = Db.number(db.one("SELECT id FROM wx_outbox WHERE delivery_key = ?", key), "id");
        }
        record(item, hit, "DONE", text, draft);
    }

    /** 由程序整理差异，不经过模型，数值与单元格一致。 */
    static String describe(String title, JsonNode diff) {
        int total = diff.path("total").asInt();
        if (total == 0) {
            return "《" + title + "》与上一版相比，表格内容没有变化。";
        }
        StringBuilder text = new StringBuilder("《" + title + "》与上一版相比有 " + total + " 处变化：");
        int shown = 0;
        for (JsonNode change : diff.path("changes")) {
            if (++shown > 15) {
                text.append("\n……其余 ").append(total - 15).append(" 处请在后台查看。");
                break;
            }
            String key = change.path("key").asString("");
            text.append("\n").append(switch (change.path("type").asString("")) {
                case "ADDED" -> "新增 " + key;
                case "REMOVED" -> "移除 " + key;
                case "FORMULA" -> key + " " + change.path("column").asString("") + "：公式有变化";
                default -> key + " " + change.path("column").asString("") + "：" + value(change.path("before")) + " → "
                        + value(change.path("after"));
            });
        }
        return Inputs.cut(text.toString(), 3000);
    }

    private static String value(JsonNode cell) {
        String value = cell.path("value").asString("");
        return value.isEmpty() ? "空" : Inputs.cut(value, 100);
    }

    private void record(Map<String, Object> item, Map<String, Object> hit, String status, String output, Long outboxId) {
        db.update("INSERT IGNORE INTO subscription_run (subscription_id, message_id, status, output, outbox_id, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?)", item.get("id"), hit.get("messageId"), status, Inputs.cut(output, 5000),
                outboxId, LocalDateTime.now());
    }
}
