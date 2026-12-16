-- H2 (MySQL mode) mirror of sql/schema.sql for tests only.
CREATE TABLE IF NOT EXISTS wx_message (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    account_id VARCHAR(128) NOT NULL,
    position BIGINT NOT NULL,
    native_message_id VARCHAR(64),
    conversation_id VARCHAR(191),
    sender_id VARCHAR(191),
    sender_source VARCHAR(64),
    message_type INT NOT NULL,
    app_subtype INT,
    content_text TEXT,
    raw_json TEXT NOT NULL,
    message_time DATETIME,
    processing_status VARCHAR(32) NOT NULL DEFAULT 'STORED',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (account_id, position)
);
CREATE TABLE IF NOT EXISTS wx_cursor (
    account_id VARCHAR(128) PRIMARY KEY,
    last_position BIGINT NOT NULL DEFAULT 0,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE TABLE IF NOT EXISTS wx_attachment (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    message_id BIGINT NOT NULL,
    account_id VARCHAR(128) NOT NULL,
    position BIGINT NOT NULL,
    media_kind VARCHAR(16) NOT NULL,
    original_name VARCHAR(512),
    extension VARCHAR(32),
    size_bytes BIGINT,
    content_type VARCHAR(128),
    storage_path VARCHAR(1024),
    sha256 CHAR(64),
    status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    retry_count INT NOT NULL DEFAULT 0,
    next_retry_at DATETIME,
    last_error VARCHAR(1024),
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (message_id, media_kind)
);
