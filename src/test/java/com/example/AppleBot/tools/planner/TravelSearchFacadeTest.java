package com.example.AppleBot.tools.planner;

import com.example.AppleBot.entity.vo.TravelOrderRespVO;
import com.example.AppleBot.enums.TravelOrderStatus;
import com.example.AppleBot.tools.middleware.travelHook.McpQueryGuardSupport;
import com.example.AppleBot.tools.planner.model.SearchCandidateBundle;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.redisson.api.RAtomicLong;
import org.redisson.api.RBucket;
import org.redisson.api.RRateLimiter;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.core.io.ClassPathResource;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TravelSearchFacadeTest {

    @Mock
    private McpClientWrapper trainMcpClient;
    @Mock
    private McpClientWrapper flightMcpClient;
    @Mock
    private McpClientWrapper staysMcpClient;
    @Mock
    private SearchCandidateStore candidateStore;
    @Mock
    private RedissonClient redissonClient;

    private final SearchResultConverter converter = new SearchResultConverter();

    @Test
    @DisplayName("缓存命中时直接返回候选快照，不触达上游 MCP")
    void searchCandidates_cacheHit_skipsMcpCalls() {
        TravelSearchFacade facade = new TravelSearchFacade(
                trainMcpClient, flightMcpClient, staysMcpClient,
                candidateStore, converter, null);
        LocalDate start = LocalDate.now(McpQueryGuardSupport.CHINA_ZONE).plusDays(3);
        TravelOrderRespVO order = sampleOrder("北京", "上海", start, start.plusDays(2));
        SearchCandidateBundle cached = new SearchCandidateBundle(
                List.of(), List.of(), List.of(), List.of(),
                LocalDateTime.now(), LocalDateTime.now().plusMinutes(20));

        when(candidateStore.get(eq("1"), eq("TRV-1"), anyString())).thenReturn(Optional.of(cached));

        SearchCandidateBundle actual = facade.searchCandidates("1", order, "ANY", null, false);
        assertEquals(cached, actual);
        verifyNoInteractions(trainMcpClient, flightMcpClient, staysMcpClient);
    }

    @Test
    @DisplayName("超 15 天自动跳过 12306 且 stays 返回 429 时降级保留机票结果并写熔断")
    @SuppressWarnings("unchecked")
    void searchCandidates_beyondPresaleAndStays429_degradesWithoutBlocking() throws IOException {
        RBucket<Object> circuitBucket = mock(RBucket.class);
        RRateLimiter rateLimiter = mock(RRateLimiter.class);
        RAtomicLong failCounter = mock(RAtomicLong.class);
        when(redissonClient.getBucket(anyString(), eq(StringCodec.INSTANCE))).thenReturn(circuitBucket);
        when(circuitBucket.isExists()).thenReturn(false);
        when(redissonClient.getRateLimiter(anyString())).thenReturn(rateLimiter);
        when(rateLimiter.tryAcquire()).thenReturn(true);
        when(redissonClient.getAtomicLong(anyString())).thenReturn(failCounter);
        when(failCounter.incrementAndGet()).thenReturn(3L);

        String flightJson = loadFixture("planner/flight_search_sample.json");
        when(flightMcpClient.callTool(eq("search_flights"), anyMap()))
                .thenReturn(Mono.just(new McpSchema.CallToolResult(
                        List.of(new McpSchema.TextContent(flightJson)), false)));
        when(staysMcpClient.callTool(eq("search_hotels"), anyMap()))
                .thenReturn(Mono.just(new McpSchema.CallToolResult(
                        List.of(new McpSchema.TextContent(
                                "{\"success\":false,\"error\":\"HTTP 429 from endpoint\"}")),
                        false)));

        TravelSearchFacade facade = new TravelSearchFacade(
                trainMcpClient, flightMcpClient, staysMcpClient,
                candidateStore, converter, redissonClient);

        LocalDate start = LocalDate.now(McpQueryGuardSupport.CHINA_ZONE).plusDays(20);
        TravelOrderRespVO order = sampleOrder("北京", "上海", start, start.plusDays(2));

        SearchCandidateBundle bundle = facade.searchCandidates("1", order, "ANY", "静安区", true);

        verifyNoInteractions(trainMcpClient);
        assertEquals(3, bundle.outbound().size());
        assertEquals(3, bundle.inbound().size());
        assertTrue(bundle.hotels().isEmpty());
        assertTrue(bundle.degradationNotes().stream().anyMatch(n -> n.contains("15 天预售期")));
        assertTrue(bundle.degradationNotes().stream().anyMatch(n -> n.contains("限流或异常响应")));
        verify(candidateStore).put(eq("1"), eq("TRV-1"), anyString(), eq(bundle));
        verify(circuitBucket).set("1", Duration.ofSeconds(60));
    }

    @Test
    @DisplayName("当日往返跳过酒店查询；全通道失败时不写空缓存避免 30 分钟缓存投毒")
    void searchCandidates_sameDaySkipsHotel_andAllFailureNotCached() throws IOException {
        String trainJson = loadFixture("planner/train_tickets_sample.json");
        when(trainMcpClient.callTool(eq("get-tickets"), anyMap()))
                .thenReturn(Mono.just(new McpSchema.CallToolResult(
                        List.of(new McpSchema.TextContent(trainJson)), false)));

        TravelSearchFacade facade = new TravelSearchFacade(
                trainMcpClient, null, staysMcpClient,
                candidateStore, converter, null);

        LocalDate todayTrip = LocalDate.now(McpQueryGuardSupport.CHINA_ZONE).plusDays(2);
        TravelOrderRespVO singleDay = sampleOrder("北京", "上海", todayTrip, todayTrip);

        SearchCandidateBundle singleDayBundle = facade.searchCandidates("1", singleDay, "TRAIN", null, false);
        verify(trainMcpClient, org.mockito.Mockito.atLeastOnce()).initialize();
        verifyNoInteractions(staysMcpClient);
        assertFalse(singleDayBundle.outbound().isEmpty());
        assertFalse(singleDayBundle.inbound().isEmpty());
        assertTrue(singleDayBundle.hotels().isEmpty());

        // 全通道失败时不写缓存
        when(trainMcpClient.callTool(eq("get-tickets"), anyMap()))
                .thenReturn(Mono.error(new RuntimeException("network timeout")));
        TravelSearchFacade failingFacade = new TravelSearchFacade(
                trainMcpClient, null, null, candidateStore, converter, null);
        SearchCandidateBundle emptyBundle = failingFacade.searchCandidates("1", singleDay, "TRAIN", null, true);

        assertTrue(emptyBundle.outbound().isEmpty());
        assertTrue(emptyBundle.inbound().isEmpty());
        verify(candidateStore, never()).put(any(), any(), any(), eq(emptyBundle));
    }

    private TravelOrderRespVO sampleOrder(String origin, String dest, LocalDate start, LocalDate end) {
        return TravelOrderRespVO.builder()
                .orderNo("TRV-1")
                .originCity(origin)
                .destCity(dest)
                .startDate(start)
                .endDate(end)
                .status(TravelOrderStatus.APPROVED.getCode())
                .build();
    }

    private String loadFixture(String path) throws IOException {
        return new String(new ClassPathResource(path).getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    }
}
