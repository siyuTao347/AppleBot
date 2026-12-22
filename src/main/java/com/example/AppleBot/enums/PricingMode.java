package com.example.AppleBot.enums;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;

@Getter
@RequiredArgsConstructor
public enum PricingMode {

    REALTIME("REALTIME", "实时报价"),
    PARTIAL_ESTIMATE("PARTIAL_ESTIMATE", "部分参考预算"),
    ESTIMATED("ESTIMATED", "人工预估");

    private final String code;
    private final String label;

    public boolean matches(String value) {
        return code.equalsIgnoreCase(value);
    }

    public static Optional<PricingMode> fromCode(String code) {
        if (code == null || code.isBlank()) {
            return Optional.empty();
        }
        String normalized = code.trim().toUpperCase(Locale.ROOT);
        return Arrays.stream(values())
                .filter(item -> item.code.equals(normalized))
                .findFirst();
    }

    public static String resolveLabel(String code) {
        return fromCode(code).map(PricingMode::getLabel).orElse(code == null ? "" : code);
    }
}
