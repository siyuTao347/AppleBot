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
    LTM_GOLDEN_PROFILE("applebot:ltm:golden:", Duration.ofMinutes(30)),
    LTM_DREAM_DEBOUNCE("applebot:ltm:dream:debounce", null),
    LTM_DREAM_LOCK("applebot:ltm:dream:lock:", Duration.ofSeconds(60)),
    ACTIVE_TURN("applebot:turn:active:", Duration.ofMinutes(15)),
    STM_WORK_STATE("applebot:stm:workstate:", Duration.ofHours(24)),
    LTM_EPISODIC_DEBOUNCE("applebot:ltm:episodic:debounce", null),
    LTM_EPISODIC_LOCK("applebot:ltm:episodic:lock:", Duration.ofSeconds(60)),
    STM_SUMMARY_LOCK("applebot:stm:summary:lock:", Duration.ofSeconds(60)),
    PENDING_INTERACTION("applebot:hitl:pending:", Duration.ofMinutes(60)),
    PLANNER_CANDIDATES("applebot:planner:candidates:", Duration.ofMinutes(30)),
    PLANNER_IDEMPOTENCY_LOCK("applebot:lock:planner:", null),
    TOOL_TURN_CACHE("applebot:tool:turn:", Duration.ofMinutes(10)),
    TURN_INTERRUPT_TOPIC("applebot:turn:interrupt", null);
    private final String prefix;
    private final Duration ttl;

    public String key(String suffix) {
        return prefix + suffix;
    }
}
