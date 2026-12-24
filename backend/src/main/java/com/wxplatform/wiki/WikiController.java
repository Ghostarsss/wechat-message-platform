package com.wxplatform.wiki;

import com.wxplatform.ai.BackgroundTasks;
import com.wxplatform.common.Db;
import com.wxplatform.common.Inputs;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import java.time.LocalDateTime;
import java.util.Map;

@RestController
@RequestMapping("/api/admin")
public class WikiController {

    private final WikiService wiki;
    private final BackgroundTasks tasks;

    public WikiController(WikiService wiki, BackgroundTasks tasks) {
        this.wiki = wiki;
        this.tasks = tasks;
    }

    @GetMapping("/projects/{projectId}/claims")
    public Map<String, Object> list(@PathVariable long projectId) {
        return Db.map("claims", wiki.list(projectId), "task", tasks.state("wiki:" + projectId));
    }

    @PostMapping("/projects/{projectId}/claims")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> create(@PathVariable long projectId, @RequestBody JsonNode body) {
        return Db.map("id", wiki.create(projectId, Inputs.text(body, "topic", "分类", 16),
                Inputs.text(body, "fact", "内容", 2000)));
    }

    /** Body: {"from","until"}，最长 93 天。 */
    @PostMapping("/projects/{projectId}/claims/extract")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, Object> extract(@PathVariable long projectId, @RequestBody JsonNode body) {
        LocalDateTime from = Inputs.optionalTime(body, "from", "开始时间");
        LocalDateTime until = Inputs.optionalTime(body, "until", "结束时间");
        Inputs.check(from != null && until != null && until.isAfter(from), "请选择正确的时间范围");
        Inputs.check(!until.isAfter(from.plusDays(93)), "一次最多整理 93 天");
        tasks.start("wiki:" + projectId, () -> wiki.extract(projectId, from, until));
        return Db.map("accepted", true);
    }

    @PostMapping("/claims/{id}/confirm")
    public Map<String, Object> confirm(@PathVariable long id, @RequestBody JsonNode body) {
        wiki.confirm(id, Inputs.text(body, "fact", "内容", 2000), Inputs.optionalTime(body, "validFrom", "生效时间"),
                Inputs.optionalTime(body, "validUntil", "失效时间"),
                body.hasNonNull("supersedesId") ? Inputs.id(body.get("supersedesId"), "被替代的结论") : null);
        return Db.map("saved", true);
    }

    @PostMapping("/claims/{id}/revoke")
    public Map<String, Object> revoke(@PathVariable long id) {
        wiki.revoke(id);
        return Db.map("saved", true);
    }
}
