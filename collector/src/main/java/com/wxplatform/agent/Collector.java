package com.wxplatform.agent;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 收消息、作者更新、心跳和附件、发送各占一个线程，互不阻塞。
 * 只上传后台登记的群；其他会话只在本机计数。
 */
final class Collector {

    /** 采集范围超过该时间没有向后台确认，就先确认再继续处理。 */
    private static final Duration SCOPE_AGE = Duration.ofSeconds(90);
    private static final long HEARTBEAT_MILLIS = 20_000;
    private static final int MAX_REJECTED = 3;

    record Scope(Set<String> groups, boolean discovery, boolean sendAllowed, long maxUpload,
                 String version, long checkedAt) {
    }

    final Settings settings;
    final Api werc;
    final Api server;
    final Status status = new Status();
    private final String account;
    private final Positions messages;
    private final Positions events;
    private final Map<String, Long> seen = new ConcurrentHashMap<>();
    private final Object scopeLock = new Object();
    private volatile Scope scope;
    private volatile boolean running = true;
    /** 连续被后台拒绝的消息数。 */
    private int rejected;

    Collector(Settings settings) throws IOException {
        this.settings = settings;
        this.werc = Api.werc(settings);
        this.server = Api.server(settings);
        this.account = "account_id=" + Api.encode(settings.accountId());
        this.messages = new Positions(settings.path("collector.position-file", "collector-position.txt"),
                settings.initialPosition());
        this.events = new Positions(settings.path("collector.event-position-file",
                "collector-event-position.txt"), 0);
        status.messagePosition = messages.get();
        status.eventPosition = events.get();
        status.sendEnabled = settings.sendEnabled();
    }

    void start() {
        thread("heartbeat", this::heartbeatLoop);
        thread("messages", () -> reconnect(this::streamMessages, true));
        thread("events", () -> reconnect(this::streamEvents, false));
        if (settings.mediaEnabled()) {
            // 语音单独一个线程，不会被大视频挡住。
            thread("voice", new MediaWorker(this, true)::run);
            thread("media", new MediaWorker(this, false)::run);
        }
        if (settings.sendEnabled()) {
            thread("sender", new Sender(this)::run);
        }
    }

    void stop() {
        running = false;
    }

    boolean running() {
        return running;
    }

    String account() {
        return account;
    }

    ObjectNode body() {
        return Json.object().put("account_id", settings.accountId());
    }

    /** 最近确认过的采集范围；还没有取得时返回 null。 */
    Scope scope() {
        return scope;
    }

    private static void thread(String name, Runnable task) {
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        thread.start();
    }

    static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ---- 采集范围与心跳 ----

    private void heartbeatLoop() {
        while (running) {
            Map<String, Long> reported = new HashMap<>(seen);
            try {
                ObjectNode body = body();
                body.set("status", status.toJson());
                body.set("seen", Json.tree(reported));
                Api.Reply reply = server.post("/api/ingest/heartbeat", body.toString());
                if (!reply.ok()) {
                    throw new Api.HttpException(reply);
                }
                reported.forEach((id, count) -> seen.computeIfPresent(id,
                        (key, now) -> now > count ? now - count : null));
                status.server = "已连接";
                synchronized (scopeLock) {
                    if (scope != null && scope.version().equals(reply.json().path("config_version").asString(""))) {
                        scope = new Scope(scope.groups(), scope.discovery(), scope.sendAllowed(),
                                scope.maxUpload(), scope.version(), System.nanoTime());
                    } else {
                        loadScope();
                    }
                }
            } catch (Exception e) {
                status.server = "连接失败：" + e.getMessage();
                Main.log("后台心跳失败：" + e.getMessage());
            }
            sleep(HEARTBEAT_MILLIS);
        }
    }

    private void loadScope() throws IOException, InterruptedException {
        Api.Reply reply = server.get("/api/ingest/config?" + account);
        JsonNode json = reply.json();
        if (!reply.ok()) {
            throw new Api.HttpException(reply);
        }
        if (!json.path("groups").isArray() || !json.path("version").isString()) {
            throw new IOException("后台返回的采集范围格式不正确");
        }
        Set<String> groups = new HashSet<>();
        json.path("groups").forEach(group -> groups.add(group.asString()));
        scope = new Scope(Set.copyOf(groups), json.path("discovery").asBoolean(false),
                json.path("send_allowed").asBoolean(false), json.path("max_upload_bytes").asLong(0),
                json.path("version").asString(), System.nanoTime());
        status.groups = groups.size();
        status.sendAllowed = scope.sendAllowed();
        Main.log("采集范围已更新，共 " + groups.size() + " 个群");
    }

    /** 等到采集范围有效为止。取不到时停在原位置，不会按旧范围继续，也不会改为全部上传。 */
    private Scope freshScope() throws IOException {
        long delay = 2;
        while (running) {
            Scope now = scope;
            if (now != null && System.nanoTime() - now.checkedAt() < SCOPE_AGE.toNanos()) {
                return now;
            }
            status.messages = "WAITING_CONFIG";
            try {
                synchronized (scopeLock) {
                    loadScope();
                }
                status.messages = "CONNECTED";
                continue;
            } catch (IOException e) {
                status.messageError = "读取采集范围失败：" + e.getMessage();
            } catch (InterruptedException e) {
                throw new IOException("已停止", e);
            }
            sleep(delay * 1000);
            delay = Math.min(60, delay * 2);
        }
        throw new IOException("已停止");
    }

    // ---- 两个事件流 ----

    private interface Stream {
        void run() throws Exception;
    }

    private void reconnect(Stream stream, boolean main) {
        long delay = 2;
        while (running) {
            long started = System.nanoTime();
            String error = null;
            try {
                stream.run();
            } catch (Exception e) {
                error = e.getMessage() == null ? e.toString() : e.getMessage();
                Main.log((main ? "消息" : "作者更新") + "连接中断：" + error);
            }
            if (main) {
                status.messages = "RECONNECT_WAIT";
                status.messageError = error;
            } else {
                status.events = "RECONNECT_WAIT";
                status.eventError = error;
            }
            delay = System.nanoTime() - started > 60_000_000_000L ? 2 : Math.min(main ? 60 : 300, delay * 2);
            sleep(delay * 1000);
        }
    }

    private void streamMessages() throws Exception {
        freshScope();
        long after = messages.get();
        werc.stream("/api/v1/messages/native/stream?" + account + "&after=" + after, () -> {
            status.messages = "CONNECTED";
            status.messageError = null;
        }, () -> running, (type, id, data) -> {
            if (type.equals("message.received")) {
                JsonNode row = Json.parse(data);
                long position = position(id, row);
                handle(position, data, row);
                messages.advance(position);
                status.messagePosition = messages.get();
            }
        });
    }

    /** 事件自身的编号只用于续传；消息位置在 payload.position 中。 */
    private void streamEvents() throws Exception {
        werc.stream("/api/v1/events/stream?" + account + "&after=" + events.get(), () -> {
            status.events = "CONNECTED";
            status.eventError = null;
        }, () -> running, (type, id, data) -> {
            if (id == null) {
                return;
            }
            long position = Json.parse(data).path("payload").path("position").asLong(0);
            if (type.equals("receive.author_updated") && position > settings.initialPosition()) {
                refresh(position);
            }
            events.advance(Long.parseLong(id));
            status.eventPosition = events.get();
        });
    }

    /** 作者或 @ 信息补齐后重新读取这条消息，后台会更新原记录。 */
    private void refresh(long position) throws Exception {
        while (running && position > messages.get()) {
            sleep(500);
        }
        Api.Reply reply = werc.get("/api/v1/messages/native?" + account + "&after=" + (position - 1) + "&limit=1");
        if (!reply.ok()) {
            throw new Api.HttpException(reply);
        }
        JsonNode row = reply.json().path("data").path(0);
        // 原消息已不在时会返回后一条，不能当成同一条处理。
        if (row.path("position").asLong(0) == position && freshScope().groups().contains(conversation(row))) {
            push(position, row.toString(), true);
        }
    }

    private static long position(String id, JsonNode row) throws IOException {
        long position = id != null && id.matches("\\d{1,18}") ? Long.parseLong(id) : row.path("position").asLong(0);
        if (position < 1) {
            throw new IOException("WeRC 事件没有有效位置");
        }
        return position;
    }

    private static String conversation(JsonNode row) {
        return row.path("payload").path("route").path("conversation").asString("");
    }

    private void handle(long position, String raw, JsonNode row) throws Exception {
        String conversation = conversation(row);
        if (conversation.isEmpty()) {
            // 不能确认属于哪个群，正文不上传。
            quarantine(position);
            return;
        }
        Scope allowed = freshScope();
        if (!allowed.groups().contains(conversation)) {
            status.skipped.incrementAndGet();
            if (allowed.discovery() && conversation.endsWith("@chatroom")) {
                seen.merge(conversation, 1L, Long::sum);
            }
            return;
        }
        push(position, raw, false);
    }

    /** 直到后台明确接收才返回。凭据失效或连续被拒绝时停在这里并告警，不跳过消息。 */
    private void push(long position, String raw, boolean update) throws Exception {
        String body = "{\"account_id\":" + Json.tree(settings.accountId()) + ",\"position\":" + position
                + ",\"received_at\":\"" + OffsetDateTime.now() + "\",\"event\":" + raw + "}";
        long delay = 2;
        while (running) {
            String error;
            try {
                Api.Reply reply = server.post("/api/ingest/messages", body);
                if (reply.ok() && reply.json().path("outcome").isString()) {
                    if (!update) {
                        rejected = 0;
                        status.uploaded.incrementAndGet();
                        status.messages = "CONNECTED";
                        status.messageError = null;
                    }
                    return;
                }
                error = reply.problem();
                if (reply.status() == 400 && update) {
                    Main.log("作者更新被后台拒绝，位置 " + position + "：" + error);
                    return;
                }
                if (reply.status() == 400 && rejected < MAX_REJECTED) {
                    rejected++;
                    quarantine(position);
                    return;
                }
                if (reply.denied() || reply.status() == 400) {
                    delay = 60;
                    if (!update) {
                        status.messages = "BLOCKED";
                    }
                }
            } catch (IOException e) {
                error = String.valueOf(e.getMessage());
            }
            if (!update) {
                status.messageError = "位置 " + position + " 没有上传成功：" + error;
            }
            Main.log("位置 " + position + " 上传失败，" + delay + " 秒后重试：" + error);
            sleep(delay * 1000);
            delay = Math.min(60, delay * 2);
        }
        throw new IOException("已停止");
    }

    private void quarantine(long position) throws Exception {
        Api.Reply reply = server.post("/api/ingest/quarantine", body().put("position", position).toString());
        if (!reply.ok()) {
            throw new Api.HttpException(reply);
        }
        Main.log("位置 " + position + " 无法处理，已在后台登记");
    }
}
