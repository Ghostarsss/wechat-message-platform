package com.wxplatform.archive;

import com.wxplatform.common.Actor;
import com.wxplatform.common.Db;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 清空全部消息（软删除）。一个事务内给消息及关联行写 deleted_at，
 * 不物理删行、不删附件文件，之后的新消息照常入库。
 *
 * <p>取舍：
 * <ul>
 *   <li>wx_message / wx_attachment / wx_message_project / wx_ai_reply_job /
 *       wx_quarantine / import_message / subscription_run：全部软删除。
 *       隔离区保留原始事件，只是列表不显示、不能重新处理。</li>
 *   <li>wx_outbox：只软删除回应某条消息且尚未发出的（待审核、待发送、失败、已驳回）。
 *       管理员手工写的草稿（没有来源消息）保留；发送中和已发出的保留，
 *       否则发送结果跟踪会断，时间线里平台已发出的消息也仍可见。</li>
 *   <li>kb_version：只软删除群文件版本（有来源消息的）；kb_block 靠版本过滤，
 *       管理员上传的资料不受影响。</li>
 *   <li>outbox_evidence / wiki_evidence：与 ArchiveService 物理清理一致，
 *       把引用已删消息和群文件片段的摘录改成占位文字。这一步不可恢复。</li>
 *   <li>search_change：插入 MESSAGE / VERSION 变更，检索同步时把索引条目移除。</li>
 *   <li>wx_report 日报、wx_cursor 游标、群/项目/成员/设置/审计：保留。
 *       日报是生成物，正文可能概括已删消息，没有逐条引用可摘除；
 *       游标保留才能保证已清空的位置重投递时不复活。</li>
 * </ul>
 *
 * <p>恢复只能由数据库操作：把相应表的 deleted_at 改回 NULL。
 * 重复调用返回各表 0，不报错。
 */
@Service
public class MessageClearService {

    /** 已软删除的消息集合，关联表清扫时共用。 */
    private static final String DELETED_MESSAGES =
            "(SELECT id FROM wx_message WHERE deleted_at IS NOT NULL)";

    private final Db db;

    public MessageClearService(Db db) {
        this.db = db;
    }

    @Transactional
    public Map<String, Object> clear() {
        LocalDateTime now = LocalDateTime.now();
        Map<String, Object> counts = new LinkedHashMap<>();

        // 先登记检索变更：此时还能用“未删除”圈定本次要删的对象，
        // 重复调用不会重复登记。同步时回查不到未删除行，索引条目被移除。
        counts.put("searchChanges", db.update(
                "INSERT INTO search_change (object_type, object_id) "
                        + "SELECT 'MESSAGE', id FROM wx_message WHERE deleted_at IS NULL")
                + db.update("INSERT INTO search_change (object_type, object_id) "
                        + "SELECT 'VERSION', id FROM kb_version "
                        + "WHERE deleted_at IS NULL AND message_id IN "
                        + "(SELECT id FROM wx_message WHERE deleted_at IS NULL)"));

        counts.put("messages", db.update(
                "UPDATE wx_message SET deleted_at = ? WHERE deleted_at IS NULL", now));

        // 关联表按“指向已软删除消息”清扫：本次删除的和以前漏标的都会补上，
        // 已标记的不重复计数。清空期间刚入库的新消息不在集合里，不受影响。
        counts.put("attachments", mark("wx_attachment", now));
        counts.put("messageProjects", mark("wx_message_project", now));
        counts.put("aiReplyJobs", mark("wx_ai_reply_job", now));
        counts.put("outbox", db.update(
                "UPDATE wx_outbox SET deleted_at = ? WHERE deleted_at IS NULL "
                        + "AND source_message_id IN " + DELETED_MESSAGES + " "
                        + "AND status IN ('pending_review', 'approved', 'failed', 'rejected')", now));
        counts.put("quarantine", db.update(
                "UPDATE wx_quarantine SET deleted_at = ? WHERE deleted_at IS NULL", now));
        counts.put("importMessages", mark("import_message", now));
        counts.put("knowledgeVersions", mark("kb_version", now));
        counts.put("subscriptionRuns", mark("subscription_run", now));

        // 证据摘录与物理清理一致地抹掉原文，只留占位文字；已抹过的不重复计数。
        int evidence = 0;
        for (String table : List.of("outbox_evidence", "wiki_evidence")) {
            evidence += db.update("UPDATE " + table
                    + " SET excerpt = '（原消息已清理）' WHERE kind = 'MESSAGE' "
                    + "AND excerpt <> '（原消息已清理）' AND object_id IN " + DELETED_MESSAGES);
            evidence += db.update("UPDATE " + table
                    + " SET excerpt = '（原文件已清理）' WHERE kind = 'BLOCK' "
                    + "AND excerpt <> '（原文件已清理）' AND object_id IN "
                    + "(SELECT b.id FROM kb_block b JOIN kb_version v ON v.id = b.version_id "
                    + "WHERE v.message_id IN " + DELETED_MESSAGES + ")");
        }
        counts.put("evidenceExcerpts", evidence);

        db.audit("messages_cleared", Actor.name(), counts);
        Map<String, Object> result = new LinkedHashMap<>(counts);
        result.put("clearedAt", now.toString());
        return result;
    }

    /** 给指向已软删除消息、且尚未标记的行写 deleted_at，返回条数。 */
    private int mark(String table, LocalDateTime now) {
        return db.update("UPDATE " + table + " SET deleted_at = ? WHERE deleted_at IS NULL "
                + "AND message_id IN " + DELETED_MESSAGES, now);
    }
}
