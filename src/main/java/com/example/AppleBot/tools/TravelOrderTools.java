package com.example.AppleBot.tools;

import com.example.AppleBot.conversation.SessionWorkState;
import com.example.AppleBot.conversation.SessionWorkStateStore;
import com.example.AppleBot.entity.vo.TravelOrderRespVO;
import com.example.AppleBot.service.TravelOrderService;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import jakarta.annotation.Resource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Component
public class TravelOrderTools {

    public static final String APPLY_TRIP = "apply_trip_tool";
    public static final String UPDATE_TRIP = "update_trip_tool";
    public static final String QUERY_MY_TRIP = "query_my_trip_tool";

    @Resource
    private TravelOrderService travelOrderService;
    @Autowired(required = false)
    private SessionWorkStateStore sessionWorkStateStore;

    public static boolean isDraftMutationTool(String toolName) {
        return APPLY_TRIP.equals(toolName) || UPDATE_TRIP.equals(toolName);
    }

    @Tool(name = APPLY_TRIP, description = "创建一条新的个人差旅申请单草稿（状态为 DRAFT）并返回单号。创建后系统会自动向用户发送确认卡片用于核对与提交审批。仅用于新建申请；若需修改已有草稿请改用 update_trip_tool。")
    public String applyTripTool(
            RuntimeContext ctx,
            @ToolParam(name = "start_city", description = "出发城市名称（中文标准城市名，如：北京）") String startCity,
            @ToolParam(name = "end_city", description = "到达城市名称（中文标准城市名，如：上海）") String endCity,
            @ToolParam(name = "start_date", description = "出发日期，必须为 yyyy-MM-dd 格式，如：2026-12-05") String startDate,
            @ToolParam(name = "end_date", required = false, description = "返程日期，可选；若填写须为 yyyy-MM-dd 格式且不早于出发日期，如：2026-12-07") String endDate,
            @ToolParam(name = "reason", required = false, description = "出差事由，可选；简明描述公务目的，不超过 255 个字符") String reason) {
        if (ctx == null || !StringUtils.hasText(ctx.getUserId())) {
            return "无法识别当前用户身份，请重新发起会话后再试";
        }
        LocalDate parsedStartDate;
        try {
            parsedStartDate = LocalDate.parse(startDate.trim());
        } catch (DateTimeParseException | NullPointerException e) {
            return "出发日期格式无效，请使用 yyyy-MM-dd（例如 2026-12-01）";
        }
        LocalDate parsedEndDate;
        try {
            parsedEndDate = parseOptionalDate(endDate);
        } catch (DateTimeParseException e) {
            return "返程日期格式无效，请使用 yyyy-MM-dd（例如 2026-12-03）";
        }

        try {
            TravelOrderRespVO order = travelOrderService.createTravelOrder(
                    ctx.getUserId(), startCity, endCity, parsedStartDate, parsedEndDate, reason);
            syncOrderToWorkState(ctx, order, true);
            return formatDraftSummary("差旅申请单草稿已创建", order);
        } catch (IllegalArgumentException | IllegalStateException e) {
            return "提交差旅申请单失败：" + e.getMessage();
        }
    }

    @Tool(name = UPDATE_TRIP, description = "原地修改本人名下处于草稿（DRAFT）状态的差旅申请单。仅传入需要变更的字段，未传入字段保持不变；更新后系统会重新发送确认卡片。非草稿状态（如审批中/已审批/已取消）的单据不可修改。")
    public String updateTripTool(
            RuntimeContext ctx,
            @ToolParam(name = "order_no", description = "待修改的差旅单号，格式如：TRV-20261128-XXXXXXXX") String orderNo,
            @ToolParam(name = "start_city", required = false, description = "新的出发城市名称，可选；不修改请勿传") String startCity,
            @ToolParam(name = "end_city", required = false, description = "新的到达城市名称，可选；不修改请勿传") String endCity,
            @ToolParam(name = "start_date", required = false, description = "新的出发日期，可选；格式须为 yyyy-MM-dd") String startDate,
            @ToolParam(name = "end_date", required = false, description = "新的返程日期，可选；格式须为 yyyy-MM-dd 且不得早于出发日期") String endDate,
            @ToolParam(name = "reason", required = false, description = "新的出差事由，可选；不超过 255 个字符") String reason) {
        if (ctx == null || !StringUtils.hasText(ctx.getUserId())) {
            return "无法识别当前用户身份，请重新发起会话后再试";
        }
        LocalDate parsedStartDate;
        try {
            parsedStartDate = parseOptionalDate(startDate);
        } catch (DateTimeParseException e) {
            return "出发日期格式无效，请使用 yyyy-MM-dd（例如 2026-12-01）";
        }
        LocalDate parsedEndDate;
        try {
            parsedEndDate = parseOptionalDate(endDate);
        } catch (DateTimeParseException e) {
            return "返程日期格式无效，请使用 yyyy-MM-dd（例如 2026-12-03）";
        }

        try {
            TravelOrderRespVO order = travelOrderService.updateDraftOrder(
                    ctx.getUserId(), orderNo, startCity, endCity, parsedStartDate, parsedEndDate, reason);
            syncOrderToWorkState(ctx, order, false);
            return formatDraftSummary("差旅申请单草稿已更新", order);
        } catch (IllegalArgumentException | IllegalStateException e) {
            return "修改差旅申请单失败：" + e.getMessage();
        }
    }

    @Tool(name = QUERY_MY_TRIP, description = "查询当前用户本人名下的差旅申请单列表（按创建时间倒序，最多返回 50 条），返回单号（order_no）、起止城市、日期、事由与单据状态（如 DRAFT/PENDING_APPROVAL/APPROVED/CANCELLED）。用于确认已有单号或核查审批进度。")
    public List<TravelOrderRespVO> queryMyTripTool(RuntimeContext cxt) {
        if (cxt == null || !StringUtils.hasText(cxt.getUserId())) {
            return new ArrayList<>();
        }
        return travelOrderService.queryOrderByUserId(cxt.getUserId());
    }

    private void syncOrderToWorkState(RuntimeContext ctx, TravelOrderRespVO order, boolean isNewOrder) {
        if (sessionWorkStateStore == null || order == null) {
            return;
        }
        boolean orderSwitched = isNewOrder;
        if (!orderSwitched) {
            SessionWorkState existing = sessionWorkStateStore.loadFromContext(ctx);
            orderSwitched = existing != null && StringUtils.hasText(existing.orderNo())
                    && !existing.orderNo().equals(order.getOrderNo());
        }
        List<String> staleFields = new ArrayList<>();
        if (orderSwitched) {
            staleFields.add(SessionWorkState.KEY_PLAN_NO);
            staleFields.add(SessionWorkState.KEY_BOOKING_NO);
        }
        if (order.getEndDate() == null) {
            staleFields.add(SessionWorkState.KEY_END_DATE);
        }
        if (!staleFields.isEmpty()) {
            sessionWorkStateStore.removeFieldsFromContext(ctx, staleFields.toArray(String[]::new));
        }
        Map<String, String> patch = new HashMap<>();
        patch.put(SessionWorkState.KEY_ORDER_NO, order.getOrderNo());
        patch.put(SessionWorkState.KEY_ORIGIN_CITY, order.getOriginCity());
        patch.put(SessionWorkState.KEY_DEST_CITY, order.getDestCity());
        if (order.getStartDate() != null) {
            patch.put(SessionWorkState.KEY_START_DATE, String.valueOf(order.getStartDate()));
        }
        if (order.getEndDate() != null) {
            patch.put(SessionWorkState.KEY_END_DATE, String.valueOf(order.getEndDate()));
        }
        sessionWorkStateStore.mergeFromContext(ctx, patch);
    }

    private LocalDate parseOptionalDate(String rawDate) {
        if (!StringUtils.hasText(rawDate)) {
            return null;
        }
        return LocalDate.parse(rawDate.trim());
    }

    private String formatDraftSummary(String prefix, TravelOrderRespVO order) {
        StringBuilder sb = new StringBuilder();
        sb.append(prefix).append("：单号 ").append(order.getOrderNo())
                .append("，行程 ").append(order.getOriginCity()).append(" -> ").append(order.getDestCity())
                .append("，出发日期 ").append(order.getStartDate());
        if (order.getEndDate() != null) {
            sb.append("，返程日期 ").append(order.getEndDate());
        }
        if (StringUtils.hasText(order.getReason())) {
            sb.append("，事由：").append(order.getReason());
        }
        sb.append("，状态：").append(order.getStatus())
                .append("。系统将向用户发送确认卡片，请提示用户在卡片中核对并点击确认提交，或直接填写反馈修改。");
        return sb.toString();
    }
}
