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
