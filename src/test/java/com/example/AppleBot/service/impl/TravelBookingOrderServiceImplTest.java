package com.example.AppleBot.service.impl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.example.AppleBot.entity.pojo.TravelBookingOrder;
import com.example.AppleBot.entity.vo.TravelOrderRespVO;
import com.example.AppleBot.enums.TravelBookingStatus;
import com.example.AppleBot.enums.TravelBookingType;
import com.example.AppleBot.enums.TravelOrderStatus;
import com.example.AppleBot.mapper.TravelBookingOrderMapper;
import com.example.AppleBot.service.TravelOrderService;
import com.example.AppleBot.tools.spi.BookingProviderGateway;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TravelBookingOrderServiceImplTest {

    @Mock
    private TravelBookingOrderMapper bookingMapper;

    @Mock
    private TravelOrderService travelOrderService;

    @Mock
    private BookingProviderGateway providerGateway;

    private TravelBookingOrderServiceImpl service;

    @BeforeAll
    static void initTableInfo() {
        if (TableInfoHelper.getTableInfo(TravelBookingOrder.class) == null) {
            TableInfoHelper.initTableInfo(
                    new MapperBuilderAssistant(new MybatisConfiguration(), ""),
                    TravelBookingOrder.class);
        }
    }

    @BeforeEach
    void setUp() {
        service = new TravelBookingOrderServiceImpl();
        ReflectionTestUtils.setField(service, "baseMapper", bookingMapper);
        ReflectionTestUtils.setField(service, "entityClass", TravelBookingOrder.class);
        ReflectionTestUtils.setField(service, "mapperClass", TravelBookingOrderMapper.class);
        ReflectionTestUtils.setField(service, "travelOrderService", travelOrderService);
        ReflectionTestUtils.setField(service, "bookingProviderGateway", providerGateway);
    }

    @Test
    @DisplayName("办理预订成功：调用供应商扩展点并写入 BKG 编号与 CONFIRMED 状态")
    void createBooking_validOrder_callsProviderAndPersistsConfirmedBooking() {
        when(travelOrderService.findByOrderNo("1", "TRV-20261205-0001"))
                .thenReturn(Optional.of(TravelOrderRespVO.builder()
                        .orderNo("TRV-20261205-0001")
                        .userId(1L)
                        .status(TravelOrderStatus.APPROVED.getCode())
                        .build()));
        when(providerGateway.book(any()))
                .thenReturn(new BookingProviderGateway.BookingDispatchResult("TUNIU-9988", "已出票"));
        when(bookingMapper.insert(any(TravelBookingOrder.class))).thenReturn(1);

        TravelBookingOrder created = service.createBooking(
                "1", "TRV-20261205-0001", TravelBookingType.FLIGHT, "MU5101 北京-上海", new BigDecimal("1180.00"));

        assertTrue(created.getBookingNo().startsWith("BKG-"));
        assertEquals("TUNIU-9988", created.getProviderOrderNo());
        assertEquals(TravelBookingType.FLIGHT.getCode(), created.getBookingType());
        assertEquals(TravelBookingStatus.CONFIRMED.getCode(), created.getStatus());
        verify(bookingMapper).insert(any(TravelBookingOrder.class));
    }

    @Test
    @DisplayName("已取消或非本人差旅单禁止创建预订记录")
    void createBooking_cancelledOrMissingOrder_throws() {
        when(travelOrderService.findByOrderNo("1", "TRV-CANCEL"))
                .thenReturn(Optional.of(TravelOrderRespVO.builder()
                        .orderNo("TRV-CANCEL")
                        .userId(1L)
                        .status(TravelOrderStatus.CANCELLED.getCode())
                        .build()));

        assertThrows(IllegalStateException.class, () ->
                service.createBooking("1", "TRV-CANCEL", TravelBookingType.HOTEL, "静安酒店", new BigDecimal("600")));
        verifyNoInteractions(providerGateway, bookingMapper);
    }

    @Test
    @DisplayName("取消预订：调用外部取消网关并通过 CAS 更新为 CANCELLED，重复取消拒绝")
    void cancelBooking_cancelsConfirmedAndRejectsDuplicate() {
        TravelBookingOrder confirmed = TravelBookingOrder.builder()
                .id(10L)
                .bookingNo("BKG-20261203-0001")
                .orderNo("TRV-20261205-0001")
                .userId(1L)
                .bookingType(TravelBookingType.HOTEL.getCode())
                .providerOrderNo("SUP-123")
                .itemTitle("静安协议酒店")
                .amount(new BigDecimal("650"))
                .status(TravelBookingStatus.CONFIRMED.getCode())
                .build();
        when(bookingMapper.selectOne(any())).thenReturn(confirmed);
        when(providerGateway.cancel(confirmed))
                .thenReturn(new BookingProviderGateway.BookingDispatchResult("SUP-123", "已退订"));
        when(bookingMapper.update(isNull(), any())).thenReturn(1);

        TravelBookingOrder cancelled = service.cancelBooking("1", "BKG-20261203-0001");
        assertEquals(TravelBookingStatus.CANCELLED.getCode(), cancelled.getStatus());
        verify(providerGateway).cancel(confirmed);

        assertThrows(IllegalStateException.class, () -> service.cancelBooking("1", "BKG-20261203-0001"));
    }

    @Test
    @DisplayName("按差旅单或全量查询预订记录并支持单号查找")
    void listAndFind_returnsOwnedRecords() {
        TravelBookingOrder item = TravelBookingOrder.builder()
                .bookingNo("BKG-20261203-0002")
                .orderNo("TRV-20261205-0001")
                .userId(1L)
                .status(TravelBookingStatus.CONFIRMED.getCode())
                .build();
        when(bookingMapper.selectList(any())).thenReturn(List.of(item));
        when(bookingMapper.selectOne(any())).thenReturn(item);

        assertEquals(1, service.listBookingsByOrder("1", null).size());
        assertTrue(service.findByBookingNo("1", "BKG-20261203-0002").isPresent());
        assertTrue(service.findByBookingNo("1", " ").isEmpty());
    }
}
