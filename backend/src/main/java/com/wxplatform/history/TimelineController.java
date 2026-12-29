package com.wxplatform.history;

import com.wxplatform.common.Db;
import com.wxplatform.common.Inputs;
import com.wxplatform.group.GroupService;
import com.wxplatform.message.MessageTime;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/** 按发言时间合并显示实时消息、历史导入和平台发出的消息。 */
@RestController
@RequestMapping("/api/admin/conversations/{groupId}")
public class TimelineController {

    private static final int LIMIT = 200;

    private final Db db;
    private final GroupService groups;

    public TimelineController(Db db, GroupService groups) {
        this.db = db;
        this.groups = groups;
    }

    /** 每月条数。没有列出的月份只表示这里没有记录，不代表群里没有人说话。 */
    @GetMapping("/months")
    public List<Map<String, Object>> months(@PathVariable long groupId) {
        Map<String, Object> group = groups.require(groupId);
        return db.rows("SELECT DATE_FORMAT(message_time, '%Y-%m') AS month, COUNT(*) AS total, "
                        + "SUM(CASE WHEN event_kind = 'HISTORY' THEN 1 ELSE 0 END) AS imported FROM wx_message "
                        + "WHERE deleted_at IS NULL AND account_id = ? AND conversation_id = ? AND message_time IS NOT NULL "
                        + "GROUP BY month ORDER BY month DESC",
                group.get("accountId"), group.get("conversationId"));
    }

    /** @param after 上一页最后一条的时间和 ID，格式为“2026-01-02T03:04:05,123” */
    @GetMapping("/timeline")
    public Map<String, Object> timeline(@PathVariable long groupId,
                                        @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate day,
                                        @RequestParam(required = false) String after) {
        Map<String, Object> group = groups.require(groupId);
        LocalDateTime from = MessageTime.toUtc(day.atStartOfDay());
        LocalDateTime until = MessageTime.toUtc(day.plusDays(1).atStartOfDay());
        long afterId = 0;
        LocalDateTime start = from;
        if (after != null) {
            Inputs.check(after.matches("[0-9T:-]{16,19},[0-9]{1,18}"), "分页位置无效");
            start = MessageTime.toUtc(LocalDateTime.parse(after.substring(0, after.indexOf(','))));
            afterId = Long.parseLong(after.substring(after.indexOf(',') + 1));
        }
        List<Map<String, Object>> items = new ArrayList<>(db.rows("SELECT 'MESSAGE' AS kind, m.id, "
                        + "m.occurred_at_utc AS at, m.sender_id, p.display_name AS sender_name, m.message_type, "
                        + "m.app_subtype, m.content_text AS text, m.event_kind, m.processing_status AS status, "
                        + "m.native_message_id FROM wx_message m LEFT JOIN wx_member p ON p.account_id = m.account_id "
                        + "AND p.wechat_id = m.sender_id WHERE m.deleted_at IS NULL AND m.account_id = ? AND m.conversation_id = ? "
                        + "AND m.occurred_at_utc < ? AND (m.occurred_at_utc > ? OR (m.occurred_at_utc = ? AND m.id > ?)) "
                        + "ORDER BY m.occurred_at_utc, m.id LIMIT " + (LIMIT + 1),
                group.get("accountId"), group.get("conversationId"), until, start, start, afterId));
        boolean more = items.size() > LIMIT;
        String next = null;
        LocalDateTime end = until;
        if (more) {
            items.remove(LIMIT);
            Map<String, Object> last = items.get(LIMIT - 1);
            end = (LocalDateTime) last.get("at");
            next = MessageTime.toLocal(end) + "," + last.get("id");
        }
        // 平台发出的消息按交给桌面端的时间显示；群里的回显会作为普通消息另行出现。
        for (Map<String, Object> sent : db.rows("SELECT 'SENT' AS kind, id, delivered_at AS at, body AS text, status "
                        + "FROM wx_outbox WHERE deleted_at IS NULL AND group_id = ? AND delivered_at >= ? AND delivered_at < ?",
                groupId, MessageTime.toLocal(start), MessageTime.toLocal(end))) {
            sent.put("at", MessageTime.toUtc((LocalDateTime) sent.get("at")));
            items.add(sent);
        }
        items.sort(Comparator.comparing(item -> (LocalDateTime) item.get("at")));
        items.forEach(item -> item.put("at", MessageTime.toLocal((LocalDateTime) item.get("at"))));
        return Db.map("items", items, "next", next);
    }
}
