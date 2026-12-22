package com.example.AppleBot.memory;

import com.alibaba.dashscope.embeddings.TextEmbedding;
import com.alibaba.dashscope.embeddings.TextEmbeddingParam;
import com.alibaba.dashscope.embeddings.TextEmbeddingResult;
import com.alibaba.dashscope.embeddings.TextEmbeddingResultItem;
import com.example.AppleBot.config.AppleMemoryProperties;
import com.example.AppleBot.config.ApplePgVectorProperties;
import com.example.AppleBot.entity.record.EpisodicMemoryRecord;
import com.example.AppleBot.intention.component.IntentVectorMatcher;
import io.agentscope.spring.boot.dashscope.DashScopeProperties;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.codec.digest.DigestUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.util.StringUtils;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
@Slf4j
@Repository
public class EpisodicMemoryStore {
    private final JdbcTemplate pgJdbc;
    private final ApplePgVectorProperties pgProps;
    private final AppleMemoryProperties memoryProps;
    private final DashScopeProperties dashScopeProps;

    @Autowired
    public EpisodicMemoryStore(
            @Autowired(required = false) @Qualifier("pgvectorJdbcTemplate") JdbcTemplate pgJdbc,
            ApplePgVectorProperties pgProps,
            AppleMemoryProperties memoryProps,
            @Autowired(required = false) DashScopeProperties dashScopeProps) {
        this.pgJdbc = pgJdbc;
        this.pgProps = pgProps;
        this.memoryProps = memoryProps;
        this.dashScopeProps = dashScopeProps;
    }

    private static final String UPSERT_SQL = """
            INSERT INTO user_episodic_memory
                (user_id, memory_type, city, entity_name, content, content_hash,
                 source_session_id, embedding_model, embedding, importance, polarity, status, expires_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?::vector, ?, ?, 'ACTIVE', ?)
            ON CONFLICT (user_id, content_hash) DO UPDATE SET
                status = 'ACTIVE',
                importance = GREATEST(user_episodic_memory.importance, EXCLUDED.importance),
                polarity = EXCLUDED.polarity,
                expires_at = EXCLUDED.expires_at,
                updated_at = CURRENT_TIMESTAMP
            """;

    public int saveAll(Long userId, String sourceSessionId, List<EpisodicMemoryRecord> items) {
        if (pgJdbc == null || userId == null || items == null || items.isEmpty()) {
            return 0;
        }
        List<List<Double>> vectors =
                computeEmbeddings(items.stream().map(EpisodicMemoryRecord::content).toList());
        if (vectors == null || vectors.size() != items.size()) {
            throw new IllegalStateException("情景记忆向量数量与输入条数不匹配");
        }
        String model = embeddingModel();
        int saved = 0;
        for (int i = 0; i < items.size(); i++) {
            saved += upsertSingle(userId, sourceSessionId, items.get(i), vectors.get(i), model);
        }
        return saved;
    }

    /** 写入单条情景记忆；若 vector 非空则直接复用预计算向量，否则重新计算 Embedding。 */
    public int saveWithPrecomputedVector(Long userId, String sourceSessionId,
                                         EpisodicMemoryRecord item, List<Double> vector) {
        if (pgJdbc == null || userId == null || item == null || !StringUtils.hasText(item.content())) {
            return 0;
        }
        List<Double> effectiveVec = vector;
        if (effectiveVec == null || effectiveVec.isEmpty()) {
            List<List<Double>> computed = computeEmbeddings(List.of(item.content()));
            if (computed == null || computed.isEmpty() || computed.getFirst() == null || computed.getFirst().isEmpty()) {
                throw new IllegalStateException("情景记忆重算向量为空");
            }
            effectiveVec = computed.getFirst();
        }
        return upsertSingle(userId, sourceSessionId, item, effectiveVec, embeddingModel());
    }

    /**
     * 写前双路初筛疑似重复或冲突的旧记忆（同用户、ACTIVE 且未过期）：
     * 1) 同城同实体名（防连锁酒店跨城误伤）；
     * 2) 向量余弦相似度 >= minSimilarity 的 Top-3（防实体名写法略有差异）。
     */
    public List<EpisodicMemoryRecord> findConflictCandidates(Long userId, String city, String entityName,
                                                             List<Double> vector, double minSimilarity,
                                                             int maxCandidates) {
        if (pgJdbc == null || userId == null || maxCandidates <= 0) {
            return List.of();
        }
        Map<Long, EpisodicMemoryRecord> merged = new LinkedHashMap<>();
        String normalizedCity = blankToNull(city);
        String normalizedEntity = blankToNull(entityName);
        if (normalizedEntity != null) {
            String byEntitySql = """
                    SELECT id, memory_type, city, entity_name, content, importance, polarity, updated_at, 1.0 AS final_score
                    FROM user_episodic_memory
                    WHERE user_id = ?
                      AND status = 'ACTIVE'
                      AND (expires_at IS NULL OR expires_at > NOW())
                      AND entity_name = ?
                      AND (?::varchar IS NULL OR city IS NULL OR city = ?)
                    ORDER BY updated_at DESC
                    LIMIT ?
                    """;
            for (EpisodicMemoryRecord row : pgJdbc.query(byEntitySql, this::mapRow,
                    userId, normalizedEntity, normalizedCity, normalizedCity, maxCandidates)) {
                if (row.id() != null) {
                    merged.putIfAbsent(row.id(), row);
                }
            }
        }
        if (vector != null && !vector.isEmpty() && merged.size() < maxCandidates) {
            String vec = IntentVectorMatcher.toVectorString(vector);
            String bySimSql = """
                    SELECT id, memory_type, city, entity_name, content, importance, polarity, updated_at,
                           (1 - (embedding <=> ?::vector)) AS final_score
                    FROM user_episodic_memory
                    WHERE user_id = ?
                      AND status = 'ACTIVE'
                      AND (expires_at IS NULL OR expires_at > NOW())
                      AND (1 - (embedding <=> ?::vector)) >= ?
                    ORDER BY embedding <=> ?::vector ASC
                    LIMIT 3
                    """;
            for (EpisodicMemoryRecord row : pgJdbc.query(bySimSql, this::mapRow,
                    vec, userId, vec, minSimilarity, vec)) {
                if (merged.size() >= maxCandidates) {
                    break;
                }
                if (row.id() != null) {
                    merged.putIfAbsent(row.id(), row);
                }
            }
        }
        return new ArrayList<>(merged.values());
    }

    public int touchUpdatedAt(Long userId, List<Long> ids) {
        if (pgJdbc == null || userId == null || ids == null || ids.isEmpty()) {
            return 0;
        }
        int updated = 0;
        for (Long id : ids) {
            if (id != null) {
                updated += pgJdbc.update("""
                        UPDATE user_episodic_memory SET updated_at = CURRENT_TIMESTAMP
                        WHERE id = ? AND user_id = ? AND status = 'ACTIVE'
                        """, id, userId);
            }
        }
        return updated;
    }

    public int markSuperseded(Long userId, List<Long> ids) {
        if (pgJdbc == null || userId == null || ids == null || ids.isEmpty()) {
            return 0;
        }
        int updated = 0;
        for (Long id : ids) {
            if (id != null) {
                updated += pgJdbc.update("""
                        UPDATE user_episodic_memory SET status = 'SUPERSEDED', updated_at = CURRENT_TIMESTAMP
                        WHERE id = ? AND user_id = ? AND status = 'ACTIVE'
                        """, id, userId);
            }
        }
        return updated;
    }

    private int upsertSingle(Long userId, String sourceSessionId,
                             EpisodicMemoryRecord item, List<Double> vector, String model) {
        Timestamp expiresAt = (item.ttlDays() != null && item.ttlDays() > 0)
                ? Timestamp.from(Instant.now().plus(item.ttlDays(), ChronoUnit.DAYS))
                : null;
        return pgJdbc.update(UPSERT_SQL,
                userId, item.memoryType(), blankToNull(item.city()),
                blankToNull(item.entityName()),
                item.content(), contentHash(item.content()), blankToNull(sourceSessionId),
                model, IntentVectorMatcher.toVectorString(vector),
                Math.clamp(item.importance(), 1, 5),
                EpisodicMemoryRecord.normalizePolarity(item.polarity()),
                expiresAt);
    }

    private String embeddingModel() {
        return StringUtils.hasText(pgProps.getEmbeddingModel())
                ? pgProps.getEmbeddingModel().trim() : "text-embedding-v4";
    }

    protected List<List<Double>> computeEmbeddings(List<String> texts) {
        String apiKey = (dashScopeProps != null && StringUtils.hasText(dashScopeProps.getApiKey()))
                ? dashScopeProps.getApiKey().trim()
                : System.getenv("DASHSCOPE_API_KEY");
        if (!StringUtils.hasText(apiKey)) {
            throw new IllegalStateException("缺少 DashScope API Key，无法计算情景记忆向量");
        }
        int dims = (pgProps.getDimensions() != null && pgProps.getDimensions() > 0) ?
                pgProps.getDimensions() : 1536;
        TextEmbeddingParam param = TextEmbeddingParam.builder()
                .apiKey(apiKey).model(embeddingModel()).dimension(dims).texts(texts).build();
        try {
            TextEmbeddingResult res = new TextEmbedding().call(param);
            if (res == null || res.getOutput() == null || res.getOutput().getEmbeddings() == null) {
                throw new IllegalStateException("DashScope 返回空向量: " + (res != null ? res.getMessage() : "null"));
            }
            return res.getOutput().getEmbeddings().stream()
                    .map(TextEmbeddingResultItem::getEmbedding).toList();
        } catch (Exception e) {
            throw new IllegalStateException("情景记忆向量化失败: " + e.getMessage(), e);
        }
    }

    static String contentHash(String content) {
        String normalized = content.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
        return DigestUtils.sha256Hex(normalized);
    }

    private static String blankToNull(String s) {
        return StringUtils.hasText(s) ? s.trim() : null;
    }


    public List<EpisodicMemoryRecord> search(Long userId,String query,String city, int topK){
        if (pgJdbc == null || userId == null || !StringUtils.hasText(query) || !memoryProps.isEpisodicEnabled()) {
            return List.of();
        }
        int limit = Math.clamp(topK > 0 ? topK : memoryProps.getEpisodicTopK(), 1, 5);
        List<List<Double>> vectors = computeEmbeddings(List.of(query.trim()));
        if (vectors == null || vectors.isEmpty() || vectors.getFirst() == null || vectors.getFirst().isEmpty()) {
            return List.of();
        }
        String vec = IntentVectorMatcher.toVectorString(vectors.getFirst());
        List<EpisodicMemoryRecord> hits = StringUtils.hasText(city)? queryScored(userId,vec,city.trim(),limit):List.of();
        if (hits.isEmpty()) {
            hits = queryScored(userId, vec, null, limit);
        }
        return hits;
    }

    private List<EpisodicMemoryRecord> queryScored(Long userId, String vec, String city, int limit) {
        double lambda = Math.max(0.0, memoryProps.getEpisodicDecayLambda());
        double minScore = memoryProps.getEpisodicMinScore();
        boolean byCity = StringUtils.hasText(city);
        String sql = """
                    SELECT id, memory_type, city, entity_name, content, importance, polarity, updated_at,
                           (0.75 * (1 - (embedding <=> ?::vector))
                            + 0.25 * EXP(-? * GREATEST(0, EXTRACT(EPOCH FROM (NOW() - updated_at)) / 86400.0))) AS
                            final_score
                    FROM user_episodic_memory
                    WHERE user_id = ?
                      AND status = 'ACTIVE'
                      AND (expires_at IS NULL OR expires_at > NOW())
                    """ + (byCity ? "  AND city = ?\n" : "") + """
                    ORDER BY final_score DESC
                    LIMIT ?
                    """;
        Object[] args = byCity
                ? new Object[]{vec, lambda, userId, city, limit}
                : new Object[]{vec, lambda, userId, limit};
        return pgJdbc.query(sql, this::mapRow, args).stream()
                .filter(r -> r.score() >= minScore)
                .toList();
    }
    private EpisodicMemoryRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new EpisodicMemoryRecord(
                rs.getLong("id"), rs.getString("memory_type"), rs.getString("city"),
                rs.getString("entity_name"), rs.getString("content"), rs.getInt("importance"),
                null, rs.getObject("updated_at", OffsetDateTime.class), rs.getDouble("final_score"),
                rs.getString("polarity"));
    }

    /** 确定性按城市及跨城通用实体直查活跃情景记忆（不调向量接口，零额外模型耗时）。 */
    public List<EpisodicMemoryRecord> listActiveByCity(Long userId, String city) {
        if (pgJdbc == null || userId == null || !StringUtils.hasText(city)
                || (memoryProps != null && !memoryProps.isEpisodicEnabled())) {
            return List.of();
        }
        String normalizedCity = normalizeCity(city);
        String sql = """
                SELECT id, memory_type, city, entity_name, content, importance, polarity, updated_at, 0.0 AS final_score
                FROM user_episodic_memory
                WHERE user_id = ?
                  AND status = 'ACTIVE'
                  AND (expires_at IS NULL OR expires_at > NOW())
                  AND (city = ? OR city IS NULL)
                  AND entity_name IS NOT NULL
                ORDER BY updated_at DESC
                LIMIT 50
                """;
        return pgJdbc.query(sql, this::mapRow, userId, normalizedCity);
    }

    private static String normalizeCity(String raw) {
        String trimmed = raw.trim();
        if (trimmed.length() > 2 && trimmed.endsWith("市")) {
            return trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    public List<EpisodicMemoryRecord> listRecentActive(Long userId, int limit) {
        if (pgJdbc == null || userId == null || limit <= 0) {
            return List.of();
        }
        String sql = """
                    SELECT id, memory_type, city, entity_name, content, importance, polarity, updated_at, 0.0 AS final_score
                    FROM user_episodic_memory
                    WHERE user_id = ? AND status = 'ACTIVE'
                      AND (expires_at IS NULL OR expires_at > NOW())
                    ORDER BY updated_at DESC
                    LIMIT ?
                    """;
        return pgJdbc.query(sql, this::mapRow, userId, limit);
    }

    public int softDeleteAll(Long userId) {
        if (pgJdbc == null || userId == null) {
            return 0;
        }
        return pgJdbc.update("""
                    UPDATE user_episodic_memory SET status = 'DELETED', updated_at = CURRENT_TIMESTAMP
                    WHERE user_id = ? AND status = 'ACTIVE'
                    """, userId);
    }

    public int softDeleteByKeyword(Long userId, String keyword) {
        if (pgJdbc == null || userId == null || !StringUtils.hasText(keyword)) {
            return 0;
        }
        String like = "%" + keyword.trim().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
        return pgJdbc.update("""
                    UPDATE user_episodic_memory SET status = 'DELETED', updated_at = CURRENT_TIMESTAMP
                    WHERE user_id = ? AND status = 'ACTIVE'
                      AND (city ILIKE ? ESCAPE '\\' OR entity_name ILIKE ? ESCAPE '\\' OR content ILIKE ? ESCAPE '\\')
                    """, userId, like, like, like);
    }

    public int markExpired() {
        if (pgJdbc == null) {
            return 0;
        }
        return pgJdbc.update("""
                    UPDATE user_episodic_memory SET status = 'EXPIRED', updated_at = CURRENT_TIMESTAMP
                    WHERE status = 'ACTIVE' AND expires_at IS NOT NULL AND expires_at <= NOW()
                    """);
    }
}
