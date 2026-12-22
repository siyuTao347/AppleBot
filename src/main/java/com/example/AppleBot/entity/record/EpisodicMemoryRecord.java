package com.example.AppleBot.entity.record;

import java.time.OffsetDateTime;
import java.util.Locale;

public record EpisodicMemoryRecord(
        Long id,
        String memoryType,
        String city,             // 可选，如 深圳
        String entityName,       // 可选，如 某酒店/某客户
        String content,          // 脱敏净化后的事实（<= 300 字）
        int importance,          // 1~5
        Integer ttlDays,         // 写入时用：临时事件有效天数，null 为长期有效
        OffsetDateTime createdAt,// 检索/展示时用
        double score,            // 检索时用：混合重排综合得分
        String polarity          // 极性：AVOID / PREFER / NEUTRAL
) {
    public EpisodicMemoryRecord {
        polarity = normalizePolarity(polarity);
    }

    /** 兼容旧调用的 9 参构造器，默认极性为 NEUTRAL。 */
    public EpisodicMemoryRecord(
            Long id,
            String memoryType,
            String city,
            String entityName,
            String content,
            int importance,
            Integer ttlDays,
            OffsetDateTime createdAt,
            double score) {
        this(id, memoryType, city, entityName, content, importance, ttlDays, createdAt, score, "NEUTRAL");
    }

    public static String normalizePolarity(String raw) {
        if (raw == null) {
            return "NEUTRAL";
        }
        String up = raw.trim().toUpperCase(Locale.ROOT);
        return ("AVOID".equals(up) || "PREFER".equals(up)) ? up : "NEUTRAL";
    }
}
