-- 项目结论及其证据。回退：旧程序不使用这些表，可以保留。
CREATE TABLE wiki_claim (
    id            BIGINT        NOT NULL AUTO_INCREMENT COMMENT '主键',
    project_id    BIGINT        NOT NULL COMMENT 'wx_project.id',
    topic         VARCHAR(16)   NOT NULL COMMENT 'OVERVIEW 概览，MILESTONE 里程碑，DECISION 决定，QUESTION 待确认问题，DELIVERABLE 交付物',
    stable_key    CHAR(36)      NOT NULL COMMENT '同一事项的各次修订使用相同的值',
    revision      INT           NOT NULL COMMENT '修订号，从 1 开始',
    fact          VARCHAR(2000) NOT NULL COMMENT '结论内容，包含适用条件',
    status        VARCHAR(16)   NOT NULL COMMENT 'CANDIDATE 候选，CONFIRMED 已确认，SUPERSEDED 已替代，REVOKED 已撤销，NEEDS_REVIEW 需要复核',
    valid_from    DATETIME      NULL COMMENT '生效时间，服务器业务时区。NULL 表示不限',
    valid_until   DATETIME      NULL COMMENT '失效时间，服务器业务时区。NULL 表示仍然有效',
    supersedes_id BIGINT        NULL COMMENT '替代了哪条结论，wiki_claim.id。候选阶段只是建议',
    created_by    VARCHAR(128)  NOT NULL COMMENT '整理人',
    created_at    DATETIME      NOT NULL COMMENT '整理时间，服务器业务时区',
    confirmed_by  VARCHAR(128)  NULL COMMENT '确认人',
    confirmed_at  DATETIME      NULL COMMENT '确认时间，服务器业务时区',
    PRIMARY KEY (id),
    KEY idx_project_status (project_id, status),
    CONSTRAINT fk_claim_project FOREIGN KEY (project_id) REFERENCES wx_project (id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '项目结论';

CREATE TABLE wiki_evidence (
    claim_id  BIGINT       NOT NULL COMMENT 'wiki_claim.id',
    kind      VARCHAR(16)  NOT NULL COMMENT 'MESSAGE 群聊原话，BLOCK 资料片段，LINE 会议发言',
    object_id BIGINT       NOT NULL COMMENT '来源对象 ID',
    title     VARCHAR(500) NOT NULL COMMENT '来源名称、位置和时间',
    excerpt   TEXT         NOT NULL COMMENT '整理时的原文。来源消息清理后一并清空',
    PRIMARY KEY (claim_id, kind, object_id),
    KEY idx_source (kind, object_id),
    CONSTRAINT fk_wiki_evidence FOREIGN KEY (claim_id) REFERENCES wiki_claim (id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '项目结论的证据';
