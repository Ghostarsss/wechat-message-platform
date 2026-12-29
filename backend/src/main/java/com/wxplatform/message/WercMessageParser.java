package com.wxplatform.message;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

/**
 * Parses one WeRC native message row into a {@link ParsedMessage}.
 * Unknown message types are preserved as-is (raw JSON + type number);
 * parsing never fails just because a type is not understood.
 *
 * Native types (WeRC docs / domain observed types):
 * 1 text, 3 image, 34 voice, 37 friend request, 42 contact card,
 * 43 video, 47 emoticon, 48 location, 49 app card (app_subtype: 5 link,
 * 6 file, 57 quote, ...), 50 call, 62 short video, 10000/10002 system.
 */
@Component
public class WercMessageParser {

    private final ObjectMapper objectMapper;

    public WercMessageParser(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * @param rawJson      the SSE data / polling row JSON, stored verbatim
     * @param ssePosition  SSE event id when available; the row's own
     *                     {@code position} field wins when both exist and agree,
     *                     a disagreement is rejected to avoid cursor corruption
     * @param expectedAccountId account the stream was opened for (may be null
     *                     for collector pushes, where the row is authoritative)
     */
    public ParsedMessage parse(String rawJson, Long ssePosition, String expectedAccountId) {
        JsonNode root;
        try {
            root = objectMapper.readTree(rawJson);
        } catch (JacksonException e) {
            throw new MessageFormatException("WeRC message is not valid JSON");
        }
        if (root == null || !root.isObject()) {
            throw new MessageFormatException("WeRC message JSON must be an object");
        }

        JsonNode payload = root.path("payload");
        String accountId = text(payload, "account_id");
        if (accountId == null || accountId.isBlank()) {
            accountId = expectedAccountId;
        }
        if (accountId == null || accountId.isBlank()) {
            throw new IllegalArgumentException("WeRC message has no account_id");
        }
        if (expectedAccountId != null && !expectedAccountId.isBlank()
                && !expectedAccountId.equals(accountId)) {
            throw new IllegalArgumentException(
                    "WeRC message account_id does not match the configured account");
        }

        Long rowPosition = root.hasNonNull("position") ? root.get("position").asLong() : null;
        if (rowPosition != null && ssePosition != null && !rowPosition.equals(ssePosition)) {
            throw new IllegalArgumentException(
                    "SSE id and row position disagree; refusing to guess the cursor");
        }
        Long position = rowPosition != null ? rowPosition : ssePosition;
        if (position == null || position < 1) {
            throw new IllegalArgumentException("WeRC message has no valid position");
        }

        JsonNode message = payload.path("message");
        int messageType = root.hasNonNull("message_type")
                ? root.get("message_type").asInt()
                : message.path("message_type").asInt(1);
        Integer appSubtype = root.hasNonNull("app_subtype")
                ? root.get("app_subtype").asInt() : null;

        String conversationId = text(payload.path("route"), "conversation");
        if (conversationId == null) {
            conversationId = text(payload, "target_id");
        }
        JsonNode author = root.path("author");
        String senderId = text(author, "id");
        String senderSource = text(author, "source");

        String contentText = extractContentText(root, message, messageType);
        MessageTime occurred = MessageTime.of(text(payload, "observed_at"));
        // File messages are observed mid-sync before name/descriptor exist;
        // the collector suppresses these, and this is the backend guard so
        // an empty "file or app message" row never lands in the timeline.
        boolean emptyAppObservation = messageType == 49
                && (appSubtype == null || appSubtype == 6)
                && text(root.path("file"), "name") == null
                && firstNonBlank(text(root.path("card"), "text"),
                        text(root.path("card"), "title")) == null;
        String processingStatus = emptyAppObservation ? "EMPTY_APP_OBSERVATION" : "STORED";
        ParsedMessage.AttachmentHint attachment = attachmentHint(root, messageType, appSubtype);

        return new ParsedMessage(
                accountId,
                position,
                text(message, "native_message_id"),
                conversationId,
                senderId,
                senderSource,
                messageType,
                appSubtype,
                contentText,
                rawJson,
                MessageTime.toLocal(occurred.utc()),
                occurred,
                processingStatus,
                attachment);
    }

    private String extractContentText(JsonNode root, JsonNode message, int messageType) {
        if (messageType == 1) {
            String text = text(message, "text");
            if (text != null && !text.isEmpty()) {
                return text;
            }
        }
        String reply = text(root.path("quote"), "reply_text");
        if (reply != null && !reply.isEmpty()) {
            return reply;
        }
        JsonNode card = root.path("card");
        String cardText = firstNonBlank(text(card, "text"), text(card, "title"));
        if (cardText != null) {
            return cardText;
        }
        String fileName = text(root.path("file"), "name");
        if (fileName != null) {
            return fileName;
        }
        String text = text(message, "text");
        return (text == null || text.isEmpty()) ? null : text;
    }

    private ParsedMessage.AttachmentHint attachmentHint(JsonNode root, int messageType,
                                                        Integer appSubtype) {
        JsonNode file = root.path("file");
        String name = text(file, "name");
        String extension = text(file, "extension");
        Long size = file.hasNonNull("size_bytes") ? file.get("size_bytes").asLong() : null;
        switch (messageType) {
            case 3:
                return new ParsedMessage.AttachmentHint("IMAGE", name, extension, size);
            case 34:
                return new ParsedMessage.AttachmentHint("VOICE",
                        firstNonBlank(name, "voice-" + root.path("position").asString("unknown") + ".wav"),
                        firstNonBlank(extension, "wav"), size);
            case 43:
            case 62:
                return new ParsedMessage.AttachmentHint("VIDEO", name, extension, size);
            case 49:
                // App card subtype 6 is a file attachment; WeRC also exposes
                // structured file metadata when it can extract it.
                if (name != null) {
                    return new ParsedMessage.AttachmentHint("FILE", name, extension, size);
                }
                return null;
            default:
                // Voice (34) is intentionally not downloaded in phase 1.
                // Emoticon (47) and everything else keep raw JSON only.
                return null;
        }
    }

    private static String text(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) {
            return null;
        }
        String value = node.get(field).asString();
        return value == null || value.isBlank() ? null : value;
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a;
        }
        return (b == null || b.isBlank()) ? null : b;
    }
}
