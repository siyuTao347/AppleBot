package com.example.AppleBot.tools.planner.model;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 标准化交通候选（统一映射 12306 火车票与 fli 机票结果）。
 */
public record TransportCandidate(
        String candidateId,
        String mode,
        String code,
        String carrier,
        String departHub,
        String arriveHub,
        LocalDateTime departTime,
        LocalDateTime arriveTime,
        int durationMinutes,
        String seatOrCabin,
        BigDecimal priceCny,
        String originalCurrency,
        String sourceTool
) {}
