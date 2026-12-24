package com.wxplatform.meeting;

import com.wxplatform.common.Actor;
import com.wxplatform.common.ApiException;
import com.wxplatform.common.Db;
import com.wxplatform.common.Inputs;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 待办的查看、分配和处理。本人只能看到和修改分配给自己的待办。 */
@Service
public class TaskService {

    private static final Set<String> OPEN = Set.of("TODO", "DOING", "DONE", "CANCELLED");
    private static final String SELECT = "SELECT t.id, t.project_id, t.meeting_id, t.title, t.detail, t.owner_id, "
            + "t.owner_hint, t.due_text, DATE_FORMAT(t.due_on, '%Y-%m-%d') AS due_on, t.status, t.note, t.revision, "
            + "t.created_by, t.created_at, t.updated_at, p.name AS project_name, m.title AS meeting_title, "
            + "u.display_name AS owner_name FROM personal_task t LEFT JOIN wx_project p ON p.id = t.project_id "
            + "LEFT JOIN meeting m ON m.id = t.meeting_id LEFT JOIN sys_user u ON u.id = t.owner_id ";
    private static final String ORDER = "ORDER BY FIELD(t.status, 'CANDIDATE', 'DOING', 'TODO', 'DONE', 'CANCELLED', "
            + "'REJECTED'), t.due_on IS NULL, t.due_on, t.id DESC LIMIT 300";

    private final Db db;

    public TaskService(Db db) {
        this.db = db;
    }

    public List<Map<String, Object>> all() {
        return withEvidence(db.rows(SELECT + ORDER));
    }

    public List<Map<String, Object>> mine(long userId) {
        List<Map<String, Object>> tasks = withEvidence(db.rows(SELECT
                + "WHERE t.owner_id = ? AND t.status <> 'REJECTED' " + ORDER, userId));
        String today = LocalDate.now().toString();
        for (Map<String, Object> task : tasks) {
            boolean open = Set.of("TODO", "DOING").contains((String) task.get("status")) && task.get("dueOn") != null;
            int order = open ? ((String) task.get("dueOn")).compareTo(today) : 1;
            task.put("overdue", open && order < 0);
            task.put("dueToday", open && order == 0);
        }
        return tasks;
    }

    private List<Map<String, Object>> withEvidence(List<Map<String, Object>> tasks) {
        tasks.forEach(task -> task.put("evidence", db.rows("SELECT l.seq, l.speaker, l.start_ms, l.body "
                + "FROM task_evidence e JOIN transcript_line l ON l.id = e.line_id WHERE e.task_id = ? ORDER BY l.seq",
                task.get("id"))));
        return tasks;
    }

    /** 管理员手工添加。指定负责人后仍由本人确认。 */
    @Transactional
    public long create(JsonNode body) {
        LocalDateTime now = LocalDateTime.now();
        long id = db.insert("INSERT INTO personal_task (project_id, title, detail, owner_id, due_on, status, created_by, "
                        + "created_at, updated_at) VALUES (?, ?, ?, ?, ?, 'CANDIDATE', ?, ?, ?)",
                body.hasNonNull("projectId") ? Inputs.id(body.get("projectId"), "项目") : null,
                Inputs.text(body, "title", "待办内容", 500), Inputs.optionalText(body, "detail", "说明", 2000),
                owner(body), due(body), Actor.name(), now, now);
        db.audit("task_created", Actor.name(), Db.map("taskId", id));
        return id;
    }

    /** 管理员修改内容、负责人、日期和状态。更换负责人后需要新负责人重新确认。 */
    @Transactional
    public void manage(long id, JsonNode body) {
        Map<String, Object> task = lock(id, null, body);
        Long owner = owner(body);
        String status = Inputs.text(body, "status", "状态", 16);
        Inputs.check(OPEN.contains(status) || Set.of("CANDIDATE", "REJECTED").contains(status), "状态无效");
        Long before = task.get("ownerId") == null ? null : Db.number(task, "ownerId");
        if (owner != null && !owner.equals(before)) {
            status = "CANDIDATE";
        }
        db.update("UPDATE personal_task SET title = ?, detail = ?, owner_id = ?, due_on = ?, status = ?, "
                        + "revision = revision + 1, updated_at = ? WHERE id = ?", Inputs.text(body, "title", "待办内容", 500),
                Inputs.optionalText(body, "detail", "说明", 2000), owner, due(body), status, LocalDateTime.now(), id);
        db.audit("task_changed", Actor.name(), Db.map("taskId", id, "ownerId", owner, "status", status));
    }

    @Transactional
    public void answer(long id, long userId, boolean accept, JsonNode body) {
        Map<String, Object> task = lock(id, userId, body);
        Inputs.check("CANDIDATE".equals(task.get("status")), "这条待办已经处理过");
        db.update("UPDATE personal_task SET status = ?, due_on = COALESCE(?, due_on), note = ?, revision = revision + 1, "
                        + "updated_at = ? WHERE id = ?", accept ? "TODO" : "REJECTED", due(body),
                Inputs.optionalText(body, "note", "说明", 2000), LocalDateTime.now(), id);
        db.audit(accept ? "task_confirmed" : "task_rejected", Actor.name(), Db.map("taskId", id));
    }

    /** 本人更新进展。 */
    @Transactional
    public void progress(long id, long userId, JsonNode body) {
        Map<String, Object> task = lock(id, userId, body);
        String status = Inputs.text(body, "status", "状态", 16);
        Inputs.check(OPEN.contains((String) task.get("status")) && OPEN.contains(status), "请先确认这条待办");
        db.update("UPDATE personal_task SET status = ?, due_on = ?, note = ?, revision = revision + 1, updated_at = ? "
                        + "WHERE id = ?", status, due(body), Inputs.optionalText(body, "note", "说明", 2000),
                LocalDateTime.now(), id);
        db.audit("task_changed", Actor.name(), Db.map("taskId", id, "status", status));
    }

    /** @param userId 不为 null 时只能取到本人的待办，其他人的一律按不存在处理 */
    private Map<String, Object> lock(long id, Long userId, JsonNode body) {
        Map<String, Object> task = db.one("SELECT id, owner_id, status, revision FROM personal_task WHERE id = ? FOR UPDATE", id);
        if (task == null || userId != null && (task.get("ownerId") == null || Db.number(task, "ownerId") != userId)) {
            throw ApiException.notFound("待办不存在");
        }
        if (Db.number(task, "revision") != Inputs.id(body.path("revision"), "版本")) {
            throw ApiException.conflict("内容已被修改，请刷新后重试");
        }
        return task;
    }

    private Long owner(JsonNode body) {
        if (!body.hasNonNull("ownerId")) {
            return null;
        }
        long owner = Inputs.id(body.get("ownerId"), "负责人");
        Inputs.check(db.exists("SELECT id FROM sys_user WHERE id = ? AND enabled = 1", owner), "负责人账号不存在或已停用");
        return owner;
    }

    private static LocalDate due(JsonNode body) {
        String value = Inputs.optionalText(body, "dueOn", "截止日期", 10);
        try {
            return value == null ? null : LocalDate.parse(value);
        } catch (DateTimeParseException e) {
            throw ApiException.badRequest("截止日期格式无效");
        }
    }
}
