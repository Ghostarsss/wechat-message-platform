-- WeRC -> Spring Boot WeChat message collection platform (phase 1)
-- MySQL 8.0+, utf8mb4.
-- Usage:  mysql -uroot -p < sql/schema.sql
-- The script is idempotent (CREATE ... IF NOT EXISTS).

CREATE DATABASE IF NOT EXISTS wechat_platform
    DEFAULT CHARACTER SET utf8mb4
    DEFAULT COLLATE utf8mb4_unicode_ci;

USE wechat_platform;

-- ---------------------------------------------------------------------------
-- One row per collected native message.
-- (account_id, position) is the WeRC product-message identity: position is the
-- SSE event id of /api/v1/messages/native/stream, NOT the platform event_id
-- of /api/v1/events/stream. The unique key is the last line of defence
-- against duplicate delivery.
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS wx_message (
    id                BIGINT       NOT NULL AUTO_INCREMENT COMMENT 'surrogate PK',
    account_id        VARCHAR(128) NOT NULL COMMENT 'WeRC account_id',
    position          BIGINT       NOT NULL COMMENT 'WeRC native message position (SSE id)',
    native_message_id VARCHAR(64)  NULL COMMENT 'payload.message.native_message_id (string, keep precision)',
    conversation_id   VARCHAR(191) NULL COMMENT 'payload.route.conversation, e.g. xxx@chatroom',
    sender_id         VARCHAR(191) NULL COMMENT 'author.id (real sender), NULL when WeRC cannot verify yet',
    sender_source     VARCHAR(64)  NULL COMMENT 'author.source',
    message_type      INT          NOT NULL COMMENT 'WeChat native type: 1 text,3 image,34 voice,43 video,47 emoticon,49 app,62 short video',
    app_subtype       INT          NULL COMMENT 'app card subtype for type 49, e.g. 6 file, 57 quote',
    content_text      TEXT         NULL COMMENT 'parsed readable text (text body / quote reply / card title / file name)',
    raw_json          JSON         NOT NULL COMMENT 'complete original WeRC message row, never truncated',
    message_time      DATETIME     NULL COMMENT 'payload.observed_at parsed to local time',
    processing_status VARCHAR(32)  NOT NULL DEFAULT 'STORED' COMMENT 'STORED / UNSUPPORTED_PENDING (voice)',
    created_at        DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT 'ingest time',
    PRIMARY KEY (id),
    UNIQUE KEY uk_account_position (account_id, position),
    KEY idx_conversation_time (conversation_id, message_time),
    KEY idx_sender_time (sender_id, message_time),
    KEY idx_type_time (message_type, message_time),
    KEY idx_message_time (message_time)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci
  COMMENT = 'collected WeChat native messages';

-- ---------------------------------------------------------------------------
-- Per-account consumption cursor. Updated in the SAME transaction as the
-- message insert, so a crash can never advance the cursor past a message
-- that was not persisted. Redelivery is deduplicated by the unique key above.
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS wx_cursor (
    account_id    VARCHAR(128) NOT NULL COMMENT 'WeRC account_id',
    last_position BIGINT       NOT NULL DEFAULT 0 COMMENT 'last successfully persisted position',
    updated_at    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (account_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci
  COMMENT = 'per-account WeRC consumption cursor';

-- ---------------------------------------------------------------------------
-- Attachment metadata. The body lives on local disk (storage_path is relative
-- to app.storage-dir); MySQL only keeps metadata. A failed download never
-- deletes the message row: status stays FAILED/PENDING and is retried.
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS wx_attachment (
    id             BIGINT       NOT NULL AUTO_INCREMENT,
    message_id     BIGINT       NOT NULL COMMENT 'wx_message.id',
    account_id     VARCHAR(128) NOT NULL,
    position       BIGINT       NOT NULL COMMENT 'WeRC position, used to call the media endpoints',
    media_kind     VARCHAR(16)  NOT NULL COMMENT 'IMAGE / VOICE / FILE / VIDEO',
    original_name  VARCHAR(512) NULL COMMENT 'original file name from WeRC file metadata / Content-Disposition',
    extension      VARCHAR(32)  NULL,
    size_bytes     BIGINT       NULL COMMENT 'actual stored size; declared size before download',
    content_type   VARCHAR(128) NULL,
    storage_path   VARCHAR(1024) NULL COMMENT 'relative path under app.storage-dir, NULL until downloaded',
    sha256         CHAR(64)     NULL COMMENT 'hex sha256 of the stored body',
    status         VARCHAR(32)  NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING / SUCCESS / FAILED / UNSUPPORTED',
    retry_count    INT          NOT NULL DEFAULT 0,
    next_retry_at  DATETIME     NULL,
    last_error     VARCHAR(1024) NULL,
    created_at     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_message_kind (message_id, media_kind),
    KEY idx_status_retry (status, next_retry_at),
    KEY idx_account_position (account_id, position),
    CONSTRAINT fk_attachment_message FOREIGN KEY (message_id) REFERENCES wx_message (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci
  COMMENT = 'attachment metadata (bodies on local disk)';

-- ---------------------------------------------------------------------------
-- Registered groups. Conversations that are not registered are still
-- collected; registering a group adds its name, projects and policies.
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS wx_group (
    id                    BIGINT       NOT NULL AUTO_INCREMENT,
    account_id            VARCHAR(128) NOT NULL COMMENT 'WeRC account_id',
    conversation_id       VARCHAR(191) NOT NULL COMMENT 'exact group id, xxx@chatroom',
    display_name          VARCHAR(255) NOT NULL,
    collection_enabled    TINYINT(1)   NOT NULL DEFAULT 1 COMMENT '0 = do not store new messages, reply or send',
    retention_days        INT          NULL COMMENT 'delete messages older than this, NULL = keep forever',
    purge_before_position BIGINT       NOT NULL DEFAULT 0 COMMENT 'messages at or before this position were purged and are not stored again',
    created_at            DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_account_conversation (account_id, conversation_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci
  COMMENT = 'registered WeChat groups';

CREATE TABLE IF NOT EXISTS wx_project (
    id         BIGINT       NOT NULL AUTO_INCREMENT,
    code       VARCHAR(80)  NOT NULL,
    name       VARCHAR(160) NOT NULL,
    created_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_code (code)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci
  COMMENT = 'projects';

CREATE TABLE IF NOT EXISTS wx_group_project (
    group_id   BIGINT NOT NULL,
    project_id BIGINT NOT NULL,
    PRIMARY KEY (group_id, project_id),
    CONSTRAINT fk_group_project_group FOREIGN KEY (group_id) REFERENCES wx_group (id) ON DELETE CASCADE,
    CONSTRAINT fk_group_project_project FOREIGN KEY (project_id) REFERENCES wx_project (id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci
  COMMENT = 'many-to-many links between groups and projects';

CREATE TABLE IF NOT EXISTS wx_member (
    id           BIGINT       NOT NULL AUTO_INCREMENT,
    account_id   VARCHAR(128) NOT NULL COMMENT 'WeRC account_id that observed the member',
    wechat_id    VARCHAR(191) NOT NULL COMMENT 'verified author.id, never a nickname',
    display_name VARCHAR(255) NULL,
    created_at   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_account_wechat (account_id, wechat_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci
  COMMENT = 'group members';

CREATE TABLE IF NOT EXISTS wx_project_role (
    id          BIGINT       NOT NULL AUTO_INCREMENT,
    project_id  BIGINT       NOT NULL,
    member_id   BIGINT       NOT NULL,
    role_code   VARCHAR(32)  NOT NULL COMMENT 'customer / supervisor / manager ...',
    valid_from  DATETIME     NULL,
    valid_until DATETIME     NULL,
    assigned_by VARCHAR(128) NOT NULL,
    created_at  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    KEY idx_project_member (project_id, member_id, role_code),
    CONSTRAINT fk_role_project FOREIGN KEY (project_id) REFERENCES wx_project (id) ON DELETE CASCADE,
    CONSTRAINT fk_role_member FOREIGN KEY (member_id) REFERENCES wx_member (id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci
  COMMENT = 'member roles per project with validity periods';

CREATE TABLE IF NOT EXISTS wx_message_project (
    message_id  BIGINT       NOT NULL,
    project_id  BIGINT       NOT NULL,
    assigned_by VARCHAR(128) NOT NULL,
    created_at  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (message_id, project_id),
    CONSTRAINT fk_message_project_message FOREIGN KEY (message_id) REFERENCES wx_message (id) ON DELETE CASCADE,
    CONSTRAINT fk_message_project_project FOREIGN KEY (project_id) REFERENCES wx_project (id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci
  COMMENT = 'messages classified to projects';

-- Admin-editable settings (AI, reports, WeRC event cursor) as JSON text.
CREATE TABLE IF NOT EXISTS wx_setting (
    setting_key  VARCHAR(128) NOT NULL,
    setting_json MEDIUMTEXT   NOT NULL,
    updated_at   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (setting_key)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci
  COMMENT = 'application settings';

CREATE TABLE IF NOT EXISTS wx_audit_event (
    id           BIGINT       NOT NULL AUTO_INCREMENT,
    event_type   VARCHAR(128) NOT NULL,
    actor        VARCHAR(128) NOT NULL,
    details_json MEDIUMTEXT   NOT NULL,
    created_at   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci
  COMMENT = 'admin and worker audit trail';

-- ---------------------------------------------------------------------------
-- Messages to send. delivery_key is the WeRC Idempotency-Key and never
-- changes, so repeated attempts cannot send the same item twice.
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS wx_outbox (
    id              BIGINT        NOT NULL AUTO_INCREMENT,
    group_id        BIGINT        NOT NULL,
    project_id      BIGINT        NULL,
    body            TEXT          NOT NULL,
    status          VARCHAR(32)   NOT NULL COMMENT 'pending_review / approved / rejected / sent / failed / unknown',
    delivery_key    VARCHAR(128)  NOT NULL,
    attempt_count   INT           NOT NULL DEFAULT 0,
    next_attempt_at DATETIME      NOT NULL,
    werc_send_id    VARCHAR(128)  NULL COMMENT 'WeRC outbox id',
    delivery_note   VARCHAR(1024) NULL COMMENT 'result shown to the admin',
    delivered_at    DATETIME      NULL COMMENT 'when WeRC gave a final answer',
    created_by      VARCHAR(128)  NOT NULL,
    created_at      DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP,
    reviewed_by     VARCHAR(128)  NULL,
    reviewed_at     DATETIME      NULL,
    review_note     VARCHAR(1000) NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_delivery_key (delivery_key),
    KEY idx_status_next (status, next_attempt_at),
    CONSTRAINT fk_outbox_group FOREIGN KEY (group_id) REFERENCES wx_group (id) ON DELETE CASCADE,
    CONSTRAINT fk_outbox_project FOREIGN KEY (project_id) REFERENCES wx_project (id) ON DELETE SET NULL
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci
  COMMENT = 'messages waiting for review and delivery';

-- One AI reply job per message that mentions the bot.
CREATE TABLE IF NOT EXISTS wx_ai_reply_job (
    id            BIGINT       NOT NULL AUTO_INCREMENT,
    message_id    BIGINT       NOT NULL,
    status        VARCHAR(32)  NOT NULL COMMENT 'queued / processing / completed / failed',
    attempt_count INT          NOT NULL DEFAULT 0,
    available_at  DATETIME     NOT NULL,
    lease_until   DATETIME     NULL COMMENT 'a processing job is taken over after this time',
    last_error    VARCHAR(512) NULL,
    created_at    DATETIME     NOT NULL,
    updated_at    DATETIME     NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_message (message_id),
    KEY idx_status_available (status, available_at),
    CONSTRAINT fk_reply_job_message FOREIGN KEY (message_id) REFERENCES wx_message (id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci
  COMMENT = 'AI replies to generate';

CREATE TABLE IF NOT EXISTS wx_report (
    id            BIGINT       NOT NULL AUTO_INCREMENT,
    report_type   VARCHAR(16)  NOT NULL COMMENT 'daily / weekly',
    group_id      BIGINT       NOT NULL,
    period_start  DATETIME     NOT NULL,
    period_end    DATETIME     NOT NULL,
    status        VARCHAR(32)  NOT NULL COMMENT 'generated / no_messages / failed',
    body          MEDIUMTEXT   NULL,
    error_message VARCHAR(512) NULL,
    created_at    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_type_group_end (report_type, group_id, period_end),
    CONSTRAINT fk_report_group FOREIGN KEY (group_id) REFERENCES wx_group (id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci
  COMMENT = 'AI generated daily and weekly reports';

-- Attachment files whose rows were deleted; removed from disk by a worker.
CREATE TABLE IF NOT EXISTS wx_file_deletion (
    id              BIGINT        NOT NULL AUTO_INCREMENT,
    storage_path    VARCHAR(1024) NOT NULL,
    attempt_count   INT           NOT NULL DEFAULT 0,
    next_attempt_at DATETIME      NOT NULL,
    last_error      VARCHAR(512)  NULL,
    created_at      DATETIME      NOT NULL,
    PRIMARY KEY (id),
    KEY idx_next_attempt (next_attempt_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci
  COMMENT = 'attachment files waiting to be deleted';
