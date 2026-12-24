package com.wxplatform;

import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.util.GreenMail;
import com.icegreen.greenmail.util.ServerSetup;
import com.wxplatform.mail.MailService;
import com.wxplatform.retrieval.RetrievalService;
import com.wxplatform.retrieval.SearchIndex.Scope;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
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

import java.util.Date;
import java.util.Set;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class MailTest {

    @Autowired
    MockMvc mockMvc;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    MailService mail;
    @Autowired
    RetrievalService retrieval;

    GreenMail server;
    GreenMailUser user;

    @BeforeEach
    void setUp() {
        clean();
        server = new GreenMail(new ServerSetup(0, "127.0.0.1", ServerSetup.PROTOCOL_IMAP));
        server.start();
        user = server.setUser("pm@example.test", "pm", "mail-pass");
    }

    @AfterEach
    void tearDown() {
        server.stop();
        clean();
    }

    private void clean() {
        jdbc.update("DELETE FROM mail_account");
        jdbc.update("DELETE FROM search_change");
    }

    private void deliver(String id, String reply, String html) throws Exception {
        MimeMessage message = new MimeMessage((Session) null) {
            @Override
            protected void updateMessageID() throws jakarta.mail.MessagingException {
                setHeader("Message-ID", id);
            }
        };
        message.setFrom("client@example.test");
        message.setRecipients(MimeMessage.RecipientType.TO, "pm@example.test");
        message.setSubject("D12 交付变更", "UTF-8");
        message.setSentDate(new Date());
        if (reply != null) {
            message.setHeader("In-Reply-To", reply);
        }
        MimeBodyPart body = new MimeBodyPart();
        body.setContent(html, "text/html; charset=UTF-8");
        MimeBodyPart file = new MimeBodyPart();
        file.setText("x");
        file.setFileName("plan.xlsx");
        message.setContent(new MimeMultipart(body, file));
        message.saveChanges();
        user.deliver(message);
    }

    private ResultActions connect(String password) throws Exception {
        return mockMvc.perform(post("/api/admin/mail/accounts").header("X-Api-Token", "test-api-token")
                .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"项目邮箱\",\"host\":\"127.0.0.1\",\"port\":"
                        + server.getImap().getPort() + ",\"username\":\"pm\",\"password\":\"" + password
                        + "\",\"folder\":\"INBOX\",\"since\":\"2020-01-01T00:00\"}"));
    }

    @Test
    void readsNewMailOnceWithoutChangingTheMailbox() throws Exception {
        connect("wrong-pass").andExpect(status().isBadRequest());
        connect("mail-pass").andExpect(status().isCreated());
        deliver("<a@example.test>", null, "<p>堆场东门改到周四交付</p><script>x()</script>"
                + "<div>-----原始邮件-----<br>旧内容</div>");
        mail.sync();
        mail.sync();
        deliver("<b@example.test>", "<a@example.test>", "<p>请确认</p>");
        mail.sync();
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM mail_message", Integer.class));
        assertEquals("堆场东门改到周四交付", jdbc.queryForObject(
                "SELECT body FROM mail_message ORDER BY id LIMIT 1", String.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(DISTINCT thread_key) FROM mail_message", Integer.class));
        assertEquals("[\"plan.xlsx\"]", jdbc.queryForObject(
                "SELECT attachments FROM mail_message ORDER BY id LIMIT 1", String.class));
        assertEquals(2, server.getManagers().getImapHostManager().getInbox(user).getMessages().stream()
                .filter(m -> !m.getFlags().contains(jakarta.mail.Flags.Flag.SEEN)).count());

        // UID 重新编号后不会重复入库。
        jdbc.update("UPDATE mail_account SET uid_validity = 1");
        mail.sync();
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM mail_message", Integer.class));
        mockMvc.perform(get("/api/admin/mail/accounts").header("X-Api-Token", "test-api-token"))
                .andExpect(jsonPath("$[0].messageCount").value(2)).andExpect(jsonPath("$[0].lastError").isEmpty())
                .andExpect(content().string(not(containsString("assword"))));
        retrieval.sync();
        assertEquals(1, retrieval.search("堆场东门", Scope.admin(Set.of("MAIL"), null, null), 5, Set.of()).size());
        assertEquals(0, retrieval.search("堆场东门", Scope.group(1), 5, Set.of()).size());
    }
}
