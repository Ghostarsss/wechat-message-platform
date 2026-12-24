package com.wxplatform;

import com.jayway.jsonpath.JsonPath;
import com.wxplatform.message.MessagePersistenceService;
import com.wxplatform.message.WercMessageParser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.net.URI;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class GroupAdminTest {

    @Autowired
    MockMvc mockMvc;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    MessagePersistenceService persistence;
    @Autowired
    WercMessageParser parser;

    @BeforeEach
    @AfterEach
    void clean() {
        for (String table : new String[]{"wx_attachment", "wx_message", "wx_cursor",
                "wx_group", "wx_member", "wx_project", "wx_setting", "wx_group_candidate"}) {
            jdbc.update("DELETE FROM " + table);
        }
    }

    private ResultActions send(MockHttpServletRequestBuilder request, String body) throws Exception {
        return mockMvc.perform(request.header("X-Api-Token", "test-api-token")
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private int create(String path, String body) throws Exception {
        String response = send(post(path), body).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(response, "$.id");
    }

    private int createGroup(String projectIds) throws Exception {
        return create("/api/admin/groups", "{\"accountId\":\"acct_test\","
                + "\"conversationId\":\"group1@chatroom\",\"displayName\":\"测试群\","
                + "\"projectIds\":" + projectIds + "}");
    }

    @Test
    void groupProjectAndClassification() throws Exception {
        persistence.save(parser.parse(TestMessages.text(599, "未开启发现"), null, null));
        send(put("/api/admin/groups/discovery"), "{\"enabled\":true}").andExpect(status().isOk());
        assertNull(persistence.save(parser.parse(TestMessages.text(600, "未登记"), null, null)).messageId());
        mockMvc.perform(get("/api/admin/groups/candidates").header("X-Api-Token", "test-api-token"))
                .andExpect(jsonPath("$.items[0].conversationId").value("group1@chatroom"))
                .andExpect(jsonPath("$.items[0].seenCount").value(1));
        int project = create("/api/admin/projects", "{\"code\":\"P1\",\"name\":\"堆场\"}");
        int other = create("/api/admin/projects", "{\"code\":\"P2\",\"name\":\"其他\"}");
        createGroup("[" + project + "]");
        long message = persistence.save(parser.parse(TestMessages.text(601, "报价"), null, null)).messageId();
        mockMvc.perform(get("/api/admin/groups").header("X-Api-Token", "test-api-token"))
                .andExpect(jsonPath("$[0].collectionEnabled").value(true))
                .andExpect(jsonPath("$[0].projects[0].code").value("P1"));

        send(put("/api/admin/messages/" + message + "/projects"), "{\"projectIds\":[" + other + "]}")
                .andExpect(status().isBadRequest());
        send(put("/api/admin/messages/" + message + "/projects"), "{\"projectIds\":[" + project + "]}")
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/messages").header("X-Api-Token", "test-api-token")
                        .param("projectId", Integer.toString(project)))
                .andExpect(jsonPath("$.total").value(1));
        mockMvc.perform(get("/api/messages").header("X-Api-Token", "test-api-token")
                        .param("projectId", Integer.toString(other)))
                .andExpect(jsonPath("$.total").value(0));
    }

    @Test
    void pausedGroupSkipsMessagesWithoutBlockingTheCursor() throws Exception {
        int group = createGroup("[]");
        send(put("/api/admin/groups/" + group + "/enabled"), "{\"enabled\":false}")
                .andExpect(status().isOk());
        MessagePersistenceService.SaveResult result =
                persistence.save(parser.parse(TestMessages.text(602, "暂停"), null, null));
        assertFalse(result.inserted());
        assertNull(result.messageId());
        assertEquals(602, persistence.currentCursor("acct_test", 0));
        send(put("/api/admin/groups/" + group + "/enabled"), "{\"enabled\":true}")
                .andExpect(status().isOk());
        assertTrue(persistence.save(parser.parse(TestMessages.text(603, "恢复"), null, null)).inserted());
    }

    @Test
    void rolePeriodsCannotOverlap() throws Exception {
        int project = create("/api/admin/projects", "{\"code\":\"P1\",\"name\":\"堆场\"}");
        int member = create("/api/admin/members",
                "{\"accountId\":\"acct_test\",\"wechatId\":\"wxid_a\",\"displayName\":\"成员\"}");
        String role = "{\"projectId\":" + project + ",\"memberId\":" + member + ",\"role\":\"manager\"";
        create("/api/admin/roles", role + ",\"validUntil\":\"2026-12-01T00:00\"}");
        create("/api/admin/roles", role + ",\"validFrom\":\"2026-12-01T00:00\"}");
        send(post("/api/admin/roles"), role + ",\"validFrom\":\"2026-11-01T00:00\"}")
                .andExpect(status().isConflict());
    }

    @Test
    void adminApiRequiresToken() throws Exception {
        mockMvc.perform(get("/api/admin/groups")).andExpect(status().isUnauthorized());
        // Other spellings of the same path must not skip the check.
        mockMvc.perform(get(URI.create("/api;x=1/admin/groups"))).andExpect(status().is4xxClientError());
        mockMvc.perform(get(URI.create("/%61pi/admin/groups"))).andExpect(status().is4xxClientError());
    }
}
