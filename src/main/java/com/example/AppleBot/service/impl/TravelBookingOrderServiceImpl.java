package com.example.AppleBot.service.impl;

import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.example.AppleBot.entity.pojo.TravelBookingOrder;
import com.example.AppleBot.entity.vo.TravelOrderRespVO;
import com.example.AppleBot.enums.TravelBookingStatus;
import com.example.AppleBot.enums.TravelBookingType;
import com.example.AppleBot.enums.TravelOrderStatus;
import com.example.AppleBot.mapper.TravelBookingOrderMapper;
import com.example.AppleBot.service.TravelBookingOrderService;
import com.example.AppleBot.service.TravelOrderService;
import com.example.AppleBot.tools.spi.BookingProviderGateway;
import jakarta.annotation.Resource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

@Service
public class TravelBookingOrderServiceImpl extends ServiceImpl<TravelBookingOrderMapper, TravelBookingOrder>
        implements TravelBookingOrderService {

    public static final String BOOKING_NO_PREFIX = "BKG-";
    private static final int NO_MAX_LENGTH = 64;
    private static final int ITEM_TITLE_MAX_LENGTH = 255;

    @Resource
    private TravelOrderService travelOrderService;

    @Autowired(required = false)
    private BookingProviderGateway bookingProviderGateway;

    @Override
    @Transactional(rollbackFor = Exception.class)
    public TravelBookingOrder createBooking(String userId,
                                            String orderNo,
                                            TravelBookingType bookingType,
                                            String itemTitle,
                                            BigDecimal amount) {
        Long uid = TravelOrderServiceImpl.parseUserId(userId);
        String normalizedOrderNo = TravelOrderServiceImpl.requireText(orderNo, "差旅单号", NO_MAX_LENGTH);
        if (bookingType == null) {
            throw new IllegalArgumentException("预订类型无效，仅支持 FLIGHT（机票）、TRAIN（火车票）或 HOTEL（酒店）");
        }
        String normalizedTitle = TravelOrderServiceImpl.requireText(itemTitle, "预订项描述", ITEM_TITLE_MAX_LENGTH);
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("订单金额必须大于 0");
        }

        TravelOrderRespVO order = travelOrderService.findByOrderNo(userId, normalizedOrderNo)
                .orElseThrow(() -> new IllegalStateException("未找到该差旅申请单"));
        // shortcut: 当前允许非 CANCELLED 单预订便于演示，接入审批回调闭环后收紧为仅 APPROVED
        if (TravelOrderStatus.CANCELLED.matches(order.getStatus())) {
            throw new IllegalStateException("已取消的差旅申请单无法办理预订");
        }

        BookingProviderGateway.BookingDispatchResult dispatchResult = bookingProviderGateway != null
                ? bookingProviderGateway.book(new BookingProviderGateway.BookingCommand(
                        userId.trim(), normalizedOrderNo, bookingType, normalizedTitle, amount))
                : new BookingProviderGateway.BookingDispatchResult(
                        TravelOrderServiceImpl.generateBizNo("EXT-"), "本地占位预订已记录");

        TravelBookingOrder booking = TravelBookingOrder.builder()
                .bookingNo(TravelOrderServiceImpl.generateBizNo(BOOKING_NO_PREFIX))
                .orderNo(normalizedOrderNo)
                .userId(uid)
                .bookingType(bookingType.getCode())
                .providerOrderNo(dispatchResult.providerOrderNo())
                .itemTitle(normalizedTitle)
                .amount(amount)
                .status(TravelBookingStatus.CONFIRMED.getCode())
                .build();
        save(booking);
        return booking;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public TravelBookingOrder cancelBooking(String userId, String bookingNo) {
        Long uid = TravelOrderServiceImpl.parseUserId(userId);
        String normalizedBookingNo = TravelOrderServiceImpl.requireText(bookingNo, "预订编号", NO_MAX_LENGTH);
        TravelBookingOrder current = findOwnedBooking(uid, normalizedBookingNo)
                .orElseThrow(() -> new IllegalStateException("未找到该预订订单"));

        if (TravelBookingStatus.CANCELLED.matches(current.getStatus())) {
            throw new IllegalStateException("该预订订单已取消，无需重复操作");
        }

        if (bookingProviderGateway != null) {
            bookingProviderGateway.cancel(current);
        }

        boolean updated = lambdaUpdate()
                .set(TravelBookingOrder::getStatus, TravelBookingStatus.CANCELLED.getCode())
                .eq(TravelBookingOrder::getId, current.getId())
                .eq(TravelBookingOrder::getUserId, uid)
                .eq(TravelBookingOrder::getStatus, TravelBookingStatus.CONFIRMED.getCode())
                .update();
        if (!updated) {
            throw new IllegalStateException("取消预订失败，订单状态已变更，请刷新后重试");
        }
        current.setStatus(TravelBookingStatus.CANCELLED.getCode());
        return current;
    }

    @Override
    public List<TravelBookingOrder> listBookingsByOrder(String userId, String orderNo) {
        Long uid = TravelOrderServiceImpl.parseUserId(userId);
        var query = lambdaQuery().eq(TravelBookingOrder::getUserId, uid);
        if (StringUtils.hasText(orderNo)) {
            query.eq(TravelBookingOrder::getOrderNo,
                    TravelOrderServiceImpl.requireText(orderNo, "差旅单号", NO_MAX_LENGTH));
        }
        return query.orderByDesc(TravelBookingOrder::getCreatedAt)
                .orderByDesc(TravelBookingOrder::getId)
                .last("LIMIT 50")
                .list();
    }

    @Override
    public Optional<TravelBookingOrder> findByBookingNo(String userId, String bookingNo) {
        if (!StringUtils.hasText(userId) || !StringUtils.hasText(bookingNo)) {
            return Optional.empty();
        }
        Long uid = TravelOrderServiceImpl.parseUserId(userId);
        return findOwnedBooking(uid, bookingNo.trim());
    }

    private Optional<TravelBookingOrder> findOwnedBooking(Long userId, String bookingNo) {
        return lambdaQuery()
                .eq(TravelBookingOrder::getUserId, userId)
                .eq(TravelBookingOrder::getBookingNo, bookingNo)
                .oneOpt();
    }
}
