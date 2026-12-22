package com.example.AppleBot.tools.planner;

import com.example.AppleBot.entity.record.EpisodicMemoryRecord;
import com.example.AppleBot.entity.vo.TravelOrderRespVO;
import com.example.AppleBot.enums.PricingMode;
import com.example.AppleBot.enums.TravelOrderStatus;
import com.example.AppleBot.tools.planner.model.HotelCandidate;
import com.example.AppleBot.tools.planner.model.SearchCandidateBundle;
import com.example.AppleBot.tools.planner.model.TransportCandidate;
import com.example.AppleBot.tools.policy.TravelPolicy;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ItineraryPlannerEngineTest {

    private final ItineraryPlannerEngine engine = new ItineraryPlannerEngine();
    private final LocalDate startDate = LocalDate.of(2026, 12, 25);
    private final LocalDate endDate = LocalDate.of(2026, 12, 27);

    @Test
    @DisplayName("多日行程：精确计算往返交通+间夜住宿总价，过滤外币并输出多样化 Top 3")
    void plan_multiDayTrip_calculatesExactCostAndPicksDiverseTop3() {
        TravelOrderRespVO order = sampleOrder(startDate, endDate);
        TravelPolicy policy = TravelPolicy.defaultForCity("上海");

        List<TransportCandidate> outbound = List.of(
                train(startDate, "t-out-1", "G1", 8, 0, 12, 28, "662"),
                train(startDate, "t-out-2", "G3", 9, 0, 13, 30, "662"),
                flight(startDate, "f-out-red", "CA99", 1, 30, 3, 45, "750", "CNY"),
                flight(startDate, "f-out-day", "MU5101", 9, 30, 11, 45, "880", "CNY"),
                flight(startDate, "f-out-usd", "DL1", 10, 0, 12, 0, "150", "USD")
        );
        List<TransportCandidate> inbound = List.of(
                train(endDate, "t-in-1", "G2", 14, 0, 18, 28, "662"),
                flight(endDate, "f-in-1", "MU5102", 15, 0, 17, 15, "860", "CNY")
        );
        List<HotelCandidate> hotels = List.of(
                hotel("h1", "静安协议酒店", "580", 4.7),
                hotel("h2", "徐汇商务酒店", "650", 4.6),
                hotel("h3", "陆家嘴超标奢华酒店", "1300", 4.9)
        );
        SearchCandidateBundle bundle = new SearchCandidateBundle(
                outbound, inbound, hotels, List.of(),
                LocalDateTime.of(2026, 12, 22, 10, 0),
                LocalDateTime.of(2026, 12, 22, 10, 30));

        ItineraryPlannerEngine.PlanningResult result = engine.plan(order, policy, bundle, 3);

        assertFalse(result.degradedToManual());
        assertEquals(3, result.options().size());
        ItineraryPlannerEngine.PlannedOption top1 = result.options().get(0);
        assertTrue(top1.withinPolicy());
        assertEquals(PricingMode.REALTIME.getCode(), top1.detail().pricingMode());
        // 880 + 860 + 580*2 = 2900（时长最优且作息全黄金时段，综合分最高）
        assertEquals(new BigDecimal("2900"), top1.totalAmount());
        assertEquals(new BigDecimal("1740"), top1.detail().transportAmount());
        assertEquals(new BigDecimal("1160"), top1.detail().hotelAmount());
        assertTrue(top1.planSummary().contains("上海"));
        assertTrue(top1.planSummary().contains("2900"));

        // 高铁省钱方案（662 + 662 + 580*2 = 2484）应作为差异方案进入 Top 3
        assertTrue(result.options().stream()
                .anyMatch(o -> "TRAIN".equals(o.detail().outbound().mode())
                        && new BigDecimal("2484").compareTo(o.totalAmount()) == 0));

        // 红眼航班不得入选首选，且外币航班被硬过滤
        assertFalse("CA99".equals(top1.detail().outbound().code()));
        assertTrue(result.options().stream().noneMatch(o -> "DL1".equals(o.detail().outbound().code())));
        long distinctCombos = result.options().stream()
                .map(o -> o.detail().outbound().mode() + "|" + o.detail().hotel().name())
                .distinct()
                .count();
        assertTrue(distinctCombos >= 2);
    }

    @Test
    @DisplayName("当日往返：拦截返程早于去程到达2小时内的无效衔接，并跳过住宿计算")
    void plan_sameDayRoundTrip_rejectsInvalidTimeConnection() {
        TravelOrderRespVO sameDay = sampleOrder(startDate, startDate);
        TravelPolicy policy = TravelPolicy.defaultForCity("上海");

        List<TransportCandidate> outbound = List.of(
                train(startDate, "t-out", "G1", 8, 0, 12, 30, "662"));
        List<TransportCandidate> inbound = List.of(
                train(startDate, "t-in-too-early", "G2", 13, 0, 17, 30, "662"),
                train(startDate, "t-in-valid", "G4", 16, 0, 20, 30, "662"));
        SearchCandidateBundle bundle = new SearchCandidateBundle(
                outbound, inbound, List.of(hotel("h1", "某酒店", "500", 4.5)), List.of(),
                LocalDateTime.now(), LocalDateTime.now().plusMinutes(30));

        ItineraryPlannerEngine.PlanningResult result = engine.plan(sameDay, policy, bundle, 3);

        assertFalse(result.degradedToManual());
        assertEquals(1, result.options().size());
        assertEquals("G4", result.options().get(0).detail().inbound().code());
        assertNull(result.options().get(0).detail().hotel());
        assertEquals(new BigDecimal("1324"), result.options().get(0).totalAmount());
    }

    @Test
    @DisplayName("酒店候选缺失时降级按城市上限估算 PARTIAL_ESTIMATE，不阻塞方案产出")
    void plan_missingHotels_degradesToPartialEstimate() {
        TravelOrderRespVO order = sampleOrder(startDate, endDate);
        TravelPolicy policy = TravelPolicy.defaultForCity("上海");

        SearchCandidateBundle bundle = new SearchCandidateBundle(
                List.of(train(startDate, "t-out", "G1", 8, 0, 12, 28, "662")),
                List.of(train(endDate, "t-in", "G2", 14, 0, 18, 28, "662")),
                List.of(),
                List.of("酒店查询：上游限流"),
                LocalDateTime.now(), LocalDateTime.now().plusMinutes(30));

        ItineraryPlannerEngine.PlanningResult result = engine.plan(order, policy, bundle, 3);

        assertFalse(result.degradedToManual());
        assertEquals(1, result.options().size());
        ItineraryPlannerEngine.PlannedOption opt = result.options().get(0);
        assertEquals(PricingMode.PARTIAL_ESTIMATE.getCode(), opt.detail().pricingMode());
        // 662 + 662 + 700*2 = 2724
        assertEquals(new BigDecimal("2724"), opt.totalAmount());
        assertNull(opt.detail().hotel());
        assertTrue(opt.detail().policyNotes().stream().anyMatch(n -> n.contains("估算参考预算")));
    }

    @Test
    @DisplayName("旺季所有方案均超差标时仅返回最接近上限的 Top 2 并明确标记超标")
    void plan_allOverBudget_returnsClosestTop2WithViolationNotes() {
        TravelOrderRespVO order = sampleOrder(startDate, endDate);
        TravelPolicy policy = TravelPolicy.defaultForCity("上海");

        SearchCandidateBundle bundle = new SearchCandidateBundle(
                List.of(flight(startDate, "f-out", "MU5101", 9, 0, 11, 15, "1200", "CNY")),
                List.of(flight(endDate, "f-in", "MU5102", 15, 0, 17, 15, "1200", "CNY")),
                List.of(
                        hotel("h1", "超标酒店A", "900", 4.6),
                        hotel("h2", "超标酒店B", "1100", 4.8),
                        hotel("h3", "超标酒店C", "1500", 4.9)
                ),
                List.of(), LocalDateTime.now(), LocalDateTime.now().plusMinutes(30));

        ItineraryPlannerEngine.PlanningResult result = engine.plan(order, policy, bundle, 3);

        assertFalse(result.degradedToManual());
        assertEquals(2, result.options().size());
        assertFalse(result.options().get(0).withinPolicy());
        assertEquals("超标酒店A", result.options().get(0).detail().hotel().name());
        assertTrue(result.options().get(0).detail().policyNotes().stream().anyMatch(n -> n.contains("超出")));
    }

    @Test
    @DisplayName("缺少合规交通候选时触发手工规划降级标志")
    void plan_noCompliantTransport_degradesToManual() {
        TravelOrderRespVO order = sampleOrder(startDate, endDate);
        TravelPolicy policy = TravelPolicy.defaultForCity("上海");

        TransportCandidate businessFlight = new TransportCandidate(
                "f-biz", "FLIGHT", "MU1", "东航", "PEK", "SHA",
                startDate.atTime(9, 0), startDate.atTime(11, 15),
                135, "BUSINESS", new BigDecimal("2800"), "CNY", "search_flights");

        SearchCandidateBundle bundle = new SearchCandidateBundle(
                List.of(businessFlight), List.of(), List.of(), List.of(),
                LocalDateTime.now(), LocalDateTime.now().plusMinutes(30));

        ItineraryPlannerEngine.PlanningResult result = engine.plan(order, policy, bundle, 3);

        assertTrue(result.degradedToManual());
        assertTrue(result.options().isEmpty());
    }

    @Test
    @DisplayName("情景记忆加权：低价避坑酒店受硬惩罚排后，偏好或无避坑酒店排首选并附记忆依据")
    void plan_episodicAvoidPenalizesCheapHotelAndSurfacesEvidence() {
        TravelOrderRespVO order = sampleOrder(startDate, endDate);
        TravelPolicy policy = TravelPolicy.defaultForCity("上海");

        SearchCandidateBundle bundle = new SearchCandidateBundle(
                List.of(train(startDate, "t-out", "G1", 8, 0, 12, 28, "662")),
                List.of(train(endDate, "t-in", "G2", 14, 0, 18, 28, "662")),
                List.of(
                        hotel("h-bad", "上海踩坑廉价酒店", "420", 4.1),
                        hotel("h-good", "上海静安协议商务酒店", "580", 4.7)
                ),
                List.of(), LocalDateTime.now(), LocalDateTime.now().plusMinutes(30));

        OffsetDateTime recTime = OffsetDateTime.of(2026, 12, 10, 9, 0, 0, 0, ZoneOffset.UTC);
        List<EpisodicMemoryRecord> memories = List.of(
                new EpisodicMemoryRecord(1L, "EPISODIC", "上海", "踩坑廉价酒店",
                        "临街隔音极差且热水不稳定", 5, null, recTime, 0.0, "AVOID"),
                new EpisodicMemoryRecord(2L, "EPISODIC", "上海", "静安协议商务酒店",
                        "近客户办公楼且早餐丰富", 4, null, recTime, 0.0, "PREFER")
        );

        ItineraryPlannerEngine.PlanningResult result = engine.plan(order, policy, bundle, 3, memories);

        assertFalse(result.degradedToManual());
        assertEquals(2, result.options().size());
        ItineraryPlannerEngine.PlannedOption top1 = result.options().get(0);
        assertEquals("上海静安协议商务酒店", top1.detail().hotel().name());
        assertTrue(top1.detail().memoryHits().stream().anyMatch(h -> h.contains("偏好加分")));

        ItineraryPlannerEngine.PlannedOption top2 = result.options().get(1);
        assertEquals("上海踩坑廉价酒店", top2.detail().hotel().name());
        assertTrue(top2.detail().memoryHits().stream().anyMatch(h -> h.contains("避坑惩罚") && h.contains("2026-12-10")));
    }

    private TravelOrderRespVO sampleOrder(LocalDate start, LocalDate end) {
        return TravelOrderRespVO.builder()
                .orderNo("TRV-20261225-0001")
                .originCity("北京")
                .destCity("上海")
                .startDate(start)
                .endDate(end)
                .status(TravelOrderStatus.APPROVED.getCode())
                .build();
    }

    private TransportCandidate train(
            LocalDate date, String id, String code, int depH, int depM, int arrH, int arrM, String price) {
        LocalDateTime dep = date.atTime(depH, depM);
        LocalDateTime arr = date.atTime(arrH, arrM);
        return new TransportCandidate(
                id, "TRAIN", code, "铁路", "北京南", "上海虹桥",
                dep, arr, 268, "SECOND_CLASS", new BigDecimal(price), "CNY", "get-tickets");
    }

    private TransportCandidate flight(
            LocalDate date, String id, String code, int depH, int depM, int arrH, int arrM, String price, String currency) {
        LocalDateTime dep = date.atTime(depH, depM);
        LocalDateTime arr = date.atTime(arrH, arrM);
        return new TransportCandidate(
                id, "FLIGHT", code, "东航", "PEK", "SHA",
                dep, arr, 135, "ECONOMY",
                "CNY".equals(currency) ? new BigDecimal(price) : null, currency, "search_flights");
    }

    private HotelCandidate hotel(String id, String name, String nightlyPrice, double rating) {
        BigDecimal nightly = new BigDecimal(nightlyPrice);
        return new HotelCandidate(
                id, "ent-" + id, name, "静安区",
                nightly, 2, nightly.multiply(BigDecimal.valueOf(2)),
                rating, "HOTELS", "LIST_ESTIMATE");
    }
}
