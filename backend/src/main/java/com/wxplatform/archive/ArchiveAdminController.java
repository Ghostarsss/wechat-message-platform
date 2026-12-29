package com.wxplatform.archive;

import tools.jackson.databind.JsonNode;
import com.wxplatform.common.Db;
import com.wxplatform.common.Inputs;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/admin")
public class ArchiveAdminController {

    private final ArchiveService archive;
    private final MessageClearService clear;

    public ArchiveAdminController(ArchiveService archive, MessageClearService clear) {
        this.archive = archive;
        this.clear = clear;
    }

    /**
     * 清空全部消息（软删除）。与其它 /api/admin 接口一样需要管理员登录
     * （SecurityConfig 默认拒绝、仅 ADMIN 可访问）。重复调用返回各表 0。
     */
    @PostMapping("/messages/clear")
    public Map<String, Object> clearMessages() {
        return clear.clear();
    }

    /** Files still waiting to be removed from disk. */
    @GetMapping("/archive")
    public Map<String, Object> status() {
        return archive.fileDeletions();
    }

    @PutMapping("/groups/{groupId}/retention")
    public Map<String, Object> retention(@PathVariable long groupId, @RequestBody JsonNode body) {
        // Must be sent explicitly: null means keep forever.
        Inputs.check(body.has("retentionDays"), "请填写保留天数");
        archive.setRetention(groupId, Inputs.retentionDays(body));
        return Db.map("saved", true);
    }

    @GetMapping("/groups/{groupId}/purge-plan")
    public Map<String, Object> plan(@PathVariable long groupId) {
        return archive.purgePlan(groupId);
    }

    @PostMapping("/groups/{groupId}/purge")
    public Map<String, Object> purge(@PathVariable long groupId, @RequestBody JsonNode body) {
        return archive.purge(groupId, Inputs.id(body.path("throughId"), "清理范围"),
                Inputs.text(body, "planToken", "预览标识", 64));
    }
}
