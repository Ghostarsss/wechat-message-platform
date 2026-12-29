package com.wxplatform.history;

import com.wxplatform.common.Inputs;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import java.util.Map;

/** 自动加载历史聊天数据：手动触发、异步执行，页面轮询状态看进度。 */
@RestController
@RequestMapping("/api/admin/history-recovery")
public class HistoryRecoveryController {

    private final HistoryRecoveryService recovery;

    public HistoryRecoveryController(HistoryRecoveryService recovery) {
        this.recovery = recovery;
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        return recovery.status();
    }

    /** Body: {"groupId":123,"restart":false}，groupId 缺省为全部已注册群。 */
    @PostMapping("/start")
    public Map<String, Object> start(@RequestBody(required = false) JsonNode body) {
        Long groupId = body != null && body.hasNonNull("groupId")
                ? Inputs.id(body.path("groupId"), "群") : null;
        boolean restart = body != null && Inputs.flag(body, "restart", false);
        return recovery.start(groupId, restart);
    }
}
