package com.example.AppleBot.tools;

import com.example.AppleBot.enums.AskUserUiType;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import io.agentscope.core.tool.ToolSuspendException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.List;
import java.util.Objects;

/**
 * 主动向用户补充提问并挂起当前轮次的工具（基于 AgentScope ToolSuspendException）。
 */
@Slf4j
@Component
public class AskUserTool {

    public static final String ASK_USER = "ask_user";
    public static final String PARAM_QUESTION = "question";
    public static final String PARAM_UI_TYPE = "ui_type";
    public static final String PARAM_OPTIONS = "options";
    public static final String PARAM_FIELDS = "fields";
    public static final String FIELD_NAME = "name";
    public static final String FIELD_LABEL = "label";
    public static final String FIELD_TYPE = "type";
    public static final String FIELD_REQUIRED = "required";

    @Tool(
            name = ASK_USER,
            description = "向用户主动发起澄清、选项选择、二元确认或表单填写，挂起当前对话并由通道渲染交互卡片等待用户回答。仅在缺少必要参数、存在多个候选方案需用户决策或需补充表单信息时调用。")
    public String askUser(
            @ToolParam(name = PARAM_QUESTION, description = "展示给用户的提问说明（必填，不可为空）") String question,
            @ToolParam(
                    name = PARAM_UI_TYPE,
                    required = false,
                    description = "交互组件类型，默认 text；支持 text（文本）、number（数字）、select（单选，需传 options）、multi_select（多选，需传 options）、confirm（确认/取消）、date（日期）、form（多字段表单，需传 fields）")
                    String uiType,
            @ToolParam(
                    name = PARAM_OPTIONS,
                    required = false,
                    description = "候选项列表；当 ui_type 为 select 或 multi_select 时必须提供")
                    List<String> options,
            @ToolParam(
                    name = PARAM_FIELDS,
                    required = false,
                    description = "多字段表单的字段清单；当 ui_type 为 form 时必须提供")
                    List<FormField> fields) {
        if (!StringUtils.hasText(question)) {
            return "提问内容 question 不能为空，请补充展示给用户的提问说明后重新调用 " + ASK_USER + "。";
        }

        AskUserUiType resolvedUiType;
        if (!StringUtils.hasText(uiType)) {
            resolvedUiType = AskUserUiType.DEFAULT;
        } else {
            resolvedUiType = AskUserUiType.fromCode(uiType).orElse(null);
            if (resolvedUiType == null) {
                return "不支持的 ui_type：" + uiType.trim()
                        + "。合法枚举值为：" + AskUserUiType.supportedCodesText()
                        + "，请修正后重新调用 " + ASK_USER + "。";
            }
        }

        if (resolvedUiType.isChoiceType()
                && (options == null || options.stream().noneMatch(StringUtils::hasText))) {
            return "ui_type 为 " + resolvedUiType.getCode() + " 时缺少候选项 options，请提供非空的候选项列表后重新调用 " + ASK_USER + "。";
        }

        if (resolvedUiType == AskUserUiType.FORM
                && (fields == null || fields.stream().noneMatch(Objects::nonNull))) {
            return "ui_type 为 form 时缺少表单字段 fields，请提供至少一个字段定义后重新调用 " + ASK_USER + "。";
        }

        String trimmedQuestion = question.trim();
        log.debug("ask_user 校验通过并挂起等待用户补充信息: uiType={}, question={}", resolvedUiType.getCode(), trimmedQuestion);
        throw new ToolSuspendException(trimmedQuestion);
    }

    /**
     * form 交互卡片的单个表单字段定义。
     */
    public record FormField(
            @ToolParam(name = FIELD_NAME, description = "字段提交键名（英文标识，如：start_date）") String name,
            @ToolParam(name = FIELD_LABEL, description = "展示给用户的字段名称（如：出发日期）") String label,
            @ToolParam(name = FIELD_TYPE, required = false, description = "字段输入类型，如 text、number、date，默认 text") String type,
            @ToolParam(name = FIELD_REQUIRED, required = false, description = "是否必填，默认 true") Boolean required) {
    }
}
