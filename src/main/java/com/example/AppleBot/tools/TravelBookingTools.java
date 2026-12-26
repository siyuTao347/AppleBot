package com.example.AppleBot.tools;

import com.example.AppleBot.conversation.SessionWorkState;
import com.example.AppleBot.conversation.SessionWorkStateStore;
import com.example.AppleBot.entity.pojo.TravelBookingOrder;
import com.example.AppleBot.entity.pojo.TravelItineraryPlan;
import com.example.AppleBot.enums.ItineraryPlanReviewStatus;
import com.example.AppleBot.enums.PricingMode;
import com.example.AppleBot.enums.TravelBookingStatus;
import com.example.AppleBot.enums.TravelBookingType;
import com.example.AppleBot.service.TravelBookingOrderService;
import com.example.AppleBot.service.TravelItineraryPlanService;
import com.example.AppleBot.tools.middleware.travelHook.McpQueryGuardSupport;
import com.example.AppleBot.tools.planner.model.HotelCandidate;
import com.example.AppleBot.tools.planner.model.ItineraryPlanDetail;
import com.example.AppleBot.tools.planner.model.TransportCandidate;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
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

    public static final String LOAD_SELECTED_PLAN = "load_selected_itinerary_plan_tool";
    public static final String BOOK_TRAVEL = "book_travel_tool";
    public static final String CANCEL_BOOKING = "cancel_booking_tool";
    public static final String QUERY_MY_BOOKINGS = "query_my_bookings_tool";

    public static final String PARAM_ORDER_NO = "order_no";
    public static final String PARAM_PLAN_NO = "plan_no";
    public static final String PARAM_BOOKING_TYPE = "booking_type";
    public static final String PARAM_ITEM_TITLE = "item_title";
    public static final String PARAM_AMOUNT = "amount";
    public static final String PARAM_BOOKING_NO = "booking_no";

    private static final DateTimeFormatter LEG_TIME_FMT = DateTimeFormatter.ofPattern("MM-dd HH:mm");
    private static final DateTimeFormatter EXPIRE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final int MAX_TITLE_CHARS = 255;

    private final TravelBookingOrderService travelBookingOrderService;
    @Autowired(required = false)
    private SessionWorkStateStore sessionWorkStateStore;
    @Autowired(required = false)
    private TravelItineraryPlanService travelItineraryPlanService;

    @Tool(name = LOAD_SELECTED_PLAN, description = "读取差旅单下用户已选定的行程方案结构化明细（拆解为可直接用于 book_travel_tool 的交通/酒店预订条目及报价有效期）。按已选方案办理预订前优先调用；实时报价有效期内无需重复查询 MCP。")
    public String loadSelectedItineraryPlanTool(
            RuntimeContext ctx,
            @ToolParam(name = PARAM_ORDER_NO, description = "关联差旅单号，如：TRV-20261128-0001") String orderNo,
            @ToolParam(name = PARAM_PLAN_NO, required = false, description = "可选，已选定的方案编号；不传则自动读取该差旅单当前选定方案") String planNo) {
        if (ctx == null || !StringUtils.hasText(ctx.getUserId())) {
            return "无法识别当前用户身份，请重新发起会话后再试";
        }
        if (!StringUtils.hasText(orderNo)) {
            return "差旅单号不能为空，请先提供 order_no";
        }
        if (travelItineraryPlanService == null) {
            return "暂未装配行程方案查询服务，请通过实时查询确认班次与酒店后再办理预订。";
        }

        String userId = ctx.getUserId();
        String normalizedOrderNo = orderNo.trim();
        TravelItineraryPlan plan;
        try {
            if (StringUtils.hasText(planNo)) {
                plan = travelItineraryPlanService.findByPlanNo(userId, planNo.trim()).orElse(null);
                if (plan == null || !normalizedOrderNo.equals(plan.getOrderNo())) {
                    return "未找到差旅单 " + normalizedOrderNo + " 下的行程方案 " + planNo.trim() + "。";
                }
                if (!ItineraryPlanReviewStatus.PASSED.matches(plan.getReviewStatus())) {
                    return "方案 " + plan.getPlanNo() + " 审核状态为 " + plan.getReviewStatus()
                            + "，仅允许按 PASSED 方案办理预订。";
                }
            } else {
                plan = travelItineraryPlanService.findSelectedByOrder(userId, normalizedOrderNo).orElse(null);
                if (plan == null) {
                    return "差旅单 " + normalizedOrderNo + " 尚未选定行程方案，请先选定 PASSED 方案或通过实时查询确认具体班次与酒店后再下单。";
                }
            }
        } catch (IllegalArgumentException | IllegalStateException e) {
            return "读取已选方案失败：" + e.getMessage();
        }

        if (!StringUtils.hasText(plan.getPlanDetailJson())) {
            return formatManualPlanFallback(plan);
        }

        ItineraryPlanDetail detail;
        try {
            detail = ItineraryPlanDetail.fromJson(plan.getPlanDetailJson());
        } catch (IllegalStateException e) {
            return formatManualPlanFallback(plan);
        }
        if (detail == null) {
            return formatManualPlanFallback(plan);
        }
        return formatStructuredBookingPlan(plan, detail);
    }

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
                            ? "，外部单号：" + booking.getProviderOrderNo() : "")
                    + "（注：仅表示系统预订已确认与订单金额，不代表已完成实际支付、扣款或出票）";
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
                sessionWorkStateStore.removeBooking(ctx, cancelled.getOrderNo(), cancelled.getBookingNo());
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

    private String formatManualPlanFallback(TravelItineraryPlan plan) {
        return "已读取选定方案 " + plan.getPlanNo()
                + "（关联差旅单 " + plan.getOrderNo()
                + "，定价模式：" + PricingMode.resolveLabel(plan.getPricingMode())
                + "，参考总费用 " + plan.getEstimatedAmount().stripTrailingZeros().toPlainString() + " 元）。\n"
                + "方案摘要：" + plan.getPlanSummary() + "\n"
                + "提示：该方案为文本预估方案（无结构化实时候选明细），调用 " + BOOK_TRAVEL
                + " 前须先通过只读 MCP 核实具体班次、酒店及实时人民币价格。";
    }

    private String formatStructuredBookingPlan(TravelItineraryPlan plan, ItineraryPlanDetail detail) {
        LocalDateTime expiresAt = plan.getCandidateExpiresAt() != null
                ? plan.getCandidateExpiresAt()
                : detail.candidateExpiresAt();
        boolean expired = expiresAt != null
                && !expiresAt.isAfter(LocalDateTime.now(McpQueryGuardSupport.CHINA_ZONE));
        boolean partialEstimate = PricingMode.PARTIAL_ESTIMATE.matches(plan.getPricingMode())
                || PricingMode.PARTIAL_ESTIMATE.matches(detail.pricingMode());

        StringBuilder sb = new StringBuilder();
        sb.append("已读取选定方案 ").append(plan.getPlanNo())
                .append("（关联差旅单 ").append(plan.getOrderNo())
                .append("，定价模式：").append(PricingMode.resolveLabel(
                        StringUtils.hasText(plan.getPricingMode()) ? plan.getPricingMode() : detail.pricingMode()))
                .append("，总费用 ").append(plan.getEstimatedAmount().stripTrailingZeros().toPlainString())
                .append(" 元）：\n");

        if (detail.outbound() != null) {
            appendTransportLeg(sb, "去程", detail.outbound());
        }
        if (detail.inbound() != null) {
            appendTransportLeg(sb, "返程", detail.inbound());
        }
        if (detail.hotel() != null) {
            BigDecimal hotelAmount = detail.hotelAmount() != null
                    ? detail.hotelAmount()
                    : detail.hotel().totalPriceCny();
            sb.append("- booking_type=HOTEL | item_title=")
                    .append(buildHotelTitle(detail.hotel()))
                    .append(" | amount=").append(formatMoney(hotelAmount))
                    .append("（").append(detail.hotel().nights()).append("晚）\n");
        } else if (detail.hotelAmount() != null && detail.hotelAmount().compareTo(BigDecimal.ZERO) > 0) {
            sb.append("- 住宿参考预算：").append(formatMoney(detail.hotelAmount()))
                    .append(" 元（未绑定具体酒店，下单前须调 search_hotels 核实酒店与房价）\n");
        }

        if (expired) {
            sb.append("报价状态：实时候选已过有效期（截止 ").append(expiresAt.format(EXPIRE_FMT))
                    .append("），调用 ").append(BOOK_TRAVEL)
                    .append(" 前请先通过对应只读 MCP 核对最新价格。");
        } else if (partialEstimate && detail.hotel() == null) {
            sb.append("报价状态：交通条目在有效期内（截止 ")
                    .append(expiresAt != null ? expiresAt.format(EXPIRE_FMT) : "30分钟内")
                    .append("），可直接按交通明细调用 ").append(BOOK_TRAVEL)
                    .append("；住宿条目须先调用一次 search_hotels 核实具体酒店后下单。");
        } else {
            sb.append("报价状态：实时报价在有效期内")
                    .append(expiresAt != null ? "（截止 " + expiresAt.format(EXPIRE_FMT) + "）" : "")
                    .append("，可直接按以上明细依次调用 ").append(BOOK_TRAVEL)
                    .append(" 发起下单确认，无需重复查询 MCP。");
        }
        return sb.toString().stripTrailing();
    }

    private void appendTransportLeg(StringBuilder sb, String legLabel, TransportCandidate leg) {
        sb.append("- booking_type=").append(leg.mode())
                .append(" | item_title=").append(buildTransportTitle(legLabel, leg))
                .append(" | amount=").append(formatMoney(leg.priceCny()))
                .append('\n');
    }

    private static String buildTransportTitle(String legLabel, TransportCandidate leg) {
        StringBuilder sb = new StringBuilder();
        sb.append(legLabel).append(' ').append(leg.code());
        if (StringUtils.hasText(leg.departHub()) || StringUtils.hasText(leg.arriveHub())) {
            sb.append(' ').append(leg.departHub()).append('-').append(leg.arriveHub());
        }
        if (leg.departTime() != null) {
            sb.append(' ').append(leg.departTime().format(LEG_TIME_FMT));
        }
        if (StringUtils.hasText(leg.seatOrCabin())) {
            sb.append(' ').append(leg.seatOrCabin());
        }
        return truncate(sb.toString(), MAX_TITLE_CHARS);
    }

    private static String buildHotelTitle(HotelCandidate hotel) {
        StringBuilder sb = new StringBuilder(hotel.name());
        if (StringUtils.hasText(hotel.area())) {
            sb.append("（").append(hotel.area()).append("）");
        }
        sb.append(' ').append(hotel.nights()).append("晚");
        return truncate(sb.toString(), MAX_TITLE_CHARS);
    }

    private static String formatMoney(BigDecimal amount) {
        return amount == null ? "0" : amount.stripTrailingZeros().toPlainString();
    }

    private static String truncate(String text, int maxChars) {
        if (text == null || text.length() <= maxChars) {
            return text;
        }
        return text.substring(0, maxChars);
    }
}
