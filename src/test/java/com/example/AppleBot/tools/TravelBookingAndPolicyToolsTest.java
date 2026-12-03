package com.example.AppleBot.tools;

import com.example.AppleBot.entity.pojo.TravelBookingOrder;
import com.example.AppleBot.enums.TravelBookingStatus;
import com.example.AppleBot.enums.TravelBookingType;
import com.example.AppleBot.service.TravelBookingOrderService;
import com.example.AppleBot.tools.spi.TravelPolicyProvider;
import io.agentscope.core.agent.RuntimeContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TravelBookingAndPolicyToolsTest {

    @Mock
    private TravelBookingOrderService bookingOrderService;

    @Mock
    private TravelPolicyProvider travelPolicyProvider;

    @Test
    @DisplayName("预订工具：校验身份、类型、金额与增删查闭环")
    void bookingTools_handleValidationAndCrud() {
        TravelBookingTools tools = new TravelBookingTools(bookingOrderService);

        assertTrue(tools.bookTravelTool(RuntimeContext.empty(), "TRV-1", "FLIGHT", "MU5101", "1180")
                .contains("无法识别当前用户身份"));
        verifyNoInteractions(bookingOrderService);

        RuntimeContext ctx = RuntimeContext.builder().userId("1").sessionId("s-1").build();
        assertTrue(tools.bookTravelTool(ctx, "TRV-1", "SHIP", "邮轮", "500").contains("预订类型无效"));
        assertTrue(tools.bookTravelTool(ctx, "TRV-1", "FLIGHT", "MU5101", "bad-num").contains("格式无效"));

        TravelBookingOrder created = TravelBookingOrder.builder()
                .bookingNo("BKG-20261203-0001")
                .orderNo("TRV-1")
                .userId(1L)
                .bookingType(TravelBookingType.FLIGHT.getCode())
                .providerOrderNo("EXT-123")
                .itemTitle("MU5101 北京-上海")
                .amount(new BigDecimal("1180"))
                .status(TravelBookingStatus.CONFIRMED.getCode())
                .build();
        when(bookingOrderService.createBooking("1", "TRV-1", TravelBookingType.FLIGHT, "MU5101 北京-上海", new BigDecimal("1180")))
                .thenReturn(created);

        String booked = tools.bookTravelTool(ctx, "TRV-1", "flight", "MU5101 北京-上海", "1180");
        assertTrue(booked.contains("BKG-20261203-0001"));
        assertTrue(booked.contains("EXT-123"));

        when(bookingOrderService.listBookingsByOrder("1", null)).thenReturn(List.of(created));
        assertTrue(tools.queryMyBookingsTool(ctx, null).contains("MU5101 北京-上海"));

        created.setStatus(TravelBookingStatus.CANCELLED.getCode());
        when(bookingOrderService.cancelBooking("1", "BKG-20261203-0001")).thenReturn(created);
        assertTrue(tools.cancelBookingTool(ctx, "BKG-20261203-0001").contains("已取消"));
    }

    @Test
    @DisplayName("政策工具：支持默认规则兜底与自定义 TravelPolicyProvider 扩展替换")
    void policyTools_supportsDefaultFallbackAndCustomProvider() {
        RuntimeContext ctx = RuntimeContext.builder().userId("1").sessionId("s-1").build();

        TravelPolicyTools defaultTools = new TravelPolicyTools(null);
        assertTrue(defaultTools.queryTravelPolicyTool(RuntimeContext.empty(), "住宿标准", "北京")
                .contains("无法识别当前用户身份"));
        String baseline = defaultTools.queryTravelPolicyTool(ctx, "住宿标准", "北京");
        assertTrue(baseline.contains("北京"));
        assertTrue(baseline.contains("700 元/晚"));

        when(travelPolicyProvider.queryPolicy("1", "住宿标准", "上海"))
                .thenReturn("【P8 职级标准】上海酒店上限 900 元/晚");
        TravelPolicyTools customTools = new TravelPolicyTools(travelPolicyProvider);
        assertTrue(customTools.queryTravelPolicyTool(ctx, "住宿标准", "上海").contains("900 元/晚"));
    }
}
