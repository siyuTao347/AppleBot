package com.example.AppleBot.enums;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

@Getter
@RequiredArgsConstructor
public enum FeishuChatType {

    P2P("p2p");

    private final String value;

    public boolean matches(String chatType) {
        return value.equals(chatType);
    }
}
