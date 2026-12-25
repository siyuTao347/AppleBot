package com.example.AppleBot.entity.record;

import io.agentscope.core.message.ToolUseBlock;

public record PendingInteraction(
        String interactionId,
        PendingHitlPrompt.Kind kind,
        String userId,
        String sessionId,
        String chatId,
        String targetAgentId,
        String targetSessionId,
        String uiType,
        ToolUseBlock toolCall,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        String traceId) {
    public PendingInteraction(String interactionId, PendingHitlPrompt.Kind kind, String userId,
                              String sessionId, String chatId, String targetAgentId, String targetSessionId,
                              String uiType, ToolUseBlock toolCall) {
        this(interactionId, kind, userId, sessionId, chatId, targetAgentId, targetSessionId, uiType, toolCall, null);
    }
}
