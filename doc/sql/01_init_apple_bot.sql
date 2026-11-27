-- AppleBot Phase 1 初始化库表脚本
-- 执行前提：连接用户需具备建库与建表权限

CREATE DATABASE IF NOT EXISTS apple_bot
    DEFAULT CHARACTER SET utf8mb4
    COLLATE utf8mb4_unicode_ci;

USE apple_bot;

-- 1. 员工账号与飞书 open_id 绑定表（对应 P1 身份映射）
CREATE TABLE IF NOT EXISTS user_account (
    id             BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '员工主键ID（映射为 Agent userId）',
    emp_no         VARCHAR(64)     NOT NULL COMMENT '员工工号',
    name           VARCHAR(64)     NOT NULL COMMENT '员工姓名',
    phone          VARCHAR(32)     NULL COMMENT '手机号（用于首次对话自动匹配绑定）',
    email          VARCHAR(128)    NULL COMMENT '企业邮箱（用于首次对话自动匹配绑定）',
    feishu_open_id VARCHAR(128)    NULL COMMENT '飞书 open_id（首次对话自动绑定）',
    status         TINYINT         NOT NULL DEFAULT 1 COMMENT '状态：1-启用，0-停用',
    created_at     DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at     DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_emp_no (emp_no),
    UNIQUE KEY uk_feishu_open_id (feishu_open_id),
    KEY idx_phone (phone),
    KEY idx_email (email)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='员工账号与飞书身份绑定表';

-- 2. AgentScope 2.0 会话状态表（与 MysqlAgentStateStore 2.0.3 源码建表结构完全一致）
CREATE TABLE IF NOT EXISTS agentscope_sessions (
    session_id  VARCHAR(255) NOT NULL COMMENT '网关会话ID（gw-xxxxxxxxxxxx）',
    state_key   VARCHAR(255) NOT NULL COMMENT '状态键（如 agent_state）',
    item_index  INT          NOT NULL DEFAULT 0 COMMENT '列表项序号',
    state_data  LONGTEXT     NOT NULL COMMENT 'JSON 序列化的 AgentState',
    version     BIGINT       NOT NULL DEFAULT 0 COMMENT '乐观锁版本号',
    created_at  DATETIME     DEFAULT CURRENT_TIMESTAMP,
    updated_at  DATETIME     DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (session_id, state_key, item_index)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='AgentScope 2.0 会话状态持久化表';

-- 测试数据示例（5.3 测身份绑定时可按你自己的邮箱或手机号取消注释执行）：
-- INSERT INTO user_account (emp_no, name, phone, email) VALUES ('E0001', '测试员工', '13800138000', 'test@company.com');
