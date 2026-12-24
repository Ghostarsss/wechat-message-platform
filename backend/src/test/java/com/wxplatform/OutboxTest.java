package com.wxplatform;

import com.wxplatform.common.ApiException;
import com.wxplatform.outbox.OutboxService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OutboxTest {

    private static final String ACCOUNT = "acct_test";

    @Autowired
    OutboxService outbox;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    MockMvc mockMvc;

    long groupId;

    @BeforeEach
    void setUp() {
        clean();
        jdbc.update("INSERT INTO wx_group (account_id, conversation_id, display_name) "
                + "VALUES (?, 'group1@chatroom', '测试群')", ACCOUNT);
        groupId = jdbc.queryForObject("SELECT id FROM wx_group", Long.class);
    }

    @AfterEach
    void clean() {
        jdbc.update("DELETE FROM wx_outbox");
        jdbc.update("DELETE FROM wx_group");
    }

    private String statusOf(long id) {
        return jdbc.queryForObject("SELECT status FROM wx_outbox WHERE id = ?", String.class, id);
    }

    private long approved() {
        long id = outbox.createDraft(groupId, null, "你好");
        outbox.review(id, true, null);
        return id;
    }

    @Test
    void onlyApprovedMessagesAreDelivered() throws Exception {
        long id = outbox.createDraft(groupId, null, "你好");
        assertNull(outbox.next(ACCOUNT));
        outbox.review(id, true, "可以");
        assertThrows(ApiException.class, () -> outbox.review(id, false, null));
        mockMvc.perform(get("/api/ingest/outbox/next").param("account_id", ACCOUNT)
                        .header("X-Ingest-Key", "test-ingest-key"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Outbox-Id", Long.toString(id)))
                .andExpect(jsonPath("$.username").value("group1@chatroom"))
                .andExpect(jsonPath("$.text").value("你好"));
        outbox.report(id, ACCOUNT, 202, "{\"data\":{\"state\":\"queued\",\"metadata\":{\"id\":\"s1\"}}}");
        assertEquals("sent", statusOf(id));
        assertNull(outbox.next(ACCOUNT));
    }

    @Test
    void temporaryFailureWaitsAndKeepsTheSameKey() {
        long id = approved();
        String key = outbox.next(ACCOUNT).deliveryKey();
        outbox.report(id, ACCOUNT, 0, "");
        assertEquals("approved", statusOf(id));
        assertNull(outbox.next(ACCOUNT));
        jdbc.update("UPDATE wx_outbox SET next_attempt_at = created_at");
        assertEquals(key, outbox.next(ACCOUNT).deliveryKey());
    }

    @Test
    void definiteAndUnknownResultsAreSeparate() {
        long refused = approved();
        outbox.report(refused, ACCOUNT, 403, "{\"error\":{\"message\":\"missing scope\"}}");
        assertEquals("failed", statusOf(refused));
        long draft = approved();
        outbox.report(draft, ACCOUNT, 200, "{\"data\":{\"state\":\"awaiting_approval\"}}");
        assertEquals("unknown", statusOf(draft));
        outbox.retry(draft);
        assertEquals("approved", statusOf(draft));
    }

    @Test
    void pausedGroupHoldsMessagesBack() {
        approved();
        jdbc.update("UPDATE wx_group SET collection_enabled = FALSE");
        assertNull(outbox.next(ACCOUNT));
        jdbc.update("UPDATE wx_group SET collection_enabled = TRUE");
        assertNotNull(outbox.next(ACCOUNT));
    }
}
