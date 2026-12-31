package com.wxplatform.collector;

import com.wxplatform.config.WercProperties;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class MomentNamesTest {
    private final ObjectMapper json = new ObjectMapper();
    private final AtomicInteger reads = new AtomicInteger();
    private static final String MOMENT = """
            {"anchor":{"username":"wxid_a"},"content":{"details":{
              "likes":[{"username":"wxid_b"}],
              "comments":[{"username":"wxid_a","nickname":"互动名","reply_username":"wxid_b"}]}}}
            """;

    private MomentsAdminController controller(boolean allowed) {
        WercProperties properties = new WercProperties();
        properties.setAccountId("acct_test");
        WebClient client = WebClient.builder().exchangeFunction(request -> {
            HttpStatus status = HttpStatus.OK;
            String body = switch (request.url().getPath()) {
                case "/api/v1/live/prepare" -> "{\"view_id\":\"v\",\"expires_in_seconds\":120}";
                case "/api/v1/moments/live" -> "{\"rows\":[" + MOMENT + "]}";
                case "/api/v1/moments/live/detail" -> MOMENT;
                case "/api/v1/contacts/friends" -> {
                    reads.incrementAndGet();
                    assertEquals("account_id=acct_test", request.url().getQuery());
                    if (!allowed) status = HttpStatus.FORBIDDEN;
                    yield """
                            {"account_id":"acct_test","data":[
                              {"username":"wxid_a","remark":"备注","nickname":"昵称"},
                              {"username":"wxid_b","remark":null,"nickname":"好友名"},
                              {"username":"other","remark":"无关好友"}]}
                            """;
                }
                default -> throw new AssertionError(request.url());
            };
            return Mono.just(ClientResponse.create(status).header("Content-Type", "application/json")
                    .body(body).build());
        }).build();
        return new MomentsAdminController(new WercClient(properties, client));
    }

    @Test
    void usesRemarksThenNicknamesWithoutChangingAnchorsOrReturningDirectory() {
        var controller = controller(true);
        JsonNode page = controller.page(json.readTree("{}"));
        assertFalse(page.toString().contains("无关好友"));
        JsonNode moment = controller.detail(json.readTree("{\"snsId\":\"1\"}"));
        assertEquals(page.at("/rows/0"), moment);
        assertEquals("wxid_a", moment.at("/anchor/username").asString());
        assertEquals("备注", moment.at("/anchor/display_name").asString());
        JsonNode details = moment.at("/content/details");
        assertEquals("好友名", details.at("/likes/0/display_name").asString());
        assertEquals("备注", details.at("/comments/0/display_name").asString());
        assertEquals("好友名", details.at("/comments/0/reply_display_name").asString());
        assertEquals("备注", json.valueToTree(controller.authors()).at("/authors/0/display_name").asString());
        assertEquals(1, reads.get());
    }

    @Test
    void usesInteractionNamesWhenDirectoryForbidden() {
        var controller = controller(false);
        JsonNode page = controller.page(json.readTree("{}"));
        assertEquals("互动名", page.at("/rows/0/anchor/display_name").asString());
        assertFalse(page.toString().contains("好友名"));
        controller.authors();
        assertEquals(1, reads.get());
    }
}
