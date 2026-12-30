package com.wxplatform.collector;

import com.wxplatform.common.ApiException;
import com.wxplatform.common.Inputs;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 朋友圈读取（采集端本地缓存）。需要采集端令牌具备 moments:read；
 * view_id 由后台经采集端 /live/prepare 自动获取并缓存，前端不再传入。
 * 本地缓存没有的动态不会向微信服务器拉取。
 */
@RestController
@RequestMapping("/api/admin/moments")
public class MomentsAdminController {

    /**
     * 作者聚合最多翻的页数（采集端每页 30 条）。原 20 页=顺序扫
     * 600 条、每次进朋友圈页都重扫，拖慢首屏；限 5 页=150 条，
     * 覆盖近期作者足够，complete=false 时前端会注明可能不全。
     * 结果再缓存 5 分钟，重复打开不重扫。
     */
    private static final int AUTHOR_MAX_PAGES = 5;
    private static final long AUTHORS_CACHE_MILLIS = 5 * 60 * 1000L;

    private final WercClient werc;
    private volatile WercClient.MomentAuthors authorsCache;
    private volatile long authorsCacheAt;

    public MomentsAdminController(WercClient werc) {
        this.werc = werc;
    }

    @PostMapping("/live")
    public JsonNode page(@RequestBody JsonNode body) {
        String cursor = Inputs.optionalText(body, "cursor", "cursor", 4096);
        JsonNode q = body.path("query");
        WercClient.MomentQuery query = null;
        if (cursor == null && q.isObject()) {
            String id = Inputs.optionalText(q, "id", "动态 ID", 64);
            Inputs.check(id == null || id.chars().allMatch(Character::isDigit), "动态 ID 应为数字");
            query = new WercClient.MomentQuery(
                    Inputs.optionalText(q, "text", "关键词", 512),
                    Inputs.optionalText(q, "author", "作者", 256),
                    q.hasNonNull("from") ? q.get("from").asLong() : null,
                    q.hasNonNull("until") ? q.get("until").asLong() : null,
                    q.hasNonNull("contentType") ? q.get("contentType").asInt() : null,
                    id,
                    Inputs.flag(q, "authorEnterpriseOnly", false));
        }
        final String finalCursor = cursor;
        final WercClient.MomentQuery finalQuery = query;
        JsonNode page = call(() -> werc.momentsPageAuto(finalCursor, finalQuery));
        addNames(page.path("rows"));
        return page;
    }

    @PostMapping("/live/detail")
    public JsonNode detail(@RequestBody JsonNode body) {
        String snsId = Inputs.text(body, "snsId", "动态 ID", 64);
        Inputs.check(snsId.chars().allMatch(Character::isDigit), "动态 ID 应为数字");
        JsonNode moment = call(() -> werc.momentDetailAuto(snsId));
        addNames(List.of(moment));
        return moment;
    }

    private void addNames(Iterable<JsonNode> rows) {
        if (!rows.iterator().hasNext()) return;
        Map<String, String> friends = werc.friendNames();
        Map<String, String> nicknames = new LinkedHashMap<>();
        for (JsonNode row : rows) WercClient.collectNicknames(row, nicknames);
        for (JsonNode row : rows) {
            addName(row.path("anchor"), "", friends, nicknames);
            JsonNode details = row.path("content").path("details");
            for (String kind : List.of("likes", "comments")) {
                for (JsonNode interaction : details.path(kind)) {
                    addName(interaction, "", friends, nicknames);
                    addName(interaction, "reply_", friends, nicknames);
                }
            }
        }
    }

    private static void addName(JsonNode node, String prefix, Map<String, String> friends,
                                Map<String, String> nicknames) {
        String user = node.path(prefix + "username").asString("");
        String name = friends.getOrDefault(user, nicknames.get(user));
        if (name != null && node instanceof ObjectNode object) {
            object.put(prefix + "display_name", name);
        }
    }

    /**
     * 作者候选：从朋友圈列表分页聚合（username/昵称/企微标记/条数，
     * 按条数降序）。complete=false 表示达到翻页上限、可能还有更多作者。
     */
    @GetMapping("/authors")
    public Map<String, Object> authors() {
        WercClient.MomentAuthors result = cachedAuthors();
        Map<String, String> friends = werc.friendNames();
        List<Map<String, Object>> authors = result.authors().stream().map(author -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("username", author.username());
            row.put("display_name", friends.getOrDefault(author.username(), author.nickname()));
            row.put("nickname", author.nickname());
            row.put("enterprise", author.enterprise());
            row.put("count", author.count());
            return row;
        }).toList();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("authors", authors);
        body.put("scanned", result.scanned());
        body.put("complete", result.complete());
        return body;
    }

    private WercClient.MomentAuthors cachedAuthors() {
        WercClient.MomentAuthors cached = authorsCache;
        if (cached != null && System.currentTimeMillis() - authorsCacheAt < AUTHORS_CACHE_MILLIS) {
            return cached;
        }
        WercClient.MomentAuthors result = call(() -> werc.momentAuthors(AUTHOR_MAX_PAGES));
        authorsCache = result;
        authorsCacheAt = System.currentTimeMillis();
        return result;
    }


    /**
     * Range 切分时全量缓冲的上限。采集端单媒体上限 16MiB
     * （MAX_VIDEO_BYTES），这里留一倍余量，超限直接 502 而不是 OOM。
     */
    private static final long MAX_RANGE_BUFFER_BYTES = 32L * 1024 * 1024;

    /**
     * 朋友圈媒体代理：按动态 anchor（id/rowId/username）+ slot + variant
     * 让采集端载入后转发字节。variant=thumbnail|original|live_video；
     * download=1 时以附件形式下载，否则 inline 供 img/video 直接播放。
     * 需要采集端令牌具备 moments:read + media:read。参数只作标识校验，
     * 不拼任何本地路径。
     *
     * 视频播放必须支持 Range：浏览器按 Range 探 moov/拖动进度，
     * 采集端 content 接口只给全量，所以带 Range 时后台把全量缓冲
     * （上限 {@link #MAX_RANGE_BUFFER_BYTES}）后切分回 206。
     * 无 Range 时保持流式转发，并声明 Accept-Ranges: bytes。
     */
    @GetMapping("/media")
    public ResponseEntity<StreamingResponseBody> media(
            @RequestParam String id,
            @RequestParam String rowId,
            @RequestParam String username,
            @RequestParam int slot,
            @RequestParam(defaultValue = "original") String variant,
            @RequestParam(defaultValue = "0") int download,
            @org.springframework.web.bind.annotation.RequestHeader(
                    value = HttpHeaders.RANGE, required = false) String range) {
        Inputs.check(id != null && id.length() <= 64 && id.chars().allMatch(Character::isDigit),
                "动态 ID 应为数字");
        Inputs.check(rowId != null && rowId.length() <= 64
                && rowId.chars().allMatch(Character::isDigit), "rowId 应为数字");
        Inputs.check(username != null && !username.isBlank() && username.length() <= 256
                && username.chars().noneMatch(Character::isISOControl), "作者标识无效");
        Inputs.check(slot >= 0 && slot < 256, "媒体序号无效");
        Inputs.check(java.util.Set.of("original", "thumbnail", "live_video").contains(variant),
                "媒体类型无效");
        WercClient.MomentMedia media = call(
                () -> momentMediaWithBusyRetry(id, rowId, username, slot, variant));
        long[] slice = parseRange(range, media.size());
        if (slice != null) {
            return rangedMedia(media, slice, download);
        }
        StreamingResponseBody body = out -> {
            try {
                werc.downloadMomentMedia(media.id(), dl -> {
                    dl.body().toStream().forEach(buffer -> {
                        try {
                            byte[] bytes = new byte[buffer.readableByteCount()];
                            buffer.read(bytes);
                            out.write(bytes);
                        } catch (java.io.IOException io) {
                            throw new IllegalStateException("转发朋友圈媒体失败", io);
                        } finally {
                            DataBufferUtils.release(buffer);
                        }
                    });
                    return null;
                }).block();
            } catch (WercApiException e) {
                throw new java.io.IOException(e.getMessage(), e);
            }
        };
        MediaType type;
        try {
            type = MediaType.parseMediaType(media.mime());
        } catch (IllegalArgumentException e) {
            type = MediaType.APPLICATION_OCTET_STREAM;
        }
        ResponseEntity.BodyBuilder builder = ResponseEntity.ok()
                .contentType(type)
                .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                .header(HttpHeaders.CACHE_CONTROL, "private, max-age=3600")
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition
                        .builder(download == 1 ? "attachment" : "inline")
                        .filename(media.fileName(), java.nio.charset.StandardCharsets.UTF_8)
                        .build().toString());
        if (media.size() > 0) {
            builder.contentLength(media.size());
        }
        return builder.body(body);
    }

    /**
     * 采集端载入媒体是串行的（独占源门 + browse lease 上限 2），
     * 列表一页多张缩略图并发请求时旧版采集端直接回 BUSY。
     * 新版采集端会排队等待；这里再对 BUSY 做有限退避重试，
     * 兼容旧版采集端和排队超时。非 BUSY 错误不重试。
     */
    private WercClient.MomentMedia momentMediaWithBusyRetry(
            String id, String rowId, String username, int slot, String variant) {
        for (int attempt = 0; ; attempt++) {
            try {
                return werc.momentMedia(id, rowId, username, slot, variant);
            } catch (WercApiException e) {
                if (!"BUSY".equals(e.getCode()) || attempt >= 7) {
                    throw e;
                }
                try {
                    Thread.sleep(Math.min(2000L, 750L * (attempt + 1)));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    /**
     * 解析单段 Range（bytes=start-end / start- / -suffix）。
     * 返回 [start, endInclusive]；无 Range、多段或语法不合法时返回
     * null（按 RFC 忽略 Range 回全量 200）。start 越界回 416。
     * size 未知（<=0）时先按未封顶解析，下载后在 rangedMedia 再收口。
     */
    private long[] parseRange(String range, long size) {
        if (range == null || range.isBlank()) {
            return null;
        }
        String value = range.trim();
        if (!value.startsWith("bytes=") || value.contains(",")) {
            return null;
        }
        String spec = value.substring("bytes=".length()).trim();
        int dash = spec.indexOf('-');
        if (dash < 0) {
            return null;
        }
        try {
            String startText = spec.substring(0, dash).trim();
            String endText = spec.substring(dash + 1).trim();
            if (startText.isEmpty() && endText.isEmpty()) {
                return null;
            }
            long start;
            long end;
            if (startText.isEmpty()) {
                long suffix = Long.parseLong(endText);
                if (suffix <= 0) {
                    return null;
                }
                if (size <= 0) {
                    return new long[]{-suffix, -1};
                }
                start = Math.max(0, size - suffix);
                end = size - 1;
            } else {
                start = Long.parseLong(startText);
                end = endText.isEmpty() ? Long.MAX_VALUE : Long.parseLong(endText);
                if (start < 0 || end < start) {
                    return null;
                }
                if (size > 0) {
                    if (start >= size) {
                        throw new ApiException(416, "RANGE_NOT_SATISFIABLE",
                                "请求的媒体范围超出文件大小");
                    }
                    end = Math.min(end, size - 1);
                }
            }
            return new long[]{start, end};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 带 Range：全量缓冲（有上限）后切分回 206。 */
    private ResponseEntity<StreamingResponseBody> rangedMedia(
            WercClient.MomentMedia media, long[] slice, int download) {
        if (media.size() > MAX_RANGE_BUFFER_BYTES) {
            throw new ApiException(502, "MEDIA_TOO_LARGE",
                    "媒体过大，无法分段播放，请下载后查看");
        }
        byte[] all = call(() -> werc.downloadMomentMedia(media.id(), dl -> {
            java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
            dl.body().toStream().forEach(chunk -> {
                try {
                    byte[] bytes = new byte[chunk.readableByteCount()];
                    chunk.read(bytes);
                    if (buffer.size() + bytes.length > MAX_RANGE_BUFFER_BYTES) {
                        throw new IllegalStateException("朋友圈媒体超过分段缓冲上限");
                    }
                    buffer.write(bytes);
                } catch (java.io.IOException io) {
                    throw new IllegalStateException("读取朋友圈媒体失败", io);
                } finally {
                    DataBufferUtils.release(chunk);
                }
            });
            return buffer.toByteArray();
        }).block());
        if (all == null || all.length == 0) {
            throw new ApiException(502, "COLLECTOR_EMPTY", "采集端没有返回朋友圈媒体");
        }
        long size = all.length;
        long start = slice[0];
        long end = slice[1];
        if (start < 0) { // suffix 形式且 manifest 未给 size
            start = Math.max(0, size + start);
            end = size - 1;
        }
        if (start >= size) {
            throw new ApiException(416, "RANGE_NOT_SATISFIABLE",
                    "请求的媒体范围超出文件大小");
        }
        end = Math.min(end, size - 1);
        final int from = (int) start;
        final int length = (int) (end - start + 1);
        MediaType type;
        try {
            type = MediaType.parseMediaType(media.mime());
        } catch (IllegalArgumentException e) {
            type = MediaType.APPLICATION_OCTET_STREAM;
        }
        StreamingResponseBody body = out -> out.write(all, from, length);
        return ResponseEntity.status(206)
                .contentType(type)
                .contentLength(length)
                .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                .header(HttpHeaders.CONTENT_RANGE,
                        "bytes " + start + "-" + end + "/" + size)
                .header(HttpHeaders.CACHE_CONTROL, "private, max-age=3600")
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition
                        .builder(download == 1 ? "attachment" : "inline")
                        .filename(media.fileName(),
                                java.nio.charset.StandardCharsets.UTF_8)
                        .build().toString())
                .body(body);
    }

    private <T> T call(java.util.function.Supplier<T> action) {
        try {
            T result = action.get();
            if (result == null) {
                throw new ApiException(502, "COLLECTOR_EMPTY", "采集端没有返回朋友圈数据");
            }
            return result;
        } catch (WercApiException e) {
            String code = e.getCode() == null ? "COLLECTOR_ERROR" : e.getCode();
            throw new ApiException(e.getStatus() >= 400 && e.getStatus() < 600 ? e.getStatus() : 502,
                    code, e.getMessage());
        }
    }
}
