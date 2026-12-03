package com.example.AppleBot.tools.spi;

import com.example.AppleBot.entity.pojo.TravelBookingOrder;
import com.example.AppleBot.enums.TravelBookingType;

import java.math.BigDecimal;

/**
 * 外部机酒预订供应商扩展点。
 * 接入携程/途牛 CLI、商旅平台 API 或 MCP 后，新增实现 Bean 即可替换默认占位实现。
 */
public interface BookingProviderGateway {

    BookingDispatchResult book(BookingCommand command);

    BookingDispatchResult cancel(TravelBookingOrder booking);

    record BookingCommand(
            String userId,
            String orderNo,
            TravelBookingType bookingType,
            String itemTitle,
            BigDecimal amount) {}

    record BookingDispatchResult(String providerOrderNo, String message) {}
}
