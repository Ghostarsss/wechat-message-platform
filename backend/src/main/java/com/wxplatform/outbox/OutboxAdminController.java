package com.wxplatform.outbox;

import tools.jackson.databind.JsonNode;
import com.wxplatform.ai.ReplyEvidence;
import com.wxplatform.common.Db;
import com.wxplatform.common.Inputs;
import com.wxplatform.config.WercProperties;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** Review queue for messages that will be sent to WeChat groups. */
@RestController
@RequestMapping("/api/admin/outbox")
public class OutboxAdminController {

    private final OutboxService outbox;
    private final OutboxDeliveryWorker worker;
    private final WercProperties werc;
    private final ReplyEvidence evidence;

    public OutboxAdminController(OutboxService outbox, OutboxDeliveryWorker worker, WercProperties werc,
                                 ReplyEvidence evidence) {
        this.outbox = outbox;
        this.worker = worker;
        this.werc = werc;
        this.evidence = evidence;
    }

    /** delivery: direct (this backend sends), collector (Windows client sends), off. */
    @GetMapping("/delivery")
    public Map<String, Object> delivery() {
        String delivery = !werc.isEnabled() ? "collector" : worker.isAvailable() ? "direct" : "off";
        return Db.map("delivery", delivery, "directAccountId", werc.isEnabled() ? werc.getAccountId() : null);
    }

    @GetMapping
    public Map<String, Object> list() {
        List<Map<String, Object>> items = outbox.list();
        evidence.attach(items);
        return Db.map("delivery", delivery().get("delivery"), "items", items);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> create(@RequestBody JsonNode body) {
        long groupId = Inputs.id(body.path("groupId"), "目标群");
        Long projectId = body.hasNonNull("projectId") ? Inputs.id(body.get("projectId"), "项目") : null;
        String text = Inputs.text(body, "body", "消息内容", OutboxService.MAX_BYTES);
        return Db.map("id", outbox.createDraft(groupId, projectId, text), "status", "pending_review");
    }

    @PostMapping("/{itemId}/review")
    public Map<String, Object> review(@PathVariable long itemId, @RequestBody JsonNode body) {
        String decision = Inputs.text(body, "decision", "审核结果", 10);
        Inputs.check(decision.equals("approve") || decision.equals("reject"), "审核结果无效");
        int revision = (int) Inputs.id(body.path("revision"), "内容版本");
        if (decision.equals("approve")) {
            evidence.requireValid(itemId, revision);
        }
        outbox.review(itemId, decision.equals("approve"), Inputs.optionalText(body, "note", "备注", 1000), revision);
        return Db.map("saved", true);
    }

    @PutMapping("/{itemId}")
    public Map<String, Object> edit(@PathVariable long itemId, @RequestBody JsonNode body) {
        outbox.edit(itemId, (int) Inputs.id(body.path("revision"), "内容版本"),
                Inputs.text(body, "body", "消息内容", OutboxService.MAX_BYTES));
        return Db.map("saved", true);
    }

    @PostMapping("/{itemId}/as-text")
    public Map<String, Object> asText(@PathVariable long itemId) {
        outbox.sendAsText(itemId);
        return Db.map("saved", true);
    }

    @PostMapping("/{itemId}/retry")
    public Map<String, Object> retry(@PathVariable long itemId) {
        outbox.retry(itemId);
        return Db.map("saved", true);
    }
}
