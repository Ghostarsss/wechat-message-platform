package com.wxplatform.subscription;

import com.wxplatform.common.Db;
import com.wxplatform.common.Inputs;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import java.util.Map;

@RestController
@RequestMapping("/api/admin")
public class SubscriptionController {

    private final SubscriptionService subscriptions;

    public SubscriptionController(SubscriptionService subscriptions) {
        this.subscriptions = subscriptions;
    }

    @GetMapping("/subscriptions")
    public Map<String, Object> view() {
        return subscriptions.view();
    }

    /** Body: {"template","groupId","maxRunsPerDay","keyColumn"?,"draft"?,"keywords"?} */
    @PostMapping("/subscriptions")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> create(@RequestBody JsonNode body) {
        return Db.map("id", subscriptions.create(body));
    }

    @PutMapping("/subscriptions/{id}/enabled")
    public Map<String, Object> enable(@PathVariable long id, @RequestBody JsonNode body) {
        subscriptions.enable(id, Inputs.flag(body, "enabled", true));
        return Db.map("saved", true);
    }

    @DeleteMapping("/subscriptions/{id}")
    public Map<String, Object> delete(@PathVariable long id) {
        subscriptions.delete(id);
        return Db.map("deleted", true);
    }

    @PostMapping("/subscription-runs/seen")
    public Map<String, Object> seen() {
        subscriptions.markSeen();
        return Db.map("saved", true);
    }

    @PostMapping("/subscription-runs/{id}/retry")
    public Map<String, Object> retry(@PathVariable long id) {
        subscriptions.retry(id);
        return Db.map("accepted", true);
    }
}
