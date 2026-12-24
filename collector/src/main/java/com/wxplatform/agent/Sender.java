package com.wxplatform.agent;

import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.time.Duration;
import java.util.Set;

/** 领取审核通过的消息交给 WeRC，并回传原始答复。是否重试由后台决定。 */
final class Sender {

    private static final Set<String> PATHS = Set.of("/api/v1/messages/send-text", "/api/v1/messages/send/quote");

    private final Collector collector;

    Sender(Collector collector) {
        this.collector = collector;
    }

    void run() {
        long delay = 2;
        while (collector.running()) {
            try {
                Collector.Scope scope = collector.scope();
                boolean sent = scope != null && scope.sendAllowed() && next(scope);
                collector.status.sendError = null;
                delay = sent ? 1 : 2;
            } catch (Exception e) {
                collector.status.sendError = e.getMessage();
                Main.log("发送出错：" + e.getMessage());
                delay = Math.min(60, delay * 2);
            }
            Collector.sleep(delay * 1000);
        }
    }

    boolean next(Collector.Scope scope) throws Exception {
        Api.Reply claim = collector.server.post("/api/ingest/outbox/claim", collector.body().toString());
        if (!claim.ok()) {
            throw new Api.HttpException(claim);
        }
        for (JsonNode check : claim.json().path("checks")) {
            String task = "/api/v1/outbox/" + Api.encode(check.path("operation_id").asString());
            boolean reconcile = check.path("reconcile").asBoolean(false);
            Api.Reply answer = call(() -> reconcile
                    ? collector.werc.post(task + "/reconcile", collector.body().toString())
                    : collector.werc.get(task + "?" + collector.account()));
            report("/api/ingest/outbox/" + check.path("id").asLong() + "/check?" + collector.account(), answer);
        }
        JsonNode send = claim.json().path("send");
        if (!send.isObject()) {
            return false;
        }
        String body = send.path("body").asString();
        String path = send.path("path").asString();
        JsonNode message = Json.parse(body);
        String group = message.path("message").path("username").asString(message.path("username").asString(""));
        Api.Reply answer;
        if (!PATHS.contains(path) || !scope.groups().contains(group)) {
            answer = new Api.Reply(403, "{\"error\":{\"code\":\"COLLECTOR_REFUSED\","
                    + "\"message\":\"目标群不在这台采集端的允许范围内\"}}");
        } else {
            answer = call(() -> collector.werc.post(path, body, Duration.ofSeconds(30),
                    "Idempotency-Key", send.path("delivery_key").asString()));
        }
        // 结果必须送达后台；送不到时领取会过期，后台用同一个键查询，不会重复发送。
        report("/api/ingest/outbox/" + send.path("id").asLong() + "/result?" + collector.account()
                + "&lease_epoch=" + send.path("lease_epoch").asLong(), answer);
        collector.status.sent.incrementAndGet();
        return true;
    }

    private interface Call {
        Api.Reply run() throws IOException, InterruptedException;
    }

    /** 连接失败或超时记为 0，表示不知道 WeRC 是否收到。 */
    private static Api.Reply call(Call call) throws InterruptedException {
        try {
            return call.run();
        } catch (IOException e) {
            Main.log("WeRC 没有答复：" + e.getMessage());
            return new Api.Reply(0, "");
        }
    }

    private void report(String path, Api.Reply answer) throws Exception {
        IOException last = null;
        for (int i = 0; i < 5; i++) {
            try {
                Api.Reply reply = collector.server.post(path + "&werc_status=" + answer.status(), answer.body());
                if (reply.ok()) {
                    return;
                }
                last = new Api.HttpException(reply);
            } catch (IOException e) {
                last = e;
            }
            Collector.sleep(2000L << i);
        }
        throw last;
    }
}
