package com.example.AppleBot.enums.agentEnums;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

@Getter
@RequiredArgsConstructor
public enum UserAgentStatus {
    STATUS_ENABLED(1),
    STATUS_DISABLED(0);
    private final int value;
}
