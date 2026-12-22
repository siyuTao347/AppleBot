-- ============================================================================
-- 数据库类型：PostgreSQL 15+ & pgvector (>= 0.5.0)
-- 用途：长期记忆 Deep Path（情景/避坑经历、实体关系、个人惯例向量库）
-- 执行前提：请在 PostgreSQL 目标库 apple_bot 下执行（PostgreSQL 不支持 USE 语句）
-- 向量对齐：embedding_model = text-embedding-v4，维度 = 1536（与 apple.pgvector.dimensions 一致）
-- ============================================================================

CREATE EXTENSION IF NOT EXISTS vector;

CREATE TABLE IF NOT EXISTS user_episodic_memory (
    id                BIGSERIAL    PRIMARY KEY,
    user_id           BIGINT       NOT NULL,
    memory_type       VARCHAR(32)  NOT NULL,
    city              VARCHAR(64)  NULL,
    entity_name       VARCHAR(128) NULL,
    content           TEXT         NOT NULL,
    content_hash      CHAR(64)     NOT NULL,
    source_session_id VARCHAR(64)  NULL,
    embedding_model   VARCHAR(64)  NOT NULL DEFAULT 'text-embedding-v4',
    embedding         vector(1536) NOT NULL,
    importance        SMALLINT     NOT NULL DEFAULT 3,
    status            VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE',
    expires_at        TIMESTAMPTZ  NULL,
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at        TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uk_episodic_user_hash UNIQUE (user_id, content_hash),
    CONSTRAINT ck_episodic_type CHECK (memory_type IN ('EPISODIC', 'ENTITY', 'PROCEDURAL')),
    CONSTRAINT ck_episodic_status CHECK (status IN ('ACTIVE', 'EXPIRED', 'DELETED', 'SUPERSEDED')),
    CONSTRAINT ck_episodic_importance CHECK (importance BETWEEN 1 AND 5)
);

COMMENT ON TABLE  user_episodic_memory                   IS '长期记忆 Deep Path：用户情景经历、实体关系与个人惯例向量表';
COMMENT ON COLUMN user_episodic_memory.user_id           IS '员工ID，对齐 MySQL user_account.id（强制租户隔离）';
COMMENT ON COLUMN user_episodic_memory.memory_type       IS '记忆类型：EPISODIC(情景避坑) / ENTITY(客户或地点关系) / PROCEDURAL(个人惯例)';
COMMENT ON COLUMN user_episodic_memory.city              IS '关联标准城市名（如 深圳、杭州），支持按目的地预过滤';
COMMENT ON COLUMN user_episodic_memory.entity_name       IS '关联实体名（酒店名、客户名、园区或航司）';
COMMENT ON COLUMN user_episodic_memory.content           IS '经 MemorySafetyFilter 脱敏防投毒后的精简记忆事实（建议 <= 300 字）';
COMMENT ON COLUMN user_episodic_memory.content_hash      IS 'content 规范化后的 SHA-256，用于同用户幂等去重';
COMMENT ON COLUMN user_episodic_memory.source_session_id IS '来源业务会话ID，对应 MySQL chat_session.session_id';
COMMENT ON COLUMN user_episodic_memory.embedding         IS '1536 维语义向量（需与 apple.pgvector.dimensions 保持一致）';
COMMENT ON COLUMN user_episodic_memory.importance        IS '重要度 1~5，参与检索重排与低价值淘汰';
COMMENT ON COLUMN user_episodic_memory.status            IS '状态：ACTIVE-生效，EXPIRED-已过期，DELETED-用户遗忘删除，SUPERSEDED-已被新记忆合并/替代';
COMMENT ON COLUMN user_episodic_memory.expires_at        IS '临时情景过期时间（NULL 表示长期有效）';

-- 余弦距离（<=>）HNSW 向量索引（pgvector < 0.5.0 可替换为 ivfflat）
CREATE INDEX IF NOT EXISTS idx_user_episodic_embedding_hnsw
    ON user_episodic_memory USING hnsw (embedding vector_cosine_ops);

-- 按用户 + 状态 + 城市预过滤索引（核心检索路径与 /forget 清理路径）
CREATE INDEX IF NOT EXISTS idx_user_episodic_user_city_status
    ON user_episodic_memory (user_id, status, city);

-- 过期扫描部分索引
CREATE INDEX IF NOT EXISTS idx_user_episodic_expires
    ON user_episodic_memory (status, expires_at)
    WHERE expires_at IS NOT NULL;

-- 增量兼容：若已按旧脚本建表，幂等升级状态约束以支持写时冲突仲裁的 SUPERSEDED 状态
ALTER TABLE user_episodic_memory DROP CONSTRAINT IF EXISTS ck_episodic_status;
ALTER TABLE user_episodic_memory ADD CONSTRAINT ck_episodic_status
    CHECK (status IN ('ACTIVE', 'EXPIRED', 'DELETED', 'SUPERSEDED'));
