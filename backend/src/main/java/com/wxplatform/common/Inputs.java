package com.wxplatform.common;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Request body validation shared by the admin APIs. */
public final class Inputs {

    private Inputs() {
    }

    public static void check(boolean valid, String message) {
        if (!valid) {
            throw ApiException.badRequest(message);
        }
    }

    /** Required, trimmed text. */
    public static String text(JsonNode body, String field, String label, int max) {
        String value = body.path(field).isTextual() ? body.get(field).asText().trim() : "";
        check(!value.isEmpty(), label + "不能为空");
        check(value.length() <= max, label + "不能超过 " + max + " 个字符");
        return value;
    }

    /** Optional, trimmed text; blank and missing values become null. */
    public static String optionalText(JsonNode body, String field, String label, int max) {
        if (!body.hasNonNull(field) || body.get(field).asText().isBlank()) {
            return null;
        }
        return text(body, field, label, max);
    }

    public static boolean flag(JsonNode body, String field, boolean fallback) {
        if (!body.has(field)) {
            return fallback;
        }
        check(body.get(field).isBoolean(), field + " 应为布尔值");
        return body.get(field).asBoolean();
    }

    public static long id(JsonNode node, String label) {
        check(node.isIntegralNumber() && node.canConvertToLong() && node.asLong() > 0,
                label + "无效");
        return node.asLong();
    }

    public static List<Long> ids(JsonNode node, String label) {
        check(node.isArray(), label + "应为列表");
        Set<Long> result = new LinkedHashSet<>();
        for (JsonNode item : node) {
            result.add(id(item, label));
        }
        return new ArrayList<>(result);
    }

    /** Local date time such as 2026-12-24T18:00, or null when missing. */
    public static LocalDateTime optionalTime(JsonNode body, String field, String label) {
        String value = optionalText(body, field, label, 40);
        if (value == null) {
            return null;
        }
        try {
            return LocalDateTime.parse(value.replace(' ', 'T'));
        } catch (DateTimeParseException e) {
            throw ApiException.badRequest(label + "格式无效");
        }
    }

    /** Missing, null or blank means the archive is kept permanently. */
    public static Integer retentionDays(JsonNode body) {
        JsonNode value = body.path("retentionDays");
        if (value.isMissingNode() || value.isNull() || "".equals(value.textValue())) {
            return null;
        }
        check(value.isInt() && value.intValue() >= 1 && value.intValue() <= 3650,
                "保留天数应为 1 到 3650，留空表示永久保留");
        return value.intValue();
    }

    public static String groupId(String value) {
        check(value.matches("[A-Za-z0-9_.-]+@chatroom"), "需要准确的微信群 ID（以 @chatroom 结尾）");
        return value;
    }

    public static String wechatId(String value) {
        check(value.matches("[A-Za-z0-9_.@-]+") && !value.endsWith("@chatroom"),
                "成员微信 ID 无效");
        return value;
    }

    /** Cut without splitting a surrogate pair. */
    public static String cut(String value, int max) {
        if (value == null || value.length() <= max) {
            return value;
        }
        return value.substring(0, Character.isHighSurrogate(value.charAt(max - 1)) ? max - 1 : max);
    }
}
