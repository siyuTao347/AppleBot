package com.example.AppleBot.enums.agentEnums;

import com.example.AppleBot.enums.TravelOrderStatus;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.util.Arrays;
import java.util.Optional;

@Getter
@RequiredArgsConstructor
public enum ItineraryPlanReviewStatus {

    PENDING("PENDING", "待审"),
    PASSED("PASSED", "通过"),
    REJECTED("REJECTED", "拒绝");

    private final String code;
    private final String name;

    public boolean matches(String status) {
        return code.equals(status);
    }

}
