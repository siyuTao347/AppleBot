package com.example.AppleBot.tools.planner;

import com.example.AppleBot.enums.FeishuRedisKey;
import com.example.AppleBot.tools.planner.model.SearchCandidateBundle;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RBucket;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Optional;

/**
 * 实时候选集 Redis 旁路缓存（30 分钟 TTL），避免大体积 MCP 结果进入 LLM 上下文。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SearchCandidateStore {

    private static final ZoneId CHINA_ZONE = ZoneId.of("Asia/Shanghai");
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    private final RedissonClient redissonClient;

    public Optional<SearchCandidateBundle> get(String userId, String orderNo, String queryHash) {
        if (!hasValidKeyParts(userId, orderNo, queryHash) || redissonClient == null) {
            return Optional.empty();
        }
        try {
            String raw = bucket(userId, orderNo, queryHash).get();
            if (!StringUtils.hasText(raw)) {
                return Optional.empty();
            }
            SearchCandidateBundle bundle = MAPPER.readValue(raw, SearchCandidateBundle.class);
            if (bundle.expiresAt() != null && !bundle.expiresAt().isAfter(LocalDateTime.now(CHINA_ZONE))) {
                return Optional.empty();
            }
            return Optional.of(bundle);
        } catch (Exception e) {
            log.warn("读取候选缓存失败，降级重新查询 orderNo={}, err={}", orderNo, e.getMessage());
            return Optional.empty();
        }
    }

    public void put(String userId, String orderNo, String queryHash, SearchCandidateBundle bundle) {
        if (!hasValidKeyParts(userId, orderNo, queryHash) || bundle == null || redissonClient == null) {
            return;
        }
        try {
            String json = MAPPER.writeValueAsString(bundle);
            bucket(userId, orderNo, queryHash).set(json, FeishuRedisKey.PLANNER_CANDIDATES.getTtl());
        } catch (JsonProcessingException e) {
            log.warn("序列化候选缓存失败 orderNo={}, err={}", orderNo, e.getMessage());
        } catch (Exception e) {
            log.warn("写入候选缓存失败 orderNo={}, err={}", orderNo, e.getMessage());
        }
    }

    public void evict(String userId, String orderNo, String queryHash) {
        if (!hasValidKeyParts(userId, orderNo, queryHash) || redissonClient == null) {
            return;
        }
        try {
            bucket(userId, orderNo, queryHash).delete();
        } catch (Exception e) {
            log.warn("清理候选缓存失败 orderNo={}, err={}", orderNo, e.getMessage());
        }
    }

    public static String buildQueryHash(
            String originCity,
            String destCity,
            LocalDate startDate,
            LocalDate endDate,
            String transportPref,
            String hotelAreaHint) {
        String canonical = String.join("|",
                normalizeText(originCity),
                normalizeText(destCity),
                startDate != null ? startDate.toString() : "",
                endDate != null ? endDate.toString() : "",
                normalizeText(transportPref).toUpperCase(Locale.ROOT),
                normalizeText(hotelAreaHint));
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 算法不可用", e);
        }
    }

    private RBucket<String> bucket(String userId, String orderNo, String queryHash) {
        String suffix = userId.trim() + ":" + orderNo.trim() + ":" + queryHash.trim();
        return redissonClient.getBucket(FeishuRedisKey.PLANNER_CANDIDATES.key(suffix), StringCodec.INSTANCE);
    }

    private static boolean hasValidKeyParts(String userId, String orderNo, String queryHash) {
        return StringUtils.hasText(userId) && StringUtils.hasText(orderNo) && StringUtils.hasText(queryHash);
    }

    private static String normalizeText(String text) {
        return StringUtils.hasText(text) ? text.trim() : "";
    }
}
