package com.example.AppleBot.channels;

import com.example.AppleBot.evaluation.TraceMiddleware;
import java.nio.file.Path;
import java.nio.file.Files;
import org.junit.jupiter.api.io.TempDir;
import io.agentscope.core.model.ChatUsage;
import com.example.AppleBot.config.AppleBotProperties;
import com.example.AppleBot.entity.pojo.ChatSession;
import com.example.AppleBot.entity.pojo.ChatTurn;
import com.example.AppleBot.entity.pojo.TravelBookingOrder;
import com.example.AppleBot.entity.pojo.UserAccount;
import com.example.AppleBot.entity.record.PendingHitlPrompt;
import com.example.AppleBot.entity.record.PendingInteraction;
import com.example.AppleBot.enums.ChatTurnStatus;
import com.example.AppleBot.enums.FeishuCardAction;
import com.example.AppleBot.enums.FeishuRedisKey;
import com.example.AppleBot.enums.FeishuReplyText;
import com.example.AppleBot.enums.FeishuToastType;
import com.example.AppleBot.enums.TravelBookingStatus;
import com.example.AppleBot.enums.TravelBookingType;
import com.example.AppleBot.enums.agentEnums.BotAgentEnum;
import com.example.AppleBot.enums.agentEnums.UserAgentStatus;
import com.example.AppleBot.service.ConversationService;
import com.example.AppleBot.service.TravelBookingOrderService;
import com.example.AppleBot.service.UserAccountService;
import com.example.AppleBot.tools.AskUserTool;
import com.example.AppleBot.tools.TravelBookingTools;
import com.example.AppleBot.tools.middleware.travelHook.TravelOrderGuardMiddleware;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lark.oapi.Client;
import com.lark.oapi.event.cardcallback.model.CallBackAction;
import com.lark.oapi.event.cardcallback.model.CallBackContext;
import com.lark.oapi.event.cardcallback.model.CallBackOperator;
import com.lark.oapi.event.cardcallback.model.P2CardActionTrigger;
import com.lark.oapi.event.cardcallback.model.P2CardActionTriggerData;
import com.lark.oapi.event.cardcallback.model.P2CardActionTriggerResponse;
import com.lark.oapi.service.im.v1.model.ReplyMessageReq;
import com.lark.oapi.service.im.v1.model.ReplyMessageResp;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.permission.PermissionBehavior;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionMode;
import io.agentscope.core.permission.PermissionRule;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.state.Task;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.gateway.GatewayBootstrap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.redisson.api.RBucket;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class FeishuHitlFlowTest {

    private static final String CHAT_ID = "chat_hitl_1";
    private static final String OPEN_ID = "ou_hitl_1";
    private static final String SESSION_ID = "sess_hitl_1";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final Map<String, String> redisBuckets = new ConcurrentHashMap<>();
    private final AgentStateStore sharedStateStore = new InMemoryAgentStateStore();

    private ConversationService conversations;
    private UserAccountService accounts;
    private RedissonClient redis;
    private Client apiClient;
    private TravelBookingOrderService bookingService;
    private TravelOrderGuardMiddleware guardMiddleware;
    @TempDir Path traceDir;
    private TraceMiddleware trace;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        trace = new TraceMiddleware(traceDir.resolve("events.jsonl").toString(), true);
        conversations = mock(ConversationService.class);
        accounts = mock(UserAccountService.class);
        redis = mock(RedissonClient.class);
        bookingService = mock(TravelBookingOrderService.class);
        apiClient = mockApiClient();

        UserAccount enabledUser = UserAccount.builder()
                .userId(1L)
                .status(UserAgentStatus.STATUS_ENABLED.getValue())
                .build();
        when(accounts.resolveOrBindFeishuUser(eq(OPEN_ID), any())).thenReturn(Optional.of(enabledUser));
        UserAccountService guardUserService = mock(UserAccountService.class);
        when(guardUserService.getById(1L)).thenReturn(enabledUser);
        guardMiddleware = new TravelOrderGuardMiddleware();
        ReflectionTestUtils.setField(guardMiddleware, "userAccountService", guardUserService);

        RLock lock = mock(RLock.class);
        when(redis.getLock(anyString())).thenReturn(lock);
        when(lock.tryLock(anyLong(), eq(TimeUnit.SECONDS))).thenReturn(true);
        when(lock.isHeldByCurrentThread()).thenReturn(true);

        when(redis.getBucket(anyString(), eq(StringCodec.INSTANCE))).thenAnswer(inv -> mockBucket(inv.getArgument(0)));
        when(redis.getBucket(anyString())).thenAnswer(inv -> mockBucket(inv.getArgument(0)));

        ChatSession session = new ChatSession();
        session.setUserId(1L);
        session.setSessionId(SESSION_ID);
        session.setChatId(CHAT_ID);
        session.setTitle("差旅会话");
        when(conversations.currentOrCreate(1L, FeiShuChannel.CHANNEL_ID, CHAT_ID)).thenReturn(session);
    }

    @Test
    @DisplayName("子智能体触发 Permission ASK 后跨进程重启，点击卡片直连续跑并防重复提交")
    void subagentPermissionAsk_crossRestartCardConfirm_resumesDirectlyAndPreventsDoubleClick() throws Exception {
        AtomicInteger turnSeq = new AtomicInteger(0);
        when(conversations.beginTurn(eq(1L), eq(SESSION_ID), anyString(), anyString())).thenAnswer(inv -> {
            ChatTurn turn = new ChatTurn();
            turn.setTurnId("turn_" + turnSeq.incrementAndGet());
            turn.setUserId(1L);
            turn.setSessionId(SESSION_ID);
            turn.setQuestion(inv.getArgument(3));
            return Optional.of(turn);
        });
        when(bookingService.createBooking(
                "1", "TRV-1", TravelBookingType.FLIGHT, "MU5101 北京-上海", new BigDecimal("980")))
                .thenReturn(TravelBookingOrder.builder()
                        .bookingNo("BKG-9001")
                        .orderNo("TRV-1")
                        .bookingType(TravelBookingType.FLIGHT.getCode())
                        .itemTitle("MU5101 北京-上海")
                        .amount(new BigDecimal("980"))
                        .status(TravelBookingStatus.CONFIRMED.getCode())
                        .providerOrderNo("EXT-9001")
                        .build());

        // 预置主控热态（含 TaskList 与历史上下文），验证子智能体跨重启直连续跑完成后同步回写主控运行态。
        FeiShuChannel nodeBeforeRestart = newChannel();
        String masterRuntimeSid = ReflectionTestUtils.invokeMethod(
                nodeBeforeRestart, "resolveMasterRuntimeSessionId", 1L, SESSION_ID);
        AgentState initialMasterState = AgentState.builder()
                .userId("1")
                .sessionId(masterRuntimeSid)
                .context(List.of(Msg.builder().role(io.agentscope.core.message.MsgRole.USER)
                        .textContent("已关联差旅单 TRV-1").build()))
                .build();
        initialMasterState.getTasksContext().tasksMutable().add(Task.builder()
                .id("task-book")
                .subject("完成机票预订")
                .description("预订 MU5101")
                .state(Task.State.IN_PROGRESS)
                .build());
        sharedStateStore.save("1", masterRuntimeSid, "agent_state", initialMasterState);

        // 1) 重启前：Master 通过 agent_spawn 派发 bookingAgent -> book_travel_tool 被 Permission ASK 拦截暂停
        GatewayBootstrap gw1 = buildGateway(nodeBeforeRestart, bookingStubModel(), masterSpawnStubModel());
        try {
            ReflectionTestUtils.invokeMethod(
                    nodeBeforeRestart, "handleAsync", CHAT_ID, OPEN_ID, "msg_1", "直接帮我订 MU5101 航班");
        } finally {
            gw1.stop();
        }

        verify(conversations).finishTurn(eq(1L), eq(SESSION_ID), eq("turn_1"), anyString(), eq(ChatTurnStatus.SUSPENDED));
        verify(bookingService, never()).createBooking(anyString(), anyString(), any(), anyString(), any());

        ArgumentCaptor<ReplyMessageReq> replyCaptor = ArgumentCaptor.forClass(ReplyMessageReq.class);
        verify(apiClient.im().v1().message(), org.mockito.Mockito.atLeast(2)).reply(replyCaptor.capture());
        String confirmCardJson = replyCaptor.getAllValues().stream()
                .map(req -> req.getReplyMessageReqBody().getContent())
                .filter(c -> c.contains(FeishuCardAction.CONFIRM_TOOL.getCode()))
                .findFirst()
                .orElseThrow();
        JsonNode cardTree = objectMapper.readTree(confirmCardJson);
        String interactionId = cardTree.findValuesAsText(FeishuCardAction.INTERACTION_ID_KEY).get(0);

        String rawPending = redisBuckets.get(FeishuRedisKey.PENDING_INTERACTION.key("1:" + CHAT_ID));
        assertNotNull(rawPending);
        PendingInteraction savedPending = objectMapper.readValue(rawPending, PendingInteraction.class);
        assertEquals(BotAgentEnum.BOOKING_TRAVEL.getAgentId(), savedPending.targetAgentId());
        assertTrue(savedPending.targetSessionId().startsWith("sub-"));

        // 2) 模拟进程重启：全新节点 + 全新 GatewayBootstrap + 全新 Agent 实例（共用 Redis & StateStore）
        FeiShuChannel nodeAfterRestart = newChannel();
        GatewayBootstrap gw2 = buildGateway(nodeAfterRestart, bookingStubModel(), masterSpawnStubModel());
        try {
            P2CardActionTrigger confirmTrigger = buildCardTrigger(
                    "evt_confirm_1",
                    Map.of(
                            FeishuCardAction.ACTION_KEY, FeishuCardAction.CONFIRM_TOOL.getCode(),
                            FeishuCardAction.INTERACTION_ID_KEY, interactionId),
                    null);
            P2CardActionTriggerResponse confirmResp = nodeAfterRestart.onCardAction(confirmTrigger);
            assertEquals(FeishuToastType.INFO.getValue(), confirmResp.getToast().getType());
            assertEquals(FeishuReplyText.HITL_CONFIRM_SUBMITTED.getText(), confirmResp.getToast().getContent());

            // 重复点击旧卡片：即使 eventId 不同也应提示已处理
            P2CardActionTrigger duplicateTrigger = buildCardTrigger(
                    "evt_confirm_2",
                    Map.of(
                            FeishuCardAction.ACTION_KEY, FeishuCardAction.CONFIRM_TOOL.getCode(),
                            FeishuCardAction.INTERACTION_ID_KEY, interactionId),
                    null);
            P2CardActionTriggerResponse dupResp = nodeAfterRestart.onCardAction(duplicateTrigger);
            assertEquals(FeishuToastType.WARNING.getValue(), dupResp.getToast().getType());
            assertEquals(FeishuReplyText.HITL_EXPIRED.getText(), dupResp.getToast().getContent());

            // 异步直连续跑完成真实下单与数据库落库
            verify(bookingService, timeout(3000).times(1)).createBooking(
                    "1", "TRV-1", TravelBookingType.FLIGHT, "MU5101 北京-上海", new BigDecimal("980"));
            verify(conversations, timeout(3000)).finishTurn(
                    eq(1L), eq(SESSION_ID), eq("turn_2"),
                    org.mockito.ArgumentMatchers.contains("BKG-9001"), eq(ChatTurnStatus.COMPLETED));

            AgentState syncedMaster = sharedStateStore.get("1", masterRuntimeSid, "agent_state", AgentState.class)
                    .orElseThrow();
            assertEquals(1, syncedMaster.getTasksContext().getTasks().size(), "主控 TaskList 不应因续跑丢失");
            assertTrue(syncedMaster.getContext().stream()
                    .anyMatch(m -> m.getTextContent() != null && m.getTextContent().contains("BKG-9001")),
                    "子智能体确认续跑产生的 BKG-9001 应同步写回主控热态");
        } finally {
            gw2.stop();
        }
        var events = new java.util.ArrayList<com.fasterxml.jackson.databind.JsonNode>();
        for (String line : Files.readAllLines(traceDir.resolve("events.jsonl"))) {
            var row = objectMapper.readTree(line);
            if (!row.path("event").asText().startsWith("card.")) {
                assertEquals("turn_1", row.path("trace_id").asText());
            }
            events.add(row);
        }
        assertTrue(events.stream().anyMatch(e -> e.path("event").asText().equals("hitl.suspend")
                && interactionId.equals(e.path("interaction_id").asText())));
        assertTrue(events.stream().anyMatch(e -> e.path("event").asText().equals("hitl.resume")
                && e.path("confirmed").asBoolean() && "turn_2".equals(e.path("turn_id").asText())));
        assertTrue(events.stream().anyMatch(e -> e.path("agent").asText().equals("bookingAgent")
                && e.path("input_tokens").asInt() == 109 && e.path("output_tokens").asInt() == 24));
        assertTrue(events.stream().anyMatch(e -> e.path("trace_id").asText().equals("card:evt_confirm_2")
                && e.path("status").asText().equals(FeishuToastType.WARNING.getValue())));
        var ends = new java.util.HashSet<String>();
        for (var event : events) {
            if (event.path("event").asText().endsWith(".end")) {
                assertTrue(ends.add(event.get("span_id").asText()), "每次调用只能结束一次");
            }
        }
        assertTrue(events.stream().anyMatch(e -> e.path("status").asText().equals("awaiting_confirmation")));
        assertEquals(1, events.stream().filter(e -> e.path("event").asText().equals("tool.start")
                && TravelBookingTools.BOOK_TRAVEL.equals(e.path("tool").asText())).count());
        assertEquals(1, events.stream().filter(e -> e.path("event").asText().equals("tool.end")
                && e.path("result").asText().contains("BKG-9001")).count());
    }

    @Test
    @DisplayName("ask_user number 校验失败保留现场；合法提交与直接打字均可直连续跑；CONFIRM 挂起发新话题视为放弃")
    void askUser_numberValidationAndDirectTyping_and_confirmAbandonedByNewTopic() throws Exception {
        AtomicInteger turnSeq = new AtomicInteger(0);
        when(conversations.beginTurn(eq(1L), eq(SESSION_ID), anyString(), anyString())).thenAnswer(inv -> {
            ChatTurn turn = new ChatTurn();
            turn.setTurnId("turn_a_" + turnSeq.incrementAndGet());
            turn.setUserId(1L);
            turn.setSessionId(SESSION_ID);
            turn.setQuestion(inv.getArgument(3));
            return Optional.of(turn);
        });

        Model askNumberModel = new Model() {
            @Override
            public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                Optional<String> answer = messages.stream()
                        .flatMap(m -> m.getContent().stream())
                        .filter(ToolResultBlock.class::isInstance)
                        .map(ToolResultBlock.class::cast)
                        .filter(tr -> AskUserTool.ASK_USER.equals(tr.getName()))
                        .map(tr -> ((TextBlock) tr.getOutput().get(0)).getText())
                        .findFirst();
                if (answer.isEmpty()) {
                    return Flux.just(ChatResponse.builder()
                            .id("n-0")
                            .content(List.of(new ToolUseBlock(
                                    "call_ask_num",
                                    AskUserTool.ASK_USER,
                                    Map.of("question", "请输入预算上限（元）", "ui_type", "number"),
                                    "{\"question\":\"请输入预算上限（元）\",\"ui_type\":\"number\"}",
                                    null)))
                            .build());
                }
                return Flux.just(ChatResponse.builder()
                        .id("n-1")
                        .content(List.of(TextBlock.builder().text("已按预算 " + answer.get() + " 元继续规划").build()))
                        .build());
            }

            @Override
            public String getModelName() {
                return "stub-ask-number";
            }
        };

        FeiShuChannel channel = newChannel();
        GatewayBootstrap gw = buildGateway(channel, bookingStubModel(), askNumberModel);
        try {
            // 1) 主控触发 ask_user(ui_type="number")
            ReflectionTestUtils.invokeMethod(channel, "handleAsync", CHAT_ID, OPEN_ID, "msg_n1", "帮我规划");
            String key = FeishuRedisKey.PENDING_INTERACTION.key("1:" + CHAT_ID);
            PendingInteraction saved = objectMapper.readValue(redisBuckets.get(key), PendingInteraction.class);
            assertEquals(PendingHitlPrompt.Kind.ASK_USER, saved.kind());

            // 2) 输入非法数字：返回 Warning Toast，且绝不删挂起现场
            P2CardActionTrigger badNumTrigger = buildCardTrigger(
                    "evt_bad_num",
                    Map.of(
                            FeishuCardAction.ACTION_KEY, FeishuCardAction.SUBMIT_ASK_USER.getCode(),
                            FeishuCardAction.INTERACTION_ID_KEY, saved.interactionId()),
                    Map.of(FeishuCardAction.ASK_USER_INPUT_NAME, "非数字"));
            P2CardActionTriggerResponse badResp = channel.onCardAction(badNumTrigger);
            assertEquals(FeishuToastType.WARNING.getValue(), badResp.getToast().getType());
            assertEquals(FeishuReplyText.HITL_NUMBER_INVALID.getText(), badResp.getToast().getContent());
            assertNull(badResp.getCard());
            assertTrue(redisBuckets.containsKey(key));

            // 3) 改用直接打字回复 "800"：直接续跑并完成
            ReflectionTestUtils.invokeMethod(channel, "handleAsync", CHAT_ID, OPEN_ID, "msg_n2", "800");
            verify(conversations).finishTurn(
                    eq(1L), eq(SESSION_ID), eq("turn_a_2"),
                    eq("已按预算 800 元继续规划"), eq(ChatTurnStatus.COMPLETED));
            assertFalse(redisBuckets.containsKey(key));

            // 4) 若当前挂起的是 CONFIRM（Permission ASK），直接发新话题文字时：清掉挂起与子现场，走正常新对话
            String childSid = "sub-abandoned-1";
            sharedStateStore.save("1", childSid, "agent_state", AgentState.builder()
                    .userId("1").sessionId(childSid).build());
            PendingInteraction confirmPending = new PendingInteraction(
                    "int_abandoned",
                    PendingHitlPrompt.Kind.CONFIRM,
                    "1",
                    SESSION_ID,
                    CHAT_ID,
                    BotAgentEnum.BOOKING_TRAVEL.getAgentId(),
                    childSid,
                    null,
                    new ToolUseBlock("call_bk", TravelBookingTools.BOOK_TRAVEL, Map.of(), null));
            redisBuckets.put(key, objectMapper.writeValueAsString(confirmPending));

            ReflectionTestUtils.invokeMethod(channel, "handleAsync", CHAT_ID, OPEN_ID, "msg_n3", "算了不订了，重新帮我规划");
            assertFalse(redisBuckets.containsKey(key));
            assertFalse(sharedStateStore.exists("1", childSid));
            verify(conversations).finishTurn(
                    eq(1L), eq(SESSION_ID), eq("turn_a_3"), anyString(), eq(ChatTurnStatus.COMPLETED));
        } finally {
            gw.stop();
        }
    }

    @Test
    @DisplayName("用户点击取消操作（REJECT_TOOL）后不执行预订且正常结束本轮")
    void subagentPermissionAsk_reject_neverExecutesTool() throws Exception {
        AtomicInteger turnSeq = new AtomicInteger(0);
        when(conversations.beginTurn(eq(1L), eq(SESSION_ID), anyString(), anyString())).thenAnswer(inv -> {
            ChatTurn turn = new ChatTurn();
            turn.setTurnId("turn_r_" + turnSeq.incrementAndGet());
            turn.setUserId(1L);
            turn.setSessionId(SESSION_ID);
            turn.setQuestion(inv.getArgument(3));
            return Optional.of(turn);
        });

        FeiShuChannel channel = newChannel();
        GatewayBootstrap gw = buildGateway(channel, bookingStubModel(), masterSpawnStubModel());
        try {
            ReflectionTestUtils.invokeMethod(
                    channel, "handleAsync", CHAT_ID, OPEN_ID, "msg_r1", "帮我订 MU5101");
            String key = FeishuRedisKey.PENDING_INTERACTION.key("1:" + CHAT_ID);
            PendingInteraction saved = objectMapper.readValue(redisBuckets.get(key), PendingInteraction.class);

            P2CardActionTrigger rejectTrigger = buildCardTrigger(
                    "evt_reject_1",
                    Map.of(
                            FeishuCardAction.ACTION_KEY, FeishuCardAction.REJECT_TOOL.getCode(),
                            FeishuCardAction.INTERACTION_ID_KEY, saved.interactionId()),
                    null);
            P2CardActionTriggerResponse rejectResp = channel.onCardAction(rejectTrigger);
            assertEquals(FeishuToastType.INFO.getValue(), rejectResp.getToast().getType());
            assertEquals(FeishuReplyText.HITL_REJECT_SUBMITTED.getText(), rejectResp.getToast().getContent());

            verify(conversations, timeout(3000)).finishTurn(
                    eq(1L), eq(SESSION_ID), eq("turn_r_2"), anyString(), eq(ChatTurnStatus.COMPLETED));
            verify(bookingService, never()).createBooking(anyString(), anyString(), any(), anyString(), any());
            assertFalse(redisBuckets.containsKey(key));
        } finally {
            gw.stop();
        }
    }

    private FeiShuChannel newChannel() {
        FeiShuChannel ch = new FeiShuChannel(new AppleBotProperties());
        ReflectionTestUtils.setField(ch, "traceMiddleware", trace);
        ReflectionTestUtils.setField(ch, "conversationService", conversations);
        ReflectionTestUtils.setField(ch, "userAccountService", accounts);
        ReflectionTestUtils.setField(ch, "redissonClient", redis);
        ReflectionTestUtils.setField(ch, "agentStateStore", sharedStateStore);
        ReflectionTestUtils.setField(ch, "apiClient", apiClient);
        return ch;
    }

    private GatewayBootstrap buildGateway(FeiShuChannel channel, Model bookingModel, Model masterModel) {
        Toolkit bookingToolkit = new Toolkit();
        bookingToolkit.registerTool(new TravelBookingTools(bookingService));
        bookingToolkit.registerTool(new AskUserTool());

        HarnessAgent bookingAgent = HarnessAgent.builder()
                .agentId(BotAgentEnum.BOOKING_TRAVEL.getAgentId())
                .name(BotAgentEnum.BOOKING_TRAVEL.getAgentId())
                .sysPrompt("机酒预订子智能体")
                .model(bookingModel)
                .toolkit(bookingToolkit)
                .middleware(guardMiddleware)
                .middleware(trace)
                .stateStore(sharedStateStore)
                .permissionContext(PermissionContextState.builder()
                        .mode(PermissionMode.BYPASS)
                        .addAskRule(TravelBookingTools.BOOK_TRAVEL, new PermissionRule(
                                TravelBookingTools.BOOK_TRAVEL, null, PermissionBehavior.ASK, "booking-policy"))
                        .build())
                .disableShellTool()
                .disableFilesystemTools()
                .disableSubagents()
                .disableMemoryTools()
                .disableMemoryHooks()
                .enablePendingToolRecovery(true)
                .disableWorkspaceContext()
                .disableTranscript()
                .build();

        Toolkit masterToolkit = new Toolkit();
        masterToolkit.registerTool(new AskUserTool());

        HarnessAgent masterAgent = HarnessAgent.builder()
                .agentId(BotAgentEnum.MASTER.getAgentId())
                .name(BotAgentEnum.MASTER.getAgentId())
                .sysPrompt("差旅总控")
                .model(masterModel)
                .toolkit(masterToolkit)
                .middleware(trace)
                .stateStore(sharedStateStore)
                .disableMemoryTools()
                .disableMemoryHooks()
                .disableTranscript()
                .disableWorkspaceContext()
                .enablePendingToolRecovery(true)
                .subagentFactory(
                        BotAgentEnum.BOOKING_TRAVEL.getAgentId(),
                        "预订",
                        sessionId -> bookingAgent)
                .build();

        GatewayBootstrap gw = GatewayBootstrap.builder()
                .agent(BotAgentEnum.MASTER.getAgentId(), masterAgent)
                .agent(BotAgentEnum.BOOKING_TRAVEL.getAgentId(), bookingAgent)
                .mainAgent(BotAgentEnum.MASTER.getAgentId())
                .build();
        channel.init(gw.gateway());
        return gw;
    }

    private static Model masterSpawnStubModel() {
        return new Model() {
            @Override
            public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                return Flux.just(ChatResponse.builder()
                        .id("m-0")
                        .content(List.of(new ToolUseBlock(
                                "call_spawn_bk",
                                "agent_spawn",
                                Map.of("agent_id", BotAgentEnum.BOOKING_TRAVEL.getAgentId(), "task", "预订 MU5101"),
                                "{\"agent_id\":\"" + BotAgentEnum.BOOKING_TRAVEL.getAgentId() + "\",\"task\":\"预订 MU5101\"}",
                                null)))
                        .build());
            }

            @Override
            public String getModelName() {
                return "stub-master-spawn";
            }
        };
    }

    private static Model bookingStubModel() {
        return new Model() {
            @Override
            public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                Optional<String> bookResult = messages.stream()
                        .flatMap(m -> m.getContent().stream())
                        .filter(ToolResultBlock.class::isInstance)
                        .map(ToolResultBlock.class::cast)
                        .filter(tr -> TravelBookingTools.BOOK_TRAVEL.equals(tr.getName()))
                        .map(tr -> ((TextBlock) tr.getOutput().get(0)).getText())
                        .findFirst();
                if (bookResult.isPresent()) {
                    return Flux.just(ChatResponse.builder()
                            .id("b-1")
                            .content(List.of(TextBlock.builder().text("已完成：" + bookResult.get()).build()))
                            .build());
                }
                return Flux.just(ChatResponse.builder()
                        .id("b-0")
                        .usage(new ChatUsage(109, 24, 0.1))
                        .content(List.of(new ToolUseBlock(
                                "call_book_mu5101",
                                TravelBookingTools.BOOK_TRAVEL,
                                Map.of(
                                        "order_no", "TRV-1",
                                        "booking_type", "FLIGHT",
                                        "item_title", "MU5101 北京-上海",
                                        "amount", "980"),
                                "{\"order_no\":\"TRV-1\",\"booking_type\":\"FLIGHT\",\"item_title\":\"MU5101 北京-上海\",\"amount\":\"980\"}",
                                null)))
                        .build());
            }

            @Override
            public String getModelName() {
                return "stub-booking";
            }
        };
    }

    @SuppressWarnings("unchecked")
    private RBucket<Object> mockBucket(String key) {
        RBucket<Object> bucket = mock(RBucket.class);
        when(bucket.get()).thenAnswer(inv -> redisBuckets.get(key));
        doAnswer(inv -> {
            String value = inv.getArgument(0);
            redisBuckets.put(key, value);
            return null;
        }).when(bucket).set(any(), any(Duration.class));
        when(bucket.setIfAbsent(any(), any(Duration.class))).thenAnswer(inv -> {
            String value = inv.getArgument(0);
            return redisBuckets.putIfAbsent(key, value) == null;
        });
        when(bucket.compareAndSet(any(), any())).thenAnswer(inv -> {
            String expect = inv.getArgument(0);
            String update = inv.getArgument(1);
            if (update == null) {
                return redisBuckets.remove(key, expect);
            }
            return Objects.equals(redisBuckets.get(key), expect) && redisBuckets.replace(key, expect, update);
        });
        when(bucket.delete()).thenAnswer(inv -> redisBuckets.remove(key) != null);
        return bucket;
    }

    private P2CardActionTrigger buildCardTrigger(String eventId,
                                                 Map<String, Object> value,
                                                 Map<String, Object> formValue) {
        CallBackAction action = new CallBackAction();
        action.setValue(value);
        action.setFormValue(formValue);

        CallBackOperator operator = new CallBackOperator();
        operator.setOpenId(OPEN_ID);

        CallBackContext context = new CallBackContext();
        context.setOpenChatId(CHAT_ID);
        context.setOpenMessageId("msg_card_1");

        P2CardActionTriggerData data = new P2CardActionTriggerData();
        data.setAction(action);
        data.setOperator(operator);
        data.setContext(context);

        P2CardActionTrigger trigger = new P2CardActionTrigger();
        var header = new com.lark.oapi.event.model.Header();
        header.setEventId(eventId);
        trigger.setHeader(header);
        trigger.setEvent(data);
        return trigger;
    }

    private Client mockApiClient() throws Exception {
        Client client = mock(Client.class, RETURNS_DEEP_STUBS);
        when(client.cardkit().v1().card().create(any()).success()).thenReturn(true);
        when(client.cardkit().v1().card().create(any()).getData().getCardId()).thenReturn("card_hitl_1");
        ReplyMessageResp replyResp = mock(ReplyMessageResp.class);
        when(replyResp.success()).thenReturn(true);
        when(client.im().v1().message().reply(any(ReplyMessageReq.class))).thenReturn(replyResp);
        when(client.cardkit().v1().cardElement().content(any()).success()).thenReturn(true);
        when(client.cardkit().v1().card().settings(any()).success()).thenReturn(true);
        when(client.cardkit().v1().cardElement().delete(any()).success()).thenReturn(true);
        return client;
    }
}
