package com.example.AppleBot.enums;
import com.example.AppleBot.enums.agentEnums.BotAgentEnum;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

@Getter
@RequiredArgsConstructor
public enum TravelIntentEnum {

    TRAVEL_APPLY("差旅单申请、修改、取消，以及具体申请单的查询和审批进度", BotAgentEnum.ITINERARY_MANAGE),
    ITINERARY_PLAN("差旅规划、路线或住宿区域推荐、方案比较、比价、行程安排",BotAgentEnum.PLAN_TRAVEL),
    BOOKING("机票/火车票/酒店/用车的具体票源、房源、价格查询，以及预订或退改", BotAgentEnum.BOOKING_TRAVEL),
    GENERAL_CHAT("打招呼/闲聊/身份询问，以及与企业差旅无关的诉求",BotAgentEnum.MASTER),
    POLICY_CONSULT("差旅标准、报销规则、补贴政策、通用审批流程和时长咨询",BotAgentEnum.CONSULT_TRAVEL);
    private final String desc;
    private final BotAgentEnum botAgent;
}
