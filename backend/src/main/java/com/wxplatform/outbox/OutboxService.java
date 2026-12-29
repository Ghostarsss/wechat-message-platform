package com.wxplatform.outbox;

import tools.jackson.databind.JsonNode;
import com.wxplatform.ai.AiSettings;
import com.wxplatform.ai.AiSettingsService;
import com.wxplatform.common.Actor;
import com.wxplatform.common.ApiException;
import com.wxplatform.common.Db;
import com.wxplatform.common.Inputs;
import com.wxplatform.group.GroupService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Messages waiting for review and delivery.
 *
 * <pre>
 * pending_review -> approved -> sending -> submitted -> sent -> confirmed
 *                -> rejected            -> failed   (确定没有发出)
 *                                       -> unknown  (结果未知)
 * </pre>
 *
 * Every item has a fixed delivery key that WeRC uses as the idempotency key.
 * Timeouts and restarts repeat the same key, so an item is sent at most once.
 * 只有确定没有提交过，才会换新的发送键。
 */
@Service
public class OutboxService {

    private static final Logger log = LoggerFactory.getLogger(OutboxService.class);

    /** WeRC accepts 1 to 10000 UTF-8 bytes. */
    static final int MAX_BYTES = 10_000;
    private static final Set<String> NOT_SENT = Set.of("rejected", "canceled", "expired");
    private static final String NO_RESPONSE = "NO_RESPONSE";
    private static final int MAX_RETRY_SECONDS = 300;
    private static final int LEASE_SECONDS = 90;
    /** 回复批准后的有效时间。采集端离线太久时，不应再把旧回复发到群里。 */
    private static final int REPLY_VALID_MINUTES = 60;
    /** 提交后继续查询结果的最长时间。 */
    private static final int CHECK_HOURS = 24;

    private final Db db;
    private final GroupService groupService;
    private final AiSettingsService aiSettings;

    public OutboxService(Db db, GroupService groupService, AiSettingsService aiSettings) {
        this.db = db;
        this.groupService = groupService;
        this.aiSettings = aiSettings;
    }

    /**
     * 交给执行者的一次动作。
     *
     * @param epoch 回报结果时必须带回，过期的领取会被忽略
     * @param path  WeRC 接口路径，请求体原样提交
     */
    public record Delivery(long id, int epoch, String path, String deliveryKey, String requestBody) {
    }

    /** 已提交、需要查询结果的发送。unknown 时应先让 WeRC 主动回查。 */
    public record Check(long id, String operationId, boolean reconcile) {
    }

    public List<Map<String, Object>> list() {
        return db.rows("SELECT o.id, o.group_id, o.project_id, o.body, o.status, o.created_by, "
                + "o.created_at, o.reviewed_by, o.reviewed_at, o.review_note, o.attempt_count, "
                + "o.next_attempt_at, o.delivery_note, o.delivered_at, o.send_mode, o.draft_revision, "
                + "o.provider_state, o.expires_at, o.source_message_id, m.content_text AS source_text, "
                + "g.display_name AS group_name, g.collection_enabled AS group_enabled, "
                + "p.name AS project_name FROM wx_outbox o JOIN wx_group g ON g.id = o.group_id "
                + "LEFT JOIN wx_project p ON p.id = o.project_id "
                + "LEFT JOIN wx_message m ON m.id = o.source_message_id AND m.deleted_at IS NULL "
                + "WHERE o.deleted_at IS NULL "
                + "ORDER BY CASE o.status WHEN 'pending_review' THEN 0 WHEN 'approved' THEN 1 "
                + "WHEN 'sending' THEN 1 WHEN 'unknown' THEN 2 ELSE 3 END, o.id DESC LIMIT 200");
    }

    @Transactional
    public long createDraft(long groupId, Long projectId, String body) {
        checkBody(body);
        Map<String, Object> group = groupService.lock(groupId);
        Inputs.check(Db.flag(group, "collectionEnabled"), "这个群已暂停，不能创建待发送消息");
        if (projectId != null) {
            Inputs.check(db.exists("SELECT project_id FROM wx_group_project "
                    + "WHERE group_id = ? AND project_id = ?", groupId, projectId), "群没有关联这个项目");
        }
        LocalDateTime now = LocalDateTime.now();
        return db.insert("INSERT INTO wx_outbox (group_id, project_id, body, status, delivery_key, "
                        + "attempt_count, next_attempt_at, created_by, created_at) "
                        + "VALUES (?, ?, ?, 'pending_review', ?, 0, ?, ?, ?)",
                groupId, projectId, body, UUID.randomUUID().toString(), now, Actor.name(), now);
    }

    /** 加入一条针对某条消息的回复，用引用方式发送。Approved ones are sent without review. */
    @Transactional
    public void createReply(long groupId, long sourceMessageId, String body, String deliveryKey,
                            String actor, boolean approved) {
        checkBody(body);
        LocalDateTime now = LocalDateTime.now();
        db.insert("INSERT INTO wx_outbox (group_id, source_message_id, send_mode, body, status, delivery_key, "
                        + "attempt_count, next_attempt_at, created_by, created_at, reviewed_by, reviewed_at, "
                        + "review_note, approved_revision, approval_mode, expires_at) "
                        + "VALUES (?, ?, 'QUOTE', ?, ?, ?, 0, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                groupId, sourceMessageId, body, approved ? "approved" : "pending_review", deliveryKey,
                now, actor, now, approved ? actor : null, approved ? now : null,
                approved ? "按 AI 设置自动批准" : null, approved ? 1 : null, approved ? "AUTO" : null,
                approved ? now.plusMinutes(REPLY_VALID_MINUTES) : null);
    }

    /** 审核前修改正文。 */
    @Transactional
    public void edit(long itemId, int revision, String body) {
        checkBody(body);
        if (db.update("UPDATE wx_outbox SET body = ?, draft_revision = draft_revision + 1 "
                + "WHERE id = ? AND deleted_at IS NULL AND status = 'pending_review' AND draft_revision = ?", body, itemId, revision) != 1) {
            throw ApiException.conflict("内容已被修改或已经审核，请刷新后重试");
        }
        db.audit("outbox_edited", Actor.name(), Db.map("outboxId", itemId));
    }

    /** @param revision 审核人看到的正文版本，与当前版本不同则拒绝 */
    @Transactional
    public void review(long itemId, boolean approve, String note, int revision) {
        LocalDateTime now = LocalDateTime.now();
        int changed = db.update("UPDATE wx_outbox SET status = ?, reviewed_by = ?, reviewed_at = ?, "
                        + "review_note = ?, next_attempt_at = ?, approved_revision = ?, approval_mode = 'MANUAL', "
                        + "expires_at = CASE WHEN source_message_id IS NULL THEN NULL ELSE ? END "
                        + "WHERE id = ? AND deleted_at IS NULL AND status = 'pending_review' AND draft_revision = ?",
                approve ? "approved" : "rejected", Actor.name(), now, note, now, approve ? revision : null,
                now.plusMinutes(REPLY_VALID_MINUTES), itemId, revision);
        if (changed != 1) {
            throw ApiException.conflict("记录已修改或已经审核，请刷新后重试");
        }
        db.audit(approve ? "outbox_approved" : "outbox_rejected", Actor.name(), Db.map("outboxId", itemId));
    }

    /**
     * 再次发送。结果未知时沿用原发送键，WeRC 会返回原任务的状态，不会重复发送；
     * 只有 WeRC 明确没有提交时才换新键，否则只会一直得到旧的失败结果。
     */
    @Transactional
    public void retry(long itemId) {
        Map<String, Object> item = lock(itemId);
        boolean failed = "failed".equals(item.get("status"));
        if (!failed && !"unknown".equals(item.get("status"))) {
            throw ApiException.conflict("只有发送失败或结果未知的消息可以重试");
        }
        String key = failed && NOT_SENT.contains(String.valueOf(item.get("providerState")))
                ? UUID.randomUUID().toString() : (String) item.get("deliveryKey");
        requeue(itemId, (String) item.get("sendMode"), key);
        db.audit("outbox_retried", Actor.name(), Db.map("outboxId", itemId));
    }

    /** 引用方式被明确拒绝后，由管理员改用普通文字。结果未知时不允许，避免重复发送。 */
    @Transactional
    public void sendAsText(long itemId) {
        Map<String, Object> item = lock(itemId);
        if (!"QUOTE".equals(item.get("sendMode")) || !"failed".equals(item.get("status"))) {
            throw ApiException.conflict("只有确定没有发出的引用回复可以改用普通文字");
        }
        requeue(itemId, "TEXT", UUID.randomUUID().toString());
        db.audit("outbox_quote_downgraded", Actor.name(),
                Db.map("outboxId", itemId, "reason", item.get("providerState")));
    }

    private void requeue(long itemId, String mode, String key) {
        LocalDateTime now = LocalDateTime.now();
        db.update("UPDATE wx_outbox SET status = 'approved', send_mode = ?, delivery_key = ?, attempt_count = 0, "
                        + "check_count = 0, provider_state = NULL, next_attempt_at = ?, reviewed_by = ?, "
                        + "reviewed_at = ?, approved_revision = draft_revision, approval_mode = 'MANUAL', "
                        + "expires_at = CASE WHEN source_message_id IS NULL THEN NULL ELSE ? END WHERE id = ?",
                mode, key, now, Actor.name(), now, now.plusMinutes(REPLY_VALID_MINUTES), itemId);
    }

    private Map<String, Object> lock(long itemId) {
        Map<String, Object> item = db.one("SELECT * FROM wx_outbox WHERE id = ? AND deleted_at IS NULL FOR UPDATE", itemId);
        if (item == null) {
            throw ApiException.notFound("记录不存在");
        }
        return item;
    }

    /**
     * 领取一条已批准的消息，没有则返回 null。领取时重新核对群、审批、原消息和有效期。
     *
     * @param quoteSupported 旧采集端只会调用文字接口，不能领取引用回复
     */
    @Transactional
    public Delivery claim(String accountId, String owner, boolean quoteSupported) {
        LocalDateTime now = LocalDateTime.now();
        while (true) {
            Map<String, Object> item = db.one("SELECT o.*, g.account_id, g.conversation_id "
                            + "FROM wx_outbox o JOIN wx_group g ON g.id = o.group_id "
                            + "WHERE o.deleted_at IS NULL AND g.account_id = ? AND g.collection_enabled = ? "
                            + "AND ((o.status = 'approved' AND o.next_attempt_at <= ?) "
                            + "OR (o.status = 'sending' AND o.lease_until <= ?)) "
                            + (quoteSupported ? "" : "AND o.send_mode = 'TEXT' ")
                            + "ORDER BY o.id LIMIT 1 FOR UPDATE OF o SKIP LOCKED",
                    accountId, true, now, now);
            if (item == null) {
                return null;
            }
            long id = Db.number(item, "id");
            Map<String, Object> source = item.get("sourceMessageId") == null ? null
                    : db.one("SELECT position, native_message_id FROM wx_message WHERE id = ? AND deleted_at IS NULL",
                    item.get("sourceMessageId"));
            if (blocked(item, source, now)) {
                continue;
            }
            int epoch = (int) Db.number(item, "leaseEpoch") + 1;
            db.update("UPDATE wx_outbox SET status = 'sending', lease_owner = ?, lease_until = ?, "
                    + "lease_epoch = ? WHERE id = ?", owner, now.plusSeconds(LEASE_SECONDS), epoch, id);
            return delivery(item, source, epoch);
        }
    }

    /** 条件不再满足时停止发送，并说明原因。 */
    private boolean blocked(Map<String, Object> item, Map<String, Object> source, LocalDateTime now) {
        String reason = null;
        boolean review = false;
        if (item.get("expiresAt") != null && now.isAfter((LocalDateTime) item.get("expiresAt"))) {
            reason = "超过有效时间仍未发出，已停止。需要时可以重试。";
        } else if (item.get("sourceMessageId") != null && source == null) {
            reason = "要回应的消息已被清理，已停止发送。";
        } else if (item.get("approvedRevision") == null
                || Db.number(item, "approvedRevision") != Db.number(item, "draftRevision")) {
            reason = "内容在审核后有变化，需要重新审核。";
            review = true;
        } else if ("AUTO".equals(item.get("approvalMode"))) {
            AiSettings settings = aiSettings.current();
            if (settings.requireApproval() || !settings.canReply()) {
                reason = "AI 回复设置已改为需要审核或已关闭。";
                review = true;
            }
        }
        if (reason == null) {
            return false;
        }
        // 之前的尝试可能已经提交，不能说没有发出，也不能退回重新审核。
        boolean uncertain = "sending".equals(item.get("status")) || NO_RESPONSE.equals(item.get("providerState"));
        db.update("UPDATE wx_outbox SET status = ?, delivery_note = ?, lease_until = NULL, "
                        + "approved_revision = NULL WHERE id = ?",
                uncertain ? "unknown" : review ? "pending_review" : "failed",
                uncertain ? "上次发送没有得到答复，请在微信中核实。" + reason : reason, item.get("id"));
        return true;
    }

    private Delivery delivery(Map<String, Object> item, Map<String, Object> source, int epoch) {
        String key = (String) item.get("deliveryKey");
        if (!"QUOTE".equals(item.get("sendMode"))) {
            return new Delivery(Db.number(item, "id"), epoch, "/api/v1/messages/send-text", key,
                    db.json(Db.map("account_id", item.get("accountId"),
                            "username", item.get("conversationId"), "text", item.get("body"), "wait_seconds", 0)));
        }
        // 引用的是本次要回应的消息自身的完整 ID，不是它内部引用的上一条。
        Map<String, Object> message = Db.map("username", item.get("conversationId"),
                "position", source.get("position"), "text", item.get("body"), "idempotency_key", key);
        if (source.get("nativeMessageId") != null) {
            message.put("server_id", source.get("nativeMessageId"));
        }
        return new Delivery(Db.number(item, "id"), epoch, "/api/v1/messages/send/quote", key,
                db.json(Db.map("account_id", item.get("accountId"), "message", message)));
    }

    /**
     * Record WeRC's answer to a delivery attempt.
     *
     * @param epoch      领取时得到的编号；旧采集端没有，传 null
     * @param httpStatus WeRC HTTP status, or 0 when WeRC could not be reached
     */
    @Transactional
    public void report(long itemId, String accountId, Integer epoch, int httpStatus, String responseBody) {
        Map<String, Object> item = item(itemId, accountId);
        if (!"sending".equals(item.get("status"))
                || (epoch != null && epoch != Db.number(item, "leaseEpoch"))) {
            return;
        }
        JsonNode response = db.parse(responseBody);
        if (httpStatus >= 200 && httpStatus < 300) {
            finish(itemId, response);
            return;
        }
        String code = Inputs.cut(response.at("/error/code").asString(""), 64);
        if (isTemporary(httpStatus)) {
            int attempt = (int) Db.number(item, "attemptCount") + 1;
            long delay = Math.min(MAX_RETRY_SECONDS, 2L << Math.min(attempt, 10));
            boolean notCreated = httpStatus == 429 || code.startsWith("QUOTE_SOURCE_");
            db.update("UPDATE wx_outbox SET status = 'approved', lease_until = NULL, attempt_count = ?, "
                            + "next_attempt_at = ?, provider_state = CASE WHEN ? THEN provider_state ELSE ? END, "
                            + "delivery_note = ? WHERE id = ?",
                    attempt, LocalDateTime.now().plusSeconds(delay), notCreated, NO_RESPONSE,
                    "暂时无法发送，会自动重试。" + reason(httpStatus, response), itemId);
        } else {
            update(itemId, "failed", null, code.isEmpty() ? "HTTP_" + httpStatus : code,
                    "WeRC 拒绝发送。" + reason(httpStatus, response));
        }
    }

    /** 需要查询结果的发送，每次最多 20 条。返回后会推迟下一次查询时间。 */
    @Transactional
    public List<Check> checks(String accountId) {
        LocalDateTime now = LocalDateTime.now();
        List<Check> result = new ArrayList<>();
        for (Map<String, Object> item : db.rows("SELECT o.id, o.werc_send_id, o.status, o.check_count "
                        + "FROM wx_outbox o JOIN wx_group g ON g.id = o.group_id WHERE o.deleted_at IS NULL AND g.account_id = ? "
                        + "AND o.status IN ('submitted', 'sent', 'unknown') AND o.werc_send_id <> '' "
                        + "AND o.next_attempt_at <= ? AND o.delivered_at > ? ORDER BY o.next_attempt_at "
                        + "LIMIT 20 FOR UPDATE OF o SKIP LOCKED",
                accountId, now, now.minusHours(CHECK_HOURS))) {
            int count = (int) Db.number(item, "checkCount") + 1;
            db.update("UPDATE wx_outbox SET check_count = ?, last_checked_at = ?, next_attempt_at = ? WHERE id = ?",
                    count, now, now.plusSeconds(Math.min(1800, 5L << Math.min(count, 9))), item.get("id"));
            result.add(new Check(Db.number(item, "id"), (String) item.get("wercSendId"),
                    "unknown".equals(item.get("status"))));
        }
        return result;
    }

    /** 查询失败时保留原状态，等待下一次查询。 */
    @Transactional
    public void reportCheck(long itemId, String accountId, int httpStatus, String responseBody) {
        Map<String, Object> item = item(itemId, accountId);
        JsonNode response = db.parse(responseBody);
        if (httpStatus >= 200 && httpStatus < 300 && response.at("/data/state").isString()
                && item.get("wercSendId").equals(response.at("/data/metadata/id").asString())
                && Set.of("submitted", "sent", "unknown").contains(String.valueOf(item.get("status")))) {
            finish(itemId, response);
        }
    }

    private Map<String, Object> item(long itemId, String accountId) {
        Map<String, Object> item = db.one("SELECT o.status, o.attempt_count, o.lease_epoch, o.werc_send_id "
                + "FROM wx_outbox o JOIN wx_group g ON g.id = o.group_id "
                + "WHERE o.id = ? AND g.account_id = ? FOR UPDATE OF o", itemId, accountId);
        if (item == null) {
            throw ApiException.notFound("发送记录与账号不匹配");
        }
        return item;
    }

    private void finish(long itemId, JsonNode response) {
        String state = Inputs.cut(response.at("/data/state").asString(""), 64);
        String error = Inputs.cut(response.at("/data/error_code").asString(""), 64);
        String sendId = Inputs.cut(response.at("/data/metadata/id").asString(""), 128);
        switch (state) {
            case "queued", "submitting" -> update(itemId, "submitted", sendId, state,
                    "桌面端已接受，正在排队提交给微信。");
            case "server_accepted" -> update(itemId, "sent", sendId, state,
                    "微信服务端已受理，接收端尚未确认。");
            case "recipient_confirmed" -> update(itemId, "confirmed", sendId, state, "接收端已确认收到。");
            case "rejected", "canceled", "expired" -> update(itemId, "failed", sendId, state,
                    "WeRC 没有发送这条消息（" + (error.isEmpty() ? state : error) + "）。");
            case "awaiting_approval" -> update(itemId, "unknown", sendId, state,
                    "WeRC 只创建了草稿。令牌缺少 messages:execute 权限，请在 WeRC 桌面端处理草稿，或更换令牌。");
            default -> update(itemId, "unknown", sendId, state.isEmpty() ? NO_RESPONSE : state,
                    "WeRC 无法确认发送结果（" + (state.isEmpty() ? "响应无法识别" : state) + "），请在微信中核实。");
        }
    }

    private void update(long itemId, String status, String sendId, String state, String note) {
        LocalDateTime now = LocalDateTime.now();
        int changed = db.update("UPDATE wx_outbox SET status = ?, werc_send_id = COALESCE(?, werc_send_id), "
                        + "provider_state = ?, delivery_note = ?, lease_until = NULL, "
                        + "next_attempt_at = CASE WHEN delivered_at IS NULL THEN ? ELSE next_attempt_at END, "
                        + "delivered_at = COALESCE(delivered_at, ?) "
                        + "WHERE id = ? AND (status <> ? OR provider_state IS NULL OR provider_state <> ?)",
                status, sendId, state, Inputs.cut(note, 1000), now.plusSeconds(3), now, itemId, status, state);
        if (changed > 0) {
            log.info("outbox item {} is now {}", itemId, status);
        }
    }

    /** 501 means this WeChat build cannot send, which retrying does not fix. */
    private static boolean isTemporary(int httpStatus) {
        return httpStatus <= 0 || httpStatus == 429 || (httpStatus >= 500 && httpStatus != 501);
    }

    private static String reason(int httpStatus, JsonNode response) {
        if (httpStatus <= 0) {
            return "没有收到 WeRC 的答复";
        }
        String message = response.at("/error/message").asString("");
        return "HTTP " + httpStatus + (message.isBlank() ? "" : "：" + Inputs.cut(message, 500));
    }

    public static void checkBody(String body) {
        Inputs.check(body.getBytes(StandardCharsets.UTF_8).length <= MAX_BYTES,
                "消息内容过长，最多约 3300 个汉字");
    }
}
