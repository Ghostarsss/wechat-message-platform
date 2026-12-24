package com.wxplatform.agent;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 向后台领取附件任务，从本机 WeRC 读取后上传。任务和重试次数都保存在后台。 */
final class MediaWorker {

    private static final Pattern UTF8_NAME = Pattern.compile("filename\\*=UTF-8''([^;]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern PLAIN_NAME = Pattern.compile("filename=\"?([^\";]+)", Pattern.CASE_INSENSITIVE);

    /** 重试没有意义的失败。 */
    private static final class PermanentException extends IOException {
        PermanentException(String message) {
            super(message);
        }
    }

    private final Collector collector;
    private final boolean voice;

    MediaWorker(Collector collector, boolean voice) {
        this.collector = collector;
        this.voice = voice;
    }

    void run() {
        while (collector.running()) {
            long wait = 3;
            try {
                if (collector.scope() != null && next()) {
                    wait = 0;
                }
            } catch (Exception e) {
                collector.status.mediaError = e.getMessage();
                Main.log("附件任务出错：" + e.getMessage());
                wait = 30;
            }
            Collector.sleep(wait * 1000);
        }
    }

    boolean next() throws Exception {
        Api.Reply claim = collector.server.post("/api/ingest/media/claim",
                collector.body().put("voice", voice).toString());
        if (claim.status() == 204) {
            return false;
        }
        if (!claim.ok()) {
            throw new Api.HttpException(claim);
        }
        JsonNode job = claim.json();
        long id = job.path("id").asLong();
        long position = job.path("position").asLong();
        ObjectNode result = collector.body().put("lease_epoch", job.path("lease_epoch").asLong());
        try {
            if (job.path("action").asString("").equals("TRANSCRIBE")) {
                result.put("transcript", transcribe(position));
            } else {
                transfer(id, job.path("lease_epoch").asLong(), position, job.path("media_kind").asString());
                collector.status.files.incrementAndGet();
                collector.status.mediaError = null;
                return true;
            }
        } catch (IOException e) {
            boolean permanent = e instanceof PermanentException;
            result.put("error", String.valueOf(e.getMessage())).put("permanent", permanent);
            collector.status.mediaError = "位置 " + position + "：" + e.getMessage();
            Main.log("附件失败，位置 " + position + "：" + e.getMessage());
        }
        Api.Reply reply = collector.server.post("/api/ingest/media/" + id + "/result", result.toString());
        if (!reply.ok()) {
            throw new Api.HttpException(reply);
        }
        return true;
    }

    private void transfer(long id, long epoch, long position, String kind) throws IOException, InterruptedException {
        boolean isVoice = kind.equals("VOICE");
        String path = "/api/v1/messages/native/" + position + "/" + kind.toLowerCase() + "?" + collector.account();
        if (!isVoice) {
            check(waitWhileBusy(() -> collector.werc.post(path, "", Duration.ofMinutes(5))), false);
        }
        Path temp = Files.createTempFile("wx-media-", ".tmp");
        try {
            HttpResponse<InputStream> response = collector.werc.download(path);
            try (InputStream in = response.body()) {
                if (response.statusCode() != 200) {
                    check(new Api.Reply(response.statusCode(),
                            new String(in.readNBytes(4096), StandardCharsets.UTF_8)), isVoice);
                }
                copy(in, temp, collector.scope().maxUpload());
            }
            String name = fileName(response.headers().firstValue("Content-Disposition").orElse(""), position, kind);
            Api.Reply reply = upload(id, epoch, name,
                    response.headers().firstValue("Content-Type").orElse("application/octet-stream"), temp);
            if (reply.status() == 413) {
                throw new PermanentException("文件超过后台允许的大小");
            }
            if (!reply.ok()) {
                throw new Api.HttpException(reply);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private interface Call {
        Api.Reply run() throws IOException, InterruptedException;
    }

    /** WeRC 同时只处理一个媒体下载，忙时返回 429。 */
    private Api.Reply waitWhileBusy(Call call) throws IOException, InterruptedException {
        Api.Reply reply = call.run();
        for (int i = 0; i < 12 && reply.status() == 429 && collector.running(); i++) {
            Collector.sleep(10_000);
            reply = call.run();
        }
        return reply;
    }

    private static void check(Api.Reply reply, boolean notFoundIsTemporary) throws IOException {
        if (reply.ok()) {
            return;
        }
        if (reply.status() == 422 || reply.status() == 404 && !notFoundIsTemporary) {
            throw new PermanentException("桌面端无法提供这个文件：" + reply.problem());
        }
        throw new Api.HttpException(reply);
    }

    private static void copy(InputStream in, Path target, long max) throws IOException {
        long total = 0;
        byte[] buffer = new byte[64 * 1024];
        try (OutputStream out = Files.newOutputStream(target)) {
            for (int n; (n = in.read(buffer)) > 0; ) {
                total += n;
                if (max > 0 && total > max) {
                    throw new PermanentException("文件超过后台允许的 " + max / 1024 / 1024 + " MB");
                }
                out.write(buffer, 0, n);
            }
        }
        if (total == 0) {
            throw new IOException("桌面端返回了空文件");
        }
    }

    private Api.Reply upload(long id, long epoch, String name, String type, Path file)
            throws IOException, InterruptedException {
        String boundary = "collector-" + UUID.randomUUID();
        String head = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\""
                + name + "\"\r\nContent-Type: " + type.replaceAll("[\r\n]", "") + "\r\n\r\n";
        return collector.server.upload("/api/ingest/media/" + id + "/content?" + collector.account()
                        + "&lease_epoch=" + epoch, "multipart/form-data; boundary=" + boundary,
                HttpRequest.BodyPublishers.concat(HttpRequest.BodyPublishers.ofString(head),
                        HttpRequest.BodyPublishers.ofFile(file),
                        HttpRequest.BodyPublishers.ofString("\r\n--" + boundary + "--\r\n")));
    }

    static String fileName(String disposition, long position, String kind) {
        Matcher utf8 = UTF8_NAME.matcher(disposition);
        Matcher plain = PLAIN_NAME.matcher(disposition);
        String name = "";
        if (utf8.find()) {
            name = URLDecoder.decode(utf8.group(1).trim().replace("+", "%2B"), StandardCharsets.UTF_8);
        } else if (plain.find()) {
            name = plain.group(1);
        }
        name = name.replaceAll("[\\p{Cntrl}\"\\\\/]", "_").trim();
        return !name.isEmpty() ? name : position + "-" + kind.toLowerCase() + switch (kind) {
            case "IMAGE" -> ".png";
            case "VIDEO" -> ".mp4";
            case "VOICE" -> ".wav";
            default -> ".bin";
        };
    }

    /** 在本机用 WeRC 离线识别，音频不会发给第三方。 */
    private String transcribe(long position) throws IOException, InterruptedException {
        Api.Reply asr = collector.werc.get("/api/v1/audio/asr-status");
        if (!asr.ok()) {
            throw new Api.HttpException(asr);
        }
        String model = asr.json().path("models").path(0).asString("");
        if (!asr.json().path("available").asBoolean(false) || model.isEmpty()) {
            throw new PermanentException("WeRC 没有可用的离线语音识别模型");
        }
        ObjectNode body = collector.body().put("model", model).put("language", "zh")
                .put("request_id", UUID.randomUUID().toString());
        body.putObject("source").put("kind", "received").put("position", position);
        Api.Reply reply = waitWhileBusy(() -> collector.werc.post("/api/v1/audio/transcribe", body.toString(),
                Duration.ofMinutes(11)));
        if (!reply.ok()) {
            throw new Api.HttpException(reply);
        }
        return reply.json().path("text").asString("");
    }
}
