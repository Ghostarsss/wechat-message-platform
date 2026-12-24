package com.wxplatform;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ApiTest {

    @Autowired
    MockMvc mockMvc;
    @Autowired
    JdbcTemplate jdbc;

    @BeforeEach
    void clean() {
        jdbc.update("DELETE FROM wx_attachment");
        jdbc.update("DELETE FROM wx_message");
        jdbc.update("DELETE FROM wx_cursor");
        jdbc.update("DELETE FROM wx_quarantine");
        TestMessages.register(jdbc);
    }

    private String ingestBody(long position, String rawRow) {
        return "{\"account_id\":\"acct_test\",\"position\":" + position
                + ",\"event\":" + rawRow + "}";
    }

    @Test
    void ingestRequiresKeyAndIsIdempotent() throws Exception {
        String body = ingestBody(301, TestMessages.text(301, "采集测试"));
        mockMvc.perform(post("/api/ingest/messages")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/ingest/messages")
                        .header("X-Ingest-Key", "test-ingest-key")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.inserted").value(true))
                .andExpect(jsonPath("$.outcome").value("STORED"));
        // Collector retry: same message again, no duplicate.
        mockMvc.perform(post("/api/ingest/messages")
                        .header("X-Ingest-Key", "test-ingest-key")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.inserted").value(false))
                .andExpect(jsonPath("$.outcome").value("DUPLICATE"));
    }

    @Test
    void messagesOutsideTheRegisteredGroupsAreSkipped() throws Exception {
        String other = TestMessages.text(310, "私聊").replace("group1@chatroom", "wxid_friend");
        mockMvc.perform(post("/api/ingest/messages").header("X-Ingest-Key", "test-ingest-key")
                        .contentType(MediaType.APPLICATION_JSON).content(ingestBody(310, other)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outcome").value("SKIPPED"));
        mockMvc.perform(get("/api/messages").header("X-Api-Token", "test-api-token"))
                .andExpect(jsonPath("$.total").value(0));
    }

    @Test
    void oneBadMessageIsQuarantinedAndTheNextIsStored() throws Exception {
        String bad = TestMessages.text(311, "超长").replace("9007199254741999", "9".repeat(80));
        mockMvc.perform(post("/api/ingest/messages").header("X-Ingest-Key", "test-ingest-key")
                        .contentType(MediaType.APPLICATION_JSON).content(ingestBody(311, bad)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outcome").value("QUARANTINED"));
        mockMvc.perform(post("/api/ingest/messages").header("X-Ingest-Key", "test-ingest-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(ingestBody(312, TestMessages.text(312, "正常"))))
                .andExpect(jsonPath("$.outcome").value("STORED"));
        mockMvc.perform(get("/api/admin/quarantine").header("X-Api-Token", "test-api-token"))
                .andExpect(jsonPath("$[0].reason").value("STORE_FAILED"))
                .andExpect(jsonPath("$[0].groupName").value("测试群"));
    }

    @Test
    void queryApisRequireTokenAndFilter() throws Exception {
        mockMvc.perform(post("/api/ingest/messages")
                        .header("X-Ingest-Key", "test-ingest-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(ingestBody(302, TestMessages.text(302, "项目报价已发"))))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/ingest/messages")
                        .header("X-Ingest-Key", "test-ingest-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(ingestBody(303, TestMessages.image(303))))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/messages"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/messages")
                        .header("X-Api-Token", "test-api-token")
                        .param("keyword", "报价"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.records[0].position").value(302));
        mockMvc.perform(get("/api/messages")
                        .header("X-Api-Token", "test-api-token")
                        .param("messageType", "3")
                        .param("conversationId", "group1@chatroom"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1));
        mockMvc.perform(get("/api/messages")
                        .header("X-Api-Token", "test-api-token")
                        .param("size", "999"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/collector/status")
                        .header("X-Api-Token", "test-api-token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.persistedPosition").value(303));
        mockMvc.perform(get("/api/health"))
                .andExpect(status().isOk());
    }
}
