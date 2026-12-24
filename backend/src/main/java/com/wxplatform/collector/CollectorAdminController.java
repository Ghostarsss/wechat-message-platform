package com.wxplatform.collector;

import com.wxplatform.common.Db;
import com.wxplatform.common.Inputs;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

/** 采集端登记与绑定。 */
@RestController
@RequestMapping("/api/admin/collectors")
public class CollectorAdminController {

    private final CollectorService collectors;

    public CollectorAdminController(CollectorService collectors) {
        this.collectors = collectors;
    }

    @GetMapping
    public List<Map<String, Object>> list() {
        return collectors.list();
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> create(@RequestBody JsonNode body) {
        return collectors.create(Inputs.text(body, "name", "名称", 128),
                Inputs.text(body, "accountId", "WeRC 账号 ID", 128),
                Inputs.optionalText(body, "sourceInstance", "来源实例", 64),
                Inputs.flag(body, "canSend", false));
    }

    @PostMapping("/{id}/code")
    public Map<String, Object> code(@PathVariable long id) {
        return collectors.newCode(id);
    }

    @PutMapping("/{id}")
    public Map<String, Object> update(@PathVariable long id, @RequestBody JsonNode body) {
        Inputs.check(body.path("enabled").isBoolean() && body.path("canSend").isBoolean(), "设置无效");
        collectors.update(id, body.get("enabled").asBoolean(), body.get("canSend").asBoolean());
        return Db.map("saved", true);
    }
}
