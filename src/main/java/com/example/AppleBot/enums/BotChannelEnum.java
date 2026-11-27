package com.example.AppleBot.enums;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

@Getter
@RequiredArgsConstructor
public enum BotChannelEnum {

    FEISHU("feishu", "feishu-bot-ws");

    private final String channelId;
    private final String wsThreadName;
}
