package com.example.AppleBot.tools.planner;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.example.AppleBot.entity.pojo.TravelBookingOrder;
import com.example.AppleBot.entity.pojo.TravelItineraryPlan;
import com.example.AppleBot.entity.pojo.TravelOrder;
import com.example.AppleBot.entity.pojo.UserAccount;
import com.example.AppleBot.entity.record.EpisodicMemoryRecord;
import com.example.AppleBot.entity.record.SubagentSpec;
import com.example.AppleBot.entity.vo.TravelOrderRespVO;
import com.example.AppleBot.enums.FeishuRedisKey;
import com.example.AppleBot.enums.ItineraryPlanReviewStatus;
import com.example.AppleBot.enums.TravelOrderStatus;
import com.example.AppleBot.mapper.TravelBookingOrderMapper;
import com.example.AppleBot.mapper.TravelItineraryPlanMapper;
import com.example.AppleBot.mapper.TravelOrderMapper;
import com.example.AppleBot.mapper.UserAccountMapper;
import com.example.AppleBot.memory.EpisodicMemoryStore;
import com.example.AppleBot.service.TravelItineraryPlanService;
import com.example.AppleBot.tools.ItineraryPlanTools;
import com.example.AppleBot.tools.TravelBookingTools;
import com.example.AppleBot.tools.middleware.travelHook.McpQueryGuardSupport;
import com.example.AppleBot.tools.planner.model.SearchCandidateBundle;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.agentscope.harness.agent.HarnessAgent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.time.LocalDate;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 确定性行程规划引擎真实环境联调测试（Spring Boot + Nacos + MySQL + PostgreSQL + Redisson + 真实 MCP/LLM）。
 *
 * <p>手动执行：
 * <pre>
 * mvn test -Dtest=DeterministicPlannerLiveE2ETest
 * </pre>
 */
@Tag("live-llm")
@SpringBootTest
class DeterministicPlannerLiveE2ETest {

    private static final String TEST_EMP_NO = "E_PLANNER_E2E";
    private static final String TEST_ORDER_NO = "TRV-PLANNER-LIVE-001";
    private static final String TEST_SOURCE_SESSION = "e2e-planner-live-pg";

    @Autowired
    private TravelSearchFacade travelSearchFacade;

    @Autowired
    private SearchCandidateStore searchCandidateStore;

    @Autowired
    private SearchResultConverter searchResultConverter;

    @Autowired
    private ItineraryPlannerEngine itineraryPlannerEngine;

    @Autowired
    private ItineraryPlanTools itineraryPlanTools;

    @Autowired
    private TravelBookingTools travelBookingTools;

    @Autowired
    private TravelItineraryPlanService travelItineraryPlanService;

    @Autowired
    private EpisodicMemoryStore episodicMemoryStore;

    @Autowired(required = false)
    @Qualifier("pgvectorJdbcTemplate")
    private JdbcTemplate pgJdbc;

    @Autowired(required = false)
    @Qualifier("train12306McpClient")
    private McpClientWrapper trainMcpClient;

    @Autowired(required = false)
    @Qualifier("flightMcpClient")
    private McpClientWrapper flightMcpClient;

    @Autowired(required = false)
    @Qualifier("staysMcpClient")
    private McpClientWrapper staysMcpClient;

    @Autowired
    @Qualifier("itineraryPlanSubAgent")
    private SubagentSpec itineraryPlanSubAgent;

    @Autowired
    private UserAccountMapper userAccountMapper;

    @Autowired
    private TravelOrderMapper travelOrderMapper;

    @Autowired
    private TravelItineraryPlanMapper travelItineraryPlanMapper;

    @Autowired
    private TravelBookingOrderMapper travelBookingOrderMapper;

    @Autowired
    private RedissonClient redissonClient;

    private Long testUserId;

    @BeforeEach
    void setUp() {
        testUserId = ensureTestUserId();
        cleanupTestData(testUserId);
    }

    @AfterEach
    void tearDown() {
        if (testUserId != null) {
            cleanupTestData(testUserId);
        }
    }

    @Test
    @DisplayName("真实调用-1：直连 MCP/MySQL/PG/Redis 完成查数、避坑记忆检索、规划落库、选定与预订交棒")
    void liveMcpDbRedisEndToEnd() {
        LocalDate start = LocalDate.now(McpQueryGuardSupport.CHINA_ZONE).plusDays(3);
        LocalDate end = start.plusDays(2);
        seedApprovedOrder(testUserId, start, end);

        System.out.println("=== [MCP Bean 装配状态] ===");
        System.out.println("train12306McpClient=" + (trainMcpClient != null)
                + ", flightMcpClient=" + (flightMcpClient != null)
                + ", staysMcpClient=" + (staysMcpClient != null));

        // 1. 探测真实 MCP 原始返回片段与转换结果
        inspectRawMcpSamples(start, end);

        // 2. 验证 PostgreSQL user_episodic_memory.polarity 读写与 listActiveByCity
        if (pgJdbc != null) {
            String zeroVec = "[" + String.join(",", Collections.nCopies(1536, "0.001")) + "]";
            pgJdbc.update("""
                    INSERT INTO user_episodic_memory
                        (user_id, memory_type, city, entity_name, content, content_hash,
                         source_session_id, embedding_model, embedding, importance, polarity, status)
                    VALUES (?, 'EPISODIC', '上海', '上海测试避坑酒店', '临街太吵需避坑', ?, ?, 'text-embedding-v4', ?::vector, 5, 'AVOID', 'ACTIVE')
                    ON CONFLICT (user_id, content_hash) DO UPDATE SET status = 'ACTIVE', polarity = 'AVOID'
                    """,
                    testUserId, "e2e-hash-" + testUserId, TEST_SOURCE_SESSION, zeroVec);
            List<EpisodicMemoryRecord> cityMemories = episodicMemoryStore.listActiveByCity(testUserId, "上海市");
            System.out.println("=== [PG 情景记忆直查结果] count=" + cityMemories.size() + " -> " + cityMemories);
            assertFalse(cityMemories.isEmpty(), "PostgreSQL listActiveByCity 应查出刚写入的 AVOID 记忆");
            assertTrue(cityMemories.stream().anyMatch(m -> "AVOID".equals(m.polarity())));
        }

        // 3. 验证真实 TravelSearchFacade -> Redis 缓存 -> ItineraryPlannerEngine -> MySQL 落库
        TravelOrderRespVO orderVo = TravelOrderRespVO.builder()
                .orderNo(TEST_ORDER_NO)
                .userId(testUserId)
                .empNo(TEST_EMP_NO)
                .originCity("北京")
                .destCity("上海")
                .startDate(start)
                .endDate(end)
                .status(TravelOrderStatus.APPROVED.getCode())
                .build();

        SearchCandidateBundle bundle = travelSearchFacade.searchCandidates(
                String.valueOf(testUserId), orderVo, "ANY", "静安区", true);
        System.out.println("=== [TravelSearchFacade 真实聚合] ===");
        System.out.println("outbound=" + bundle.outbound().size()
                + ", inbound=" + bundle.inbound().size()
                + ", hotels=" + bundle.hotels().size()
                + ", notes=" + bundle.degradationNotes());
        bundle.outbound().stream().limit(3).forEach(t -> System.out.println("  OUT: " + t));
        bundle.hotels().stream().limit(3).forEach(h -> System.out.println("  HTL: " + h));

        RuntimeContext ctx = RuntimeContext.builder()
                .userId(String.valueOf(testUserId))
                .sessionId("live-planner-session")
                .build();
        String planReply = itineraryPlanTools.planItineraryOptionsTool(ctx, TEST_ORDER_NO, "ANY", "静安区", 3, false);
        System.out.println("=== [plan_itinerary_options_tool 返回] ===\n" + planReply);
        assertNotNull(planReply);

        List<TravelItineraryPlan> dbPlans = travelItineraryPlanService.listPlansByOrder(
                String.valueOf(testUserId), TEST_ORDER_NO);
        System.out.println("=== [MySQL 落库方案数] === " + dbPlans.size());

        TravelItineraryPlan firstPassed = dbPlans.stream()
                .filter(p -> ItineraryPlanReviewStatus.PASSED.matches(p.getReviewStatus()))
                .findFirst()
                .orElse(null);

        if (firstPassed != null) {
            assertTrue(StringUtils.hasText(firstPassed.getPlanDetailJson()), "结构化明细 JSON 不得为空");
            String selectReply = itineraryPlanTools.selectItineraryPlanTool(ctx, firstPassed.getPlanNo());
            System.out.println("=== [select_itinerary_plan_tool 返回] ===\n" + selectReply);
            assertTrue(selectReply.contains("已选定行程方案"));

            String handoffReply = travelBookingTools.loadSelectedItineraryPlanTool(ctx, TEST_ORDER_NO, null);
            System.out.println("=== [load_selected_itinerary_plan_tool 交棒输出] ===\n" + handoffReply);
            assertTrue(handoffReply.contains("已读取选定方案"));
        } else {
            System.out.println("提示：当前环境实时候选未产生成组 PASSED 方案（可能部分 MCP 未启用或全超标），已跳过选定交棒断言");
        }
    }

    @Test
    @DisplayName("真实调用-2：planTravelAgent 通过真实大模型调度 plan_itinerary_options_tool")
    void livePlanTravelAgentWithLlm() {
        LocalDate start = LocalDate.now(McpQueryGuardSupport.CHINA_ZONE).plusDays(4);
        LocalDate end = start.plusDays(1);
        seedApprovedOrder(testUserId, start, end);

        HarnessAgent planAgent = (HarnessAgent) itineraryPlanSubAgent.factory().apply("live-llm-plan-session");
        RuntimeContext ctx = RuntimeContext.builder()
                .userId(String.valueOf(testUserId))
                .sessionId("live-llm-plan-session")
                .build();
        String prompt = "请基于差旅单 " + TEST_ORDER_NO + "（北京到上海，" + start + "至" + end
                + "）调用工具生成候选行程方案并汇总给我，暂不要锁定选定也不要弹窗提问。";

        StringBuilder deltaText = new StringBuilder();
        StringBuilder finalText = new StringBuilder();
        List<AgentEvent> events = planAgent.streamEvents(
                        List.of(Msg.builder().role(MsgRole.USER).textContent(prompt).build()), ctx)
                .doOnNext(ev -> {
                    if (ev instanceof TextBlockDeltaEvent d && StringUtils.hasText(d.getDelta())) {
                        deltaText.append(d.getDelta());
                    } else if (ev instanceof ToolResultEndEvent tr) {
                        System.out.println("[ToolEvent] " + tr.getToolCallName() + " state=" + tr.getState());
                    } else if (ev instanceof AgentResultEvent ar && ar.getResult() != null) {
                        String t = ar.getResult().getTextContent();
                        if (StringUtils.hasText(t)) {
                            finalText.append(t);
                        }
                    }
                })
                .collectList()
                .block(Duration.ofSeconds(120));
        assertNotNull(events);
        String text = !finalText.isEmpty() ? finalText.toString() : deltaText.toString();
        System.out.println("=== [planTravelAgent 真实模型回复] ===\n" + text);
        assertTrue(StringUtils.hasText(text));
    }

    private void inspectRawMcpSamples(LocalDate start, LocalDate end) {
        if (trainMcpClient != null) {
            try {
                if (!trainMcpClient.isInitialized()) {
                    trainMcpClient.initialize().block(Duration.ofSeconds(15));
                }
                var res = trainMcpClient.callTool("get-tickets",
                        Map.of("fromStation", "BJP", "toStation", "SHH", "date", start.toString()))
                        .block(Duration.ofSeconds(15));
                String text = searchResultConverter.extractText(res);
                System.out.println("[RAW 12306 len=" + text.length() + "] "
                        + text.substring(0, Math.min(text.length(), 400)));
            } catch (Exception e) {
                System.out.println("[RAW 12306 ERROR] " + e.getMessage());
            }
        }
        if (flightMcpClient != null) {
            try {
                if (!flightMcpClient.isInitialized()) {
                    flightMcpClient.initialize().block(Duration.ofSeconds(15));
                }
                var res = flightMcpClient.callTool("search_flights",
                        Map.of("origin", "PEK,PKX", "destination", "SHA,PVG",
                                "departure_date", start.toString(), "cabin_class", "ECONOMY", "currency", "CNY"))
                        .block(Duration.ofSeconds(20));
                String text = searchResultConverter.extractText(res);
                System.out.println("[RAW FLI len=" + text.length() + "] "
                        + text.substring(0, Math.min(text.length(), 400)));
            } catch (Exception e) {
                System.out.println("[RAW FLI ERROR] " + e.getMessage());
            }
        }
        if (staysMcpClient != null) {
            try {
                if (!staysMcpClient.isInitialized()) {
                    staysMcpClient.initialize().block(Duration.ofSeconds(15));
                }
                var res = staysMcpClient.callTool("search_hotels",
                        Map.of("query", "上海 静安区", "currency", "CNY", "property_type", "HOTELS",
                                "adults", 1, "check_in", start.toString(), "check_out", end.toString(),
                                "sort_by", "LOWEST_PRICE"))
                        .block(Duration.ofSeconds(45));
                String text = searchResultConverter.extractText(res);
                System.out.println("[RAW STAYS len=" + text.length() + "] "
                        + text.substring(0, Math.min(text.length(), 400)));
            } catch (Exception e) {
                System.out.println("[RAW STAYS ERROR] " + e.getMessage());
            }
        }
    }

    private Long ensureTestUserId() {
        UserAccount existing = userAccountMapper.selectOne(
                Wrappers.<UserAccount>lambdaQuery().eq(UserAccount::getEmpNo, TEST_EMP_NO));
        if (existing != null) {
            if (!Integer.valueOf(1).equals(existing.getStatus())) {
                existing.setStatus(1);
                userAccountMapper.updateById(existing);
            }
            return existing.getUserId();
        }
        UserAccount created = UserAccount.builder()
                .empNo(TEST_EMP_NO)
                .name("确定性规划E2E账号")
                .status(1)
                .build();
        userAccountMapper.insert(created);
        return created.getUserId();
    }

    private void seedApprovedOrder(Long userId, LocalDate start, LocalDate end) {
        TravelOrder order = TravelOrder.builder()
                .orderNo(TEST_ORDER_NO)
                .userId(userId)
                .empNo(TEST_EMP_NO)
                .originCity("北京")
                .destCity("上海")
                .startDate(start)
                .endDate(end)
                .reason("确定性规划引擎实测")
                .status(TravelOrderStatus.APPROVED.getCode())
                .build();
        travelOrderMapper.insert(order);
    }

    private void cleanupTestData(Long userId) {
        travelBookingOrderMapper.delete(Wrappers.<TravelBookingOrder>lambdaQuery()
                .eq(TravelBookingOrder::getUserId, userId));
        travelItineraryPlanMapper.delete(Wrappers.<TravelItineraryPlan>lambdaQuery()
                .eq(TravelItineraryPlan::getUserId, userId));
        travelOrderMapper.delete(Wrappers.<TravelOrder>lambdaQuery()
                .eq(TravelOrder::getUserId, userId));
        if (pgJdbc != null) {
            pgJdbc.update("DELETE FROM user_episodic_memory WHERE user_id = ? AND source_session_id = ?",
                    userId, TEST_SOURCE_SESSION);
        }
        try {
            redissonClient.getKeys().deleteByPattern(
                    FeishuRedisKey.PLANNER_CANDIDATES.key(userId + ":*"));
            redissonClient.getBucket(FeishuRedisKey.STM_WORK_STATE.key("live-planner-session"),
                    StringCodec.INSTANCE).delete();
        } catch (Exception ignored) {
        }
    }
}
