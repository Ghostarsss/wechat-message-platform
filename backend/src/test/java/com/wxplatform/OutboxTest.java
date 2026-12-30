package com.wxplatform;

import com.wxplatform.common.ApiException;
import com.wxplatform.outbox.OutboxService;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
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
        jdbc.update("DELETE FROM wx_message");
        jdbc.update("DELETE FROM wx_group");
    }

    private String statusOf(long id) {
        return jdbc.queryForObject("SELECT status FROM wx_outbox WHERE id = ?", String.class, id);
    }

    private long approved() {
        long id = outbox.createDraft(groupId, null, "你好");
        outbox.review(id, true, null, 1);
        return id;
    }

    @Test
    void composeAndConfirmTargetsOnlySelectedGroupWithSameName() throws Exception {
        jdbc.update("INSERT INTO wx_group (account_id, conversation_id, display_name) "
                + "VALUES (?, 'group2@chatroom', '测试群')", ACCOUNT);
        long target = jdbc.queryForObject("SELECT id FROM wx_group WHERE conversation_id='group2@chatroom'", Long.class);
        mockMvc.perform(get("/api/admin/outbox/delivery").header("X-Api-Token", "test-api-token"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.delivery").exists());
        String created = mockMvc.perform(post("/api/admin/outbox").header("X-Api-Token", "test-api-token")
                        .contentType("application/json").content("{\"groupId\":" + target + ",\"body\":\"群通知\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        Number id = JsonPath.read(created, "$.id");
        assertNull(outbox.claim(ACCOUNT, "test", true));
        mockMvc.perform(post("/api/admin/outbox/" + id + "/review").header("X-Api-Token", "test-api-token")
                        .contentType("application/json").content("{\"decision\":\"approve\",\"revision\":1}"))
                .andExpect(status().isOk());
        assertNull(outbox.claim("different_account", "test", true));
        var delivery = outbox.claim(ACCOUNT, "test", true);
        assertEquals("/api/v1/messages/send-text", delivery.path());
        assertEquals("group2@chatroom", JsonPath.<String>read(delivery.requestBody(), "$.username"));
        assertEquals("群通知", JsonPath.<String>read(delivery.requestBody(), "$.text"));
        assertNull(outbox.claim(ACCOUNT, "test", true));
    }

    @Test
    void onlyApprovedMessagesAreDelivered() throws Exception {
        long id = outbox.createDraft(groupId, null, "你好");
        assertNull(outbox.claim(ACCOUNT, "test", true));
        outbox.review(id, true, "可以", 1);
        assertThrows(ApiException.class, () -> outbox.review(id, false, null, 1));
        mockMvc.perform(get("/api/ingest/outbox/next").param("account_id", ACCOUNT)
                        .header("X-Ingest-Key", "test-ingest-key"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Outbox-Id", Long.toString(id)))
                .andExpect(jsonPath("$.username").value("group1@chatroom"))
                .andExpect(jsonPath("$.text").value("你好"));
        outbox.report(id, ACCOUNT, null, 202, "{\"data\":{\"state\":\"queued\",\"metadata\":{\"id\":\"s1\"}}}");
        assertEquals("submitted", statusOf(id));
        assertNull(outbox.claim(ACCOUNT, "test", true));
    }

    @Test
    void temporaryFailureWaitsAndKeepsTheSameKey() {
        long id = approved();
        String key = outbox.claim(ACCOUNT, "test", true).deliveryKey();
        outbox.report(id, ACCOUNT, null, 0, "");
        assertEquals("approved", statusOf(id));
        assertNull(outbox.claim(ACCOUNT, "test", true));
        jdbc.update("UPDATE wx_outbox SET next_attempt_at = created_at");
        assertEquals(key, outbox.claim(ACCOUNT, "test", true).deliveryKey());
    }

    @Test
    void definiteAndUnknownResultsAreSeparate() {
        long refused = approved();
        outbox.claim(ACCOUNT, "test", true);
        outbox.report(refused, ACCOUNT, null, 403, "{\"error\":{\"message\":\"missing scope\"}}");
        assertEquals("failed", statusOf(refused));
        long draft = approved();
        outbox.claim(ACCOUNT, "test", true);
        outbox.report(draft, ACCOUNT, null, 200, "{\"data\":{\"state\":\"awaiting_approval\"}}");
        assertEquals("unknown", statusOf(draft));
        outbox.retry(draft);
        assertEquals("approved", statusOf(draft));
    }

    private long reply(boolean approved) {
        jdbc.update("DELETE FROM wx_message");
        jdbc.update("INSERT INTO wx_message (account_id, position, native_message_id, conversation_id, "
                + "message_type, raw_json) VALUES (?, 77, '18446744073709551615', 'group1@chatroom', 49, '{}')",
                ACCOUNT);
        long message = jdbc.queryForObject("SELECT id FROM wx_message", Long.class);
        outbox.createReply(groupId, message, "收到", "reply-key-000000001", "test", approved);
        return jdbc.queryForObject("SELECT id FROM wx_outbox", Long.class);
    }

    @Test
    void replyQuotesTheMessageItselfWithItsFullId() {
        long id = reply(false);
        outbox.review(id, true, null, 1);
        assertNull(outbox.claim(ACCOUNT, "old", false));
        OutboxService.Delivery delivery = outbox.claim(ACCOUNT, "test", true);
        assertEquals("/api/v1/messages/send/quote", delivery.path());
        assertEquals("18446744073709551615", JsonPath.read(delivery.requestBody(), "$.message.server_id"));
        assertEquals(Integer.valueOf(77), JsonPath.read(delivery.requestBody(), "$.message.position"));

        // 明确拒绝后不会自动改用文字，由管理员决定。
        outbox.report(id, ACCOUNT, delivery.epoch(), 422,
                "{\"error\":{\"code\":\"QUOTE_SOURCE_TYPE_UNSUPPORTED\",\"message\":\"x\"}}");
        assertEquals("failed", statusOf(id));
        assertNull(outbox.claim(ACCOUNT, "test", true));
        outbox.sendAsText(id);
        OutboxService.Delivery text = outbox.claim(ACCOUNT, "test", true);
        assertEquals("/api/v1/messages/send-text", text.path());
        assertNotEquals(delivery.deliveryKey(), text.deliveryKey());
    }

    @Test
    void expiredLeaseIsTakenOverAndTheOldResultIsIgnored() {
        long id = approved();
        OutboxService.Delivery first = outbox.claim(ACCOUNT, "a", true);
        assertNull(outbox.claim(ACCOUNT, "b", true));
        jdbc.update("UPDATE wx_outbox SET lease_until = created_at - INTERVAL 1 DAY");
        OutboxService.Delivery second = outbox.claim(ACCOUNT, "b", true);
        assertEquals(first.deliveryKey(), second.deliveryKey());
        outbox.report(id, ACCOUNT, first.epoch(), 403, "{}");
        assertEquals("sending", statusOf(id));
    }

    @Test
    void autoApprovedReplyGoesBackToReviewWhenTheSettingChanged() {
        long id = reply(true);
        // 当前设置要求审核。
        assertNull(outbox.claim(ACCOUNT, "test", true));
        assertEquals("pending_review", statusOf(id));
    }

    @Test
    void staleReplyIsNotSentButAnUnansweredOneStaysUnknown() {
        long id = reply(false);
        outbox.review(id, true, null, 1);
        jdbc.update("UPDATE wx_outbox SET expires_at = created_at - INTERVAL 1 DAY");
        assertNull(outbox.claim(ACCOUNT, "test", true));
        assertEquals("failed", statusOf(id));
        outbox.retry(id);
        outbox.claim(ACCOUNT, "test", true);
        outbox.report(id, ACCOUNT, null, 0, "");
        jdbc.update("UPDATE wx_outbox SET expires_at = created_at - INTERVAL 1 DAY, next_attempt_at = created_at");
        assertNull(outbox.claim(ACCOUNT, "test", true));
        assertEquals("unknown", statusOf(id));
        assertThrows(ApiException.class, () -> outbox.sendAsText(id));
    }

    @Test
    void editedDraftMustBeReviewedAgain() {
        long id = outbox.createDraft(groupId, null, "你好");
        outbox.edit(id, 1, "修改后");
        assertThrows(ApiException.class, () -> outbox.review(id, true, null, 1));
        outbox.review(id, true, null, 2);
        assertNotNull(outbox.claim(ACCOUNT, "test", true));
    }

    @Test
    void laterStatusUpdatesTheItem() {
        long id = approved();
        outbox.claim(ACCOUNT, "test", true);
        outbox.report(id, ACCOUNT, null, 200, "{\"data\":{\"state\":\"queued\",\"metadata\":{\"id\":\"s9\"}}}");
        jdbc.update("UPDATE wx_outbox SET next_attempt_at = created_at");
        assertEquals("s9", outbox.checks(ACCOUNT).get(0).operationId());
        assertEquals(0, outbox.checks(ACCOUNT).size());
        outbox.reportCheck(id, ACCOUNT, 200,
                "{\"data\":{\"state\":\"recipient_confirmed\",\"metadata\":{\"id\":\"s9\"}}}");
        assertEquals("confirmed", statusOf(id));
    }

    @Test
    void pausedGroupHoldsMessagesBack() {
        approved();
        jdbc.update("UPDATE wx_group SET collection_enabled = FALSE");
        assertNull(outbox.claim(ACCOUNT, "test", true));
        jdbc.update("UPDATE wx_group SET collection_enabled = TRUE");
        assertNotNull(outbox.claim(ACCOUNT, "test", true));
    }
}
