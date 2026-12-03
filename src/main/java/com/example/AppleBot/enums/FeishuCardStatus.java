package com.example.AppleBot.enums;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

@Getter
@RequiredArgsConstructor
public enum FeishuCardStatus {

    THINKING("正在思考…"),
    PROCESSING("正在处理："),
    EXECUTING("正在执行："),
    UPDATING_TASKS("正在更新任务进度…"),
    STOPPED("已停止"),
    FAILED("生成中断"),
    SUMMARIZING("正在汇总结果"),
    COMPLETED("已完成");

    private final String text;

    public String withDetail(String detail) {
        return text + detail;
    }
}
