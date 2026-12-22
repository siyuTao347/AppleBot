package com.example.AppleBot.tools;

import com.example.AppleBot.entity.pojo.TravelBookingOrder;
import com.example.AppleBot.entity.pojo.TravelItineraryPlan;
import com.example.AppleBot.enums.ItineraryPlanReviewStatus;
import com.example.AppleBot.enums.PricingMode;
import com.example.AppleBot.enums.TravelBookingStatus;
import com.example.AppleBot.enums.TravelBookingType;
import com.example.AppleBot.service.TravelBookingOrderService;
import com.example.AppleBot.service.TravelItineraryPlanService;
import com.example.AppleBot.tools.middleware.travelHook.McpQueryGuardSupport;
import com.example.AppleBot.tools.planner.model.HotelCandidate;
import com.example.AppleBot.tools.planner.model.ItineraryPlanDetail;
import com.example.AppleBot.tools.planner.model.TransportCandidate;
import com.example.AppleBot.tools.spi.TravelPolicyProvider;
import io.agentscope.core.agent.RuntimeContext;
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

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TravelBookingAndPolicyToolsTest {

    @Mock
    private TravelBookingOrderService bookingOrderService;

    @Mock
    private TravelPolicyProvider travelPolicyProvider;

    @Test
    @DisplayName("预订工具：校验身份、类型、金额与增删查闭环")
    void bookingTools_handleValidationAndCrud() {
        TravelBookingTools tools = new TravelBookingTools(bookingOrderService);

        assertTrue(tools.bookTravelTool(RuntimeContext.empty(), "TRV-1", "FLIGHT", "MU5101", "1180")
                .contains("无法识别当前用户身份"));
        verifyNoInteractions(bookingOrderService);

        RuntimeContext ctx = RuntimeContext.builder().userId("1").sessionId("s-1").build();
        assertTrue(tools.bookTravelTool(ctx, "TRV-1", "SHIP", "邮轮", "500").contains("预订类型无效"));
        assertTrue(tools.bookTravelTool(ctx, "TRV-1", "FLIGHT", "MU5101", "bad-num").contains("格式无效"));

        TravelBookingOrder created = TravelBookingOrder.builder()
                .bookingNo("BKG-20261203-0001")
                .orderNo("TRV-1")
                .userId(1L)
                .bookingType(TravelBookingType.FLIGHT.getCode())
                .providerOrderNo("EXT-123")
                .itemTitle("MU5101 北京-上海")
                .amount(new BigDecimal("1180"))
                .status(TravelBookingStatus.CONFIRMED.getCode())
                .build();
        when(bookingOrderService.createBooking("1", "TRV-1", TravelBookingType.FLIGHT, "MU5101 北京-上海", new BigDecimal("1180")))
                .thenReturn(created);

        String booked = tools.bookTravelTool(ctx, "TRV-1", "flight", "MU5101 北京-上海", "1180");
        assertTrue(booked.contains("BKG-20261203-0001"));
        assertTrue(booked.contains("EXT-123"));

        when(bookingOrderService.listBookingsByOrder("1", null)).thenReturn(List.of(created));
        assertTrue(tools.queryMyBookingsTool(ctx, null).contains("MU5101 北京-上海"));

        created.setStatus(TravelBookingStatus.CANCELLED.getCode());
        when(bookingOrderService.cancelBooking("1", "BKG-20261203-0001")).thenReturn(created);
        assertTrue(tools.cancelBookingTool(ctx, "BKG-20261203-0001").contains("已取消"));
    }

    @Test
    @DisplayName("政策工具：支持默认规则兜底与自定义 TravelPolicyProvider 扩展替换")
    void policyTools_supportsDefaultFallbackAndCustomProvider() {
        RuntimeContext ctx = RuntimeContext.builder().userId("1").sessionId("s-1").build();

        TravelPolicyTools defaultTools = new TravelPolicyTools(null);
        assertTrue(defaultTools.queryTravelPolicyTool(RuntimeContext.empty(), "住宿标准", "北京")
                .contains("无法识别当前用户身份"));
        String baseline = defaultTools.queryTravelPolicyTool(ctx, "住宿标准", "北京");
        assertTrue(baseline.contains("北京"));
        assertTrue(baseline.contains("700 元/晚"));

        when(travelPolicyProvider.queryPolicy("1", "住宿标准", "上海"))
                .thenReturn("【P8 职级标准】上海酒店上限 900 元/晚");
        TravelPolicyTools customTools = new TravelPolicyTools(travelPolicyProvider);
        assertTrue(customTools.queryTravelPolicyTool(ctx, "住宿标准", "上海").contains("900 元/晚"));
    }

    @Test
    @DisplayName("结构化交棒：有效 REALTIME 方案拆解去返交通与酒店，过期/部分估算/手工方案给出核价提示")
    void loadSelectedItineraryPlanTool_handlesFreshPartialExpiredAndManualPlans() {
        TravelItineraryPlanService planService = org.mockito.Mockito.mock(TravelItineraryPlanService.class);
        TravelBookingTools tools = new TravelBookingTools(bookingOrderService);
        ReflectionTestUtils.setField(tools, "travelItineraryPlanService", planService);

        RuntimeContext ctx = RuntimeContext.builder().userId("1").sessionId("s-1").build();
        LocalDateTime futureExpire = LocalDateTime.now(McpQueryGuardSupport.CHINA_ZONE).plusMinutes(25);

        TransportCandidate out = new TransportCandidate(
                "t1", "TRAIN", "G1", "铁路", "北京南", "上海虹桥",
                LocalDateTime.of(2026, 12, 25, 8, 0),
                LocalDateTime.of(2026, 12, 25, 12, 28),
                268, "SECOND_CLASS", new BigDecimal("662"), "CNY", "get-tickets");
        TransportCandidate in = new TransportCandidate(
                "f1", "FLIGHT", "MU5102", "东航", "SHA", "PEK",
                LocalDateTime.of(2026, 12, 27, 15, 0),
                LocalDateTime.of(2026, 12, 27, 17, 15),
                135, "ECONOMY", new BigDecimal("860"), "CNY", "search_flights");
        HotelCandidate hotel = new HotelCandidate(
                "h1", "ent-1", "上海静安协议商务酒店", "静安区",
                new BigDecimal("580"), 2, new BigDecimal("1160"), 4.7, "HOTELS", "LIST_ESTIMATE");

        ItineraryPlanDetail freshDetail = new ItineraryPlanDetail(
                out, in, hotel,
                new BigDecimal("1522"), new BigDecimal("1160"), new BigDecimal("2682"),
                PricingMode.REALTIME.getCode(), List.of(), List.of(), Map.of(), futureExpire);
        TravelItineraryPlan freshPlan = TravelItineraryPlan.builder()
                .planNo("PLN-FRESH")
                .orderNo("TRV-1")
                .planDetailJson(freshDetail.toJson())
                .estimatedAmount(new BigDecimal("2682"))
                .pricingMode(PricingMode.REALTIME.getCode())
                .candidateExpiresAt(futureExpire)
                .reviewStatus(ItineraryPlanReviewStatus.PASSED.getCode())
                .selected(1)
                .build();
        when(planService.findSelectedByOrder("1", "TRV-1")).thenReturn(Optional.of(freshPlan));

        String freshReply = tools.loadSelectedItineraryPlanTool(ctx, "TRV-1", null);
        assertTrue(freshReply.contains("booking_type=TRAIN"));
        assertTrue(freshReply.contains("booking_type=FLIGHT"));
        assertTrue(freshReply.contains("booking_type=HOTEL"));
        assertTrue(freshReply.contains("amount=662"));
        assertTrue(freshReply.contains("amount=860"));
        assertTrue(freshReply.contains("amount=1160"));
        assertTrue(freshReply.contains("无需重复查询 MCP"));

        // 部分估算（缺酒店）
        ItineraryPlanDetail partialDetail = new ItineraryPlanDetail(
                out, null, null,
                new BigDecimal("662"), new BigDecimal("1400"), new BigDecimal("2062"),
                PricingMode.PARTIAL_ESTIMATE.getCode(), List.of(), List.of(), Map.of(), futureExpire);
        TravelItineraryPlan partialPlan = TravelItineraryPlan.builder()
                .planNo("PLN-PARTIAL")
                .orderNo("TRV-1")
                .planDetailJson(partialDetail.toJson())
                .estimatedAmount(new BigDecimal("2062"))
                .pricingMode(PricingMode.PARTIAL_ESTIMATE.getCode())
                .candidateExpiresAt(futureExpire)
                .reviewStatus(ItineraryPlanReviewStatus.PASSED.getCode())
                .build();
        when(planService.findByPlanNo("1", "PLN-PARTIAL")).thenReturn(Optional.of(partialPlan));

        String partialReply = tools.loadSelectedItineraryPlanTool(ctx, "TRV-1", "PLN-PARTIAL");
        assertTrue(partialReply.contains("search_hotels"));
        assertTrue(partialReply.contains("可直接按交通明细调用 book_travel_tool"));

        // 过期方案提醒核价
        LocalDateTime expired = LocalDateTime.now(McpQueryGuardSupport.CHINA_ZONE).minusMinutes(5);
        TravelItineraryPlan expiredPlan = TravelItineraryPlan.builder()
                .planNo("PLN-EXPIRED")
                .orderNo("TRV-1")
                .planDetailJson(freshDetail.toJson())
                .estimatedAmount(new BigDecimal("2682"))
                .pricingMode(PricingMode.REALTIME.getCode())
                .candidateExpiresAt(expired)
                .reviewStatus(ItineraryPlanReviewStatus.PASSED.getCode())
                .build();
        when(planService.findByPlanNo("1", "PLN-EXPIRED")).thenReturn(Optional.of(expiredPlan));
        assertTrue(tools.loadSelectedItineraryPlanTool(ctx, "TRV-1", "PLN-EXPIRED").contains("已过有效期"));

        // 手工预估兜底方案
        TravelItineraryPlan manualPlan = TravelItineraryPlan.builder()
                .planNo("PLN-MANUAL")
                .orderNo("TRV-1")
                .planSummary("高铁G1往返上海住酒店")
                .estimatedAmount(new BigDecimal("2100"))
                .pricingMode(PricingMode.ESTIMATED.getCode())
                .reviewStatus(ItineraryPlanReviewStatus.PASSED.getCode())
                .build();
        when(planService.findByPlanNo("1", "PLN-MANUAL")).thenReturn(Optional.of(manualPlan));
        assertTrue(tools.loadSelectedItineraryPlanTool(ctx, "TRV-1", "PLN-MANUAL").contains("无结构化实时候选明细"));

        // 未选定方案
        when(planService.findSelectedByOrder("1", "TRV-EMPTY")).thenReturn(Optional.empty());
        assertTrue(tools.loadSelectedItineraryPlanTool(ctx, "TRV-EMPTY", null).contains("尚未选定"));
    }
}
