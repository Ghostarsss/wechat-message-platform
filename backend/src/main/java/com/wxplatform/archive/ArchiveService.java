package com.wxplatform.archive;

import com.wxplatform.common.Actor;
import com.wxplatform.common.ApiException;
import com.wxplatform.common.Db;
import com.wxplatform.common.Inputs;
import com.wxplatform.group.GroupService;
import com.wxplatform.media.AttachmentService;
import com.wxplatform.message.MessageTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Deletes archived messages of registered groups, either by retention period
 * or on request. Rows are deleted in a transaction that also queues their
 * files; the files are removed afterwards, so a failed file deletion is
 * retried and a rolled back transaction loses nothing.
 */
@Service
public class ArchiveService {

    private static final Logger log = LoggerFactory.getLogger(ArchiveService.class);
    private static final int BATCH = 500;
    private static final int MAX_BATCHES = 40;

    private final Db db;
    private final GroupService groups;
    private final AttachmentService attachments;
    private final TransactionTemplate transaction;

    public ArchiveService(Db db, GroupService groups, AttachmentService attachments,
                          TransactionTemplate transaction) {
        this.db = db;
        this.groups = groups;
        this.attachments = attachments;
        this.transaction = transaction;
    }

    @Transactional
    public void setRetention(long groupId, Integer days) {
        groups.lock(groupId);
        db.update("UPDATE wx_group SET retention_days = ? WHERE id = ?", days, groupId);
        db.audit("group_retention_changed", Actor.name(), Db.map("groupId", groupId, "retentionDays", days));
    }

    /** What a purge would delete now. */
    public Map<String, Object> purgePlan(long groupId) {
        Map<String, Object> group = groups.require(groupId);
        long through = Db.number(db.one("SELECT COALESCE(MAX(id), 0) AS through_id "
                + "FROM wx_message WHERE deleted_at IS NULL AND account_id = ? AND conversation_id = ?",
                group.get("accountId"), group.get("conversationId")), "throughId");
        return plan(group, through);
    }

    /**
     * Delete the previewed messages. Messages that arrived after the preview
     * have a higher id and are kept.
     */
    @Transactional
    public Map<String, Object> purge(long groupId, long throughId, String planToken) {
        Map<String, Object> group = groups.lock(groupId);
        Map<String, Object> plan = plan(group, throughId);
        if (!plan.get("planToken").equals(planToken)) {
            throw ApiException.conflict("归档内容已变化，请重新预览后再确认");
        }
        // Raised first so that no path stores these positions again.
        Map<String, Object> last = db.one("SELECT COALESCE(MAX(position), 0) AS position, "
                + "MAX(occurred_at_utc) AS occurred FROM wx_message "
                + "WHERE deleted_at IS NULL AND account_id = ? AND conversation_id = ? AND id <= ?",
                group.get("accountId"), group.get("conversationId"), throughId);
        db.update("UPDATE wx_group SET purge_before_position = GREATEST(purge_before_position, ?), "
                        + "purge_before_utc = CASE WHEN purge_before_utc IS NULL OR purge_before_utc < ? "
                        + "THEN ? ELSE purge_before_utc END WHERE id = ?",
                last.get("position"), last.get("occurred"), last.get("occurred"), groupId);
        delete("account_id = ? AND conversation_id = ? AND id <= ?",
                group.get("accountId"), group.get("conversationId"), throughId);
        db.audit("group_archive_purged", Actor.name(), Db.map("groupId", groupId,
                "throughId", throughId, "messageCount", plan.get("messageCount"),
                "attachmentCount", plan.get("attachmentCount")));
        return plan;
    }

    private Map<String, Object> plan(Map<String, Object> group, long through) {
        Object account = group.get("accountId");
        Object conversation = group.get("conversationId");
        long messages = Db.number(db.one("SELECT COUNT(*) AS total FROM wx_message "
                + "WHERE deleted_at IS NULL AND account_id = ? AND conversation_id = ? AND id <= ?",
                account, conversation, through), "total");
        Map<String, Object> files = db.one("SELECT COUNT(*) AS total, "
                + "COALESCE(SUM(CASE WHEN a.storage_path IS NOT NULL THEN a.size_bytes ELSE 0 END), 0) "
                + "AS total_bytes FROM wx_attachment a JOIN wx_message m ON m.id = a.message_id "
                + "WHERE a.deleted_at IS NULL AND m.deleted_at IS NULL "
                + "AND m.account_id = ? AND m.conversation_id = ? AND m.id <= ?",
                account, conversation, through);
        long attachmentCount = Db.number(files, "total");
        long bytes = Db.number(files, "totalBytes");
        String token = Db.hash(group.get("id") + ":" + through + ":" + messages + ":"
                + attachmentCount + ":" + bytes);
        return Db.map("groupId", group.get("id"), "displayName", group.get("displayName"),
                "throughId", through, "messageCount", messages,
                "attachmentCount", attachmentCount, "storedBytes", bytes, "planToken", token);
    }

    @Scheduled(initialDelayString = "${app.worker-initial-delay-ms:5000}", fixedDelay = 3_600_000)
    public void expire() {
        for (Map<String, Object> group : db.rows(
                "SELECT id FROM wx_group WHERE retention_days IS NOT NULL ORDER BY id")) {
            long groupId = Db.number(group, "id");
            int total = 0;
            try {
                for (int batch = 0; batch < MAX_BATCHES; batch++) {
                    Integer count = transaction.execute(status -> expireBatch(groupId));
                    total += count == null ? 0 : count;
                    if (count == null || count < BATCH) {
                        break;
                    }
                }
            } catch (RuntimeException e) {
                log.error("retention cleanup failed for group {}", groupId, e);
            }
            if (total > 0) {
                db.audit("retention_expired", "保留期任务", Db.map("groupId", groupId, "messageCount", total));
            }
        }
    }

    private int expireBatch(long groupId) {
        Map<String, Object> group = groups.lock(groupId);
        if (group.get("retentionDays") == null) {
            return 0;
        }
        LocalDateTime cutoff = MessageTime.toUtc(
                LocalDateTime.now().minusDays(Db.number(group, "retentionDays")));
        Object[] ids = db.rows("SELECT id FROM wx_message WHERE deleted_at IS NULL AND account_id = ? AND conversation_id = ? "
                        + "AND occurred_at_utc < ? ORDER BY id LIMIT " + BATCH,
                group.get("accountId"), group.get("conversationId"), cutoff)
                .stream().map(row -> row.get("id")).toArray();
        if (ids.length > 0) {
            delete("id IN (" + String.join(",", Collections.nCopies(ids.length, "?")) + ")", ids);
        }
        return ids.length;
    }

    /** 删除指定的消息及其附件，在调用方的事务中执行。 */
    public void deleteMessages(List<Long> ids) {
        if (!ids.isEmpty()) {
            delete("id IN (" + String.join(",", Collections.nCopies(ids.size(), "?")) + ")", ids.toArray());
        }
    }

    /** Queue the files, then delete attachments and messages; other rows cascade. */
    private void delete(String condition, Object... params) {
        // 物理清理不碰已软删除的行：软删除靠数据库恢复，清理归档不能把它们一并抹掉。
        String selected = "(SELECT id FROM wx_message WHERE deleted_at IS NULL AND (" + condition + "))";
        LocalDateTime now = LocalDateTime.now();
        Object[] withTimes = new Object[params.length + 2];
        withTimes[0] = now;
        withTimes[1] = now;
        System.arraycopy(params, 0, withTimes, 2, params.length);
        db.update("INSERT INTO wx_file_deletion (storage_path, attempt_count, next_attempt_at, created_at) "
                + "SELECT storage_path, 0, CAST(? AS DATETIME), CAST(? AS DATETIME) FROM wx_attachment "
                + "WHERE deleted_at IS NULL AND storage_path IS NOT NULL AND message_id IN " + selected, withTimes);
        // 清理后，检索目录和各处保存的原文快照也不再保留内容。
        db.update("INSERT INTO search_change (object_type, object_id) SELECT 'MESSAGE', id FROM wx_message WHERE "
                + "deleted_at IS NULL AND (" + condition + ")", params);
        db.update("INSERT INTO search_change (object_type, object_id) SELECT 'VERSION', id FROM kb_version "
                + "WHERE message_id IN " + selected, params);
        for (String table : List.of("outbox_evidence", "wiki_evidence")) {
            db.update("UPDATE " + table + " SET excerpt = '（原消息已清理）' WHERE kind = 'MESSAGE' AND object_id IN "
                    + selected, params);
            db.update("UPDATE " + table + " SET excerpt = '（原文件已清理）' WHERE kind = 'BLOCK' AND object_id IN "
                    + "(SELECT b.id FROM kb_block b JOIN kb_version v ON v.id = b.version_id WHERE v.message_id IN "
                    + selected + ")", params);
        }
        db.update("DELETE FROM wx_attachment WHERE deleted_at IS NULL AND message_id IN " + selected, params);
        db.update("DELETE FROM wx_message WHERE deleted_at IS NULL AND (" + condition + ")", params);
    }

    public Map<String, Object> fileDeletions() {
        return db.one("SELECT COUNT(*) AS pending, "
                + "COALESCE(SUM(CASE WHEN attempt_count > 0 THEN 1 ELSE 0 END), 0) AS failed "
                + "FROM wx_file_deletion");
    }

    @Scheduled(initialDelayString = "${app.worker-initial-delay-ms:5000}", fixedDelay = 60_000)
    public void deleteFiles() {
        List<Map<String, Object>> jobs = db.rows("SELECT id, storage_path, attempt_count "
                + "FROM wx_file_deletion WHERE next_attempt_at <= ? ORDER BY id LIMIT 500", LocalDateTime.now());
        if (jobs.isEmpty()) {
            return;
        }
        // Never remove a file that an existing attachment still uses.
        // 软删除的附件也算在用：文件要保留到数据库恢复时还能下载。
        Set<Object> used = db.rows("SELECT storage_path FROM wx_attachment WHERE storage_path IN ("
                        + String.join(",", Collections.nCopies(jobs.size(), "?")) + ")",
                jobs.stream().map(job -> job.get("storagePath")).toArray())
                .stream().map(row -> row.get("storagePath")).collect(Collectors.toSet());
        for (Map<String, Object> job : jobs) {
            String stored = (String) job.get("storagePath");
            try {
                if (!used.contains(stored)) {
                    Path file = attachments.resolveStoredPath(stored);
                    if (file != null) {
                        Files.deleteIfExists(file);
                    }
                }
                db.update("DELETE FROM wx_file_deletion WHERE id = ?", job.get("id"));
            } catch (IOException | RuntimeException e) {
                long attempt = Db.number(job, "attemptCount") + 1;
                log.warn("cannot delete attachment file {} (attempt {}): {}", stored, attempt, e.toString());
                db.update("UPDATE wx_file_deletion SET attempt_count = ?, next_attempt_at = ?, "
                                + "last_error = ? WHERE id = ?",
                        attempt, LocalDateTime.now().plusSeconds(60L << Math.min(attempt, 10)),
                        Inputs.cut(e.toString(), 500), job.get("id"));
            }
        }
    }
}
