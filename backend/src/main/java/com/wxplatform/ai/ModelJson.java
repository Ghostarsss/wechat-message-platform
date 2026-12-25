package com.wxplatform.ai;

import com.wxplatform.common.ApiException;
import com.wxplatform.common.Db;
import tools.jackson.databind.JsonNode;

/** 读取模型返回的 JSON 对象，允许前后有说明文字或代码块标记。 */
public final class ModelJson {

    private ModelJson() {
    }

    public static JsonNode read(Db db, String output) {
        int start = output.indexOf('{');
        int end = output.lastIndexOf('}');
        JsonNode node = start < 0 || end < start ? null : db.parse(output.substring(start, end + 1));
        if (node == null || !node.isObject() || node.isEmpty()) {
            throw new ApiException(502, "AI_FAILED", "模型返回的格式不正确，请重试");
        }
        return node;
    }
}
