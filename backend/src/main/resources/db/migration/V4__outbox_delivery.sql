-- 发件箱：引用回复、审批版本、领取租约和发送结果跟踪。
-- 回退：旧程序只认识 approved/sent 等旧状态。回退前先停止发送，把 sending、submitted、confirmed
-- 改为 unknown 或 sent 后再启动旧程序；新增列可以保留。
ALTER TABLE wx_outbox
    ADD COLUMN source_message_id BIGINT NULL COMMENT '要回应的消息 wx_message.id。发送前会核对它仍然存在' AFTER project_id,
    ADD COLUMN send_mode VARCHAR(16) NOT NULL DEFAULT 'TEXT' COMMENT 'TEXT 普通文字，QUOTE 引用回复' AFTER source_message_id,
    ADD COLUMN draft_revision INT NOT NULL DEFAULT 1 COMMENT '正文版本，每次修改加 1',
    ADD COLUMN approved_revision INT NULL COMMENT '审核通过的正文版本，与 draft_revision 不同时不能发送',
    ADD COLUMN approval_mode VARCHAR(16) NULL COMMENT 'MANUAL 人工审核，AUTO 按 AI 设置自动批准',
    ADD COLUMN expires_at DATETIME NULL COMMENT '超过该时间仍未提交则不再发送，服务器业务时区。NULL 不限',
    ADD COLUMN lease_owner VARCHAR(128) NULL COMMENT '正在发送的执行者',
    ADD COLUMN lease_until DATETIME NULL COMMENT '领取有效期，过期后可由其他执行者用同一发送键继续',
    ADD COLUMN lease_epoch INT NOT NULL DEFAULT 0 COMMENT '每次领取加 1，过期执行者的结果不会覆盖新结果',
    ADD COLUMN provider_state VARCHAR(64) NULL COMMENT 'WeRC 返回的状态或错误码。NO_RESPONSE 表示未收到明确答复',
    ADD COLUMN check_count INT NOT NULL DEFAULT 0 COMMENT '提交后已查询结果的次数',
    ADD COLUMN last_checked_at DATETIME NULL COMMENT '最近一次查询结果的时间，服务器业务时区',
    MODIFY COLUMN status VARCHAR(32) NOT NULL
        COMMENT 'pending_review 待审核，approved 待发送，sending 发送中，submitted 桌面端已排队，sent 微信服务端已受理，confirmed 接收端已确认，rejected 已驳回，failed 确定没有发出，unknown 结果未知';

-- 升级前已批准的消息都经过审核，补上版本后才能继续发送。
UPDATE wx_outbox SET approved_revision = 1, approval_mode = 'MANUAL' WHERE reviewed_at IS NOT NULL;
