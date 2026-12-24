package com.wxplatform.message;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import com.wxplatform.common.Db;
import com.wxplatform.message.MessagePersistenceService.SaveResult;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.time.Instant;

/**
 * 直连和跨机采集共用的收件入口。只有单条消息本身有问题时才隔离并继续；
 * 账号不符、数据库不可用等整体故障照常抛出，由调用方停下来重试。
 */
@Service
public class MessageReceiver {

    private final WercMessageParser parser;
    private final MessagePersistenceService persistence;
    private final Db db;

    public MessageReceiver(WercMessageParser parser, MessagePersistenceService persistence, Db db) {
        this.parser = parser;
        this.persistence = persistence;
        this.db = db;
    }

    public SaveResult receive(String rawJson, Long position, String accountId, String instance,
                              Instant receivedAt) {
        return receive(rawJson, position, accountId, instance, receivedAt, false);
    }

    /** @param repair 重新处理隔离的消息，不触发回复 */
    public SaveResult receive(String rawJson, Long position, String accountId, String instance,
                              Instant receivedAt, boolean repair) {
        ParsedMessage parsed;
        try {
            parsed = parser.parse(rawJson, position, accountId);
        } catch (MessageFormatException | JacksonException e) {
            if (position == null || accountId == null) {
                throw e;
            }
            return persistence.quarantine(accountId, instance, position, conversation(rawJson),
                    "PARSE_FAILED", e instanceof MessageFormatException ? e.getMessage()
                            : "消息中有字段类型不正确", rawJson);
        }
        try {
            return persistence.save(parsed, instance,
                    repair ? EventKind.REPAIR : persistence.kindOf(parsed, receivedAt));
        } catch (DuplicateKeyException e) {
            // 并发写入，不是消息本身的问题，由调用方重试。
            throw e;
        } catch (DataIntegrityViolationException e) {
            return persistence.quarantine(parsed.accountId(), instance, parsed.position(),
                    parsed.conversationId(), "STORE_FAILED", "字段超长或格式不符合数据库要求", rawJson);
        }
    }

    private String conversation(String rawJson) {
        JsonNode value = db.parse(rawJson).at("/payload/route/conversation");
        return value.isString() ? value.asString() : null;
    }
}
