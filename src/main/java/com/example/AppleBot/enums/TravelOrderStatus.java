package com.example.AppleBot.enums;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.util.Arrays;
import java.util.Optional;

@Getter
@RequiredArgsConstructor
public enum TravelOrderStatus {

    DRAFT("DRAFT", "草稿（待确认）"),
    PENDING_APPROVAL("PENDING_APPROVAL", "审批中"),
    APPROVED("APPROVED", "已批准"),
    CANCELLED("CANCELLED", "已取消");

    private final String code;
    private final String label;

    public boolean matches(String status) {
        return code.equals(status);
    }

    public static Optional<TravelOrderStatus> fromCode(String code) {
        if (code == null) {
            return Optional.empty();
        }
        return Arrays.stream(values())
                .filter(s -> s.code.equals(code))
                .findFirst();
    }

    public static String resolveLabel(String code) {
        return fromCode(code).map(TravelOrderStatus::getLabel).orElse(code == null ? "" : code);
    }
}
