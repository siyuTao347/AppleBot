package com.example.AppleBot.enums;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

@Getter
@RequiredArgsConstructor
public enum FeishuCommand {

    NEW_SESSION("/new", "已开启新会话，请开始提问。"),
    LIST_SESSIONS("/sessions", "使用 /resume 会话ID 切换会话。"),
    RESUME_SESSION("/resume", "用法：/resume 会话ID");

    private final String command;
    private final String replyText;

    public boolean matches(String input) {
        return command.equalsIgnoreCase(input);
    }
}
