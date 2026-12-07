package com.example.AppleBot.enums;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;

@Getter
@RequiredArgsConstructor
public enum TravelBookingType {

    FLIGHT("FLIGHT", "机票"),
    TRAIN("TRAIN","火车票"),
    HOTEL("HOTEL", "酒店");
    private final String code;
    private final String label;

    public boolean matches(String type) {
        return code.equalsIgnoreCase(type);
    }

    public static Optional<TravelBookingType> fromCode(String code) {
        if (code == null || code.isBlank()) {
            return Optional.empty();
        }
        String normalized = code.trim().toUpperCase(Locale.ROOT);
        return Arrays.stream(values())
                .filter(item -> item.code.equals(normalized))
                .findFirst();
    }

    public static String resolveLabel(String code) {
        return fromCode(code).map(TravelBookingType::getLabel).orElse(code == null ? "" : code);
    }
}
