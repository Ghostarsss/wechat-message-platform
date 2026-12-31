package com.wxplatform.crm;

import com.wxplatform.common.Actor;
import com.wxplatform.common.ApiException;
import com.wxplatform.common.Db;
import com.wxplatform.common.Inputs;
import com.wxplatform.config.WercProperties;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

import java.util.*;

@RestController
@RequestMapping("/api/admin/crm")
public class CrmController {
    private final Db db;
    private final WercProperties properties;

    public CrmController(Db db, WercProperties properties) {
        this.db = db;
        this.properties = properties;
    }

    private String account() {
        String account = properties.getAccountId();
        Inputs.check(account != null && !account.isBlank(), "请先配置采集账号 WERC_ACCOUNT_ID");
        return account;
    }

    private static final String SUMMARY = "c.id, a.customer_name, c.full_name, c.department, c.job_title, c.job_level";
    private static final String FROM = " FROM crm_contact c JOIN crm_customer a ON a.id=c.customer_id "
            + "LEFT JOIN crm_wechat_binding b ON b.contact_id=c.id AND b.account_id=c.account_id WHERE c.account_id=?";

    @GetMapping("/contacts")
    public List<Map<String, Object>> contacts() {
        return db.rows("SELECT " + SUMMARY + ", b.wechat_name, b.contact_id AS bound_id, c.revision" + FROM
                + " ORDER BY c.updated_at DESC, c.id DESC", account());
    }

    /** 仅返回本页涉及的身份摘要，不把电话、邮箱和备注发给朋友圈。 */
    @PostMapping("/names")
    public List<Map<String, Object>> names(@RequestBody JsonNode body) {
        JsonNode ids = body.path("usernames");
        Inputs.check(ids.isArray() && ids.size() <= 500, "一次最多查询 500 人");
        if (ids.isEmpty()) return List.of();
        List<Object> args = new ArrayList<>();
        args.add(account());
        for (JsonNode id : ids) {
            Inputs.check(id.isString() && id.asString().length() <= 191, "微信标识无效");
            args.add(id.asString());
        }
        return db.rows("SELECT " + SUMMARY + ", b.wechat_id" + FROM + " AND b.wechat_id IN ("
                + String.join(",", Collections.nCopies(ids.size(), "?")) + ")", args.toArray());
    }

    @PostMapping("/profile")
    public Map<String, Object> profile(@RequestBody JsonNode body) {
        boolean byId = body.hasNonNull("id");
        String account = account();
        Map<String, Object> contact = db.one("SELECT " + SUMMARY
                + ", c.phone, c.email, c.notes, c.revision, b.wechat_name, b.contact_id AS bound_id" + FROM
                + (byId ? " AND c.id=?" : " AND b.wechat_id=?"), account,
                byId ? Inputs.id(body.path("id"), "联系人") : wechat(body));
        Inputs.check(!byId || contact != null, "联系人不存在");
        return Db.map("contact", contact, "customers", db.rows("SELECT customer_name FROM crm_customer "
                + "WHERE account_id=? ORDER BY customer_name", account), "available",
                contact != null ? List.of() : db.rows("SELECT " + SUMMARY + ", c.revision" + FROM
                        + " AND b.contact_id IS NULL ORDER BY a.customer_name,c.full_name", account));
    }

    private static String wechat(JsonNode body) {
        return Inputs.wechatId(Inputs.text(body, "username", "微信联系人", 191));
    }

    private long lockContact(JsonNode body, String account) {
        long id = Inputs.id(body.path("id"), "联系人");
        long revision = Inputs.id(body.path("revision"), "档案版本");
        if (!db.exists("SELECT id FROM crm_contact WHERE account_id=? AND id=? AND revision=? FOR UPDATE",
                account, id, revision)) throw ApiException.conflict("档案已变化，请重新打开");
        return id;
    }

    @PostMapping("/save")
    @Transactional
    public Map<String, Object> save(@RequestBody JsonNode body) {
        String account = account();
        boolean edit = body.hasNonNull("id");
        long id = edit ? lockContact(body, account) : 0;
        String customer = Inputs.text(body, "customerName", "客户名称", 191);
        String name = Inputs.text(body, "fullName", "姓名", 100);
        String department = Inputs.optionalText(body, "department", "部门", 100);
        String title = Inputs.optionalText(body, "jobTitle", "职务", 100);
        String level = Inputs.optionalText(body, "jobLevel", "职级", 64);
        String phone = Inputs.optionalText(body, "phone", "电话", 40);
        String email = Inputs.optionalText(body, "email", "邮箱", 254);
        String notes = Inputs.optionalText(body, "notes", "备注", 1000);
        db.update("INSERT INTO crm_customer(account_id,customer_name) VALUES (?,?) ON DUPLICATE KEY UPDATE id=id",
                account, customer);
        long customerId = Db.number(db.one("SELECT id FROM crm_customer WHERE account_id=? AND customer_name=?",
                account, customer), "id");
        if (edit) {
            db.update("UPDATE crm_contact SET customer_id=?,full_name=?,department=?,job_title=?,job_level=?,"
                    + "phone=?,email=?,notes=?,revision=revision+1 WHERE account_id=? AND id=?",
                    customerId, name, department, title, level, phone, email, notes, account, id);
        } else {
            String username = wechat(body);
            id = db.insert("INSERT INTO crm_contact(account_id,customer_id,full_name,department,job_title,job_level,"
                    + "phone,email,notes) VALUES (?,?,?,?,?,?,?,?,?)", account, customerId, name, department,
                    title, level, phone, email, notes);
            bind(account, username, id, body);
        }
        db.audit(edit ? "crm.updated" : "crm.created_and_bound", Actor.name(), Db.map("contactId", id));
        return Db.map("id", id);
    }

    private void bind(String account, String username, long id, JsonNode body) {
        try {
            db.update("INSERT INTO crm_wechat_binding(account_id,wechat_id,contact_id,wechat_name) VALUES (?,?,?,?)",
                    account, username, id, Inputs.optionalText(body, "wechatName", "微信显示名", 255));
        } catch (DuplicateKeyException e) {
            throw ApiException.conflict("微信或联系人已绑定，请刷新后确认");
        }
    }

    @PostMapping("/binding")
    @Transactional
    public Map<String, Object> binding(@RequestBody JsonNode body) {
        String account = account();
        long id = lockContact(body, account);
        boolean remove = Inputs.flag(body, "unbind", false);
        if (remove) {
            Inputs.check(db.update("DELETE FROM crm_wechat_binding WHERE account_id=? AND contact_id=?",
                    account, id) == 1, "该联系人尚未绑定");
        } else {
            bind(account, wechat(body), id, body);
        }
        db.update("UPDATE crm_contact SET revision=revision+1 WHERE account_id=? AND id=?", account, id);
        db.audit(remove ? "crm.unbound" : "crm.bound", Actor.name(), Db.map("contactId", id));
        return Db.map("id", id);
    }
}
