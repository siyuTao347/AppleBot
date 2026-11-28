package com.example.AppleBot.channels;

import com.example.AppleBot.config.AppleBotProperties;
import com.example.AppleBot.entity.pojo.UserAccount;
import com.example.AppleBot.entity.record.ActiveTurn;
import com.example.AppleBot.entity.record.FeishuContactInfo;
import com.example.AppleBot.enums.BotAgentEnum;
import com.example.AppleBot.enums.BotChannelEnum;
import com.example.AppleBot.enums.FeishuCardAction;
import com.example.AppleBot.enums.FeishuChatType;
import com.example.AppleBot.enums.FeishuCommand;
import com.example.AppleBot.enums.FeishuMsgType;
import com.example.AppleBot.enums.FeishuRedisKey;
import com.example.AppleBot.enums.FeishuReplyText;
import com.example.AppleBot.enums.FeishuToastType;
import com.example.AppleBot.service.UserAccountService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lark.oapi.Client;
import com.lark.oapi.event.EventDispatcher;
import com.lark.oapi.event.cardcallback.P2CardActionTriggerHandler;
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
import org.redisson.api.RAtomicLong;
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

    public static final String CHANNEL_ID = BotChannelEnum.FEISHU.getChannelId();
    private static final String GATEWAY_SESSION_PREFIX = "gw-";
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
    private P2CardActionTriggerResponse onCardAction(P2CardActionTrigger event) {
        String eventId = event != null && event.getHeader() != null
                ? event.getHeader().getEventId() : null;
        if (eventId != null && isDuplicateEvent(FeishuRedisKey.DEDUP_EVENT, eventId)) {
            log.info("忽略重复卡片回调事件, eventId={}", eventId);
            return new P2CardActionTriggerResponse();
        }
        Map<String, Object> value = event != null
                && event.getEvent() != null
                && event.getEvent().getAction() != null
                ? event.getEvent().getAction().getValue()
                : null;
        String action = value != null ? String.valueOf(value.get(FeishuCardAction.ACTION_KEY)) : "";
        String turnId = value != null ? String.valueOf(value.get(FeishuCardAction.TURN_ID_KEY)) : "";

        String toastMsg = FeishuReplyText.ACTION_RECEIVED.getText();
        if (FeishuCardAction.STOP.matches(action)) {
            ActiveTurn turn = activeTurnMap.get(turnId);
            if (turn == null) {
                toastMsg = FeishuReplyText.TURN_ENDED.getText();
            } else {
                log.info("收到停止请求: turnId={}, turn={}", turnId, turn);
                toastMsg = FeishuReplyText.STOPPING.getText();
                if (gateway instanceof HarnessGateway harnessGateway){
                    HarnessAgent agent = harnessGateway.findAgent(turn.agentId());
                    if(agent != null){
                        agent.interrupt(turn.userId(),turn.sessionId());
                    }else {
                        log.warn("not found agent for agentId={}", turn.agentId());
                    }
                }
            }
        }

        CallBackToast toast = new CallBackToast();
        toast.setType(FeishuToastType.INFO.getValue());
        toast.setContent(toastMsg);
        P2CardActionTriggerResponse resp = new P2CardActionTriggerResponse();
        resp.setToast(toast);
        return resp;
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
    //InboundMessage
    private void handleAsync(String chatId, String openId, String messageId, String text) throws Exception {
        try {
            Optional<UserAccount>  accountOpt = userAccountService.resolveOrBindFeishuUser(openId,()->fetchFeishuContact(openId));
            if(accountOpt.isEmpty()) {
                replyTextMessage(messageId,FeishuReplyText.USER_UNBOUND.getText());
                return;
            }
            String emUserId = String.valueOf(accountOpt.get().getUserId());
            String epochKey = FeishuRedisKey.SESSION_EPOCH.key(chatId);
            RAtomicLong epochCounter = redissonClient.getAtomicLong(epochKey);
            if (FeishuCommand.NEW_SESSION.matches(text)) {
                long newEpoch = epochCounter.incrementAndGet();
                log.info("开启新会话: chatId={}, epoch={}", chatId, newEpoch);
                replyTextMessage(messageId, FeishuCommand.NEW_SESSION.getReplyText());
                return;
            }
            Msg userMsg = Msg.builder()
                    .role(MsgRole.USER)
                    .name(emUserId)
                    .textContent(text)
                    .build();
            long epoch = epochCounter.get();
            InboundMessage inbound = InboundMessage.builder(
                            CHANNEL_ID, Peer.direct(chatId+":"+epoch),
                            List.of(userMsg))
                    .senderId(emUserId)
                    .build();
            RouteResult route = router.resolveRoute(config, inbound);
            String turnId = UUID.randomUUID().toString();
            String sessionId = GATEWAY_SESSION_PREFIX + SessionIdUtils.deterministicHash(route
                    .context()
                    .canonicalKey());
            activeTurnMap.put(turnId,new ActiveTurn(route.agentId(),
                    route.context().userId(),sessionId));
            try {
                new FeishuCardRenderer(apiClient,objectMapper)
                        .renderStream(messageId,turnId,dispatchStream(inbound));
            }finally {
                activeTurnMap.remove(turnId);
            }
        } catch (Exception e) {
            log.error("处理飞书消息异常，messageId = {}", messageId,
                    e);
            try {
                replyTextMessage(messageId, FeishuReplyText.PROCESS_ERROR.getText());
            } catch (Exception ignored) {
            }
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
