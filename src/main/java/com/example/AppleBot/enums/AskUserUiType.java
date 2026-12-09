package com.example.AppleBot.enums;

import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.util.StringUtils;

import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * ask_user 交互卡片支持的 7 种前端组件类型。
 */
@Getter
@RequiredArgsConstructor
public enum AskUserUiType {

    TEXT("text"),
    NUMBER("number"),
    SELECT("select"),
    MULTI_SELECT("multi_select"),
    CONFIRM("confirm"),
    DATE("date"),
    FORM("form");

    public static final AskUserUiType DEFAULT = TEXT;

    private final String code;

    public boolean matches(String raw) {
        return StringUtils.hasText(raw) && code.equalsIgnoreCase(raw.trim());
    }

    public boolean isChoiceType() {
        return this == SELECT || this == MULTI_SELECT;
    }

    public static Optional<AskUserUiType> fromCode(String raw) {
        if (!StringUtils.hasText(raw)) {
            return Optional.empty();
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        return Arrays.stream(values())
                .filter(item -> item.code.equals(normalized))
                .findFirst();
    }

    public static AskUserUiType resolveOrDefault(String raw) {
        return fromCode(raw).orElse(DEFAULT);
    }

    public static String supportedCodesText() {
        return Arrays.stream(values())
                .map(AskUserUiType::getCode)
                .collect(Collectors.joining("、"));
    }
}
