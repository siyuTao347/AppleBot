package com.example.AppleBot.enums;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.time.Duration;

@Getter
@RequiredArgsConstructor
public enum FeishuRedisKey {

    DEDUP_EVENT("feishu:dedup:evt:", Duration.ofMinutes(10)),
    DEDUP_MESSAGE("feishu:dedup:msg:", Duration.ofMinutes(10)),
    CONVERSATION_LOCK("applebot:lock:conversation:", null),
    USER_BIND_LOCK("applebot:lock:bind:", null),
    ACTIVE_TURN("applebot:turn:active:", Duration.ofMinutes(15)),
    PENDING_INTERACTION("applebot:hitl:pending:", Duration.ofMinutes(30)),
    TURN_INTERRUPT_TOPIC("applebot:turn:interrupt", null);

    private final String prefix;
    private final Duration ttl;

    public String key(String suffix) {
        return prefix + suffix;
    }
}
