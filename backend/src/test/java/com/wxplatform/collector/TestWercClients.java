package com.wxplatform.collector;

import com.wxplatform.config.WercProperties;
import org.springframework.web.reactive.function.client.WebClient;

/** Test helper: builds a WercClient with a stubbed WebClient. */
public final class TestWercClients {

    private TestWercClients() {
    }

    public static WercClient create(WercProperties properties, WebClient webClient) {
        return new WercClient(properties, webClient);
    }
}
