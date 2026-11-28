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
    USER_UNBOUND("飞书账号尚未绑定系统员工信息"),
    EMPTY_REPLY("（无回复内容）");
    private final String text;
}
