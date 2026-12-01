package com.example.AppleBot.entity.pojo;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.example.AppleBot.enums.ChatTurnStatus;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("chat_turn")
public class ChatTurn {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String turnId;
    private Long userId;
    private String sessionId;
    private String sourceMessageId;
    private String question;
    private String answer;
    private ChatTurnStatus status;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
