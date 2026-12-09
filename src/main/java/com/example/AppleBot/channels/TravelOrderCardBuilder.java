package com.example.AppleBot.channels;

import com.example.AppleBot.entity.vo.TravelOrderRespVO;
import com.example.AppleBot.enums.FeishuCardAction;
import com.example.AppleBot.enums.TravelOrderStatus;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 差旅申请单飞书交互卡片（Card JSON 2.0）构建器。
 */
public final class TravelOrderCardBuilder {

    public static final String CALLBACK_CARD_TYPE_RAW = FeishuCardSchema.CALLBACK_CARD_TYPE_RAW;

    private static final String TITLE_CONFIRM = "差旅申请单待确认";
    private static final String TITLE_SUBMITTED = "差旅申请单已提交审批";
    private static final String TITLE_FEEDBACK = "差旅申请单修改中";
    private static final String TITLE_STATUS_UPDATE = "差旅申请单状态更新";
    private static final String NOTE_SUBMITTED = "已提交审批，无需重复操作。";
    private static final String NOTE_FEEDBACK_TEMPLATE = "已收到您的修改反馈：**%s**，正在为您更新草稿并重新发送确认卡片…";
    private static final String FEEDBACK_PLACEHOLDER = "如信息有误，请填写修改意见（如：出发日期改为 2026-12-06）";
    private static final String EMPTY_FIELD_TEXT = "未填写";
    private static final String ORDER_DETAIL_TEMPLATE = """
            **差旅单号**：%s
            **出发城市**：%s
            **目的城市**：%s
            **出发日期**：%s
            **返程日期**：%s
            **出差事由**：%s
            **当前状态**：%s""";

    private TravelOrderCardBuilder() {
    }

    /**
     * 构建草稿确认卡片：展示拟提交信息 +「确认提交审批」按钮 +「反馈修改」表单。
     */
    public static Map<String, Object> buildConfirmCard(TravelOrderRespVO order) {
        List<Map<String, Object>> elements = new ArrayList<>();
        elements.add(FeishuCardSchema.markdownElement(formatOrderDetails(order)));
        elements.add(confirmButtonElement(order.getOrderNo()));
        elements.add(FeishuCardSchema.hrElement());
        elements.add(feedbackFormElement(order.getOrderNo()));
        return FeishuCardSchema.buildCard(TITLE_CONFIRM, FeishuCardSchema.TEMPLATE_BLUE, elements);
    }

    /**
     * 构建已提交审批的只读卡片（移除交互按钮，防止重复提交）。
     */
    public static Map<String, Object> buildSubmittedCard(TravelOrderRespVO order) {
        return buildReadonlyCard(order, TITLE_SUBMITTED, FeishuCardSchema.TEMPLATE_GREEN, NOTE_SUBMITTED);
    }

    /**
     * 构建用户提交修改反馈后的只读提示卡片。
     */
    public static Map<String, Object> buildFeedbackSubmittedCard(TravelOrderRespVO order, String feedback) {
        return buildReadonlyCard(
                order,
                TITLE_FEEDBACK,
                FeishuCardSchema.TEMPLATE_ORANGE,
                NOTE_FEEDBACK_TEMPLATE.formatted(feedback));
    }

    /**
     * 构建通用状态只读卡片（例如订单已处于审批中/已取消等终态时刷新旧卡片）。
     */
    public static Map<String, Object> buildStatusReadonlyCard(TravelOrderRespVO order, String notice) {
        String template = TravelOrderStatus.PENDING_APPROVAL.matches(order.getStatus())
                || TravelOrderStatus.APPROVED.matches(order.getStatus())
                ? FeishuCardSchema.TEMPLATE_GREEN
                : FeishuCardSchema.TEMPLATE_ORANGE;
        return buildReadonlyCard(order, TITLE_STATUS_UPDATE, template, notice);
    }

    private static Map<String, Object> buildReadonlyCard(TravelOrderRespVO order,
                                                         String title,
                                                         String template,
                                                         String footerNote) {
        List<Map<String, Object>> elements = new ArrayList<>();
        elements.add(FeishuCardSchema.markdownElement(formatOrderDetails(order)));
        if (StringUtils.hasText(footerNote)) {
            elements.add(FeishuCardSchema.hrElement());
            elements.add(FeishuCardSchema.markdownElement(footerNote));
        }
        return FeishuCardSchema.buildCard(title, template, elements);
    }

    private static Map<String, Object> confirmButtonElement(String orderNo) {
        return Map.of(
                FeishuCardSchema.KEY_TAG, FeishuCardSchema.TAG_BUTTON,
                FeishuCardSchema.KEY_TEXT, FeishuCardSchema.plainText(FeishuCardAction.CONFIRM_TRAVEL_ORDER.getButtonText()),
                FeishuCardSchema.KEY_TYPE, FeishuCardSchema.BUTTON_TYPE_PRIMARY,
                FeishuCardSchema.KEY_BEHAVIORS, FeishuCardSchema.callbackBehaviors(Map.of(
                        FeishuCardAction.ACTION_KEY, FeishuCardAction.CONFIRM_TRAVEL_ORDER.getCode(),
                        FeishuCardAction.ORDER_NO_KEY, orderNo
                ))
        );
    }

    private static Map<String, Object> feedbackFormElement(String orderNo) {
        Map<String, Object> feedbackInput = Map.of(
                FeishuCardSchema.KEY_TAG, FeishuCardSchema.TAG_INPUT,
                FeishuCardSchema.KEY_NAME, FeishuCardAction.FEEDBACK_INPUT_NAME,
                FeishuCardSchema.KEY_REQUIRED, true,
                FeishuCardSchema.KEY_WIDTH, FeishuCardSchema.WIDTH_FILL,
                FeishuCardSchema.KEY_PLACEHOLDER, FeishuCardSchema.plainText(FEEDBACK_PLACEHOLDER)
        );
        Map<String, Object> submitButton = Map.of(
                FeishuCardSchema.KEY_TAG, FeishuCardSchema.TAG_BUTTON,
                FeishuCardSchema.KEY_NAME, FeishuCardAction.FEEDBACK_SUBMIT_NAME,
                FeishuCardSchema.KEY_TEXT, FeishuCardSchema.plainText(FeishuCardAction.FEEDBACK_TRAVEL_ORDER.getButtonText()),
                FeishuCardSchema.KEY_TYPE, FeishuCardSchema.BUTTON_TYPE_DEFAULT,
                FeishuCardSchema.KEY_FORM_ACTION_TYPE, FeishuCardSchema.FORM_ACTION_SUBMIT,
                FeishuCardSchema.KEY_BEHAVIORS, FeishuCardSchema.callbackBehaviors(Map.of(
                        FeishuCardAction.ACTION_KEY, FeishuCardAction.FEEDBACK_TRAVEL_ORDER.getCode(),
                        FeishuCardAction.ORDER_NO_KEY, orderNo
                ))
        );
        return FeishuCardSchema.formContainer(FeishuCardAction.FEEDBACK_FORM_NAME, List.of(feedbackInput, submitButton));
    }

    private static String formatOrderDetails(TravelOrderRespVO order) {
        String endDateText = order.getEndDate() != null ? order.getEndDate().toString() : EMPTY_FIELD_TEXT;
        String reasonText = StringUtils.hasText(order.getReason()) ? order.getReason() : EMPTY_FIELD_TEXT;
        return ORDER_DETAIL_TEMPLATE.formatted(
                order.getOrderNo(),
                order.getOriginCity(),
                order.getDestCity(),
                order.getStartDate(),
                endDateText,
                reasonText,
                TravelOrderStatus.resolveLabel(order.getStatus()));
    }
}
