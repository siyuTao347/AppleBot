package com.example.AppleBot.entity.pojo;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("user_memory_dream_log")
public class UserMemoryDreamLog {

    @TableId(type = IdType.AUTO)
    private Long id;
    private Long userId;
    private String triggerType;
    private String consumedNoteIds;
    private String beforeSummary;
    private String afterSummary;
    private String conflictNotes;
    private Integer costMs;
    private LocalDateTime createdAt;
}
