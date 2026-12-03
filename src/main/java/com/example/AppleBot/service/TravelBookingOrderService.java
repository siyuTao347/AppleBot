package com.example.AppleBot.service;

import com.baomidou.mybatisplus.spring.service.IService;
import com.example.AppleBot.entity.pojo.TravelBookingOrder;
import com.example.AppleBot.enums.TravelBookingType;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

public interface TravelBookingOrderService extends IService<TravelBookingOrder> {

    TravelBookingOrder createBooking(String userId,
                                     String orderNo,
                                     TravelBookingType bookingType,
                                     String itemTitle,
                                     BigDecimal amount);

    TravelBookingOrder cancelBooking(String userId, String bookingNo);

    List<TravelBookingOrder> listBookingsByOrder(String userId, String orderNo);

    Optional<TravelBookingOrder> findByBookingNo(String userId, String bookingNo);
}
