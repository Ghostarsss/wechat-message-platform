package com.wxplatform.mail;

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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/admin/mail")
public class MailController {

    private final MailService mail;

    public MailController(MailService mail) {
        this.mail = mail;
    }

    @GetMapping("/accounts")
    public List<Map<String, Object>> accounts() {
        return mail.accounts();
    }

    /** Body: {"name","host","port","username","password","folder","since","projectId"?} */
    @PostMapping("/accounts")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> create(@RequestBody JsonNode body) {
        return Db.map("id", mail.create(body));
    }

    @PutMapping("/accounts/{id}/enabled")
    public Map<String, Object> enable(@PathVariable long id, @RequestBody JsonNode body) {
        mail.enable(id, Inputs.flag(body, "enabled", true));
        return Db.map("saved", true);
    }

    @DeleteMapping("/accounts/{id}")
    public Map<String, Object> delete(@PathVariable long id) {
        mail.delete(id);
        return Db.map("deleted", true);
    }

    @GetMapping("/messages")
    public List<Map<String, Object>> messages(@RequestParam(required = false) String keyword,
                                              @RequestParam(defaultValue = "0") int page) {
        return mail.messages(keyword, page);
    }
}
