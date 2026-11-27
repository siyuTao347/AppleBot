package com.example.AppleBot.enums;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

@Getter
@RequiredArgsConstructor
public enum FeishuMsgType {

    TEXT("text"),
    INTERACTIVE("interactive");

    private final String value;

    public boolean matches(String msgType) {
        return value.equals(msgType);
    }
}
