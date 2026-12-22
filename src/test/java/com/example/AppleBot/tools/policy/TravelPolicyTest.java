package com.example.AppleBot.tools.policy;

import com.example.AppleBot.enums.PricingMode;
import com.example.AppleBot.tools.planner.model.HotelCandidate;
import com.example.AppleBot.tools.planner.model.ItineraryPlanDetail;
import com.example.AppleBot.tools.planner.model.TransportCandidate;
import com.example.AppleBot.tools.spi.TravelPolicyProvider;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TravelPolicyTest {

    @Test
    @DisplayName("城市差标分级：兼容直辖市/后缀与默认兜底")
    void defaultForCity_matchesTierCapsAndNormalizesSuffix() {
        TravelPolicy shanghai = TravelPolicy.defaultForCity(" 上海市 ");
        assertEquals("TIER_1", shanghai.cityTier());
        assertEquals(new BigDecimal("700"), shanghai.hotelNightlyCap());
        assertEquals(new BigDecimal("1200"), shanghai.dailyTotalCap());

        TravelPolicy hangzhou = TravelPolicy.defaultForCity("杭州");
        assertEquals("NEW_TIER_1", hangzhou.cityTier());
        assertEquals(new BigDecimal("550"), hangzhou.hotelNightlyCap());

        TravelPolicy other = TravelPolicy.defaultForCity("绵阳");
        assertEquals("OTHER", other.cityTier());
        assertEquals(new BigDecimal("450"), other.hotelNightlyCap());

        assertEquals("OTHER", TravelPolicy.defaultForCity(null).cityTier());

        TravelPolicyProvider provider = (userId, topic, city) -> "";
        assertEquals(shanghai, provider.resolvePolicy("1", "上海"));
    }

    @Test
    @DisplayName("方案结构化明细：LocalDateTime 与嵌套候选往返序列化一致")
    void itineraryPlanDetail_jsonRoundTrip() {
        LocalDateTime depart = LocalDateTime.of(2026, 12, 25, 8, 30);
        LocalDateTime arrive = LocalDateTime.of(2026, 12, 25, 10, 45);
        LocalDateTime expires = LocalDateTime.of(2026, 12, 22, 15, 10);

        TransportCandidate outbound = new TransportCandidate(
                "trn-1", "TRAIN", "G1", "铁路", "北京南", "上海虹桥",
                depart, arrive, 255, "SECOND_CLASS", new BigDecimal("662"), "CNY", "get-tickets");
        HotelCandidate hotel = new HotelCandidate(
                "htl-1", "ent-1", "静安协议酒店", "静安区",
                new BigDecimal("580"), 2, new BigDecimal("1160"), 4.7, "HOTELS", "ROOM_EXACT");
        ItineraryPlanDetail detail = new ItineraryPlanDetail(
                outbound, null, hotel,
                new BigDecimal("662"), new BigDecimal("1160"), new BigDecimal("1822"),
                PricingMode.REALTIME.getCode(),
                List.of("符合一线城市 700 元/晚住宿标准"),
                List.of(),
                Map.of("cost", 0.85, "schedule", 0.90),
                expires);

        String json = detail.toJson();
        ItineraryPlanDetail parsed = ItineraryPlanDetail.fromJson(json);

        assertEquals(detail, parsed);
        assertNull(ItineraryPlanDetail.fromJson("   "));
    }

    @Test
    @DisplayName("PricingMode 大小写归一化与标签解析")
    void pricingMode_parsesSafely() {
        assertEquals(PricingMode.REALTIME, PricingMode.fromCode(" realtime ").orElseThrow());
        assertTrue(PricingMode.PARTIAL_ESTIMATE.matches("partial_estimate"));
        assertTrue(PricingMode.fromCode("UNKNOWN").isEmpty());
        assertEquals("实时报价", PricingMode.resolveLabel("REALTIME"));
    }
}
