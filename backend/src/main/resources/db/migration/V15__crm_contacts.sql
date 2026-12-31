-- 客户按采集账号隔离；同一客户可有多位同名联系人。
CREATE TABLE crm_customer (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    account_id VARCHAR(128) COLLATE utf8mb4_bin NOT NULL,
    customer_name VARCHAR(191) NOT NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_customer_name (account_id, customer_name),
    UNIQUE KEY uk_customer_account (account_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE crm_contact (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    account_id VARCHAR(128) COLLATE utf8mb4_bin NOT NULL,
    customer_id BIGINT NOT NULL,
    full_name VARCHAR(100) NOT NULL,
    department VARCHAR(100),
    job_title VARCHAR(100),
    job_level VARCHAR(64),
    phone VARCHAR(40),
    email VARCHAR(254),
    notes VARCHAR(1000),
    revision INT NOT NULL DEFAULT 1,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_contact_account (account_id, id),
    FOREIGN KEY (account_id, customer_id) REFERENCES crm_customer(account_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE crm_wechat_binding (
    account_id VARCHAR(128) COLLATE utf8mb4_bin NOT NULL,
    wechat_id VARCHAR(191) COLLATE utf8mb4_bin NOT NULL,
    contact_id BIGINT NOT NULL,
    wechat_name VARCHAR(255),
    bound_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (account_id, wechat_id),
    UNIQUE KEY uk_bound_contact (account_id, contact_id),
    FOREIGN KEY (account_id, contact_id) REFERENCES crm_contact(account_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
