-- AppleBot Phase 2 意图向量表建表脚本（PostgreSQL + pgvector）
-- 执行前提：请在目标数据库 apple_bot 下执行（PostgreSQL 不支持 MySQL 的 USE 语句）
-- 向量配置匹配：embedding-model = text-embedding-v4，dimensions = 1536

CREATE EXTENSION IF NOT EXISTS vector;

CREATE TABLE IF NOT EXISTS apple_bot_intention (
    id              BIGSERIAL PRIMARY KEY,
    intent_code     VARCHAR(64)  NOT NULL,
    sample_text     TEXT         NOT NULL,
    embedding_model VARCHAR(64)  NOT NULL DEFAULT 'text-embedding-v4',
    embedding       vector(1536) NOT NULL,
    metadata        JSONB        NOT NULL DEFAULT '{}'::jsonb,
    enabled         BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uk_intention_sample UNIQUE (intent_code, sample_text)
);

COMMENT ON TABLE apple_bot_intention IS 'L2 语义意图识别种子向量表';
COMMENT ON COLUMN apple_bot_intention.intent_code IS '意图枚举名，对应 TravelIntentEnum（如 TRAVEL_APPLY、ITINERARY_PLAN、BOOKING、POLICY_CONSULT）';
COMMENT ON COLUMN apple_bot_intention.sample_text IS '意图标准示例文本';
COMMENT ON COLUMN apple_bot_intention.embedding_model IS '生成该向量的模型名称（如 text-embedding-v4）';
COMMENT ON COLUMN apple_bot_intention.embedding IS '1536 维语义向量（需与 apple.pgvector.dimensions 保持一致）';
COMMENT ON COLUMN apple_bot_intention.metadata IS '扩展元数据（如来源/权重/版本号）';
COMMENT ON COLUMN apple_bot_intention.enabled IS '是否启用参与 L2 检索';

-- 余弦距离（<=>）HNSW 向量索引（pgvector >= 0.5.0 支持；若版本更低可改用 ivfflat）
CREATE INDEX IF NOT EXISTS idx_apple_bot_intention_embedding_hnsw
    ON apple_bot_intention USING hnsw (embedding vector_cosine_ops);

CREATE INDEX IF NOT EXISTS idx_apple_bot_intention_code_enabled
    ON apple_bot_intention (intent_code, enabled);
