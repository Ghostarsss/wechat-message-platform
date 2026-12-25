package com.wxplatform;

import com.jayway.jsonpath.JsonPath;
import com.wxplatform.ai.AiClient;
import com.wxplatform.ai.AiReplyWorker;
import com.wxplatform.knowledge.KnowledgeService;
import com.wxplatform.message.MessagePersistenceService;
import com.wxplatform.message.WercMessageParser;
import com.wxplatform.retrieval.RetrievalService;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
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
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class KnowledgeTest {

    @Autowired
    MockMvc mockMvc;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    KnowledgeService knowledge;
    @Autowired
    RetrievalService retrieval;
    @Autowired
    MessagePersistenceService persistence;
    @Autowired
    WercMessageParser parser;
    @Autowired
    AiReplyWorker worker;
    @MockitoBean
    AiClient ai;

    long group;

    @BeforeEach
    void setUp() {
        clean();
        TestMessages.register(jdbc);
        group = jdbc.queryForObject("SELECT id FROM wx_group", Long.class);
        jdbc.update("INSERT INTO wx_group (account_id, conversation_id, display_name) "
                + "VALUES ('acct_test', 'group2@chatroom', '另一个群')");
        retrieval.rebuild();
    }

    @AfterEach
    void clean() {
        for (String table : new String[]{"wx_outbox", "wx_ai_reply_job", "kb_document", "search_change", "wx_attachment",
                "wx_message", "wx_cursor", "wx_group", "wx_setting"}) {
            jdbc.update("DELETE FROM " + table);
        }
    }

    private static byte[] workbook(String[]... rows) throws Exception {
        try (XSSFWorkbook book = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = book.createSheet("交付表");
            for (int r = 0; r < rows.length; r++) {
                Row row = sheet.createRow(r);
                for (int c = 0; c < rows[r].length; c++) {
                    row.createCell(c).setCellValue(rows[r][c]);
                }
            }
            book.write(out);
            return out.toByteArray();
        }
    }

    private ResultActions call(MockHttpServletRequestBuilder request, String body) throws Exception {
        return mockMvc.perform(request.header("X-Api-Token", "test-api-token")
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    /** 上传并解析，返回 [资料 ID, 版本 ID]。 */
    private long[] upload(Long document, String name, byte[] content) throws Exception {
        var request = multipart("/api/admin/knowledge/documents").file(new MockMultipartFile("file", name, null, content))
                .param("info", "{\"title\":\"交付计划\",\"category\":\"PROJECT\"}");
        if (document != null) {
            request.param("documentId", document.toString());
        }
        String json = mockMvc.perform(request.header("X-Api-Token", "test-api-token"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        knowledge.work();
        return new long[]{((Number) JsonPath.read(json, "$.documentId")).longValue(),
                ((Number) JsonPath.read(json, "$.versionId")).longValue()};
    }

    private void publish(long version) throws Exception {
        call(post("/api/admin/knowledge/versions/" + version + "/publish"), "{}").andExpect(status().isOk());
        retrieval.sync();
    }

    private ResultActions query(String text, Long groupId) throws Exception {
        retrieval.sync();
        return call(post("/api/admin/knowledge/query"), "{\"query\":\"" + text + "\",\"groupId\":" + groupId + "}")
                .andExpect(status().isOk());
    }

    @Test
    void draftIsHiddenAndExactCodeIsFound() throws Exception {
        long[] ids = upload(null, "计划.xlsx", workbook(new String[]{"交付编号", "交付日期"},
                new String[]{"D12", "2026-01-07"}, new String[]{"D120", "2026-03-01"}));
        query("D12", null).andExpect(jsonPath("$.items.length()").value(0));
        publish(ids[1]);
        query("D12", null).andExpect(jsonPath("$.items[0].text").value("交付编号：D12；交付日期：2026-01-07"))
                .andExpect(jsonPath("$.items[0].title").value("交付计划（第 1 版） · 交付表 第 2 行"));
        // 没有授权给群之前，群回复不能使用。
        query("D12", group).andExpect(jsonPath("$.items.length()").value(0));
        call(put("/api/admin/knowledge/documents/" + ids[0] + "/audience"), "{\"groupIds\":[" + group + "]}")
                .andExpect(status().isOk());
        query("D12", group).andExpect(jsonPath("$.items[0].kind").value("BLOCK"));
        call(post("/api/admin/knowledge/versions/" + ids[1] + "/withdraw"), "{}").andExpect(status().isOk());
        query("D12", null).andExpect(jsonPath("$.items.length()").value(0));
    }

    @Test
    void comparesVersionsByBusinessKeyNotByRow() throws Exception {
        long[] first = upload(null, "计划.xlsx", workbook(new String[]{"交付编号", "交付日期"},
                new String[]{"D12", "周三"}, new String[]{"D13", "周五"}));
        long[] second = upload(first[0], "计划.xlsx", workbook(new String[]{"交付编号", "交付日期"},
                new String[]{"D14", "周一"}, new String[]{"D12", "周四"}));
        mockMvc.perform(get("/api/admin/knowledge/compare").param("before", "" + first[1]).param("after", "" + second[1])
                        .header("X-Api-Token", "test-api-token"))
                .andExpect(jsonPath("$.total").value(3))
                .andExpect(jsonPath("$.changes[?(@.type=='CHANGED')].before.address").value("B2"))
                .andExpect(jsonPath("$.changes[?(@.type=='CHANGED')].after.address").value("B3"))
                .andExpect(jsonPath("$.changes[?(@.type=='REMOVED')].key").value("D13"));
        publish(first[1]);
        publish(second[1]);
        assertEquals("SUPERSEDED", jdbc.queryForObject("SELECT status FROM kb_version WHERE id = ?", String.class, first[1]));
    }

    @Test
    void readsGbkCsvAndMarkdown() throws Exception {
        long[] csv = upload(null, "a.csv", "编号,说明\nK1,\"含,逗号\"\n".getBytes(Charset.forName("GBK")));
        assertEquals("编号：K1；说明：含,逗号", jdbc.queryForObject(
                "SELECT body FROM kb_block WHERE version_id = ?", String.class, csv[1]));
        long[] md = upload(null, "a.md", "# 请假\n## 年假\n提前三天申请".getBytes(StandardCharsets.UTF_8));
        assertEquals("请假 / 年假", jdbc.queryForObject(
                "SELECT heading FROM kb_block WHERE version_id = ?", String.class, md[1]));
        long[] broken = upload(null, "b.xlsx", new byte[]{1, 2, 3});
        knowledge.work();
        knowledge.work();
        assertEquals("FAILED", jdbc.queryForObject("SELECT parse_status FROM kb_version WHERE id = ?", String.class, broken[1]));
    }

    @Test
    void messagesAreOnlyFoundInTheirOwnGroup() throws Exception {
        persistence.save(parser.parse(TestMessages.text(60, "堆场东门改到四米"), 60L, "acct_test"));
        query("堆场东门", group).andExpect(jsonPath("$.items[0].kind").value("MESSAGE"));
        query("堆场东门", group + 1).andExpect(jsonPath("$.items.length()").value(0));
        jdbc.update("DELETE FROM wx_message");
        // 检索目录还没更新时，已删除的内容也不能返回。
        query("堆场东门", null).andExpect(jsonPath("$.items.length()").value(0));
    }

    @Test
    void replyUsesEvidenceAndUnsupportedValuesNeedReview() throws Exception {
        long[] ids = upload(null, "计划.xlsx", workbook(new String[]{"交付编号", "交付日期"}, new String[]{"D12", "2026-01-07"}));
        publish(ids[1]);
        call(put("/api/admin/knowledge/documents/" + ids[0] + "/audience"), "{\"groupIds\":[" + group + "]}");
        retrieval.sync();
        call(put("/api/admin/ai"), "{\"apiKey\":\"k\",\"botWechatId\":\"wxid_bot\",\"requireApproval\":false}")
                .andExpect(status().isOk());
        when(ai.complete(any(), any(), any(), any())).thenReturn("D12 是 2026-01-07 交付。\n依据：1")
                .thenReturn("D12 是 2026-02-09 交付。\n依据：1");
        mention(70, "D12 什么时候交");
        verify(ai).complete(any(), any(), contains("交付编号：D12；交付日期：2026-01-07"), any());
        assertEquals("D12 是 2026-01-07 交付。", jdbc.queryForObject("SELECT body FROM wx_outbox", String.class));
        assertEquals("approved", jdbc.queryForObject("SELECT status FROM wx_outbox", String.class));
        mention(71, "D12 哪天");
        assertEquals("pending_review", jdbc.queryForObject("SELECT status FROM wx_outbox ORDER BY id DESC LIMIT 1", String.class));
        long item = jdbc.queryForObject("SELECT MAX(id) FROM wx_outbox", Long.class);
        mockMvc.perform(get("/api/admin/outbox").header("X-Api-Token", "test-api-token"))
                .andExpect(jsonPath("$.items[0].warnings[0]").value("资料中没有找到：2026-02-09"))
                .andExpect(jsonPath("$.items[0].evidence[0].cited").value(true));
        // 依据撤回后不能直接批准。
        call(post("/api/admin/knowledge/versions/" + ids[1] + "/withdraw"), "{}");
        call(post("/api/admin/outbox/" + item + "/review"), "{\"decision\":\"approve\",\"revision\":1}")
                .andExpect(status().isConflict());
    }

    private void mention(long position, String text) {
        persistence.save(parser.parse(TestMessages.live(TestMessages.text(position, "@机器人 " + text)
                .replace("\"member_ids\":[]", "\"member_ids\":[\"wxid_bot\"]")), null, null));
        worker.run();
    }
}
