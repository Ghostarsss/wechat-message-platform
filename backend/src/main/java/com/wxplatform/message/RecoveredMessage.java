package com.wxplatform.message;

import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.Set;

/**
 * 采集端自动补读的一行（GET /api/v1/messages/recovered 的 rows[]）。
 *
 * <pre>
 * {id, content_digest, username, author{id,source}, mentions{member_ids,all,source},
 *  file?{name,size_bytes,extension},
 *  message{local_id, server_id, timestamp, message_type, text, sender_username,
 *          content_status, at_user_list?}}
 * </pre>
 *
 * id 按账号+来源文件+会话+local_id 生成、跨重连稳定；同一消息可能被重复返回，
 * 靠 id 与 content_digest 合并。message 不含 metadata（采集端已清掉原始 XML），
 * 附件只有 file 元数据、没有本体。timestamp 为 Unix 秒。
 *
 * @param nativeKey 用于与实时/导入消息合并的统一编号，没有可靠编号时为 null
 * @param original  false 表示在本机被修改、新增或删除过，不能作为原始依据
 */
public record RecoveredMessage(
        String recoveredId,
        String contentDigest,
        String conversationId,
        String senderId,
        String senderSource,
        int messageType,
        Integer appSubtype,
        String contentText,
        String nativeMessageId,
        String nativeKey,
        MessageTime occurred,
        String contentStatus,
        boolean original,
        ParsedMessage.AttachmentHint attachment,
        String rawJson) {

    private static final Set<String> CHANGED = Set.of("edited_local", "added_local", "deleted_local");
    private static final long EARLIEST = 1_262_304_000L; // 2010-01-01，早于微信发布

    /** 格式不正确时抛出 IllegalArgumentException，说明中不含聊天正文。 */
    public static RecoveredMessage parse(JsonNode row) {
        JsonNode message = row.path("message");
        if (!row.isObject() || !message.isObject()) {
            throw new IllegalArgumentException("不是补读消息格式");
        }
        String recoveredId = text(row, "id");
        String digest = text(row, "content_digest");
        String conversation = text(row, "username");
        if (recoveredId == null || recoveredId.length() > 128
                || digest == null || digest.length() > 128) {
            throw new IllegalArgumentException("缺少补读行 id 或 content_digest");
        }
        if (conversation == null || conversation.length() > 191) {
            throw new IllegalArgumentException("缺少会话 ID");
        }
        long seconds = number(message.path("timestamp"), "时间");
        if (seconds < EARLIEST || seconds > Instant.now().getEpochSecond() + 86_400) {
            throw new IllegalArgumentException("时间不在合理范围，应为 Unix 秒");
        }
        // 与历史导入一致：新版微信把子类型放在 message_type 的高 32 位。
        long rawType = number(message.path("message_type"), "消息类型");
        int type = (int) (rawType & 0xffffffffL);
        long subtype = rawType >>> 32;
        String nativeId = text(message, "server_id");
        if (nativeId != null && nativeId.length() > 64) {
            throw new IllegalArgumentException("消息编号过长");
        }
        JsonNode author = row.path("author");
        String sender = text(author, "id");
        String senderSource = text(author, "source");
        if (sender == null) {
            // author 缺失时退回消息自带的 sender_username，它同样来自本机消息库。
            sender = text(message, "sender_username");
            senderSource = sender == null ? null : "wechat_message_database";
        }
        if (sender != null && sender.length() > 191) {
            throw new IllegalArgumentException("发言人过长");
        }
        String status = text(message, "content_status");
        String body = text(message, "text");
        JsonNode file = row.path("file");
        String fileName = text(file, "name");
        // 与实时解析一致：正文优先，文件消息用文件名占位，避免时间线出现空行。
        String content = body != null ? body : fileName;
        return new RecoveredMessage(recoveredId, digest, conversation, sender, senderSource,
                type, subtype > 0 && subtype <= Integer.MAX_VALUE ? (int) subtype : null,
                content == null ? null : content.substring(0, Math.min(content.length(), 16_000)),
                nativeId, NativeId.key(nativeId),
                MessageTime.at(Instant.ofEpochSecond(seconds), "ORIGINAL"),
                status == null ? null : status.substring(0, Math.min(32, status.length())),
                status == null || !CHANGED.contains(status),
                attachmentHint(type, file, fileName), row.toString());
    }

    /** 只有元数据：种类与实时消息一致，但入库后不进下载队列（没有原生 position 可下载）。 */
    private static ParsedMessage.AttachmentHint attachmentHint(int type, JsonNode file, String name) {
        String extension = text(file, "extension");
        Long size = file.hasNonNull("size_bytes") && file.get("size_bytes").isIntegralNumber()
                ? file.get("size_bytes").asLong() : null;
        return switch (type) {
            case 3 -> new ParsedMessage.AttachmentHint("IMAGE", name, extension, size);
            case 34 -> new ParsedMessage.AttachmentHint("VOICE", name,
                    extension == null ? "wav" : extension, size);
            case 43, 62 -> new ParsedMessage.AttachmentHint("VIDEO", name, extension, size);
            case 49 -> name == null ? null
                    : new ParsedMessage.AttachmentHint("FILE", name, extension, size);
            default -> null;
        };
    }

    private static String text(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field) || !node.get(field).isString()) {
            return null;
        }
        String value = node.get(field).asString();
        return value == null || value.isBlank() ? null : value;
    }

    /** message_type 与 timestamp 在补读行里是数字，容忍写成字符串的旧格式。 */
    private static long number(JsonNode value, String label) {
        String text = value.isIntegralNumber() ? Long.toString(value.asLong()) : value.asString("");
        if (!text.matches("[0-9]{1,18}")) {
            throw new IllegalArgumentException(label + "缺失或格式不正确");
        }
        return Long.parseLong(text);
    }
}
