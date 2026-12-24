package com.wxplatform.meeting;

import com.jayway.jsonpath.JsonPath;
import com.wxplatform.ai.AiClient;
import com.wxplatform.retrieval.RetrievalService;
import com.wxplatform.retrieval.SearchIndex.Scope;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class MeetingTest {

    private static final String TEXT = "主持人 00:01:05\n建议周三前交新版表。\n小林(00:01:12)：D12 我来补，周四给可以吗？\n"
            + "主持人 00:01:20\n可以，按周四，小林负责。\n";

    @Autowired
    MockMvc mockMvc;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    MeetingService meetings;
    @Autowired
    RetrievalService retrieval;
    @MockitoBean
    AiClient ai;

    @BeforeEach
    @AfterEach
    void clean() {
        for (String table : new String[]{"personal_task", "meeting", "sys_user", "search_change"}) {
            jdbc.update("DELETE FROM " + table);
        }
    }

    @Test
    void readsCommonTranscriptFormats() {
        List<TranscriptParser.Line> lines = TranscriptParser.parse(TEXT);
        assertEquals(3, lines.size());
        assertEquals(new TranscriptParser.Line("小林", 72_000L, "D12 我来补，周四给可以吗？"), lines.get(1));
        assertEquals(new TranscriptParser.Line("张三", 61_500L, "开始吧"),
                TranscriptParser.parse("1\n00:01:01,500 --> 00:01:03,000\n张三: 开始吧\n").get(0));
        assertEquals(new TranscriptParser.Line("Li Si", 1_000L, "好的"),
                TranscriptParser.parse("WEBVTT\n\n00:01.000 --> 00:02.000\n<v Li Si>好的</v>\n").get(0));
        assertEquals(new TranscriptParser.Line(null, null, "没有时间的一句"),
                TranscriptParser.parse("没有时间的一句").get(0));
    }

    @Test
    void convertsOnlyClearDates() {
        LocalDate friday = LocalDate.of(2026, 12, 25);
        assertEquals(LocalDate.of(2026, 12, 31), DueDate.parse("周四", friday));
        assertEquals(LocalDate.of(2026, 12, 28), DueDate.parse("下周一上午", friday));
        assertEquals(LocalDate.of(2027, 1, 5), DueDate.parse("1月5日", friday));
        assertEquals(LocalDate.of(2026, 12, 28), DueDate.parse("大后天", friday));
        assertNull(DueDate.parse("尽快", friday));
        assertNull(DueDate.parse("13月40日", friday));
    }

    private long importMeeting() throws Exception {
        String json = mockMvc.perform(multipart("/api/admin/meetings/import")
                        .file(new MockMultipartFile("file", "例会.txt", null, TEXT.getBytes(StandardCharsets.UTF_8)))
                        .param("preview", "false").param("info", "{\"title\":\"例会\",\"heldAt\":\"2026-12-21T10:00\"}")
                        .header("X-Api-Token", "test-api-token"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return ((Number) JsonPath.read(json, "$.id")).longValue();
    }

    @Test
    void candidateIsAssignedThenConfirmedByItsOwnerOnly() throws Exception {
        long meeting = importMeeting();
        when(ai.complete(any(), any(), any(), any())).thenReturn("{\"summary\":\"D12 周四交付［3］\",\"tasks\":["
                + "{\"title\":\"补 D12\",\"owner\":\"小林\",\"due\":\"周四\",\"lines\":[2,3]},"
                + "{\"title\":\"没有原话的事项\",\"lines\":[99]}]}");
        meetings.extract(meeting);
        meetings.extract(meeting);
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM personal_task", Integer.class));
        assertEquals("2026-12-24", jdbc.queryForObject("SELECT CAST(due_on AS CHAR) FROM personal_task", String.class));
        assertNull(jdbc.queryForObject("SELECT owner_id FROM personal_task", Long.class));

        long owner = member("lin");
        member("other");
        long task = jdbc.queryForObject("SELECT id FROM personal_task", Long.class);
        mockMvc.perform(patch("/api/admin/tasks/" + task).header("X-Api-Token", "test-api-token")
                .contentType(MediaType.APPLICATION_JSON).content("{\"revision\":1,\"title\":\"补 D12\",\"ownerId\":" + owner
                        + ",\"dueOn\":\"2026-12-24\",\"status\":\"TODO\"}")).andExpect(status().isOk());
        assertEquals("CANDIDATE", jdbc.queryForObject("SELECT status FROM personal_task", String.class));

        MockHttpSession other = login("other");
        mockMvc.perform(get("/api/me/tasks").session(other)).andExpect(jsonPath("$.length()").value(0));
        mockMvc.perform(post("/api/me/tasks/" + task + "/confirm").session(other).header("X-CSRF-TOKEN", csrf(other))
                .contentType(MediaType.APPLICATION_JSON).content("{\"revision\":2}")).andExpect(status().isNotFound());
        mockMvc.perform(get("/api/admin/meetings").session(other)).andExpect(status().isForbidden());

        MockHttpSession lin = login("lin");
        mockMvc.perform(get("/api/me/tasks").session(lin)).andExpect(jsonPath("$[0].evidence.length()").value(2))
                .andExpect(jsonPath("$[0].dueOn").value("2026-12-24"));
        mockMvc.perform(post("/api/me/tasks/" + task + "/confirm").session(lin).header("X-CSRF-TOKEN", csrf(lin))
                .contentType(MediaType.APPLICATION_JSON).content("{\"revision\":2}")).andExpect(status().isOk());
        assertEquals("TODO", jdbc.queryForObject("SELECT status FROM personal_task", String.class));
        mockMvc.perform(patch("/api/me/tasks/" + task).session(lin).header("X-CSRF-TOKEN", csrf(lin))
                .contentType(MediaType.APPLICATION_JSON).content("{\"revision\":2,\"status\":\"DONE\"}"))
                .andExpect(status().isConflict());
        mockMvc.perform(get("/api/me/tasks").header("X-Api-Token", "test-api-token")).andExpect(status().isBadRequest());
    }

    @Test
    void linesAreSearchableInTheBackendOnly() throws Exception {
        retrieval.rebuild();
        importMeeting();
        retrieval.sync();
        assertEquals("会议“例会” · 小林 · 00:01:12", retrieval.search("D12 我来补", Scope.admin(Set.of("LINE"), null, null),
                1, Set.of()).get(0).title());
        assertEquals(0, retrieval.search("D12 我来补", Scope.group(1), 5, Set.of()).size());
    }

    private long member(String name) throws Exception {
        String json = mockMvc.perform(post("/api/admin/users").header("X-Api-Token", "test-api-token")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"username\":\"" + name
                                + "\",\"password\":\"unit-test-pass\",\"role\":\"MEMBER\"}"))
                .andExpect(status().is2xxSuccessful()).andReturn().getResponse().getContentAsString();
        return ((Number) JsonPath.read(json, "$.id")).longValue();
    }

    private MockHttpSession login(String name) throws Exception {
        return (MockHttpSession) mockMvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + name + "\",\"password\":\"unit-test-pass\"}"))
                .andExpect(status().isOk()).andReturn().getRequest().getSession();
    }

    private String csrf(MockHttpSession session) throws Exception {
        return JsonPath.read(mockMvc.perform(get("/api/auth/me").session(session))
                .andReturn().getResponse().getContentAsString(), "$.csrfToken");
    }
}
