-- Windows 采集端：独立凭据、心跳、附件领取和语音转写状态。
-- 回退：旧程序不使用这些列和表，可以保留；旧采集端继续使用 APP_INGEST_KEY。
CREATE TABLE collector_instance (
    id              BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    name            VARCHAR(128) NOT NULL COMMENT '管理员填写的名称，例如“办公室云桌面”',
    account_id      VARCHAR(128) NOT NULL COMMENT '绑定的 WeRC 账号，只能提交这个账号的数据',
    source_instance VARCHAR(64)  NOT NULL COMMENT '来源安装实例，与 wx_message.source_instance 对应',
    can_send        TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '1 允许领取已批准的消息并发送',
    enabled         TINYINT(1)   NOT NULL DEFAULT 1 COMMENT '0 停用后凭据立即失效',
    key_hash        CHAR(64)     NULL COMMENT '当前凭据的 SHA-256。未绑定时为 NULL',
    bind_code_hash  CHAR(64)     NULL COMMENT '一次性绑定码的 SHA-256，用过即清除',
    bind_expires_at DATETIME     NULL COMMENT '绑定码过期时间，服务器业务时区',
    last_seen_at    DATETIME     NULL COMMENT '最近一次心跳，服务器业务时区',
    heartbeat_json  TEXT         NULL COMMENT '最近一次心跳内容：版本、连接状态、位置和错误，不含聊天正文',
    created_by      VARCHAR(128) NOT NULL COMMENT '创建人',
    created_at      DATETIME     NOT NULL COMMENT '创建时间，服务器业务时区',
    PRIMARY KEY (id),
    UNIQUE KEY uk_account_instance (account_id, source_instance),
    UNIQUE KEY uk_key_hash (key_hash),
    UNIQUE KEY uk_bind_code (bind_code_hash)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci
  COMMENT = 'Windows 采集端安装实例';

ALTER TABLE wx_attachment
    ADD COLUMN lease_owner VARCHAR(128) NULL COMMENT '正在下载的采集端',
    ADD COLUMN lease_until DATETIME NULL COMMENT '领取有效期，过期后可重新领取',
    ADD COLUMN lease_epoch INT NOT NULL DEFAULT 0 COMMENT '每次领取加 1，过期的结果会被忽略',
    ADD COLUMN transcript_status VARCHAR(16) NULL COMMENT '语音转写：PENDING 等待，DONE 完成，FAILED 多次失败，UNAVAILABLE 桌面端没有识别模型。非语音为 NULL',
    ADD COLUMN transcript_attempts INT NOT NULL DEFAULT 0 COMMENT '已尝试转写的次数',
    ADD COLUMN transcript_error VARCHAR(500) NULL COMMENT '最近一次转写失败的原因',
    ADD KEY idx_transcript (transcript_status, lease_until);

-- 已有文字的语音标为完成；已下载但没有文字的重新排队。
UPDATE wx_attachment a JOIN wx_message m ON m.id = a.message_id
SET a.transcript_status = CASE WHEN m.content_text IS NULL THEN 'PENDING' ELSE 'DONE' END
WHERE a.media_kind = 'VOICE' AND a.status = 'SUCCESS';
