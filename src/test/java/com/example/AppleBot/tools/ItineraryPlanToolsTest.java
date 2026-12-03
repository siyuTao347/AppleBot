package com.example.AppleBot.tools;

import com.example.AppleBot.entity.pojo.TravelItineraryPlan;
import com.example.AppleBot.entity.vo.TravelOrderRespVO;
import com.example.AppleBot.enums.ItineraryPlanReviewStatus;
import com.example.AppleBot.enums.TravelOrderStatus;
import com.example.AppleBot.service.TravelItineraryPlanService;
import com.example.AppleBot.service.TravelOrderService;
import com.example.AppleBot.tools.review.ObjectiveReviewEngine;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import reactor.core.publisher.Flux;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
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
