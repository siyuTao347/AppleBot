package com.example.AppleBot.memory;

import com.example.AppleBot.config.AppleMemoryProperties;
import com.example.AppleBot.enums.FeishuRedisKey;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RBucket;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Optional;


@Slf4j
@Component
@RequiredArgsConstructor
public class GoldenProfileCache {
    private static final String EMPTY_SENTINEL = "__EMPTY__";
    private final RedissonClient redissonClient;
    private final AppleMemoryProperties props;

    public Optional<String> get(Long userId) {
        try {
            String val = bucket(userId).get();
            if (val == null) {
                return Optional.empty();
            }
            return Optional.of(EMPTY_SENTINEL.equals(val) ? "":val);
        }catch (Exception e){
            log.warn("[LTM-Cache] 读取黄金画像失败，降级回源 DB userId={}: {}", userId, e.getMessage());
            return Optional.empty();
        }
    }
    public void put(Long userId, String summaryText) {
        try {
            bucket(userId).set(summaryText,
                    Duration.ofMinutes(props.getProfileCacheMinutes()));
        } catch (Exception e) {
            log.warn("[LTM-Cache] 写入黄金画像缓存失败 userId={}: {}",
                    userId, e.getMessage());
        }
    }

    public void putEmptySentinel(Long userId) {
        try {
            bucket(userId).set(EMPTY_SENTINEL,
                    Duration.ofMinutes(props.getEmptySentinelMinutes()));
        } catch (Exception e) {
            log.warn("[LTM-Cache] 写入空哨兵失败 userId={}: {}", userId,
                    e.getMessage());
        }
    }

    public void evict(Long userId) {
        try {
            bucket(userId).delete();
        } catch (Exception e) {
            log.warn("[LTM-Cache] 删除黄金画像缓存失败 userId={}: {}",
                    userId, e.getMessage());
        }
    }
    private RBucket<String> bucket(Long userId) {
        return redissonClient.getBucket(
                FeishuRedisKey.LTM_GOLDEN_PROFILE.key(String.valueOf(userId)),
                StringCodec.INSTANCE);
    }
}
