package com.wxplatform.group;

import com.fasterxml.jackson.databind.JsonNode;
import com.wxplatform.common.Actor;
import com.wxplatform.common.ApiException;
import com.wxplatform.common.Db;
import com.wxplatform.common.Inputs;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/** Group members by exact WeChat id, and their roles per project over time. */
@RestController
@RequestMapping("/api/admin")
public class MemberAdminController {

    private final Db db;

    public MemberAdminController(Db db) {
        this.db = db;
    }

    @GetMapping("/members")
    public Map<String, Object> members() {
        return Db.map(
                "members", db.rows("SELECT id, account_id, wechat_id, display_name FROM wx_member "
                        + "ORDER BY display_name, wechat_id, id"),
                "roles", db.rows("SELECT r.id, r.member_id, r.project_id, r.role_code, r.valid_from, "
                        + "r.valid_until, p.name AS project_name, m.display_name, m.wechat_id "
                        + "FROM wx_project_role r JOIN wx_member m ON m.id = r.member_id "
                        + "JOIN wx_project p ON p.id = r.project_id "
                        + "ORDER BY p.name, m.display_name, r.role_code, r.id"));
    }

    /** Register a member, or update the display name of an existing one. */
    @PostMapping("/members")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public Map<String, Object> saveMember(@RequestBody JsonNode body) {
        String account = Inputs.text(body, "accountId", "采集账号", 128);
        String wechatId = Inputs.wechatId(Inputs.text(body, "wechatId", "成员微信 ID", 191));
        String name = Inputs.optionalText(body, "displayName", "显示名称", 255);
        Map<String, Object> existing = db.one(
                "SELECT id FROM wx_member WHERE account_id = ? AND wechat_id = ?", account, wechatId);
        if (existing != null) {
            db.update("UPDATE wx_member SET display_name = ? WHERE id = ?", name, existing.get("id"));
            return Db.map("id", existing.get("id"));
        }
        return Db.map("id", db.insert("INSERT INTO wx_member (account_id, wechat_id, display_name, "
                + "created_at) VALUES (?, ?, ?, ?)", account, wechatId, name, LocalDateTime.now()));
    }

    @PostMapping("/roles")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public Map<String, Object> assignRole(@RequestBody JsonNode body) {
        long projectId = Inputs.id(body.path("projectId"), "项目");
        long memberId = Inputs.id(body.path("memberId"), "成员");
        String role = Inputs.text(body, "role", "身份代码", 32);
        Inputs.check(role.matches("[a-z][a-z0-9_]*"), "身份代码只能用小写字母、数字和下划线，并以字母开头");
        LocalDateTime from = Inputs.optionalTime(body, "validFrom", "开始时间");
        LocalDateTime until = Inputs.optionalTime(body, "validUntil", "结束时间");
        Inputs.check(from == null || until == null || from.isBefore(until), "结束时间应晚于开始时间");
        // The member row serializes concurrent assignments for the overlap check.
        Inputs.check(db.exists("SELECT id FROM wx_member WHERE id = ? FOR UPDATE", memberId), "成员不存在");
        Inputs.check(db.exists("SELECT id FROM wx_project WHERE id = ?", projectId), "项目不存在");
        List<Map<String, Object>> existing = db.rows("SELECT valid_from, valid_until FROM wx_project_role "
                + "WHERE project_id = ? AND member_id = ? AND role_code = ?", projectId, memberId, role);
        for (Map<String, Object> other : existing) {
            LocalDateTime otherFrom = time(other.get("validFrom"));
            LocalDateTime otherUntil = time(other.get("validUntil"));
            boolean startsBeforeOtherEnds = from == null || otherUntil == null || from.isBefore(otherUntil);
            boolean endsAfterOtherStarts = until == null || otherFrom == null || until.isAfter(otherFrom);
            if (startsBeforeOtherEnds && endsAfterOtherStarts) {
                throw ApiException.conflict("这个身份的有效期与已有记录重叠");
            }
        }
        return Db.map("id", db.insert("INSERT INTO wx_project_role (project_id, member_id, role_code, "
                        + "valid_from, valid_until, assigned_by, created_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                projectId, memberId, role, from, until, Actor.name(), LocalDateTime.now()));
    }

    private static LocalDateTime time(Object value) {
        return value instanceof Timestamp timestamp ? timestamp.toLocalDateTime() : (LocalDateTime) value;
    }
}
