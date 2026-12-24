import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Properties;
import java.util.UUID;

/**
 * Standalone cross-machine collector (JDK 17 only, no dependencies).
 *
 * Runs on the Windows host next to WeRC, subscribes to the local WeRC SSE
 * stream, and pushes every raw message row to the Spring Boot backend
 * (POST /api/ingest/messages, X-Ingest-Key). For image/file/video messages it
 * also downloads the body from WeRC (POST prepare + GET read) and uploads it
 * (POST /api/ingest/attachments).
 *
 * Reliability: the local position file is advanced only after the backend
 * returns 200. Push failures retry with backoff; the backend deduplicates by
 * (account_id, position), so retries never create duplicate rows.
 * Attachment upload failure does not lose the message (already stored); it is
 * logged and can be re-fetched later from WeRC within its 24h cache window.
 *
 * Sending (collector.send-enabled=true): a second thread asks the backend for
 * approved messages, posts them to WeRC, and reports WeRC's answer. Each item
 * carries a fixed Idempotency-Key, so repeating it never sends twice.
 *
 * WeRC may confirm the sender and mentions of a message after delivering it. A
 * further thread follows receive.author_updated and pushes such rows again, so
 * the backend can complete them (needs events:read).
 *
 * Config: collector.properties next to the working directory, or pass a path
 * as args[0]. See config/collector.properties.example.
 */
public class CollectorClient {

    private final Properties config = new Properties();
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();
    private volatile boolean running = true;
    /** Last message position the backend has stored. */
    private volatile long confirmedPosition;

    public static void main(String[] args) throws Exception {
        CollectorClient client = new CollectorClient();
        Path configPath = args.length > 0 ? Path.of(args[0]) : Path.of("collector.properties");
        try (InputStream in = Files.newInputStream(configPath)) {
            client.config.load(in);
        }
        Runtime.getRuntime().addShutdownHook(new Thread(() -> client.running = false));
        client.run();
    }

    private String cfg(String key, String fallback) {
        String value = config.getProperty(key, fallback);
        return value == null ? null : value.trim();
    }

    private void run() throws Exception {
        String wercBase = stripSlash(cfg("werc.base-url", "http://127.0.0.1:5031"));
        String accountId = cfg("werc.account-id", "");
        String token = cfg("werc.token", "");
        String serverBase = stripSlash(cfg("server.base-url", ""));
        String ingestKey = cfg("server.ingest-key", "");
        boolean downloadMedia = Boolean.parseBoolean(cfg("collector.download-media", "true"));
        Path positionFile = Path.of(cfg("collector.position-file", "collector-position.txt"));
        if (accountId.isEmpty() || token.isEmpty() || serverBase.isEmpty() || ingestKey.isEmpty()) {
            System.err.println("collector.properties must set werc.account-id, werc.token, "
                    + "server.base-url and server.ingest-key");
            System.exit(2);
        }
        if (!serverBase.startsWith("https://") && !serverBase.contains("127.0.0.1")
                && !serverBase.contains("localhost")) {
            System.err.println("WARNING: server.base-url is not HTTPS; messages and the "
                    + "ingest key would travel in clear text.");
        }

        long initialPosition = Long.parseLong(cfg("collector.initial-position", "0"));
        confirmedPosition = readPosition(positionFile, initialPosition);
        Path eventFile = Path.of(cfg("collector.event-position-file", "collector-event-position.txt"));
        Thread events = new Thread(() -> eventLoop(wercBase, accountId, token, serverBase,
                ingestKey, initialPosition, eventFile), "werc-events");
        events.setDaemon(true);
        events.start();
        if (Boolean.parseBoolean(cfg("collector.send-enabled", "false"))) {
            Thread sender = new Thread(() -> sendLoop(wercBase, accountId, token,
                    serverBase, ingestKey), "outbox-sender");
            sender.setDaemon(true);
            sender.start();
        }

        long position = confirmedPosition;
        long backoffSeconds = 2;
        System.out.println("collector started, account=" + accountId
                + " resume after position=" + position);

        while (running) {
            try {
                position = streamOnce(wercBase, accountId, token, serverBase, ingestKey,
                        downloadMedia, positionFile, position);
                backoffSeconds = 2;
                System.out.println("SSE stream ended, reconnecting in " + backoffSeconds + "s");
            } catch (Exception e) {
                System.err.println("collector error: " + e.getMessage()
                        + " ; reconnecting in " + backoffSeconds + "s");
            }
            sleep(backoffSeconds * 1000);
            backoffSeconds = Math.min(60, backoffSeconds * 2);
            position = readPosition(positionFile, position);
        }
    }

    private void eventLoop(String wercBase, String accountId, String token, String serverBase,
                           String ingestKey, long initialPosition, Path eventFile) {
        long delay = 2;
        while (running) {
            long started = System.currentTimeMillis();
            try {
                followEvents(wercBase, accountId, token, serverBase, ingestKey,
                        initialPosition, eventFile);
            } catch (InterruptedException e) {
                return;
            } catch (Exception e) {
                System.err.println("event stream error (events:read is required): " + e.getMessage());
            }
            delay = System.currentTimeMillis() - started > 60_000 ? 2 : Math.min(300, delay * 2);
            try {
                Thread.sleep(delay * 1000);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private void followEvents(String wercBase, String accountId, String token, String serverBase,
                              String ingestKey, long initialPosition, Path eventFile) throws Exception {
        String account = "account_id=" + URLEncoder.encode(accountId, StandardCharsets.UTF_8);
        HttpResponse<InputStream> response = http.send(
                HttpRequest.newBuilder(URI.create(wercBase + "/api/v1/events/stream?" + account
                                + "&after=" + readPosition(eventFile, 0)))
                        .header("Authorization", "Bearer " + token)
                        .header("Accept", "text/event-stream")
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofInputStream());
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            if (response.statusCode() != 200) {
                throw new IOException("HTTP " + response.statusCode());
            }
            String type = null;
            String id = null;
            String data = "";
            String line;
            while (running && (line = reader.readLine()) != null) {
                if (line.startsWith("event:")) {
                    type = line.substring(6).trim();
                } else if (line.startsWith("id:")) {
                    id = line.substring(3).trim();
                } else if (line.startsWith("data:")) {
                    data += line.substring(5).trim();
                } else if (line.isEmpty()) {
                    if (id != null) {
                        long position = extractPosition(data);
                        if ("receive.author_updated".equals(type) && position > initialPosition) {
                            pushAgain(wercBase, account, token, serverBase, ingestKey, accountId, position);
                        }
                        writePosition(eventFile, Long.parseLong(id));
                    }
                    type = null;
                    id = null;
                    data = "";
                }
            }
        }
    }

    /** Read one row again and push it; the backend completes the stored message. */
    private void pushAgain(String wercBase, String account, String token, String serverBase,
                           String ingestKey, String accountId, long position) throws Exception {
        // Pushing a row ahead of the message stream would move the backend
        // cursor past rows that are still missing.
        while (running && position > confirmedPosition) {
            Thread.sleep(1000);
        }
        HttpResponse<String> page = http.send(
                HttpRequest.newBuilder(URI.create(wercBase + "/api/v1/messages/native?" + account
                                + "&after=" + (position - 1) + "&limit=1"))
                        .header("Authorization", "Bearer " + token)
                        .timeout(Duration.ofSeconds(30))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (page.statusCode() != 200) {
            throw new IOException("message read HTTP " + page.statusCode());
        }
        String row = firstRow(page.body());
        if (row == null) {
            return;
        }
        try {
            pushWithRetry(serverBase, ingestKey, accountId, position, row);
        } catch (IOException e) {
            // The row at this position is gone and another one was returned.
            System.err.println("author update skipped position=" + position + ": " + e.getMessage());
        }
    }

    /** First object of the "data" array, cut out verbatim. */
    static String firstRow(String page) {
        int data = page.indexOf("\"data\"");
        int start = data < 0 ? -1 : page.indexOf('{', data);
        if (start < 0) {
            return null;
        }
        int depth = 0;
        boolean quoted = false;
        for (int i = start; i < page.length(); i++) {
            char c = page.charAt(i);
            if (quoted) {
                if (c == '\\') {
                    i++;
                } else if (c == '"') {
                    quoted = false;
                }
            } else if (c == '"') {
                quoted = true;
            } else if (c == '{') {
                depth++;
            } else if (c == '}' && --depth == 0) {
                return page.substring(start, i + 1);
            }
        }
        return null;
    }

    private void sendLoop(String wercBase, String accountId, String token,
                          String serverBase, String ingestKey) {
        System.out.println("sending approved messages is enabled");
        long delay = 2;
        while (running) {
            try {
                boolean sent = sendNext(wercBase, accountId, token, serverBase, ingestKey);
                delay = 2;
                if (sent) {
                    continue;
                }
            } catch (InterruptedException e) {
                return;
            } catch (Exception e) {
                System.err.println("outbox error: " + e.getMessage() + ", retry in " + delay + "s");
                delay = Math.min(60, delay * 2);
            }
            try {
                Thread.sleep(delay * 1000);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /** Send one approved message. Returns false when nothing is waiting. */
    private boolean sendNext(String wercBase, String accountId, String token,
                             String serverBase, String ingestKey) throws Exception {
        String account = "account_id=" + URLEncoder.encode(accountId, StandardCharsets.UTF_8);
        HttpResponse<String> next = http.send(
                HttpRequest.newBuilder(URI.create(serverBase + "/api/ingest/outbox/next?" + account))
                        .header("X-Ingest-Key", ingestKey)
                        .timeout(Duration.ofSeconds(30))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (next.statusCode() == 204) {
            return false;
        }
        if (next.statusCode() != 200) {
            throw new IOException("outbox HTTP " + next.statusCode());
        }
        long itemId = Long.parseLong(next.headers().firstValue("X-Outbox-Id").orElseThrow(
                () -> new IOException("outbox response has no X-Outbox-Id")));
        String deliveryKey = next.headers().firstValue("X-Delivery-Key").orElseThrow(
                () -> new IOException("outbox response has no X-Delivery-Key"));
        int status = 0;
        String answer = "";
        try {
            HttpResponse<String> response = http.send(
                    HttpRequest.newBuilder(URI.create(wercBase + "/api/v1/messages/send-text"))
                            .header("Authorization", "Bearer " + token)
                            .header("Content-Type", "application/json")
                            .header("Idempotency-Key", deliveryKey)
                            .timeout(Duration.ofSeconds(30))
                            .POST(HttpRequest.BodyPublishers.ofString(next.body(), StandardCharsets.UTF_8))
                            .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            status = response.statusCode();
            answer = response.body();
        } catch (IOException e) {
            // Reported as status 0; the backend schedules a retry with the same key.
            System.err.println("WeRC send failed for outbox item " + itemId + ": " + e.getMessage());
        }
        HttpResponse<String> result = http.send(
                HttpRequest.newBuilder(URI.create(serverBase + "/api/ingest/outbox/" + itemId
                                + "/result?" + account + "&werc_status=" + status))
                        .header("X-Ingest-Key", ingestKey)
                        .header("Content-Type", "application/json")
                        .timeout(Duration.ofSeconds(30))
                        .POST(HttpRequest.BodyPublishers.ofString(answer, StandardCharsets.UTF_8))
                        .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (result.statusCode() != 200) {
            throw new IOException("outbox result HTTP " + result.statusCode());
        }
        System.out.println("outbox item " + itemId + " handed to WeRC, HTTP " + status);
        return true;
    }

    /** One SSE connection. Returns the last confirmed position. */
    private long streamOnce(String wercBase, String accountId, String token,
                            String serverBase, String ingestKey, boolean downloadMedia,
                            Path positionFile, long after) throws Exception {
        String url = wercBase + "/api/v1/messages/native/stream?account_id="
                + URLEncoder.encode(accountId, StandardCharsets.UTF_8) + "&after=" + after;
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .header("Authorization", "Bearer " + token)
                .header("Accept", "text/event-stream")
                .header("Last-Event-ID", Long.toString(after))
                .GET()
                .build();
        HttpResponse<InputStream> response = http.send(request,
                HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() != 200) {
            String body = new String(response.body().readAllBytes(), StandardCharsets.UTF_8);
            throw new IOException("WeRC SSE HTTP " + response.statusCode() + ": "
                    + body.substring(0, Math.min(200, body.length())));
        }
        System.out.println("connected to WeRC SSE after=" + after);
        long position = after;
        String eventType = null;
        String eventId = null;
        StringBuilder data = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            String line;
            while (running && (line = reader.readLine()) != null) {
                if (line.isEmpty()) {
                    if ("message.received".equals(eventType) && data.length() > 0) {
                        long eventPosition = eventId != null
                                ? Long.parseLong(eventId) : extractPosition(data.toString());
                        boolean stored = pushWithRetry(serverBase, ingestKey, accountId,
                                eventPosition, data.toString());
                        position = Math.max(position, eventPosition);
                        writePosition(positionFile, position);
                        confirmedPosition = position;
                        if (downloadMedia && stored) {
                            maybeUploadAttachment(wercBase, accountId, token,
                                    serverBase, ingestKey, eventPosition, data.toString());
                        }
                    } else if ("stream.closed".equals(eventType)) {
                        System.err.println("WeRC stream.closed: " + data);
                    }
                    eventType = null;
                    eventId = null;
                    data.setLength(0);
                } else if (line.startsWith("event:")) {
                    eventType = line.substring(6).trim();
                } else if (line.startsWith("id:")) {
                    eventId = line.substring(3).trim();
                } else if (line.startsWith("data:")) {
                    if (data.length() > 0) {
                        data.append('\n');
                    }
                    data.append(line.substring(5).trim());
                }
                // ':' comment lines are keep-alive, ignore.
            }
        }
        return position;
    }

    /** Returns false when the backend skipped the row (paused or purged group). */
    private boolean pushWithRetry(String serverBase, String ingestKey, String accountId,
                               long position, String rawRowJson) throws Exception {
        String body = "{\"account_id\":" + jsonString(accountId)
                + ",\"position\":" + position
                + ",\"event\":" + rawRowJson + "}";
        long delay = 2;
        while (running) {
            try {
                HttpRequest request = HttpRequest.newBuilder(
                                URI.create(serverBase + "/api/ingest/messages"))
                        .header("Content-Type", "application/json")
                        .header("X-Ingest-Key", ingestKey)
                        .timeout(Duration.ofSeconds(30))
                        .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                        .build();
                HttpResponse<String> response = http.send(request,
                        HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200) {
                    return !response.body().contains("\"messageId\":-1");
                }
                System.err.println("ingest HTTP " + response.statusCode()
                        + " for position " + position + ", retry in " + delay + "s");
                if (response.statusCode() == 400) {
                    // Malformed row will never succeed; fail loudly instead of
                    // looping forever, but do not advance the position file.
                    throw new IOException("backend rejected message position " + position
                            + ": " + response.body());
                }
            } catch (IOException e) {
                if (e.getMessage() != null && e.getMessage().startsWith("backend rejected")) {
                    throw e;
                }
                System.err.println("ingest failed for position " + position
                        + ": " + e.getMessage() + ", retry in " + delay + "s");
            }
            sleep(delay * 1000);
            delay = Math.min(60, delay * 2);
        }
        throw new IOException("collector stopped while pushing position " + position);
    }

    private void maybeUploadAttachment(String wercBase, String accountId, String token,
                                       String serverBase, String ingestKey,
                                       long position, String rawRowJson) {
        String kind = mediaKindOf(rawRowJson);
        if (kind == null) {
            return;
        }
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                String mediaPath = wercBase + "/api/v1/messages/native/" + position + "/"
                        + kind.toLowerCase() + "?account_id="
                        + URLEncoder.encode(accountId, StandardCharsets.UTF_8);
                HttpResponse<String> prepare = http.send(
                        HttpRequest.newBuilder(URI.create(mediaPath))
                                .header("Authorization", "Bearer " + token)
                                .timeout(Duration.ofMinutes(3))
                                .POST(HttpRequest.BodyPublishers.noBody())
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
                if (prepare.statusCode() == 422 || prepare.statusCode() == 404) {
                    System.err.println("attachment unsupported position=" + position
                            + " kind=" + kind + " HTTP " + prepare.statusCode());
                    return;
                }
                if (prepare.statusCode() != 200) {
                    throw new IOException("prepare HTTP " + prepare.statusCode());
                }
                HttpResponse<byte[]> download = http.send(
                        HttpRequest.newBuilder(URI.create(mediaPath))
                                .header("Authorization", "Bearer " + token)
                                .timeout(Duration.ofMinutes(3))
                                .GET()
                                .build(),
                        HttpResponse.BodyHandlers.ofByteArray());
                if (download.statusCode() != 200) {
                    throw new IOException("download HTTP " + download.statusCode());
                }
                String fileName = fileNameOf(download, position, kind);
                uploadAttachment(serverBase, ingestKey, accountId, position, kind,
                        fileName, download.body());
                System.out.println("attachment uploaded position=" + position
                        + " kind=" + kind + " bytes=" + download.body().length);
                return;
            } catch (Exception e) {
                System.err.println("attachment attempt " + attempt + " failed position="
                        + position + " kind=" + kind + ": " + e.getMessage());
                sleep(attempt * 5000L);
            }
        }
        System.err.println("attachment upload gave up position=" + position + " kind=" + kind
                + " (message itself is stored; body can be re-fetched within 24h)");
    }

    private void uploadAttachment(String serverBase, String ingestKey, String accountId,
                                  long position, String kind, String fileName,
                                  byte[] bytes) throws Exception {
        String boundary = "----collector" + UUID.randomUUID();
        StringBuilder head = new StringBuilder();
        head.append("--").append(boundary).append("\r\n")
                .append("Content-Disposition: form-data; name=\"account_id\"\r\n\r\n")
                .append(accountId).append("\r\n")
                .append("--").append(boundary).append("\r\n")
                .append("Content-Disposition: form-data; name=\"position\"\r\n\r\n")
                .append(position).append("\r\n")
                .append("--").append(boundary).append("\r\n")
                .append("Content-Disposition: form-data; name=\"media_kind\"\r\n\r\n")
                .append(kind).append("\r\n")
                .append("--").append(boundary).append("\r\n")
                .append("Content-Disposition: form-data; name=\"file\"; filename=\"")
                .append(fileName.replace("\"", "")).append("\"\r\n")
                .append("Content-Type: application/octet-stream\r\n\r\n");
        byte[] headBytes = head.toString().getBytes(StandardCharsets.UTF_8);
        byte[] tailBytes = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);
        byte[] body = new byte[headBytes.length + bytes.length + tailBytes.length];
        System.arraycopy(headBytes, 0, body, 0, headBytes.length);
        System.arraycopy(bytes, 0, body, headBytes.length, bytes.length);
        System.arraycopy(tailBytes, 0, body, headBytes.length + bytes.length, tailBytes.length);
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create(serverBase + "/api/ingest/attachments"))
                        .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                        .header("X-Ingest-Key", ingestKey)
                        .timeout(Duration.ofMinutes(3))
                        .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IOException("upload HTTP " + response.statusCode() + ": " + response.body());
        }
    }

    /** Minimal field extraction without a JSON library. */
    private String mediaKindOf(String rawRowJson) {
        long type = extractLong(rawRowJson, "\"message_type\"");
        if (type == 3) {
            return "IMAGE";
        }
        if (type == 43 || type == 62) {
            return "VIDEO";
        }
        if (type == 49 && (extractLong(rawRowJson, "\"app_subtype\"") == 6
                || rawRowJson.contains("\"file\""))) {
            return "FILE";
        }
        return null;
    }

    private long extractPosition(String rawRowJson) {
        return extractLong(rawRowJson, "\"position\"");
    }

    private long extractLong(String json, String key) {
        int index = json.indexOf(key);
        if (index < 0) {
            return -1;
        }
        int colon = json.indexOf(':', index + key.length());
        if (colon < 0) {
            return -1;
        }
        int start = colon + 1;
        while (start < json.length() && Character.isWhitespace(json.charAt(start))) {
            start++;
        }
        int end = start;
        if (end < json.length() && json.charAt(end) == '-') {
            end++;
        }
        while (end < json.length() && Character.isDigit(json.charAt(end))) {
            end++;
        }
        if (end == start) {
            return -1;
        }
        try {
            return Long.parseLong(json.substring(start, end));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private String fileNameOf(HttpResponse<?> response, long position, String kind) {
        String disposition = response.headers()
                .firstValue("Content-Disposition").orElse("");
        int marker = disposition.indexOf("filename=");
        if (marker >= 0) {
            String name = disposition.substring(marker + 9).replace("\"", "").trim();
            int semi = name.indexOf(';');
            if (semi >= 0) {
                name = name.substring(0, semi).trim();
            }
            if (!name.isEmpty()) {
                return name;
            }
        }
        String ext = switch (kind) {
            case "IMAGE" -> "png";
            case "VIDEO" -> "mp4";
            default -> "bin";
        };
        return position + "-" + kind.toLowerCase() + "." + ext;
    }

    private long readPosition(Path file, long fallback) {
        try {
            if (Files.exists(file)) {
                return Long.parseLong(Files.readString(file).trim());
            }
        } catch (Exception e) {
            System.err.println("cannot read position file " + file + ": " + e.getMessage());
        }
        return fallback;
    }

    private void writePosition(Path file, long position) {
        try {
            Path temp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(temp, Long.toString(position));
            Files.move(temp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            System.err.println("cannot write position file: " + e.getMessage());
        }
    }

    private String jsonString(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private String stripSlash(String url) {
        while (url != null && url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        return url;
    }

    private void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            running = false;
        }
    }
}
