package com.example.AppleBot.enums;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

@Getter
@RequiredArgsConstructor
public enum FeishuReplyText {

    ACTION_RECEIVED("已收到操作"),
    TURN_ENDED("该回复已结束"),
    STOPPING("正在停止…"),
    PROCESS_ERROR("处理消息出错，请稍后重试"),
    STREAM_ERROR("生成回复时出现异常，请稍后重试。"),
    USER_UNBOUND("飞书账号尚未绑定系统员工信息，请联系管理员"),
    EMPTY_REPLY("（无回复内容）"),
    CONVERSATION_BUSY("当前聊天仍在处理中，请等待回复完成或先停止生成后再试。"),
    NO_SESSIONS("暂无历史会话，直接提问即可创建会话。"),
    TRAVEL_ORDER_CONFIRMED("差旅申请单已提交审批"),
    TRAVEL_ORDER_FEEDBACK_RECEIVED("已收到修改反馈，正在为您重新处理…"),
    TRAVEL_ORDER_FEEDBACK_EMPTY("请填写需要修改的具体内容后再提交"),
    TRAVEL_ORDER_NOT_DRAFT("该差旅申请单已非草稿状态，无法修改"),
    TRAVEL_ORDER_NOT_FOUND("未找到对应的差旅申请单");
    private final String text;
}
