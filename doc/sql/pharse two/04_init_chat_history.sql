-- AppleBot：业务会话与一问一答记录。先执行 Phase 1 初始化脚本。
-- 不删除旧 agentscope_sessions 数据；新代码不再使用该表。
USE apple_bot;

CREATE TABLE IF NOT EXISTS chat_session (
    session_id     VARCHAR(64) NOT NULL,
    user_id        BIGINT UNSIGNED NOT NULL COMMENT 'user_account.id',
    channel_id     VARCHAR(32) NOT NULL,
    chat_id        VARCHAR(128) NOT NULL COMMENT '飞书单聊ID',
    title          VARCHAR(100) NOT NULL DEFAULT '新会话',
    is_current     TINYINT NOT NULL DEFAULT 1,
    active_chat_id VARCHAR(128) GENERATED ALWAYS AS
                   (CASE WHEN is_current = 1 THEN chat_id ELSE NULL END) STORED,
    created_at     DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at     DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (session_id),
    UNIQUE KEY uk_user_session (user_id, session_id),
    -- NULL 不参与唯一冲突：每个用户在同一通道/单聊只有一个当前会话。
    UNIQUE KEY uk_current_chat (user_id, channel_id, active_chat_id),
    KEY idx_user_chat (user_id, channel_id, chat_id, updated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='业务聊天会话';

CREATE TABLE IF NOT EXISTS chat_turn (
    id                BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    turn_id           VARCHAR(64) NOT NULL,
    user_id           BIGINT UNSIGNED NOT NULL,
    session_id        VARCHAR(64) NOT NULL,
    source_message_id VARCHAR(128) NOT NULL COMMENT '消息/卡片事件ID，用于幂等',
    question          LONGTEXT NOT NULL,
    answer            LONGTEXT NULL,
    status            VARCHAR(20) NOT NULL DEFAULT 'PROCESSING'
                      COMMENT 'PROCESSING/COMPLETED/FAILED/INTERRUPTED',
    created_at        DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at        DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_turn (turn_id),
    UNIQUE KEY uk_user_message (user_id, source_message_id),
    KEY idx_user_session_turn (user_id, session_id, id),
    CONSTRAINT fk_chat_turn_session FOREIGN KEY (user_id, session_id)
        REFERENCES chat_session (user_id, session_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='每轮一问一答，含失败和停止记录';

-- 可在 Nacos 中配置 apple.conversation.history-turn-limit（默认50轮），
-- apple.conversation.session-list-limit（默认10个）。恢复上下文仅载入已完成的问答。
-- /new 新建；/sessions 列出自己的会话；/resume <session_id> 切换。
-- 旧 agentscope_sessions JSON 不自动转换，避免把工具过程误当成用户问答。
-- 执行此脚本后 clean 构建并重启应用；恢复的是聊天上下文，不是未结束的工具执行断点。
