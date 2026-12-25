package com.wxplatform;

import com.wxplatform.archive.ArchiveService;
import com.wxplatform.common.ApiException;
import com.wxplatform.media.AttachmentService;
import com.wxplatform.message.MessagePersistenceService;
import com.wxplatform.message.WercMessageParser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
@ActiveProfiles("test")
class ArchiveTest {

    private static final String FILE = "archive-test/901-image.png";

    @Autowired
    ArchiveService archive;
    @Autowired
    AttachmentService attachments;
    @Autowired
    MessagePersistenceService persistence;
    @Autowired
    WercMessageParser parser;
    @Autowired
    JdbcTemplate jdbc;

    long groupId;
    Path file;

    @BeforeEach
    void setUp() throws Exception {
        clean();
        jdbc.update("INSERT INTO wx_group (account_id, conversation_id, display_name) "
                + "VALUES ('acct_test', 'group1@chatroom', '测试群')");
        groupId = jdbc.queryForObject("SELECT id FROM wx_group", Long.class);
        persistence.save(parser.parse(TestMessages.image(901), null, null));
        persistence.save(parser.parse(TestMessages.text(902, "第二条"), null, null));
        file = attachments.resolveStoredPath(FILE);
        Files.createDirectories(file.getParent());
        Files.writeString(file, "x");
        jdbc.update("UPDATE wx_attachment SET storage_path = ?, size_bytes = 1, status = 'SUCCESS'", FILE);
    }

    @AfterEach
    void clean() {
        for (String table : new String[]{"wx_file_deletion", "wx_attachment", "wx_message",
                "wx_cursor", "wx_group"}) {
            jdbc.update("DELETE FROM " + table);
        }
    }

    private int messages() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM wx_message", Integer.class);
    }

    private static long through(Map<String, Object> plan) {
        return ((Number) plan.get("throughId")).longValue();
    }

    @Test
    void purgeDeletesOnlyThePreviewedMessages() {
        Map<String, Object> plan = archive.purgePlan(groupId);
        assertEquals(2L, plan.get("messageCount"));
        assertEquals(1L, plan.get("attachmentCount"));
        assertThrows(ApiException.class, () -> archive.purge(groupId, through(plan), "wrong"));
        persistence.save(parser.parse(TestMessages.text(903, "预览之后"), null, null));
        archive.purge(groupId, through(plan), (String) plan.get("planToken"));
        assertEquals(1, messages());

        // A repeated delivery of a purged message is not stored again.
        assertNull(persistence.save(parser.parse(TestMessages.text(902, "第二条"), null, null)).messageId());
        assertTrue(Files.exists(file));
        archive.deleteFiles();
        assertFalse(Files.exists(file));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM wx_file_deletion", Integer.class));
    }

    @Test
    void retentionDeletesOnlyExpiredMessages() {
        jdbc.update("UPDATE wx_message SET occurred_at_utc = ? WHERE position = 901",
                LocalDateTime.now().minusDays(31));
        jdbc.update("UPDATE wx_message SET occurred_at_utc = ? WHERE position = 902",
                LocalDateTime.now().minusDays(29));
        archive.expire();
        assertEquals(2, messages());
        archive.setRetention(groupId, 30);
        archive.expire();
        assertEquals(1, messages());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM wx_file_deletion", Integer.class));
    }
}
