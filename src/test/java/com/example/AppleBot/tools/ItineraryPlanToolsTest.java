package com.example.AppleBot.tools;

import com.example.AppleBot.channels.FeiShuChannel;
import com.example.AppleBot.entity.pojo.TravelItineraryPlan;
import com.example.AppleBot.entity.record.EpisodicMemoryRecord;
import com.example.AppleBot.entity.vo.TravelOrderRespVO;
import com.example.AppleBot.enums.ItineraryPlanReviewStatus;
import com.example.AppleBot.enums.PricingMode;
import com.example.AppleBot.enums.TravelOrderStatus;
import com.example.AppleBot.memory.EpisodicMemoryStore;
import com.example.AppleBot.service.TravelItineraryPlanService;
import com.example.AppleBot.service.TravelOrderService;
import com.example.AppleBot.tools.middleware.travelHook.McpQueryGuardSupport;
import com.example.AppleBot.tools.planner.ItineraryPlannerEngine;
import com.example.AppleBot.tools.planner.TravelSearchFacade;
import com.example.AppleBot.tools.planner.model.ItineraryPlanDetail;
import com.example.AppleBot.tools.planner.model.SearchCandidateBundle;
import com.example.AppleBot.tools.policy.TravelPolicy;
import com.example.AppleBot.tools.review.ObjectiveReviewEngine;
import com.example.AppleBot.tools.spi.TravelPolicyProvider;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.redisson.api.RBucket;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ItineraryPlanToolsTest {

    @Mock
    private TravelItineraryPlanService planService;

    @Mock
    private TravelOrderService orderService;

    @Mock
    private Model model;

    private final ObjectiveReviewEngine objectiveReviewEngine = new ObjectiveReviewEngine();

    @Test
    @DisplayName("保存方案：校验用户身份、解析金额并提示后续审核")
    void saveAndSelectAndQuery_withTenantContext() {
        ItineraryPlanTools tools = new ItineraryPlanTools(
                planService, orderService, objectiveReviewEngine, null);

        // 缺少 RuntimeContext.userId 直接拦截
        assertTrue(tools.saveItineraryPlanTool(RuntimeContext.empty(), "TRV-1", "高铁+酒店", "1500")
                .contains("无法识别当前用户身份"));
        verifyNoInteractions(planService);

        RuntimeContext ctx = RuntimeContext.builder().userId("1").sessionId("s-1").build();
        assertTrue(tools.saveItineraryPlanTool(ctx, "TRV-1", "高铁+酒店", "abc")
                .contains("格式无效"));

        TravelItineraryPlan created = TravelItineraryPlan.builder()
                .planNo("PLN-20261203-0001")
                .orderNo("TRV-1")
                .userId(1L)
                .planSummary("高铁+协议酒店")
                .estimatedAmount(new BigDecimal("1500"))
                .reviewStatus(ItineraryPlanReviewStatus.PENDING.getCode())
                .selected(0)
                .build();
        when(planService.createPlan("1", "TRV-1", "高铁+协议酒店", new BigDecimal("1500")))
                .thenReturn(created);

        String saveReply = tools.saveItineraryPlanTool(ctx, "TRV-1", "高铁+协议酒店", "1500");
        assertTrue(saveReply.contains("PLN-20261203-0001"));
        assertTrue(saveReply.contains(ItineraryPlanTools.REVIEW_ITINERARY));

        created.setReviewStatus(ItineraryPlanReviewStatus.PASSED.getCode());
        created.setSelected(1);
        when(planService.selectPlan("1", "PLN-20261203-0001")).thenReturn(created);
        assertTrue(tools.selectItineraryPlanTool(ctx, "PLN-20261203-0001").contains("已选定行程方案"));

        when(planService.listPlansByOrder("1", "TRV-1")).thenReturn(List.of(created));
        String queryReply = tools.queryItineraryPlansTool(ctx, "TRV-1");
        assertTrue(queryReply.contains("PLN-20261203-0001"));
        assertTrue(queryReply.contains("已选定"));
    }

    @Test
    @DisplayName("并行审核：客观规则通过且主观推荐时写回 PASSED")
    void reviewItineraryTool_parallelZip_passesWhenBothApprove() {
        TravelOrderRespVO order = sampleOrder();
        TravelItineraryPlan plan = samplePlan("高铁G1往返上海，入住静安酒店两晚", new BigDecimal("2200"));
        when(planService.findByPlanNo("1", plan.getPlanNo())).thenReturn(Optional.of(plan));
        when(orderService.findByOrderNo("1", order.getOrderNo())).thenReturn(Optional.of(order));
        when(model.getModelName()).thenReturn("mock-assessor");
        when(model.stream(anyList(), anyList(), any())).thenReturn(Flux.just(ChatResponse.builder()
                .content(List.of(TextBlock.builder()
                        .text("结论：推荐\n班次衔接紧凑，协议酒店距离会场近且预算合理。")
                        .build()))
                .build()));
        when(planService.updateReviewResult(eq("1"), eq(plan.getPlanNo()), eq(true), any()))
                .thenAnswer(inv -> {
                    plan.setReviewStatus(ItineraryPlanReviewStatus.PASSED.getCode());
                    plan.setReviewComment(inv.getArgument(3));
                    return plan;
                });

        ItineraryPlanTools tools = new ItineraryPlanTools(
                planService, orderService, objectiveReviewEngine, model);
        RuntimeContext ctx = RuntimeContext.builder().userId("1").sessionId("s-1").build();

        String reply = tools.reviewItineraryTool(ctx, plan.getPlanNo()).block(Duration.ofSeconds(5));
        assertTrue(reply != null && reply.contains("PASSED"));
        assertTrue(reply.contains("结论：推荐"));
        verify(planService).updateReviewResult(eq("1"), eq(plan.getPlanNo()), eq(true), contains("主观评估"));
    }

    @Test
    @DisplayName("并行审核：主观给出建议修改或客观失败时均写回 REJECTED")
    void reviewItineraryTool_rejectsWhenSubjectiveSuggestsRevision() {
        TravelOrderRespVO order = sampleOrder();
        TravelItineraryPlan plan = samplePlan("红眼航班飞上海并住青浦远郊酒店", new BigDecimal("1800"));
        when(planService.findByPlanNo("1", plan.getPlanNo())).thenReturn(Optional.of(plan));
        when(orderService.findByOrderNo("1", order.getOrderNo())).thenReturn(Optional.of(order));
        when(model.getModelName()).thenReturn("mock-assessor");
        when(model.stream(anyList(), anyList(), any())).thenReturn(Flux.just(ChatResponse.builder()
                .content(List.of(TextBlock.builder()
                        .text("结论：建议修改\n酒店距离市区较远且红眼航班次日精力消耗大。")
                        .build()))
                .build()));
        when(planService.updateReviewResult(eq("1"), eq(plan.getPlanNo()), eq(false), any()))
                .thenAnswer(inv -> {
                    plan.setReviewStatus(ItineraryPlanReviewStatus.REJECTED.getCode());
                    plan.setReviewComment(inv.getArgument(3));
                    return plan;
                });

        ItineraryPlanTools tools = new ItineraryPlanTools(
                planService, orderService, objectiveReviewEngine, model);
        RuntimeContext ctx = RuntimeContext.builder().userId("1").sessionId("s-1").build();

        String reply = tools.reviewItineraryTool(ctx, plan.getPlanNo()).block(Duration.ofSeconds(5));
        assertTrue(reply != null && reply.contains("REJECTED"));
        verify(planService).updateReviewResult(eq("1"), eq(plan.getPlanNo()), eq(false), contains("建议修改"));
    }

    @Test
    @DisplayName("主观评估异常时降级按客观规则判定，不阻断工具返回")
    void reviewItineraryTool_assessorError_degradesToObjectiveResult() {
        TravelOrderRespVO order = sampleOrder();
        TravelItineraryPlan plan = samplePlan("高铁G1往返上海，入住静安协议酒店", new BigDecimal("2100"));
        when(planService.findByPlanNo("1", plan.getPlanNo())).thenReturn(Optional.of(plan));
        when(orderService.findByOrderNo("1", order.getOrderNo())).thenReturn(Optional.of(order));
        when(model.getModelName()).thenReturn("mock-assessor");
        when(model.stream(anyList(), anyList(), any())).thenReturn(Flux.error(new RuntimeException("LLM timeout")));
        when(planService.updateReviewResult(eq("1"), eq(plan.getPlanNo()), eq(true), any()))
                .thenAnswer(inv -> {
                    plan.setReviewStatus(ItineraryPlanReviewStatus.PASSED.getCode());
                    return plan;
                });

        ItineraryPlanTools tools = new ItineraryPlanTools(
                planService, orderService, objectiveReviewEngine, model);
        RuntimeContext ctx = RuntimeContext.builder().userId("1").sessionId("s-1").build();

        String reply = tools.reviewItineraryTool(ctx, plan.getPlanNo()).block(Duration.ofSeconds(5));
        assertTrue(reply != null && reply.contains("PASSED"));
        assertTrue(reply.contains("降级"));
    }

    @Test
    @DisplayName("确定性规划主入口：成功保存 Top 方案并返回 PASSED 列表；候选不足时引导手工兜底")
    void planItineraryOptionsTool_savesStructuredOptionsOrDegradesToManual() {
        TravelOrderRespVO order = sampleOrder();
        TravelSearchFacade searchFacade = mock(TravelSearchFacade.class);
        ItineraryPlannerEngine plannerEngine = mock(ItineraryPlannerEngine.class);
        TravelPolicyProvider policyProvider = (uid, topic, city) -> "";

        when(orderService.findByOrderNo("1", order.getOrderNo())).thenReturn(Optional.of(order));
        SearchCandidateBundle bundle = new SearchCandidateBundle(
                List.of(), List.of(), List.of(), List.of(),
                LocalDateTime.now(), LocalDateTime.now().plusMinutes(30));
        when(searchFacade.searchCandidates(eq("1"), eq(order), eq("ANY"), eq("静安区"), eq(false)))
                .thenReturn(bundle);

        ItineraryPlanDetail detail = new ItineraryPlanDetail(
                null, null, null,
                new BigDecimal("1324"), new BigDecimal("1160"), new BigDecimal("2484"),
                PricingMode.REALTIME.getCode(), List.of("符合差标"),
                List.of("偏好加分(2026-12-10): 静安协议酒店 - 近客户"),
                Map.of(),
                LocalDateTime.now(McpQueryGuardSupport.CHINA_ZONE).plusMinutes(25));
        List<ItineraryPlannerEngine.PlannedOption> options = List.of(
                new ItineraryPlannerEngine.PlannedOption(
                        "综合推荐", "北京→上海 高铁+酒店 2484元", new BigDecimal("2484"), true, detail));
        List<EpisodicMemoryRecord> memories = List.of(
                new EpisodicMemoryRecord(1L, "EPISODIC", "上海", "静安协议酒店", "近客户", 4, null, null, 0.0, "PREFER"));
        when(plannerEngine.plan(eq(order), any(TravelPolicy.class), eq(bundle), eq(3), eq(memories)))
                .thenReturn(new ItineraryPlannerEngine.PlanningResult(false, options, List.of()));

        TravelItineraryPlan persisted = TravelItineraryPlan.builder()
                .planNo("PLN-ENGINE-001")
                .orderNo(order.getOrderNo())
                .planSummary("北京→上海 高铁+酒店 2484元")
                .planDetailJson(detail.toJson())
                .estimatedAmount(new BigDecimal("2484"))
                .pricingMode(PricingMode.REALTIME.getCode())
                .reviewStatus(ItineraryPlanReviewStatus.PASSED.getCode())
                .selected(0)
                .build();
        when(planService.saveEngineGeneratedPlans(eq("1"), eq(order.getOrderNo()), eq(options), eq(null)))
                .thenReturn(List.of(persisted));

        EpisodicMemoryStore episodicStore = mock(EpisodicMemoryStore.class);
        when(episodicStore.listActiveByCity(1L, "上海")).thenReturn(memories);

        ItineraryPlanTools tools = new ItineraryPlanTools(
                planService, orderService, objectiveReviewEngine, model,
                searchFacade, plannerEngine, policyProvider);
        ReflectionTestUtils.setField(tools, "episodicMemoryStore", episodicStore);
        RuntimeContext ctx = RuntimeContext.builder().userId("1").sessionId("s-1").build();

        String reply = tools.planItineraryOptionsTool(ctx, order.getOrderNo(), null, "静安区", null, null);
        assertTrue(reply.contains("PLN-ENGINE-001"));
        assertTrue(reply.contains("PASSED"));
        assertTrue(reply.contains("实时报价"));
        assertTrue(reply.contains("记忆依据"));
        verifyNoInteractions(model);

        // 当候选不足触发降级、且情景记忆库异常时仍正常降级不阻塞
        when(episodicStore.listActiveByCity(1L, "上海")).thenThrow(new RuntimeException("pg down"));
        when(searchFacade.searchCandidates(eq("1"), eq(order), eq("TRAIN"), eq(null), eq(false)))
                .thenReturn(bundle);
        when(plannerEngine.plan(eq(order), any(TravelPolicy.class), eq(bundle), anyInt(), eq(List.of())))
                .thenReturn(new ItineraryPlannerEngine.PlanningResult(
                        true, List.of(), List.of("可用实时交通候选不足")));
        String degraded = tools.planItineraryOptionsTool(ctx, order.getOrderNo(), "TRAIN", null, 2, false);
        assertTrue(degraded.contains(ItineraryPlanTools.SAVE_ITINERARY_PLAN));
        assertTrue(degraded.contains("可用实时交通候选不足"));
    }

    @Test
    @DisplayName("确定性引擎生成的 REALTIME 方案跳过二次 LLM 主观评估，过期选定给出核价提示")
    void reviewRealtimePlanSkipsLlm_andSelectExpiredWarnsRepirce() {
        TravelOrderRespVO order = sampleOrder();
        LocalDateTime expired = LocalDateTime.now(McpQueryGuardSupport.CHINA_ZONE).minusMinutes(5);
        TravelItineraryPlan realtimePlan = TravelItineraryPlan.builder()
                .planNo("PLN-RT-001")
                .orderNo(order.getOrderNo())
                .userId(1L)
                .planSummary("北京前往上海 高铁G1 2晚协议酒店")
                .estimatedAmount(new BigDecimal("2484"))
                .pricingMode(PricingMode.REALTIME.getCode())
                .candidateExpiresAt(expired)
                .reviewStatus(ItineraryPlanReviewStatus.PASSED.getCode())
                .selected(1)
                .build();

        when(planService.findByPlanNo("1", "PLN-RT-001")).thenReturn(Optional.of(realtimePlan));
        when(orderService.findByOrderNo("1", order.getOrderNo())).thenReturn(Optional.of(order));
        when(planService.updateReviewResult(eq("1"), eq("PLN-RT-001"), eq(true), any()))
                .thenReturn(realtimePlan);

        ItineraryPlanTools tools = new ItineraryPlanTools(planService, orderService, objectiveReviewEngine, model);
        RuntimeContext ctx = RuntimeContext.builder().userId("1").sessionId("s-1").build();

        String reviewReply = tools.reviewItineraryTool(ctx, "PLN-RT-001").block(Duration.ofSeconds(5));
        assertTrue(reviewReply != null && reviewReply.contains("PASSED"));
        assertTrue(reviewReply.contains("无需重复主观评审"));
        verifyNoInteractions(model);

        when(planService.selectPlan("1", "PLN-RT-001")).thenReturn(realtimePlan);
        String selectReply = tools.selectItineraryPlanTool(ctx, "PLN-RT-001");
        assertTrue(selectReply.contains("已过有效期"));
    }

    @Test
    @DisplayName("同轮 Redis 分布式去重：同 turnId 二次调用（含盲目 force_refresh=true）直接命中缓存，跨轮正常重查")
    @SuppressWarnings("unchecked")
    void planItineraryOptionsTool_dedupesWithinSameTurnViaRedisEvenWhenForceRefreshToggled() throws Exception {
        TravelOrderRespVO order = sampleOrder();
        TravelSearchFacade searchFacade = mock(TravelSearchFacade.class);
        ItineraryPlannerEngine plannerEngine = mock(ItineraryPlannerEngine.class);
        TravelPolicyProvider policyProvider = (uid, topic, city) -> "";
        when(orderService.findByOrderNo("1", order.getOrderNo())).thenReturn(Optional.of(order));

        SearchCandidateBundle bundle = new SearchCandidateBundle(
                List.of(), List.of(), List.of(), List.of(),
                LocalDateTime.now(), LocalDateTime.now().plusMinutes(30));
        when(searchFacade.searchCandidates(eq("1"), eq(order), eq("TRAIN"), eq(null), any(Boolean.class)))
                .thenReturn(bundle);
        ItineraryPlanDetail detail = new ItineraryPlanDetail(
                null, null, null,
                new BigDecimal("1000"), new BigDecimal("1000"), new BigDecimal("2000"),
                PricingMode.REALTIME.getCode(), List.of("符合差标"), List.of(), Map.of(),
                LocalDateTime.now(McpQueryGuardSupport.CHINA_ZONE).plusMinutes(25));
        List<ItineraryPlannerEngine.PlannedOption> options = List.of(
                new ItineraryPlannerEngine.PlannedOption(
                        "综合推荐", "北京→上海 高铁G101+青松酒店", new BigDecimal("2000"), true, detail));
        when(plannerEngine.plan(eq(order), any(TravelPolicy.class), eq(bundle), eq(3), eq(List.of())))
                .thenReturn(new ItineraryPlannerEngine.PlanningResult(false, options, List.of()));
        TravelItineraryPlan persisted = TravelItineraryPlan.builder()
                .planNo("PLN-TURN-001")
                .orderNo(order.getOrderNo())
                .planSummary("北京→上海 高铁G101+青松酒店")
                .planDetailJson(detail.toJson())
                .estimatedAmount(new BigDecimal("2000"))
                .pricingMode(PricingMode.REALTIME.getCode())
                .reviewStatus(ItineraryPlanReviewStatus.PASSED.getCode())
                .selected(0)
                .build();
        when(planService.saveEngineGeneratedPlans(eq("1"), eq(order.getOrderNo()), eq(options), eq(null)))
                .thenReturn(List.of(persisted));

        RedissonClient redis = mock(RedissonClient.class);
        Map<String, String> cache = new ConcurrentHashMap<>();
        Map<String, RBucket<String>> buckets = new ConcurrentHashMap<>();
        RLock lock = mock(RLock.class, org.mockito.AdditionalAnswers.delegatesTo(new ReentrantLock()));
        when(redis.getLock(anyString())).thenReturn(lock);
        when(redis.getBucket(anyString(), any())).thenAnswer(inv -> {
            String key = inv.getArgument(0);
            return buckets.computeIfAbsent(key, k -> {
                RBucket<String> bucket = mock(RBucket.class);
                when(bucket.get()).thenAnswer(i -> cache.get(k));
                doAnswer(i -> cache.put(k, i.getArgument(0))).when(bucket).set(anyString(), any(Duration.class));
                return bucket;
            });
        });

        ItineraryPlanTools tools = new ItineraryPlanTools(
                planService, orderService, objectiveReviewEngine, model,
                searchFacade, plannerEngine, policyProvider);
        ReflectionTestUtils.setField(tools, "redissonClient", redis);

        RuntimeContext turn1 = RuntimeContext.builder()
                .userId("1").sessionId("s-1").put(FeiShuChannel.CTX_TURN_ID, "turn-1").build();
        String first = tools.planItineraryOptionsTool(turn1, order.getOrderNo(), "TRAIN", null, 3, false);
        String secondSameTurnForce = tools.planItineraryOptionsTool(turn1, order.getOrderNo(), "TRAIN", null, 3, true);
        assertEquals(first, secondSameTurnForce);
        assertTrue(first.contains("PLN-TURN-001"));
        verify(planService, times(1)).saveEngineGeneratedPlans(eq("1"), eq(order.getOrderNo()), eq(options), eq(null));

        // 下一轮新 turnId 允许正常重查与保存
        RuntimeContext turn2 = RuntimeContext.builder()
                .userId("1").sessionId("s-1").put(FeiShuChannel.CTX_TURN_ID, "turn-2").build();
        tools.planItineraryOptionsTool(turn2, order.getOrderNo(), "TRAIN", null, 3, true);
        verify(planService, times(2)).saveEngineGeneratedPlans(eq("1"), eq(order.getOrderNo()), eq(options), eq(null));
    }

    private TravelOrderRespVO sampleOrder() {
        return TravelOrderRespVO.builder()
                .orderNo("TRV-20261205-0001")
                .originCity("北京")
                .destCity("上海")
                .startDate(LocalDate.of(2026, 12, 5))
                .endDate(LocalDate.of(2026, 12, 7))
                .status(TravelOrderStatus.APPROVED.getCode())
                .build();
    }

    private TravelItineraryPlan samplePlan(String summary, BigDecimal amount) {
        return TravelItineraryPlan.builder()
                .planNo("PLN-20261203-0001")
                .orderNo("TRV-20261205-0001")
                .userId(1L)
                .planSummary(summary)
                .estimatedAmount(amount)
                .reviewStatus(ItineraryPlanReviewStatus.PENDING.getCode())
                .selected(0)
                .build();
    }
}
