package com.example.AppleBot.tools;

import com.example.AppleBot.entity.vo.TravelOrderRespVO;
import com.example.AppleBot.service.TravelOrderService;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;

@Component
public class TravelOrderTools {

    public static final String APPLY_TRIP = "apply_trip_tool";
    public static final String UPDATE_TRIP = "update_trip_tool";
    public static final String QUERY_MY_TRIP = "query_my_trip_tool";

    @Resource
    private TravelOrderService travelOrderService;

    public static boolean isDraftMutationTool(String toolName) {
        return APPLY_TRIP.equals(toolName) || UPDATE_TRIP.equals(toolName);
    }

    @Tool(name = APPLY_TRIP, description = "创建差旅申请单草稿（创建后系统会自动发送确认卡片给用户核对并提交审批）")
    public String applyTripTool(
            RuntimeContext ctx,
            @ToolParam(name = "start_city", description = "出发城市，如：北京") String startCity,
            @ToolParam(name = "end_city", description = "到达城市，如：上海") String endCity,
            @ToolParam(name = "start_date", description = "出发日期，格式 yyyy-MM-dd") String startDate,
            @ToolParam(name = "end_date", required = false, description = "返程日期，格式 yyyy-MM-dd，可选") String endDate,
            @ToolParam(name = "reason", required = false, description = "出差事由，可选") String reason) {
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
            return formatDraftSummary("差旅申请单草稿已创建", order);
        } catch (IllegalArgumentException | IllegalStateException e) {
            return "提交差旅申请单失败：" + e.getMessage();
        }
    }

    @Tool(name = UPDATE_TRIP, description = "修改处于草稿(DRAFT)状态的差旅申请单信息，仅传入需要修改的字段即可")
    public String updateTripTool(
            RuntimeContext ctx,
            @ToolParam(name = "order_no", description = "待修改的差旅单号，如：TRV-20261128-XXXXXXXX") String orderNo,
            @ToolParam(name = "start_city", required = false, description = "新的出发城市，可选") String startCity,
            @ToolParam(name = "end_city", required = false, description = "新的到达城市，可选") String endCity,
            @ToolParam(name = "start_date", required = false, description = "新的出发日期，格式 yyyy-MM-dd，可选") String startDate,
            @ToolParam(name = "end_date", required = false, description = "新的返程日期，格式 yyyy-MM-dd，可选") String endDate,
            @ToolParam(name = "reason", required = false, description = "新的出差事由，可选") String reason) {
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
            return formatDraftSummary("差旅申请单草稿已更新", order);
        } catch (IllegalArgumentException | IllegalStateException e) {
            return "修改差旅申请单失败：" + e.getMessage();
        }
    }

    @Tool(name = QUERY_MY_TRIP, description = "查询我的差旅单")
    public List<TravelOrderRespVO> queryMyTripTool(RuntimeContext cxt) {
        if (cxt == null || !StringUtils.hasText(cxt.getUserId())) {
            return new ArrayList<>();
        }
        return travelOrderService.queryOrderByUserId(cxt.getUserId());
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
