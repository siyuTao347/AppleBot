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
        ToolUseBlock toolCall)
{ }
