package com.example.AppleBot.enums;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

@Getter
@RequiredArgsConstructor
public enum TravelIntentEnum {

    TRAVEL_APPLY("差旅单申请/查询/修改/取消",BotAgentEnum.ITINERARY_MANAGE),
    ITINERARY_PLAN("行程规划/比价",BotAgentEnum.PLAN_TRAVEL),
    BOOKING("机票/酒店预订/取消", BotAgentEnum.BOOKING_TRAVEL),
    GENERAL_CHAT("打招呼/闲聊/身份询问",BotAgentEnum.MASTER),
    POLICY_CONSULT("差旅政策/报销标准咨询",BotAgentEnum.CONSULT_TRAVEL);
    private final String desc;
    private final BotAgentEnum botAgent;
}
