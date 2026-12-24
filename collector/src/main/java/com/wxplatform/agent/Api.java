package com.wxplatform.agent;

import tools.jackson.databind.JsonNode;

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
import java.time.Duration;
import java.util.function.BooleanSupplier;

/** 一个 HTTP 服务和它的凭据。WeRC 和后台各用一个实例，凭据不会发到另一边。 */
final class Api {

    /** 不跟随重定向，避免凭据被带到其他地址。 */
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();

    private final String base;
    private final String header;
    private final String credential;

    Api(String base, String header, String credential) {
        this.base = base;
        this.header = header;
        this.credential = credential;
    }

    static Api werc(Settings settings) {
        return new Api(settings.wercBase(), "Authorization", "Bearer " + settings.wercToken());
    }

    static Api server(Settings settings) {
        return new Api(settings.serverBase(), "X-Ingest-Key", settings.serverKey());
    }

    record Reply(int status, String body) {
        JsonNode json() {
            return Json.parse(body);
        }

        boolean ok() {
            return status >= 200 && status < 300;
        }

        /** 凭据无效或没有权限，重试没有意义，需要人处理。 */
        boolean denied() {
            return status == 401 || status == 403;
        }

        /** 只保留错误码和说明，不把整段响应写进日志。 */
        String problem() {
            JsonNode json = json();
            JsonNode error = json.path("error").isObject() ? json.path("error") : json;
            String text = (error.path("code").asString("") + " " + error.path("message").asString("")).trim();
            return "HTTP " + status + (text.isEmpty() ? "" : " " + text.substring(0, Math.min(200, text.length())));
        }
    }

    static final class HttpException extends IOException {
        final int status;

        HttpException(Reply reply) {
            super(reply.problem());
            this.status = reply.status();
        }
    }

    static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    Reply get(String path) throws IOException, InterruptedException {
        return text(request(path, Duration.ofSeconds(30)).GET().build());
    }

    Reply post(String path, String json, Duration timeout, String... headers)
            throws IOException, InterruptedException {
        HttpRequest.Builder request = request(path, timeout).header("Content-Type", "application/json");
        if (headers.length > 0) {
            request.headers(headers);
        }
        return text(request.POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8)).build());
    }

    Reply post(String path, String json) throws IOException, InterruptedException {
        return post(path, json, Duration.ofSeconds(30));
    }

    Reply upload(String path, String contentType, HttpRequest.BodyPublisher body)
            throws IOException, InterruptedException {
        return text(request(path, Duration.ofMinutes(10)).header("Content-Type", contentType).POST(body).build());
    }

    HttpResponse<InputStream> download(String path) throws IOException, InterruptedException {
        return HTTP.send(request(path, Duration.ofMinutes(5)).GET().build(),
                HttpResponse.BodyHandlers.ofInputStream());
    }

    interface EventHandler {
        void handle(String type, String id, String data) throws Exception;
    }

    /** 读取一次事件流，直到断开。 */
    void stream(String path, Runnable connected, BooleanSupplier running, EventHandler handler) throws Exception {
        HttpResponse<InputStream> response = HTTP.send(HttpRequest.newBuilder(URI.create(base + path))
                .header(header, credential).header("Accept", "text/event-stream").GET().build(),
                HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream body = response.body()) {
            if (response.statusCode() != 200) {
                throw new HttpException(new Reply(response.statusCode(),
                        new String(body.readNBytes(4096), StandardCharsets.UTF_8)));
            }
            connected.run();
            BufferedReader reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8));
            String type = null;
            String id = null;
            StringBuilder data = new StringBuilder();
            String line;
            while (running.getAsBoolean() && (line = reader.readLine()) != null) {
                if (line.isEmpty()) {
                    if (data.length() > 0) {
                        handler.handle(type == null ? "message" : type, id, data.toString());
                    }
                    type = null;
                    id = null;
                    data.setLength(0);
                } else if (line.startsWith("event:")) {
                    type = line.substring(6).trim();
                } else if (line.startsWith("id:")) {
                    id = line.substring(3).trim();
                } else if (line.startsWith("data:")) {
                    data.append(data.length() > 0 ? "\n" : "").append(line.substring(5).trim());
                }
            }
        }
    }

    private HttpRequest.Builder request(String path, Duration timeout) {
        return HttpRequest.newBuilder(URI.create(base + path)).header(header, credential).timeout(timeout);
    }

    private static Reply text(HttpRequest request) throws IOException, InterruptedException {
        HttpResponse<String> response = HTTP.send(request,
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        return new Reply(response.statusCode(), response.body());
    }
}
