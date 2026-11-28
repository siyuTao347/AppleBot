package com.example.AppleBot.enums;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

@Getter
@RequiredArgsConstructor
public enum FeishuCardAction {

    STOP("stop", "停止生成"),
    CONFIRM_TRAVEL_ORDER("confirm_travel_order", "确认提交审批"),
    FEEDBACK_TRAVEL_ORDER("feedback_travel_order", "反馈修改");

    public static final String ACTION_KEY = "action";
    public static final String TURN_ID_KEY = "turnId";
    public static final String ORDER_NO_KEY = "orderNo";
    public static final String FEEDBACK_FORM_NAME = "travel_order_feedback_form";
    public static final String FEEDBACK_INPUT_NAME = "feedback";
    public static final String FEEDBACK_SUBMIT_NAME = "travel_order_feedback_submit";

    private final String code;
    private final String buttonText;

    public boolean matches(String action) {
        return code.equals(action);
    }
}
