package com.example.AppleBot.entity.pojo;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * 员工账号与飞书身份绑定表（user_account）。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("user_account")
public class UserAccount {

    /** 员工主键ID（映射为 Agent userId） */
    @TableId(value = "id", type = IdType.AUTO)
    private Long userId;

    private String empNo;

    private String name;

    private String phone;

    private String email;

    private String feishuOpenId;

    /** 状态：1-启用，0-停用 */
    private Integer status;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
