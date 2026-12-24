package com.wxplatform;

import com.wxplatform.knowledge.KnowledgeService;
import com.wxplatform.media.AttachmentService;
import com.wxplatform.message.MessagePersistenceService;
import com.wxplatform.message.WercMessageParser;
import com.wxplatform.subscription.SubscriptionService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
@ActiveProfiles("test")
class SubscriptionTest {

    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    SubscriptionService subscriptions;
    @Autowired
    KnowledgeService knowledge;
    @Autowired
    AttachmentService storage;
    @Autowired
    MessagePersistenceService persistence;
    @Autowired
    WercMessageParser parser;
    @Autowired
    ObjectMapper mapper;

    long group;

    @BeforeEach
    void setUp() {
        clean();
        TestMessages.register(jdbc);
        group = jdbc.queryForObject("SELECT id FROM wx_group", Long.class);
    }

    @AfterEach
    void clean() {
        for (String table : new String[]{"wx_outbox", "subscription", "kb_document", "search_change", "wx_attachment",
                "wx_message", "wx_cursor", "wx_group", "wx_setting"}) {
            jdbc.update("DELETE FROM " + table);
        }
    }

    private long create(String params) {
        long id = subscriptions.create(mapper.readTree("{\"groupId\":" + group + "," + params + "}"));
        subscriptions.enable(id, true);
        // 测试中的消息和启用发生在同一秒内。
        jdbc.update("UPDATE subscription SET enabled_at = enabled_at - INTERVAL 1 MINUTE");
        return id;
    }

    private void text(long position, String text) {
        persistence.save(parser.parse(TestMessages.live(TestMessages.text(position, text)), null, null));
    }

    /** 直接登记一个已下载的群文件。 */
    private void file(long position, String content) throws Exception {
        persistence.save(parser.parse(TestMessages.live(TestMessages.file(position, "交付表.csv", content.length())), null, null));
        String path = "test/subscription-" + position + ".csv";
        Path target = storage.resolveStoredPath(path);
        Files.createDirectories(target.getParent());
        Files.writeString(target, content);
        assertEquals(1, jdbc.update("UPDATE wx_attachment SET status = 'SUCCESS', storage_path = ?, sha256 = SHA2(?, 256), "
                + "size_bytes = ? WHERE message_id = (SELECT id FROM wx_message WHERE position = ?)", path, content,
                content.length(), position));
        knowledge.work();
        subscriptions.run();
    }

    @Test
    void keywordAlertRunsOncePerMessageWithinTheDailyLimit() {
        create("\"template\":\"KEYWORD_ALERT\",\"keywords\":\"延期，费用\",\"maxRunsPerDay\":1");
        text(90, "今天正常");
        text(91, "可能要延期");
        text(92, "费用怎么算");
        subscriptions.run();
        subscriptions.run();
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM subscription_run", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM subscription_run WHERE status = 'SKIPPED'", Integer.class));
        assertTrue(jdbc.queryForObject("SELECT output FROM subscription_run WHERE status = 'DONE'", String.class)
                .endsWith("可能要延期"));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM wx_outbox", Integer.class));
    }

    @Test
    void newTableVersionCreatesADraftForReview() throws Exception {
        create("\"template\":\"DOCUMENT_CHANGE\",\"draft\":true,\"maxRunsPerDay\":5");
        file(93, "编号,日期\nD12,周三\nD13,周五\n");
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM subscription_run", Integer.class));
        file(94, "编号,日期\nD13,周五\nD12,周四\n");
        subscriptions.run();
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM wx_outbox", Integer.class));
        assertEquals("pending_review", jdbc.queryForObject("SELECT status FROM wx_outbox", String.class));
        assertEquals("《交付表.csv》与上一版相比有 1 处变化：\nD12 日期：周三 → 周四\n请确认以上变化。",
                jdbc.queryForObject("SELECT body FROM wx_outbox", String.class));
        file(95, "编号,日期\nD12,周四\nD12,周五\n");
        assertEquals("FAILED", jdbc.queryForObject("SELECT status FROM subscription_run ORDER BY id DESC LIMIT 1", String.class));
    }
}
