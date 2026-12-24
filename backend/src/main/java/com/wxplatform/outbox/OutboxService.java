package com.wxplatform.outbox;

import com.fasterxml.jackson.databind.JsonNode;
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
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Messages waiting for review and delivery.
 *
 * <pre>
 * pending_review -> approved -> sent
 *                -> rejected -> failed   (WeRC refused it, nothing was sent)
 *                            -> unknown  (WeRC cannot confirm the result)
 * </pre>
 *
 * Every item has a fixed delivery key that WeRC uses as the idempotency key.
 * Timeouts and restarts repeat the same key, so an item is sent at most once.
 */
@Service
public class OutboxService {

    private static final Logger log = LoggerFactory.getLogger(OutboxService.class);

    /** WeRC accepts 1 to 10000 UTF-8 bytes. */
    static final int MAX_BYTES = 10_000;
    private static final Set<String> ACCEPTED =
            Set.of("queued", "submitting", "server_accepted", "recipient_confirmed");
    private static final Set<String> NOT_SENT = Set.of("rejected", "canceled", "expired");
    private static final int MAX_RETRY_SECONDS = 300;

    private final Db db;
    private final GroupService groupService;

    public OutboxService(Db db, GroupService groupService) {
        this.db = db;
        this.groupService = groupService;
    }

    /** A message ready to be posted to WeRC POST /api/v1/messages/send-text. */
    public record Delivery(long id, String deliveryKey, String requestBody) {
    }

    public List<Map<String, Object>> list() {
        return db.rows("SELECT o.id, o.group_id, o.project_id, o.body, o.status, o.created_by, "
                + "o.created_at, o.reviewed_by, o.reviewed_at, o.review_note, o.attempt_count, "
                + "o.next_attempt_at, o.delivery_note, o.delivered_at, "
                + "g.display_name AS group_name, g.collection_enabled AS group_enabled, "
                + "p.name AS project_name FROM wx_outbox o JOIN wx_group g ON g.id = o.group_id "
                + "LEFT JOIN wx_project p ON p.id = o.project_id "
                + "ORDER BY CASE o.status WHEN 'pending_review' THEN 0 WHEN 'approved' THEN 1 "
                + "WHEN 'unknown' THEN 2 ELSE 3 END, o.id DESC LIMIT 200");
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

    /** Add a generated message. Approved ones are sent without review. */
    @Transactional
    public void createGenerated(long groupId, String body, String deliveryKey, String actor,
                                boolean approved) {
        checkBody(body);
        LocalDateTime now = LocalDateTime.now();
        db.insert("INSERT INTO wx_outbox (group_id, body, status, delivery_key, attempt_count, "
                        + "next_attempt_at, created_by, created_at, reviewed_by, reviewed_at, review_note) "
                        + "VALUES (?, ?, ?, ?, 0, ?, ?, ?, ?, ?, ?)",
                groupId, body, approved ? "approved" : "pending_review", deliveryKey, now, actor, now,
                approved ? actor : null, approved ? now : null, approved ? "按 AI 设置自动批准" : null);
    }

    @Transactional
    public void review(long itemId, boolean approve, String note) {
        int changed = db.update("UPDATE wx_outbox SET status = ?, reviewed_by = ?, reviewed_at = ?, "
                        + "review_note = ?, next_attempt_at = ? WHERE id = ? AND status = 'pending_review'",
                approve ? "approved" : "rejected", Actor.name(), LocalDateTime.now(), note,
                LocalDateTime.now(), itemId);
        if (changed != 1) {
            throw ApiException.conflict("记录不存在或已经审核");
        }
        db.audit(approve ? "outbox_approved" : "outbox_rejected", Actor.name(), Db.map("outboxId", itemId));
    }

    /** Deliver a failed or unconfirmed item again with its original key. */
    @Transactional
    public void retry(long itemId) {
        int changed = db.update("UPDATE wx_outbox SET status = 'approved', attempt_count = 0, "
                        + "next_attempt_at = ? WHERE id = ? AND status IN ('failed', 'unknown')",
                LocalDateTime.now(), itemId);
        if (changed != 1) {
            throw ApiException.conflict("只有发送失败或结果未知的消息可以重试");
        }
        db.audit("outbox_retried", Actor.name(), Db.map("outboxId", itemId));
    }

    /** Next approved item of an account, or null. Paused groups are held back. */
    public Delivery next(String accountId) {
        Map<String, Object> item = db.one("SELECT o.id, o.body, o.delivery_key, g.account_id, "
                + "g.conversation_id FROM wx_outbox o JOIN wx_group g ON g.id = o.group_id "
                + "WHERE o.status = 'approved' AND o.next_attempt_at <= ? AND g.account_id = ? "
                + "AND g.collection_enabled = ? ORDER BY o.id LIMIT 1",
                LocalDateTime.now(), accountId, true);
        if (item == null) {
            return null;
        }
        String request = db.json(Db.map("account_id", item.get("accountId"),
                "username", item.get("conversationId"), "text", item.get("body"), "wait_seconds", 0));
        return new Delivery(Db.number(item, "id"), (String) item.get("deliveryKey"), request);
    }

    /**
     * Record WeRC's answer to a delivery attempt.
     *
     * @param httpStatus WeRC HTTP status, or 0 when WeRC could not be reached
     */
    @Transactional
    public void report(long itemId, String accountId, int httpStatus, String responseBody) {
        Map<String, Object> item = db.one("SELECT o.status, o.attempt_count FROM wx_outbox o "
                + "JOIN wx_group g ON g.id = o.group_id WHERE o.id = ? AND g.account_id = ?",
                itemId, accountId);
        if (item == null) {
            throw ApiException.notFound("发送记录与账号不匹配");
        }
        if (!"approved".equals(item.get("status"))) {
            return;
        }
        JsonNode response = db.parse(responseBody);
        if (httpStatus >= 200 && httpStatus < 300) {
            finish(itemId, response);
        } else if (isTemporary(httpStatus)) {
            int attempt = (int) Db.number(item, "attemptCount") + 1;
            long delay = Math.min(MAX_RETRY_SECONDS, 2L << Math.min(attempt, 10));
            db.update("UPDATE wx_outbox SET attempt_count = ?, next_attempt_at = ?, delivery_note = ? "
                            + "WHERE id = ? AND status = 'approved'",
                    attempt, LocalDateTime.now().plusSeconds(delay),
                    "暂时无法发送，会自动重试。" + reason(httpStatus, response), itemId);
        } else {
            update(itemId, "failed", null, "WeRC 拒绝发送。" + reason(httpStatus, response));
        }
    }

    private void finish(long itemId, JsonNode response) {
        String state = response.at("/data/state").asText("");
        String sendId = Inputs.cut(response.at("/data/metadata/id").asText(""), 128);
        if (ACCEPTED.contains(state)) {
            update(itemId, "sent", sendId, "recipient_confirmed".equals(state)
                    ? "WeRC 已确认接收端收到。"
                    : "WeRC 已受理（" + state + "），是否送达以微信为准。");
        } else if (NOT_SENT.contains(state)) {
            update(itemId, "failed", sendId, "WeRC 没有发送这条消息（" + state + "）。");
        } else if ("awaiting_approval".equals(state)) {
            update(itemId, "unknown", sendId, "WeRC 只创建了草稿。令牌缺少 messages:execute 权限，"
                    + "请在 WeRC 桌面端处理草稿，或更换令牌。");
        } else {
            update(itemId, "unknown", sendId, "WeRC 无法确认发送结果（"
                    + (state.isEmpty() ? "响应无法识别" : Inputs.cut(state, 60)) + "），请在微信中核实。");
        }
    }

    private void update(long itemId, String status, String sendId, String note) {
        db.update("UPDATE wx_outbox SET status = ?, werc_send_id = ?, delivery_note = ?, delivered_at = ? "
                        + "WHERE id = ? AND status = 'approved'",
                status, sendId, Inputs.cut(note, 1000), LocalDateTime.now(), itemId);
        log.info("outbox item {} finished with status {}", itemId, status);
    }

    /** 501 means this WeChat build cannot send, which retrying does not fix. */
    private static boolean isTemporary(int httpStatus) {
        return httpStatus <= 0 || httpStatus == 429 || (httpStatus >= 500 && httpStatus != 501);
    }

    private static String reason(int httpStatus, JsonNode response) {
        if (httpStatus <= 0) {
            return "无法连接 WeRC";
        }
        String message = response.at("/error/message").asText("");
        return "HTTP " + httpStatus + (message.isBlank() ? "" : "：" + Inputs.cut(message, 500));
    }

    public static void checkBody(String body) {
        Inputs.check(body.getBytes(StandardCharsets.UTF_8).length <= MAX_BYTES,
                "消息内容过长，最多约 3300 个汉字");
    }
}
