package com.wxplatform;

import com.wxplatform.collector.WercApiException;
import com.wxplatform.collector.WercClient;
import com.wxplatform.media.AttachmentService;
import com.wxplatform.message.MessagePersistenceService;
import com.wxplatform.message.WercMessageParser;
import com.wxplatform.message.WxAttachment;
import com.wxplatform.message.WxAttachmentMapper;
import com.wxplatform.message.WxMessageMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

@SpringBootTest
@ActiveProfiles("test")
class AttachmentServiceTest {

    @Autowired
    AttachmentService attachmentService;
    @Autowired
    MessagePersistenceService persistence;
    @Autowired
    WercMessageParser parser;
    @Autowired
    WxAttachmentMapper attachmentMapper;
    @Autowired
    WxMessageMapper messageMapper;
    @Autowired
    JdbcTemplate jdbc;

    @MockitoBean
    WercClient wercClient;

    @BeforeEach
    void clean() {
        jdbc.update("DELETE FROM wx_attachment");
        jdbc.update("DELETE FROM wx_message");
        jdbc.update("DELETE FROM wx_cursor");
        jdbc.update("DELETE FROM wx_quarantine");
        TestMessages.register(jdbc);
    }

    @Test
    void downloadsBodyToDiskAndUpdatesMetadata() throws Exception {
        Long attachmentId = persistence.save(
                parser.parse(TestMessages.file(401, "合同.pdf", 11), null, null)).attachmentId();
        byte[] body = "hello-pdf!!".getBytes(StandardCharsets.UTF_8);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(org.springframework.http.MediaType.APPLICATION_PDF);
        when(wercClient.prepareMedia(anyString(), anyLong())).thenReturn(Mono.empty());
        when(wercClient.downloadMedia(anyString(), anyLong(), org.mockito.ArgumentMatchers.any()))
                .thenAnswer(invocation -> {
                    java.util.function.Function<WercClient.MediaDownload, Object> handler =
                            invocation.getArgument(2);
                    return Mono.just(handler.apply(
                            new WercClient.MediaDownload(headers, Flux.just(wrap(body)))));
                });

        assertTrue(attachmentService.downloadOne(attachmentId));
        WxAttachment saved = attachmentMapper.selectById(attachmentId);
        assertEquals("SUCCESS", saved.getStatus());
        assertEquals(body.length, saved.getSizeBytes());
        assertNotNull(saved.getSha256());
        assertTrue(Files.exists(attachmentService.resolveStoredPath(saved.getStoragePath())));
    }

    @Test
    void downloadFailureKeepsMessageAndSchedulesRetry() {
        MessagePersistenceService.SaveResult result = persistence.save(
                parser.parse(TestMessages.image(402), null, null));
        when(wercClient.prepareMedia(anyString(), anyLong()))
                .thenReturn(Mono.error(new WercApiException(429, "busy", true)));

        assertFalse(attachmentService.downloadOne(result.attachmentId()));
        WxAttachment saved = attachmentMapper.selectById(result.attachmentId());
        assertEquals("FAILED", saved.getStatus());
        assertEquals(1, saved.getRetryCount());
        assertNotNull(saved.getNextRetryAt());
        // The message itself is never lost because an attachment failed.
        assertNotNull(messageMapper.selectById(result.messageId()));
        assertEquals(402, persistence.currentCursor("acct_test", 0));
    }

    @Test
    void nonRetryable422MarksUnsupported() {
        Long attachmentId = persistence.save(
                parser.parse(TestMessages.image(403), null, null)).attachmentId();
        when(wercClient.prepareMedia(anyString(), anyLong())).thenReturn(Mono.error(
                new WercApiException(422, "RECEIVED_MEDIA_INVALID", false)));
        assertFalse(attachmentService.downloadOne(attachmentId));
        assertEquals("UNSUPPORTED", attachmentMapper.selectById(attachmentId).getStatus());
    }

    private DataBuffer wrap(byte[] bytes) {
        DefaultDataBufferFactory factory = new DefaultDataBufferFactory();
        DataBuffer buffer = factory.allocateBuffer(bytes.length);
        buffer.write(bytes);
        return buffer;
    }
}
