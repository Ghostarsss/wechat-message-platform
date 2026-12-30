ALTER TABLE history_recovery_job
    ADD COLUMN restored BIGINT NOT NULL DEFAULT 0 COMMENT '主动补读恢复的软删除消息数',
    MODIFY COLUMN duplicates BIGINT NOT NULL DEFAULT 0 COMMENT '未重复保存的消息数';
