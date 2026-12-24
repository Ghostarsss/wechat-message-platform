package com.wxplatform.report;

import com.fasterxml.jackson.databind.JsonNode;
import com.wxplatform.common.Db;
import com.wxplatform.common.Inputs;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/admin/reports")
public class ReportAdminController {

    private final ReportService reports;

    public ReportAdminController(ReportService reports) {
        this.reports = reports;
    }

    @GetMapping
    public Map<String, Object> view() {
        return Db.map("schedule", reports.schedule(), "running", reports.running(),
                "reports", reports.reports());
    }

    @PutMapping
    public Map<String, Object> save(@RequestBody JsonNode body) {
        reports.saveSchedule(body);
        return Db.map("saved", true);
    }

    /** Generation continues in the background; the result appears in the list. */
    @PostMapping("/run")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, Object> run(@RequestBody JsonNode body) {
        String type = Inputs.text(body, "type", "报告类型", 10);
        Inputs.check(type.equals("daily") || type.equals("weekly"), "报告类型无效");
        reports.runNow(type);
        return Db.map("started", true);
    }
}
