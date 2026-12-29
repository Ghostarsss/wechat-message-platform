-- 清空消息（软删除）：给消息及其关联表加 deleted_at。清空时只写 deleted_at，
-- 不物理删行、不删附件文件；查询默认排除 deleted_at 非空的行。
-- 恢复只能由数据库操作：把相应行的 deleted_at 改回 NULL（证据摘录清理后不可恢复，
-- 见 MessageClearService）。日报 wx_report、游标 wx_cursor、已发送的 wx_outbox
-- 不加此列，清空时保留。
-- 回退：旧程序不读取这些列，可以保留；若要彻底回退，先确认没有软删除数据再删列。

ALTER TABLE wx_message
    ADD COLUMN deleted_at DATETIME NULL COMMENT '软删除时间，服务器业务时区。非空表示已清空，查询默认排除' AFTER created_at,
    ADD KEY idx_deleted_at (deleted_at, id);

ALTER TABLE wx_attachment
    ADD COLUMN deleted_at DATETIME NULL COMMENT '软删除时间。非空时不查询、不下载、不再处理，文件保留' AFTER updated_at,
    ADD KEY idx_deleted_at (deleted_at, id);

ALTER TABLE wx_message_project
    ADD COLUMN deleted_at DATETIME NULL COMMENT '软删除时间。消息清空时一并标记',
    ADD KEY idx_deleted_at (deleted_at);

ALTER TABLE wx_ai_reply_job
    ADD COLUMN deleted_at DATETIME NULL COMMENT '软删除时间。非空时不再领取，列表不显示',
    ADD KEY idx_deleted_at (deleted_at, id);

ALTER TABLE wx_outbox
    ADD COLUMN deleted_at DATETIME NULL COMMENT '软删除时间。只标记回应已清空消息且尚未发出的草稿/待发',
    ADD KEY idx_deleted_at (deleted_at, id);

ALTER TABLE wx_quarantine
    ADD COLUMN deleted_at DATETIME NULL COMMENT '软删除时间。非空时列表不显示、不能重新处理，原始事件保留',
    ADD KEY idx_deleted_at (deleted_at, id);

ALTER TABLE import_message
    ADD COLUMN deleted_at DATETIME NULL COMMENT '软删除时间。消息清空时一并标记，撤销批次不处理已标记行',
    ADD KEY idx_deleted_at (deleted_at);

ALTER TABLE kb_version
    ADD COLUMN deleted_at DATETIME NULL COMMENT '软删除时间。仅群文件版本随来源消息清空时标记，片段靠版本过滤',
    ADD KEY idx_deleted_at (deleted_at, id);

ALTER TABLE subscription_run
    ADD COLUMN deleted_at DATETIME NULL COMMENT '软删除时间。触发消息清空时一并标记，列表不显示',
    ADD KEY idx_deleted_at (deleted_at, id);
