package com.example.AppleBot.entity.record;

import java.time.OffsetDateTime;

public record EpisodicMemoryRecord(
        Long id,
        String memoryType,
        String city,             // 可选，如 深圳
        String entityName,       // 可选，如 某酒店/某客户
        String content,          // 脱敏净化后的事实（<= 300 字）
        int importance,          // 1~5
        Integer ttlDays,         // 写入时用：临时事件有效天数，null 为长期有效
        OffsetDateTime createdAt,// 检索/展示时用
        double score             // 检索时用：混合重排综合得分
) {}
