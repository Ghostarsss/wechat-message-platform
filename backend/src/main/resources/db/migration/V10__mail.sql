-- 只读收取邮箱。回退：旧程序不使用这些表，可以保留；停用邮箱后不再连接。
CREATE TABLE mail_account (
    id                 BIGINT        NOT NULL AUTO_INCREMENT COMMENT '主键',
    name               VARCHAR(128)  NOT NULL COMMENT '页面显示名称',
    host               VARCHAR(255)  NOT NULL COMMENT 'IMAP 服务器',
    port               INT           NOT NULL COMMENT 'IMAP 端口，通常为 993',
    username           VARCHAR(255)  NOT NULL COMMENT '登录名',
    encrypted_password VARCHAR(2000) NOT NULL COMMENT '加密后的专用密码或授权码，页面和接口不返回',
    folder             VARCHAR(255)  NOT NULL COMMENT '收取的文件夹，例如 INBOX',
    project_id         BIGINT        NULL COMMENT '邮件默认归属的项目，wx_project.id',
    since              DATETIME      NOT NULL COMMENT '首次同步的起始时间，服务器业务时区',
    enabled            TINYINT(1)    NOT NULL DEFAULT 1 COMMENT '0 表示停止收取',
    uid_validity       BIGINT        NULL COMMENT '文件夹标识。变化时 UID 全部失效，需要重新同步',
    last_uid           BIGINT        NOT NULL DEFAULT 0 COMMENT '已处理的最大 UID',
    last_sync_at       DATETIME      NULL COMMENT '最近一次成功同步，服务器业务时区',
    last_error         VARCHAR(500)  NULL COMMENT '最近一次失败原因',
    created_at         DATETIME      NOT NULL COMMENT '创建时间，服务器业务时区',
    PRIMARY KEY (id),
    CONSTRAINT fk_mail_project FOREIGN KEY (project_id) REFERENCES wx_project (id) ON DELETE SET NULL
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '邮箱连接';

CREATE TABLE mail_message (
    id          BIGINT        NOT NULL AUTO_INCREMENT COMMENT '主键',
    account_id  BIGINT        NOT NULL COMMENT 'mail_account.id',
    message_key CHAR(64)      NOT NULL COMMENT '邮件标识的散列，重复同步时用于去重',
    thread_key  CHAR(64)      NOT NULL COMMENT '同一往来的标识，取自引用关系，不按标题合并',
    sender      VARCHAR(500)  NULL COMMENT '发件人',
    recipients  VARCHAR(4000) NULL COMMENT '收件人和抄送',
    subject     VARCHAR(1000) NULL COMMENT '主题',
    sent_at     DATETIME      NOT NULL COMMENT '发送时间，服务器业务时区',
    body        MEDIUMTEXT    NOT NULL COMMENT '本次新写的正文，已转成文字',
    quoted      MEDIUMTEXT    NULL COMMENT '引用的历史邮件，不参与检索',
    attachments TEXT          NULL COMMENT '附件名称列表，JSON。附件本身不下载',
    created_at  DATETIME      NOT NULL COMMENT '入库时间，服务器业务时区',
    PRIMARY KEY (id),
    UNIQUE KEY uk_account_message (account_id, message_key),
    KEY idx_sent (sent_at),
    KEY idx_thread (account_id, thread_key),
    CONSTRAINT fk_mail_account FOREIGN KEY (account_id) REFERENCES mail_account (id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '邮件';
