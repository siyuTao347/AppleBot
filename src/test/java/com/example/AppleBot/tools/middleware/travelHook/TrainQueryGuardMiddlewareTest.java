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
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TrainQueryGuardMiddlewareTest {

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

    private TrainQueryGuardMiddleware middleware;
    private RuntimeContext context;

    @BeforeEach
    void setUp() {
        middleware = new TrainQueryGuardMiddleware(redissonClient);
        AgentState state = AgentState.builder().sessionId("train-session").build();
        context = RuntimeContext.builder()
                .userId("1")
                .sessionId("train-session")
                .agentState(state)
                .build();
    }

    @Test
    @DisplayName("非 12306 工具直接放行，不触发 Redis 访问")
    void nonTrainTool_passesThroughWithoutRedis() {
        ToolUseBlock call = new ToolUseBlock("c1", "book_travel_tool", Map.of());
        when(actingNext.apply(any())).thenReturn(Flux.empty());

        middleware.onActing(agent, context, new ActingInput(List.of(call)), actingNext)
                .collectList()
                .block(TEST_TIMEOUT);

        verify(actingNext).apply(any());
        verifyNoInteractions(redissonClient);
    }

    @Test
    @DisplayName("规则 1：非法站点缩写与起止同站会被拦截")
    void invalidStations_areRejected() {
        when(agent.getName()).thenReturn("bookingAgent");
        String validDate = LocalDate.now(CHINA_ZONE).toString();
        ToolUseBlock badCode = new ToolUseBlock("c1", "get-tickets",
                Map.of("fromStation", "BJ", "toStation", "SHH", "date", validDate));
        ToolUseBlock sameStation = new ToolUseBlock("c2", "get-tickets",
                Map.of("fromStation", "北京", "toStation", "北京", "date", validDate));

        List<AgentEvent> events = middleware.onActing(
                agent, context, new ActingInput(List.of(badCode, sameStation)), actingNext)
                .collectList()
                .block(TEST_TIMEOUT);

        verifyNoInteractions(actingNext);
        long deniedCount = events.stream()
                .filter(ToolResultEndEvent.class::isInstance)
                .map(ToolResultEndEvent.class::cast)
                .filter(e -> e.getState() == ToolResultState.DENIED)
                .count();
        assertEquals(2, deniedCount);
    }

    @Test
    @DisplayName("规则 2：非法日期格式、过去日期及超出 15 天预售期会被拦截")
    void invalidOrOutOfWindowDate_isRejected() {
        when(agent.getName()).thenReturn("bookingAgent");
        LocalDate today = LocalDate.now(CHINA_ZONE);
        ToolUseBlock badFormat = new ToolUseBlock("c1", "get-tickets",
                Map.of("fromStation", "BJP", "toStation", "SHH", "date", "明天"));
        ToolUseBlock pastDate = new ToolUseBlock("c2", "get-tickets",
                Map.of("fromStation", "BJP", "toStation", "SHH", "date", today.minusDays(1).toString()));
        ToolUseBlock beyondPresale = new ToolUseBlock("c3", "get-tickets",
                Map.of("fromStation", "BJP", "toStation", "SHH", "date", today.plusDays(15).toString()));

        List<AgentEvent> events = middleware.onActing(
                agent, context, new ActingInput(List.of(badFormat, pastDate, beyondPresale)), actingNext)
                .collectList()
                .block(TEST_TIMEOUT);

        verifyNoInteractions(actingNext);
        long deniedCount = events.stream()
                .filter(ToolResultEndEvent.class::isInstance)
                .map(ToolResultEndEvent.class::cast)
                .filter(e -> e.getState() == ToolResultState.DENIED)
                .count();
        assertEquals(3, deniedCount);
    }

    @Test
    @DisplayName("规则 3：同会话同线路同日期 30 秒内重复查询触发 Redis 防抖")
    @SuppressWarnings("unchecked")
    void duplicateQueryWithinWindow_isRejectedByRedis() {
        when(agent.getName()).thenReturn("bookingAgent");
        RBucket<Object> dedupeBucket = mock(RBucket.class);
        when(redissonClient.getBucket(anyString(), eq(StringCodec.INSTANCE))).thenReturn(dedupeBucket);
        when(dedupeBucket.setIfAbsent("1", Duration.ofSeconds(30))).thenReturn(true, false, true);

        String validDate = LocalDate.now(CHINA_ZONE).plusDays(1).toString();
        ToolUseBlock firstCaseCall = new ToolUseBlock("c1", "get-tickets",
                Map.of("fromStation", "bjp", "toStation", "SHH", "date", validDate));
        ToolUseBlock sameMeaningCall = new ToolUseBlock("c2", "get-tickets",
                Map.of("fromStation", " BJP ", "toStation", "shh", "date", validDate));
        ToolUseBlock filteredCall = new ToolUseBlock("c3", "get-tickets",
                Map.of("fromStation", "bjp", "toStation", "SHH", "date", validDate, "trainFilterFlags", "G"));
        when(actingNext.apply(any())).thenReturn(Flux.empty());

        // 1. 首次放行
        middleware.onActing(agent, context, new ActingInput(List.of(firstCaseCall)), actingNext)
                .collectList()
                .block(TEST_TIMEOUT);

        // 2. 第二次同参（仅站点大小写/空白不同）命中同一防抖 key 被拦截
        List<AgentEvent> secondEvents = middleware.onActing(
                agent, context, new ActingInput(List.of(sameMeaningCall)), actingNext)
                .collectList()
                .block(TEST_TIMEOUT);
        assertTrue(secondEvents.stream()
                .anyMatch(e -> e instanceof ToolResultEndEvent end && end.getState() == ToolResultState.DENIED));

        // 3. 补充筛选条件（trainFilterFlags="G"）产生新哈希 key，正常放行
        middleware.onActing(agent, context, new ActingInput(List.of(filteredCall)), actingNext)
                .collectList()
                .block(TEST_TIMEOUT);

        verify(actingNext, org.mockito.Mockito.times(2)).apply(any());
        ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
        verify(redissonClient, org.mockito.Mockito.times(3))
                .getBucket(keyCaptor.capture(), eq(StringCodec.INSTANCE));
        List<String> keys = keyCaptor.getAllValues();
        assertTrue(keys.get(0).startsWith("applebot:mcp:12306:dedupe:1:train-session:get-tickets:"));
        assertEquals(keys.get(0), keys.get(1));
        assertNotEquals(keys.get(0), keys.get(2));
    }

    @Test
    @DisplayName("规则 4：连续失败达到阈值写 Redis 熔断标记，并在 onReasoning 摘除 12306 工具")
    @SuppressWarnings("unchecked")
    void consecutiveErrors_tripDistributedCircuitBreaker() {
        RAtomicLong failCounter = mock(RAtomicLong.class);
        RBucket<Object> circuitBucket = mock(RBucket.class);
        when(redissonClient.getAtomicLong("applebot:mcp:12306:cb:failures")).thenReturn(failCounter);
        when(redissonClient.getBucket("applebot:mcp:12306:cb:open", StringCodec.INSTANCE)).thenReturn(circuitBucket);
        when(failCounter.incrementAndGet()).thenReturn(3L);

        // 模拟查站点工具执行返回 ERROR，触发阈值 3 打开分布式熔断
        ToolUseBlock stationCall = new ToolUseBlock("s1", "get-station-code-of-citys", Map.of());
        ToolResultEndEvent errorEnd = new ToolResultEndEvent("r1", "s1", "get-station-code-of-citys", ToolResultState.ERROR);
        when(actingNext.apply(any())).thenReturn(Flux.just(errorEnd));

        middleware.onActing(agent, context, new ActingInput(List.of(stationCall)), actingNext)
                .collectList()
                .block(TEST_TIMEOUT);

        verify(circuitBucket, timeout(2000)).set("1", Duration.ofSeconds(60));
        verify(failCounter, timeout(2000)).delete();

        // 熔断开启期间，onReasoning 应剔除 12306 工具并保留本地预订工具
        when(circuitBucket.isExists()).thenReturn(true);
        when(reasoningNext.apply(any())).thenReturn(Flux.empty());
        ToolSchema trainTool = ToolSchema.builder().name("get-tickets").description("12306").build();
        ToolSchema bookTool = ToolSchema.builder().name("book_travel_tool").description("book").build();
        ReasoningInput reasoningInput = new ReasoningInput(
                List.of(), List.of(trainTool, bookTool), GenerateOptions.builder().build());

        middleware.onReasoning(agent, context, reasoningInput, reasoningNext)
                .collectList()
                .block(TEST_TIMEOUT);

        ArgumentCaptor<ReasoningInput> captor = ArgumentCaptor.forClass(ReasoningInput.class);
        verify(reasoningNext).apply(captor.capture());
        assertEquals(List.of("book_travel_tool"),
                captor.getValue().tools().stream().map(ToolSchema::getName).toList());
    }
}
