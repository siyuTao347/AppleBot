package com.example.AppleBot.entity.pojo;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("chat_session")
public class ChatSession {
    @TableId(type = IdType.INPUT)
    private String sessionId;
    private Long userId;
    private String channelId;
    private String chatId;
    private String title;
    private Boolean isCurrent;
    private String runningSummary;
    private String workStateJson;
    private Long summaryUptoTurnId;
    private Integer summaryVersion;
    private LocalDateTime summaryUpdatedAt;
    private Long episodicUptoTurnId;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
