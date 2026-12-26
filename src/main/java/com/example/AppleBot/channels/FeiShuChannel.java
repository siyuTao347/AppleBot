package com.example.AppleBot.channels;

import com.example.AppleBot.evaluation.TraceMiddleware;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.example.AppleBot.config.AppleBotProperties;
import com.example.AppleBot.entity.pojo.UserAccount;
import com.example.AppleBot.entity.pojo.ChatSession;
import com.example.AppleBot.entity.pojo.ChatTurn;
import com.example.AppleBot.entity.pojo.UserGoldenProfile;
import com.example.AppleBot.entity.pojo.UserMemoryNote;
import com.example.AppleBot.mapper.UserGoldenProfileMapper;
import com.example.AppleBot.mapper.UserMemoryNoteMapper;
import com.example.AppleBot.memory.DreamingScheduler;
import com.example.AppleBot.memory.EpisodicMemoryScheduler;
import com.example.AppleBot.memory.EpisodicMemoryStore;
import com.example.AppleBot.memory.GoldenProfileCache;
import com.example.AppleBot.memory.MemorySafetyFilter;
import com.example.AppleBot.entity.record.ActiveTurn;
import com.example.AppleBot.entity.record.EpisodicMemoryRecord;
import com.example.AppleBot.conversation.SessionSummaryService;
import com.example.AppleBot.conversation.SessionWorkStateStore;
import com.example.AppleBot.entity.record.ChatTurnContext;
import com.example.AppleBot.entity.record.PendingHitlPrompt;
import com.example.AppleBot.entity.record.PendingInteraction;
import com.example.AppleBot.entity.record.RenderedReply;
import com.example.AppleBot.entity.record.FeishuContactInfo;
import com.example.AppleBot.entity.vo.TravelOrderRespVO;
import com.example.AppleBot.enums.agentEnums.BotAgentEnum;
import com.example.AppleBot.enums.AskUserUiType;
import com.example.AppleBot.enums.BotChannelEnum;
import com.example.AppleBot.enums.ChatTurnStatus;
import com.example.AppleBot.enums.FeishuCardAction;
import com.example.AppleBot.enums.FeishuChatType;
import com.example.AppleBot.enums.FeishuCommand;
import com.example.AppleBot.enums.FeishuMsgType;
import com.example.AppleBot.enums.FeishuRedisKey;
import com.example.AppleBot.enums.FeishuReplyText;
import com.example.AppleBot.enums.FeishuToastType;
import com.example.AppleBot.enums.TravelOrderStatus;
import com.example.AppleBot.service.TravelOrderService;
import com.example.AppleBot.service.ConversationService;
import com.example.AppleBot.service.UserAccountService;
import com.example.AppleBot.tools.AskUserTool;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lark.oapi.Client;
import com.lark.oapi.event.EventDispatcher;
import com.lark.oapi.event.cardcallback.P2CardActionTriggerHandler;
import com.lark.oapi.event.cardcallback.model.CallBackAction;
import com.lark.oapi.event.cardcallback.model.CallBackCard;
import com.lark.oapi.event.cardcallback.model.CallBackContext;
import com.lark.oapi.event.cardcallback.model.CallBackToast;
import com.lark.oapi.event.cardcallback.model.P2CardActionTrigger;
import com.lark.oapi.event.cardcallback.model.P2CardActionTriggerResponse;
import com.lark.oapi.service.contact.v3.model.GetUserReq;
import com.lark.oapi.service.contact.v3.model.GetUserResp;
import com.lark.oapi.service.im.ImService;
import com.lark.oapi.service.im.v1.model.EventMessage;
import com.lark.oapi.service.im.v1.model.P2MessageReceiveV1;
import com.lark.oapi.service.im.v1.model.ReplyMessageReq;
import com.lark.oapi.service.im.v1.model.ReplyMessageReqBody;
import com.lark.oapi.service.im.v1.model.ReplyMessageResp;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ConfirmResult;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.gateway.Gateway;
import io.agentscope.harness.agent.gateway.HarnessGateway;
import io.agentscope.harness.agent.gateway.SessionIdUtils;
import io.agentscope.harness.agent.gateway.channel.*;
import jakarta.annotation.Resource;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RBucket;
import org.redisson.api.RTopic;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static java.util.concurrent.Executors.*;

/**
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class FeiShuChannel implements Channel {
    /** 透传到 RuntimeContext 的当前逻辑轮次/链路 ID，供跨节点分布式工具去重使用。 */
    public static final String CTX_TURN_ID = "applebot.turn_id";

    @Autowired(required = false)
    private TraceMiddleware traceMiddleware;

    @Resource
    private RedissonClient redissonClient;
    @Resource
    private UserAccountService userAccountService;
    @Resource
    private TravelOrderService travelOrderService;
    @Resource
    private ConversationService conversationService;
    @Resource
    private AgentStateStore agentStateStore;
    @Autowired(required = false)
    private UserMemoryNoteMapper userMemoryNoteMapper;
    @Autowired(required = false)
    private UserGoldenProfileMapper userGoldenProfileMapper;
    @Autowired(required = false)
    private MemorySafetyFilter memorySafetyFilter;
    @Autowired(required = false)
    private GoldenProfileCache goldenProfileCache;
    @Autowired(required = false)
    private DreamingScheduler dreamingScheduler;
    @Autowired(required = false)
    private TransactionTemplate transactionTemplate;
    @Autowired(required = false)
    private SessionSummaryService sessionSummaryService;
    @Autowired(required = false)
    private SessionWorkStateStore sessionWorkStateStore;
    @Autowired(required = false)
    private EpisodicMemoryScheduler episodicMemoryScheduler;
    @Autowired(required = false)
    private EpisodicMemoryStore episodicMemoryStore;
    public static final String CHANNEL_ID = BotChannelEnum.FEISHU.getChannelId();
    private static final String GATEWAY_SESSION_PREFIX = "gw-";
    private static final String CARD_EVENT_SOURCE_PREFIX = "card:";
    private static final String KEY_SEPARATOR = ":";
    private static final String FEISHU_USER_ID_TYPE_OPEN_ID = "open_id";
    private static final String DEDUP_MARKER = "1";
    private static final String MULTI_SELECT_DELIMITER = "、";
    private static final String WHITESPACE_REGEX = "\\s+";
    private static final String NEWLINE = "\n";
    private static final String DOUBLE_NEWLINE = "\n\n";
    private static final int DATE_PREFIX_LENGTH = 10;
    private static final int DATE_DASH_FIRST_INDEX = 4;
    private static final int DATE_DASH_SECOND_INDEX = 7;
    private static final char DATE_SEPARATOR = '-';
    private static final long CONVERSATION_LOCK_WAIT_SECONDS = 5;
    private static final long SHUTDOWN_AWAIT_SECONDS = 30;
    private final AppleBotProperties properties;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final ChannelConfig config =
            ChannelConfig.builder(CHANNEL_ID)
                    .defaultAgentId(BotAgentEnum.MASTER.getAgentId())
                    .dmScope(DmScope.PER_PEER)
                    .build();
    private final ChannelRouter router = new ChannelRouter(BotAgentEnum.MASTER.getAgentId());
    private final ExecutorService executor =
            newVirtualThreadPerTaskExecutor();
    // 仅记录当前节点正在执行的 turnId，用于响应跨节点 STOP 广播并精准确认执行机
    private final Set<String> localRunningTurnIds = ConcurrentHashMap.newKeySet();

    private volatile Gateway gateway;
    private volatile boolean acceptingEvents = true;
    private volatile Integer interruptListenerId;
    private Client apiClient;
    private com.lark.oapi.ws.Client wsClient;
    @Override
    public String channelId() {
        return CHANNEL_ID;
    }

    @Override
    public ChannelConfig config() {
        return config;
    }

    @Override
    public void init(Gateway gateway) {
       this.gateway = gateway;
    }


    @Override
    public void start() {
        apiClient =
                Client.newBuilder(properties.getAppId(),
                        properties.getAppSecret()).build();

        EventDispatcher.Builder builder = EventDispatcher.newBuilder("", "");
        builder.onP2MessageReceiveV1(new ImService.P2MessageReceiveV1Handler() {
            @Override
            public void handle(P2MessageReceiveV1 event) {
                onMessage(event);
            }
        });
        builder.onP2CardActionTrigger(new P2CardActionTriggerHandler() {
            @Override
            public P2CardActionTriggerResponse handle(P2CardActionTrigger event) {
                return onCardAction(event);
            }
        });
        EventDispatcher dispatcher =
                builder.build();
        subscribeInterruptTopic();
        wsClient = new
                com.lark.oapi.ws.Client.Builder(
                properties.getAppId(), properties.getAppSecret())
                .eventHandler(dispatcher)
                .build();
        new Thread(wsClient::start, BotChannelEnum.FEISHU.getWsThreadName())
                .start();
        log.info("FeishuChannel 长连接已启动");
    }

    void subscribeInterruptTopic() {
        if (redissonClient == null || interruptListenerId != null) {
            return;
        }
        RTopic topic = redissonClient.getTopic(
                FeishuRedisKey.TURN_INTERRUPT_TOPIC.getPrefix(), StringCodec.INSTANCE);
        if (topic != null) {
            interruptListenerId = topic.addListener(String.class, (channel, msg) -> onInterruptSignal(msg));
        }
    }

    void onInterruptSignal(String payload) {
        if (!StringUtils.hasText(payload)) {
            return;
        }
        try {
            TurnInterruptSignal signal = objectMapper.readValue(payload, TurnInterruptSignal.class);
            if (!StringUtils.hasText(signal.turnId()) || !localRunningTurnIds.contains(signal.turnId())) {
                return;
            }
            interruptLocalAgent(new ActiveTurn(signal.agentId(), signal.userId(), signal.sessionId()));
        } catch (Exception e) {
            log.warn("解析跨节点中断信号失败: {}", e.getMessage());
        }
    }
    P2CardActionTriggerResponse onCardAction(P2CardActionTrigger event) {
        String eventId = event != null && event.getHeader() != null
                ? event.getHeader().getEventId() : null;
        if (eventId != null && isDuplicateEvent(FeishuRedisKey.DEDUP_EVENT, eventId)) {
            if (traceMiddleware != null) traceMiddleware.channel(CARD_EVENT_SOURCE_PREFIX + eventId).emit("card.duplicate");
            log.info("忽略重复卡片回调事件, eventId={}", eventId);
            return new P2CardActionTriggerResponse();
        }
        String source = eventId != null ? eventId : UUID.randomUUID().toString();
        if (traceMiddleware == null) return dispatchCard(event, source);
        var span = traceMiddleware.channel(CARD_EVENT_SOURCE_PREFIX + source);
        var action = event == null || event.getEvent() == null ? null : event.getEvent().getAction();
        var values = action == null ? null : action.getValue();
        String code = readStringValue(values, FeishuCardAction.ACTION_KEY);
        span.emit("card.start", "action", java.util.Arrays.stream(FeishuCardAction.values())
                        .filter(a -> a.matches(code)).findFirst().map(FeishuCardAction::getCode).orElse("unknown"),
                "interaction_id", readStringValue(values, FeishuCardAction.INTERACTION_ID_KEY),
                "order_no", span.text(readStringValue(values, FeishuCardAction.ORDER_NO_KEY)));
        try {
            var response = dispatchCard(event, source);
            var toast = response.getToast();
            span.emit("card.end", "status", toast == null ? "ignored" : toast.getType(),
                    "output", toast == null ? null : span.text(toast.getContent()));
            return response;
        } catch (RuntimeException error) {
            span.emit("card.end", "status", "error", "error", error.getClass().getSimpleName());
            throw error;
        }
    }

    private P2CardActionTriggerResponse dispatchCard(P2CardActionTrigger event, String eventId) {
        var data = event != null ? event.getEvent() : null;
        CallBackAction actionObj = data != null ? data.getAction() : null;
        Map<String, Object> value = actionObj != null ? actionObj.getValue() : null;
        Map<String, Object> formValue = actionObj != null ? actionObj.getFormValue() : null;
        String openId = data != null && data.getOperator() != null ? data.getOperator().getOpenId() : null;
        CallBackContext context = data != null ? data.getContext() : null;
        String chatId = context != null ? context.getOpenChatId() : null;
        String openMessageId = context != null ? context.getOpenMessageId() : null;
        String action = readStringValue(value, FeishuCardAction.ACTION_KEY);

        if (FeishuCardAction.STOP.matches(action)) {
            return handleStopAction(readStringValue(value, FeishuCardAction.TURN_ID_KEY), openId);
        }
        if (FeishuCardAction.CONFIRM_TRAVEL_ORDER.matches(action)) {
            return handleConfirmTravelOrderAction(openId, readStringValue(value, FeishuCardAction.ORDER_NO_KEY));
        }
        if (FeishuCardAction.FEEDBACK_TRAVEL_ORDER.matches(action)) {
            return handleFeedbackTravelOrderAction(
                    openId, chatId, openMessageId, readStringValue(value, FeishuCardAction.ORDER_NO_KEY), formValue,
                    eventId);
        }
        String interactionId = readStringValue(value, FeishuCardAction.INTERACTION_ID_KEY);
        if (FeishuCardAction.CONFIRM_TOOL.matches(action) || FeishuCardAction.REJECT_TOOL.matches(action)) {
            boolean confirmed = FeishuCardAction.CONFIRM_TOOL.matches(action);
            return handleConfirmToolAction(
                    openId, chatId, openMessageId, interactionId, confirmed,
                    eventId);
        }
        if (FeishuCardAction.SUBMIT_ASK_USER.matches(action)) {
            return handleSubmitAskUserAction(
                    openId, chatId, openMessageId, interactionId, value, formValue,
                    eventId);
        }
        return buildCallbackResponse(FeishuToastType.INFO, FeishuReplyText.ACTION_RECEIVED.getText(), null);
    }

    private P2CardActionTriggerResponse handleStopAction(String turnId, String openId) {
        ActiveTurn turn = loadActiveTurn(turnId);
        if (turn == null) {
            return buildCallbackResponse(FeishuToastType.INFO, FeishuReplyText.TURN_ENDED.getText(), null);
        }
        Optional<UserAccount> operator = resolveCardOperator(openId);
        if (operator.isEmpty() || !String.valueOf(operator.get().getUserId()).equals(turn.userId())) {
            return buildCallbackResponse(FeishuToastType.WARNING, FeishuReplyText.TURN_ENDED.getText(), null);
        }
        log.info("收到停止请求: turnId={}, turn={}", turnId, turn);
        if (localRunningTurnIds.contains(turnId)) {
            interruptLocalAgent(turn);
        } else {
            publishInterruptSignal(turnId, turn);
        }
        return buildCallbackResponse(FeishuToastType.INFO, FeishuReplyText.STOPPING.getText(), null);
    }

    private void interruptLocalAgent(ActiveTurn turn) {
        if (gateway instanceof HarnessGateway harnessGateway) {
            HarnessAgent agent = harnessGateway.findAgent(turn.agentId());
            if (agent != null) {
                agent.interrupt(turn.userId(), turn.sessionId());
            } else {
                log.warn("not found agent for agentId={}", turn.agentId());
            }
        }
    }

    private void publishInterruptSignal(String turnId, ActiveTurn turn) {
        if (redissonClient == null) {
            return;
        }
        try {
            RTopic topic = redissonClient.getTopic(
                    FeishuRedisKey.TURN_INTERRUPT_TOPIC.getPrefix(), StringCodec.INSTANCE);
            if (topic != null) {
                String payload = objectMapper.writeValueAsString(
                        new TurnInterruptSignal(turnId, turn.agentId(), turn.userId(), turn.sessionId()));
                topic.publish(payload);
            }
        } catch (Exception e) {
            log.warn("发送跨节点中断广播失败: turnId={}, err={}", turnId, e.getMessage());
        }
    }

    private void registerActiveTurn(String turnId, ActiveTurn turn) {
        localRunningTurnIds.add(turnId);
        if (redissonClient == null) {
            return;
        }
        try {
            RBucket<String> bucket = redissonClient.getBucket(
                    FeishuRedisKey.ACTIVE_TURN.key(turnId), StringCodec.INSTANCE);
            if (bucket != null) {
                bucket.set(objectMapper.writeValueAsString(turn), FeishuRedisKey.ACTIVE_TURN.getTtl());
            }
        } catch (Exception e) {
            log.warn("写入分布式活跃轮次失败: turnId={}, err={}", turnId, e.getMessage());
        }
    }

    private ActiveTurn loadActiveTurn(String turnId) {
        if (!StringUtils.hasText(turnId) || redissonClient == null) {
            return null;
        }
        try {
            RBucket<String> bucket = redissonClient.getBucket(
                    FeishuRedisKey.ACTIVE_TURN.key(turnId), StringCodec.INSTANCE);
            if (bucket == null) {
                return null;
            }
            String json = bucket.get();
            return StringUtils.hasText(json) ? objectMapper.readValue(json, ActiveTurn.class) : null;
        } catch (Exception e) {
            log.warn("读取分布式活跃轮次失败: turnId={}, err={}", turnId, e.getMessage());
            return null;
        }
    }

    private void clearActiveTurn(String turnId) {
        localRunningTurnIds.remove(turnId);
        if (redissonClient == null) {
            return;
        }
        try {
            RBucket<String> bucket = redissonClient.getBucket(
                    FeishuRedisKey.ACTIVE_TURN.key(turnId), StringCodec.INSTANCE);
            if (bucket != null) {
                bucket.delete();
            }
        } catch (Exception e) {
            log.warn("清理分布式活跃轮次失败: turnId={}, err={}", turnId, e.getMessage());
        }
    }

    private record TurnInterruptSignal(String turnId, String agentId, String userId, String sessionId) {}

    private P2CardActionTriggerResponse handleConfirmTravelOrderAction(String openId, String orderNo) {
        if (!StringUtils.hasText(orderNo)) {
            return buildCallbackResponse(FeishuToastType.WARNING, FeishuReplyText.TRAVEL_ORDER_NOT_FOUND.getText(), null);
        }
        Optional<UserAccount> accountOpt = resolveCardOperator(openId);
        if (accountOpt.isEmpty()) {
            return buildCallbackResponse(FeishuToastType.WARNING, FeishuReplyText.USER_UNBOUND.getText(), null);
        }
        String userId = String.valueOf(accountOpt.get().getUserId());
        try {
            TravelOrderRespVO updated = travelOrderService.submitForApproval(userId, orderNo);
            return buildCallbackResponse(
                    FeishuToastType.SUCCESS,
                    FeishuReplyText.TRAVEL_ORDER_CONFIRMED.getText(),
                    TravelOrderCardBuilder.buildSubmittedCard(updated));
        } catch (IllegalArgumentException | IllegalStateException e) {
            Map<String, Object> refreshCard = travelOrderService.findByOrderNo(userId, orderNo)
                    .filter(order -> !TravelOrderStatus.DRAFT.matches(order.getStatus()))
                    .map(order -> TravelOrderCardBuilder.buildStatusReadonlyCard(order, e.getMessage()))
                    .orElse(null);
            return buildCallbackResponse(FeishuToastType.WARNING, e.getMessage(), refreshCard);
        }
    }

    private P2CardActionTriggerResponse handleFeedbackTravelOrderAction(String openId,
                                                                        String chatId,
                                                                        String openMessageId,
                                                                        String orderNo,
                                                                        Map<String, Object> formValue,
                                                                        String eventId) {
        String feedback = readStringValue(formValue, FeishuCardAction.FEEDBACK_INPUT_NAME).trim();
        if (!StringUtils.hasText(feedback)) {
            return buildCallbackResponse(
                    FeishuToastType.WARNING, FeishuReplyText.TRAVEL_ORDER_FEEDBACK_EMPTY.getText(), null);
        }
        if (!StringUtils.hasText(orderNo)) {
            return buildCallbackResponse(FeishuToastType.WARNING, FeishuReplyText.TRAVEL_ORDER_NOT_FOUND.getText(), null);
        }
        Optional<UserAccount> accountOpt = resolveCardOperator(openId);
        if (accountOpt.isEmpty()) {
            return buildCallbackResponse(FeishuToastType.WARNING, FeishuReplyText.USER_UNBOUND.getText(), null);
        }
        String userId = String.valueOf(accountOpt.get().getUserId());
        Optional<TravelOrderRespVO> orderOpt = travelOrderService.findByOrderNo(userId, orderNo);
        if (orderOpt.isEmpty()) {
            return buildCallbackResponse(FeishuToastType.WARNING, FeishuReplyText.TRAVEL_ORDER_NOT_FOUND.getText(), null);
        }
        TravelOrderRespVO order = orderOpt.get();
        if (!TravelOrderStatus.DRAFT.matches(order.getStatus())) {
            return buildCallbackResponse(
                    FeishuToastType.WARNING,
                    FeishuReplyText.TRAVEL_ORDER_NOT_DRAFT.getText(),
                    TravelOrderCardBuilder.buildStatusReadonlyCard(order, FeishuReplyText.TRAVEL_ORDER_NOT_DRAFT.getText()));
        }

        if (acceptingEvents && StringUtils.hasText(chatId) && StringUtils.hasText(openMessageId)) {
            String feedbackPrompt = buildFeedbackPrompt(orderNo, feedback);
            executor.submit(() -> {
                try {
                    handleAsync(chatId, openId, openMessageId, feedbackPrompt, CARD_EVENT_SOURCE_PREFIX + eventId);
                } catch (Exception e) {
                    log.error("异步处理差旅单修改反馈失败, orderNo={}, chatId={}", orderNo, chatId, e);
                }
            });
        } else {
            log.warn("差旅单修改反馈缺少会话上下文，无法自动续跑, orderNo={}, chatId={}, messageId={}",
                    orderNo, chatId, openMessageId);
        }
        return buildCallbackResponse(
                FeishuToastType.INFO,
                FeishuReplyText.TRAVEL_ORDER_FEEDBACK_RECEIVED.getText(),
                TravelOrderCardBuilder.buildFeedbackSubmittedCard(order, feedback));
    }

    private Optional<UserAccount> resolveCardOperator(String openId) {
        if (!StringUtils.hasText(openId)) {
            return Optional.empty();
        }
        return userAccountService.resolveOrBindFeishuUser(openId, () -> fetchFeishuContact(openId));
    }

    private P2CardActionTriggerResponse buildCallbackResponse(FeishuToastType toastType,
                                                              String toastContent,
                                                              Map<String, Object> updatedCard) {
        CallBackToast toast = new CallBackToast();
        toast.setType(toastType.getValue());
        toast.setContent(toastContent);
        P2CardActionTriggerResponse resp = new P2CardActionTriggerResponse();
        resp.setToast(toast);
        if (updatedCard != null) {
            CallBackCard card = new CallBackCard();
            card.setType(FeishuCardSchema.CALLBACK_CARD_TYPE_RAW);
            card.setData(updatedCard);
            resp.setCard(card);
        }
        return resp;
    }

    private String readStringValue(Map<String, Object> map, String key) {
        if (map == null || !map.containsKey(key) || map.get(key) == null) {
            return "";
        }
        return String.valueOf(map.get(key));
    }

    private String buildFeedbackPrompt(String orderNo, String feedback) {
        return FeishuReplyText.TRAVEL_ORDER_FEEDBACK_PROMPT.format(orderNo, feedback);
    }
    @Override
    public void stop() {
        acceptingEvents = false;
        if (wsClient != null) {
            wsClient.close();
        }
        if (redissonClient != null && interruptListenerId != null) {
            try {
                RTopic topic = redissonClient.getTopic(
                        FeishuRedisKey.TURN_INTERRUPT_TOPIC.getPrefix(), StringCodec.INSTANCE);
                if (topic != null) {
                    topic.removeListener(interruptListenerId);
                }
            } catch (Exception e) {
                log.warn("注销跨节点中断监听器异常: {}", e.getMessage());
            }
        }
        executor.shutdown();
        try {
            if (!executor.awaitTermination(SHUTDOWN_AWAIT_SECONDS, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            executor.shutdownNow();
        }
    }

    @Override
    public Mono<Msg> dispatch(InboundMessage message) {
        RouteResult route = router.resolveRoute(config, message);
        return gateway.run(
          route.context(),
          message.messages(),
                route.outboundAddress(),
                message.runtimeContext(),
                message);
    }

    @Override
    public Flux<AgentEvent> dispatchStream(InboundMessage message) {
        RouteResult route = router.resolveRoute(config, message);
        return gateway.runStream(
          route.context(),
          message.messages(),
          route.outboundAddress(),
          message.runtimeContext(),
          message);
    }

    private void onMessage(P2MessageReceiveV1 event) {
        if (!acceptingEvents) {
            return;
        }
        EventMessage message =
                event.getEvent().getMessage();
        // P1 仅支持单聊文本消息
        if (!FeishuChatType.P2P.matches(message.getChatType())
                || !FeishuMsgType.TEXT.matches(message.getMessageType())) {
            return;
        }
        String text = extractText(message.getContent());
        if (text.isBlank()) {
            return;
        }

        String chatId = message.getChatId();
        String messageId =
                message.getMessageId();
        String openId =
                event.getEvent().getSender() != null &&
                        event.getEvent().getSender().getSenderId() != null ?
                event.getEvent().getSender().getSenderId().getOpenId()
                    : chatId;
        if (isDuplicateEvent(FeishuRedisKey.DEDUP_MESSAGE, messageId)) {
            log.debug("忽略重复消息事件, messageId={}", messageId);
            return;
        }
        executor.submit(() -> {
            try {
                handleAsync(chatId,
                        openId, messageId, text);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
    }
    private void handleAsync(String chatId, String openId, String messageId, String text) throws Exception {
        handleAsync(chatId, openId, messageId, text, messageId);
    }

    private void handleAsync(String chatId, String openId, String messageId, String text,
                             String sourceMessageId) throws Exception {
        Optional<UserAccount> account = userAccountService.resolveOrBindFeishuUser(
                openId, () -> fetchFeishuContact(openId));
        if (account.isEmpty()) {
            replyTextMessage(messageId, FeishuReplyText.USER_UNBOUND.getText());
            return;
        }
        Long userId = account.get().getUserId();
        RLock lock = redissonClient.getLock(FeishuRedisKey.CONVERSATION_LOCK.key(compositeKey(userId, chatId)));
        boolean locked = false;
        try {
            // 覆盖加载历史、生成和保存整个轮次，避免下一条消息读到尚未落库的回复。
            locked = lock.tryLock(CONVERSATION_LOCK_WAIT_SECONDS, TimeUnit.SECONDS);
            if (!locked) {
                replyTextMessage(messageId, FeishuReplyText.CONVERSATION_BUSY.getText());
                return;
            }
            if (handleSessionCommand(userId, chatId, messageId, text.trim())) {
                return;
            }
            PendingInteraction pending = loadPendingInteraction(String.valueOf(userId), chatId);
            if (pending != null && pending.kind() == PendingHitlPrompt.Kind.ASK_USER) {
                PendingInteraction claimed = consumePendingInteraction(
                        String.valueOf(userId), chatId, pending.interactionId(), PendingHitlPrompt.Kind.ASK_USER);
                if (claimed != null) {
                    Optional<ChatTurn> resumeTurn = conversationService.beginTurn(
                            userId, claimed.sessionId(), sourceMessageId, text);
                    if (resumeTurn.isEmpty()) {
                        return;
                    }
                    Msg resumeMsg = Msg.builder()
                            .role(MsgRole.TOOL)
                            .content(new ToolResultBlock(
                                    claimed.toolCall().getId(),
                                    claimed.toolCall().getName(),
                                    List.of(TextBlock.builder().text(text).build())))
                            .build();
                    runDirectResumeTurn(claimed, resumeTurn.get(), messageId, resumeMsg);
                    return;
                }
            }
            if (pending != null && pending.kind() == PendingHitlPrompt.Kind.CONFIRM) {
                PendingInteraction abandoned = consumePendingInteraction(
                        String.valueOf(userId), chatId, pending.interactionId(), PendingHitlPrompt.Kind.CONFIRM);
                if (abandoned != null && agentStateStore != null && StringUtils.hasText(abandoned.targetSessionId())) {
                    agentStateStore.delete(abandoned.userId(), abandoned.targetSessionId());
                }
            }
            ChatSession session = conversationService.currentOrCreate(userId, CHANNEL_ID, chatId);
            Optional<ChatTurn> newTurn = conversationService.beginTurn(
                    userId, session.getSessionId(), sourceMessageId, text);
            if (newTurn.isEmpty()) {
                return; // 数据库幂等约束覆盖 Redis 去重过期及重启后的重复投递。
            }
            processTurn(session, newTurn.get(), messageId);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Exception error) {
            log.error("处理飞书消息异常，messageId={}", messageId, error);
            replyTextMessage(messageId, FeishuReplyText.PROCESS_ERROR.getText());
        } finally {
            if (locked && lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    private boolean handleSessionCommand(Long userId, String chatId, String messageId, String text) throws Exception {
        if (FeishuCommand.NEW_SESSION.matches(text)) {
            ChatSession session = conversationService.createSession(userId, CHANNEL_ID, chatId);
            deletePendingInteraction(String.valueOf(userId), chatId);
            replyCommand(messageId, text, FeishuCommand.NEW_SESSION.getReplyText()
                    + FeishuReplyText.SESSION_ID_LINE.format(session.getSessionId()));
            return true;
        }
        if (FeishuCommand.LIST_SESSIONS.matches(text)) {
            List<ChatSession> sessions = conversationService.listSessions(userId, CHANNEL_ID, chatId);
            String reply = sessions.isEmpty() ? FeishuReplyText.NO_SESSIONS.getText()
                    : sessions.stream().map(session ->
                            (Boolean.TRUE.equals(session.getIsCurrent()) ? FeishuReplyText.SESSION_CURRENT_TAG.getText() : "")
                                    + session.getTitle() + NEWLINE + session.getSessionId())
                    .collect(Collectors.joining(DOUBLE_NEWLINE)) + DOUBLE_NEWLINE + FeishuCommand.LIST_SESSIONS.getReplyText();
            replyCommand(messageId, text, reply);
            return true;
        }
        if (FeishuCommand.SHOW_PREFS.matches(text)) {
            replyCommand(messageId, text, buildUserPrefsReply(userId));
            return true;
        }
        String[] parts = text.split(WHITESPACE_REGEX, 2);
        if (FeishuCommand.SET_PREF.matches(parts[0])) {
            if (parts.length < 2 || parts[1].isBlank()) {
                replyCommand(messageId, text, FeishuCommand.SET_PREF.getReplyText());
            } else {
                replyCommand(messageId, text, handleExplicitSetPref(userId, parts[1].trim()));
            }
            return true;
        }
        if (FeishuCommand.FORGET_PREFS.matches(parts[0])) {
            if (parts.length >= 2 && !parts[1].isBlank()) {
                replyCommand(messageId, text, handleForgetEpisodicByKeyword(userId, parts[1].trim()));
            } else {
                replyCommand(messageId, text, handleForgetPrefs(userId));
            }
            return true;
        }
        if (FeishuCommand.RESUME_SESSION.matches(parts[0])) {
            if (parts.length < 2 || parts[1].isBlank()) {
                replyCommand(messageId, text, FeishuCommand.RESUME_SESSION.getReplyText());
            } else {
                try {
                    ChatSession session = conversationService.resumeSession(userId, CHANNEL_ID, chatId, parts[1].trim());
                    deletePendingInteraction(String.valueOf(userId), chatId);
                    replyCommand(messageId, text, FeishuReplyText.SESSION_SWITCHED.format(
                            session.getTitle(), session.getSessionId()));
                } catch (IllegalArgumentException invalidSession) {
                    replyCommand(messageId, text, invalidSession.getMessage());
                }
            }
            return true;
        }
        return false;
    }

    private void replyCommand(String messageId, String command, String reply) throws Exception {
        replyTextMessage(messageId, reply);
        if (traceMiddleware != null) {
            var span = traceMiddleware.channel(messageId);
            span.emit("command.reply", "command", command.split(WHITESPACE_REGEX, 2)[0],
                    "input", span.text(command), "output", span.text(reply));
        }
    }

    private String buildUserPrefsReply(Long userId) {
        UserGoldenProfile profile = userGoldenProfileMapper != null
                ? userGoldenProfileMapper.selectById(userId)
                : null;
        List<String> pending = userMemoryNoteMapper != null
                ? userMemoryNoteMapper.selectRecentPendingContents(userId, 5)
                : List.of();
        List<EpisodicMemoryRecord> episodics = List.of();
        if (episodicMemoryStore != null) {
            try {
                episodics = episodicMemoryStore.listRecentActive(userId, 5);
            } catch (Exception e) {
                log.warn("读取情景记忆展示失败 userId={}: {}", userId, e.getMessage());
            }
        }
        boolean hasSummary = profile != null && StringUtils.hasText(profile.getSummaryText());
        if (!hasSummary && pending.isEmpty() && episodics.isEmpty()) {
            return FeishuCommand.SHOW_PREFS.getReplyText();
        }
        StringBuilder reply = new StringBuilder();
        if (hasSummary) {
            reply.append("【已生效的长期差旅偏好】\n").append(profile.getSummaryText());
        }
        if (!pending.isEmpty()) {
            if (!reply.isEmpty()) {
                reply.append(DOUBLE_NEWLINE);
            }
            reply.append("【整理中的最新偏好（").append(pending.size()).append(" 条）】\n- ")
                    .append(String.join("\n- ", pending));
        }
        if (!episodics.isEmpty()) {
            if (!reply.isEmpty()) {
                reply.append(DOUBLE_NEWLINE);
            }
            reply.append("【历史差旅情景经验（最近 ").append(episodics.size()).append(" 条）】");
            for (EpisodicMemoryRecord r : episodics) {
                reply.append("\n- [").append(r.memoryType()).append(']');
                if (StringUtils.hasText(r.city())) {
                    reply.append('[').append(r.city()).append(']');
                }
                reply.append(' ').append(r.content());
            }
        }
        reply.append("\n\n可使用 `/pref 偏好内容` 覆盖更新，`/forget 城市或关键词` 精准遗忘某条情景经验，或 `/forget` 一键清空。");
        return reply.toString();
    }

    private String handleExplicitSetPref(Long userId, String rawPref) {
        if (memorySafetyFilter == null || userMemoryNoteMapper == null || dreamingScheduler == null) {
            return FeishuReplyText.PROCESS_ERROR.getText();
        }
        MemorySafetyFilter.FilterResult filtered = memorySafetyFilter.sanitizeAndCheck(rawPref);
        if (!filtered.accepted()) {
            return "未记录该偏好：" + filtered.rejectReason();
        }
        // 先自动提交落库，再异步提交整理，保证不占用会话锁等待窗口且先库后队列
        UserMemoryNote note = UserMemoryNote.builder()
                .userId(userId)
                .content(filtered.cleanText())
                .source("USER_EXPLICIT")
                .status("PENDING")
                .processed(0)
                .build();
        userMemoryNoteMapper.insert(note);
        if (goldenProfileCache != null) {
            goldenProfileCache.evict(userId);
        }
        dreamingScheduler.submitExplicitAsyncDream(userId);
        return "已记下您的显式差旅偏好（高优先级），后台正在整理更新画像：\n" + filtered.cleanText();
    }

    private String handleForgetPrefs(Long userId) {
        if (userMemoryNoteMapper == null || userGoldenProfileMapper == null) {
            return FeishuReplyText.PROCESS_ERROR.getText();
        }
        Runnable forgetAction = () -> {
            Runnable dbDelete = () -> {
                userMemoryNoteMapper.delete(Wrappers.<UserMemoryNote>lambdaQuery()
                        .eq(UserMemoryNote::getUserId, userId));
                userGoldenProfileMapper.deleteById(userId);
            };
            if (transactionTemplate != null) {
                transactionTemplate.executeWithoutResult(status -> dbDelete.run());
            } else {
                dbDelete.run();
            }
            if (goldenProfileCache != null) {
                goldenProfileCache.evict(userId);
            }
            if (dreamingScheduler != null) {
                dreamingScheduler.cancelPendingDream(userId);
            }
            if (episodicMemoryStore != null) {
                episodicMemoryStore.softDeleteAll(userId);
            }
        };
        try {
            if (dreamingScheduler != null) {
                dreamingScheduler.runWithUserLockOrThrow(userId, forgetAction);
            } else {
                forgetAction.run();
            }
            return FeishuCommand.FORGET_PREFS.getReplyText();
        } catch (IllegalStateException busy) {
            return "记忆整理进行中，请几秒后再发送 /forget 重试。";
        }
    }

    private String handleForgetEpisodicByKeyword(Long userId, String keyword) {
        if (episodicMemoryStore == null) {
            return FeishuReplyText.PROCESS_ERROR.getText();
        }
        try {
            int deleted = episodicMemoryStore.softDeleteByKeyword(userId, keyword);
            return deleted > 0
                    ? "已遗忘与「" + keyword + "」相关的 " + deleted + " 条差旅情景经验（不影响其他通用偏好）。"
                    : "未找到与「" + keyword + "」相关的生效情景经验。";
        } catch (Exception e) {
            log.warn("按关键词遗忘情景记忆失败 userId={}, keyword={}: {}", userId, keyword, e.getMessage());
            return FeishuReplyText.PROCESS_ERROR.getText();
        }
    }

    private void processTurn(ChatSession session, ChatTurn turn, String replyToMessageId) throws Exception {
        Long userId = session.getUserId();
        Msg userMsg = Msg.builder().role(MsgRole.USER).name(String.valueOf(userId))
                .textContent(turn.getQuestion()).build();
        RuntimeContext runtime = RuntimeContext.builder()
                .put(ChatTurnContext.class, new ChatTurnContext(userId, session.getSessionId()))
                .put(CTX_TURN_ID, turn.getTurnId()).build();
        InboundMessage inbound = InboundMessage.builder(
                        CHANNEL_ID, Peer.direct(compositeKey(userId, session.getSessionId())), List.of(userMsg))
                .senderId(String.valueOf(userId)).runtimeContext(runtime).build();
        RouteResult route = router.resolveRoute(config, inbound);
        String runtimeSessionId = GATEWAY_SESSION_PREFIX
                + SessionIdUtils.deterministicHash(route.context().canonicalKey());
        var trace = traceMiddleware == null ? null : traceMiddleware.begin(turn, null, route.agentId());
        if (trace != null) runtime.put(TraceMiddleware.Span.class, trace);
        executeTurnStream(trace,
                userId, session.getSessionId(), session.getChatId(), turn,
                replyToMessageId, route.agentId(), runtimeSessionId, Flux.defer(() -> dispatchStream(inbound)));
    }

    private void executeTurnStream(TraceMiddleware.Span trace, Long userId,
                                   String sessionId,
                                   String chatId,
                                   ChatTurn turn,
                                   String replyToMessageId,
                                   String defaultAgentId,
                                   String defaultRuntimeSessionId,
                                   Flux<AgentEvent> events) throws Exception {
        String turnId = turn.getTurnId();
        try {
            registerActiveTurn(turnId, new ActiveTurn(defaultAgentId, String.valueOf(userId), defaultRuntimeSessionId));
            RenderedReply reply = new FeishuCardRenderer(apiClient, objectMapper)
                    .renderStream(replyToMessageId, turnId, events);
            String dirtyWorkStateJson = sessionWorkStateStore != null
                    ? sessionWorkStateStore.peekDirtySnapshotJson(sessionId).orElse(null)
                    : null;
            if (dirtyWorkStateJson != null) {
                conversationService.finishTurn(
                        userId, sessionId, turnId, reply.text(), reply.status(), dirtyWorkStateJson);
                sessionWorkStateStore.clearDirtyFlag(sessionId);
            } else {
                conversationService.finishTurn(userId, sessionId, turnId, reply.text(), reply.status());
            }
            if (reply.status() == ChatTurnStatus.COMPLETED) {
                if (sessionSummaryService != null) {
                    sessionSummaryService.tryTriggerAsyncSummary(userId, sessionId);
                }
                if (episodicMemoryScheduler != null) {
                    episodicMemoryScheduler.scheduleDebouncedExtract(userId, sessionId);
                }
            }
            if (!BotAgentEnum.MASTER.getAgentId().equals(defaultAgentId)
                    && reply.status() == ChatTurnStatus.COMPLETED) {
                syncSubagentResumeToMasterState(userId, sessionId, turn.getQuestion(), reply.text());
            }
            sendTravelOrderConfirmCards(replyToMessageId, String.valueOf(userId), reply.draftOrderNos());
            sendPendingHitlCard(trace, replyToMessageId, String.valueOf(userId), sessionId, chatId,
                    defaultAgentId, defaultRuntimeSessionId, reply.pendingHitl());
            if (trace != null) trace.emit("turn.end", "status", reply.status(), "output", trace.text(reply.text()));
        } catch (Exception error) {
            if (trace != null) trace.emit("turn.end", "status", "FAILED", "error", error.getClass().getSimpleName());
            try {
                conversationService.finishTurn(userId, sessionId, turnId,
                        FeishuReplyText.PROCESS_ERROR.getText(), ChatTurnStatus.FAILED);
            } catch (Exception saveError) {
                error.addSuppressed(saveError);
            }
            throw error;
        } finally {
            clearActiveTurn(turnId);
        }
    }

    private void sendPendingHitlCard(TraceMiddleware.Span trace, String replyToMessageId,
                                     String userId,
                                     String sessionId,
                                     String chatId,
                                     String defaultAgentId,
                                     String defaultRuntimeSessionId,
                                     PendingHitlPrompt pendingHitl) {
        if (pendingHitl == null || pendingHitl.toolCall() == null) {
            return;
        }
        String targetAgentId = StringUtils.hasText(pendingHitl.targetAgentId())
                ? pendingHitl.targetAgentId() : defaultAgentId;
        String targetSessionId = StringUtils.hasText(pendingHitl.targetSessionId())
                ? pendingHitl.targetSessionId() : defaultRuntimeSessionId;
        String uiType = readStringValue(pendingHitl.toolCall().getInput(), AskUserTool.PARAM_UI_TYPE);
        PendingInteraction interaction = new PendingInteraction(
                UUID.randomUUID().toString(),
                pendingHitl.kind(),
                userId,
                sessionId,
                chatId,
                targetAgentId,
                targetSessionId,
                uiType,
                pendingHitl.toolCall(), trace == null ? null : trace.traceId());
        savePendingInteraction(interaction);
        try {
            Map<String, Object> card = pendingHitl.kind() == PendingHitlPrompt.Kind.CONFIRM
                    ? HitlCardBuilder.buildPermissionConfirmCard(interaction)
                    : HitlCardBuilder.buildAskUserCard(interaction);
            replyInteractiveCard(replyToMessageId, card);
            if (trace != null) trace.emit("hitl.suspend", "interaction_id", interaction.interactionId(),
                    "target", targetAgentId, "kind", interaction.kind(), "tool", interaction.toolCall().getName(),
                    "call_id", interaction.toolCall().getId(), "args", trace.arguments(interaction.toolCall()));
        } catch (Exception e) {
            if (trace != null) trace.emit("hitl.send_failed", "interaction_id", interaction.interactionId());
            // 卡片发送失败时清理挂起状态，避免界面无卡片但 Redis 残留挂起导致下一句消息误入续跑。
            deletePendingInteraction(userId, chatId);
            log.error("发送人机协同卡片失败, interactionId={}, kind={}",
                    interaction.interactionId(), interaction.kind(), e);
        }
    }

    private P2CardActionTriggerResponse handleConfirmToolAction(String openId,
                                                                String chatId,
                                                                String openMessageId,
                                                                String interactionId,
                                                                boolean confirmed,
                                                                String eventId) {
        Optional<UserAccount> accountOpt = resolveCardOperator(openId);
        if (accountOpt.isEmpty()) {
            return buildCallbackResponse(FeishuToastType.WARNING, FeishuReplyText.USER_UNBOUND.getText(), null);
        }
        String userId = String.valueOf(accountOpt.get().getUserId());
        if (!StringUtils.hasText(chatId) || !StringUtils.hasText(interactionId)) {
            return expiredHitlResponse();
        }
        PendingInteraction claimed = consumePendingInteraction(
                userId, chatId, interactionId, PendingHitlPrompt.Kind.CONFIRM);
        if (claimed == null) {
            return expiredHitlResponse();
        }
        String toolName = claimed.toolCall().getName();
        if (acceptingEvents && StringUtils.hasText(openMessageId)) {
            Msg resumeMsg = Msg.builder()
                    .role(MsgRole.USER)
                    .metadata(Map.of(Msg.METADATA_CONFIRM_RESULTS,
                            List.of(new ConfirmResult(confirmed, claimed.toolCall()))))
                    .build();
            String questionSummary = (confirmed
                    ? FeishuReplyText.HITL_TURN_QUESTION_CONFIRM
                    : FeishuReplyText.HITL_TURN_QUESTION_REJECT).format(toolName);
            executor.submit(() -> resumeInteractionAsync(
                    claimed, openMessageId, resumeMsg, questionSummary, CARD_EVENT_SOURCE_PREFIX + eventId));
        }
        return confirmed
                ? buildCallbackResponse(
                        FeishuToastType.INFO,
                        FeishuReplyText.HITL_CONFIRM_SUBMITTED.getText(),
                        HitlCardBuilder.buildReadonlyStatusCard(
                                FeishuReplyText.HITL_CARD_TITLE_CONFIRMED.getText(),
                                FeishuReplyText.HITL_CARD_BODY_CONFIRMED.format(toolName),
                                HitlCardBuilder.TEMPLATE_GREEN))
                : buildCallbackResponse(
                        FeishuToastType.INFO,
                        FeishuReplyText.HITL_REJECT_SUBMITTED.getText(),
                        HitlCardBuilder.buildReadonlyStatusCard(
                                FeishuReplyText.HITL_CARD_TITLE_REJECTED.getText(),
                                FeishuReplyText.HITL_CARD_BODY_REJECTED.format(toolName),
                                HitlCardBuilder.TEMPLATE_GREY));
    }

    private P2CardActionTriggerResponse handleSubmitAskUserAction(String openId,
                                                                  String chatId,
                                                                  String openMessageId,
                                                                  String interactionId,
                                                                  Map<String, Object> value,
                                                                  Map<String, Object> formValue,
                                                                  String eventId) {
        Optional<UserAccount> accountOpt = resolveCardOperator(openId);
        if (accountOpt.isEmpty()) {
            return buildCallbackResponse(FeishuToastType.WARNING, FeishuReplyText.USER_UNBOUND.getText(), null);
        }
        String userId = String.valueOf(accountOpt.get().getUserId());
        if (!StringUtils.hasText(chatId) || !StringUtils.hasText(interactionId)) {
            return expiredHitlResponse();
        }
        PendingInteraction pending = loadPendingInteraction(userId, chatId);
        if (pending == null
                || !interactionId.equals(pending.interactionId())
                || pending.kind() != PendingHitlPrompt.Kind.ASK_USER) {
            return expiredHitlResponse();
        }
        String answer = extractAskUserAnswer(pending, value, formValue);
        if (!StringUtils.hasText(answer)) {
            return buildCallbackResponse(FeishuToastType.WARNING, FeishuReplyText.HITL_FORM_EMPTY.getText(), null);
        }
        if (AskUserUiType.NUMBER.matches(pending.uiType()) && !isValidNumber(answer)) {
            return buildCallbackResponse(FeishuToastType.WARNING, FeishuReplyText.HITL_NUMBER_INVALID.getText(), null);
        }
        PendingInteraction claimed = consumePendingInteraction(
                userId, chatId, interactionId, PendingHitlPrompt.Kind.ASK_USER);
        if (claimed == null) {
            return expiredHitlResponse();
        }
        if (acceptingEvents && StringUtils.hasText(openMessageId)) {
            Msg resumeMsg = Msg.builder()
                    .role(MsgRole.TOOL)
                    .content(new ToolResultBlock(
                            claimed.toolCall().getId(),
                            claimed.toolCall().getName(),
                            List.of(TextBlock.builder().text(answer).build())))
                    .build();
            executor.submit(() -> resumeInteractionAsync(
                    claimed,
                    openMessageId,
                    resumeMsg,
                    FeishuReplyText.HITL_TURN_QUESTION_ANSWER.format(answer),
                    CARD_EVENT_SOURCE_PREFIX + eventId));
        }
        return buildCallbackResponse(
                FeishuToastType.INFO,
                FeishuReplyText.HITL_ANSWER_SUBMITTED.getText(),
                HitlCardBuilder.buildReadonlyStatusCard(
                        FeishuReplyText.HITL_CARD_TITLE_ANSWERED.getText(),
                        FeishuReplyText.HITL_CARD_BODY_ANSWERED.format(answer),
                        HitlCardBuilder.TEMPLATE_GREEN));
    }

    private void resumeInteractionAsync(PendingInteraction pending,
                                        String replyToMessageId,
                                        Msg resumeMsg,
                                        String questionSummary,
                                        String sourceMessageId) {
        Long userId = Long.valueOf(pending.userId());
        RLock lock = redissonClient.getLock(FeishuRedisKey.CONVERSATION_LOCK.key(compositeKey(userId, pending.chatId())));
        boolean locked = false;
        try {
            locked = lock.tryLock(CONVERSATION_LOCK_WAIT_SECONDS, TimeUnit.SECONDS);
            if (!locked) {
                replyTextMessage(replyToMessageId, FeishuReplyText.CONVERSATION_BUSY.getText());
                return;
            }
            Optional<ChatTurn> turnOpt = conversationService.beginTurn(
                    userId, pending.sessionId(), sourceMessageId, questionSummary);
            if (turnOpt.isEmpty()) {
                return;
            }
            runDirectResumeTurn(pending, turnOpt.get(), replyToMessageId, resumeMsg);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Exception error) {
            log.error("人机协同直连续跑失败, interactionId={}, agentId={}",
                    pending.interactionId(), pending.targetAgentId(), error);
            try {
                replyTextMessage(replyToMessageId, FeishuReplyText.PROCESS_ERROR.getText());
            } catch (Exception ignore) {
            }
        } finally {
            if (locked && lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    private void runDirectResumeTurn(PendingInteraction pending,
                                     ChatTurn turn,
                                     String replyToMessageId,
                                     Msg resumeMsg) throws Exception {
        HarnessAgent targetAgent = gateway instanceof HarnessGateway hg
                ? hg.findAgent(pending.targetAgentId())
                : null;
        var trace = traceMiddleware == null ? null : traceMiddleware.begin(turn, pending.traceId(), pending.targetAgentId());
        if (trace != null) {
            Object decisions = resumeMsg.getMetadata() == null ? null : resumeMsg.getMetadata().get(Msg.METADATA_CONFIRM_RESULTS);
            Boolean confirmed = decisions instanceof List<?> list && !list.isEmpty()
                    && list.getFirst() instanceof ConfirmResult result ? result.isConfirmed() : null;
            trace.emit("hitl.resume", "interaction_id", pending.interactionId(), "kind", pending.kind(),
                    "tool", pending.toolCall().getName(), "call_id", pending.toolCall().getId(), "confirmed", confirmed);
        }
        String logicalTurnId = StringUtils.hasText(pending.traceId()) ? pending.traceId() : turn.getTurnId();
        Flux<AgentEvent> stream;
        if (targetAgent != null) {
            RuntimeContext runtimeCtx = RuntimeContext.builder()
                    .userId(pending.userId())
                    .sessionId(pending.targetSessionId())
                    .put(TraceMiddleware.Span.class, trace)
                    .put(CTX_TURN_ID, logicalTurnId)
                    .put(ChatTurnContext.class, new ChatTurnContext(turn.getUserId(), pending.sessionId()))
                    .build();
            stream = Flux.defer(() -> targetAgent.streamEvents(List.of(resumeMsg), runtimeCtx));
        } else if (gateway != null && BotAgentEnum.MASTER.getAgentId().equals(pending.targetAgentId())) {
            // GatewayBootstrap 未按显式 masterAgent ID 注册到 agentRegistry 时，走主路由流式入口可命同一 gw- 会话。
            RuntimeContext runtime = RuntimeContext.builder()
                    .put(TraceMiddleware.Span.class, trace)
                    .put(CTX_TURN_ID, logicalTurnId)
                    .put(ChatTurnContext.class, new ChatTurnContext(turn.getUserId(), pending.sessionId()))
                    .build();
            InboundMessage inbound = InboundMessage.builder(
                            CHANNEL_ID,
                            Peer.direct(compositeKey(pending.userId(), pending.sessionId())),
                            List.of(resumeMsg))
                    .senderId(pending.userId())
                    .runtimeContext(runtime)
                    .build();
            stream = Flux.defer(() -> dispatchStream(inbound));
        } else {
            if (trace != null) trace.emit("turn.end", "status", "FAILED", "error", "MissingTargetAgent");
            conversationService.finishTurn(
                    turn.getUserId(), pending.sessionId(), turn.getTurnId(),
                    FeishuReplyText.PROCESS_ERROR.getText(), ChatTurnStatus.FAILED);
            throw new IllegalStateException("未找到可恢复的目标智能体: " + pending.targetAgentId());
        }
        executeTurnStream(trace,
                turn.getUserId(), pending.sessionId(), pending.chatId(), turn,
                replyToMessageId, pending.targetAgentId(), pending.targetSessionId(), stream);
    }

    private void syncSubagentResumeToMasterState(Long userId,
                                                 String sessionId,
                                                 String question,
                                                 String answer) {
        if (agentStateStore == null || !StringUtils.hasText(answer)) {
            return;
        }
        try {
            String uid = String.valueOf(userId);
            String masterRuntimeSid = resolveMasterRuntimeSessionId(userId, sessionId);
            Optional<AgentState> masterStateOpt = agentStateStore.get(
                    uid, masterRuntimeSid, "agent_state", AgentState.class);
            if (masterStateOpt.isEmpty()) {
                return; // 主控尚无 Redis 热态时，下轮冷启动会自动从 chat_turn 全量回源
            }
            AgentState masterState = masterStateOpt.get();
            List<Msg> context = masterState.contextMutable();
            closeTrailingUnansweredToolUses(context);
            if (StringUtils.hasText(question)) {
                context.add(Msg.builder().role(MsgRole.USER).textContent(question).build());
            }
            context.add(Msg.builder().role(MsgRole.ASSISTANT).textContent(answer).build());
            agentStateStore.save(uid, masterRuntimeSid, "agent_state", masterState);
        } catch (Exception e) {
            log.warn("同步子智能体续跑结果至主控运行态失败, userId={}, sessionId={}, err={}",
                    userId, sessionId, e.getMessage());
        }
    }

    private String resolveMasterRuntimeSessionId(Long userId, String sessionId) {
        InboundMessage probe = InboundMessage.builder(
                        CHANNEL_ID, Peer.direct(compositeKey(userId, sessionId)), List.of())
                .senderId(String.valueOf(userId))
                .build();
        RouteResult route = router.resolveRoute(config, probe);
        return GATEWAY_SESSION_PREFIX + SessionIdUtils.deterministicHash(route.context().canonicalKey());
    }

    private static void closeTrailingUnansweredToolUses(List<Msg> context) {
        if (context == null || context.isEmpty()) {
            return;
        }
        Set<String> answeredIds = new HashSet<>();
        int lastAssistantIdx = -1;
        for (int i = context.size() - 1; i >= 0; i--) {
            Msg m = context.get(i);
            if (m == null) {
                continue;
            }
            m.getContentBlocks(ToolResultBlock.class).forEach(tr -> answeredIds.add(tr.getId()));
            if (lastAssistantIdx < 0 && m.getRole() == MsgRole.ASSISTANT) {
                lastAssistantIdx = i;
                break;
            }
        }
        if (lastAssistantIdx < 0) {
            return;
        }
        for (ToolUseBlock tu : context.get(lastAssistantIdx).getContentBlocks(ToolUseBlock.class)) {
            if (tu.getId() != null && !answeredIds.contains(tu.getId())) {
                context.add(Msg.builder()
                        .role(MsgRole.TOOL)
                        .content(new ToolResultBlock(
                                tu.getId(),
                                tu.getName(),
                                List.of(TextBlock.builder().text("子智能体已通过人机协同卡片续跑完成。").build())))
                        .build());
            }
        }
    }

    private P2CardActionTriggerResponse expiredHitlResponse() {
        return buildCallbackResponse(
                FeishuToastType.WARNING,
                FeishuReplyText.HITL_EXPIRED.getText(),
                HitlCardBuilder.buildReadonlyStatusCard(
                        FeishuReplyText.HITL_CARD_TITLE_EXPIRED.getText(),
                        FeishuReplyText.HITL_EXPIRED.getText(),
                        HitlCardBuilder.TEMPLATE_GREY));
    }

    private String extractAskUserAnswer(PendingInteraction pending,
                                        Map<String, Object> value,
                                        Map<String, Object> formValue) {
        String optionAnswer = readStringValue(value, FeishuCardAction.OPTION_VALUE_KEY).trim();
        if (StringUtils.hasText(optionAnswer)) {
            return optionAnswer;
        }
        if (formValue == null || formValue.isEmpty()) {
            return "";
        }
        if (AskUserUiType.FORM.matches(pending.uiType())) {
            Map<String, String> cleaned = new LinkedHashMap<>();
            formValue.forEach((k, v) -> {
                String normalized = normalizeAnswerValue(v, false);
                if (StringUtils.hasText(normalized)) {
                    cleaned.put(k, normalized);
                }
            });
            if (cleaned.isEmpty()) {
                return "";
            }
            try {
                return objectMapper.writeValueAsString(cleaned);
            } catch (Exception e) {
                return cleaned.toString();
            }
        }
        Object rawAnswer = formValue.get(FeishuCardAction.ASK_USER_INPUT_NAME);
        return normalizeAnswerValue(rawAnswer, AskUserUiType.DATE.matches(pending.uiType()));
    }

    private static String normalizeAnswerValue(Object raw, boolean isDate) {
        if (raw == null) {
            return "";
        }
        if (raw instanceof List<?> list) {
            return list.stream()
                    .filter(item -> item != null && StringUtils.hasText(String.valueOf(item)))
                    .map(item -> String.valueOf(item).trim())
                    .collect(Collectors.joining(MULTI_SELECT_DELIMITER));
        }
        String text = String.valueOf(raw).trim();
        if (isDate && text.length() >= DATE_PREFIX_LENGTH
                && text.charAt(DATE_DASH_FIRST_INDEX) == DATE_SEPARATOR
                && text.charAt(DATE_DASH_SECOND_INDEX) == DATE_SEPARATOR) {
            // 飞书 date_picker 回调值通常形如 "2026-12-20 +0800"，截出日期部分便于大模型读取。
            return text.substring(0, DATE_PREFIX_LENGTH);
        }
        return text;
    }

    private static boolean isValidNumber(String text) {
        try {
            new BigDecimal(text.trim());
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private String pendingInteractionKey(String userId, String chatId) {
        return FeishuRedisKey.PENDING_INTERACTION.key(compositeKey(userId, chatId));
    }

    private static String compositeKey(Object left, String right) {
        return left + KEY_SEPARATOR + right;
    }

    private void savePendingInteraction(PendingInteraction pending) {
        if (pending == null || redissonClient == null
                || !StringUtils.hasText(pending.userId()) || !StringUtils.hasText(pending.chatId())) {
            return;
        }
        try {
            RBucket<String> bucket = redissonClient.getBucket(
                    pendingInteractionKey(pending.userId(), pending.chatId()), StringCodec.INSTANCE);
            if (bucket != null) {
                bucket.set(objectMapper.writeValueAsString(pending), FeishuRedisKey.PENDING_INTERACTION.getTtl());
            }
        } catch (Exception e) {
            log.warn("写入挂起交互上下文失败, userId={}, chatId={}, err={}",
                    pending.userId(), pending.chatId(), e.getMessage());
        }
    }

    private PendingInteraction loadPendingInteraction(String userId, String chatId) {
        if (!StringUtils.hasText(userId) || !StringUtils.hasText(chatId) || redissonClient == null) {
            return null;
        }
        try {
            RBucket<String> bucket = redissonClient.getBucket(
                    pendingInteractionKey(userId, chatId), StringCodec.INSTANCE);
            if (bucket == null) {
                return null;
            }
            String raw = bucket.get();
            return StringUtils.hasText(raw) ? objectMapper.readValue(raw, PendingInteraction.class) : null;
        } catch (Exception e) {
            log.warn("读取挂起交互上下文失败, userId={}, chatId={}, err={}", userId, chatId, e.getMessage());
            return null;
        }
    }

    private PendingInteraction consumePendingInteraction(String userId,
                                                         String chatId,
                                                         String expectedInteractionId,
                                                         PendingHitlPrompt.Kind expectedKind) {
        if (!StringUtils.hasText(userId) || !StringUtils.hasText(chatId) || redissonClient == null) {
            return null;
        }
        try {
            RBucket<String> bucket = redissonClient.getBucket(
                    pendingInteractionKey(userId, chatId), StringCodec.INSTANCE);
            if (bucket == null) {
                return null;
            }
            String raw = bucket.get();
            if (!StringUtils.hasText(raw)) {
                return null;
            }
            PendingInteraction pending = objectMapper.readValue(raw, PendingInteraction.class);
            if (!userId.equals(pending.userId())
                    || (expectedKind != null && pending.kind() != expectedKind)
                    || (StringUtils.hasText(expectedInteractionId)
                    && !expectedInteractionId.equals(pending.interactionId()))) {
                return null;
            }
            return bucket.compareAndSet(raw, null) ? pending : null;
        } catch (Exception e) {
            log.warn("消费挂起交互上下文失败, userId={}, chatId={}, err={}", userId, chatId, e.getMessage());
            return null;
        }
    }

    private void deletePendingInteraction(String userId, String chatId) {
        if (!StringUtils.hasText(userId) || !StringUtils.hasText(chatId) || redissonClient == null) {
            return;
        }
        try {
            RBucket<String> bucket = redissonClient.getBucket(
                    pendingInteractionKey(userId, chatId), StringCodec.INSTANCE);
            if (bucket != null) {
                bucket.delete();
            }
        } catch (Exception e) {
            log.warn("清理挂起交互上下文失败, userId={}, chatId={}, err={}", userId, chatId, e.getMessage());
        }
    }

    private FeishuContactInfo fetchFeishuContact(String openId) {
        try {
            GetUserReq req = GetUserReq.newBuilder()
                    .userIdType(FEISHU_USER_ID_TYPE_OPEN_ID)
                    .userId(openId)
                    .build();
            GetUserResp resp = apiClient.contact().v3().user().get(req);
            if (!resp.success() || resp.getData() == null ||
                    resp.getData().getUser() == null) {
                log.warn("获取飞书用户信息失败, openId={}, code={}, msg={}",
                        openId, resp.getCode(), resp.getMsg());
                return null;
            }
            var user = resp.getData().getUser();
            String email = StringUtils.hasText(user.getEnterpriseEmail())
                    ? user.getEnterpriseEmail()
                    : user.getEmail();
            return new FeishuContactInfo(user.getMobile(), email);
        } catch (Exception e) {
            log.warn("调用飞书通讯录接口异常, openId={}", openId, e);
            return null;
        }
    }

    private void sendTravelOrderConfirmCards(String replyToMessageId, String userId, List<String> orderNos) {
        if (orderNos == null || orderNos.isEmpty()) {
            return;
        }
        for (String orderNo : orderNos) {
            try {
                Optional<TravelOrderRespVO> orderOpt = travelOrderService.findByOrderNo(userId, orderNo);
                if (orderOpt.isPresent() && TravelOrderStatus.DRAFT.matches(orderOpt.get().getStatus())) {
                    replyInteractiveCard(replyToMessageId, TravelOrderCardBuilder.buildConfirmCard(orderOpt.get()));
                }
            } catch (Exception e) {
                log.error("发送差旅申请单确认卡片失败, orderNo={}, userId={}", orderNo, userId, e);
            }
        }
    }

    private void replyInteractiveCard(String messageId, Map<String, Object> card) throws Exception {
        String contentJson = objectMapper.writeValueAsString(card);
        ReplyMessageReq req = ReplyMessageReq.newBuilder()
                .messageId(messageId)
                .replyMessageReqBody(ReplyMessageReqBody.newBuilder()
                        .msgType(FeishuMsgType.INTERACTIVE.getValue())
                        .content(contentJson)
                        .build())
                .build();
        ReplyMessageResp resp = apiClient.im().v1().message().reply(req);
        if (!resp.success()) {
            log.error("回复飞书交互卡片失败, code={}, msg={}, reqId={}",
                    resp.getCode(), resp.getMsg(), resp.getRequestId());
        }
    }

    private void replyTextMessage(String messageId, String replyText) throws Exception{
        String contentJson = objectMapper.writeValueAsString(Map.of(FeishuMsgType.TEXT.getValue(), replyText));
        ReplyMessageReq req = ReplyMessageReq.newBuilder()
                .messageId(messageId)
                .replyMessageReqBody(
                        ReplyMessageReqBody.newBuilder()
                                .msgType(FeishuMsgType.TEXT.getValue())
                                .content(contentJson)
                                .build())
                .build();
        ReplyMessageResp resp = apiClient.im().v1().message().reply(req);
        if(!resp.success()){
            log.error("回复飞书消息失败, code={}, msg={}, reqId={}",
                    resp.getCode(), resp.getMsg(),
                    resp.getRequestId());
        }
    }

    private String extractText(String rawContent) {
        try {
            return objectMapper.readTree(rawContent).path(FeishuMsgType.TEXT.getValue()).asText("").trim();
        } catch (Exception e) {
            return "";
        }
    }

    private boolean isDuplicateEvent(FeishuRedisKey redisKey, String id) {
        if (id == null || id.isBlank()) {
            return false;
        }
        RBucket<String> bucket = redissonClient.getBucket(redisKey.key(id));
        Duration ttl = redisKey.getTtl();
        return !bucket.setIfAbsent(DEDUP_MARKER, ttl);
    }
}
