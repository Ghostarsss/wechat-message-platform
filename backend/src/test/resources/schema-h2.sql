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
CREATE TABLE IF NOT EXISTS wx_group (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    account_id VARCHAR(128) NOT NULL,
    conversation_id VARCHAR(191) NOT NULL,
    display_name VARCHAR(255) NOT NULL,
    collection_enabled BOOLEAN NOT NULL DEFAULT TRUE,
    retention_days INT,
    purge_before_position BIGINT NOT NULL DEFAULT 0,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (account_id, conversation_id)
);
CREATE TABLE IF NOT EXISTS wx_project (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    code VARCHAR(80) NOT NULL UNIQUE,
    name VARCHAR(160) NOT NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE TABLE IF NOT EXISTS wx_group_project (
    group_id BIGINT NOT NULL,
    project_id BIGINT NOT NULL,
    PRIMARY KEY (group_id, project_id),
    FOREIGN KEY (group_id) REFERENCES wx_group (id) ON DELETE CASCADE,
    FOREIGN KEY (project_id) REFERENCES wx_project (id) ON DELETE CASCADE
);
CREATE TABLE IF NOT EXISTS wx_member (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    account_id VARCHAR(128) NOT NULL,
    wechat_id VARCHAR(191) NOT NULL,
    display_name VARCHAR(255),
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (account_id, wechat_id)
);
CREATE TABLE IF NOT EXISTS wx_project_role (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    project_id BIGINT NOT NULL,
    member_id BIGINT NOT NULL,
    role_code VARCHAR(32) NOT NULL,
    valid_from DATETIME,
    valid_until DATETIME,
    assigned_by VARCHAR(128) NOT NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (project_id) REFERENCES wx_project (id) ON DELETE CASCADE,
    FOREIGN KEY (member_id) REFERENCES wx_member (id) ON DELETE CASCADE
);
CREATE TABLE IF NOT EXISTS wx_message_project (
    message_id BIGINT NOT NULL,
    project_id BIGINT NOT NULL,
    assigned_by VARCHAR(128) NOT NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (message_id, project_id),
    FOREIGN KEY (message_id) REFERENCES wx_message (id) ON DELETE CASCADE,
    FOREIGN KEY (project_id) REFERENCES wx_project (id) ON DELETE CASCADE
);
CREATE TABLE IF NOT EXISTS wx_setting (
    setting_key VARCHAR(128) PRIMARY KEY,
    setting_json TEXT NOT NULL,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE TABLE IF NOT EXISTS wx_audit_event (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    event_type VARCHAR(128) NOT NULL,
    actor VARCHAR(128) NOT NULL,
    details_json TEXT NOT NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE TABLE IF NOT EXISTS wx_outbox (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    group_id BIGINT NOT NULL,
    project_id BIGINT,
    body TEXT NOT NULL,
    status VARCHAR(32) NOT NULL,
    delivery_key VARCHAR(128) NOT NULL UNIQUE,
    attempt_count INT NOT NULL DEFAULT 0,
    next_attempt_at DATETIME NOT NULL,
    werc_send_id VARCHAR(128),
    delivery_note VARCHAR(1024),
    delivered_at DATETIME,
    created_by VARCHAR(128) NOT NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    reviewed_by VARCHAR(128),
    reviewed_at DATETIME,
    review_note VARCHAR(1000),
    FOREIGN KEY (group_id) REFERENCES wx_group (id) ON DELETE CASCADE,
    FOREIGN KEY (project_id) REFERENCES wx_project (id) ON DELETE SET NULL
);
CREATE TABLE IF NOT EXISTS wx_ai_reply_job (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    message_id BIGINT NOT NULL UNIQUE,
    status VARCHAR(32) NOT NULL,
    attempt_count INT NOT NULL DEFAULT 0,
    available_at DATETIME NOT NULL,
    lease_until DATETIME,
    last_error VARCHAR(512),
    created_at DATETIME NOT NULL,
    updated_at DATETIME NOT NULL,
    FOREIGN KEY (message_id) REFERENCES wx_message (id) ON DELETE CASCADE
);
CREATE TABLE IF NOT EXISTS wx_report (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    report_type VARCHAR(16) NOT NULL,
    group_id BIGINT NOT NULL,
    period_start DATETIME NOT NULL,
    period_end DATETIME NOT NULL,
    status VARCHAR(32) NOT NULL,
    body TEXT,
    error_message VARCHAR(512),
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (report_type, group_id, period_end),
    FOREIGN KEY (group_id) REFERENCES wx_group (id) ON DELETE CASCADE
);
CREATE TABLE IF NOT EXISTS wx_file_deletion (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    storage_path VARCHAR(1024) NOT NULL,
    attempt_count INT NOT NULL DEFAULT 0,
    next_attempt_at DATETIME NOT NULL,
    last_error VARCHAR(512),
    created_at DATETIME NOT NULL
);
