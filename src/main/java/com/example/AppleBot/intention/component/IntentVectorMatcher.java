package com.example.AppleBot.intention.component;

import com.alibaba.dashscope.embeddings.TextEmbedding;
import com.alibaba.dashscope.embeddings.TextEmbeddingParam;
import com.alibaba.dashscope.embeddings.TextEmbeddingResult;
import com.alibaba.dashscope.embeddings.TextEmbeddingResultItem;
import com.alibaba.dashscope.exception.ApiException;
import com.alibaba.dashscope.exception.NoApiKeyException;
import com.example.AppleBot.config.ApplePgVectorProperties;
import com.example.AppleBot.entity.record.IntentRouteResult;
import com.example.AppleBot.enums.TravelIntentEnum;
import io.agentscope.spring.boot.dashscope.DashScopeProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.config.YamlMapFactoryBean;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.*;
import java.util.regex.Pattern;

/**
 * L2 向量语义意图匹配器
 * 1. 启动时幂等增量导入 intent-seed.yml 语料到 pgvector 向量库
 * 2. 运行时前置过滤指代/多意图，计算用户输入向量并做余弦相似度检索
 */
@Slf4j
@Component
public class IntentVectorMatcher implements ApplicationRunner {

    private static final Pattern TABLE_NAME_PATTERN = Pattern.compile("^[a-zA-Z0-9_]+$");
    private static final Pattern CONTEXT_OR_MULTI_INTENT_PATTERN =
            Pattern.compile("这个|那个|刚才|它|改成|上一单|并且|同时|顺便|以及|还有|先[\\s\\S]*再|然后|另外|能的话|批了就|先别|不是要|不要|不订|不用");

    private final DashScopeProperties dashScopeProperties;
    private final ApplePgVectorProperties props;
    private final JdbcTemplate pgvectorJdbcTemplate;
    private final Environment environment;

    // 单测便捷构造函数（不依赖 Environment）
    public IntentVectorMatcher(
            DashScopeProperties dashScopeProperties,
            ApplePgVectorProperties props,
            JdbcTemplate pgvectorJdbcTemplate) {
        this(dashScopeProperties, props, pgvectorJdbcTemplate, null);
    }

    // Spring 容器注入使用的主构造函数
    @Autowired
    public IntentVectorMatcher(
            @Autowired(required = false) DashScopeProperties dashScopeProperties,
            ApplePgVectorProperties props,
            @Autowired(required = false) @Qualifier("pgvectorJdbcTemplate") JdbcTemplate pgvectorJdbcTemplate,
            @Autowired(required = false) Environment environment) {
        this.dashScopeProperties = dashScopeProperties;
        this.props = props;
        this.pgvectorJdbcTemplate = pgvectorJdbcTemplate;
        this.environment = environment;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            syncSeedsIfNecessary();
        } catch (Exception e) {
            log.warn("pgvector 种子语料同步失败，不阻断应用启动: {}", e.getMessage(), e);
        }
    }

    /**
     * 语义匹配入口 (L2)
     */
    public Optional<IntentRouteResult> match(String userText) {
        if (!StringUtils.hasText(userText)) {
            return Optional.empty();
        }
        String trimmed = userText.trim();
        // 前置跳过：包含明显上下文指代或并列多意图，交给 L3 或改写层处理
        if (CONTEXT_OR_MULTI_INTENT_PATTERN.matcher(trimmed).find()) {
            return Optional.empty();
        }
        if (pgvectorJdbcTemplate == null || !isValidTableName(props.getTableName())) {
            return Optional.empty();
        }

        try {
            List<Double> vector = computeEmbedding(trimmed);
            String vectorStr = toVectorString(vector);
            String tableName = props.getTableName().trim();

            String sql = "SELECT intent_code, 1 - (embedding <=> ?::vector) AS score " +
                    "FROM " + tableName + " " +
                    "WHERE enabled = TRUE " +
                    "ORDER BY embedding <=> ?::vector " +
                    "LIMIT 1";

            List<ScoredIntent> results = pgvectorJdbcTemplate.query(sql, (rs, rowNum) ->
                            new ScoredIntent(rs.getString("intent_code"), rs.getDouble("score")),
                    vectorStr, vectorStr
            );

            if (results.isEmpty()) {
                return Optional.empty();
            }
            ScoredIntent top = results.getFirst();
            double threshold = resolveSimilarityThreshold();
            if (top.score() < threshold) {
                log.debug("L2 向量匹配相似度低于阈值: text={}, intent={}, score={}, threshold={}",
                        trimmed, top.intentCode(), top.score(), threshold);
                return Optional.empty();
            }

            TravelIntentEnum intent = TravelIntentEnum.valueOf(top.intentCode());
            log.info("意图路由命中 L2 向量检索: text={}, intent={}, score={}", trimmed, intent, top.score());
            return Optional.of(new IntentRouteResult(List.of(intent), IntentRouteResult.SOURCE_L2, trimmed));
        } catch (Exception e) {
            log.warn("L2 向量检索异常降级放行: text={}, error={}", userText, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 启动时幂等增量同步种子语料
     */
    private void syncSeedsIfNecessary() {
        String apiKey = resolveApiKey();
        if (!StringUtils.hasText(apiKey) || !StringUtils.hasText(props.getJdbcUrl()) || pgvectorJdbcTemplate == null) {
            log.warn("pgvector 未配置或缺少 DashScope API Key，跳过种子语料同步");
            return;
        }
        if (!isValidTableName(props.getTableName())) {
            log.warn("pgvector 表名无效或未配置: {}, 跳过种子语料同步", props.getTableName());
            return;
        }

        // 1. 解析 intent-seed.yml
        List<SeedItem> allSeeds = loadSeedItems();
        if (allSeeds.isEmpty()) {
            log.warn("未读取到任何意图种子语料，跳过初始化");
            return;
        }

        String tableName = props.getTableName().trim();
        String model = StringUtils.hasText(props.getEmbeddingModel()) ? props.getEmbeddingModel().trim() : "text-embedding-v4";

        // 2. 查当前模型已存在的 sample_text，避免重复消耗 token
        String queryExistingSql = "SELECT sample_text FROM " + tableName + " WHERE embedding_model = ?";
        Set<String> existingTexts = new HashSet<>(pgvectorJdbcTemplate.queryForList(queryExistingSql, String.class, model));

        List<SeedItem> missingSeeds = allSeeds.stream()
                .filter(s -> !existingTexts.contains(s.sampleText()))
                .toList();

        if (missingSeeds.isEmpty()) {
            log.info("pgvector 种子语料已全部向量化入库 (model={}, count={})，跳过同步", model, existingTexts.size());
            return;
        }

        log.info("发现 {} 条新种子语料需向量化写入 pgvector (model={})...", missingSeeds.size(), model);

        // 3. 分批调用 TextEmbedding 写入
        String insertSql = "INSERT INTO " + tableName + " (intent_code, sample_text, embedding_model, embedding) " +
                "VALUES (?, ?, ?, ?::vector) " +
                "ON CONFLICT (intent_code, sample_text) DO UPDATE " +
                "  SET embedding_model = EXCLUDED.embedding_model, " +
                "      embedding = EXCLUDED.embedding, " +
                "      updated_at = CURRENT_TIMESTAMP";

        int batchSize = 10;
        for (int i = 0; i < missingSeeds.size(); i += batchSize) {
            List<SeedItem> batch = missingSeeds.subList(i, Math.min(i + batchSize, missingSeeds.size()));
            List<String> texts = batch.stream().map(SeedItem::sampleText).toList();
            List<List<Double>> embeddings = computeEmbeddings(texts);
            for (int j = 0; j < batch.size(); j++) {
                SeedItem item = batch.get(j);
                String vectorStr = toVectorString(embeddings.get(j));
                pgvectorJdbcTemplate.update(insertSql, item.intentCode(), item.sampleText(), model, vectorStr);
            }
        }
        log.info("pgvector 种子语料同步完成，本次新增写入 {} 条", missingSeeds.size());
    }

    @SuppressWarnings("unchecked")
    private List<SeedItem> loadSeedItems() {
        List<SeedItem> result = new ArrayList<>();

        // 1. 优先尝试从 Nacos / Spring Environment 读取 seeds 属性
        if (environment != null) {
            try {
                var bindResult = Binder.get(environment)
                        .bind("seeds", Bindable.listOf(SeedGroup.class));
                if (bindResult.isBound() && bindResult.get() != null && !bindResult.get().isEmpty()) {
                    log.info("从 Nacos / Spring 配置中成功读取到 {} 组意图种子语料", bindResult.get().size());
                    for (SeedGroup group : bindResult.get()) {
                        String intent = group.getIntent();
                        List<String> examples = group.getExamples();
                        if (StringUtils.hasText(intent) && examples != null) {
                            for (String ex : examples) {
                                if (StringUtils.hasText(ex)) {
                                    result.add(new SeedItem(intent.trim(), ex.trim()));
                                }
                            }
                        }
                    }
                    if (!result.isEmpty()) {
                        return result;
                    }
                }
            } catch (Exception e) {
                log.warn("从 Nacos / Spring Environment 解析 seeds 失败，降级本地: {}", e.getMessage());
            }
        }

        // 2. 兜底读取本地 classpath:intent/intent-seed.yml
        try {
            ClassPathResource resource = new ClassPathResource("intent/intent-seed.yml");
            if (resource.exists()) {
                YamlMapFactoryBean factory = new YamlMapFactoryBean();
                factory.setResources(resource);
                Map<String, Object> root = factory.getObject();
                if (root != null && root.containsKey("seeds")) {
                    List<Map<String, Object>> seedGroups = (List<Map<String, Object>>) root.get("seeds");
                    if (seedGroups != null) {
                        for (Map<String, Object> group : seedGroups) {
                            String intent = (String) group.get("intent");
                            List<String> examples = (List<String>) group.get("examples");
                            if (StringUtils.hasText(intent) && examples != null) {
                                for (String ex : examples) {
                                    if (StringUtils.hasText(ex)) {
                                        result.add(new SeedItem(intent.trim(), ex.trim()));
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.warn("读取本地 intent-seed.yml 失败: {}", e.getMessage());
        }
        return result;
    }

    /**
     * 单条文本计算向量
     */
    protected List<Double> computeEmbedding(String text) {
        List<List<Double>> list = computeEmbeddings(List.of(text));
        if (list == null || list.isEmpty()) {
            throw new IllegalStateException("Empty embedding returned for text: " + text);
        }
        return list.getFirst();
    }

    /**
     * 批量计算文本向量，支持单元测试重写/Mock
     */
    protected List<List<Double>> computeEmbeddings(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }
        String apiKey = resolveApiKey();
        if (!StringUtils.hasText(apiKey)) {
            throw new IllegalStateException("DashScope API Key is not configured (checked DashScopeProperties and DASHSCOPE_API_KEY)");
        }
        String model = StringUtils.hasText(props.getEmbeddingModel()) ? props.getEmbeddingModel().trim() : "text-embedding-v4";
        int dimension = resolveDimensions();

        TextEmbeddingParam param = TextEmbeddingParam.builder()
                .apiKey(apiKey)
                .model(model)
                .dimension(dimension)
                .texts(texts)
                .build();

        try {
            TextEmbedding textEmbedding = new TextEmbedding();
            TextEmbeddingResult result = textEmbedding.call(param);
            if (result == null || result.getOutput() == null || result.getOutput().getEmbeddings() == null) {
                throw new IllegalStateException("TextEmbedding returned empty output: " + (result != null ? result.getMessage() : "null"));
            }
            return result.getOutput().getEmbeddings().stream()
                    .map(TextEmbeddingResultItem::getEmbedding)
                    .toList();
        } catch (ApiException | NoApiKeyException e) {
            throw new RuntimeException("Failed to compute embeddings via DashScope: " + e.getMessage(), e);
        }
    }

    private String resolveApiKey() {
        if (dashScopeProperties != null && StringUtils.hasText(dashScopeProperties.getApiKey())) {
            return dashScopeProperties.getApiKey().trim();
        }
        String envKey = System.getenv("DASHSCOPE_API_KEY");
        if (StringUtils.hasText(envKey)) {
            return envKey.trim();
        }
        return null;
    }

    private int resolveDimensions() {
        return props.getDimensions() != null && props.getDimensions() > 0 ? props.getDimensions() : 1536;
    }

    private double resolveSimilarityThreshold() {
        return props.getSimilarityThreshold() != null ? props.getSimilarityThreshold() : 0.8;
    }

    private boolean isValidTableName(String tableName) {
        return StringUtils.hasText(tableName) && TABLE_NAME_PATTERN.matcher(tableName.trim()).matches();
    }

    public static String toVectorString(List<Double> embedding) {
        if (embedding == null || embedding.isEmpty()) {
            return "[]";
        }
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < embedding.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(embedding.get(i));
        }
        sb.append(']');
        return sb.toString();
    }

    public static class SeedGroup {
        private String intent;
        private String desc;
        private List<String> examples;
        public String getIntent() { return intent; }
        public void setIntent(String intent) { this.intent = intent; }
        public String getDesc() { return desc; }
        public void setDesc(String desc) { this.desc = desc; }
        public List<String> getExamples() { return examples; }
        public void setExamples(List<String> examples) { this.examples = examples; }
    }

    private record SeedItem(String intentCode, String sampleText) {}

    private record ScoredIntent(String intentCode, double score) {}
}
