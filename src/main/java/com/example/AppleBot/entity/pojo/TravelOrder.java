package com.example.AppleBot.entity.pojo;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 差旅申请单表（travel_order）。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("travel_order")
public class TravelOrder {

    /** 差旅单主键ID */
    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    /** 差旅单号（如 TRV-20261128-0001） */
    private String orderNo;

    /** 申请人员工ID（关联 user_account.id） */
    private Long userId;

    /** 申请人工号（冗余便于展示与审计） */
    private String empNo;

    /** 出发城市 */
    private String originCity;

    /** 目的城市 */
    private String destCity;

    /** 出发日期 */
    private LocalDate startDate;

    /** 返程日期 */
    private LocalDate endDate;

    /** 出差事由 */
    private String reason;

    /** 状态：DRAFT-草稿，PENDING_APPROVAL-审批中，APPROVED-已批准，CANCELLED-已取消 */
    private String status;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
