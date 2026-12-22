-- 在已完成会话记忆升级的 MySQL 库执行，切换前先停止旧版滚动摘要写入。
CREATE TABLE IF NOT EXISTS chat_summary_segment (
    id            BIGINT PRIMARY KEY AUTO_INCREMENT,
    user_id       BIGINT UNSIGNED NOT NULL,
    session_id    VARCHAR(64) NOT NULL,
    start_turn_id BIGINT UNSIGNED NOT NULL COMMENT '首个 chat_turn.id，含边界',
    end_turn_id   BIGINT UNSIGNED NOT NULL COMMENT '末个 chat_turn.id，含边界',
    summary       TEXT NOT NULL,
    created_at    DATETIME DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_segment (session_id, start_turn_id),
    KEY idx_user_session (user_id, session_id, end_turn_id),
    CONSTRAINT fk_summary_session FOREIGN KEY (user_id, session_id)
        REFERENCES chat_session (user_id, session_id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 已有滚动摘要作为历史首段保留，保留原始问答与水位线。重复执行不覆盖已分段的会话。
INSERT INTO chat_summary_segment (user_id, session_id, start_turn_id, end_turn_id, summary)
SELECT c.user_id, c.session_id, MIN(t.id), MAX(t.id), c.running_summary
FROM chat_session c
JOIN chat_turn t ON t.user_id = c.user_id AND t.session_id = c.session_id
    AND t.status = 'COMPLETED' AND t.id <= c.summary_upto_turn_id
LEFT JOIN chat_summary_segment s ON s.user_id = c.user_id AND s.session_id = c.session_id
WHERE c.summary_upto_turn_id > 0 AND NULLIF(TRIM(c.running_summary), '') IS NOT NULL
    AND s.id IS NULL
GROUP BY c.user_id, c.session_id, c.running_summary;
