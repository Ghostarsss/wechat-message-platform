-- 管理后台登录账号。回退：删除本表后旧程序仍可用 X-Api-Token 访问。
CREATE TABLE sys_user (
    id               BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    username         VARCHAR(64)  NOT NULL COMMENT '登录名，区分用途但不区分大小写',
    display_name     VARCHAR(128) NOT NULL COMMENT '页面显示名称',
    password_hash    VARCHAR(255) NOT NULL COMMENT '密码散列，带算法前缀，从不保存明文',
    password_version INT          NOT NULL DEFAULT 1 COMMENT '改密或停用后递增，使旧会话立即失效',
    role             VARCHAR(16)  NOT NULL COMMENT 'ADMIN 管理员，MEMBER 普通成员（只能访问个人入口）',
    enabled          TINYINT(1)   NOT NULL DEFAULT 1 COMMENT '0 表示停用',
    created_at       DATETIME     NOT NULL COMMENT '创建时间，服务器业务时区',
    updated_at       DATETIME     NOT NULL COMMENT '最后修改时间，服务器业务时区',
    PRIMARY KEY (id),
    UNIQUE KEY uk_username (username)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci
  COMMENT = '后台登录账号';
