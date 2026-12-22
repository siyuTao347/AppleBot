package com.example.AppleBot.tools.planner.model;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 落库于 travel_itinerary_plan.plan_detail_json 的结构化方案明细。
 */
public record ItineraryPlanDetail(
        TransportCandidate outbound,
        TransportCandidate inbound,
        HotelCandidate hotel,
        BigDecimal transportAmount,
        BigDecimal hotelAmount,
        BigDecimal totalAmount,
        String pricingMode,
        List<String> policyNotes,
        List<String> memoryHits,
        Map<String, Double> scoreBreakdown,
        LocalDateTime candidateExpiresAt
) {
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    public String toJson() {
        try {
            return MAPPER.writeValueAsString(this);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("序列化行程方案明细失败", e);
        }
    }

    public static ItineraryPlanDetail fromJson(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return MAPPER.readValue(json, ItineraryPlanDetail.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("反序列化行程方案明细失败", e);
        }
    }
}
