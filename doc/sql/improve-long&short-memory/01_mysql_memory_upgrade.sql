-- ============================================================================
-- 数据库类型：MySQL 8.0+（主业务库 apple_bot）
-- 用途：短期记忆（持久化滚动摘要 + 情景抽取水位线）增量变更脚本
-- 执行前提：已执行 01_init_apple_bot.sql、04_init_chat_history.sql 与 long_momery.sql
-- 说明：仅用于 MySQL 主库；向量情景记忆请使用同目录下 02_pgvector_episodic_memory.sql
-- ============================================================================

USE apple_bot;

-- 1. 扩展 chat_session：持久化短期滚动摘要与异步抽取水位线（避免每轮重做全量压缩）
ALTER TABLE chat_session
    ADD COLUMN running_summary        LONGTEXT        NULL     COMMENT '短期滚动摘要（由轻量模型异步增量压缩，建议 <= 500 字）' AFTER is_current,
    ADD COLUMN summary_upto_turn_id   BIGINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '已合并入滚动摘要的最大 chat_turn.id 水位线' AFTER running_summary,
    ADD COLUMN summary_version        INT UNSIGNED    NOT NULL DEFAULT 0 COMMENT '滚动摘要乐观锁版本号' AFTER summary_upto_turn_id,
    ADD COLUMN summary_updated_at     DATETIME(3)     NULL     COMMENT '滚动摘要最近更新时间' AFTER summary_version,
    ADD COLUMN episodic_upto_turn_id  BIGINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '已抽取入 pgvector 情景记忆的最大 chat_turn.id 水位线' AFTER summary_updated_at;

-- 2. 加速滑窗查询：按 (user_id, session_id, status='COMPLETED', id > watermark) 增量拉取未摘要轮次
ALTER TABLE chat_turn
    ADD INDEX idx_session_status_id (user_id, session_id, status, id);

-- ============================================================================
-- [可选 · MySQL] AgentScope 2.0.3 RemoteFilesystemSpec / JdbcStore 支撑表
-- 仅当启用 Harness 原生 toolResultEviction 跨节点落库或原生分布式工作区记忆时执行；
-- 若使用 JdbcStore.builder(dataSource).initializeSchema(true) 可由框架自动建表。
-- ============================================================================
CREATE TABLE IF NOT EXISTS agentscope_store (
    namespace_path VARCHAR(512) NOT NULL COMMENT '隔离命名空间路径（如 agents/users/{userId}/memory）',
    item_key       VARCHAR(255) NOT NULL COMMENT '键名或相对文件路径',
    value_json     LONGTEXT     NOT NULL COMMENT 'JSON 序列化的文件内容或状态载荷',
    version        BIGINT       NOT NULL COMMENT 'CAS 乐观锁版本号（支撑 putIfVersion）',
    updated_at     BIGINT       NOT NULL COMMENT '最近更新时间戳（epoch ms）',
    PRIMARY KEY (namespace_path, item_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
  COMMENT='AgentScope 2.0 分布式 BaseStore 通用存储表（可选）';
