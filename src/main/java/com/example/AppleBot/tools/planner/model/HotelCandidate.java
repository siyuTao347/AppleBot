package com.example.AppleBot.tools.planner.model;

import java.math.BigDecimal;

/**
 * 标准化酒店候选（映射 stays 酒店结果）。
 */
public record HotelCandidate(
        String candidateId,
        String entityKey,
        String name,
        String area,
        BigDecimal nightlyPriceCny,
        int nights,
        BigDecimal totalPriceCny,
        Double rating,
        String propertyType,
        String pricePrecision
) {}
