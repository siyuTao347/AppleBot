package com.example.AppleBot.enums;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

@Getter
@RequiredArgsConstructor
public enum BotAgentEnum {

    MASTER("masterAgent");

    private final String agentId;
}
