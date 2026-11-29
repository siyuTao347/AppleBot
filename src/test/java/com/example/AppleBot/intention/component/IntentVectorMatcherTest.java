package com.example.AppleBot.intention.component;

import com.example.AppleBot.config.ApplePgVectorProperties;
import com.example.AppleBot.entity.record.IntentRouteResult;
import com.example.AppleBot.enums.TravelIntentEnum;
import io.agentscope.spring.boot.dashscope.DashScopeProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class IntentVectorMatcherTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    private ApplePgVectorProperties props;
    private DashScopeProperties dashScopeProperties;

    @BeforeEach
    void setUp() {
        props = new ApplePgVectorProperties();
        props.setTableName("apple_bot_intention");
        props.setJdbcUrl("jdbc:postgresql://100.121.74.115:5432/apple_bot");
        props.setUsername("root");
        props.setPassword("root");
        props.setDimensions(1536);
        props.setEmbeddingModel("text-embedding-v4");
        props.setSimilarityThreshold(0.78);

        dashScopeProperties = new DashScopeProperties();
        dashScopeProperties.setApiKey("test-key");
    }

    @Test
    @DisplayName("分支 1：相似度 >= 0.78 时命中并返回 SOURCE_L2")
    void test1_match_scoreAboveThreshold_shouldReturnSourceL2() {
        // 重写 computeEmbedding，Mock 本地向量计算（不联网）
        IntentVectorMatcher matcher = new IntentVectorMatcher(dashScopeProperties, props, jdbcTemplate) {
            @Override
            protected List<Double> computeEmbedding(String text) {
                return List.of(0.12, -0.34, 0.56);
            }
        };

        // Mock 数据库返回相似度 0.85 (>= 0.78)
        when(jdbcTemplate.query(anyString(), any(RowMapper.class), any(), any()))
                .thenAnswer(invocation -> {
                    RowMapper<?> mapper = invocation.getArgument(1);
                    var rs = mock(java.sql.ResultSet.class);
                    when(rs.getString("intent_code")).thenReturn("TRAVEL_APPLY");
                    when(rs.getDouble("score")).thenReturn(0.85);
                    return List.of(mapper.mapRow(rs, 0));
                });

        Optional<IntentRouteResult> resultOpt = matcher.match("帮我申请下周去北京出差");

        assertTrue(resultOpt.isPresent(), "相似度 0.85 >= 0.78 应当命中");
        IntentRouteResult result = resultOpt.get();
        assertEquals(IntentRouteResult.SOURCE_L2, result.source());
        assertEquals(List.of(TravelIntentEnum.TRAVEL_APPLY), result.intents());
        assertEquals("帮我申请下周去北京出差", result.rewrittenQuery());
    }

    @Test
    @DisplayName("分支 2：相似度 < 0.78 时未达标，返回 Optional.empty()")
    void test2_match_scoreBelowThreshold_shouldReturnEmpty() {
        IntentVectorMatcher matcher = new IntentVectorMatcher(dashScopeProperties, props, jdbcTemplate) {
            @Override
            protected List<Double> computeEmbedding(String text) {
                return List.of(0.01, 0.02, 0.03);
            }
        };

        // Mock 数据库返回相似度 0.72 (< 0.78)
        when(jdbcTemplate.query(anyString(), any(RowMapper.class), any(), any()))
                .thenAnswer(invocation -> {
                    RowMapper<?> mapper = invocation.getArgument(1);
                    var rs = mock(java.sql.ResultSet.class);
                    when(rs.getString("intent_code")).thenReturn("TRAVEL_APPLY");
                    when(rs.getDouble("score")).thenReturn(0.72);
                    return List.of(mapper.mapRow(rs, 0));
                });

        Optional<IntentRouteResult> resultOpt = matcher.match("今天天气不错我想出去散步");

        assertTrue(resultOpt.isEmpty(), "相似度 0.72 < 0.78 应当返回 empty 放行给后续处理");
    }

    @Test
    @DisplayName("分支 3：包含指代词或“并且/顺便”多意图词时，前置跳过直接不查库")
    void test3_match_contextOrMultiIntentKeywords_shouldSkipWithoutDbQuery() {
        IntentVectorMatcher matcher = new IntentVectorMatcher(dashScopeProperties, props, jdbcTemplate);

        // 指代词：这个、那个、刚才、它、改成、上一单
        assertTrue(matcher.match("把这个改成明天出发").isEmpty());
        assertTrue(matcher.match("刚才那个差旅单审批过了吗").isEmpty());
        assertTrue(matcher.match("把上一单取消掉").isEmpty());

        // 并列多意图词：并且、顺便、同时、以及、还有
        assertTrue(matcher.match("帮我订票并且查一下附近的酒店").isEmpty());
        assertTrue(matcher.match("我要申请出差顺便看下住宿标准").isEmpty());
        assertTrue(matcher.match("同时把酒店也帮我订好").isEmpty());

        // 验证绝对没有发生任何数据库查询
        verifyNoInteractions(jdbcTemplate);
    }

    @Test
    @DisplayName("分支 4：数据库或网络查询异常时，安全降级返回 Optional.empty() 不抛异常")
    void test4_match_queryException_shouldSafelyFallbackToEmpty() {
        IntentVectorMatcher matcher = new IntentVectorMatcher(dashScopeProperties, props, jdbcTemplate) {
            @Override
            protected List<Double> computeEmbedding(String text) {
                return List.of(0.1, 0.2, 0.3);
            }
        };

        // 模拟 PostgreSQL 连不上、超时或 SQL 报错
        when(jdbcTemplate.query(anyString(), any(RowMapper.class), any(), any()))
                .thenThrow(new DataAccessResourceFailureException("PostgreSQL 连接断开或超时"));

        // 执行时应被内部 try-catch 吞下并打 warn 日志，安全返回 Optional.empty()
        assertDoesNotThrow(() -> {
            Optional<IntentRouteResult> result = matcher.match("帮我预订去上海的机票");
            assertTrue(result.isEmpty(), "出现数据库异常时应安全降级返回 empty");
        });
    }

    @Test
    @DisplayName("分支 5：验证优先从 Spring Environment / Nacos 中读取 seeds 语料")
    void test5_loadSeedsFromEnvironment() {
        var env = new org.springframework.mock.env.MockEnvironment();
        env.setProperty("seeds[0].intent", "TRAVEL_APPLY");
        env.setProperty("seeds[0].examples[0]", "来自Nacos的测试问法1");
        env.setProperty("seeds[0].examples[1]", "来自Nacos的测试问法2");

        // 将 mock jdbcTemplate 的已有数据设为空，触发入库更新
        when(jdbcTemplate.queryForList(anyString(), eq(String.class), anyString()))
                .thenReturn(List.of());

        IntentVectorMatcher matcher = new IntentVectorMatcher(dashScopeProperties, props, jdbcTemplate, env) {
            @Override
            protected List<List<Double>> computeEmbeddings(List<String> texts) {
                return texts.stream().map(t -> List.of(0.1, 0.2, 0.3)).toList();
            }
        };

        // 执行同步
        matcher.run(null);

        // 验证写入了来自 Nacos Environment 的 2 条问法
        verify(jdbcTemplate, times(2)).update(anyString(), eq("TRAVEL_APPLY"), anyString(), eq("text-embedding-v4"), anyString());
    }

    @Test
    @DisplayName("联调测试：直连真实 pgvector 库进行种子同步与向量检索")
    void test_realDatabase_integration() {
        var ds = new com.zaxxer.hikari.HikariDataSource();
        ds.setJdbcUrl(props.getJdbcUrl());
        ds.setUsername(props.getUsername());
        ds.setPassword(props.getPassword());
        var realJdbc = new JdbcTemplate(ds);

        // 打印当前连接的数据库、用户、模式以及表详情
        realJdbc.query("SELECT current_database() AS db, current_user AS usr, current_schema() AS sch", rs -> {
            System.out.println(">>> [DB INFO] 当前连接数据库: " + rs.getString("db") + ", 用户: " + rs.getString("usr") + ", 模式(schema): " + rs.getString("sch"));
        });
        Integer totalCount = realJdbc.queryForObject("SELECT count(*) FROM apple_bot_intention", Integer.class);
        System.out.println(">>> [DB INFO] apple_bot_intention 表当前真实记录数: " + totalCount);
        realJdbc.query("SELECT id, intent_code, sample_text, created_at FROM apple_bot_intention ORDER BY id LIMIT 3", rs -> {
            System.out.println(">>> [SAMPLE ROW] id=" + rs.getLong("id") + ", intent=" + rs.getString("intent_code") + ", text=" + rs.getString("sample_text") + ", created_at=" + rs.getTimestamp("created_at"));
        });

        // 若环境变量无 key，尝试从 Nacos 读取 agentscope.dashscope.api-key
        String realKey = System.getenv("DASHSCOPE_API_KEY");
        if (!org.springframework.util.StringUtils.hasText(realKey)) {
            try {
                var url = java.net.URI.create("http://100.121.74.115:8848/nacos/v1/cs/configs?dataId=AppleBot.yaml&group=DEFAULT_GROUP&tenant=d5f99c3e-24d7-43b9-958c-130bb9c5e7c1").toURL();
                try (var is = url.openStream()) {
                    String content = new String(is.readAllBytes());
                    var yamlFactory = new org.springframework.beans.factory.config.YamlMapFactoryBean();
                    yamlFactory.setResources(new org.springframework.core.io.ByteArrayResource(content.getBytes()));
                    java.util.Map<String, Object> map = yamlFactory.getObject();
                    if (map != null && map.get("agentscope") instanceof java.util.Map<?, ?> asMap && asMap.get("dashscope") instanceof java.util.Map<?, ?> dsMap) {
                        realKey = (String) dsMap.get("api-key");
                    }
                }
            } catch (Exception ignored) {}
        }
        if (org.springframework.util.StringUtils.hasText(realKey)) {
            dashScopeProperties.setApiKey(realKey);
        }

        IntentVectorMatcher realMatcher = new IntentVectorMatcher(dashScopeProperties, props, realJdbc);
        realMatcher.run(null); // 执行真实种子语料同步

        Optional<IntentRouteResult> result = realMatcher.match("帮我申请下周去北京出差");
        System.out.println(">>> 真实库检索结果: " + result);
        ds.close();
        assertTrue(result.isPresent(), "真实环境检索 '帮我申请下周去北京出差' 应当成功命中");
        assertEquals(TravelIntentEnum.TRAVEL_APPLY, result.get().intents().getFirst());
    }
}
