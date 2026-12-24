-- 会议逐字稿和待办。回退：旧程序不使用这些表，可以保留。
CREATE TABLE meeting (
    id         BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    title      VARCHAR(255) NOT NULL COMMENT '会议名称',
    project_id BIGINT       NULL COMMENT 'wx_project.id',
    held_at    DATETIME     NOT NULL COMMENT '会议开始时间，会议当地时间',
    file_name  VARCHAR(255) NOT NULL COMMENT '导入的文件名',
    sha256     CHAR(64)     NOT NULL COMMENT '导入文件摘要，避免重复导入',
    summary    TEXT         NULL COMMENT 'AI 整理的纪要草稿',
    created_by VARCHAR(128) NOT NULL COMMENT '导入人',
    created_at DATETIME     NOT NULL COMMENT '导入时间，服务器业务时区',
    PRIMARY KEY (id),
    UNIQUE KEY uk_file (sha256),
    CONSTRAINT fk_meeting_project FOREIGN KEY (project_id) REFERENCES wx_project (id) ON DELETE SET NULL
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '会议';

CREATE TABLE transcript_line (
    id         BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    meeting_id BIGINT       NOT NULL COMMENT 'meeting.id',
    seq        INT          NOT NULL COMMENT '发言顺序，从 1 开始',
    speaker    VARCHAR(128) NULL COMMENT '文件中写的发言人，不等于已确认的人员。NULL 表示未知',
    start_ms   BIGINT       NULL COMMENT '相对会议开始的毫秒数。文件没有时间时为 NULL',
    body       TEXT         NOT NULL COMMENT '原话',
    PRIMARY KEY (id),
    UNIQUE KEY uk_meeting_seq (meeting_id, seq),
    CONSTRAINT fk_line_meeting FOREIGN KEY (meeting_id) REFERENCES meeting (id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '会议发言';

CREATE TABLE personal_task (
    id         BIGINT        NOT NULL AUTO_INCREMENT COMMENT '主键',
    project_id BIGINT        NULL COMMENT 'wx_project.id',
    meeting_id BIGINT        NULL COMMENT '来自哪场会议，meeting.id。手工添加时为 NULL',
    title      VARCHAR(500)  NOT NULL COMMENT '要做的事',
    detail     VARCHAR(2000) NULL COMMENT '补充说明',
    owner_id   BIGINT        NULL COMMENT '负责人，sys_user.id。NULL 表示待分配',
    owner_hint VARCHAR(128)  NULL COMMENT '会议中提到的负责人，只作为线索，不会自动派单',
    due_text   VARCHAR(255)  NULL COMMENT '原话中的日期说法，例如“周四”',
    due_on     DATE          NULL COMMENT '截止日期。说法不明确时为 NULL',
    status     VARCHAR(16)   NOT NULL COMMENT 'CANDIDATE 待确认，TODO 待办，DOING 进行中，DONE 已完成，CANCELLED 已取消，REJECTED 不采用',
    note       VARCHAR(2000) NULL COMMENT '负责人填写的进展或拒绝原因',
    revision   INT           NOT NULL DEFAULT 1 COMMENT '每次修改加 1，用于发现同时编辑',
    created_by VARCHAR(128)  NOT NULL COMMENT '创建人',
    created_at DATETIME      NOT NULL COMMENT '创建时间，服务器业务时区',
    updated_at DATETIME      NOT NULL COMMENT '最后修改时间，服务器业务时区',
    PRIMARY KEY (id),
    KEY idx_owner_status (owner_id, status, due_on),
    CONSTRAINT fk_task_owner FOREIGN KEY (owner_id) REFERENCES sys_user (id) ON DELETE SET NULL,
    CONSTRAINT fk_task_project FOREIGN KEY (project_id) REFERENCES wx_project (id) ON DELETE SET NULL,
    CONSTRAINT fk_task_meeting FOREIGN KEY (meeting_id) REFERENCES meeting (id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '个人待办';

CREATE TABLE task_evidence (
    task_id BIGINT NOT NULL COMMENT 'personal_task.id',
    line_id BIGINT NOT NULL COMMENT 'transcript_line.id',
    PRIMARY KEY (task_id, line_id),
    CONSTRAINT fk_task_evidence_task FOREIGN KEY (task_id) REFERENCES personal_task (id) ON DELETE CASCADE,
    CONSTRAINT fk_task_evidence_line FOREIGN KEY (line_id) REFERENCES transcript_line (id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '待办对应的会议原话';
