package com.example.AppleBot.enums;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

@Getter
@RequiredArgsConstructor
public enum FeishuCardElement {

    STATUS("status_md"),
    TASK_LIST("task_md"),
    CONTENT("content_md"),
    STOP_BUTTON("stop_btn");
    private final String elementId;
}
