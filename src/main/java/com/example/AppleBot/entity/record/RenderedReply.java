package com.example.AppleBot.entity.record;

import com.example.AppleBot.enums.ChatTurnStatus;

import java.util.List;

public record RenderedReply(
        String text,
        ChatTurnStatus status,
        List<String> draftOrderNos,
        PendingHitlPrompt pendingHitl) {
    public RenderedReply(String text, ChatTurnStatus status, List<String> draftOrderNos) {
        this(text, status, draftOrderNos, null);
    }
}
