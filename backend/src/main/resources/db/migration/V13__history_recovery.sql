-- 自动加载历史聊天数据（采集端 recovered 补读）：去重身份、断点游标和任务记录。
-- 补读行没有原生 position（批 position 不是消息位置），入库为 HISTORY、position 为 NULL，
-- 只存档检索，不触发回复、提醒或订阅。附件只有元数据，不进下载队列。
-- 回退：旧程序不读取新列和新表，可以保留；彻底回退前先确认没有 recovered_id 数据再删。

ALTER TABLE wx_message
    ADD COLUMN recovered_id VARCHAR(128) NULL
        COMMENT '采集端补读行的稳定 id（账号+来源文件+会话+local_id 的摘要）。同一消息重复返回时靠它合并，NULL 表示非补读来源',
    ADD COLUMN recovered_digest VARCHAR(128) NULL
        COMMENT '补读行 content_digest。id 相同而摘要不同表示本机内容被改过，不覆盖已保存的原文',
    ADD UNIQUE KEY uk_recovered (account_id, recovered_id);

CREATE TABLE history_recovery_state (
    account_id      VARCHAR(128) NOT NULL COMMENT 'WeRC account_id',
    cursor_position BIGINT       NOT NULL DEFAULT 0 COMMENT '已处理完的补读批 position，下次从这里续拉',
    updated_at      DATETIME     NOT NULL COMMENT '最近推进时间，服务器业务时区',
    PRIMARY KEY (account_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci
  COMMENT = '历史补读断点游标（与原生消息游标 wx_cursor 分开，避免批 position 与消息 position 混淆）';

CREATE TABLE history_recovery_job (
    id                    BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    account_id            VARCHAR(128) NOT NULL COMMENT 'WeRC account_id',
    group_id              BIGINT       NULL COMMENT '指定群加载时的 wx_group.id；NULL 表示全部已注册群',
    conversation_id       VARCHAR(191) NULL COMMENT '指定群的会话 ID 快照，群被删除后仍可辨认',
    restart               TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '1 从头重新扫描（靠去重合并），0 从断点续拉',
    status                VARCHAR(16)  NOT NULL COMMENT 'RUNNING 加载中，DONE 已完成，FAILED 失败（断点保留，可重新触发续拉）',
    cursor_before         BIGINT       NOT NULL DEFAULT 0 COMMENT '本次开始时的补读批 position',
    cursor_after          BIGINT       NOT NULL DEFAULT 0 COMMENT '本次已处理到的补读批 position，进度显示用',
    collector_pages       BIGINT       NULL COMMENT '采集端已保存的补读批数（status.pages 快照）',
    collector_rows        BIGINT       NULL COMMENT '采集端已保存的补读行数（status.rows 快照，含私聊和未注册群）',
    pending_sources       BIGINT       NULL COMMENT '采集端仍在补读的来源数（status.pending_sources 快照）',
    observed_through      BIGINT       NULL COMMENT '采集端补读水位 Unix 秒（status.observed_through 快照）',
    historical_complete   TINYINT(1)   NULL COMMENT '采集端 historical_complete，恒为 0：只覆盖本机已保存记录',
    fetched               BIGINT       NOT NULL DEFAULT 0 COMMENT '本次拉取行数',
    inserted              BIGINT       NOT NULL DEFAULT 0 COMMENT '新增入库行数',
    duplicates            BIGINT       NOT NULL DEFAULT 0 COMMENT '与已有消息重复、未重复保存的行数（含已软删除不复活）',
    failed                BIGINT       NOT NULL DEFAULT 0 COMMENT '格式错误或入库失败的行数',
    skipped_unregistered  BIGINT       NOT NULL DEFAULT 0 COMMENT '未注册群行数，不保存',
    skipped_personal      BIGINT       NOT NULL DEFAULT 0 COMMENT '个人聊天行数，默认不采集、不保存',
    skipped_other         BIGINT       NOT NULL DEFAULT 0 COMMENT '指定群之外、已清理区间或超过保留天数的行数',
    error_message         VARCHAR(500) NULL COMMENT '失败原因，不含聊天正文',
    created_by            VARCHAR(128) NOT NULL COMMENT '触发人',
    created_at            DATETIME     NOT NULL COMMENT '创建时间，服务器业务时区',
    updated_at            DATETIME     NOT NULL COMMENT '最近进度更新时间，服务器业务时区',
    finished_at           DATETIME     NULL COMMENT '结束时间，服务器业务时区',
    PRIMARY KEY (id),
    KEY idx_status (status, id),
    CONSTRAINT fk_recovery_group FOREIGN KEY (group_id) REFERENCES wx_group (id) ON DELETE SET NULL
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci
  COMMENT = '自动加载历史聊天数据的任务与统计';
