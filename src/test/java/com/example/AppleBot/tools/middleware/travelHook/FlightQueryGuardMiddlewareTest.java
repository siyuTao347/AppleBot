package com.example.AppleBot.tools.middleware.travelHook;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.model.GenerateOptions;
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
class FlightQueryGuardMiddlewareTest {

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

    private FlightQueryGuardMiddleware middleware;
    private RuntimeContext context;

    @BeforeEach
    void setUp() {
        middleware = new FlightQueryGuardMiddleware(redissonClient);
        AgentState state = AgentState.builder().sessionId("flight-session").build();
        context = RuntimeContext.builder()
                .userId("1")
                .sessionId("flight-session")
                .agentState(state)
                .build();
    }

    @Test
    @DisplayName("非机票 MCP 工具直接放行，不触发 Redis 访问")
    void nonFlightTools_passThroughWithoutRedis() {
        ToolUseBlock bookCall = new ToolUseBlock("c1", "book_travel_tool", Map.of());
        ToolUseBlock trainCall = new ToolUseBlock("c2", "get-tickets", Map.of());
        when(actingNext.apply(any())).thenReturn(Flux.empty());

        middleware.onActing(agent, context, new ActingInput(List.of(bookCall, trainCall)), actingNext)
                .collectList()
                .block(TEST_TIMEOUT);

        verify(actingNext).apply(any());
        verifyNoInteractions(redissonClient);
    }

    @Test
    @DisplayName("规则 1：单轮并发膨胀拦截，仅放行首个合法机票查询并保留非机票工具")
    @SuppressWarnings("unchecked")
    void singleTurnConcurrencyExpansion_allowsOnlyFirstFlightCall() {
        when(agent.getName()).thenReturn("bookingAgent");
        RBucket<Object> dedupeBucket = mock(RBucket.class);
        RRateLimiter rateLimiter = mock(RRateLimiter.class);
        when(redissonClient.getBucket(anyString(), eq(StringCodec.INSTANCE))).thenReturn(dedupeBucket);
        when(dedupeBucket.setIfAbsent("1", Duration.ofSeconds(30))).thenReturn(true);
        when(redissonClient.getRateLimiter("applebot:mcp:flight:rate:global")).thenReturn(rateLimiter);
        when(rateLimiter.tryAcquire()).thenReturn(true);
        when(actingNext.apply(any())).thenReturn(Flux.empty());

        String depDate = LocalDate.now(CHINA_ZONE).plusDays(3).toString();
        ToolUseBlock nonFlight = new ToolUseBlock("b1", "book_travel_tool", Map.of());
        ToolUseBlock firstFlight = new ToolUseBlock("f1", "search_flights",
                Map.of("origin", "PEK", "destination", "SHA", "departure_date", depDate));
        ToolUseBlock secondFlight = new ToolUseBlock("f2", "search_flights",
                Map.of("origin", "PKX", "destination", "PVG", "departure_date", depDate));
        ToolUseBlock thirdFlight = new ToolUseBlock("f3", "search_dates",
                Map.of("origin", "PEK", "destination", "SHA", "start_date", depDate, "end_date", depDate));

        List<AgentEvent> events = middleware.onActing(
                agent, context, new ActingInput(List.of(nonFlight, firstFlight, secondFlight, thirdFlight)), actingNext)
                .collectList()
                .block(TEST_TIMEOUT);

        long deniedCount = events.stream()
                .filter(ToolResultEndEvent.class::isInstance)
                .map(ToolResultEndEvent.class::cast)
                .filter(e -> e.getState() == ToolResultState.DENIED)
                .count();
        assertEquals(2, deniedCount);

        ArgumentCaptor<ActingInput> captor = ArgumentCaptor.forClass(ActingInput.class);
        verify(actingNext).apply(captor.capture());
        assertEquals(List.of("book_travel_tool", "search_flights"),
                captor.getValue().toolCalls().stream().map(ToolUseBlock::getName).toList());
        verify(rateLimiter, times(1)).tryAcquire();
    }

    @Test
    @DisplayName("规则 2：IATA 三字码、重叠起止、日期窗口及返程顺序不合规会被拦截，且不触达 Redis")
    void invalidParams_areRejectedWithoutRedis() {
        when(agent.getName()).thenReturn("bookingAgent");
        LocalDate today = LocalDate.now(CHINA_ZONE);
        String validDate = today.plusDays(2).toString();

        List<ToolUseBlock> badCalls = List.of(
                new ToolUseBlock("c1", "search_flights",
                        Map.of("origin", "北京", "destination", "SHA", "departure_date", validDate)),
                new ToolUseBlock("c2", "search_flights",
                        Map.of("origin", "PEK,PKX", "destination", "PKX", "departure_date", validDate)),
                new ToolUseBlock("c3", "search_flights",
                        Map.of("origin", "PEK", "destination", "SHA", "departure_date", today.minusDays(1).toString())),
                new ToolUseBlock("c4", "search_flights",
                        Map.of("origin", "PEK", "destination", "SHA", "departure_date", today.plusDays(331).toString())),
                new ToolUseBlock("c5", "search_flights",
                        Map.of("origin", "PEK", "destination", "SHA",
                                "departure_date", today.plusDays(5).toString(),
                                "return_date", today.plusDays(4).toString())),
                new ToolUseBlock("c6", "search_dates",
                        Map.of("origin", "PEK", "destination", "SHA",
                                "start_date", today.plusDays(5).toString(),
                                "end_date", today.plusDays(3).toString())),
                new ToolUseBlock("c7", "search_explore",
                        Map.of("origin", "PEK", "destination", "ANYWHERE", "departure_date", "bad-date"))
        );

        // 逐个发以避开单轮并发上限，确认全部命中参数校验拦截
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
    @DisplayName("search_explore 传区域目标（如 ANYWHERE）且参数合法时正常放行")
    @SuppressWarnings("unchecked")
    void searchExplore_allowsRegionDestination() {
        RBucket<Object> dedupeBucket = mock(RBucket.class);
        RRateLimiter rateLimiter = mock(RRateLimiter.class);
        when(redissonClient.getBucket(anyString(), eq(StringCodec.INSTANCE))).thenReturn(dedupeBucket);
        when(dedupeBucket.setIfAbsent("1", Duration.ofSeconds(30))).thenReturn(true);
        when(redissonClient.getRateLimiter("applebot:mcp:flight:rate:global")).thenReturn(rateLimiter);
        when(rateLimiter.tryAcquire()).thenReturn(true);
        when(actingNext.apply(any())).thenReturn(Flux.empty());

        ToolUseBlock exploreCall = new ToolUseBlock("e1", "search_explore",
                Map.of("origin", "PEK", "destination", "ANYWHERE",
                        "departure_date", LocalDate.now(CHINA_ZONE).plusDays(10).toString()));

        middleware.onActing(agent, context, new ActingInput(List.of(exploreCall)), actingNext)
                .collectList()
                .block(TEST_TIMEOUT);

        verify(actingNext).apply(any());
    }

    @Test
    @DisplayName("规则 3：非经济舱（cabin_class/seat_type）与非 CNY 币种会被企业差标前置拦截")
    void policyViolations_areRejectedWithoutRedis() {
        when(agent.getName()).thenReturn("bookingAgent");
        String validDate = LocalDate.now(CHINA_ZONE).plusDays(7).toString();

        List<ToolUseBlock> violations = List.of(
                new ToolUseBlock("p1", "search_flights",
                        Map.of("origin", "PEK", "destination", "SHA", "departure_date", validDate,
                                "cabin_class", "BUSINESS")),
                new ToolUseBlock("p2", "search_flights",
                        Map.of("origin", "PEK", "destination", "SHA", "departure_date", validDate,
                                "seat_type", "FIRST")),
                new ToolUseBlock("p3", "search_flights",
                        Map.of("origin", "PEK", "destination", "SHA", "departure_date", validDate,
                                "cabin_class", "VIP")),
                new ToolUseBlock("p4", "search_flights",
                        Map.of("origin", "PEK", "destination", "SHA", "departure_date", validDate,
                                "cabin_class", "ECONOMY", "currency", "USD"))
        );

        for (ToolUseBlock call : violations) {
            List<AgentEvent> events = middleware.onActing(
                    agent, context, new ActingInput(List.of(call)), actingNext)
                    .collectList()
                    .block(TEST_TIMEOUT);
            assertTrue(events.stream()
                    .anyMatch(e -> e instanceof ToolResultEndEvent end && end.getState() == ToolResultState.DENIED),
                    "应拦截图违规差标调用: " + call.getId());
        }

        verifyNoInteractions(actingNext);
        verifyNoInteractions(redissonClient);
    }

    @Test
    @DisplayName("规则 4a：同会话规范化同参 30 秒内触发 Redis 防抖，且防抖拦截不消耗限流令牌")
    @SuppressWarnings("unchecked")
    void duplicateQueryWithinWindow_isRejectedWithoutConsumingRateLimit() {
        when(agent.getName()).thenReturn("bookingAgent");
        RBucket<Object> dedupeBucket = mock(RBucket.class);
        RRateLimiter rateLimiter = mock(RRateLimiter.class);
        when(redissonClient.getBucket(anyString(), eq(StringCodec.INSTANCE))).thenReturn(dedupeBucket);
        when(dedupeBucket.setIfAbsent("1", Duration.ofSeconds(30))).thenReturn(true, false, true);
        when(redissonClient.getRateLimiter("applebot:mcp:flight:rate:global")).thenReturn(rateLimiter);
        when(rateLimiter.tryAcquire()).thenReturn(true);
        when(actingNext.apply(any())).thenReturn(Flux.empty());

        String validDate = LocalDate.now(CHINA_ZONE).plusDays(4).toString();
        ToolUseBlock firstCall = new ToolUseBlock("d1", "search_flights",
                Map.of("origin", "pek, pkx", "destination", "SHA", "departure_date", validDate,
                        "cabin_class", "economy", "currency", "cny"));
        ToolUseBlock equivalentCall = new ToolUseBlock("d2", "search_flights",
                Map.of("origin", "PKX,PEK", "destination", "sha", "departure_date", validDate,
                        "cabin_class", "ECONOMY", "currency", "CNY"));
        ToolUseBlock modifiedCall = new ToolUseBlock("d3", "search_flights",
                Map.of("origin", "PEK", "destination", "SHA", "departure_date", validDate,
                        "max_stops", "NON_STOP"));

        middleware.onActing(agent, context, new ActingInput(List.of(firstCall)), actingNext)
                .collectList().block(TEST_TIMEOUT);

        List<AgentEvent> secondEvents = middleware.onActing(
                agent, context, new ActingInput(List.of(equivalentCall)), actingNext)
                .collectList().block(TEST_TIMEOUT);
        assertTrue(secondEvents.stream()
                .anyMatch(e -> e instanceof ToolResultEndEvent end && end.getState() == ToolResultState.DENIED));

        middleware.onActing(agent, context, new ActingInput(List.of(modifiedCall)), actingNext)
                .collectList().block(TEST_TIMEOUT);

        verify(actingNext, times(2)).apply(any());
        // 第二次被防抖直接拦住，所以 tryAcquire 只触发了 2 次而非 3 次
        verify(rateLimiter, times(2)).tryAcquire();

        ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
        verify(redissonClient, times(3)).getBucket(keyCaptor.capture(), eq(StringCodec.INSTANCE));
        List<String> keys = keyCaptor.getAllValues();
        assertTrue(keys.get(0).startsWith("applebot:mcp:flight:dedupe:1:flight-session:search_flights:"));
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
        when(redissonClient.getRateLimiter("applebot:mcp:flight:rate:global")).thenReturn(rateLimiter);
        when(rateLimiter.tryAcquire()).thenReturn(false);

        ToolUseBlock call = new ToolUseBlock("r1", "search_flights",
                Map.of("origin", "PEK", "destination", "SHA",
                        "departure_date", LocalDate.now(CHINA_ZONE).plusDays(2).toString()));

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
    @DisplayName("规则 4c：连续失败达到阈值写 Redis 熔断标记，并在 onReasoning 仅摘除机票工具")
    @SuppressWarnings("unchecked")
    void consecutiveErrors_tripDistributedCircuitBreaker() {
        RBucket<Object> dedupeBucket = mock(RBucket.class);
        RRateLimiter rateLimiter = mock(RRateLimiter.class);
        RAtomicLong failCounter = mock(RAtomicLong.class);
        RBucket<Object> circuitBucket = mock(RBucket.class);
        when(redissonClient.getBucket(anyString(), eq(StringCodec.INSTANCE))).thenReturn(dedupeBucket);
        when(dedupeBucket.setIfAbsent("1", Duration.ofSeconds(30))).thenReturn(true);
        when(redissonClient.getRateLimiter("applebot:mcp:flight:rate:global")).thenReturn(rateLimiter);
        when(rateLimiter.tryAcquire()).thenReturn(true);
        when(redissonClient.getAtomicLong("applebot:mcp:flight:cb:failures")).thenReturn(failCounter);
        when(redissonClient.getBucket("applebot:mcp:flight:cb:open", StringCodec.INSTANCE)).thenReturn(circuitBucket);
        when(failCounter.incrementAndGet()).thenReturn(3L);

        ToolUseBlock call = new ToolUseBlock("cb1", "search_flights",
                Map.of("origin", "PEK", "destination", "SHA",
                        "departure_date", LocalDate.now(CHINA_ZONE).plusDays(2).toString()));
        ToolResultEndEvent errorEnd = new ToolResultEndEvent("r1", "cb1", "search_flights", ToolResultState.ERROR);
        when(actingNext.apply(any())).thenReturn(Flux.just(errorEnd));

        middleware.onActing(agent, context, new ActingInput(List.of(call)), actingNext)
                .collectList()
                .block(TEST_TIMEOUT);

        verify(circuitBucket, timeout(2000)).set("1", Duration.ofSeconds(60));
        verify(failCounter, timeout(2000)).delete();

        when(circuitBucket.isExists()).thenReturn(true);
        when(reasoningNext.apply(any())).thenReturn(Flux.empty());
        ToolSchema flightSearch = ToolSchema.builder().name("search_flights").description("fli").build();
        ToolSchema flightDates = ToolSchema.builder().name("search_dates").description("fli").build();
        ToolSchema flightExplore = ToolSchema.builder().name("search_explore").description("fli").build();
        ToolSchema trainTool = ToolSchema.builder().name("get-tickets").description("12306").build();
        ToolSchema bookTool = ToolSchema.builder().name("book_travel_tool").description("book").build();
        ReasoningInput reasoningInput = new ReasoningInput(
                List.of(),
                List.of(flightSearch, flightDates, flightExplore, trainTool, bookTool),
                GenerateOptions.builder().build());

        middleware.onReasoning(agent, context, reasoningInput, reasoningNext)
                .collectList()
                .block(TEST_TIMEOUT);

        ArgumentCaptor<ReasoningInput> captor = ArgumentCaptor.forClass(ReasoningInput.class);
        verify(reasoningNext).apply(captor.capture());
        assertEquals(List.of("get-tickets", "book_travel_tool"),
                captor.getValue().tools().stream().map(ToolSchema::getName).toList());
    }
}
