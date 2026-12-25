package com.wxplatform;

import com.jayway.jsonpath.JsonPath;
import com.wxplatform.history.ImportService;
import com.wxplatform.message.MessagePersistenceService;
import com.wxplatform.message.NativeId;
import com.wxplatform.message.WercMessageParser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ImportTest {

    private static final long JAN_2 = 1767312000L; // 2026-01-02 08:00 +08:00

    @Autowired
    MockMvc mockMvc;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    ImportService imports;
    @Autowired
    MessagePersistenceService persistence;
    @Autowired
    WercMessageParser parser;

    @BeforeEach
    void setUp() {
        clean();
        TestMessages.register(jdbc);
    }

    @AfterEach
    void clean() {
        for (String table : new String[]{"import_batch", "wx_attachment", "wx_message", "wx_cursor", "wx_group"}) {
            jdbc.update("DELETE FROM " + table);
        }
    }

    private static String row(String id, long time, String text) {
        return row("group1@chatroom", id, time, text, "text");
    }

    private static String row(String group, String id, long time, String text, String status) {
        return "{\"username\":\"" + group + "\",\"source_index\":0,\"message\":{\"local_id\":\"1\",\"server_id\":\""
                + id + "\",\"timestamp\":" + time + ",\"message_type\":\"1\",\"sender_username\":\"wxid_a\",\"text\":\""
                + text + "\",\"content_status\":\"" + status + "\"}}\n";
    }

    private ResultActions call(String path, String body) throws Exception {
        return mockMvc.perform(post("/api/admin/imports" + path).header("X-Api-Token", "test-api-token")
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private long upload(String content) throws Exception {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        Long group = jdbc.queryForObject("SELECT id FROM wx_group", Long.class);
        String created = call("", "{\"groupId\":" + group + ",\"fileName\":\"a.jsonl\",\"sizeBytes\":" + bytes.length
                + ",\"from\":\"2026-01-01\",\"until\":\"2026-02-01\",\"provider\":\"测试\"}")
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        long id = ((Number) JsonPath.read(created, "$.id")).longValue();
        int half = bytes.length / 2;
        part(id, 0, java.util.Arrays.copyOfRange(bytes, 0, half)).andExpect(jsonPath("$.receivedBytes").value(half));
        // 重复发送同一段不会写两次，返回应继续的位置。
        part(id, 0, java.util.Arrays.copyOfRange(bytes, 0, half)).andExpect(jsonPath("$.receivedBytes").value(half));
        part(id, half, java.util.Arrays.copyOfRange(bytes, half, bytes.length))
                .andExpect(jsonPath("$.complete").value(true));
        imports.work();
        return id;
    }

    private ResultActions part(long id, long offset, byte[] bytes) throws Exception {
        return mockMvc.perform(put("/api/admin/imports/" + id + "/content").param("offset", "" + offset)
                .header("X-Api-Token", "test-api-token").contentType(MediaType.APPLICATION_OCTET_STREAM).content(bytes));
    }

    private ResultActions show(long id) throws Exception {
        return mockMvc.perform(get("/api/admin/imports/" + id).header("X-Api-Token", "test-api-token"));
    }

    private void commit(long id) throws Exception {
        String hash = JsonPath.read(show(id).andReturn().getResponse().getContentAsString(), "$.sha256");
        call("/" + id + "/commit", "{\"previewVersion\":1,\"manifestHash\":\"" + hash + "\"}")
                .andExpect(status().isOk());
        imports.work();
        show(id).andExpect(jsonPath("$.status").value("COMMITTED"));
    }

    private int messages() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM wx_message", Integer.class);
    }

    @Test
    void previewsThenImportsWithoutReplyAndCanBeRevoked() throws Exception {
        long id = upload(row("-5", JAN_2, "第一条") + row("18446744073709551611", JAN_2, "第一条")
                + row("0", JAN_2 + 60, "没有编号") + row("9", JAN_2 - 90 * 86400, "太早")
                + row("group1@chatroom", "10", JAN_2 + 90, "改过", "edited_local") + "不是 JSON\n");
        show(id).andExpect(jsonPath("$.status").value("READY")).andExpect(jsonPath("$.preview.total").value(6))
                .andExpect(jsonPath("$.preview.accepted").value(4)).andExpect(jsonPath("$.preview.invalid").value(1))
                .andExpect(jsonPath("$.preview.duplicateInFile").value(1))
                .andExpect(jsonPath("$.preview.outOfRange").value(1))
                .andExpect(jsonPath("$.preview.months['2026-01']").value(4));
        assertEquals(0, messages());
        commit(id);
        assertEquals(3, messages());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM wx_ai_reply_job", Integer.class));
        Long group = jdbc.queryForObject("SELECT id FROM wx_group", Long.class);
        mockMvc.perform(get("/api/admin/conversations/" + group + "/timeline").param("day", "2026-01-02")
                        .header("X-Api-Token", "test-api-token"))
                .andExpect(jsonPath("$.items.length()").value(3))
                .andExpect(jsonPath("$.items[0].text").value("第一条"))
                .andExpect(jsonPath("$.items[2].status").value("CHANGED_LOCALLY"));
        call("/" + id + "/revoke", "{}").andExpect(status().isOk());
        imports.work();
        show(id).andExpect(jsonPath("$.status").value("REVOKED"));
        assertEquals(0, messages());
    }

    @Test
    void refusesFileWithOtherConversations() throws Exception {
        long id = upload(row("1", JAN_2, "a") + row("other@chatroom", "2", JAN_2, "b", "text"));
        String hash = JsonPath.read(show(id).andReturn().getResponse().getContentAsString(), "$.sha256");
        call("/" + id + "/commit", "{\"previewVersion\":1,\"manifestHash\":\"" + hash + "\"}")
                .andExpect(status().isBadRequest());
    }

    @Test
    void sameMessageFromLiveAndHistoryIsStoredOnce() throws Exception {
        // 先导入，后由实时流补收：合并为一行，撤销导入不会删除它。
        long id = upload(row("9007199254741999", JAN_2, "同一条"));
        commit(id);
        persistence.save(parser.parse(TestMessages.text(50, "同一条"), 50L, "acct_test"));
        assertEquals(1, messages());
        assertEquals(50L, jdbc.queryForObject("SELECT position FROM wx_message", Long.class));
        call("/" + id + "/revoke", "{}");
        imports.work();
        assertEquals(1, messages());
        // 已有实时消息时，再导入只登记来源。
        commit(upload(row("9007199254741999", JAN_2, "同一条")));
        assertEquals(1, messages());
    }

    @Test
    void messageProvidedByTwoBatchesSurvivesOneRevoke() throws Exception {
        long first = upload(row("7", JAN_2, "a"));
        commit(first);
        long second = upload(row("7", JAN_2, "a") + row("8", JAN_2, "b"));
        commit(second);
        call("/" + first + "/revoke", "{}");
        imports.work();
        assertEquals(2, messages());
    }

    @Test
    void purgedPeriodIsNotImportedAgain() throws Exception {
        jdbc.update("UPDATE wx_group SET purge_before_utc = '2026-01-15 00:00:00'");
        long id = upload(row("7", JAN_2, "a"));
        show(id).andExpect(jsonPath("$.preview.purged").value(1)).andExpect(jsonPath("$.preview.accepted").value(0));
    }

    @Test
    void nativeIdsAreNormalizedOnlyWhenReliable() {
        assertEquals("18446744073709551615", NativeId.key("-1"));
        assertEquals("9223372036854775808", NativeId.key("-9223372036854775808"));
        assertNull(NativeId.key("-9223372036854775809"));
        assertNull(NativeId.key("18446744073709551616"));
        assertNull(NativeId.key("0"));
        assertNull(NativeId.key("***"));
        assertNull(NativeId.key(""));
    }
}
