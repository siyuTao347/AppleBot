package com.example.AppleBot.tools.planner.model;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 单次差旅规划拉取并缓存的实时候选快照。
 */
public record SearchCandidateBundle(
        List<TransportCandidate> outbound,
        List<TransportCandidate> inbound,
        List<HotelCandidate> hotels,
        List<String> degradationNotes,
        LocalDateTime fetchedAt,
        LocalDateTime expiresAt
) {}
