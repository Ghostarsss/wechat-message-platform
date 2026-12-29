package com.wxplatform.retrieval;

import com.wxplatform.common.Db;
import com.wxplatform.common.Inputs;
import com.wxplatform.message.MessageTime;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 从数据库读取来源，每次都按当前的群、资料版本和有效期重新核对。
 * 检索结果只是线索，通不过这里的核对就不能显示或交给模型。
 */
@Component
public class SourceReader {

    /** 资料当前可用：群文件取最新一版，其他资料取已发布且在有效期内的版本。 */
    static final String CURRENT_BLOCK = "((d.category = 'GROUP_FILE' AND NOT EXISTS (SELECT 1 FROM kb_version n "
            + "WHERE n.document_id = v.document_id AND n.version_no > v.version_no AND n.deleted_at IS NULL)) "
            + "OR (v.status = 'PUBLISHED' AND (v.valid_from IS NULL OR v.valid_from <= ?) "
            + "AND (v.valid_until IS NULL OR v.valid_until > ?)))";

    private final Db db;

    public SourceReader(Db db) {
        this.db = db;
    }

    /** @param groupId 用于回复哪个群；null 表示管理员在后台查看。不可用时返回 null */
    public Evidence read(String kind, long id, Long groupId) {
        return switch (kind) {
            case "MESSAGE" -> message(id, groupId);
            case "BLOCK" -> block(id, groupId);
            case "CLAIM" -> claim(id, groupId);
            case "LINE" -> groupId == null ? line(id) : null;
            case "MAIL" -> groupId == null ? mail(id) : null;
            default -> null;
        };
    }

    private Evidence message(long id, Long groupId) {
        Map<String, Object> row = db.one("SELECT m.id, m.content_text, m.sender_id, m.occurred_at_utc, "
                        + "m.processing_status, p.display_name, g.id AS group_id, g.display_name AS group_name "
                        + "FROM wx_message m JOIN wx_group g ON g.account_id = m.account_id "
                        + "AND g.conversation_id = m.conversation_id LEFT JOIN wx_member p "
                        + "ON p.account_id = m.account_id AND p.wechat_id = m.sender_id "
                        + "WHERE m.id = ? AND m.deleted_at IS NULL AND m.content_text IS NOT NULL", id);
        // 导出前在本机改过的记录不能作为对外依据。
        if (row == null || groupId != null && (Db.number(row, "groupId") != groupId
                || "CHANGED_LOCALLY".equals(row.get("processingStatus")))) {
            return null;
        }
        Object author = row.get("displayName") != null ? row.get("displayName") : row.get("senderId");
        return new Evidence("MESSAGE", id, row.get("groupName") + " · " + (author == null ? "未知发言人" : author)
                + ("CHANGED_LOCALLY".equals(row.get("processingStatus")) ? "（导出前改过）" : ""),
                (String) row.get("contentText"), MessageTime.toLocal(time(row.get("occurredAtUtc"))));
    }

    private Evidence block(long id, Long groupId) {
        LocalDateTime now = LocalDateTime.now();
        List<Object> params = new ArrayList<>(List.of(id, now, now));
        String audience = "";
        if (groupId != null) {
            audience = " AND (d.group_id = ? OR (d.audience = 'GROUPS' AND EXISTS (SELECT 1 FROM kb_document_group a "
                    + "WHERE a.document_id = d.id AND a.group_id = ?)))";
            params.add(groupId);
            params.add(groupId);
        }
        Map<String, Object> row = db.one("SELECT b.body, b.location, d.title, v.version_no, v.file_name, "
                + "v.created_at, v.published_at, d.category FROM kb_block b JOIN kb_version v ON v.id = b.version_id "
                + "JOIN kb_document d ON d.id = v.document_id WHERE b.id = ? AND v.deleted_at IS NULL "
                + "AND (v.message_id IS NULL OR EXISTS (SELECT 1 FROM wx_message m WHERE m.id = v.message_id "
                + "AND m.deleted_at IS NULL)) AND " + CURRENT_BLOCK + audience,
                params.toArray());
        return row == null ? null : new Evidence("BLOCK", id, row.get("title") + "（第 " + row.get("versionNo") + " 版） · "
                + row.get("location"), (String) row.get("body"),
                time(row.get("publishedAt") != null ? row.get("publishedAt") : row.get("createdAt")));
    }

    /** 用于群回复时，群必须关联该项目，并且每条证据都能在该群使用。没有原文证据的结论只在后台使用。 */
    private Evidence claim(long id, Long groupId) {
        LocalDateTime now = LocalDateTime.now();
        Map<String, Object> row = db.one("SELECT c.fact, c.topic, c.project_id, c.confirmed_at, p.name FROM wiki_claim c "
                + "JOIN wx_project p ON p.id = c.project_id WHERE c.id = ? AND c.status = 'CONFIRMED' "
                + "AND (c.valid_from IS NULL OR c.valid_from <= ?) AND (c.valid_until IS NULL OR c.valid_until > ?)",
                id, now, now);
        if (row == null) {
            return null;
        }
        List<Map<String, Object>> evidence = db.rows("SELECT kind, object_id FROM wiki_evidence WHERE claim_id = ?", id);
        for (Map<String, Object> source : evidence) {
            if (read((String) source.get("kind"), Db.number(source, "objectId"), groupId) == null) {
                return null;
            }
        }
        if (groupId != null && (evidence.isEmpty() || !db.exists("SELECT group_id FROM wx_group_project "
                + "WHERE group_id = ? AND project_id = ?", groupId, row.get("projectId")))) {
            return null;
        }
        return new Evidence("CLAIM", id, "项目“" + row.get("name") + "”已确认的结论", (String) row.get("fact"),
                time(row.get("confirmedAt")));
    }

    /** 会议发言只供后台查看，不用于群回复。 */
    private Evidence line(long id) {
        Map<String, Object> row = db.one("SELECT l.speaker, l.start_ms, l.body, m.title, m.held_at FROM transcript_line l "
                + "JOIN meeting m ON m.id = l.meeting_id WHERE l.id = ?", id);
        if (row == null) {
            return null;
        }
        long seconds = Db.number(row, "startMs") / 1000;
        return new Evidence("LINE", id, "会议“" + row.get("title") + "” · "
                + (row.get("speaker") == null ? "未知发言人" : row.get("speaker")) + (row.get("startMs") == null ? ""
                : String.format(" · %02d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)),
                (String) row.get("body"), time(row.get("heldAt")));
    }

    /** 邮件只供后台查看，不用于群回复。 */
    private Evidence mail(long id) {
        Map<String, Object> row = db.one("SELECT sender, subject, sent_at, body FROM mail_message WHERE id = ?", id);
        return row == null ? null : new Evidence("MAIL", id, "邮件“" + (row.get("subject") == null ? "无主题" : row.get("subject"))
                + "” · " + row.get("sender"), (String) row.get("body"), time(row.get("sentAt")));
    }

    /** 前后相邻的内容，供查看上下文。只返回同一会话或同一版本。 */
    public List<Evidence> context(String kind, long id, Long groupId) {
        if (read(kind, id, groupId) == null) {
            return List.of();
        }
        List<Map<String, Object>> rows = switch (kind) {
            case "MESSAGE" -> db.rows("(SELECT m.id, m.occurred_at_utc FROM wx_message m JOIN wx_message c ON c.id = ? "
                    + "AND m.account_id = c.account_id AND m.conversation_id = c.conversation_id "
                    + "WHERE m.deleted_at IS NULL AND c.deleted_at IS NULL "
                    + "AND (m.occurred_at_utc, m.id) < (c.occurred_at_utc, c.id) AND m.content_text IS NOT NULL "
                    + "ORDER BY m.occurred_at_utc DESC, m.id DESC LIMIT 5) UNION ALL "
                    + "(SELECT m.id, m.occurred_at_utc FROM wx_message m JOIN wx_message c ON c.id = ? "
                    + "AND m.account_id = c.account_id AND m.conversation_id = c.conversation_id "
                    + "WHERE m.deleted_at IS NULL AND c.deleted_at IS NULL "
                    + "AND (m.occurred_at_utc, m.id) >= (c.occurred_at_utc, c.id) AND m.content_text IS NOT NULL "
                    + "ORDER BY m.occurred_at_utc, m.id LIMIT 6) ORDER BY occurred_at_utc, id", id, id);
            case "BLOCK" -> db.rows("SELECT b.id FROM kb_block b JOIN kb_block c ON c.id = ? "
                    + "AND b.version_id = c.version_id WHERE b.seq BETWEEN c.seq - 2 AND c.seq + 2 ORDER BY b.seq", id);
            case "LINE" -> db.rows("SELECT l.id FROM transcript_line l JOIN transcript_line c ON c.id = ? "
                    + "AND l.meeting_id = c.meeting_id WHERE l.seq BETWEEN c.seq - 5 AND c.seq + 5 ORDER BY l.seq", id);
            default -> List.of(Db.map("id", id));
        };
        return rows.stream().map(row -> read(kind, Db.number(row, "id"), groupId))
                .filter(java.util.Objects::nonNull).toList();
    }

    static LocalDateTime time(Object value) {
        return value instanceof Timestamp stamp ? stamp.toLocalDateTime() : (LocalDateTime) value;
    }

    static Long millis(LocalDateTime local) {
        return local == null ? null : local.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    static String clip(String text, int max) {
        return Inputs.cut(text, max);
    }
}
