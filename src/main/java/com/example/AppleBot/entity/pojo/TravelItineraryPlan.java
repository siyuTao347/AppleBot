package com.example.AppleBot.entity.pojo;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 差旅行程规划方案表（travel_itinerary_plan）。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("travel_itinerary_plan")
public class TravelItineraryPlan {

    /** 方案主键ID */
    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    /** 方案编号（如 PLN-20261128-0001） */
    private String planNo;

    /** 关联差旅单号 */
    private String orderNo;

    /** 所属员工ID（关联 user_account.id） */
    private Long userId;

    /** 方案详情（交通/酒店/时间安排） */
    private String planSummary;

    /** 结构化行程明细 JSON */
    private String planDetailJson;

    /** 预估总费用（元） */
    private BigDecimal estimatedAmount;

    /** 定价模式：REALTIME / PARTIAL_ESTIMATE / ESTIMATED */
    private String pricingMode;

    /** 实时候选报价有效截止时间 */
    private LocalDateTime candidateExpiresAt;

    /** 审核状态：PENDING-待审，PASSED-通过，REJECTED-驳回 */
    private String reviewStatus;

    /** 六维审核/主观评估意见 */
    private String reviewComment;

    /** 是否被用户选定：1-是，0-否 */
    private Integer selected;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
