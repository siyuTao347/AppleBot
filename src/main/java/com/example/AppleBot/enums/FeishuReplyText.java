package com.example.AppleBot.enums;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

@Getter
@RequiredArgsConstructor
public enum FeishuReplyText {

    ACTION_RECEIVED("已收到操作"),
    TURN_ENDED("该回复已结束"),
    STOPPING("正在停止…"),
    PROCESS_ERROR("处理消息出错，请稍后重试"),
    STREAM_ERROR("生成回复时出现异常，请稍后重试。"),
    USER_UNBOUND("飞书账号尚未绑定系统员工信息，请联系管理员"),
    EMPTY_REPLY("（无回复内容）"),
    CONVERSATION_BUSY("当前聊天仍在处理中，请等待回复完成或先停止生成后再试。"),
    NO_SESSIONS("暂无历史会话，直接提问即可创建会话。"),
    TRAVEL_ORDER_CONFIRMED("差旅申请单已提交审批"),
    TRAVEL_ORDER_FEEDBACK_RECEIVED("已收到修改反馈，正在为您重新处理…"),
    TRAVEL_ORDER_FEEDBACK_EMPTY("请填写需要修改的具体内容后再提交"),
    TRAVEL_ORDER_NOT_DRAFT("该差旅申请单已非草稿状态，无法修改"),
    TRAVEL_ORDER_NOT_FOUND("未找到对应的差旅申请单"),
    HITL_EXPIRED("该交互已过期或已处理，请勿重复操作"),
    HITL_CONFIRM_SUBMITTED("已确认执行，正在继续处理…"),
    HITL_REJECT_SUBMITTED("已取消该操作，正在通知助手…"),
    HITL_ANSWER_SUBMITTED("已收到您的回复，正在继续处理…"),
    HITL_NUMBER_INVALID("请输入合法的数字后再提交"),
    HITL_FORM_EMPTY("请先填写必要信息后再提交"),
    HITL_WAITING_CONFIRM_FALLBACK("正在等待您的操作确认，请在下方确认卡片中选择确认或拒绝。"),
    HITL_WAITING_INPUT_PREFIX("需要您补充信息：%s"),
    HITL_WAITING_INPUT_FALLBACK("正在等待您补充信息，请在下方卡片中填写或直接发送文本回复。"),
    HITL_CARD_TITLE_EXPIRED("交互已失效"),
    HITL_CARD_TITLE_CONFIRMED("已确认执行"),
    HITL_CARD_TITLE_REJECTED("已取消操作"),
    HITL_CARD_TITLE_ANSWERED("已提交补充信息"),
    HITL_CARD_BODY_CONFIRMED("已收到您的确认，正在继续执行 `%s`…"),
    HITL_CARD_BODY_REJECTED("已取消执行 `%s`。"),
    HITL_CARD_BODY_ANSWERED("**您的回复**：%s"),
    HITL_TURN_QUESTION_CONFIRM("确认执行工具：%s"),
    HITL_TURN_QUESTION_REJECT("拒绝执行工具：%s"),
    HITL_TURN_QUESTION_ANSWER("补充信息：%s"),
    SESSION_CURRENT_TAG("【当前】"),
    SESSION_ID_LINE("\n会话ID：%s"),
    SESSION_SWITCHED("已切换到会话：%s\n会话ID：%s\n继续提问时将自动载入该会话的历史问答。"),
    TRAVEL_ORDER_FEEDBACK_PROMPT("我刚才提交的差旅草稿单（单号：%s）信息有误，需要按以下意见修改：%s。请修改该草稿单并再次发给我确认。");

    private final String text;

    public String format(Object... args) {
        return text.formatted(args);
    }
}
