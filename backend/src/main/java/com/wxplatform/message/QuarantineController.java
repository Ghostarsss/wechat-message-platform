package com.wxplatform.message;

import com.wxplatform.common.Actor;
import com.wxplatform.common.ApiException;
import com.wxplatform.common.Db;
import com.wxplatform.common.Inputs;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/** 查看和处理被隔离的消息。 */
@RestController
@RequestMapping("/api/admin/quarantine")
public class QuarantineController {

    private final Db db;
    private final MessageReceiver receiver;

    public QuarantineController(Db db, MessageReceiver receiver) {
        this.db = db;
        this.receiver = receiver;
    }

    /** 列表不返回原始事件，其中可能有聊天内容。 */
    @GetMapping
    public List<Map<String, Object>> list() {
        List<Map<String, Object>> rows = db.rows("SELECT q.id, q.account_id, q.source_instance, q.position, "
                + "q.reason, q.detail, q.event_json IS NOT NULL AS repairable, q.created_at, "
                + "g.display_name AS group_name FROM wx_quarantine q LEFT JOIN wx_group g "
                + "ON g.account_id = q.account_id AND g.conversation_id = q.conversation_id "
                + "WHERE q.deleted_at IS NULL AND q.status = 'OPEN' ORDER BY q.id DESC LIMIT 200");
        rows.forEach(row -> row.put("repairable", Db.flag(row, "repairable")
                && !"POSITION_CONFLICT".equals(row.get("reason"))));
        return rows;
    }

    /** 程序修正后重新入库。只存档，不会触发回复。 */
    @PostMapping("/{id}/repair")
    public Map<String, Object> repair(@PathVariable long id) {
        Map<String, Object> row = open(id);
        Inputs.check(row.get("eventJson") != null, "没有保存原始事件，不能重新处理");
        MessagePersistenceService.SaveResult result = receiver.receive((String) row.get("eventJson"),
                Db.number(row, "position"), (String) row.get("accountId"),
                (String) row.get("sourceInstance"), Instant.now(), true);
        if (result.outcome() == MessagePersistenceService.Outcome.QUARANTINED) {
            throw ApiException.conflict("仍然无法处理，请查看原因");
        }
        resolve(id, "DONE");
        return Db.map("saved", true, "outcome", result.outcome().name());
    }

    @PostMapping("/{id}/ignore")
    public Map<String, Object> ignore(@PathVariable long id) {
        open(id);
        resolve(id, "IGNORED");
        return Db.map("saved", true);
    }

    private Map<String, Object> open(long id) {
        Map<String, Object> row = db.one("SELECT * FROM wx_quarantine WHERE id = ? AND deleted_at IS NULL AND status = 'OPEN'", id);
        if (row == null) {
            throw ApiException.notFound("记录不存在或已经处理");
        }
        return row;
    }

    /** 处理后不再保留原始事件。 */
    private void resolve(long id, String status) {
        db.update("UPDATE wx_quarantine SET status = ?, event_json = NULL, resolved_at = ?, resolved_by = ? "
                + "WHERE id = ? AND deleted_at IS NULL AND status = 'OPEN'", status, LocalDateTime.now(), Actor.name(), id);
        db.audit("quarantine_resolved", Actor.name(), Db.map("quarantineId", id, "status", status));
    }
}
