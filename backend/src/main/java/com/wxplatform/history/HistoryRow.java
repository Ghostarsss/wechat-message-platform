package com.wxplatform.history;

import com.wxplatform.message.MessageTime;
import com.wxplatform.message.NativeId;
import tools.jackson.databind.JsonNode;

import java.time.DateTimeException;
import java.time.Instant;
import java.util.Set;

/**
 * WeRC 导出的一行聊天记录。时间单位固定为 Unix 秒。
 *
 * @param nativeKey 用于去重的编号，没有可靠编号时为 null
 * @param original  false 表示在本机被修改、新增或删除过，不能作为原始依据
 */
record HistoryRow(String conversation, String senderId, int type, Integer subtype, String text,
                  String nativeId, String nativeKey, MessageTime time, String contentStatus, boolean original) {

    private static final Set<String> CHANGED = Set.of("edited_local", "added_local", "deleted_local");
    private static final long EARLIEST = 1_262_304_000L; // 2010-01-01，早于微信发布

    /** 格式不正确时抛出 IllegalArgumentException，说明中不含聊天正文。 */
    static HistoryRow parse(JsonNode row) {
        JsonNode message = row.path("message");
        if (!row.isObject() || !message.isObject()) {
            throw new IllegalArgumentException("不是 WeRC 导出的消息格式");
        }
        String conversation = row.path("username").asString("");
        if (conversation.isEmpty()) {
            throw new IllegalArgumentException("缺少会话 ID");
        }
        long seconds = number(message.path("timestamp"), "时间");
        if (seconds < EARLIEST || seconds > Instant.now().getEpochSecond() + 86_400) {
            throw new IllegalArgumentException("时间不在合理范围，应为 Unix 秒");
        }
        // 新版微信把子类型放在高 32 位。
        long rawType = number(message.path("message_type"), "消息类型");
        int type = (int) (rawType & 0xffffffffL);
        long subtype = row.has("app_subtype") && !row.path("app_subtype").isNull()
                ? number(row.path("app_subtype"), "消息子类型") : rawType >>> 32;
        String nativeId = message.path("server_id").asString("");
        String sender = message.path("sender_username").asString("");
        if (sender.length() > 191 || nativeId.length() > 64) {
            throw new IllegalArgumentException("发言人或消息编号过长");
        }
        String status = message.path("content_status").asString("");
        try {
            return new HistoryRow(conversation, sender.isEmpty() ? null : sender, type,
                    subtype > 0 && subtype <= Integer.MAX_VALUE ? (int) subtype : null,
                    message.path("text").asString(""), nativeId.isEmpty() ? null : nativeId, NativeId.key(nativeId),
                    MessageTime.at(Instant.ofEpochSecond(seconds), "ORIGINAL"),
                    status.isEmpty() ? null : status.substring(0, Math.min(32, status.length())),
                    !CHANGED.contains(status));
        } catch (DateTimeException e) {
            throw new IllegalArgumentException("时间无效");
        }
    }

    private static long number(JsonNode value, String label) {
        String text = value.asString("");
        if (!text.matches("[0-9]{1,18}")) {
            throw new IllegalArgumentException(label + "缺失或格式不正确");
        }
        return Long.parseLong(text);
    }
}
