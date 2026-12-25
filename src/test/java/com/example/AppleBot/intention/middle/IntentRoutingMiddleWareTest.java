package com.example.AppleBot.intention.middle;

import com.example.AppleBot.evaluation.TraceMiddleware;
import com.example.AppleBot.entity.pojo.ChatTurn;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import com.example.AppleBot.conversation.ConversationHistoryMiddleware;
import com.example.AppleBot.conversation.SessionWorkState;
import com.example.AppleBot.entity.record.IntentRouteResult;
import com.example.AppleBot.enums.TravelIntentEnum;
import com.example.AppleBot.intention.component.IntentDecisionMatcher;
import com.example.AppleBot.intention.component.IntentRuleMatcher;
import com.example.AppleBot.intention.component.IntentVectorMatcher;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.CustomEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.Task;
import io.agentscope.harness.agent.HarnessAgent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.lang.reflect.Method;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class IntentRoutingMiddleWareTest {

    @Mock
    private IntentRuleMatcher intentRuleMatcher;

    @Mock
    private IntentVectorMatcher intentVectorMatcher;

    @Mock
    private IntentDecisionMatcher intentDecisionMatcher;

    @Mock
    private Model model;

    @InjectMocks
    private IntentRoutingMiddleWare middleWare;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(middleWare, "model", model);
        ReflectionTestUtils.setField(middleWare, "intentRuleMatcher", intentRuleMatcher);
        ReflectionTestUtils.setField(middleWare, "intentVectorMatcher", intentVectorMatcher);
        ReflectionTestUtils.setField(middleWare, "intentDecisionMatcher", intentDecisionMatcher);
    }

    @Test
    @DisplayName("测试 parseL3Output：标准 JSON 解析")
    void testParseL3Output_standardJson() {
        String json = "{\"intents\":[\"BOOKING\"],\"rewrittenQuery\":\"帮我订明天去北京的机票\"}";
        Optional<IntentRouteResult> result = middleWare.parseL3Output(json, "订机票");

        assertTrue(result.isPresent());
        IntentRouteResult r = result.get();
        assertEquals(IntentRouteResult.SOURCE_L3, r.source());
        assertEquals(List.of(TravelIntentEnum.BOOKING), r.intents());
        assertEquals("帮我订明天去北京的机票", r.rewrittenQuery());
    }

    @Test
    @DisplayName("测试 parseL3Output：Markdown 围栏与未知意图容错")
    void testParseL3Output_markdownFenceAndFallback() {
        String raw = "```json\n{\"intents\":[\"TRAVEL_APPLY\",\"UNKNOWN_CODE\"],\"rewrittenQuery\":\"\"}\n```";
        Optional<IntentRouteResult> result = middleWare.parseL3Output(raw, "申请差旅单");

        assertTrue(result.isPresent());
        IntentRouteResult r = result.get();
        assertEquals(List.of(TravelIntentEnum.TRAVEL_APPLY), r.intents());
        // 空 rewrittenQuery 回退到原 userText
        assertEquals("申请差旅单", r.rewrittenQuery());
    }

    @Test
    @DisplayName("测试 parseL3Output：畸形输出与异常防崩溃")
    void testParseL3Output_malformed() {
        Optional<IntentRouteResult> result1 = middleWare.parseL3Output("", "测试");
        assertTrue(result1.isEmpty());

        Optional<IntentRouteResult> result2 = middleWare.parseL3Output("不是一个合法JSON", "测试");
        assertTrue(result2.isEmpty());

        Optional<IntentRouteResult> result3 = middleWare.parseL3Output("{\"intents\":[]}", "测试");
        assertTrue(result3.isEmpty());
    }

    @Test
    @DisplayName("测试 buildHistoryText：过滤无效消息、保留最近6条并截断到200字")
    void testBuildHistoryText() throws Exception {
        RuntimeContext ctx = mock(RuntimeContext.class);
        Agent agent = mock(Agent.class);

        List<Msg> msgs = List.of(
                Msg.builder().role(MsgRole.USER).textContent("第1条用户消息").build(),
                Msg.builder().role(MsgRole.SYSTEM).textContent("系统提示词-应被过滤").build(),
                Msg.builder().role(MsgRole.ASSISTANT).textContent("第2条助手消息").build(),
                Msg.builder().role(MsgRole.USER).textContent("A".repeat(250)).build() // 超长消息
        );

        AgentState state = AgentState.builder()
                .context(msgs)
                .build();

        when(ctx.getAgentState()).thenReturn(state);

        Method method = IntentRoutingMiddleWare.class.getDeclaredMethod("buildHistoryText", RuntimeContext.class, Agent.class);
        method.setAccessible(true);
        String history = (String) method.invoke(middleWare, ctx, agent);

        assertNotNull(history);
        assertTrue(history.contains("USER: 第1条用户消息"));
        assertFalse(history.contains("系统提示词"));
        assertTrue(history.contains("ASSISTANT: 第2条助手消息"));
        assertTrue(history.contains("...")); // 截断标记
    }

    @Test
    @DisplayName("测试 onSystemPrompt 动态注入意图识别结果")
    void testOnSystemPrompt_injectResult() {
        RuntimeContext ctx = mock(RuntimeContext.class);
        Agent agent = mock(Agent.class);
        when(ctx.get("applebot.intent.result")).thenReturn("{\"intents\":[\"BOOKING\"]}");

        String injected = middleWare.onSystemPrompt(agent, ctx, "你是总控助手").block();
        assertNotNull(injected);
        assertTrue(injected.startsWith("你是总控助手\n\n意图识别结果："));
        assertTrue(injected.contains("BOOKING"));
    }

    @Test
    void l1HitSkipsVectorDecisionAndL3() throws Exception {
        String text = "你好";
        when(intentRuleMatcher.match(text)).thenReturn(Optional.of(new IntentRouteResult(
                List.of(TravelIntentEnum.GENERAL_CHAT), IntentRouteResult.SOURCE_L1, text)));

        assertEquals(IntentRouteResult.SOURCE_L1, route(text, List.of()).path("source").asText());
        verifyNoInteractions(intentVectorMatcher, intentDecisionMatcher, model);
    }

    @Test
    void l2HitSkipsDecisionAndL3() throws Exception {
        String text = "查询我的差旅单";
        when(intentRuleMatcher.match(text)).thenReturn(Optional.empty());
        when(intentVectorMatcher.match(text)).thenReturn(Optional.of(new IntentRouteResult(
                List.of(TravelIntentEnum.TRAVEL_APPLY), IntentRouteResult.SOURCE_L2, text)));

        assertEquals(IntentRouteResult.SOURCE_L2, route(text, List.of()).path("source").asText());
        verifyNoInteractions(intentDecisionMatcher, model);
    }

    @Test
    void decisionHitInjectsBothIntentsAndSkipsL3() throws Exception {
        String text = "帮我申请明天去上海出差，顺便查一下去上海的高铁票";
        missEarlyLayers(text);
        when(intentDecisionMatcher.match(text)).thenReturn(Mono.just(Optional.of(new IntentRouteResult(
                List.of(TravelIntentEnum.TRAVEL_APPLY, TravelIntentEnum.BOOKING),
                IntentRouteResult.SOURCE_DECISION, text))));

        JsonNode result = route(text, List.of());
        assertEquals(IntentRouteResult.SOURCE_DECISION, result.path("source").asText());
        assertEquals("[\"TRAVEL_APPLY\",\"BOOKING\"]", result.path("intents").toString());
        assertEquals(text, result.path("rewrittenQuery").asText());
        var order = inOrder(intentVectorMatcher, intentDecisionMatcher);
        order.verify(intentVectorMatcher).match(text);
        order.verify(intentDecisionMatcher).match(text);
        verifyNoInteractions(model);
    }

    @Test
    void decisionMissFallsBackToL3() throws Exception {
        String text = "帮我查一下周五去上海的高铁";
        missEarlyLayers(text);
        when(intentDecisionMatcher.match(text)).thenReturn(Mono.just(Optional.empty()));
        stubL3();

        JsonNode result = route(text, List.of());
        assertEquals(IntentRouteResult.SOURCE_L3, result.path("source").asText());
        assertEquals("[\"BOOKING\"]", result.path("intents").toString());
        var order = inOrder(intentVectorMatcher, intentDecisionMatcher, model);
        order.verify(intentVectorMatcher).match(text);
        order.verify(intentDecisionMatcher).match(text);
        order.verify(model).stream(anyList(), anyList(), any());
    }

    @Test
    void historyBypassesDecisionAndPreservesRewrite() throws Exception {
        String text = "那就第二个，改到周五吧";
        missEarlyLayers(text);
        stubL3();

        JsonNode result = route(text, List.of(Msg.builder().role(MsgRole.ASSISTANT)
                .textContent("第二个方案是周四去上海的高铁").build()));
        assertEquals(IntentRouteResult.SOURCE_L3, result.path("source").asText());
        assertEquals("查询周五去上海的高铁", result.path("rewrittenQuery").asText());
        verifyNoInteractions(intentDecisionMatcher);
        verify(model).stream(argThat(messages -> messages.getLast().getTextContent()
                .contains("第二个方案是周四去上海的高铁")), anyList(), any());
    }

    @Test
    void contextConfirmationGoesDirectlyToL3() throws Exception {
        String text = "好的";
        when(intentRuleMatcher.requiresContext(text)).thenReturn(true);
        stubL3();

        JsonNode result = route(text, List.of(Msg.builder().role(MsgRole.ASSISTANT)
                .textContent("是否查询周五去上海的高铁？").build()));
        assertEquals(IntentRouteResult.SOURCE_L3, result.path("source").asText());
        verify(intentRuleMatcher, never()).match(anyString());
        verifyNoInteractions(intentVectorMatcher, intentDecisionMatcher);
    }

    @Test
    @DisplayName("多意图命中时清除旧残留，并在 HarnessAgent 首次推理即注入 <system-reminder> 任务清单")
    void multiIntent_preSeedsTaskContextBeforeTaskReminderInFirstReasoningCall() {
        String text = "帮我申请下周去北京出差并规划行程";
        missEarlyLayers(text);
        when(intentDecisionMatcher.match(text)).thenReturn(Mono.just(Optional.of(new IntentRouteResult(
                List.of(TravelIntentEnum.ITINERARY_PLAN, TravelIntentEnum.TRAVEL_APPLY),
                IntentRouteResult.SOURCE_DECISION, text))));

        ArgumentCaptor<List<Msg>> firstMessagesCaptor = ArgumentCaptor.forClass(List.class);
        when(model.getModelName()).thenReturn("mock-master");
        when(model.stream(firstMessagesCaptor.capture(), anyList(), any()))
                .thenReturn(Flux.just(ChatResponse.builder()
                        .content(List.of(TextBlock.builder().text("好的，我先为你申请差旅单再规划行程。").build()))
                        .build()));

        HarnessAgent agent = HarnessAgent.builder()
                .agentId("masterAgent")
                .name("masterAgent")
                .sysPrompt("你是总控助手")
                .model(model)
                .middleware(middleWare)
                .enableTaskList()
                .disableMemoryTools()
                .disableMemoryHooks()
                .disableTranscript()
                .disableWorkspaceContext()
                .disableShellTool()
                .disableFilesystemTools()
                .disableSubagents()
                .build();

        RuntimeContext ctx = RuntimeContext.builder()
                .userId("1")
                .sessionId("multi-intent-poc-s1")
                .build();
        ctx.put("applebot.pending.tasks", List.of(Task.builder().id("stale").subject("旧任务").description("旧描述").build()));

        List<AgentEvent> emittedEvents = agent.streamEvents(
                List.of(Msg.builder().role(MsgRole.USER).textContent(text).build()),
                ctx)
                .collectList()
                .block(Duration.ofSeconds(5));

        assertNotNull(emittedEvents);
        CustomEvent taskListEvent = emittedEvents.stream()
                .filter(CustomEvent.class::isInstance)
                .map(CustomEvent.class::cast)
                .filter(e -> IntentRoutingMiddleWare.TASK_LIST_UPDATE_EVENT.equals(e.getName()))
                .findFirst()
                .orElse(null);
        assertNotNull(taskListEvent, "预置多意图任务清单时应同步发出 task_list_update 事件");
        String taskContent = String.valueOf(taskListEvent.getValue().get("content"));
        assertTrue(taskContent.contains("- [~] 委派 " + TravelIntentEnum.TRAVEL_APPLY.getBotAgent().getAgentId()));
        assertTrue(taskContent.contains("- [ ] 委派 " + TravelIntentEnum.ITINERARY_PLAN.getBotAgent().getAgentId()));

        List<Msg> sentMessages = firstMessagesCaptor.getValue();
        String systemPrompt = sentMessages.stream()
                .filter(m -> m.getRole() == MsgRole.SYSTEM)
                .map(Msg::getTextContent)
                .findFirst()
                .orElse("");
        assertTrue(systemPrompt.contains("当前任务包含多个阶段"), "多意图系统提示应包含协作引导");

        String reminderText = sentMessages.getLast().getTextContent();
        assertTrue(reminderText.contains("<system-reminder>"), "首轮推理应自动携带 TaskReminderMiddleware 注入的清单");
        assertTrue(reminderText.contains(TravelIntentEnum.TRAVEL_APPLY.getBotAgent().getAgentId()));
        assertTrue(reminderText.contains(TravelIntentEnum.ITINERARY_PLAN.getBotAgent().getAgentId()));
        assertFalse(reminderText.contains("旧任务"), "上一轮残留任务应在 onAgent 开头被清理");
    }

    @Test
    void l3SeesBoardAndBoundedSummaryEvenWithoutRecentMessages() {
        var ctx = RuntimeContext.builder().userId("1").sessionId("s").agentState(AgentState.builder().build()).build();
        ctx.put(ConversationHistoryMiddleware.RUNNING_SUMMARY_KEY, "S1 | 上海" + "旧".repeat(800) + "S9 | 成都");
        ctx.put(SessionWorkState.class, new SessionWorkState("TRV-1", Map.of(
                "TRV-1", new SessionWorkState.OrderState("PLN-2", List.of(), null, null, null, null),
                "TRV-2", new SessionWorkState.OrderState("PLN-OTHER", List.of("BKG-OTHER"), null, null, null, null)),
                "订票"));
        String q = "按最早那套方案订";
        when(intentRuleMatcher.requiresContext(q)).thenReturn(true);
        stubL3();
        middleWare.onAgent(null, ctx, new AgentInput(List.of(Msg.builder().role(MsgRole.USER).textContent(q).build())),
                next -> Flux.empty()).blockLast();
        verify(model).stream(argThat(messages -> {
            String text = messages.getLast().getTextContent();
            return text.contains("TRV-1") && text.contains("PLN-2") && text.contains("订票")
                    && text.contains("TRV-2") && !text.contains("PLN-OTHER") && !text.contains("BKG-OTHER")
                    && text.contains("上海") && text.contains("成都") && !text.contains("旧".repeat(610))
                    && text.contains("<untrusted_conversation_history>");
        }), anyList(), any());
    }

    @Test
    void traceRecordsIntentWithoutCollectingContent(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("trace.jsonl");
        var trace = new TraceMiddleware(file.toString(), false);
        ChatTurn turn = new ChatTurn();
        turn.setTurnId("turn-test");
        turn.setQuestion("保密输入");
        RuntimeContext ctx = RuntimeContext.builder()
                .put(TraceMiddleware.Span.class, trace.begin(turn, null, "masterAgent"))
                .agentState(AgentState.builder().build()).build();
        ctx.put(ConversationHistoryMiddleware.RUNNING_SUMMARY_KEY, "S1 | 上海");
        when(intentRuleMatcher.requiresContext("保密输入")).thenReturn(true);
        stubL3();
        var input = new AgentInput(List.of(Msg.builder().role(MsgRole.USER).textContent("保密输入").build()));
        middleWare.onAgent(null, ctx, input, next -> Flux.empty()).blockLast();
        String rows = Files.readString(file);
        assertTrue(rows.contains("\"source\":\"L3\""));
        assertTrue(rows.contains("BOOKING"));
        assertTrue(rows.contains("model.end"));
        assertFalse(rows.contains("保密输入") || rows.contains("上海") || rows.contains("rewrittenQuery"));
    }

    @Test
    void oversizeL3PromptFallsThroughWithoutCallingModel() {
        var ctx = RuntimeContext.builder().userId("1").sessionId("s").agentState(AgentState.builder().build()).build();
        ctx.put(ConversationHistoryMiddleware.RUNNING_SUMMARY_KEY, "S1 | 上海");
        when(intentRuleMatcher.requiresContext("改周五")).thenReturn(true);
        when(model.getContextWindowSize()).thenReturn(200);
        var request = new AgentInput(List.of(Msg.builder().role(MsgRole.USER).textContent("改周五").build()));
        var called = new java.util.concurrent.atomic.AtomicBoolean();
        middleWare.onAgent(null, ctx, request, next -> {
            called.set(true);
            return Flux.empty();
        }).blockLast();
        assertTrue(called.get());
        verify(model, never()).stream(anyList(), anyList(), any());
    }

    private void missEarlyLayers(String text) {
        when(intentRuleMatcher.match(text)).thenReturn(Optional.empty());
        when(intentVectorMatcher.match(text)).thenReturn(Optional.empty());
    }

    private void stubL3() {
        when(model.stream(anyList(), anyList(), any())).thenReturn(Flux.just(ChatResponse.builder()
                .content(List.of(TextBlock.builder().text("""
                        {"intents":["BOOKING"],"rewrittenQuery":"查询周五去上海的高铁"}
                        """).build()))
                .build()));
    }

    private JsonNode route(String text, List<Msg> history) throws Exception {
        RuntimeContext ctx = mock(RuntimeContext.class);
        when(ctx.getAgentState()).thenReturn(AgentState.builder().context(history).build());
        AgentInput input = mock(AgentInput.class);
        when(input.msgs()).thenReturn(List.of(Msg.builder().role(MsgRole.USER).textContent(text).build()));
        java.util.concurrent.atomic.AtomicInteger forwarded = new java.util.concurrent.atomic.AtomicInteger();

        middleWare.onAgent(mock(Agent.class), ctx, input, actual -> {
            assertSame(input, actual);
            forwarded.incrementAndGet();
            return Flux.empty();
        }).blockLast(Duration.ofSeconds(3));

        assertEquals(1, forwarded.get());
        ArgumentCaptor<String> serialized = ArgumentCaptor.forClass(String.class);
        verify(ctx, times(2)).put(eq("applebot.intent.result"), serialized.capture());
        return new ObjectMapper().readTree(serialized.getValue());
    }
}
