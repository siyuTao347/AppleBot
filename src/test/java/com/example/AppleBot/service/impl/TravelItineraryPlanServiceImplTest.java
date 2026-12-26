package com.example.AppleBot.service.impl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.example.AppleBot.entity.pojo.TravelItineraryPlan;
import com.example.AppleBot.entity.vo.TravelOrderRespVO;
import com.example.AppleBot.enums.ItineraryPlanReviewStatus;
import com.example.AppleBot.enums.PricingMode;
import com.example.AppleBot.enums.TravelOrderStatus;
import com.example.AppleBot.mapper.TravelItineraryPlanMapper;
import com.example.AppleBot.service.TravelOrderService;
import com.example.AppleBot.tools.planner.ItineraryPlannerEngine;
import com.example.AppleBot.tools.planner.model.ItineraryPlanDetail;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TravelItineraryPlanServiceImplTest {

    @Mock
    private TravelItineraryPlanMapper planMapper;

    @Mock
    private TravelOrderService travelOrderService;

    private TravelItineraryPlanServiceImpl service;

    @BeforeAll
    static void initTableInfo() {
        if (TableInfoHelper.getTableInfo(TravelItineraryPlan.class) == null) {
            TableInfoHelper.initTableInfo(
                    new MapperBuilderAssistant(new MybatisConfiguration(), ""),
                    TravelItineraryPlan.class);
        }
    }

    @BeforeEach
    void setUp() {
        service = new TravelItineraryPlanServiceImpl();
        ReflectionTestUtils.setField(service, "baseMapper", planMapper);
        ReflectionTestUtils.setField(service, "entityClass", TravelItineraryPlan.class);
        ReflectionTestUtils.setField(service, "mapperClass", TravelItineraryPlanMapper.class);
        ReflectionTestUtils.setField(service, "travelOrderService", travelOrderService);
    }

    @Test
    @DisplayName("创建行程方案成功：校验差旅单归属并生成 PLN 编号与 PENDING 状态")
    void createPlan_validOrder_persistsPendingPlan() {
        when(travelOrderService.findByOrderNo("1", "TRV-20261128-0001"))
                .thenReturn(Optional.of(TravelOrderRespVO.builder()
                        .orderNo("TRV-20261128-0001")
                        .userId(1L)
                        .status(TravelOrderStatus.APPROVED.getCode())
                        .build()));
        when(planMapper.insert(any(TravelItineraryPlan.class))).thenReturn(1);

        TravelItineraryPlan created = service.createPlan(
                "1", "TRV-20261128-0001", "高铁G1次 + 协议酒店", new BigDecimal("2180.00"));

        assertTrue(created.getPlanNo().startsWith("PLN-"));
        assertEquals(1L, created.getUserId());
        assertEquals(ItineraryPlanReviewStatus.PENDING.getCode(), created.getReviewStatus());
        assertEquals(0, created.getSelected());
        verify(planMapper).insert(any(TravelItineraryPlan.class));
    }

    @Test
    @DisplayName("已取消或非本人差旅单拒绝创建行程方案")
    void createPlan_cancelledOrMissingOrder_throws() {
        when(travelOrderService.findByOrderNo("1", "TRV-OTHER"))
                .thenReturn(Optional.empty());
        assertThrows(IllegalStateException.class, () ->
                service.createPlan("1", "TRV-OTHER", "方案内容", new BigDecimal("500")));

        when(travelOrderService.findByOrderNo("1", "TRV-CANCELLED"))
                .thenReturn(Optional.of(TravelOrderRespVO.builder()
                        .orderNo("TRV-CANCELLED")
                        .userId(1L)
                        .status(TravelOrderStatus.CANCELLED.getCode())
                        .build()));
        assertThrows(IllegalStateException.class, () ->
                service.createPlan("1", "TRV-CANCELLED", "方案内容", new BigDecimal("500")));
        verifyNoInteractions(planMapper);
    }

    @Test
    @DisplayName("仅允许选定审核通过的方案；未审核或驳回方案拒绝选定")
    void selectPlan_requiresPassedStatusAndClearsOthers() {
        TravelItineraryPlan pending = TravelItineraryPlan.builder()
                .id(10L)
                .planNo("PLN-20261203-00000001")
                .orderNo("TRV-20261128-0001")
                .userId(1L)
                .reviewStatus(ItineraryPlanReviewStatus.PENDING.getCode())
                .selected(0)
                .build();
        when(planMapper.selectOne(any())).thenReturn(pending);
        assertThrows(IllegalStateException.class, () ->
                service.selectPlan("1", "PLN-20261203-00000001"));

        TravelItineraryPlan passed = TravelItineraryPlan.builder()
                .id(11L)
                .planNo("PLN-20261203-00000002")
                .orderNo("TRV-20261128-0001")
                .userId(1L)
                .reviewStatus(ItineraryPlanReviewStatus.PASSED.getCode())
                .selected(0)
                .build();
        when(planMapper.selectOne(any())).thenReturn(passed);
        when(planMapper.update(isNull(), any())).thenReturn(1);

        TravelItineraryPlan selected = service.selectPlan("1", "PLN-20261203-00000002");
        assertEquals(1, selected.getSelected());
        verify(planMapper, times(2)).update(isNull(), any());
    }

    @Test
    @DisplayName("驳回方案时同时重置 selected 为 0，并按方案查询返回列表")
    void updateReviewResult_rejectedClearsSelected_andListReturnsPlans() {
        TravelItineraryPlan plan = TravelItineraryPlan.builder()
                .id(12L)
                .planNo("PLN-20261203-00000003")
                .orderNo("TRV-20261128-0001")
                .userId(1L)
                .reviewStatus(ItineraryPlanReviewStatus.PASSED.getCode())
                .selected(1)
                .build();
        when(planMapper.selectOne(any())).thenReturn(plan);
        when(planMapper.update(isNull(), any())).thenReturn(1);

        TravelItineraryPlan rejected = service.updateReviewResult(
                "1", "PLN-20261203-00000003", false, "预算超标");
        assertEquals(ItineraryPlanReviewStatus.REJECTED.getCode(), rejected.getReviewStatus());
        assertEquals(0, rejected.getSelected());
        assertEquals("预算超标", rejected.getReviewComment());

        when(planMapper.selectList(any())).thenReturn(List.of(rejected));
        List<TravelItineraryPlan> list = service.listPlansByOrder("1", "TRV-20261128-0001");
        assertEquals(1, list.size());

        assertTrue(service.findByPlanNo("1", " ").isEmpty());
        when(planMapper.selectOne(any())).thenReturn(null);
        assertNull(service.findByPlanNo("1", "PLN-MISSING").orElse(null));
    }

    @Test
    @DisplayName("批量保存引擎方案：合规直接置 PASSED 并落库结构化字段，超标置 REJECTED，支持查询已选方案")
    void saveEngineGeneratedPlans_persistsStructuredFieldsAndSupportsFindSelected() {
        when(travelOrderService.findByOrderNo("1", "TRV-20261128-0001"))
                .thenReturn(Optional.of(TravelOrderRespVO.builder()
                        .orderNo("TRV-20261128-0001")
                        .userId(1L)
                        .status(TravelOrderStatus.APPROVED.getCode())
                        .build()));
        when(planMapper.insert(any(TravelItineraryPlan.class))).thenReturn(1);

        LocalDateTime expiresAt = LocalDateTime.of(2026, 12, 22, 16, 0);
        ItineraryPlanDetail compliantDetail = new ItineraryPlanDetail(
                null, null, null,
                new BigDecimal("1200"), new BigDecimal("1000"), new BigDecimal("2200"),
                PricingMode.REALTIME.getCode(), List.of("符合差标"), List.of(), Map.of(), expiresAt);
        ItineraryPlanDetail overBudgetDetail = new ItineraryPlanDetail(
                null, null, null,
                new BigDecimal("2000"), new BigDecimal("2000"), new BigDecimal("4000"),
                PricingMode.REALTIME.getCode(), List.of("超出预算 400 元"), List.of(), Map.of(), expiresAt);

        List<ItineraryPlannerEngine.PlannedOption> options = List.of(
                new ItineraryPlannerEngine.PlannedOption(
                        "综合推荐", "北京→上海 高铁+酒店 2200元", new BigDecimal("2200"), true, compliantDetail),
                new ItineraryPlannerEngine.PlannedOption(
                        "超标参考1", "北京→上海 航班+超标酒店 4000元", new BigDecimal("4000"), false, overBudgetDetail));

        List<TravelItineraryPlan> saved = service.saveEngineGeneratedPlans(
                "1", "TRV-20261128-0001", options, "测试备注");

        assertEquals(2, saved.size());
        assertEquals(ItineraryPlanReviewStatus.PASSED.getCode(), saved.get(0).getReviewStatus());
        assertEquals(PricingMode.REALTIME.getCode(), saved.get(0).getPricingMode());
        assertEquals(expiresAt, saved.get(0).getCandidateExpiresAt());
        assertTrue(saved.get(0).getPlanDetailJson().contains("2200"));
        assertTrue(saved.get(0).getReviewComment().contains("测试备注"));
        assertEquals(ItineraryPlanReviewStatus.REJECTED.getCode(), saved.get(1).getReviewStatus());
        verify(planMapper, times(2)).insert(any(TravelItineraryPlan.class));

        when(planMapper.selectOne(any())).thenReturn(saved.get(0));
        assertTrue(service.findSelectedByOrder("1", "TRV-20261128-0001").isPresent());
        assertTrue(service.findSelectedByOrder("1", " ").isEmpty());
    }

    @Test
    @DisplayName("引擎方案落库幂等：同单已存在未过期同签名方案时直接复用，不重复 INSERT")
    void saveEngineGeneratedPlans_reusesMatchingUnexpiredPlanWithoutDuplicateInsert() {
        when(travelOrderService.findByOrderNo("1", "TRV-20261128-0001"))
                .thenReturn(Optional.of(TravelOrderRespVO.builder()
                        .orderNo("TRV-20261128-0001")
                        .userId(1L)
                        .status(TravelOrderStatus.APPROVED.getCode())
                        .build()));
        LocalDateTime futureExpiry = LocalDateTime.now().plusMinutes(25);
        ItineraryPlanDetail detail = new ItineraryPlanDetail(
                null, null, null,
                new BigDecimal("1000"), new BigDecimal("1000"), new BigDecimal("2000"),
                PricingMode.REALTIME.getCode(), List.of("符合差标"), List.of(), Map.of(), futureExpiry);
        TravelItineraryPlan existing = TravelItineraryPlan.builder()
                .planNo("PLN-EXISTING-001")
                .orderNo("TRV-20261128-0001")
                .userId(1L)
                .planSummary("上海→北京 高铁G101+青松酒店")
                .planDetailJson(detail.toJson())
                .estimatedAmount(new BigDecimal("2000.00"))
                .pricingMode(PricingMode.REALTIME.getCode())
                .candidateExpiresAt(futureExpiry)
                .reviewStatus(ItineraryPlanReviewStatus.PASSED.getCode())
                .reviewComment("【确定性引擎自动核算】符合差标")
                .selected(0)
                .build();
        when(planMapper.selectList(any())).thenReturn(List.of(existing));

        List<ItineraryPlannerEngine.PlannedOption> options = List.of(
                new ItineraryPlannerEngine.PlannedOption(
                        "综合推荐", "上海→北京 高铁G101+青松酒店", new BigDecimal("2000"), true, detail));

        List<TravelItineraryPlan> reused = service.saveEngineGeneratedPlans(
                "1", "TRV-20261128-0001", options, null);

        assertEquals(1, reused.size());
        assertEquals("PLN-EXISTING-001", reused.get(0).getPlanNo());
        verify(planMapper, times(0)).insert(any(TravelItineraryPlan.class));
    }
}
