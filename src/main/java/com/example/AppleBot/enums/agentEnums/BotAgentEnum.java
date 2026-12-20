package com.example.AppleBot.enums.agentEnums;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

@Getter
@RequiredArgsConstructor
public enum BotAgentEnum {

    MASTER("masterAgent", "主控助手", "master"),
    ITINERARY_MANAGE("travelOrderAgent", "差旅单助手", "travel-order"),
    PLAN_TRAVEL("planTravelAgent", "规划差旅行程助手", "plan"),
    CONSULT_TRAVEL("consultAgent", "差旅政策咨询助手", "consult"),
    BOOKING_TRAVEL("bookingAgent", "机酒预订助手", "booking");
    private final String agentId;
    private final String displayName;
    private final String promptKey;

    public static String resolveDisplayName(String sourceOrAgentId) {
        if(sourceOrAgentId == null || sourceOrAgentId.isEmpty()) {
            return "";
        }
        String trimmed = sourceOrAgentId.trim();
        int slashIdx = trimmed.lastIndexOf('/');
        String agentId = slashIdx >= 0 ?
                trimmed.substring(slashIdx + 1).trim() : trimmed;
        if (agentId.isEmpty()) {
            return "";
        }
        for (BotAgentEnum item : values()) {
            if (item.agentId.equals(agentId)) {
                return item.displayName;
            }
        }
        return agentId;
    }
}
