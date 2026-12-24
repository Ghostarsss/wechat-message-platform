-- 固定模板的自动提醒。回退：旧程序不使用这些表，可以保留。
CREATE TABLE subscription (
    id               BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    template         VARCHAR(32)  NOT NULL COMMENT 'DOCUMENT_CHANGE 群文件有新版本时比较，KEYWORD_ALERT 群消息出现关键词时提醒',
    group_id         BIGINT       NOT NULL COMMENT 'wx_group.id',
    params_json      TEXT         NOT NULL COMMENT '模板参数。DOCUMENT_CHANGE：keyColumn、draft；KEYWORD_ALERT：keywords',
    max_runs_per_day INT          NOT NULL COMMENT '每天最多处理多少次，超过后只记录',
    enabled          TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '1 启用',
    enabled_at       DATETIME     NULL COMMENT '启用时间，服务器业务时区。之前的内容不处理',
    created_by       VARCHAR(128) NOT NULL COMMENT '创建人',
    created_at       DATETIME     NOT NULL COMMENT '创建时间，服务器业务时区',
    PRIMARY KEY (id),
    CONSTRAINT fk_subscription_group FOREIGN KEY (group_id) REFERENCES wx_group (id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '自动提醒';

CREATE TABLE subscription_run (
    id              BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    subscription_id BIGINT       NOT NULL COMMENT 'subscription.id',
    message_id      BIGINT       NOT NULL COMMENT '触发的消息，wx_message.id。同一条消息对同一个提醒只处理一次',
    status          VARCHAR(16)  NOT NULL COMMENT 'DONE 已处理，FAILED 失败，SKIPPED 超过当天次数',
    output          TEXT         NULL COMMENT '结果，只在后台显示',
    outbox_id       BIGINT       NULL COMMENT '生成的待审核回复，wx_outbox.id',
    seen            TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '1 管理员已查看',
    created_at      DATETIME     NOT NULL COMMENT '处理时间，服务器业务时区',
    PRIMARY KEY (id),
    UNIQUE KEY uk_trigger (subscription_id, message_id),
    KEY idx_created (created_at),
    CONSTRAINT fk_run_subscription FOREIGN KEY (subscription_id) REFERENCES subscription (id) ON DELETE CASCADE,
    CONSTRAINT fk_run_message FOREIGN KEY (message_id) REFERENCES wx_message (id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '自动提醒的处理记录';
