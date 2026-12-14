USE apple_bot;

-- ==========================================================
-- Layer 2: 碎片笔记表 (Append-Only，承载在线低延迟写入)
-- ==========================================================
CREATE TABLE IF NOT EXISTS user_memory_note (
    id           BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '笔记主键ID',
    user_id      BIGINT UNSIGNED NOT NULL COMMENT '所属员工ID（关联 user_account.id）',
    session_id   VARCHAR(64)     NULL COMMENT '关联来源业务会话ID（便于溯源）',
    content      TEXT            NOT NULL COMMENT '提取后的偏好陈述（已脱敏、防注入净化）',
    source       VARCHAR(32)     NOT NULL DEFAULT 'AGENT_CHAT'
    COMMENT 'AGENT_CHAT(对话隐式) / USER_EXPLICIT(/pref 显式设置)',
    status       VARCHAR(16)     NOT NULL DEFAULT 'PENDING'
    COMMENT 'PENDING(待做梦) / ACTIVE(有效) / SUPERSEDED(被覆盖) / NOISE(一次性噪音)',
    processed    TINYINT         NOT NULL DEFAULT 0 COMMENT '是否已参与做梦：0-未消费，1-已消费',
    created_at   DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    processed_at DATETIME(3)     NULL,
    PRIMARY KEY (id),
    KEY idx_user_unprocessed (user_id, processed, created_at),
    KEY idx_unprocessed_scan (processed, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='用户长期记忆碎片笔记表';

-- ==========================================================
-- Layer 4: 黄金用户画像表 (瞬时注入数据源)
-- ==========================================================
CREATE TABLE IF NOT EXISTS user_golden_profile (
    user_id       BIGINT UNSIGNED NOT NULL COMMENT '所属员工ID（关联 user_account.id）',
    summary_text  TEXT            NOT NULL COMMENT '精简差旅偏好摘要（严控 250 字 / 300~500 Token 以内）',
    version       INT             NOT NULL DEFAULT 1 COMMENT '乐观锁版本号，防止并发覆盖',
    last_dream_at DATETIME(3)     NULL,
    created_at    DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at    DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='用户差旅黄金画像表';

-- ==========================================================
-- 审计与回滚日志表 (白盒可观测性保障)
-- ==========================================================
CREATE TABLE IF NOT EXISTS user_memory_dream_log (
    id                BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    user_id           BIGINT UNSIGNED NOT NULL,
    trigger_type      VARCHAR(32)     NOT NULL COMMENT 'DEBOUNCE_ASYNC / EXPLICIT_SYNC / FALLBACK_SCAN',
    consumed_note_ids JSON            NOT NULL COMMENT '本次消化的笔记 ID 列表',
    before_summary    TEXT            NULL COMMENT '做梦前摘要快照',
    after_summary     TEXT            NULL COMMENT '做梦后摘要快照',
    conflict_notes    JSON            NULL COMMENT 'LLM 输出的冲突仲裁理由记录',
    cost_ms           INT             NOT NULL DEFAULT 0,
    created_at        DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    KEY idx_dream_log_user_time (user_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='长期记忆做梦整理审计日志表';