package com.example.AppleBot.enums;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.util.Arrays;
import java.util.Optional;

@Getter
@RequiredArgsConstructor
public enum TravelBookingStatus {

    CONFIRMED("CONFIRMED", "已确认"),
    CANCELLED("CANCELLED", "已取消");

    private final String code;
    private final String label;

    public boolean matches(String status) {
        return code.equals(status);
    }

    public static Optional<TravelBookingStatus> fromCode(String code) {
        if (code == null) {
            return Optional.empty();
        }
        return Arrays.stream(values())
                .filter(item -> item.code.equals(code))
                .findFirst();
    }

    public static String resolveLabel(String code) {
        return fromCode(code).map(TravelBookingStatus::getLabel).orElse(code == null ? "" : code);
    }
}
