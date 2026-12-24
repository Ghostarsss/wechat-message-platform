-- 资料、版本、片段、检索队列和回复依据。
-- 回退：旧程序不使用这些表和列，可以保留；检索目录可随时删除，会从数据库重建。
CREATE TABLE kb_document (
    id         BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    title      VARCHAR(255) NOT NULL COMMENT '资料名称',
    category   VARCHAR(16)  NOT NULL COMMENT 'POLICY 公司制度，PROJECT 项目资料，OTHER 其他，GROUP_FILE 群里收到的文件',
    project_id BIGINT       NULL COMMENT '所属项目，wx_project.id',
    group_id   BIGINT       NULL COMMENT '仅 GROUP_FILE：文件来自哪个群',
    name_key   VARCHAR(255) NULL COMMENT '仅 GROUP_FILE：同一群内同名文件视为同一份资料的不同版本',
    audience   VARCHAR(16)  NOT NULL COMMENT 'INTERNAL 只供后台查看，GROUPS 可用于回复指定的群',
    created_by VARCHAR(128) NOT NULL COMMENT '创建人',
    created_at DATETIME     NOT NULL COMMENT '创建时间，服务器业务时区',
    PRIMARY KEY (id),
    UNIQUE KEY uk_group_name (group_id, name_key),
    CONSTRAINT fk_kb_document_project FOREIGN KEY (project_id) REFERENCES wx_project (id) ON DELETE SET NULL,
    CONSTRAINT fk_kb_document_group FOREIGN KEY (group_id) REFERENCES wx_group (id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '资料';

CREATE TABLE kb_document_group (
    document_id BIGINT NOT NULL COMMENT 'kb_document.id',
    group_id    BIGINT NOT NULL COMMENT '允许在哪个群的回复中使用，wx_group.id',
    PRIMARY KEY (document_id, group_id),
    CONSTRAINT fk_kb_audience_document FOREIGN KEY (document_id) REFERENCES kb_document (id) ON DELETE CASCADE,
    CONSTRAINT fk_kb_audience_group FOREIGN KEY (group_id) REFERENCES wx_group (id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '资料可用于哪些群的回复';

CREATE TABLE kb_version (
    id             BIGINT        NOT NULL AUTO_INCREMENT COMMENT '主键',
    document_id    BIGINT        NOT NULL COMMENT 'kb_document.id',
    version_no     INT           NOT NULL COMMENT '从 1 开始的版本号',
    status         VARCHAR(16)   NOT NULL COMMENT 'DRAFT 草稿，PUBLISHED 已发布，SUPERSEDED 已替代，WITHDRAWN 已撤回，RECEIVED 群里收到的文件',
    file_name      VARCHAR(255)  NOT NULL COMMENT '原始文件名',
    storage_path   VARCHAR(1024) NOT NULL COMMENT '附件目录下的相对路径。群文件直接引用附件，不另存一份',
    sha256         CHAR(64)      NOT NULL COMMENT '文件摘要',
    size_bytes     BIGINT        NOT NULL COMMENT '文件大小',
    message_id     BIGINT        NULL COMMENT '仅群文件：来源消息。消息清理后版本和片段一并删除',
    attachment_id  BIGINT        NULL COMMENT '仅群文件：wx_attachment.id',
    valid_from     DATETIME      NULL COMMENT '生效时间，服务器业务时区。NULL 表示发布即生效',
    valid_until    DATETIME      NULL COMMENT '失效时间，服务器业务时区。NULL 表示长期有效',
    published_by   VARCHAR(128)  NULL COMMENT '发布人',
    published_at   DATETIME      NULL COMMENT '发布时间，服务器业务时区',
    parse_status   VARCHAR(16)   NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING 等待解析，PARSED 已解析，NEEDS_OCR 扫描件没有文字，FAILED 失败',
    parse_attempts INT           NOT NULL DEFAULT 0 COMMENT '已尝试解析的次数',
    parse_error    VARCHAR(500)  NULL COMMENT '解析失败或只解析了一部分的原因',
    created_by     VARCHAR(128)  NOT NULL COMMENT '上传人',
    created_at     DATETIME      NOT NULL COMMENT '上传时间，服务器业务时区',
    PRIMARY KEY (id),
    UNIQUE KEY uk_document_version (document_id, version_no),
    UNIQUE KEY uk_attachment (attachment_id),
    KEY idx_parse (parse_status, id),
    CONSTRAINT fk_kb_version_document FOREIGN KEY (document_id) REFERENCES kb_document (id) ON DELETE CASCADE,
    CONSTRAINT fk_kb_version_message FOREIGN KEY (message_id) REFERENCES wx_message (id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '资料版本';

CREATE TABLE kb_block (
    id           BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    version_id   BIGINT       NOT NULL COMMENT 'kb_version.id',
    seq          INT          NOT NULL COMMENT '在文件中的顺序',
    heading      VARCHAR(500) NULL COMMENT '章节标题或工作表名',
    location     VARCHAR(255) NOT NULL COMMENT '给人看的位置，例如“交付表 第 17 行”“第 3 页”',
    business_key VARCHAR(191) NULL COMMENT '表格行的业务编号，例如 D12',
    body         TEXT         NOT NULL COMMENT '可检索的文字',
    data_json    MEDIUMTEXT   NULL COMMENT '表格行的列名、单元格地址、显示值和公式，用于版本比较',
    PRIMARY KEY (id),
    KEY idx_version_seq (version_id, seq),
    KEY idx_business_key (business_key),
    CONSTRAINT fk_kb_block_version FOREIGN KEY (version_id) REFERENCES kb_version (id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '资料片段';

CREATE TABLE search_change (
    id          BIGINT      NOT NULL AUTO_INCREMENT COMMENT '主键',
    object_type VARCHAR(16) NOT NULL COMMENT 'MESSAGE 消息，VERSION 资料版本的全部片段，CLAIM 项目结论，LINE 会议发言',
    object_id   BIGINT      NOT NULL COMMENT '对象 ID。对象已不存在时从检索中删除',
    PRIMARY KEY (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci
  COMMENT = '等待更新检索的对象。与业务数据同一事务写入，处理完删除';

ALTER TABLE wx_outbox
    ADD COLUMN warnings_json TEXT NULL COMMENT '生成回复时发现的问题，只在后台显示，不发到群里';

CREATE TABLE outbox_evidence (
    outbox_id BIGINT       NOT NULL COMMENT 'wx_outbox.id',
    seq       INT          NOT NULL COMMENT '资料编号，从 1 开始',
    kind      VARCHAR(16)  NOT NULL COMMENT 'MESSAGE、BLOCK、CLAIM 或 LINE',
    object_id BIGINT       NOT NULL COMMENT '来源对象 ID',
    title     VARCHAR(500) NOT NULL COMMENT '来源名称和位置',
    excerpt   TEXT         NOT NULL COMMENT '生成回复时使用的原文，作为不变的依据快照',
    cited     TINYINT(1)   NOT NULL COMMENT '1 模型说明使用了这条资料',
    PRIMARY KEY (outbox_id, seq),
    CONSTRAINT fk_outbox_evidence FOREIGN KEY (outbox_id) REFERENCES wx_outbox (id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '回复依据，只在后台显示';
