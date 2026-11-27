package com.example.AppleBot.enums;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

@Getter
@RequiredArgsConstructor
public enum FeishuCommand {

    NEW_SESSION("/new", "已开启新会话，请开始提问。");

    private final String command;
    private final String replyText;

    public boolean matches(String input) {
        return command.equalsIgnoreCase(input);
    }
}
