package com.wxplatform.group;

import tools.jackson.databind.JsonNode;
import com.wxplatform.common.Actor;
import com.wxplatform.common.ApiException;
import com.wxplatform.common.Db;
import com.wxplatform.common.Inputs;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Groups, projects, their many-to-many links, and message classification. */
@RestController
@RequestMapping("/api/admin")
public class GroupAdminController {

    private final Db db;
    private final GroupService groupService;

    public GroupAdminController(Db db, GroupService groupService) {
        this.db = db;
        this.groupService = groupService;
    }

    @GetMapping("/groups")
    public List<Map<String, Object>> groups() {
        List<Map<String, Object>> groups = db.rows(
                "SELECT id, account_id, conversation_id, display_name, collection_enabled, "
                        + "retention_days, purge_before_position FROM wx_group ORDER BY display_name, id");
        Map<Long, List<Map<String, Object>>> linked = new HashMap<>();
        for (Map<String, Object> project : db.rows(
                "SELECT gp.group_id, p.id, p.code, p.name FROM wx_project p "
                        + "JOIN wx_group_project gp ON gp.project_id = p.id ORDER BY p.name, p.id")) {
            long groupId = Db.number(project, "groupId");
            project.remove("groupId");
            linked.computeIfAbsent(groupId, key -> new ArrayList<>()).add(project);
        }
        for (Map<String, Object> group : groups) {
            group.put("collectionEnabled", Db.flag(group, "collectionEnabled"));
            group.put("projects", linked.getOrDefault(Db.number(group, "id"), List.of()));
        }
        return groups;
    }

    /** 未登记的群：“发现新群”开启期间记录的，以及升级前已经采集过的。 */
    @GetMapping("/groups/candidates")
    public Map<String, Object> candidates() {
        return Db.map("discoveryEnabled", groupService.discoveryEnabled(), "items", db.rows(
                "SELECT c.account_id, c.conversation_id, SUM(c.saved_total) AS message_count, "
                        + "SUM(c.seen_total) AS seen_count, MAX(c.last_at) AS last_seen_at FROM ("
                        + "SELECT account_id, conversation_id, COUNT(*) AS saved_total, 0 AS seen_total, "
                        + "MAX(message_time) AS last_at FROM wx_message WHERE deleted_at IS NULL "
                        + "AND conversation_id LIKE '%@chatroom' GROUP BY account_id, conversation_id "
                        + "UNION ALL SELECT account_id, conversation_id, 0, seen_count, last_seen_at "
                        + "FROM wx_group_candidate) c "
                        + "WHERE NOT EXISTS (SELECT 1 FROM wx_group g WHERE g.account_id = c.account_id "
                        + "AND g.conversation_id = c.conversation_id) "
                        + "GROUP BY c.account_id, c.conversation_id ORDER BY last_seen_at DESC LIMIT 200"));
    }

    @PutMapping("/groups/discovery")
    @Transactional
    public Map<String, Object> discovery(@RequestBody JsonNode body) {
        Inputs.check(body.path("enabled").isBoolean(), "开关无效");
        groupService.setDiscovery(body.get("enabled").asBoolean());
        db.audit("group_discovery_changed", Actor.name(), Db.map("enabled", body.get("enabled").asBoolean()));
        return Db.map("saved", true);
    }

    @PostMapping("/groups")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public Map<String, Object> createGroup(@RequestBody JsonNode body) {
        String account = Inputs.text(body, "accountId", "采集账号", 128);
        String conversation = Inputs.groupId(Inputs.text(body, "conversationId", "群 ID", 191));
        String name = Inputs.text(body, "displayName", "群名称", 255);
        Integer days = Inputs.retentionDays(body);
        if (groupService.find(account, conversation) != null) {
            throw ApiException.conflict("这个群已经登记");
        }
        long id = db.insert("INSERT INTO wx_group (account_id, conversation_id, display_name, "
                        + "collection_enabled, retention_days, purge_before_position, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, 0, ?)",
                account, conversation, name, true, days, LocalDateTime.now());
        db.update("DELETE FROM wx_group_candidate WHERE account_id = ? AND conversation_id = ?",
                account, conversation);
        if (body.has("projectIds")) {
            replaceProjects(id, body);
        }
        db.audit("group_registered", Actor.name(), Db.map("groupId", id, "conversationId", conversation));
        return Db.map("id", id);
    }

    @PutMapping("/groups/{groupId}")
    @Transactional
    public Map<String, Object> renameGroup(@PathVariable long groupId, @RequestBody JsonNode body) {
        String name = Inputs.text(body, "displayName", "群名称", 255);
        groupService.lock(groupId);
        db.update("UPDATE wx_group SET display_name = ? WHERE id = ?", name, groupId);
        return Db.map("saved", true);
    }

    @PutMapping("/groups/{groupId}/projects")
    @Transactional
    public Map<String, Object> replaceProjects(@PathVariable long groupId, @RequestBody JsonNode body) {
        List<Long> projects = Inputs.ids(body.path("projectIds"), "项目");
        groupService.lock(groupId);
        db.update("DELETE FROM wx_group_project WHERE group_id = ?", groupId);
        for (Long projectId : projects) {
            requireProject(projectId);
            db.update("INSERT INTO wx_group_project (group_id, project_id) VALUES (?, ?)",
                    groupId, projectId);
            // 项目结论可用于哪些群随关联变化。取消关联的群在读取时核对。
            db.update("INSERT INTO search_change (object_type, object_id) SELECT 'CLAIM', id FROM wiki_claim "
                    + "WHERE status = 'CONFIRMED' AND project_id = ?", projectId);
        }
        return Db.map("saved", true);
    }

    @PutMapping("/groups/{groupId}/enabled")
    @Transactional
    public Map<String, Object> enableGroup(@PathVariable long groupId, @RequestBody JsonNode body) {
        Inputs.check(body.path("enabled").isBoolean(), "采集开关无效");
        boolean enabled = body.get("enabled").asBoolean();
        groupService.lock(groupId);
        db.update("UPDATE wx_group SET collection_enabled = ? WHERE id = ?", enabled, groupId);
        db.audit("group_collection_changed", Actor.name(), Db.map("groupId", groupId, "enabled", enabled));
        return Db.map("saved", true);
    }

    @GetMapping("/projects")
    public List<Map<String, Object>> projects() {
        return db.rows("SELECT p.id, p.code, p.name, "
                + "(SELECT COUNT(*) FROM wx_group_project gp WHERE gp.project_id = p.id) AS group_count, "
                + "(SELECT COUNT(*) FROM wx_message_project mp JOIN wx_message m ON m.id = mp.message_id "
                + "WHERE mp.project_id = p.id AND mp.deleted_at IS NULL AND m.deleted_at IS NULL) AS message_count "
                + "FROM wx_project p ORDER BY p.name, p.id");
    }

    @PostMapping("/projects")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public Map<String, Object> createProject(@RequestBody JsonNode body) {
        String code = Inputs.text(body, "code", "项目代号", 80);
        String name = Inputs.text(body, "name", "项目名称", 160);
        if (db.exists("SELECT id FROM wx_project WHERE code = ?", code)) {
            throw ApiException.conflict("项目代号已被使用");
        }
        return Db.map("id", db.insert(
                "INSERT INTO wx_project (code, name, created_at) VALUES (?, ?, ?)",
                code, name, LocalDateTime.now()));
    }

    @GetMapping("/messages/{messageId}/projects")
    public Map<String, Object> messageProjects(@PathVariable long messageId) {
        return Db.map(
                "assigned", db.rows("SELECT p.id, p.code, p.name FROM wx_project p "
                        + "JOIN wx_message_project mp ON mp.project_id = p.id "
                        + "WHERE mp.message_id = ? AND mp.deleted_at IS NULL ORDER BY p.name, p.id", messageId),
                "available", db.rows("SELECT p.id, p.code, p.name FROM wx_project p "
                        + "JOIN wx_group_project gp ON gp.project_id = p.id "
                        + "JOIN wx_group g ON g.id = gp.group_id "
                        + "JOIN wx_message m ON m.account_id = g.account_id "
                        + "AND m.conversation_id = g.conversation_id "
                        + "WHERE m.id = ? AND m.deleted_at IS NULL ORDER BY p.name, p.id", messageId));
    }

    /** Replace the projects a message belongs to. */
    @PutMapping("/messages/{messageId}/projects")
    @Transactional
    public Map<String, Object> classify(@PathVariable long messageId, @RequestBody JsonNode body) {
        List<Long> projects = Inputs.ids(body.path("projectIds"), "项目");
        if (!db.exists("SELECT id FROM wx_message WHERE id = ? AND deleted_at IS NULL", messageId)) {
            throw ApiException.notFound("消息不存在");
        }
        db.update("DELETE FROM wx_message_project WHERE message_id = ? AND deleted_at IS NULL", messageId);
        for (Long projectId : projects) {
            Inputs.check(db.exists("SELECT gp.project_id FROM wx_group_project gp "
                    + "JOIN wx_group g ON g.id = gp.group_id "
                    + "JOIN wx_message m ON m.account_id = g.account_id "
                    + "AND m.conversation_id = g.conversation_id "
                    + "WHERE m.id = ? AND m.deleted_at IS NULL AND gp.project_id = ?", messageId, projectId),
                    "项目没有关联到这条消息所在的群");
            db.update("INSERT IGNORE INTO wx_message_project (message_id, project_id, assigned_by, created_at) "
                    + "VALUES (?, ?, ?, ?)", messageId, projectId, Actor.name(), LocalDateTime.now());
        }
        return Db.map("saved", true);
    }

    @GetMapping("/audit")
    public List<Map<String, Object>> audit() {
        List<Map<String, Object>> rows = db.rows("SELECT id, event_type, actor, details_json, created_at "
                + "FROM wx_audit_event ORDER BY id DESC LIMIT 100");
        for (Map<String, Object> row : rows) {
            row.put("details", db.parse(row.remove("detailsJson")));
        }
        return rows;
    }

    private void requireProject(long projectId) {
        Inputs.check(db.exists("SELECT id FROM wx_project WHERE id = ?", projectId), "项目不存在");
    }
}
