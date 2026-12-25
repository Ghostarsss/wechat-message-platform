-- 历史导入：批次、逐行来源和统一的原生消息编号。
-- 回退：先在页面撤销所有批次，再删除两张新表和 native_key 列；旧程序不读取它们。
ALTER TABLE wx_message
    ADD COLUMN native_key VARCHAR(20) NULL
        COMMENT '用于跨来源去重的原生消息编号，统一为无符号十进制。0、缺失和异常格式为 NULL，不自动合并',
    ADD KEY idx_native_key (account_id, conversation_id, native_key);

UPDATE wx_message SET native_key = native_message_id
WHERE native_message_id REGEXP '^[1-9][0-9]{0,19}$';
-- 同一个 64 位编号的有符号写法。19 位以内且不越界的才换算。
UPDATE wx_message SET native_key = CAST(18446744073709551616 + CAST(native_message_id AS DECIMAL(20, 0)) AS CHAR)
WHERE native_message_id REGEXP '^-[1-9][0-9]{0,18}$'
  AND (CHAR_LENGTH(native_message_id) < 20 OR native_message_id <= '-9223372036854775808');

CREATE TABLE import_batch (
    id              BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    group_id        BIGINT       NOT NULL COMMENT '导入到哪个群，wx_group.id',
    file_name       VARCHAR(255) NOT NULL COMMENT '上传时的文件名，仅用于显示',
    size_bytes      BIGINT       NOT NULL COMMENT '文件总大小',
    received_bytes  BIGINT       NOT NULL DEFAULT 0 COMMENT '已收到的大小，断点续传使用',
    sha256          CHAR(64)     NULL COMMENT '完整文件的摘要，提交时核对',
    provider        VARCHAR(128) NOT NULL COMMENT '资料提供者',
    range_from_utc  DATETIME     NOT NULL COMMENT '导入范围起点（含），UTC',
    range_until_utc DATETIME     NOT NULL COMMENT '导入范围终点（不含），UTC',
    include_purged  TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '1 允许重新导入管理员清理过的时间段',
    status          VARCHAR(16)  NOT NULL COMMENT 'UPLOADING 上传中，CHECKING 检查中，READY 可提交，COMMITTING 入库中，COMMITTED 已完成，CANCELED 已取消，REVOKING 撤销中，REVOKED 已撤销，FAILED 失败',
    preview_version INT          NOT NULL DEFAULT 0 COMMENT '每次检查加 1，提交时必须一致',
    preview_json    MEDIUMTEXT   NULL COMMENT '检查结果：数量、月份、问题行号，不含聊天正文',
    next_line       BIGINT       NOT NULL DEFAULT 1 COMMENT '下一条要入库的行号，重启后从这里继续',
    created_count   BIGINT       NOT NULL DEFAULT 0 COMMENT '新入库的消息数',
    linked_count    BIGINT       NOT NULL DEFAULT 0 COMMENT '与已有消息相同、只登记来源的条数',
    error_message   VARCHAR(500) NULL COMMENT '失败原因',
    created_by      VARCHAR(128) NOT NULL COMMENT '创建人',
    created_at      DATETIME     NOT NULL COMMENT '创建时间，服务器业务时区',
    updated_at      DATETIME     NOT NULL COMMENT '最近变化时间，服务器业务时区',
    PRIMARY KEY (id),
    KEY idx_status (status, id),
    CONSTRAINT fk_import_group FOREIGN KEY (group_id) REFERENCES wx_group (id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci
  COMMENT = '聊天记录导入批次';

CREATE TABLE import_message (
    batch_id       BIGINT      NOT NULL COMMENT 'import_batch.id',
    line_no        BIGINT      NOT NULL COMMENT '文件中的行号，从 1 开始',
    message_id     BIGINT      NOT NULL COMMENT 'wx_message.id',
    content_status VARCHAR(32) NULL COMMENT '导出文件标注的内容状态，如 text、edited_local、added_local',
    PRIMARY KEY (batch_id, line_no),
    KEY idx_message (message_id),
    CONSTRAINT fk_import_message_batch FOREIGN KEY (batch_id) REFERENCES import_batch (id) ON DELETE CASCADE,
    CONSTRAINT fk_import_message_message FOREIGN KEY (message_id) REFERENCES wx_message (id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci
  COMMENT = '每条消息由哪些导入批次提供';
