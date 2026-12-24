package com.wxplatform;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class CollectorTest {

    @Autowired
    MockMvc mockMvc;
    @Autowired
    JdbcTemplate jdbc;

    String key;
    long id;

    @BeforeEach
    void setUp() throws Exception {
        clean();
        TestMessages.register(jdbc);
        String created = admin("{\"name\":\"测试电脑\",\"accountId\":\"acct_test\",\"sourceInstance\":\"pc1\"}")
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        id = ((Number) JsonPath.read(created, "$.id")).longValue();
        String code = JsonPath.read(created, "$.code");
        String bound = bind(code).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        key = JsonPath.read(bound, "$.key");
        bind(code).andExpect(status().isUnauthorized());
    }

    @AfterEach
    void clean() {
        for (String table : new String[]{"collector_instance", "wx_attachment", "wx_message", "wx_cursor",
                "wx_quarantine", "wx_group"}) {
            jdbc.update("DELETE FROM " + table);
        }
    }

    private ResultActions admin(String body) throws Exception {
        return mockMvc.perform(post("/api/admin/collectors").header("X-Api-Token", "test-api-token")
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private ResultActions bind(String code) throws Exception {
        return mockMvc.perform(post("/api/ingest/bind").contentType(MediaType.APPLICATION_JSON)
                .content("{\"code\":\"" + code + "\"}"));
    }

    private ResultActions send(String path, String body) throws Exception {
        return mockMvc.perform(post("/api/ingest" + path).header("X-Ingest-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private void push(long position, String row) throws Exception {
        send("/messages", "{\"position\":" + position + ",\"event\":" + row + "}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.outcome").value("STORED"));
    }

    @Test
    void keyIsBoundToItsAccountAndStoredAsHash() throws Exception {
        assertFalse(jdbc.queryForObject("SELECT key_hash FROM collector_instance", String.class).contains(key));
        mockMvc.perform(get("/api/ingest/config").header("X-Ingest-Key", key))
                .andExpect(jsonPath("$.groups[0]").value("group1@chatroom"))
                .andExpect(jsonPath("$.source_instance").value("pc1"))
                .andExpect(jsonPath("$.send_allowed").value(false));
        send("/messages", "{\"account_id\":\"other\",\"position\":1,\"event\":{}}")
                .andExpect(status().isForbidden());
        send("/outbox/claim", "{}").andExpect(status().isForbidden());
        mockMvc.perform(put("/api/admin/collectors/" + id).header("X-Api-Token", "test-api-token")
                .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":false,\"canSend\":false}"));
        send("/heartbeat", "{}").andExpect(status().isUnauthorized());
    }

    @Test
    void heartbeatShowsOnlineAndReportsScopeChanges() throws Exception {
        String before = JsonPath.read(send("/heartbeat", "{\"status\":{\"version\":\"1.0\"}}")
                .andReturn().getResponse().getContentAsString(), "$.config_version");
        mockMvc.perform(get("/api/admin/collectors").header("X-Api-Token", "test-api-token"))
                .andExpect(jsonPath("$[0].online").value(true))
                .andExpect(jsonPath("$[0].heartbeat.version").value("1.0"));
        jdbc.update("UPDATE wx_group SET collection_enabled = FALSE");
        String after = JsonPath.read(send("/heartbeat", "{\"status\":{}}")
                .andReturn().getResponse().getContentAsString(), "$.config_version");
        assertFalse(before.equals(after));
    }

    @Test
    void voiceIsUploadedThenTranscribed() throws Exception {
        push(41, TestMessages.voice(41));
        String job = send("/media/claim", "{}").andExpect(status().isOk())
                .andExpect(jsonPath("$.action").value("DOWNLOAD"))
                .andExpect(jsonPath("$.media_kind").value("VOICE"))
                .andReturn().getResponse().getContentAsString();
        long media = ((Number) JsonPath.read(job, "$.id")).longValue();
        send("/media/claim", "{}").andExpect(status().isNoContent());
        mockMvc.perform(multipart("/api/ingest/media/" + media + "/content")
                        .file(new MockMultipartFile("file", "v.wav", "audio/wav", new byte[]{1, 2, 3}))
                        .param("account_id", "acct_test").param("lease_epoch", "1").header("X-Ingest-Key", key))
                .andExpect(jsonPath("$.stored").value(true));
        send("/media/claim", "{}").andExpect(jsonPath("$.action").value("TRANSCRIBE"));
        // 过期的领取编号不会写入结果。
        send("/media/" + media + "/result", "{\"lease_epoch\":1,\"transcript\":\"旧\"}").andExpect(status().isOk());
        assertEquals("PENDING", jdbc.queryForObject("SELECT transcript_status FROM wx_attachment", String.class));
        send("/media/" + media + "/result", "{\"lease_epoch\":2,\"transcript\":\"明天开门\"}")
                .andExpect(status().isOk());
        assertEquals("明天开门", jdbc.queryForObject("SELECT content_text FROM wx_message", String.class));
        assertEquals("DONE", jdbc.queryForObject("SELECT transcript_status FROM wx_attachment", String.class));
    }

    @Test
    void permanentDownloadFailureIsNotRetried() throws Exception {
        push(42, TestMessages.image(42));
        String job = send("/media/claim", "{}").andReturn().getResponse().getContentAsString();
        send("/media/" + JsonPath.read(job, "$.id") + "/result",
                "{\"lease_epoch\":1,\"error\":\"已过期\",\"permanent\":true}").andExpect(status().isOk());
        assertEquals("UNSUPPORTED", jdbc.queryForObject("SELECT status FROM wx_attachment", String.class));
        send("/media/claim", "{}").andExpect(status().isNoContent());
    }
}
