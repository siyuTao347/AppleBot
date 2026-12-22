package com.example.AppleBot.tools.planner;

import com.example.AppleBot.tools.middleware.travelHook.McpQueryGuardSupport;
import com.example.AppleBot.tools.planner.model.HotelCandidate;
import com.example.AppleBot.tools.planner.model.SearchCandidateBundle;
import com.example.AppleBot.tools.planner.model.TransportCandidate;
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

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SearchCandidateStoreTest {

    @Mock
    private RedissonClient redissonClient;

    @Test
    @DisplayName("候选缓存读写往返一致，且逻辑过期后自动失效")
    @SuppressWarnings("unchecked")
    void putAndGet_roundTripAndChecksLogicalExpiration() {
        RBucket<Object> bucket = mock(RBucket.class);
        when(redissonClient.getBucket("applebot:planner:candidates:1:TRV-1:hash1", StringCodec.INSTANCE))
                .thenReturn(bucket);

        SearchCandidateStore store = new SearchCandidateStore(redissonClient);
        LocalDateTime now = LocalDateTime.now(McpQueryGuardSupport.CHINA_ZONE);
        SearchCandidateBundle validBundle = sampleBundle(now.minusMinutes(1), now.plusMinutes(25));

        store.put("1", "TRV-1", "hash1", validBundle);
        ArgumentCaptor<String> jsonCaptor = ArgumentCaptor.forClass(String.class);
        verify(bucket).set(jsonCaptor.capture(), eq(Duration.ofMinutes(30)));

        when(bucket.get()).thenReturn(jsonCaptor.getValue());
        Optional<SearchCandidateBundle> loaded = store.get("1", "TRV-1", "hash1");
        assertTrue(loaded.isPresent());
        assertEquals(validBundle, loaded.get());

        // 模拟已超过 expiresAt 的旧快照
        SearchCandidateBundle expiredBundle = sampleBundle(now.minusHours(1), now.minusSeconds(5));
        store.put("1", "TRV-1", "hash1", expiredBundle);
        ArgumentCaptor<String> expiredCaptor = ArgumentCaptor.forClass(String.class);
        verify(bucket, org.mockito.Mockito.times(2)).set(expiredCaptor.capture(), eq(Duration.ofMinutes(30)));
        when(bucket.get()).thenReturn(expiredCaptor.getAllValues().get(1));
        assertTrue(store.get("1", "TRV-1", "hash1").isEmpty());
    }

    @Test
    @DisplayName("Redis 异常时读写优雅降级不抛错，queryHash 对空白与偏好大小写归一化")
    @SuppressWarnings("unchecked")
    void redisFailureDegradesGracefully_andQueryHashNormalizes() {
        RBucket<Object> bucket = mock(RBucket.class);
        when(redissonClient.getBucket(any(), eq(StringCodec.INSTANCE))).thenReturn(bucket);
        when(bucket.get()).thenThrow(new RuntimeException("redis down"));

        SearchCandidateStore store = new SearchCandidateStore(redissonClient);
        assertTrue(store.get("1", "TRV-1", "h").isEmpty());
        assertDoesNotThrow(() -> store.put("1", "TRV-1", "h",
                sampleBundle(LocalDateTime.now(), LocalDateTime.now().plusMinutes(10))));

        String h1 = SearchCandidateStore.buildQueryHash(
                " 北京 ", "上海", LocalDate.of(2026, 12, 25), LocalDate.of(2026, 12, 27), "flight", "静安区");
        String h2 = SearchCandidateStore.buildQueryHash(
                "北京", " 上海 ", LocalDate.of(2026, 12, 25), LocalDate.of(2026, 12, 27), " FLIGHT ", "静安区");
        String h3 = SearchCandidateStore.buildQueryHash(
                "北京", "上海", LocalDate.of(2026, 12, 25), LocalDate.of(2026, 12, 27), "TRAIN", "静安区");
        assertEquals(h1, h2);
        assertNotEquals(h1, h3);
    }

    @Test
    @DisplayName("直调 MCP 软错误（HTTP 429）通过共享 guardSupport 触发分布式熔断")
    @SuppressWarnings("unchecked")
    void directOutcome_softFailureTripsCircuitBreaker() {
        RAtomicLong failCounter = mock(RAtomicLong.class);
        RBucket<Object> circuitBucket = mock(RBucket.class);
        when(redissonClient.getAtomicLong("applebot:mcp:stays:cb:failures")).thenReturn(failCounter);
        when(redissonClient.getBucket("applebot:mcp:stays:cb:open", StringCodec.INSTANCE)).thenReturn(circuitBucket);
        when(failCounter.incrementAndGet()).thenReturn(3L);

        McpQueryGuardSupport staysGuard = McpQueryGuardSupport.forStays(redissonClient);
        staysGuard.recordDirectOutcome(false,
                "{\"success\":false,\"error\":\"TransientBatchExecuteError: HTTP 429 from endpoint\"}");

        verify(circuitBucket).set("1", Duration.ofSeconds(60));
        verify(failCounter).delete();
    }

    private SearchCandidateBundle sampleBundle(LocalDateTime fetchedAt, LocalDateTime expiresAt) {
        TransportCandidate out = new TransportCandidate(
                "t1", "TRAIN", "G1", "铁路", "北京南", "上海虹桥",
                LocalDateTime.of(2026, 12, 25, 8, 0),
                LocalDateTime.of(2026, 12, 25, 12, 18),
                258, "SECOND_CLASS", new BigDecimal("662"), "CNY", "get-tickets");
        HotelCandidate hotel = new HotelCandidate(
                "h1", "ent-1", "静安协议酒店", "静安区",
                new BigDecimal("580"), 2, new BigDecimal("1160"), 4.6, "HOTELS", "LIST_ESTIMATE");
        return new SearchCandidateBundle(
                List.of(out), List.of(), List.of(hotel), List.of(), fetchedAt, expiresAt);
    }
}
