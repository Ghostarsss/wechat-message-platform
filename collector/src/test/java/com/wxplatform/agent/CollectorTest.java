package com.wxplatform.agent;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 用本机假服务模拟 WeRC 和后台，不访问任何真实账号。 */
class CollectorTest {

    @TempDir
    Path dir;
    HttpServer http;
    final List<String> requests = new CopyOnWriteArrayList<>();
    /** 凭据发到了另一边的请求，应始终为空。 */
    final List<String> leaked = new CopyOnWriteArrayList<>();
    volatile String stream = "";
    volatile int messageStatus = 200;
    volatile String outbox = "{\"send\":null,\"checks\":[]}";
    volatile String voiceJob;
    Collector collector;

    @BeforeEach
    void setUp() throws Exception {
        http = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        http.setExecutor(Executors.newCachedThreadPool(task -> {
            Thread thread = new Thread(task);
            thread.setDaemon(true);
            return thread;
        }));
        http.createContext("/", this::answer);
        http.start();
    }

    @AfterEach
    void tearDown() {
        if (collector != null) {
            collector.stop();
        }
        http.stop(0);
        assertEquals(List.of(), leaked);
    }

    private void answer(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        requests.add(exchange.getRequestMethod() + " " + path + " " + body);
        boolean backend = path.startsWith("/api/ingest");
        if (exchange.getRequestHeaders().containsKey(backend ? "Authorization" : "X-Ingest-Key")) {
            leaked.add(path);
        }
        int status = 200;
        String reply = "{}";
        if (path.equals("/api/ingest/config")) {
            reply = "{\"groups\":[\"g1@chatroom\"],\"discovery\":true,\"send_allowed\":true,"
                    + "\"max_upload_bytes\":1000,\"version\":\"v1\"}";
        } else if (path.equals("/api/ingest/heartbeat")) {
            reply = "{\"config_version\":\"v1\"}";
        } else if (path.equals("/api/ingest/messages")) {
            status = messageStatus;
            reply = "{\"outcome\":\"STORED\"}";
        } else if (path.equals("/api/ingest/outbox/claim")) {
            reply = outbox;
        } else if (path.equals("/api/ingest/media/claim")) {
            String job = body.contains("\"voice\":true") ? voiceJob : null;
            if (job == null) {
                status = 204;
            } else {
                voiceJob = null;
                reply = job;
            }
        } else if (path.equals("/api/v1/messages/native/stream")) {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            reply = stream;
        } else if (path.endsWith("/voice")) {
            exchange.getResponseHeaders().add("Content-Disposition", "attachment; filename=\"v.wav\"");
            reply = "audio";
        } else if (path.equals("/api/v1/messages/send/quote")) {
            status = 202;
            reply = "{\"metadata\":{\"id\":\"op1\"}}";
        }
        byte[] bytes = status == 204 ? new byte[0] : reply.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            exchange.getResponseBody().write(bytes);
        }
        exchange.close();
    }

    private Collector create(boolean send) throws IOException {
        Settings settings = Settings.load(dir.resolve("collector.properties"));
        String url = "http://127.0.0.1:" + http.getAddress().getPort();
        settings.set("werc.base-url", url);
        settings.set("werc.account-id", "acct_test");
        settings.set("werc.token", "t");
        settings.set("server.base-url", url);
        settings.set("server.ingest-key", "k");
        settings.set("collector.send-enabled", Boolean.toString(send));
        assertNull(settings.problem());
        collector = new Collector(settings);
        return collector;
    }

    private static String event(long position, String group) {
        return "event: message.received\nid: " + position + "\ndata: {\"position\":" + position
                + ",\"payload\":{\"route\":{\"conversation\":\"" + group + "\"},\"text\":\"内容" + position + "\"}}\n\n";
    }

    private long count(String prefix) {
        return requests.stream().filter(r -> r.startsWith(prefix)).count();
    }

    private static void await(BooleanSupplier done) {
        long end = System.currentTimeMillis() + 15_000;
        while (!done.getAsBoolean()) {
            assertTrue(System.currentTimeMillis() < end, "等待超时");
            Collector.sleep(50);
        }
    }

    @Test
    void uploadsOnlyRegisteredGroups() throws Exception {
        stream = event(5, "g1@chatroom") + event(6, "private_user") + event(7, "g2@chatroom");
        create(false).start();
        await(() -> collector.status.messagePosition == 7);
        assertTrue(count("POST /api/ingest/messages") >= 1);
        assertTrue(requests.stream().noneMatch(r -> r.contains("内容6") || r.contains("内容7")));
        assertEquals("7", Files.readString(dir.resolve("collector-position.txt")));
    }

    @Test
    void deniedCredentialStopsInsteadOfSkipping() throws Exception {
        messageStatus = 403;
        stream = event(5, "g1@chatroom") + event(6, "g1@chatroom");
        create(false).start();
        await(() -> collector.status.messages.equals("BLOCKED"));
        assertEquals(0, collector.status.messagePosition);
        assertEquals(0, count("POST /api/ingest/quarantine"));
    }

    @Test
    void rejectedMessageIsRegisteredWithoutContent() throws Exception {
        messageStatus = 400;
        stream = event(5, "g1@chatroom");
        create(false).start();
        await(() -> collector.status.messagePosition == 5);
        assertEquals(1, count("POST /api/ingest/quarantine"));
        assertTrue(requests.stream().filter(r -> r.startsWith("POST /api/ingest/quarantine"))
                .noneMatch(r -> r.contains("内容")));
    }

    @Test
    void sendsQuoteAndReportsRawAnswer() throws Exception {
        String send = "{\"send\":{\"id\":9,\"lease_epoch\":2,\"path\":\"/api/v1/messages/send/quote\","
                + "\"delivery_key\":\"0123456789abcdef\",\"body\":\"{\\\"message\\\":{\\\"username\\\":\\\"%s\\\"}}\"},"
                + "\"checks\":[{\"id\":8,\"operation_id\":\"op0\",\"reconcile\":true}]}";
        Collector.Scope scope = new Collector.Scope(Set.of("g1@chatroom"), false, true, 0, "v", 0);
        outbox = send.formatted("g1@chatroom");
        assertTrue(new Sender(create(true)).next(scope));
        assertEquals(1, count("POST /api/v1/outbox/op0/reconcile"));
        assertEquals(1, count("POST /api/ingest/outbox/8/check"));
        assertEquals(1, count("POST /api/ingest/outbox/9/result {\"metadata\":{\"id\":\"op1\"}}"));
        outbox = send.formatted("other@chatroom");
        assertTrue(new Sender(collector).next(scope));
        assertEquals(1, count("POST /api/v1/messages/send/quote"));
    }

    @Test
    void uploadsVoice() throws Exception {
        create(false).start();
        await(() -> collector.scope() != null);
        voiceJob = "{\"id\":3,\"lease_epoch\":1,\"position\":5,\"media_kind\":\"VOICE\",\"action\":\"DOWNLOAD\"}";
        await(() -> collector.status.files.get() == 1);
        assertTrue(requests.stream().anyMatch(r -> r.startsWith("POST /api/ingest/media/3/content")
                && r.contains("filename=\"v.wav\"") && r.contains("audio")));
    }

    @Test
    void refusesPlainHttpToRemoteBackend() {
        assertNotNull(Settings.checkServer("http://10.0.0.5:8080"));
        assertNotNull(Settings.checkServer("https://user:pw@example.com"));
        assertNull(Settings.checkServer("https://bot.example.com"));
        assertNotNull(Settings.checkWerc("http://192.168.1.3:5031"));
    }

    @Test
    void fileNamesAreSafe() {
        assertEquals("报告.pdf", MediaWorker.fileName(
                "attachment; filename*=UTF-8''%E6%8A%A5%E5%91%8A.pdf", 1, "FILE"));
        assertFalse(MediaWorker.fileName("attachment; filename=\"a/b\\c\"", 1, "FILE").matches(".*[/\\\\].*"));
        assertEquals("7-video.mp4", MediaWorker.fileName("", 7, "VIDEO"));
    }
}
