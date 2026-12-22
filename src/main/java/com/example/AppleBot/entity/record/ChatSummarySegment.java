package com.example.AppleBot.entity.record;

import java.util.List;

public record ChatSummarySegment(Long id, String summary) {
    public static final int PAGE_SIZE = 12;

    /** 按时间正序展示，额外读取一条判断是否还有更早的目录。 */
    public static String directory(List<ChatSummarySegment> newestFirst) {
        int count = Math.min(PAGE_SIZE, newestFirst.size());
        StringBuilder text = new StringBuilder();
        if (newestFirst.size() > count) {
            text.append("更早目录可调用 list_history_segments，before_id=S")
                    .append(newestFirst.get(count - 1).id()).append('\n');
        }
        for (var segment : newestFirst.subList(0, count).reversed()) {
            text.append('S').append(segment.id()).append(" | ")
                    .append(segment.summary().replaceAll("\\s+", " ")).append('\n');
        }
        return text.toString().stripTrailing();
    }
}
