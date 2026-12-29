package com.wxplatform.ai;

import tools.jackson.databind.JsonNode;
import com.wxplatform.common.Db;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.Map;

@RestController
@RequestMapping("/api/admin/ai")
public class AiAdminController {

    private final AiSettingsService settings;
    private final AiClient client;
    private final Db db;

    public AiAdminController(AiSettingsService settings, AiClient client, Db db) {
        this.settings = settings;
        this.client = client;
        this.db = db;
    }

    @GetMapping
    public Map<String, Object> view() {
        return Db.map("settings", settings.view(), "jobs", db.rows(
                "SELECT j.id, j.message_id, j.status, j.attempt_count, j.last_error, j.updated_at, "
                        + "g.display_name AS group_name, m.content_text FROM wx_ai_reply_job j "
                        + "JOIN wx_message m ON m.id = j.message_id AND m.deleted_at IS NULL "
                        + "LEFT JOIN wx_group g ON g.account_id = m.account_id "
                        + "AND g.conversation_id = m.conversation_id WHERE j.deleted_at IS NULL "
                        + "ORDER BY j.id DESC LIMIT 30"));
    }

    @PutMapping
    public Map<String, Object> save(@RequestBody JsonNode body) {
        settings.save(body);
        return Db.map("saved", true);
    }

    /** Try the submitted settings without saving them. */
    @PostMapping("/test")
    public Map<String, Object> test(@RequestBody JsonNode body) {
        AiSettings candidate = settings.merge(body);
        client.complete(candidate, null, "请只回复：连接成功", Duration.ofSeconds(30));
        return Db.map("ok", true, "model", candidate.chatModel());
    }
}
