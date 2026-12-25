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
import org.springframework.test.context.bean.override.mockito.MockitoBean;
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
            // 与真实 WeRC 一致：从请求的位置之后补发。断开前已推送但还没入库的
            // 消息会丢弃，只能靠补发找回。
            return Flux.range(501, 2).filter(position -> position > after)
                    .map(position -> ServerSentEvent.<String>builder()
                            .id(Integer.toString(position)).event("message.received")
                            .data(TestMessages.text(position, "补发")).build())
                    .concatWith(Flux.just(ServerSentEvent.<String>builder()
                            .event("receive.status")
                            .data("{\"epoch\":\"e2\",\"gaps\":0,\"dropped\":0}")
                            .build()))
                    .concatWith(Flux.never());
        });

        properties.setEnabled(true);
        properties.setAccountId("acct_test");
        properties.setToken("test-token");
        properties.setMode("SSE");
        collector.start();

        assertTrue(secondConnect.await(15, TimeUnit.SECONDS),
                "collector should reconnect after stream failure");
        for (int i = 0; i < 50 && persistence.currentCursor("acct_test", 0) < 502; i++) {
            Thread.sleep(100);
        }
        assertEquals(2, connectAfterValues.size());
        assertEquals(0L, connectAfterValues.get(0));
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
