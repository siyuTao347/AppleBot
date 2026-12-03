package com.example.AppleBot.channels;

import com.example.AppleBot.config.AppleBotProperties;
import com.example.AppleBot.entity.pojo.UserAccount;
import com.example.AppleBot.entity.pojo.ChatSession;
import com.example.AppleBot.entity.pojo.ChatTurn;
import com.example.AppleBot.entity.record.ActiveTurn;
import com.example.AppleBot.entity.record.ChatTurnContext;
import com.example.AppleBot.entity.record.RenderedReply;
import com.example.AppleBot.entity.record.FeishuContactInfo;
import com.example.AppleBot.entity.vo.TravelOrderRespVO;
import com.example.AppleBot.enums.agentEnums.BotAgentEnum;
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
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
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
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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
    @Resource
    private RedissonClient redissonClient;
    @Resource
    private UserAccountService userAccountService;
    @Resource
    private TravelOrderService travelOrderService;
    @Resource
    private ConversationService conversationService;
    public static final String CHANNEL_ID = BotChannelEnum.FEISHU.getChannelId();
    private static final String GATEWAY_SESSION_PREFIX = "gw-";
    private static final long CONVERSATION_LOCK_WAIT_SECONDS = 5;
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
    private final Map<String , ActiveTurn> activeTurnMap = new ConcurrentHashMap<>();

    private volatile Gateway gateway;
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
        wsClient = new
                com.lark.oapi.ws.Client.Builder(
                properties.getAppId(), properties.getAppSecret())
                .eventHandler(dispatcher)
                .build();
        new Thread(wsClient::start, BotChannelEnum.FEISHU.getWsThreadName())
                .start();
        log.info("FeishuChannel 长连接已启动");
    }
    P2CardActionTriggerResponse onCardAction(P2CardActionTrigger event) {
        String eventId = event != null && event.getHeader() != null
                ? event.getHeader().getEventId() : null;
        if (eventId != null && isDuplicateEvent(FeishuRedisKey.DEDUP_EVENT, eventId)) {
            log.info("忽略重复卡片回调事件, eventId={}", eventId);
            return new P2CardActionTriggerResponse();
        }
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
                    eventId != null ? eventId : UUID.randomUUID().toString());
        }
        return buildCallbackResponse(FeishuToastType.INFO, FeishuReplyText.ACTION_RECEIVED.getText(), null);
    }

    private P2CardActionTriggerResponse handleStopAction(String turnId, String openId) {
        ActiveTurn turn = activeTurnMap.get(turnId);
        if (turn == null) {
            return buildCallbackResponse(FeishuToastType.INFO, FeishuReplyText.TURN_ENDED.getText(), null);
        }
        Optional<UserAccount> operator = resolveCardOperator(openId);
        if (operator.isEmpty() || !String.valueOf(operator.get().getUserId()).equals(turn.userId())) {
            return buildCallbackResponse(FeishuToastType.WARNING, FeishuReplyText.TURN_ENDED.getText(), null);
        }
        log.info("收到停止请求: turnId={}, turn={}", turnId, turn);
        if (gateway instanceof HarnessGateway harnessGateway) {
            HarnessAgent agent = harnessGateway.findAgent(turn.agentId());
            if (agent != null) {
                agent.interrupt(turn.userId(), turn.sessionId());
            } else {
                log.warn("not found agent for agentId={}", turn.agentId());
            }
        }
        return buildCallbackResponse(FeishuToastType.INFO, FeishuReplyText.STOPPING.getText(), null);
    }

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

        if (StringUtils.hasText(chatId) && StringUtils.hasText(openMessageId)) {
            String feedbackPrompt = buildFeedbackPrompt(orderNo, feedback);
            executor.submit(() -> {
                try {
                    handleAsync(chatId, openId, openMessageId, feedbackPrompt, "card:" + eventId);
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
            card.setType(TravelOrderCardBuilder.CALLBACK_CARD_TYPE_RAW);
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
        return "我刚才提交的差旅草稿单（单号：" + orderNo + "）信息有误，需要按以下意见修改："
                + feedback + "。请修改该草稿单并再次发给我确认。";
    }
    @Override
    public void stop() {
        executor.shutdownNow();
        if(wsClient != null) {
            wsClient.close();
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
        RLock lock = redissonClient.getLock(FeishuRedisKey.CONVERSATION_LOCK.key(userId + ":" + chatId));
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
            replyTextMessage(messageId, FeishuCommand.NEW_SESSION.getReplyText() + "\n会话ID：" + session.getSessionId());
            return true;
        }
        if (FeishuCommand.LIST_SESSIONS.matches(text)) {
            List<ChatSession> sessions = conversationService.listSessions(userId, CHANNEL_ID, chatId);
            String reply = sessions.isEmpty() ? FeishuReplyText.NO_SESSIONS.getText()
                    : sessions.stream().map(session ->
                            (Boolean.TRUE.equals(session.getIsCurrent()) ? "【当前】" : "")
                                    + session.getTitle() + "\n" + session.getSessionId())
                    .collect(Collectors.joining("\n\n")) + "\n\n" + FeishuCommand.LIST_SESSIONS.getReplyText();
            replyTextMessage(messageId, reply);
            return true;
        }
        String[] parts = text.split("\\s+", 2);
        if (FeishuCommand.RESUME_SESSION.matches(parts[0])) {
            if (parts.length < 2 || parts[1].isBlank()) {
                replyTextMessage(messageId, FeishuCommand.RESUME_SESSION.getReplyText());
            } else {
                try {
                    ChatSession session = conversationService.resumeSession(userId, CHANNEL_ID, chatId, parts[1].trim());
                    replyTextMessage(messageId, "已切换到会话：" + session.getTitle()
                            + "\n会话ID：" + session.getSessionId() + "\n继续提问时将自动载入该会话的历史问答。");
                } catch (IllegalArgumentException invalidSession) {
                    replyTextMessage(messageId, invalidSession.getMessage());
                }
            }
            return true;
        }
        return false;
    }

    private void processTurn(ChatSession session, ChatTurn turn, String replyToMessageId) throws Exception {
        Long userId = session.getUserId();
        String turnId = turn.getTurnId();
        try {
            Msg userMsg = Msg.builder().role(MsgRole.USER).name(String.valueOf(userId))
                    .textContent(turn.getQuestion()).build();
            RuntimeContext runtime = RuntimeContext.builder()
                    .put(ChatTurnContext.class, new ChatTurnContext(userId, session.getSessionId())).build();
            InboundMessage inbound = InboundMessage.builder(
                            CHANNEL_ID, Peer.direct(userId + ":" + session.getSessionId()), List.of(userMsg))
                    .senderId(String.valueOf(userId)).runtimeContext(runtime).build();
            RouteResult route = router.resolveRoute(config, inbound);
            String runtimeSessionId = GATEWAY_SESSION_PREFIX
                    + SessionIdUtils.deterministicHash(route.context().canonicalKey());
            activeTurnMap.put(turnId, new ActiveTurn(route.agentId(), String.valueOf(userId), runtimeSessionId));
            RenderedReply reply = new FeishuCardRenderer(apiClient, objectMapper)
                    .renderStream(replyToMessageId, turnId, dispatchStream(inbound));
            conversationService.finishTurn(userId, session.getSessionId(), turnId, reply.text(), reply.status());
            sendTravelOrderConfirmCards(replyToMessageId, String.valueOf(userId), reply.draftOrderNos());
        } catch (Exception error) {
            try {
                conversationService.finishTurn(userId, session.getSessionId(), turnId,
                        FeishuReplyText.PROCESS_ERROR.getText(), ChatTurnStatus.FAILED);
            } catch (Exception saveError) {
                error.addSuppressed(saveError);
            }
            throw error;
        } finally {
            activeTurnMap.remove(turnId);
        }
    }

    private FeishuContactInfo fetchFeishuContact(String openId) {
        try {
            GetUserReq req = GetUserReq.newBuilder()
                    .userIdType("open_id")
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
        return !bucket.setIfAbsent("1", ttl);
    }
}
