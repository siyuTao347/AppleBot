package com.example.AppleBot.enums;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

@Getter
@RequiredArgsConstructor
public enum FeishuCardAction {

    STOP("stop", "停止生成");

    public static final String ACTION_KEY = "action";
    public static final String TURN_ID_KEY = "turnId";

    private final String code;
    private final String buttonText;

    public boolean matches(String action) {
        return code.equals(action);
    }
}
