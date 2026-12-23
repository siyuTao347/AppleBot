package com.example.AppleBot.tools.middleware.travelHook;

import com.example.AppleBot.config.ConversationProperties;
import com.example.AppleBot.conversation.ContextBudgetMiddleware;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.MiddlewareChain;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.AgentState;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.redisson.api.RAtomicLong;
import org.redisson.api.RBucket;
import org.redisson.api.RRateLimiter;
import org.redisson.api.RateIntervalUnit;
import org.redisson.api.RateType;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class StaysQueryGuardMiddlewareTest {

    private static final Duration TEST_TIMEOUT = Duration.ofSeconds(5);
    private static final ZoneId CHINA_ZONE = ZoneId.of("Asia/Shanghai");

    @Mock
    private RedissonClient redissonClient;
    @Mock
    private Agent agent;
    @Mock
    private Function<ActingInput, Flux<AgentEvent>> actingNext;
    @Mock
    private Function<ReasoningInput, Flux<AgentEvent>> reasoningNext;

    private StaysQueryGuardMiddleware middleware;
    private RuntimeContext context;

    @BeforeEach
    void setUp() {
        middleware = new StaysQueryGuardMiddleware(redissonClient);
        AgentState state = AgentState.builder().sessionId("stays-session").build();
        context = RuntimeContext.builder()
                .userId("1")
                .sessionId("stays-session")
                .agentState(state)
                .build();
    }

    @Test
    @DisplayName("非酒店 MCP 工具直接放行，不触发 Redis 访问")
    void nonStaysTools_passThroughWithoutRedis() {
        ToolUseBlock bookCall = new ToolUseBlock("b1", "book_travel_tool", Map.of());
        ToolUseBlock flightCall = new ToolUseBlock("f1", "search_flights", Map.of());
        when(actingNext.apply(any())).thenReturn(Flux.empty());

        middleware.onActing(agent, context, new ActingInput(List.of(bookCall, flightCall)), actingNext)
                .collectList()
                .block(TEST_TIMEOUT);

        verify(actingNext).apply(any());
        verifyNoInteractions(redissonClient);
    }

    @Test
    @DisplayName("规则 1：单轮并发膨胀拦截，仅放行首个合法酒店查询并保留非酒店工具")
    @SuppressWarnings("unchecked")
    void singleTurnConcurrencyExpansion_allowsOnlyFirstStaysCall() {
        when(agent.getName()).thenReturn("bookingAgent");
        RBucket<Object> dedupeBucket = mock(RBucket.class);
        RRateLimiter rateLimiter = mock(RRateLimiter.class);
        when(redissonClient.getBucket(anyString(), eq(StringCodec.INSTANCE))).thenReturn(dedupeBucket);
        when(dedupeBucket.setIfAbsent("1", Duration.ofSeconds(30))).thenReturn(true);
        when(redissonClient.getRateLimiter("applebot:mcp:stays:rate:global")).thenReturn(rateLimiter);
        when(rateLimiter.tryAcquire()).thenReturn(true);
        when(actingNext.apply(any())).thenReturn(Flux.empty());

        LocalDate today = LocalDate.now(CHINA_ZONE);
        ToolUseBlock nonStays = new ToolUseBlock("b1", "book_travel_tool", Map.of());
        ToolUseBlock firstHotel = new ToolUseBlock("s1", "search_hotels",
                Map.of("query", "上海静安", "currency", "CNY",
                        "check_in", today.plusDays(2).toString(),
                        "check_out", today.plusDays(4).toString()));
        ToolUseBlock secondHotel = new ToolUseBlock("s2", "get_hotel_details",
                Map.of("entity_key", "hotel-1", "currency", "CNY",
                        "check_in", today.plusDays(2).toString(),
                        "check_out", today.plusDays(4).toString()));

        List<AgentEvent> events = middleware.onActing(
                agent, context, new ActingInput(List.of(nonStays, firstHotel, secondHotel)), actingNext)
                .collectList()
                .block(TEST_TIMEOUT);

        long deniedCount = events.stream()
                .filter(ToolResultEndEvent.class::isInstance)
                .map(ToolResultEndEvent.class::cast)
                .filter(e -> e.getState() == ToolResultState.DENIED)
                .count();
        assertEquals(1, deniedCount);

        ArgumentCaptor<ActingInput> captor = ArgumentCaptor.forClass(ActingInput.class);
        verify(actingNext).apply(captor.capture());
        assertEquals(List.of("book_travel_tool", "search_hotels"),
                captor.getValue().toolCalls().stream().map(ToolUseBlock::getName).toList());
        verify(rateLimiter, times(1)).tryAcquire();
    }

    @Test
    @DisplayName("规则 2：必填字段、日期成对/顺序、远期窗口及 max_hotels 超限会被拦截，且不触达 Redis")
    void invalidParams_areRejectedWithoutRedis() {
        when(agent.getName()).thenReturn("bookingAgent");
        LocalDate today = LocalDate.now(CHINA_ZONE);
        String validIn = today.plusDays(2).toString();
        String validOut = today.plusDays(4).toString();

        List<ToolUseBlock> badCalls = List.of(
                new ToolUseBlock("p1", "search_hotels",
                        Map.of("query", "  ", "currency", "CNY")),
                new ToolUseBlock("p2", "search_hotels",
                        Map.of("query", "上海", "currency", "CNY", "check_in", validIn)),
                new ToolUseBlock("p3", "search_hotels",
                        Map.of("query", "上海", "currency", "CNY",
                                "check_in", validIn, "check_out", validIn)),
                new ToolUseBlock("p4", "search_hotels",
                        Map.of("query", "上海", "currency", "CNY",
                                "check_in", today.minusDays(1).toString(), "check_out", validOut)),
                new ToolUseBlock("p5", "search_hotels",
                        Map.of("query", "上海", "currency", "CNY",
                                "check_in", validIn, "check_out", today.plusDays(331).toString())),
                new ToolUseBlock("p6", "get_hotel_details",
                        Map.of("entity_key", "", "currency", "CNY",
                                "check_in", validIn, "check_out", validOut)),
                new ToolUseBlock("p7", "get_hotel_details",
                        Map.of("entity_key", "hotel-1", "currency", "CNY")),
                new ToolUseBlock("p8", "search_hotels_with_details",
                        Map.of("query", "北京", "currency", "CNY",
                                "check_in", validIn, "check_out", validOut, "max_hotels", 5))
        );

        for (ToolUseBlock badCall : badCalls) {
            List<AgentEvent> events = middleware.onActing(
                    agent, context, new ActingInput(List.of(badCall)), actingNext)
                    .collectList()
                    .block(TEST_TIMEOUT);
            assertTrue(events.stream()
                    .anyMatch(e -> e instanceof ToolResultEndEvent end && end.getState() == ToolResultState.DENIED),
                    "应拦截非法参数调用: " + badCall.getId());
        }

        verifyNoInteractions(actingNext);
        verifyNoInteractions(redissonClient);
    }

    @Test
    @DisplayName("search_hotels 省略日期查询弹性房价且 currency=CNY 时正常放行")
    @SuppressWarnings("unchecked")
    void searchHotels_flexibleDatesWithoutCheckInOut_passesThrough() {
        RBucket<Object> dedupeBucket = mock(RBucket.class);
        RRateLimiter rateLimiter = mock(RRateLimiter.class);
        when(redissonClient.getBucket(anyString(), eq(StringCodec.INSTANCE))).thenReturn(dedupeBucket);
        when(dedupeBucket.setIfAbsent("1", Duration.ofSeconds(30))).thenReturn(true);
        when(redissonClient.getRateLimiter("applebot:mcp:stays:rate:global")).thenReturn(rateLimiter);
        when(rateLimiter.tryAcquire()).thenReturn(true);
        when(actingNext.apply(any())).thenReturn(Flux.empty());

        ToolUseBlock flexCall = new ToolUseBlock("flex1", "search_hotels",
                Map.of("query", "hotels in Shanghai", "currency", "cny", "property_type", "hotels"));

        middleware.onActing(agent, context, new ActingInput(List.of(flexCall)), actingNext)
                .collectList()
                .block(TEST_TIMEOUT);

        verify(actingNext).apply(any());
    }

    @Test
    @DisplayName("规则 3：缺失 currency（默认 USD）、非 CNY 币种及度假短租 VACATION_RENTALS 会被差标拦截")
    void policyViolations_areRejectedWithoutRedis() {
        when(agent.getName()).thenReturn("bookingAgent");
        LocalDate today = LocalDate.now(CHINA_ZONE);
        String validIn = today.plusDays(3).toString();
        String validOut = today.plusDays(5).toString();

        List<ToolUseBlock> violations = List.of(
                new ToolUseBlock("c1", "search_hotels",
                        Map.of("query", "上海")),
                new ToolUseBlock("c2", "search_hotels",
                        Map.of("query", "上海", "currency", "USD")),
                new ToolUseBlock("c3", "search_hotels_with_details",
                        Map.of("query", "北京", "currency", "CNY",
                                "check_in", validIn, "check_out", validOut,
                                "max_hotels", 3, "property_type", "VACATION_RENTALS")),
                new ToolUseBlock("c4", "search_hotels",
                        Map.of("query", "广州", "currency", "CNY", "property_type", "HOSTEL"))
        );

        for (ToolUseBlock call : violations) {
            List<AgentEvent> events = middleware.onActing(
                    agent, context, new ActingInput(List.of(call)), actingNext)
                    .collectList()
                    .block(TEST_TIMEOUT);
            assertTrue(events.stream()
                    .anyMatch(e -> e instanceof ToolResultEndEvent end && end.getState() == ToolResultState.DENIED),
                    "应拦截违规差标调用: " + call.getId());
        }

        verifyNoInteractions(actingNext);
        verifyNoInteractions(redissonClient);
    }

    @Test
    @DisplayName("规则 4a：同会话规范化同参 30 秒内触发 Redis 防抖，且不消耗全局限流令牌")
    @SuppressWarnings("unchecked")
    void duplicateQueryWithinWindow_isRejectedWithoutConsumingRateLimit() {
        when(agent.getName()).thenReturn("bookingAgent");
        RBucket<Object> dedupeBucket = mock(RBucket.class);
        RRateLimiter rateLimiter = mock(RRateLimiter.class);
        when(redissonClient.getBucket(anyString(), eq(StringCodec.INSTANCE))).thenReturn(dedupeBucket);
        when(dedupeBucket.setIfAbsent("1", Duration.ofSeconds(30))).thenReturn(true, false, true);
        when(redissonClient.getRateLimiter("applebot:mcp:stays:rate:global")).thenReturn(rateLimiter);
        when(rateLimiter.tryAcquire()).thenReturn(true);
        when(actingNext.apply(any())).thenReturn(Flux.empty());

        ToolUseBlock first = new ToolUseBlock("d1", "search_hotels",
                Map.of("query", "上海", "currency", "cny", "property_type", "hotels"));
        ToolUseBlock duplicate = new ToolUseBlock("d2", "search_hotels",
                Map.of("query", " 上海 ", "currency", "CNY", "property_type", "HOTELS"));
        ToolUseBlock filtered = new ToolUseBlock("d3", "search_hotels",
                Map.of("query", "上海", "currency", "CNY", "price_max", 700));

        middleware.onActing(agent, context, new ActingInput(List.of(first)), actingNext)
                .collectList().block(TEST_TIMEOUT);

        List<AgentEvent> secondEvents = middleware.onActing(
                agent, context, new ActingInput(List.of(duplicate)), actingNext)
                .collectList().block(TEST_TIMEOUT);
        assertTrue(secondEvents.stream()
                .anyMatch(e -> e instanceof ToolResultEndEvent end && end.getState() == ToolResultState.DENIED));

        middleware.onActing(agent, context, new ActingInput(List.of(filtered)), actingNext)
                .collectList().block(TEST_TIMEOUT);

        verify(actingNext, times(2)).apply(any());
        verify(rateLimiter, times(2)).tryAcquire();

        ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
        verify(redissonClient, times(3)).getBucket(keyCaptor.capture(), eq(StringCodec.INSTANCE));
        List<String> keys = keyCaptor.getAllValues();
        assertTrue(keys.get(0).startsWith("applebot:mcp:stays:dedupe:1:stays-session:search_hotels:"));
        assertEquals(keys.get(0), keys.get(1));
        assertNotEquals(keys.get(0), keys.get(2));
    }

    @Test
    @DisplayName("规则 4b：触发 Redis 全局限流时拒绝调用")
    @SuppressWarnings("unchecked")
    void globalRateLimitExceeded_isRejected() {
        when(agent.getName()).thenReturn("bookingAgent");
        RBucket<Object> dedupeBucket = mock(RBucket.class);
        RRateLimiter rateLimiter = mock(RRateLimiter.class);
        when(redissonClient.getBucket(anyString(), eq(StringCodec.INSTANCE))).thenReturn(dedupeBucket);
        when(dedupeBucket.setIfAbsent("1", Duration.ofSeconds(30))).thenReturn(true);
        when(redissonClient.getRateLimiter("applebot:mcp:stays:rate:global")).thenReturn(rateLimiter);
        when(rateLimiter.tryAcquire()).thenReturn(false);

        ToolUseBlock call = new ToolUseBlock("r1", "search_hotels",
                Map.of("query", "上海", "currency", "CNY"));

        List<AgentEvent> events = middleware.onActing(
                agent, context, new ActingInput(List.of(call)), actingNext)
                .collectList()
                .block(TEST_TIMEOUT);

        verify(rateLimiter).trySetRate(RateType.OVERALL, 20L, 1L, RateIntervalUnit.MINUTES);
        verify(actingNext, never()).apply(any());
        assertTrue(events.stream()
                .anyMatch(e -> e instanceof ToolResultEndEvent end && end.getState() == ToolResultState.DENIED));
    }

    @Test
    @DisplayName("规则 4c：连续失败达到阈值写 Redis 熔断标记，并在 onReasoning 仅摘除酒店工具")
    @SuppressWarnings("unchecked")
    void consecutiveErrors_tripDistributedCircuitBreaker() {
        RBucket<Object> dedupeBucket = mock(RBucket.class);
        RRateLimiter rateLimiter = mock(RRateLimiter.class);
        RAtomicLong failCounter = mock(RAtomicLong.class);
        RBucket<Object> circuitBucket = mock(RBucket.class);
        when(redissonClient.getBucket(anyString(), eq(StringCodec.INSTANCE))).thenReturn(dedupeBucket);
        when(dedupeBucket.setIfAbsent("1", Duration.ofSeconds(30))).thenReturn(true);
        when(redissonClient.getRateLimiter("applebot:mcp:stays:rate:global")).thenReturn(rateLimiter);
        when(rateLimiter.tryAcquire()).thenReturn(true);
        when(redissonClient.getAtomicLong("applebot:mcp:stays:cb:failures")).thenReturn(failCounter);
        when(redissonClient.getBucket("applebot:mcp:stays:cb:open", StringCodec.INSTANCE)).thenReturn(circuitBucket);
        when(failCounter.incrementAndGet()).thenReturn(3L);

        ToolUseBlock call = new ToolUseBlock("cb1", "search_hotels",
                Map.of("query", "上海", "currency", "CNY"));
        ToolResultEndEvent errorEnd = new ToolResultEndEvent("r1", "cb1", "search_hotels", ToolResultState.ERROR);
        when(actingNext.apply(any())).thenReturn(Flux.just(errorEnd));

        middleware.onActing(agent, context, new ActingInput(List.of(call)), actingNext)
                .collectList()
                .block(TEST_TIMEOUT);

        verify(circuitBucket, timeout(2000)).set("1", Duration.ofSeconds(60));
        verify(failCounter, timeout(2000)).delete();

        when(circuitBucket.isExists()).thenReturn(true);
        when(reasoningNext.apply(any())).thenReturn(Flux.empty());
        ToolSchema staysSearch = ToolSchema.builder().name("search_hotels").description("stays").build();
        ToolSchema staysDetail = ToolSchema.builder().name("get_hotel_details").description("stays").build();
        ToolSchema staysCombo = ToolSchema.builder().name("search_hotels_with_details").description("stays").build();
        ToolSchema flightTool = ToolSchema.builder().name("search_flights").description("fli").build();
        ToolSchema bookTool = ToolSchema.builder().name("book_travel_tool").description("book").build();
        ReasoningInput reasoningInput = new ReasoningInput(
                List.of(),
                List.of(staysSearch, staysDetail, staysCombo, flightTool, bookTool),
                GenerateOptions.builder().build());

        middleware.onReasoning(agent, context, reasoningInput, reasoningNext)
                .collectList()
                .block(TEST_TIMEOUT);

        ArgumentCaptor<ReasoningInput> captor = ArgumentCaptor.forClass(ReasoningInput.class);
        verify(reasoningNext).apply(captor.capture());
        assertEquals(List.of("search_flights", "book_travel_tool"),
                captor.getValue().tools().stream().map(ToolSchema::getName).toList());
    }

    @Test
    @DisplayName("规则 4d：stays-mcp 返回 HTTP 429 软错误且 state=SUCCESS 时同样计入失败并触发熔断")
    @SuppressWarnings("unchecked")
    void softFailurePayload_http429WithSuccessState_tripsCircuitBreaker() {
        RBucket<Object> dedupeBucket = mock(RBucket.class);
        RRateLimiter rateLimiter = mock(RRateLimiter.class);
        RAtomicLong failCounter = mock(RAtomicLong.class);
        RBucket<Object> circuitBucket = mock(RBucket.class);
        when(redissonClient.getBucket(anyString(), eq(StringCodec.INSTANCE))).thenReturn(dedupeBucket);
        when(dedupeBucket.setIfAbsent("1", Duration.ofSeconds(30))).thenReturn(true);
        when(redissonClient.getRateLimiter("applebot:mcp:stays:rate:global")).thenReturn(rateLimiter);
        when(rateLimiter.tryAcquire()).thenReturn(true);
        when(redissonClient.getAtomicLong("applebot:mcp:stays:cb:failures")).thenReturn(failCounter);
        when(redissonClient.getBucket("applebot:mcp:stays:cb:open", StringCodec.INSTANCE)).thenReturn(circuitBucket);
        when(failCounter.incrementAndGet()).thenReturn(3L);

        ToolUseBlock call = new ToolUseBlock("soft1", "get_hotel_details",
                Map.of("entity_key", "hotel-1", "currency", "CNY",
                        "check_in", LocalDate.now(CHINA_ZONE).plusDays(2).toString(),
                        "check_out", LocalDate.now(CHINA_ZONE).plusDays(4).toString()));
        ToolResultTextDeltaEvent delta = new ToolResultTextDeltaEvent(
                "r2", "soft1", "get_hotel_details",
                "{\"success\":false,\"error\":\"TransientBatchExecuteError: HTTP 429 from endpoint\",\"hotel\":null}");
        ToolResultEndEvent softSuccessEnd = new ToolResultEndEvent(
                "r2", "soft1", "get_hotel_details", ToolResultState.SUCCESS);
        when(actingNext.apply(any())).thenReturn(Flux.just(delta, softSuccessEnd));

        middleware.onActing(agent, context, new ActingInput(List.of(call)), actingNext)
                .collectList()
                .block(TEST_TIMEOUT);

        verify(circuitBucket, timeout(2000)).set("1", Duration.ofSeconds(60));
        verify(failCounter, timeout(2000)).delete();
    }

    @Test
    @DisplayName("规则 5：MCP 结果由 ContextBudgetMiddleware(350) 截断并由 PromptInjectionGuard(300) 完整包裹，StaysGuard(10) 不破坏闭合标签")
    void mcpResult_keepsClosingUntrustedTagAcrossBudgetGuardAndStaysChain() {
        RBucket<Object> circuitBucket = mock(RBucket.class);
        when(redissonClient.getBucket("applebot:mcp:stays:cb:open", StringCodec.INSTANCE)).thenReturn(circuitBucket);
        when(circuitBucket.isExists()).thenReturn(false);
        when(reasoningNext.apply(any())).thenReturn(Flux.empty());

        String borderlineMcpJson = "h".repeat(15_980);
        String oversizedMcpJson = "{\"hotels\":[" + "\"item\",".repeat(5_000) + "]}";
        Msg borderlineMsg = Msg.builder()
                .role(MsgRole.TOOL)
                .content(new ToolResultBlock("t1", "search_hotels",
                        List.of(TextBlock.builder().text(borderlineMcpJson).build())))
                .build();
        Msg oversizedMsg = Msg.builder()
                .role(MsgRole.TOOL)
                .content(new ToolResultBlock("t2", "search_hotels",
                        List.of(TextBlock.builder().text(oversizedMcpJson).build())))
                .build();

        AgentState state = context.getAgentState();
        state.contextMutable().add(borderlineMsg);
        state.contextMutable().add(oversizedMsg);
        ReasoningInput input = new ReasoningInput(
                List.of(borderlineMsg, oversizedMsg),
                List.of(ToolSchema.builder().name("search_hotels").description("stays").build()),
                GenerateOptions.builder().build());

        ConversationProperties properties = new ConversationProperties();
        properties.setMaxInputTokens(65_536); // toolChars=32_000，使最新 16K 与较早 15_980 均在累计预算内，重点验证临界包裹不被二次截断
        var chain = MiddlewareChain.build(
                List.of(new ContextBudgetMiddleware(mock(Model.class), properties),
                        new PromptInjectionGuardMiddleware(),
                        middleware),
                agent,
                context,
                (mw, a, c, in, nxt) -> mw.onReasoning(a, c, in, nxt),
                reasoningNext);
        chain.apply(input).collectList().block(TEST_TIMEOUT);

        ArgumentCaptor<ReasoningInput> captor = ArgumentCaptor.forClass(ReasoningInput.class);
        verify(reasoningNext).apply(captor.capture());

        String sentBorderline = ((TextBlock) captor.getValue().messages().get(0)
                .getFirstContentBlock(ToolResultBlock.class).getOutput().get(0)).getText();
        String sentOversized = ((TextBlock) captor.getValue().messages().get(1)
                .getFirstContentBlock(ToolResultBlock.class).getOutput().get(0)).getText();

        assertTrue(sentBorderline.startsWith("<untrusted_tool_output tool=\"search_hotels\">\n"));
        assertTrue(sentBorderline.endsWith("\n</untrusted_tool_output>"),
                "临界长度 MCP 结果经包裹超过 16K 后不得被低优先级中间件砍断闭合标签");
        assertTrue(sentBorderline.contains(borderlineMcpJson));

        assertTrue(sentOversized.startsWith("<untrusted_tool_output tool=\"search_hotels\">\n"));
        assertTrue(sentOversized.endsWith("\n</untrusted_tool_output>"));
        assertTrue(sentOversized.contains("工具结果已截断"));
        assertTrue(sentOversized.length() <= 16_200);
    }
}
