package com.example.AppleBot.channels;

import com.example.AppleBot.enums.*;
import com.example.AppleBot.entity.record.RenderedReply;
import com.example.AppleBot.enums.agentEnums.BotAgentEnum;
import com.example.AppleBot.intention.middle.IntentRoutingMiddleWare;
import com.example.AppleBot.service.impl.TravelOrderServiceImpl;
import com.example.AppleBot.tools.TravelOrderTools;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lark.oapi.Client;

import com.lark.oapi.service.cardkit.v1.enums.CardTypeEnum;
import com.lark.oapi.service.cardkit.v1.model.*;

import com.lark.oapi.service.im.v1.model.ReplyMessageReq;
import com.lark.oapi.service.im.v1.model.ReplyMessageReqBody;
import com.lark.oapi.service.im.v1.model.ReplyMessageResp;
import io.agentscope.core.event.*;
import io.agentscope.core.message.GenerateReason;
import lombok.extern.slf4j.Slf4j;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;
import reactor.core.Exceptions;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;


@Slf4j
public class FeishuCardRenderer {

    private static final long THROTTLE_MS = 300L;
    private static final String TODO_WRITE_TOOL = "todo_write";

    private final Client apiClient;
    private final ObjectMapper objectMapper;

    public FeishuCardRenderer(Client apiClient, ObjectMapper
            objectMapper) {
        this.apiClient = apiClient;
        this.objectMapper = objectMapper;
    }

    public RenderedReply renderStream(String replyToMessageId, Flux<AgentEvent> events) throws Exception {
        return renderStream(replyToMessageId, UUID.randomUUID().toString(), events);
    }

    public RenderedReply renderStream(String replyToMessageId, String turnId, Flux<AgentEvent> events) throws Exception {
        String cardId = createStreamingCard(turnId);
        boolean interrupted = false;
        replyWithCard(replyToMessageId, cardId);
        AtomicInteger seq = new AtomicInteger(0);
        StringBuilder fullText = new StringBuilder();
        String lastFlushedText = "";
        long lastPushMs = 0L;
        boolean failed = false;
        Map<String, StringBuilder> draftToolResults = new LinkedHashMap<>();
        Map<String, StringBuilder> todoToolResults = new LinkedHashMap<>();
        try {
            // 将错误作为有序信号消费，保留错误之前已经生成的回复片段。
            for (var signal : events.materialize().toIterable()) {
                if (signal.isOnError()) {
                    throw Exceptions.propagate(signal.getThrowable());
                }
                if (!signal.isOnNext()) {
                    continue;
                }
                AgentEvent event = signal.get();
                if (event instanceof AgentStartEvent start) {
                    String agentLabel = StringUtils.hasText(start.getSource())
                            ? BotAgentEnum.resolveDisplayName(start.getSource())
                            : start.getName();
                    if (StringUtils.hasText(agentLabel)) {
                        updateElement(cardId, FeishuCardElement.STATUS.getElementId(),
                                FeishuCardStatus.PROCESSING.withDetail(agentLabel), seq);
                    }
                } else if (event instanceof CustomEvent custom
                        && IntentRoutingMiddleWare.TASK_LIST_UPDATE_EVENT.equals(custom.getName())
                        && !StringUtils.hasText(custom.getSource())) {
                    Object rawContent = custom.getValue() == null ? null : custom.getValue().get("content");
                    if (rawContent instanceof String text) {
                        String formatted = formatTodoChecklist(text);
                        if (StringUtils.hasText(formatted)) {
                            updateElement(cardId, FeishuCardElement.TASK_LIST.getElementId(), formatted, seq);
                        }
                    }
                } else if (event instanceof ToolCallStartEvent tool) {
                    if (!StringUtils.hasText(tool.getToolCallName())) {
                        continue;
                    }
                    String statusText;
                    if (TODO_WRITE_TOOL.equals(tool.getToolCallName()) && !StringUtils.hasText(tool.getSource())) {
                        statusText = FeishuCardStatus.UPDATING_TASKS.getText();
                    } else {
                        statusText = StringUtils.hasText(tool.getSource())
                                ? BotAgentEnum.resolveDisplayName(tool.getSource())
                                        + FeishuCardStatus.EXECUTING.withDetail(tool.getToolCallName())
                                : FeishuCardStatus.EXECUTING.withDetail(tool.getToolCallName());
                    }
                    updateElement(cardId, FeishuCardElement.STATUS.getElementId(), statusText, seq);
                } else if (event instanceof ToolResultTextDeltaEvent toolDelta) {
                    if (StringUtils.hasText(toolDelta.getDelta())) {
                        if (TravelOrderTools.isDraftMutationTool(toolDelta.getToolCallName())) {
                            appendToolDelta(draftToolResults, toolDelta.getToolCallId(),
                                    toolDelta.getToolCallName(), toolDelta.getDelta());
                        } else if (TODO_WRITE_TOOL.equals(toolDelta.getToolCallName())
                                && !StringUtils.hasText(toolDelta.getSource())) {
                            appendToolDelta(todoToolResults, toolDelta.getToolCallId(),
                                    toolDelta.getToolCallName(), toolDelta.getDelta());
                        }
                    }
                } else if (event instanceof ToolResultEndEvent toolEnd) {
                    if (TODO_WRITE_TOOL.equals(toolEnd.getToolCallName())
                            && !StringUtils.hasText(toolEnd.getSource())) {
                        StringBuilder raw = todoToolResults.remove(
                                toolCallKey(toolEnd.getToolCallId(), toolEnd.getToolCallName()));
                        if (raw != null) {
                            String formatted = formatTodoChecklist(raw.toString());
                            if (StringUtils.hasText(formatted)) {
                                updateElement(cardId, FeishuCardElement.TASK_LIST.getElementId(), formatted, seq);
                            }
                        }
                    }
                } else if (event instanceof TextBlockDeltaEvent delta) {
                    if (delta.getDelta() != null && !delta.getDelta().isEmpty()) {
                        if (StringUtils.hasText(delta.getSource())) {
                            continue;
                        }
                        fullText.append(delta.getDelta());
                        long now = System.currentTimeMillis();
                        if (now - lastPushMs >= THROTTLE_MS) {
                            String current = fullText.toString();
                            updateElement(cardId, FeishuCardElement.CONTENT.getElementId(), current, seq);
                            lastFlushedText = current;
                            lastPushMs = now;
                        }
                    }
                } else if (event instanceof AgentResultEvent result && result.getResult() != null) {
                    if (StringUtils.hasText(result.getSource())) {
                        continue;
                    }
                    String finalContent = result.getResult().getTextContent();
                    if (finalContent != null && !finalContent.isEmpty() && fullText.isEmpty()) {
                        fullText.append(finalContent);
                    }
                    if (result.getResult().getGenerateReason() == GenerateReason.INTERRUPTED) {
                        interrupted = true;
                    }
                } else if (event instanceof AgentEndEvent end) {
                    if (StringUtils.hasText(end.getSource())) {
                        updateElement(cardId, FeishuCardElement.STATUS.getElementId(),
                                FeishuCardStatus.SUMMARIZING.getText(), seq);
                    }
                }
            }
        } catch (Exception e) {
            failed = true;
            log.error("流式事件消费异常, cardId={}", cardId, e);
            if (fullText.isEmpty()) {
                fullText.append(FeishuReplyText.STREAM_ERROR.getText());
            }
        } finally {
            String finalText = fullText.isEmpty() ? FeishuReplyText.EMPTY_REPLY.getText() :
                    fullText.toString();
            if (!finalText.equals(lastFlushedText)) {
                safeUpdateElement(cardId, FeishuCardElement.CONTENT.getElementId(), finalText, seq);
            }
            FeishuCardStatus finalStatus = interrupted ? FeishuCardStatus.STOPPED
                    : (failed ? FeishuCardStatus.FAILED : FeishuCardStatus.COMPLETED);
            safeUpdateElement(cardId, FeishuCardElement.STATUS.getElementId(), finalStatus.getText(), seq);
            safeDeleteStopButtonMode(cardId, seq);
            closeStreamingMode(cardId, seq);
        }

        Set<String> orderNos = new LinkedHashSet<>();
        if (!failed && !interrupted) {
            for (StringBuilder resultText : draftToolResults.values()) {
                TravelOrderServiceImpl.extractOrderNo(resultText.toString()).ifPresent(orderNos::add);
            }
        }
        ChatTurnStatus status = interrupted ? ChatTurnStatus.INTERRUPTED
                : (failed ? ChatTurnStatus.FAILED : ChatTurnStatus.COMPLETED);
        return new RenderedReply(fullText.isEmpty() ? FeishuReplyText.EMPTY_REPLY.getText() : fullText.toString(),
                status, List.copyOf(orderNos));
    }

    private void safeDeleteStopButtonMode(String cardId, AtomicInteger seq) {
        try {
            DeleteCardElementReq req = DeleteCardElementReq.newBuilder()
                    .cardId(cardId)
                    .elementId(FeishuCardElement.STOP_BUTTON.getElementId())
                    .deleteCardElementReqBody(DeleteCardElementReqBody.newBuilder()
                            .sequence(seq.incrementAndGet())
                            .uuid(UUID.randomUUID().toString())
                            .build())
                    .build();
            DeleteCardElementResp resp = apiClient.cardkit().v1().cardElement().delete(req);
            if(resp!=null&&!resp.success()){
                log.warn("delete req failure , because : {}", resp.getError());
            }
        }catch (Exception e){
            log.warn("delete stop button mode error, cardId = {}", cardId,e);
        }
    }

    private void closeStreamingMode(String cardId, AtomicInteger seq) {
        try {
            String settingsJson = objectMapper.writeValueAsString(
                    Map.of("config", Map.of("streaming_mode",
                            false)));
            SettingsCardReq req = SettingsCardReq.newBuilder()
                    .cardId(cardId)
                    .settingsCardReqBody(SettingsCardReqBody.newBuilder()
                                    .settings(settingsJson)
                                    .sequence(seq.incrementAndGet())
                                    .uuid(UUID.randomUUID().toString())
                                    .build())
                    .build();
            var resp = apiClient.cardkit().v1().card().settings(req);
            if (!resp.success()) {
                log.warn("关闭流式模式失败, cardId={}, code={}, msg={}",
                        cardId, resp.getCode(), resp.getMsg());
            }
        } catch (Exception e) {
            log.warn("关闭流式模式异常, cardId={}", cardId, e);
        }
    }

    private void safeUpdateElement(String cardId, String elementId,
                                   String content, AtomicInteger seq) {
        try {
            updateElement(cardId, elementId, content, seq);
        } catch (Exception e) {
            log.warn("收尾更新卡片元素失败, cardId={}, elementId={}",
                    cardId, elementId, e);
        }
    }

    private String createStreamingCard(String turnId) throws Exception {
        Map<String, Object> card = Map.of(
                "schema", "2.0",
                "config", Map.of(
                        "streaming_mode", true,
                        "summary", Map.of("content", FeishuCardStatus.THINKING.getText())),
                "body", Map.of(
                        "elements", List.of(
                                Map.of("tag", "markdown",
                                        "element_id", FeishuCardElement.STATUS.getElementId(), "content",
                                        FeishuCardStatus.THINKING.getText()),
                                Map.of("tag", "markdown",
                                        "element_id", FeishuCardElement.TASK_LIST.getElementId(), "content",
                                        ""),
                                Map.of("tag", "markdown",
                                        "element_id", FeishuCardElement.TASK_LIST.getElementId(), "content",
                                        ""),
                                Map.of("tag", "markdown",
                                        "element_id", FeishuCardElement.CONTENT.getElementId(), "content",
                                        ""),
                                Map.of("tag", "button",
                                        "element_id", FeishuCardElement.STOP_BUTTON.getElementId(),
                                        "text", Map.of("tag", "plain_text", "content", FeishuCardAction.STOP.getButtonText()),
                                        "type", "danger",
                                        "size", "small",
                                        "behaviors", List.of(Map.of(
                                                "type", "callback",
                                                "value", Map.of(
                                                        FeishuCardAction.ACTION_KEY, FeishuCardAction.STOP.getCode(),
                                                        FeishuCardAction.TURN_ID_KEY, turnId)
                                        ))))));

        CreateCardReq req = CreateCardReq.newBuilder()
                .createCardReqBody(CreateCardReqBody.newBuilder()
                        .type(CardTypeEnum.CARD_JSON.getValue())
                        .data(objectMapper.writeValueAsString(card))
                        .build()).build();

        CreateCardResp resp =
                apiClient.cardkit().v1().card().create(req);
        if (!resp.success() || resp.getData() == null) {
            throw new IllegalStateException(
                    "创建流式卡片失败, code=" + resp.getCode() +
                            ",msg=" + resp.getMsg());
        }
        return resp.getData().getCardId();
    }

    private void replyWithCard(String messageId, String cardId) throws Exception {
        String contentJson = objectMapper.writeValueAsString(
                Map.of("type", "card", "data", Map.of("card_id",
                        cardId)));
        ReplyMessageReq req = ReplyMessageReq.newBuilder()
                .messageId(messageId)
                .replyMessageReqBody(ReplyMessageReqBody.newBuilder()
                        .msgType(FeishuMsgType.INTERACTIVE.getValue())
                        .content(contentJson)
                        .build())
                .build();
        ReplyMessageResp resp =
                apiClient.im().v1().message().reply(req);
        if (!resp.success()) {
            throw new IllegalStateException(
                    "发送卡片消息失败, code=" + resp.getCode() + ",msg=" + resp.getMsg());
        }
    }

    private void updateElement(String cardId, String elementId, String content, AtomicInteger seq) throws Exception {
        ContentCardElementReq req = ContentCardElementReq.newBuilder()
                .cardId(cardId)
                .elementId(elementId)
                .contentCardElementReqBody(ContentCardElementReqBody.newBuilder()
                                .content(content)
                                .sequence(seq.incrementAndGet())
                                .uuid(UUID.randomUUID().toString())
                                .build())
                .build();
        ContentCardElementResp resp = apiClient.cardkit().v1().cardElement().content(req);
        if (!resp.success()) {
            log.warn("更新卡片元素失败, cardId={}, elementId={}, code={}, msg={}",
                    cardId, elementId, resp.getCode(), resp.getMsg());
        }
    }

    private void appendToolDelta(Map<String, StringBuilder> buffer, String toolCallId,
                                 String toolCallName, String delta) {
        buffer.computeIfAbsent(toolCallKey(toolCallId, toolCallName), k -> new StringBuilder())
                .append(delta);
    }

    private String toolCallKey(String toolCallId, String toolCallName) {
        return StringUtils.hasText(toolCallId) ? toolCallId : toolCallName;
    }

    /** 将 TodoTools / 预置清单格式转为飞书卡片勾选列表，无效内容返回空串避免覆盖。 */
    static String formatTodoChecklist(String raw) {
        if (!StringUtils.hasText(raw)) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (String line : raw.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("- [x] ")) {
                sb.append("✅ ").append(trimmed.substring(6)).append('\n');
            } else if (trimmed.startsWith("- [~] ")) {
                sb.append("⏳ ").append(trimmed.substring(6)).append('\n');
            } else if (trimmed.startsWith("- [ ] ")) {
                sb.append("⬜ ").append(trimmed.substring(6)).append('\n');
            }
        }
        if (sb.isEmpty()) {
            return "";
        }
        return "**任务进度**\n" + sb.toString().stripTrailing();
    }
}
