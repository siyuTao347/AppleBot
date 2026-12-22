package com.example.AppleBot.tools.review;

import com.example.AppleBot.entity.pojo.TravelItineraryPlan;
import com.example.AppleBot.entity.vo.TravelOrderRespVO;
import com.example.AppleBot.enums.PricingMode;
import com.example.AppleBot.enums.TravelOrderStatus;
import com.example.AppleBot.tools.planner.model.HotelCandidate;
import com.example.AppleBot.tools.planner.model.ItineraryPlanDetail;
import com.example.AppleBot.tools.policy.TravelPolicy;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ObjectiveReviewEngineTest {

    private final ObjectiveReviewEngine engine = new ObjectiveReviewEngine();

    @Test
    @DisplayName("多日出差方案包含交通、酒店、目的城市且预算合规时通过")
    void review_validMultiDayPlan_passes() {
        TravelOrderRespVO order = TravelOrderRespVO.builder()
                .orderNo("TRV-20261205-0001")
                .originCity("北京")
                .destCity("上海")
                .startDate(LocalDate.of(2026, 12, 5))
                .endDate(LocalDate.of(2026, 12, 7))
                .status(TravelOrderStatus.APPROVED.getCode())
                .build();
        TravelItineraryPlan plan = TravelItineraryPlan.builder()
                .planNo("PLN-20261203-0001")
                .planSummary("去程乘坐高铁G1次前往上海，入住静安协议酒店两晚")
                .estimatedAmount(new BigDecimal("2600"))
                .build();

        var result = engine.review(order, plan);
        assertTrue(result.passed());
        assertTrue(result.issues().isEmpty());
    }

    @Test
    @DisplayName("超预算、缺少住宿或缺少交通、已取消单据均应驳回并给出原因")
    void review_invalidPlans_failWithClearIssues() {
        TravelOrderRespVO multiDayOrder = TravelOrderRespVO.builder()
                .orderNo("TRV-20261205-0001")
                .originCity("北京")
                .destCity("上海")
                .startDate(LocalDate.of(2026, 12, 5))
                .endDate(LocalDate.of(2026, 12, 6))
                .status(TravelOrderStatus.APPROVED.getCode())
                .build();
        TravelItineraryPlan badPlan = TravelItineraryPlan.builder()
                .planSummary("前往杭州参加会议，预算充足")
                .estimatedAmount(new BigDecimal("5000"))
                .build();

        var badResult = engine.review(multiDayOrder, badPlan);
        assertFalse(badResult.passed());
        assertTrue(badResult.summary().contains("超出预算上限"));
        assertTrue(badResult.summary().contains("交通方式"));
        assertTrue(badResult.summary().contains("住宿安排"));
        assertTrue(badResult.summary().contains("上海"));

        TravelOrderRespVO cancelled = TravelOrderRespVO.builder()
                .orderNo("TRV-CANCEL")
                .destCity("成都")
                .startDate(LocalDate.of(2026, 12, 5))
                .status(TravelOrderStatus.CANCELLED.getCode())
                .build();
        TravelItineraryPlan oneDay = TravelItineraryPlan.builder()
                .planSummary("早班飞机当日往返成都")
                .estimatedAmount(new BigDecimal("1100"))
                .build();
        assertFalse(engine.review(cancelled, oneDay).passed());
    }

    @Test
    @DisplayName("当日往返单日出差无需强制包含酒店信息")
    void review_singleDayPlanWithoutHotel_passes() {
        TravelOrderRespVO singleDay = TravelOrderRespVO.builder()
                .orderNo("TRV-1DAY")
                .originCity("上海")
                .destCity("杭州")
                .startDate(LocalDate.of(2026, 12, 5))
                .endDate(LocalDate.of(2026, 12, 5))
                .status(TravelOrderStatus.DRAFT.getCode())
                .build();
        TravelItineraryPlan plan = TravelItineraryPlan.builder()
                .planSummary("高铁G7301早去晚回杭州")
                .estimatedAmount(new BigDecimal("350"))
                .build();

        assertTrue(engine.review(singleDay, plan).passed());
    }

    @Test
    @DisplayName("含结构化明细 JSON 时校验总价一致与单晚住宿不超城市差标")
    void review_withPlanDetailJson_checksConsistencyAndHotelNightlyCap() {
        TravelOrderRespVO order = TravelOrderRespVO.builder()
                .orderNo("TRV-20261205-0001")
                .originCity("北京")
                .destCity("杭州")
                .startDate(LocalDate.of(2026, 12, 5))
                .endDate(LocalDate.of(2026, 12, 7))
                .status(TravelOrderStatus.APPROVED.getCode())
                .build();
        HotelCandidate overCapHotel = new HotelCandidate(
                "h1", "ent-1", "西湖超标酒店", "西湖区",
                new BigDecimal("680"), 2, new BigDecimal("1360"), 4.8, "HOTELS", "ROOM_EXACT");
        ItineraryPlanDetail detail = new ItineraryPlanDetail(
                null, null, overCapHotel,
                new BigDecimal("800"), new BigDecimal("1360"), new BigDecimal("2160"),
                PricingMode.REALTIME.getCode(), List.of(), List.of(), Map.of(), null);

        TravelItineraryPlan plan = TravelItineraryPlan.builder()
                .planSummary("高铁G7301前往杭州，入住西湖超标酒店两晚")
                .planDetailJson(detail.toJson())
                .estimatedAmount(new BigDecimal("2200"))
                .build();

        var result = engine.review(order, plan, TravelPolicy.defaultForCity("杭州"));
        assertFalse(result.passed());
        assertTrue(result.summary().contains("结构化明细总费用"));
        assertTrue(result.summary().contains("超出城市住宿上限"));
    }
}
