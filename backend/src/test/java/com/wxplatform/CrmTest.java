package com.wxplatform;

import com.wxplatform.common.ApiException;
import com.wxplatform.crm.CrmController;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("test")
class CrmTest {
    @Autowired CrmController crm;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;

    @Test
    void bindsEditsAndReusesWithoutMatchingByNickname() {
        String user = "wxid_" + UUID.randomUUID();
        var input = json.createObjectNode().put("username", user).put("wechatName", "小明")
                .put("customerName", user + "科技").put("fullName", "王明").put("jobLevel", "P6")
                .put("phone", "123").put("notes", "私密");
        var id = crm.save(input).get("id");
        var query = json.createObjectNode();
        query.putArray("usernames").add(user).add(user.toUpperCase());
        assertThrows(ApiException.class, () -> crm.save(input));
        crm.save(input.put("username", user.toUpperCase()).put("fullName", "张明"));
        assertEquals(2, crm.names(query).size());
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM crm_contact c JOIN crm_customer a "
                + "ON a.id=c.customer_id WHERE a.customer_name=?", Integer.class, user + "科技"));
        input.put("id", ((Number) id).longValue()).put("revision", 1).put("fullName", "王明").put("jobLevel", "P7");
        crm.save(input);
        assertThrows(ApiException.class, () -> crm.save(input));
        var summary = crm.names(query).stream().filter(r -> user.equals(r.get("wechatId"))).findFirst().orElseThrow();
        assertEquals("P7", summary.get("jobLevel"));
        assertFalse(summary.containsKey("phone") || summary.containsKey("notes"));
        crm.binding(input.put("unbind", true).put("revision", 2));
        assertEquals(1, crm.names(query).size());
        assertNotNull(crm.profile(input).get("contact"));
        crm.binding(input.put("unbind", false).put("revision", 3).put("username", user));
        assertEquals(2, crm.names(query).size());
        assertTrue(crm.contacts().stream().anyMatch(c -> id.equals(c.get("boundId"))));
    }
}
