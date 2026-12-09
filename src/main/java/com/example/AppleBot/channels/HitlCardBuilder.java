package com.example.AppleBot.channels;

import com.example.AppleBot.entity.record.PendingInteraction;
import com.example.AppleBot.enums.AskUserUiType;
import com.example.AppleBot.enums.FeishuCardAction;
import com.example.AppleBot.tools.AskUserTool;
import com.example.AppleBot.tools.TravelBookingTools;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 人机协同（Permission ASK 操作确认 & ask_user 补充信息）飞书交互卡片（Card JSON 2.0）构建器。
 */
public final class HitlCardBuilder {

    public static final String TEMPLATE_BLUE = FeishuCardSchema.TEMPLATE_BLUE;
    public static final String TEMPLATE_ORANGE = FeishuCardSchema.TEMPLATE_ORANGE;
    public static final String TEMPLATE_GREEN = FeishuCardSchema.TEMPLATE_GREEN;
    public static final String TEMPLATE_GREY = FeishuCardSchema.TEMPLATE_GREY;

    private static final int INLINE_SELECT_THRESHOLD = 4;
    private static final int DEFAULT_COLUMN_WEIGHT = 1;

    private static final String PARAM_REASON = "reason";
    private static final String TITLE_PERMISSION_CONFIRM = "敏感操作待确认";
    private static final String TITLE_ASK_USER = "需要您补充信息";
    private static final String DEFAULT_ASK_QUESTION = "请补充以下信息：";
    private static final String DEFAULT_TOOL_LABEL = "敏感工具调用";
    private static final String CONFIRM_OPERATION_PREFIX = "**待确认操作**：";
    private static final String CONFIRM_OPTION_TEXT = "确认";
    private static final String CANCEL_OPTION_TEXT = "取消";
    private static final String PLACEHOLDER_SELECT = "请选择";
    private static final String PLACEHOLDER_SELECT_FALLBACK = "请输入您的选择…";
    private static final String PLACEHOLDER_MULTI_SELECT = "请选择（可多选）";
    private static final String PLACEHOLDER_MULTI_SELECT_FALLBACK = "请输入选项（多项可用逗号分隔）…";
    private static final String PLACEHOLDER_DATE = "请选择日期（yyyy-MM-dd）";
    private static final String PLACEHOLDER_NUMBER = "请输入数字…";
    private static final String PLACEHOLDER_TEXT = "请输入回复内容…";
    private static final String PLACEHOLDER_SELECT_PREFIX = "请选择";
    private static final String PLACEHOLDER_INPUT_PREFIX = "请输入";
    private static final String PLACEHOLDER_NUMBER_FIELD_TEMPLATE = "请输入数字（%s）";
    private static final String FALLBACK_FIELD_NAME_PREFIX = "field_";
    private static final String ASK_USER_FOOTER_TIP = "💡 若暂不方便操作卡片，也可直接在聊天框发送文字回复。";

    private static final Map<String, String> TOOL_LABELS = Map.of(
            TravelBookingTools.BOOK_TRAVEL, "办理机票/火车票/酒店预订",
            TravelBookingTools.CANCEL_BOOKING, "取消已确认预订订单"
    );

    private static final Map<String, String> PARAM_LABELS = Map.of(
            TravelBookingTools.PARAM_ORDER_NO, "关联差旅单号",
            TravelBookingTools.PARAM_BOOKING_TYPE, "预订类型",
            TravelBookingTools.PARAM_ITEM_TITLE, "预订内容",
            TravelBookingTools.PARAM_AMOUNT, "订单金额（元）",
            TravelBookingTools.PARAM_BOOKING_NO, "预订编号",
            PARAM_REASON, "原因/说明"
    );

    private HitlCardBuilder() {
    }

    /**
     * 构建 Permission ASK 敏感操作确认卡片：展示关键参数 + 确认/拒绝并排按钮。
     */
    public static Map<String, Object> buildPermissionConfirmCard(PendingInteraction interaction) {
        String toolName = interaction.toolCall() != null ? interaction.toolCall().getName() : "";
        Map<String, Object> input = readInput(interaction);

        List<Map<String, Object>> elements = new ArrayList<>();
        elements.add(FeishuCardSchema.markdownElement(formatConfirmDetails(toolName, input)));
        elements.add(FeishuCardSchema.hrElement());
        elements.add(Map.of(
                FeishuCardSchema.KEY_TAG, FeishuCardSchema.TAG_COLUMN_SET,
                FeishuCardSchema.KEY_COLUMNS, List.of(
                        weightedButtonColumn(
                                FeishuCardAction.CONFIRM_TOOL.getButtonText(),
                                FeishuCardSchema.BUTTON_TYPE_PRIMARY,
                                Map.of(
                                        FeishuCardAction.ACTION_KEY, FeishuCardAction.CONFIRM_TOOL.getCode(),
                                        FeishuCardAction.INTERACTION_ID_KEY, interaction.interactionId())),
                        weightedButtonColumn(
                                FeishuCardAction.REJECT_TOOL.getButtonText(),
                                FeishuCardSchema.BUTTON_TYPE_DANGER,
                                Map.of(
                                        FeishuCardAction.ACTION_KEY, FeishuCardAction.REJECT_TOOL.getCode(),
                                        FeishuCardAction.INTERACTION_ID_KEY, interaction.interactionId()))
                )));
        return FeishuCardSchema.buildCard(TITLE_PERMISSION_CONFIRM, TEMPLATE_ORANGE, elements);
    }

    /**
     * 按 ask_user 的 ui_type（text/number/select/multi_select/confirm/date/form）构建飞书交互卡片。
     */
    public static Map<String, Object> buildAskUserCard(PendingInteraction interaction) {
        Map<String, Object> input = readInput(interaction);
        String question = readText(input.get(AskUserTool.PARAM_QUESTION), DEFAULT_ASK_QUESTION);
        AskUserUiType uiType = AskUserUiType.resolveOrDefault(interaction.uiType());
        String interactionId = interaction.interactionId();

        List<Map<String, Object>> elements = new ArrayList<>();
        elements.add(FeishuCardSchema.markdownElement(question));

        switch (uiType) {
            case CONFIRM -> elements.add(buildConfirmChoiceButtons(interactionId));
            case SELECT -> {
                List<String> options = extractOptions(input);
                if (!options.isEmpty() && options.size() <= INLINE_SELECT_THRESHOLD) {
                    elements.addAll(buildSelectButtonGroup(interactionId, options));
                } else if (!options.isEmpty()) {
                    elements.add(buildSingleForm(interactionId, buildSelectControl(
                            FeishuCardSchema.TAG_SELECT_STATIC,
                            FeishuCardAction.ASK_USER_INPUT_NAME,
                            PLACEHOLDER_SELECT,
                            options)));
                } else {
                    elements.add(buildSingleForm(interactionId, buildInputElement(
                            FeishuCardAction.ASK_USER_INPUT_NAME, true, PLACEHOLDER_SELECT_FALLBACK)));
                }
            }
            case MULTI_SELECT -> {
                List<String> options = extractOptions(input);
                Map<String, Object> control = !options.isEmpty()
                        ? buildSelectControl(
                        FeishuCardSchema.TAG_MULTI_SELECT_STATIC,
                        FeishuCardAction.ASK_USER_INPUT_NAME,
                        PLACEHOLDER_MULTI_SELECT,
                        options)
                        : buildInputElement(FeishuCardAction.ASK_USER_INPUT_NAME, true, PLACEHOLDER_MULTI_SELECT_FALLBACK);
                elements.add(buildSingleForm(interactionId, control));
            }
            case DATE -> elements.add(buildSingleForm(interactionId, buildDatePickerElement(
                    FeishuCardAction.ASK_USER_INPUT_NAME, true, PLACEHOLDER_DATE)));
            case NUMBER -> elements.add(buildSingleForm(interactionId, buildInputElement(
                    FeishuCardAction.ASK_USER_INPUT_NAME, true, PLACEHOLDER_NUMBER)));
            case FORM -> elements.add(buildMultiFieldForm(interactionId, input.get(AskUserTool.PARAM_FIELDS)));
            case TEXT -> elements.add(buildSingleForm(interactionId, buildInputElement(
                    FeishuCardAction.ASK_USER_INPUT_NAME, true, PLACEHOLDER_TEXT)));
        }

        elements.add(FeishuCardSchema.hrElement());
        elements.add(FeishuCardSchema.markdownElement(ASK_USER_FOOTER_TIP));
        return FeishuCardSchema.buildCard(TITLE_ASK_USER, TEMPLATE_BLUE, elements);
    }

    /**
     * 构建交互提交或放弃后的只读状态卡片（移除按钮与表单，防止重复提交）。
     */
    public static Map<String, Object> buildReadonlyStatusCard(String title, String content, String template) {
        return FeishuCardSchema.buildCard(title, template, List.of(FeishuCardSchema.markdownElement(content)));
    }

    private static Map<String, Object> buildConfirmChoiceButtons(String interactionId) {
        return Map.of(
                FeishuCardSchema.KEY_TAG, FeishuCardSchema.TAG_COLUMN_SET,
                FeishuCardSchema.KEY_COLUMNS, List.of(
                        weightedButtonColumn(CONFIRM_OPTION_TEXT, FeishuCardSchema.BUTTON_TYPE_PRIMARY, Map.of(
                                FeishuCardAction.ACTION_KEY, FeishuCardAction.SUBMIT_ASK_USER.getCode(),
                                FeishuCardAction.INTERACTION_ID_KEY, interactionId,
                                FeishuCardAction.OPTION_VALUE_KEY, CONFIRM_OPTION_TEXT)),
                        weightedButtonColumn(CANCEL_OPTION_TEXT, FeishuCardSchema.BUTTON_TYPE_DEFAULT, Map.of(
                                FeishuCardAction.ACTION_KEY, FeishuCardAction.SUBMIT_ASK_USER.getCode(),
                                FeishuCardAction.INTERACTION_ID_KEY, interactionId,
                                FeishuCardAction.OPTION_VALUE_KEY, CANCEL_OPTION_TEXT))
                ));
    }

    private static List<Map<String, Object>> buildSelectButtonGroup(String interactionId, List<String> options) {
        List<Map<String, Object>> buttons = new ArrayList<>(options.size());
        for (int i = 0; i < options.size(); i++) {
            String option = options.get(i);
            buttons.add(callbackButton(
                    option,
                    i == 0 ? FeishuCardSchema.BUTTON_TYPE_PRIMARY : FeishuCardSchema.BUTTON_TYPE_DEFAULT,
                    Map.of(
                            FeishuCardAction.ACTION_KEY, FeishuCardAction.SUBMIT_ASK_USER.getCode(),
                            FeishuCardAction.INTERACTION_ID_KEY, interactionId,
                            FeishuCardAction.OPTION_VALUE_KEY, option)));
        }
        return buttons;
    }

    private static Map<String, Object> buildSingleForm(String interactionId, Map<String, Object> controlElement) {
        return FeishuCardSchema.formContainer(
                FeishuCardAction.ASK_USER_FORM_NAME,
                List.of(controlElement, formSubmitButton(interactionId)));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> buildMultiFieldForm(String interactionId, Object rawFields) {
        List<Map<String, Object>> formElements = new ArrayList<>();
        if (rawFields instanceof List<?> list) {
            for (int i = 0; i < list.size(); i++) {
                Object item = list.get(i);
                if (!(item instanceof Map<?, ?> map)) {
                    continue;
                }
                Map<String, Object> field = (Map<String, Object>) map;
                String name = readText(field.get(AskUserTool.FIELD_NAME), FALLBACK_FIELD_NAME_PREFIX + i);
                String label = readText(field.get(AskUserTool.FIELD_LABEL), name);
                String type = readText(field.get(AskUserTool.FIELD_TYPE), AskUserUiType.DEFAULT.getCode());
                boolean required = !Boolean.FALSE.equals(field.get(AskUserTool.FIELD_REQUIRED));
                formElements.add(FeishuCardSchema.markdownElement("**" + label + (required ? " *" : "") + "**"));
                if (AskUserUiType.DATE.matches(type)) {
                    formElements.add(buildDatePickerElement(name, required, PLACEHOLDER_SELECT_PREFIX + label));
                } else {
                    String placeholder = AskUserUiType.NUMBER.matches(type)
                            ? PLACEHOLDER_NUMBER_FIELD_TEMPLATE.formatted(label)
                            : PLACEHOLDER_INPUT_PREFIX + label;
                    formElements.add(buildInputElement(name, required, placeholder));
                }
            }
        }
        if (formElements.isEmpty()) {
            formElements.add(buildInputElement(FeishuCardAction.ASK_USER_INPUT_NAME, true, PLACEHOLDER_TEXT));
        }
        formElements.add(formSubmitButton(interactionId));
        return FeishuCardSchema.formContainer(FeishuCardAction.ASK_USER_FORM_NAME, formElements);
    }

    private static Map<String, Object> buildInputElement(String name, boolean required, String placeholder) {
        return Map.of(
                FeishuCardSchema.KEY_TAG, FeishuCardSchema.TAG_INPUT,
                FeishuCardSchema.KEY_NAME, name,
                FeishuCardSchema.KEY_REQUIRED, required,
                FeishuCardSchema.KEY_WIDTH, FeishuCardSchema.WIDTH_FILL,
                FeishuCardSchema.KEY_PLACEHOLDER, FeishuCardSchema.plainText(placeholder));
    }

    private static Map<String, Object> buildDatePickerElement(String name, boolean required, String placeholder) {
        return Map.of(
                FeishuCardSchema.KEY_TAG, FeishuCardSchema.TAG_DATE_PICKER,
                FeishuCardSchema.KEY_NAME, name,
                FeishuCardSchema.KEY_REQUIRED, required,
                FeishuCardSchema.KEY_WIDTH, FeishuCardSchema.WIDTH_FILL,
                FeishuCardSchema.KEY_PLACEHOLDER, FeishuCardSchema.plainText(placeholder));
    }

    private static Map<String, Object> buildSelectControl(String tag,
                                                          String name,
                                                          String placeholder,
                                                          List<String> options) {
        List<Map<String, Object>> optionItems = new ArrayList<>(options.size());
        for (String opt : options) {
            optionItems.add(Map.of(
                    FeishuCardSchema.KEY_TEXT, FeishuCardSchema.plainText(opt),
                    FeishuCardSchema.KEY_VALUE, opt));
        }
        return Map.of(
                FeishuCardSchema.KEY_TAG, tag,
                FeishuCardSchema.KEY_NAME, name,
                FeishuCardSchema.KEY_REQUIRED, true,
                FeishuCardSchema.KEY_WIDTH, FeishuCardSchema.WIDTH_FILL,
                FeishuCardSchema.KEY_PLACEHOLDER, FeishuCardSchema.plainText(placeholder),
                FeishuCardSchema.KEY_OPTIONS, optionItems);
    }

    private static Map<String, Object> formSubmitButton(String interactionId) {
        return Map.of(
                FeishuCardSchema.KEY_TAG, FeishuCardSchema.TAG_BUTTON,
                FeishuCardSchema.KEY_NAME, FeishuCardAction.ASK_USER_SUBMIT_NAME,
                FeishuCardSchema.KEY_TEXT, FeishuCardSchema.plainText(FeishuCardAction.SUBMIT_ASK_USER.getButtonText()),
                FeishuCardSchema.KEY_TYPE, FeishuCardSchema.BUTTON_TYPE_PRIMARY,
                FeishuCardSchema.KEY_FORM_ACTION_TYPE, FeishuCardSchema.FORM_ACTION_SUBMIT,
                FeishuCardSchema.KEY_BEHAVIORS, FeishuCardSchema.callbackBehaviors(Map.of(
                        FeishuCardAction.ACTION_KEY, FeishuCardAction.SUBMIT_ASK_USER.getCode(),
                        FeishuCardAction.INTERACTION_ID_KEY, interactionId)));
    }

    private static Map<String, Object> weightedButtonColumn(String text,
                                                            String buttonType,
                                                            Map<String, Object> callbackValue) {
        return Map.of(
                FeishuCardSchema.KEY_TAG, FeishuCardSchema.TAG_COLUMN,
                FeishuCardSchema.KEY_WIDTH, FeishuCardSchema.WIDTH_WEIGHTED,
                FeishuCardSchema.KEY_WEIGHT, DEFAULT_COLUMN_WEIGHT,
                FeishuCardSchema.KEY_ELEMENTS, List.of(callbackButton(text, buttonType, callbackValue)));
    }

    private static Map<String, Object> callbackButton(String text,
                                                      String buttonType,
                                                      Map<String, Object> callbackValue) {
        return Map.of(
                FeishuCardSchema.KEY_TAG, FeishuCardSchema.TAG_BUTTON,
                FeishuCardSchema.KEY_TEXT, FeishuCardSchema.plainText(text),
                FeishuCardSchema.KEY_TYPE, buttonType,
                FeishuCardSchema.KEY_WIDTH, FeishuCardSchema.WIDTH_FILL,
                FeishuCardSchema.KEY_BEHAVIORS, FeishuCardSchema.callbackBehaviors(callbackValue));
    }

    private static String formatConfirmDetails(String toolName, Map<String, Object> input) {
        String label = TOOL_LABELS.getOrDefault(toolName, StringUtils.hasText(toolName) ? toolName : DEFAULT_TOOL_LABEL);
        StringBuilder sb = new StringBuilder(CONFIRM_OPERATION_PREFIX).append(label);
        if (StringUtils.hasText(toolName)) {
            sb.append(" (`").append(toolName).append("`)");
        }
        if (input != null && !input.isEmpty()) {
            for (Map.Entry<String, Object> entry : input.entrySet()) {
                if (entry.getValue() == null) {
                    continue;
                }
                String paramLabel = PARAM_LABELS.getOrDefault(entry.getKey(), entry.getKey());
                sb.append('\n').append("**").append(paramLabel).append("**：").append(entry.getValue());
            }
        }
        return sb.toString();
    }

    private static Map<String, Object> readInput(PendingInteraction interaction) {
        return interaction.toolCall() != null && interaction.toolCall().getInput() != null
                ? interaction.toolCall().getInput()
                : Map.of();
    }

    private static List<String> extractOptions(Map<String, Object> input) {
        Object raw = input.get(AskUserTool.PARAM_OPTIONS);
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (Object item : list) {
            if (item != null && StringUtils.hasText(String.valueOf(item))) {
                out.add(String.valueOf(item).trim());
            }
        }
        return List.copyOf(out);
    }

    private static String readText(Object value, String fallback) {
        if (value == null) {
            return fallback;
        }
        String text = String.valueOf(value).trim();
        return StringUtils.hasText(text) ? text : fallback;
    }
}
