package com.example.AppleBot.tools;

import com.example.AppleBot.conversation.SessionWorkState;
import com.example.AppleBot.conversation.SessionWorkStateStore;
import com.example.AppleBot.entity.pojo.TravelBookingOrder;
import com.example.AppleBot.enums.TravelBookingStatus;
import com.example.AppleBot.enums.TravelBookingType;
import com.example.AppleBot.service.TravelBookingOrderService;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 机酒预订子智能体（bookingAgent）内置工具集。
 * 后续若通过 Skill/MCP 对接真实商旅供应商，可在保留本账本工具的同时经 SubagentToolkitPlugin 扩展。
 */
@Component
@RequiredArgsConstructor
public class TravelBookingTools {

    public static final String BOOK_TRAVEL = "book_travel_tool";
    public static final String CANCEL_BOOKING = "cancel_booking_tool";
    public static final String QUERY_MY_BOOKINGS = "query_my_bookings_tool";

    public static final String PARAM_ORDER_NO = "order_no";
    public static final String PARAM_BOOKING_TYPE = "booking_type";
    public static final String PARAM_ITEM_TITLE = "item_title";
    public static final String PARAM_AMOUNT = "amount";
    public static final String PARAM_BOOKING_NO = "booking_no";

    private final TravelBookingOrderService travelBookingOrderService;
    @Autowired(required = false)
    private SessionWorkStateStore sessionWorkStateStore;

    @Tool(name = BOOK_TRAVEL, description = "为关联差旅单办理单笔机票或酒店预订，并生成预订订单（返回系统预订号 booking_no 及外部单号）。属于高风险状态变更操作，仅在用户已明确确认方案或授权下单后调用；不可对已取消的差旅单下单。")
    public String bookTravelTool(
            RuntimeContext ctx,
            @ToolParam(name = PARAM_ORDER_NO, description = "关联差旅单号，须为有效且未取消的差旅单，如：TRV-20261128-0001") String orderNo,
            @ToolParam(name = PARAM_BOOKING_TYPE, description = "预订类型枚举值，严格传 FLIGHT（机票）、TRAIN（火车票）或 HOTEL（酒店）") String bookingType,
            @ToolParam(name = PARAM_ITEM_TITLE, description = "预订项完整描述（不超过 255 字符），如：MU5101 北京-上海 经济舱 或 上海静安协议酒店标准间 2 晚") String itemTitle,
            @ToolParam(name = PARAM_AMOUNT, description = "订单金额（单位：元，须为大于 0 的纯数字字符串，如：1180.00，不含货币符号）") String amount) {
        if (ctx == null || !StringUtils.hasText(ctx.getUserId())) {
            return "无法识别当前用户身份，请重新发起会话后再试";
        }
        TravelBookingType type = TravelBookingType.fromCode(bookingType).orElse(null);
        if (type == null) {
            return "预订类型无效，请指定 FLIGHT（机票）、TRAIN（火车票）或 HOTEL（酒店）";
        }
        BigDecimal parsedAmount;
        try {
            if (!StringUtils.hasText(amount)) {
                return "订单金额不能为空，请提供大于 0 的数字";
            }
            parsedAmount = new BigDecimal(amount.trim());
        } catch (NumberFormatException e) {
            return "订单金额格式无效，请提供纯数字金额（例如 1180.00）";
        }

        try {
            TravelBookingOrder booking = travelBookingOrderService.createBooking(
                    ctx.getUserId(), orderNo, type, itemTitle, parsedAmount);
            if(sessionWorkStateStore != null) {
                HashMap<String, String> patch = new HashMap<>();
                patch.put(SessionWorkState.KEY_ORDER_NO, booking.getOrderNo());
                patch.put(SessionWorkState.KEY_BOOKING_NO, booking.getBookingNo());
                sessionWorkStateStore.mergeFromContext(ctx, patch);
            }
            return "预订记录已生成：预订号 " + booking.getBookingNo()
                    + "，关联差旅单 " + booking.getOrderNo()
                    + "，类型 " + TravelBookingType.resolveLabel(booking.getBookingType())
                    + "，内容「" + booking.getItemTitle() + "」"
                    + "，金额 " + booking.getAmount().stripTrailingZeros().toPlainString() + " 元"
                    + "，状态：" + TravelBookingStatus.resolveLabel(booking.getStatus())
                    + (StringUtils.hasText(booking.getProviderOrderNo())
                            ? "，外部单号：" + booking.getProviderOrderNo() : "");
        } catch (IllegalArgumentException | IllegalStateException e) {
            return "办理预订失败：" + e.getMessage();
        }
    }

    @Tool(name = CANCEL_BOOKING, description = "取消本人名下处于已确认（CONFIRMED）状态的机票或酒店预订订单。属于高风险不可逆操作，调用前须先通过 query_my_bookings_tool 核实 booking_no，并确认用户明确要求取消。")
    public String cancelBookingTool(
            RuntimeContext ctx,
            @ToolParam(name = PARAM_BOOKING_NO, description = "待取消的系统预订编号，格式如：BKG-20261203-XXXXXXXX") String bookingNo) {
        if (ctx == null || !StringUtils.hasText(ctx.getUserId())) {
            return "无法识别当前用户身份，请重新发起会话后再试";
        }
        try {
            TravelBookingOrder cancelled = travelBookingOrderService.cancelBooking(ctx.getUserId(), bookingNo);
            if (sessionWorkStateStore != null) {
                sessionWorkStateStore.removeFieldIfEquals(
                        ctx, SessionWorkState.KEY_BOOKING_NO, cancelled.getBookingNo());
            }
            return "预订订单 " + cancelled.getBookingNo() + "（" + cancelled.getItemTitle() + "）已取消。";
        } catch (IllegalArgumentException | IllegalStateException e) {
            return "取消预订失败：" + e.getMessage();
        }
    }

    @Tool(name = QUERY_MY_BOOKINGS, description = "查询本人名下的机票与酒店预订记录（按创建时间倒序，最多返回 50 条），返回预订号（booking_no）、关联差旅单号、类型、预订内容、金额与订单状态；传入 order_no 可按指定差旅单过滤。")
    public String queryMyBookingsTool(
            RuntimeContext ctx,
            @ToolParam(name = PARAM_ORDER_NO, required = false, description = "可选，用于过滤的关联差旅单号，如：TRV-20261128-0001；不传则查询本人全部预订") String orderNo) {
        if (ctx == null || !StringUtils.hasText(ctx.getUserId())) {
            return "无法识别当前用户身份，请重新发起会话后再试";
        }
        try {
            List<TravelBookingOrder> list = travelBookingOrderService.listBookingsByOrder(ctx.getUserId(), orderNo);
            if (list.isEmpty()) {
                return StringUtils.hasText(orderNo)
                        ? "差旅单 " + orderNo.trim() + " 暂无预订记录。"
                        : "当前暂无任何差旅预订记录。";
            }
            return list.stream()
                    .map(this::formatLine)
                    .collect(Collectors.joining("\n"));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return "查询预订记录失败：" + e.getMessage();
        }
    }

    private String formatLine(TravelBookingOrder booking) {
        return "- 预订号 " + booking.getBookingNo()
                + " | 差旅单：" + booking.getOrderNo()
                + " | 类型：" + TravelBookingType.resolveLabel(booking.getBookingType())
                + " | 内容：" + booking.getItemTitle()
                + " | 金额：" + booking.getAmount().stripTrailingZeros().toPlainString() + " 元"
                + " | 状态：" + TravelBookingStatus.resolveLabel(booking.getStatus());
    }
}
