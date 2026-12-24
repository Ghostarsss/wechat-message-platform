-- 只负责建库。表结构由后端启动时的 Flyway 脚本创建和升级，
-- 脚本在 backend/src/main/resources/db/migration/。
-- 用法：mysql -uroot -p < sql/schema.sql
CREATE DATABASE IF NOT EXISTS wechat_platform
    DEFAULT CHARACTER SET utf8mb4
    DEFAULT COLLATE utf8mb4_unicode_ci;
