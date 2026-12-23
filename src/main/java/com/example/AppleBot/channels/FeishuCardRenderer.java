package com.example.AppleBot.channels;

import com.example.AppleBot.enums.*;
import com.example.AppleBot.entity.record.PendingHitlPrompt;
import com.example.AppleBot.entity.record.RenderedReply;
import com.example.AppleBot.enums.agentEnums.BotAgentEnum;
import com.example.AppleBot.intention.middle.IntentRoutingMiddleWare;
import com.example.AppleBot.service.impl.TravelOrderServiceImpl;
import com.example.AppleBot.tools.AskUserTool;
import com.example.AppleBot.tools.middleware.travelHook.PromptInjectionGuardMiddleware;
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
import io.agentscope.core.message.ToolUseBlock;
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
import java.util.concurrent.atomic.AtomicReference;

@Slf4j
public class FeishuCardRenderer {

    private static final long THROTTLE_MS = 300L;
    private static final String TODO_WRITE_TOOL = "todo_write";
    private static final String TODO_PREFIX_DONE = "- [x] ";
    private static final String TODO_PREFIX_IN_PROGRESS = "- [~] ";
    private static final String TODO_PREFIX_PENDING = "- [ ] ";
    private static final String ICON_DONE = "✅ ";
    private static final String ICON_IN_PROGRESS = "⏳ ";
    private static final String ICON_PENDING = "⬜ ";
    private static final String TASK_LIST_HEADER = "**任务进度**\n";
    private static final String NEWLINE_REGEX = "\\R";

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
        boolean rejected = false;
        Map<String, StringBuilder> draftToolResults = new LinkedHashMap<>();
        Map<String, StringBuilder> todoToolResults = new LinkedHashMap<>();
        Map<String, ChildAgentSession> childSessionsBySource = new LinkedHashMap<>();
        AtomicReference<String> pendingSubagentSource = new AtomicReference<>();
        PendingHitlPrompt pendingHitl = null;
        try {
            // 若子智能体触发人机协同暂停，等到其 AgentEndEvent（此时状态已落 AgentStateStore）后立即中止主控流。
            Flux<AgentEvent> controlledEvents = events.takeUntil(event -> {
                if ((event instanceof RequireUserConfirmEvent || event instanceof RequireExternalExecutionEvent)
                        && StringUtils.hasText(event.getSource())) {
                    pendingSubagentSource.compareAndSet(null, event.getSource());
                }
                String source = pendingSubagentSource.get();
                return StringUtils.hasText(source)
                        && event instanceof AgentEndEvent end
                        && source.equals(end.getSource());
            });
            // 将错误作为有序信号消费，保留错误之前已经生成的回复片段。
            for (var signal : controlledEvents.materialize().toIterable()) {
                if (signal.isOnError()) {
                    throw Exceptions.propagate(signal.getThrowable());
                }
                if (!signal.isOnNext()) {
                    continue;
                }
                AgentEvent event = signal.get();
                if (event instanceof AgentStartEvent start) {
                    if (StringUtils.hasText(start.getSource()) && StringUtils.hasText(start.getSessionId())) {
                        childSessionsBySource.put(
                                start.getSource(),
                                new ChildAgentSession(start.getName(), start.getSessionId()));
                    }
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
                    Object rawContent = custom.getValue() == null
                            ? null : custom.getValue().get(IntentRoutingMiddleWare.TASK_LIST_CONTENT_KEY);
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
                    var metadata = result.getResult().getMetadata();
                    rejected |= metadata != null && Boolean.TRUE.equals(metadata.get(PromptInjectionGuardMiddleware.REJECTED));
                    String finalContent = result.getResult().getTextContent();
                    if (finalContent != null && !finalContent.isEmpty() && fullText.isEmpty()) {
                        fullText.append(finalContent);
                    }
                    if (result.getResult().getGenerateReason() == GenerateReason.INTERRUPTED) {
                        interrupted = true;
                    }
                } else if (event instanceof RequireUserConfirmEvent confirm
                        && pendingHitl == null
                        && !confirm.getToolCalls().isEmpty()) {
                    pendingHitl = toPendingPrompt(
                            PendingHitlPrompt.Kind.CONFIRM,
                            confirm.getSource(),
                            confirm.getToolCalls().get(0),
                            childSessionsBySource);
                } else if (event instanceof RequireExternalExecutionEvent external
                        && pendingHitl == null
                        && !external.getToolCalls().isEmpty()) {
                    pendingHitl = toPendingPrompt(
                            PendingHitlPrompt.Kind.ASK_USER,
                            external.getSource(),
                            external.getToolCalls().get(0),
                            childSessionsBySource);
                } else if (event instanceof AgentEndEvent end) {
                    if (pendingHitl == null && StringUtils.hasText(end.getSource())) {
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
            String fallbackText = resolveFallbackText(pendingHitl);
            String finalText = fullText.isEmpty() ? fallbackText : fullText.toString();
            if (!finalText.equals(lastFlushedText)) {
                safeUpdateElement(cardId, FeishuCardElement.CONTENT.getElementId(), finalText, seq);
            }
            FeishuCardStatus finalStatus = resolveFinalCardStatus(interrupted, failed, pendingHitl);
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
        ChatTurnStatus status = rejected ? ChatTurnStatus.REJECTED : resolveTurnStatus(interrupted, failed, pendingHitl);
        String replyText = fullText.isEmpty() ? resolveFallbackText(pendingHitl) : fullText.toString();
        return new RenderedReply(replyText, status, List.copyOf(orderNos), pendingHitl);
    }

    private PendingHitlPrompt toPendingPrompt(PendingHitlPrompt.Kind kind,
                                              String source,
                                              ToolUseBlock toolCall,
                                              Map<String, ChildAgentSession> childSessionsBySource) {
        ChildAgentSession child = StringUtils.hasText(source) ? childSessionsBySource.get(source) : null;
        return new PendingHitlPrompt(
                kind,
                child != null ? child.agentId() : null,
                child != null ? child.sessionId() : null,
                toolCall);
    }

    private static FeishuCardStatus resolveFinalCardStatus(boolean interrupted,
                                                           boolean failed,
                                                           PendingHitlPrompt pendingHitl) {
        if (interrupted) {
            return FeishuCardStatus.STOPPED;
        }
        if (failed) {
            return FeishuCardStatus.FAILED;
        }
        if (pendingHitl != null) {
            return pendingHitl.kind() == PendingHitlPrompt.Kind.CONFIRM
                    ? FeishuCardStatus.WAITING_CONFIRM
                    : FeishuCardStatus.WAITING_INPUT;
        }
        return FeishuCardStatus.COMPLETED;
    }

    private static ChatTurnStatus resolveTurnStatus(boolean interrupted,
                                                    boolean failed,
                                                    PendingHitlPrompt pendingHitl) {
        if (interrupted) {
            return ChatTurnStatus.INTERRUPTED;
        }
        if (failed) {
            return ChatTurnStatus.FAILED;
        }
        return pendingHitl != null ? ChatTurnStatus.SUSPENDED : ChatTurnStatus.COMPLETED;
    }

    private static String resolveFallbackText(PendingHitlPrompt pendingHitl) {
        if (pendingHitl == null) {
            return FeishuReplyText.EMPTY_REPLY.getText();
        }
        if (pendingHitl.kind() == PendingHitlPrompt.Kind.CONFIRM) {
            return FeishuReplyText.HITL_WAITING_CONFIRM_FALLBACK.getText();
        }
        Object rawQuestion = pendingHitl.toolCall() != null && pendingHitl.toolCall().getInput() != null
                ? pendingHitl.toolCall().getInput().get(AskUserTool.PARAM_QUESTION)
                : null;
        if (rawQuestion != null && StringUtils.hasText(String.valueOf(rawQuestion))) {
            return FeishuReplyText.HITL_WAITING_INPUT_PREFIX.format(String.valueOf(rawQuestion).trim());
        }
        return FeishuReplyText.HITL_WAITING_INPUT_FALLBACK.getText();
    }

    private record ChildAgentSession(String agentId, String sessionId) {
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
                    Map.of(FeishuCardSchema.KEY_CONFIG, Map.of(FeishuCardSchema.KEY_STREAMING_MODE, false)));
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
                FeishuCardSchema.KEY_SCHEMA, FeishuCardSchema.SCHEMA_VERSION,
                FeishuCardSchema.KEY_CONFIG, Map.of(
                        FeishuCardSchema.KEY_STREAMING_MODE, true,
                        FeishuCardSchema.KEY_SUMMARY, Map.of(FeishuCardSchema.KEY_CONTENT, FeishuCardStatus.THINKING.getText())),
                FeishuCardSchema.KEY_BODY, Map.of(
                        FeishuCardSchema.KEY_ELEMENTS, List.of(
                                Map.of(
                                        FeishuCardSchema.KEY_TAG, FeishuCardSchema.TAG_MARKDOWN,
                                        FeishuCardSchema.KEY_ELEMENT_ID, FeishuCardElement.STATUS.getElementId(),
                                        FeishuCardSchema.KEY_CONTENT, FeishuCardStatus.THINKING.getText()),
                                Map.of(
                                        FeishuCardSchema.KEY_TAG, FeishuCardSchema.TAG_MARKDOWN,
                                        FeishuCardSchema.KEY_ELEMENT_ID, FeishuCardElement.TASK_LIST.getElementId(),
                                        FeishuCardSchema.KEY_CONTENT, ""),
                                Map.of(
                                        FeishuCardSchema.KEY_TAG, FeishuCardSchema.TAG_MARKDOWN,
                                        FeishuCardSchema.KEY_ELEMENT_ID, FeishuCardElement.CONTENT.getElementId(),
                                        FeishuCardSchema.KEY_CONTENT, ""),
                                Map.of(
                                        FeishuCardSchema.KEY_TAG, FeishuCardSchema.TAG_BUTTON,
                                        FeishuCardSchema.KEY_ELEMENT_ID, FeishuCardElement.STOP_BUTTON.getElementId(),
                                        FeishuCardSchema.KEY_TEXT, FeishuCardSchema.plainText(FeishuCardAction.STOP.getButtonText()),
                                        FeishuCardSchema.KEY_TYPE, FeishuCardSchema.BUTTON_TYPE_DANGER,
                                        FeishuCardSchema.KEY_SIZE, FeishuCardSchema.SIZE_SMALL,
                                        FeishuCardSchema.KEY_BEHAVIORS, FeishuCardSchema.callbackBehaviors(Map.of(
                                                FeishuCardAction.ACTION_KEY, FeishuCardAction.STOP.getCode(),
                                                FeishuCardAction.TURN_ID_KEY, turnId))))));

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
                Map.of(
                        FeishuCardSchema.KEY_TYPE, FeishuCardSchema.CONTENT_TYPE_CARD,
                        FeishuCardSchema.KEY_DATA, Map.of(FeishuCardSchema.KEY_CARD_ID, cardId)));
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
        for (String line : raw.split(NEWLINE_REGEX)) {
            String trimmed = line.trim();
            if (trimmed.startsWith(TODO_PREFIX_DONE)) {
                sb.append(ICON_DONE).append(trimmed.substring(TODO_PREFIX_DONE.length())).append('\n');
            } else if (trimmed.startsWith(TODO_PREFIX_IN_PROGRESS)) {
                sb.append(ICON_IN_PROGRESS).append(trimmed.substring(TODO_PREFIX_IN_PROGRESS.length())).append('\n');
            } else if (trimmed.startsWith(TODO_PREFIX_PENDING)) {
                sb.append(ICON_PENDING).append(trimmed.substring(TODO_PREFIX_PENDING.length())).append('\n');
            }
        }
        if (sb.isEmpty()) {
            return "";
        }
        return TASK_LIST_HEADER + sb.toString().stripTrailing();
    }
}
