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
@TableName("user_golden_profile")
public class UserGoldenProfile {

    // Non-auto-increment PK: IdType.INPUT prevents MyBatis-Plus ASSIGN_ID from overwriting userId
    @TableId(value = "user_id", type = IdType.INPUT)
    private Long userId;
    private String summaryText;
    private Integer version;
    private LocalDateTime lastDreamAt;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
