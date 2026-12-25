package com.wxplatform;

import com.wxplatform.ai.AiClient;
import com.wxplatform.common.ApiException;
import com.wxplatform.knowledge.DeepSearch;
import com.wxplatform.message.MessagePersistenceService;
import com.wxplatform.message.WercMessageParser;
import com.wxplatform.retrieval.Evidence;
import com.wxplatform.retrieval.RetrievalService;
import com.wxplatform.retrieval.SearchIndex.Scope;
import com.wxplatform.wiki.WikiService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SpringBootTest
@ActiveProfiles("test")
class WikiTest {

    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    WikiService wiki;
    @Autowired
    RetrievalService retrieval;
    @Autowired
    DeepSearch deepSearch;
    @Autowired
    MessagePersistenceService persistence;
    @Autowired
    WercMessageParser parser;
    @MockitoBean
    AiClient ai;

    long group;
    long project;
    long message;

    @BeforeEach
    void setUp() {
        clean();
        TestMessages.register(jdbc);
        group = jdbc.queryForObject("SELECT id FROM wx_group", Long.class);
        jdbc.update("INSERT INTO wx_project (code, name) VALUES ('WIKI', '堆场项目')");
        project = jdbc.queryForObject("SELECT id FROM wx_project", Long.class);
        jdbc.update("INSERT INTO wx_group_project (group_id, project_id) VALUES (?, ?)", group, project);
        persistence.save(parser.parse(TestMessages.text(80, "可以，D12 按周四交付"), 80L, "acct_test"));
        message = jdbc.queryForObject("SELECT id FROM wx_message", Long.class);
        retrieval.rebuild();
    }

    @AfterEach
    void clean() {
        for (String table : new String[]{"wiki_claim", "search_change", "wx_message", "wx_cursor", "wx_group",
                "wx_project", "wx_setting"}) {
            jdbc.update("DELETE FROM " + table);
        }
    }

    private long extract(String fact) {
        when(ai.complete(any(), any(), any(), any())).thenReturn("```json\n{\"claims\":[{\"topic\":\"DECISION\",\"fact\":\""
                + fact + "\",\"evidence\":[" + message + "],\"replaces\":null},{\"topic\":\"DECISION\","
                + "\"fact\":\"没有依据的结论\",\"evidence\":[999999]}]}\n```");
        wiki.extract(project, LocalDateTime.of(2026, 12, 1, 0, 0), LocalDateTime.of(2027, 1, 1, 0, 0));
        return jdbc.queryForObject("SELECT MAX(id) FROM wiki_claim", Long.class);
    }

    private List<Evidence> claims(Long groupId) {
        retrieval.sync();
        return retrieval.search("D12 交付", new Scope(groupId == null, groupId, Set.of("CLAIM"), null, null), 5, Set.of());
    }

    @Test
    void candidateNeedsConfirmationAndEvidence() {
        long id = extract("D12 周四交付");
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM wiki_claim", Integer.class));
        assertTrue(claims(null).isEmpty());
        wiki.confirm(id, "D12 周四交付", null, null, null);
        assertEquals(1, claims(group).size());
        // 群不再关联项目时不能使用。
        jdbc.update("DELETE FROM wx_group_project");
        assertTrue(claims(group).isEmpty());
        jdbc.update("DELETE FROM wx_message");
        assertTrue(claims(null).isEmpty());
        wiki.checkEvidence();
        assertEquals("NEEDS_REVIEW", jdbc.queryForObject("SELECT status FROM wiki_claim", String.class));
        assertThrows(ApiException.class, () -> wiki.confirm(id, "D12 周四交付", null, null, null));
    }

    @Test
    void replacementKeepsHistory() {
        long first = extract("D12 周三交付");
        wiki.confirm(first, "D12 周三交付", null, null, null);
        long second = extract("D12 周四交付");
        // 没有明确替代关系时，两条同时有效，由管理员处理。
        wiki.confirm(second, "D12 周四交付", null, null, first);
        List<Evidence> current = claims(null);
        assertEquals(1, current.size());
        assertEquals("D12 周四交付", current.get(0).text());
        assertEquals("SUPERSEDED", jdbc.queryForObject("SELECT status FROM wiki_claim WHERE id = ?", String.class, first));
        assertEquals(2, jdbc.queryForObject("SELECT revision FROM wiki_claim WHERE id = ?", Integer.class, second));
    }

    @Test
    void deepSearchStopsAtTheLimit() {
        retrieval.sync();
        when(ai.complete(any(), any(), any(), any())).thenReturn("{\"action\":\"search\",\"query\":\"D12\"}");
        Map<String, Object> result = deepSearch.run("D12 为什么改");
        verify(ai, times(6)).complete(any(), any(), any(), any());
        assertEquals(5, ((List<?>) result.get("steps")).size());
        assertEquals(1, ((List<?>) result.get("items")).size());
        when(ai.complete(any(), any(), any(), any())).thenReturn("{\"action\":\"search\",\"query\":\"D12\"}")
                .thenReturn("{\"action\":\"answer\",\"text\":\"改为周四［1］\"}");
        assertEquals("改为周四［1］", deepSearch.run("D12 为什么改").get("answer"));
    }
}
