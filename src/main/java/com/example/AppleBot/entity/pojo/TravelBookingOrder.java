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
 * 差旅预订订单表（travel_booking_order）。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("travel_booking_order")
public class TravelBookingOrder {

    /** 预订记录主键ID */
    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    /** 系统预订号（如 BKG-20261128-0001） */
    private String bookingNo;

    /** 关联差旅单号 */
    private String orderNo;

    /** 下单员工ID（关联 user_account.id） */
    private Long userId;

    /** 预订类型：FLIGHT-机票，HOTEL-酒店 */
    private String bookingType;

    /** 外部供应商订单号 */
    private String providerOrderNo;

    /** 预订项描述（如 MU5101 北京-上海） */
    private String itemTitle;

    /** 订单金额（元） */
    private BigDecimal amount;

    /** 状态：CONFIRMED-已确认，CANCELLED-已取消 */
    private String status;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
