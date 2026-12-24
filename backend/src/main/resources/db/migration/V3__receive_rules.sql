-- 收件规则：来源实例、实时与补读区分、统一 UTC 时间、冲突隔离、候选群。
-- 回退：旧程序可继续读写原有列；若已出现同一账号下多个来源实例，
-- 需先清理非 default 实例的数据，再把唯一键改回 (account_id, position)。

ALTER TABLE wx_message
    ADD COLUMN source_instance VARCHAR(64) NOT NULL DEFAULT 'default'
        COMMENT '来源安装实例。重装桌面端后位置会从头开始，换新实例名可避免与旧位置混淆' AFTER account_id,
    ADD COLUMN event_kind VARCHAR(16) NULL
        COMMENT 'LIVE 实时，CATCH_UP 断线补收，HISTORY 历史导入，REPAIR 修复重处理。升级前的数据为 NULL，不能触发回复',
    ADD COLUMN reply_reason VARCHAR(32) NULL
        COMMENT '首次收到时的回复判定，例如 QUEUED、NOT_MENTIONED、WAITING_AUTHOR、NOT_LIVE',
    ADD COLUMN occurred_at_utc DATETIME NULL COMMENT '发言时间，UTC。排序、筛选和统计统一使用',
    ADD COLUMN time_quality VARCHAR(16) NULL
        COMMENT 'ORIGINAL 原始时间带时区，ASSUMED 按服务器时区推定，INGEST 只有接收时间',
    MODIFY COLUMN position BIGINT NULL COMMENT 'WeRC 消息位置。历史导入没有实时位置，为 NULL',
    DROP INDEX uk_account_position,
    ADD UNIQUE KEY uk_source_position (account_id, source_instance, position),
    ADD KEY idx_conversation_occurred (account_id, conversation_id, occurred_at_utc, id),
    ADD KEY idx_occurred (occurred_at_utc, id),
    ADD KEY idx_native (account_id, conversation_id, native_message_id);

ALTER TABLE wx_attachment
    MODIFY COLUMN position BIGINT NULL COMMENT 'WeRC 消息位置，用于下载。历史导入为 NULL';

ALTER TABLE wx_cursor
    ADD COLUMN source_instance VARCHAR(64) NOT NULL DEFAULT 'default' COMMENT '来源安装实例' AFTER account_id,
    DROP PRIMARY KEY,
    ADD PRIMARY KEY (account_id, source_instance);

ALTER TABLE wx_group
    ADD COLUMN purge_before_utc DATETIME NULL
        COMMENT '该时间（UTC）及以前的消息已清理，不再入库。NULL 时只按 purge_before_position 判断';

CREATE TABLE wx_quarantine (
    id              BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    account_id      VARCHAR(128) NOT NULL COMMENT '采集账号',
    source_instance VARCHAR(64)  NOT NULL COMMENT '来源安装实例',
    position        BIGINT       NOT NULL COMMENT 'WeRC 消息位置',
    conversation_id VARCHAR(191) NULL COMMENT '会话 ID。无法确认时为 NULL',
    reason          VARCHAR(32)  NOT NULL COMMENT 'POSITION_CONFLICT 同位置内容不同，PARSE_FAILED 无法解析，STORE_FAILED 无法入库',
    detail          VARCHAR(500) NULL COMMENT '不含聊天正文的说明',
    event_json      MEDIUMTEXT   NULL COMMENT '原始事件。只有确认属于已登记群时才保存',
    status          VARCHAR(16)  NOT NULL DEFAULT 'OPEN' COMMENT 'OPEN 待处理，DONE 已重新处理，IGNORED 已忽略',
    created_at      DATETIME     NOT NULL COMMENT '隔离时间，服务器业务时区',
    resolved_at     DATETIME     NULL COMMENT '处理时间，服务器业务时区',
    resolved_by     VARCHAR(128) NULL COMMENT '处理人',
    PRIMARY KEY (id),
    UNIQUE KEY uk_source_reason (account_id, source_instance, position, reason),
    KEY idx_status_created (status, created_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci
  COMMENT = '不能安全入库的消息，隔离后不阻塞其他消息';

CREATE TABLE wx_group_candidate (
    account_id      VARCHAR(128) NOT NULL COMMENT '采集账号',
    conversation_id VARCHAR(191) NOT NULL COMMENT '未登记群的 ID，不含名称和正文',
    seen_count      BIGINT       NOT NULL DEFAULT 1 COMMENT '开启“发现新群”期间收到的消息数',
    last_seen_at    DATETIME     NOT NULL COMMENT '最近一次出现，服务器业务时区',
    PRIMARY KEY (account_id, conversation_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci
  COMMENT = '管理员开启“发现新群”后记录的候选群';
