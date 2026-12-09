package com.example.AppleBot.entity.record;

import io.agentscope.core.message.ToolUseBlock;

public record PendingHitlPrompt(
        Kind kind,
        String targetAgentId,
        String targetSessionId,
        ToolUseBlock toolCall) {
    public enum Kind {
        CONFIRM,
        ASK_USER
    }
}
