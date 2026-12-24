package com.wxplatform;

import com.wxplatform.ai.AiClient;
import com.wxplatform.ai.AiReplyWorker;
import com.wxplatform.common.ApiException;
import com.wxplatform.message.MessagePersistenceService;
import com.wxplatform.message.WercMessageParser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AiReplyTest {

    @Autowired
    MockMvc mockMvc;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    MessagePersistenceService persistence;
    @Autowired
    WercMessageParser parser;
    @Autowired
    AiReplyWorker worker;
    @MockitoBean
    AiClient aiClient;

    @BeforeEach
    void setUp() throws Exception {
        clean();
        jdbc.update("INSERT INTO wx_group (account_id, conversation_id, display_name) "
                + "VALUES ('acct_test', 'group1@chatroom', '测试群')");
        saveSettings("{\"apiKey\":\"sk-secret-value\",\"botWechatId\":\"wxid_bot\"}")
                .andExpect(status().isOk());
        when(aiClient.complete(any(), any(), any(), any())).thenReturn("请问需要什么协助？");
    }

    @AfterEach
    void clean() {
        for (String table : new String[]{"wx_outbox", "wx_ai_reply_job", "wx_attachment",
                "wx_message", "wx_cursor", "wx_group", "wx_setting"}) {
            jdbc.update("DELETE FROM " + table);
        }
    }

    private ResultActions saveSettings(String body) throws Exception {
        return mockMvc.perform(put("/api/admin/ai").header("X-Api-Token", "test-api-token")
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private void receive(String row) {
        persistence.save(parser.parse(TestMessages.live(row), null, null));
    }

    private static String mention(long position, String text) {
        return TestMessages.text(position, text)
                .replace("\"member_ids\":[]", "\"member_ids\":[\"wxid_bot\"]");
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    @Test
    void mentionCreatesOneReplyForReview() {
        receive(TestMessages.text(700, "堆场有三个门"));
        receive(mention(701, "@机器人 门怎么安排"));
        receive(mention(701, "@机器人 门怎么安排"));
        assertEquals(1, count("wx_ai_reply_job"));
        worker.run();
        worker.run();
        verify(aiClient).complete(any(), any(), contains("堆场有三个门"), any());
        assertEquals("pending_review", jdbc.queryForObject("SELECT status FROM wx_outbox", String.class));
        assertEquals("completed", jdbc.queryForObject("SELECT status FROM wx_ai_reply_job", String.class));
    }

    @Test
    void lateConfirmedMentionIsAnswered() {
        receive(mention(702, "@机器人 在吗").replace("wechat_message_database", "pending"));
        assertEquals(0, count("wx_ai_reply_job"));
        receive(mention(702, "@机器人 在吗"));
        assertEquals(1, count("wx_message"));
        assertEquals(1, count("wx_ai_reply_job"));
        assertEquals("wechat_message_database",
                jdbc.queryForObject("SELECT sender_source FROM wx_message", String.class));
    }

    @Test
    void quoteCardIsAnsweredWithItsVerifiedSource() {
        receive(TestMessages.text(720, "门宽定为四米").replace("9007199254741999", "18446744073709551615"));
        receive(TestMessages.quote(721, "@机器人 为什么", "18446744073709551615", "被改过的预览")
                .replace("\"member_ids\":[]", "\"member_ids\":[\"wxid_bot\"]"));
        assertEquals("QUEUED", reason(721));
        worker.run();
        verify(aiClient).complete(any(), any(), contains("引用的原消息（wxid_sender1"), any());
        assertEquals("QUOTE", jdbc.queryForObject("SELECT send_mode FROM wx_outbox", String.class));
        assertEquals(reasonId(721), jdbc.queryForObject("SELECT source_message_id FROM wx_outbox", Long.class));
    }

    @Test
    void quotedTextOfAnotherConversationIsNotUsed() {
        receive(TestMessages.quote(722, "@机器人 看看", "1", "其他群的内容")
                .replace("\"member_ids\":[]", "\"member_ids\":[\"wxid_bot\"]")
                .replace("\"target\":{\"conversation\":\"group1@chatroom\"",
                        "\"target\":{\"conversation\":\"group2@chatroom\""));
        worker.run();
        verify(aiClient).complete(any(), any(), argThat(text -> !text.contains("其他群的内容")), any());
    }

    private Long reasonId(long position) {
        return jdbc.queryForObject("SELECT id FROM wx_message WHERE position = ?", Long.class, position);
    }

    private String reason(long position) {
        return jdbc.queryForObject("SELECT reply_reason FROM wx_message WHERE position = ?",
                String.class, position);
    }

    @Test
    void oldMessagesNeverGetAReplyEvenWhenTheAuthorIsConfirmedLater() {
        String old = mention(710, "@机器人 去年的问题");
        persistence.save(parser.parse(old.replace("wechat_message_database", "pending"), null, null));
        receive(mention(710, "@机器人 去年的问题"));
        assertEquals("NOT_LIVE", reason(710));
        assertEquals(0, count("wx_ai_reply_job"));
    }

    @Test
    void reasonExplainsWhyThereIsNoReply() {
        receive(TestMessages.text(711, "普通消息"));
        assertEquals("NOT_MENTIONED", reason(711));
        receive(mention(712, "自己").replace("wxid_sender1", "wxid_bot"));
        assertEquals("SELF", reason(712));
        receive(mention(713, "@机器人").replace("wechat_message_database", "pending"));
        assertEquals("WAITING_AUTHOR", reason(713));
        receive(mention(713, "@机器人"));
        assertEquals("QUEUED", reason(713));
    }

    @Test
    void approvalCanBeTurnedOff() throws Exception {
        saveSettings("{\"requireApproval\":false}").andExpect(status().isOk());
        receive(mention(703, "@机器人 你好"));
        worker.run();
        assertEquals("approved", jdbc.queryForObject("SELECT status FROM wx_outbox", String.class));
    }

    @Test
    void failedModelCallIsRetriedLater() {
        when(aiClient.complete(any(), any(), any(), any()))
                .thenThrow(new ApiException(502, "AI_FAILED", "AI 服务返回 HTTP 500"));
        receive(mention(704, "@机器人 你好"));
        worker.run();
        assertEquals("queued", jdbc.queryForObject("SELECT status FROM wx_ai_reply_job", String.class));
        assertEquals("AI 服务返回 HTTP 500",
                jdbc.queryForObject("SELECT last_error FROM wx_ai_reply_job", String.class));
        assertEquals(0, count("wx_outbox"));
    }

    @Test
    void savedKeyIsNeverReturnedAndNotSentToAnotherAddress() throws Exception {
        mockMvc.perform(get("/api/admin/ai").header("X-Api-Token", "test-api-token"))
                .andExpect(jsonPath("$.settings.hasKey").value(true))
                .andExpect(content().string(not(containsString("sk-secret-value"))))
                .andExpect(content().string(not(containsString("encryptedKey"))));
        saveSettings("{\"baseUrl\":\"https://other.example.com/v1\"}").andExpect(status().isBadRequest());
        String stored = jdbc.queryForObject("SELECT setting_json FROM wx_setting", String.class);
        assertEquals(-1, stored.indexOf("sk-secret-value"));
    }
}
