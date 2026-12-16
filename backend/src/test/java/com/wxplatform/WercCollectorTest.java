package com.wxplatform;

import com.wxplatform.collector.WercClient;
import com.wxplatform.collector.WercCollector;
import com.wxplatform.config.WercProperties;
import com.wxplatform.message.MessagePersistenceService;
import com.wxplatform.message.WxMessageMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.when;

/**
 * Mock-SSE integration test: a fake WeRC stream delivers two messages, then
 * drops. The collector must persist both, advance the cursor, and reconnect
 * with after=&lt;last persisted position&gt;. This is NOT a real WeRC test.
 */
@SpringBootTest
@ActiveProfiles("test")
class WercCollectorTest {

    @Autowired
    WercCollector collector;
    @Autowired
    WercProperties properties;
    @Autowired
    MessagePersistenceService persistence;
    @Autowired
    WxMessageMapper messageMapper;
    @Autowired
    JdbcTemplate jdbc;

    @MockBean
    WercClient wercClient;

    @BeforeEach
    void clean() {
        jdbc.update("DELETE FROM wx_attachment");
        jdbc.update("DELETE FROM wx_message");
        jdbc.update("DELETE FROM wx_cursor");
    }

    @AfterEach
    void stopCollector() {
        collector.stop();
        properties.setEnabled(false);
    }

    @Test
    void consumesStreamAndReconnectsFromPersistedCursor() throws Exception {
        List<Long> connectAfterValues = new CopyOnWriteArrayList<>();
        CountDownLatch secondConnect = new CountDownLatch(1);
        when(wercClient.streamMessages(anyLong())).thenAnswer(invocation -> {
            long after = invocation.getArgument(0);
            connectAfterValues.add(after);
            if (connectAfterValues.size() == 1) {
                return Flux.just(
                        ServerSentEvent.<String>builder()
                                .event("receive.status")
                                .data("{\"epoch\":\"e1\",\"gaps\":0,\"dropped\":0}")
                                .build(),
                        ServerSentEvent.<String>builder()
                                .id("501").event("message.received")
                                .data(TestMessages.text(501, "第一条群消息")).build(),
                        ServerSentEvent.<String>builder()
                                .id("502").event("message.received")
                                .data(TestMessages.text(502, "第二条群消息")).build())
                        .concatWith(Flux.error(new RuntimeException("connection reset")));
            }
            secondConnect.countDown();
            return Flux.just(ServerSentEvent.<String>builder()
                            .event("receive.status")
                            .data("{\"epoch\":\"e2\",\"gaps\":0,\"dropped\":0}")
                            .build())
                    .concatWith(Flux.never());
        });

        properties.setEnabled(true);
        properties.setAccountId("acct_test");
        properties.setToken("test-token");
        properties.setMode("SSE");
        collector.start();

        assertTrue(secondConnect.await(15, TimeUnit.SECONDS),
                "collector should reconnect after stream failure");
        // Give the second subscription a moment to settle.
        Thread.sleep(300);
        assertEquals(List.of(0L, 502L), connectAfterValues);
        assertEquals(2, messageMapper.selectCount(null));
        assertEquals(502, persistence.currentCursor("acct_test", 0));
        assertEquals("CONNECTED", collector.status().state());
    }

    @Test
    void duplicateStartDoesNotCreateSecondSubscription() throws Exception {
        CountDownLatch connected = new CountDownLatch(1);
        when(wercClient.streamMessages(anyLong())).thenAnswer(invocation -> {
            connected.countDown();
            return Flux.never();
        });
        properties.setEnabled(true);
        properties.setAccountId("acct_test");
        properties.setToken("test-token");
        collector.start();
        collector.start();
        assertTrue(connected.await(10, TimeUnit.SECONDS));
        Thread.sleep(300);
        org.mockito.Mockito.verify(wercClient, org.mockito.Mockito.times(1))
                .streamMessages(anyLong());
    }
}
