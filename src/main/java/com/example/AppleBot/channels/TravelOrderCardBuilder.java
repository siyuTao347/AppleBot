package com.example.AppleBot.channels;

import com.example.AppleBot.entity.vo.TravelOrderRespVO;
import com.example.AppleBot.enums.FeishuCardAction;
import com.example.AppleBot.enums.TravelOrderStatus;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 差旅申请单飞书交互卡片（Card JSON 2.0）构建器。
 */
public final class TravelOrderCardBuilder {

    public static final String CALLBACK_CARD_TYPE_RAW = "raw";

    private static final String SCHEMA_VERSION = "2.0";
    private static final String TEMPLATE_BLUE = "blue";
    private static final String TEMPLATE_GREEN = "green";
    private static final String TEMPLATE_ORANGE = "orange";
    private static final String TITLE_CONFIRM = "差旅申请单待确认";
    private static final String TITLE_SUBMITTED = "差旅申请单已提交审批";
    private static final String TITLE_FEEDBACK = "差旅申请单修改中";
    private static final String FEEDBACK_PLACEHOLDER = "如信息有误，请填写修改意见（如：出发日期改为 2026-12-06）";
    private static final String EMPTY_FIELD_TEXT = "未填写";

    private TravelOrderCardBuilder() {
    }

    /**
     * 构建草稿确认卡片：展示拟提交信息 +「确认提交审批」按钮 +「反馈修改」表单。
     */
    public static Map<String, Object> buildConfirmCard(TravelOrderRespVO order) {
        List<Map<String, Object>> elements = new ArrayList<>();
        elements.add(markdownElement(formatOrderDetails(order)));
        elements.add(confirmButtonElement(order.getOrderNo()));
        elements.add(Map.of("tag", "hr"));
        elements.add(feedbackFormElement(order.getOrderNo()));
        return buildCard(TITLE_CONFIRM, TEMPLATE_BLUE, elements);
    }

    /**
     * 构建已提交审批的只读卡片（移除交互按钮，防止重复提交）。
     */
    public static Map<String, Object> buildSubmittedCard(TravelOrderRespVO order) {
        return buildReadonlyCard(order, TITLE_SUBMITTED, TEMPLATE_GREEN, "已提交审批，无需重复操作。");
    }

    /**
     * 构建用户提交修改反馈后的只读提示卡片。
     */
    public static Map<String, Object> buildFeedbackSubmittedCard(TravelOrderRespVO order, String feedback) {
        return buildReadonlyCard(order, TITLE_FEEDBACK, TEMPLATE_ORANGE,
                "已收到您的修改反馈：**" + feedback + "**，正在为您更新草稿并重新发送确认卡片…");
    }

    /**
     * 构建通用状态只读卡片（例如订单已处于审批中/已取消等终态时刷新旧卡片）。
     */
    public static Map<String, Object> buildStatusReadonlyCard(TravelOrderRespVO order, String notice) {
        String template = TravelOrderStatus.PENDING_APPROVAL.matches(order.getStatus())
                || TravelOrderStatus.APPROVED.matches(order.getStatus())
                ? TEMPLATE_GREEN
                : TEMPLATE_ORANGE;
        return buildReadonlyCard(order, "差旅申请单状态更新", template, notice);
    }

    private static Map<String, Object> buildReadonlyCard(TravelOrderRespVO order,
                                                         String title,
                                                         String template,
                                                         String footerNote) {
        List<Map<String, Object>> elements = new ArrayList<>();
        elements.add(markdownElement(formatOrderDetails(order)));
        if (StringUtils.hasText(footerNote)) {
            elements.add(Map.of("tag", "hr"));
            elements.add(markdownElement(footerNote));
        }
        return buildCard(title, template, elements);
    }

    private static Map<String, Object> buildCard(String title, String template, List<Map<String, Object>> elements) {
        Map<String, Object> header = Map.of(
                "title", Map.of("tag", "plain_text", "content", title),
                "template", template
        );
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("schema", SCHEMA_VERSION);
        card.put("header", header);
        card.put("body", Map.of("elements", elements));
        return card;
    }

    private static Map<String, Object> markdownElement(String content) {
        return Map.of("tag", "markdown", "content", content);
    }

    private static Map<String, Object> confirmButtonElement(String orderNo) {
        return Map.of(
                "tag", "button",
                "text", Map.of("tag", "plain_text", "content", FeishuCardAction.CONFIRM_TRAVEL_ORDER.getButtonText()),
                "type", "primary",
                "behaviors", List.of(Map.of(
                        "type", "callback",
                        "value", Map.of(
                                FeishuCardAction.ACTION_KEY, FeishuCardAction.CONFIRM_TRAVEL_ORDER.getCode(),
                                FeishuCardAction.ORDER_NO_KEY, orderNo
                        )
                ))
        );
    }

    private static Map<String, Object> feedbackFormElement(String orderNo) {
        Map<String, Object> feedbackInput = Map.of(
                "tag", "input",
                "name", FeishuCardAction.FEEDBACK_INPUT_NAME,
                "required", true,
                "width", "fill",
                "placeholder", Map.of("tag", "plain_text", "content", FEEDBACK_PLACEHOLDER)
        );
        Map<String, Object> submitButton = Map.of(
                "tag", "button",
                "name", FeishuCardAction.FEEDBACK_SUBMIT_NAME,
                "text", Map.of("tag", "plain_text", "content", FeishuCardAction.FEEDBACK_TRAVEL_ORDER.getButtonText()),
                "type", "default",
                "form_action_type", "submit",
                "behaviors", List.of(Map.of(
                        "type", "callback",
                        "value", Map.of(
                                FeishuCardAction.ACTION_KEY, FeishuCardAction.FEEDBACK_TRAVEL_ORDER.getCode(),
                                FeishuCardAction.ORDER_NO_KEY, orderNo
                        )
                ))
        );
        return Map.of(
                "tag", "form",
                "name", FeishuCardAction.FEEDBACK_FORM_NAME,
                "direction", "vertical",
                "elements", List.of(feedbackInput, submitButton)
        );
    }

    private static String formatOrderDetails(TravelOrderRespVO order) {
        String endDateText = order.getEndDate() != null ? order.getEndDate().toString() : EMPTY_FIELD_TEXT;
        String reasonText = StringUtils.hasText(order.getReason()) ? order.getReason() : EMPTY_FIELD_TEXT;
        return "**差旅单号**：" + order.getOrderNo() + "\n"
                + "**出发城市**：" + order.getOriginCity() + "\n"
                + "**目的城市**：" + order.getDestCity() + "\n"
                + "**出发日期**：" + order.getStartDate() + "\n"
                + "**返程日期**：" + endDateText + "\n"
                + "**出差事由**：" + reasonText + "\n"
                + "**当前状态**：" + TravelOrderStatus.resolveLabel(order.getStatus());
    }
}
