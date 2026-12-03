package com.example.AppleBot.enums;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.util.Arrays;
import java.util.Optional;

@Getter
@RequiredArgsConstructor
public enum ItineraryPlanReviewStatus {

    PENDING("PENDING", "待审核"),
    PASSED("PASSED", "审核通过"),
    REJECTED("REJECTED", "审核驳回");

    private final String code;
    private final String label;

    public boolean matches(String status) {
        return code.equals(status);
    }

    public static Optional<ItineraryPlanReviewStatus> fromCode(String code) {
        if (code == null) {
            return Optional.empty();
        }
        return Arrays.stream(values())
                .filter(s -> s.code.equals(code))
                .findFirst();
    }

    public static String resolveLabel(String code) {
        return fromCode(code).map(ItineraryPlanReviewStatus::getLabel).orElse(code == null ? "" : code);
    }
}
