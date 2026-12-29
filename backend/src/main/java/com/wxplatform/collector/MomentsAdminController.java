package com.wxplatform.collector;

import com.wxplatform.common.ApiException;
import com.wxplatform.common.Inputs;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/**
 * 朋友圈读取（采集端本地缓存）。需要采集端令牌具备 moments:read，
 * 且 WeChat-Reception 已打开实时窗口，viewId 由调用方传入；
 * 本地缓存没有的动态不会向微信服务器拉取。
 */
@RestController
@RequestMapping("/api/admin/moments")
public class MomentsAdminController {

    private final WercClient werc;

    public MomentsAdminController(WercClient werc) {
        this.werc = werc;
    }

    @PostMapping("/live")
    public JsonNode page(@RequestBody JsonNode body) {
        String viewId = Inputs.text(body, "viewId", "viewId", 256);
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
        // Capture an effectively-final reference for the lambda.
        WercClient.MomentQuery finalQuery = query;
        return call(() -> werc.momentsPage(viewId, cursor, finalQuery).block());
    }

    @PostMapping("/live/detail")
    public JsonNode detail(@RequestBody JsonNode body) {
        String viewId = Inputs.text(body, "viewId", "viewId", 256);
        String snsId = Inputs.text(body, "snsId", "动态 ID", 64);
        Inputs.check(snsId.chars().allMatch(Character::isDigit), "动态 ID 应为数字");
        return call(() -> werc.momentDetail(viewId, snsId).block());
    }

    private JsonNode call(java.util.function.Supplier<JsonNode> action) {
        try {
            JsonNode result = action.get();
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
