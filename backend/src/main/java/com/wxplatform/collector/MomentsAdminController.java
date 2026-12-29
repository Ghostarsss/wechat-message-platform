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

    /** 作者聚合最多翻的页数（每页 30 条），避免缓存很大时无限扫描。 */
    private static final int AUTHOR_MAX_PAGES = 20;

    private final WercClient werc;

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
        return call(() -> werc.momentsPageAuto(finalCursor, finalQuery));
    }

    @PostMapping("/live/detail")
    public JsonNode detail(@RequestBody JsonNode body) {
        String snsId = Inputs.text(body, "snsId", "动态 ID", 64);
        Inputs.check(snsId.chars().allMatch(Character::isDigit), "动态 ID 应为数字");
        return call(() -> werc.momentDetailAuto(snsId));
    }

    /**
     * 作者候选：从朋友圈列表分页聚合（username/昵称/企微标记/条数，
     * 按条数降序）。complete=false 表示达到翻页上限、可能还有更多作者。
     */
    @GetMapping("/authors")
    public Map<String, Object> authors() {
        WercClient.MomentAuthors result = call(() -> werc.momentAuthors(AUTHOR_MAX_PAGES));
        List<Map<String, Object>> authors = result.authors().stream().map(author -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("username", author.username());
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


    /**
     * 朋友圈媒体代理：按动态 anchor（id/rowId/username）+ slot + variant
     * 让采集端载入后流式转发字节。variant=thumbnail|original|live_video；
     * download=1 时以附件形式下载，否则 inline 供 img/video 直接播放。
     * 需要采集端令牌具备 moments:read + media:read。参数只作标识校验，
     * 不拼任何本地路径。
     */
    @GetMapping("/media")
    public ResponseEntity<StreamingResponseBody> media(
            @RequestParam String id,
            @RequestParam String rowId,
            @RequestParam String username,
            @RequestParam int slot,
            @RequestParam(defaultValue = "original") String variant,
            @RequestParam(defaultValue = "0") int download) {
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
                () -> werc.momentMedia(id, rowId, username, slot, variant));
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
