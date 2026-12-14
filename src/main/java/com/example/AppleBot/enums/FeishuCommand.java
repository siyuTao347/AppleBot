package com.example.AppleBot.enums;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.time.Duration;

@Getter
@RequiredArgsConstructor
public enum FeishuCommand {

    NEW_SESSION("/new", "已开启新会话，请开始提问。"),
    LIST_SESSIONS("/sessions", "使用 /resume 会话ID 切换会话。"),
    SHOW_PREFS("/prefs", "当前暂无已保存的差旅偏好。可用 `/pref 偏好内容` 直接设置，或在对话中告诉我。"),
    SET_PREF("/pref", "用法：/pref 优先高铁一等座；酒店需含早"),
    FORGET_PREFS("/forget", "已清空您的长期差旅偏好与历史偏好笔记。"),
    RESUME_SESSION("/resume", "用法：/resume 会话ID");

    private final String command;
    private final String replyText;

    public boolean matches(String input) {
        return command.equalsIgnoreCase(input);
    }
}
