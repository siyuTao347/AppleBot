package com.example.AppleBot.memory;

import com.example.AppleBot.config.AppleMemoryProperties;
import com.example.AppleBot.enums.FeishuRedisKey;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RScoredSortedSet;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.Collection;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

@Slf4j
@Component
public class EpisodicMemoryScheduler {

    private final RedissonClient redissonClient;
    private final EpisodicMemoryExtractor extractor;
    private final EpisodicMemoryStore episodicStore;
    private final AppleMemoryProperties props;
    private final Executor dreamingExecutor;

    public EpisodicMemoryScheduler(
            RedissonClient redissonClient,
            EpisodicMemoryExtractor extractor,
            EpisodicMemoryStore episodicStore,
            AppleMemoryProperties props,
            @Qualifier("dreamingExecutor") Executor dreamingExecutor) {
        this.redissonClient = redissonClient;
        this.extractor = extractor;
        this.episodicStore = episodicStore;
        this.props = props;
        this.dreamingExecutor = dreamingExecutor;
    }

    /** 预约会话静默防抖抽取：同一会话连续发消息自动顺延（默认静默 5 分钟后再统一抽取）。 */
    public void scheduleDebouncedExtract(Long userId, String sessionId) {
        if (!props.isEnabled() || !props.isEpisodicEnabled()
                || userId == null || !StringUtils.hasText(sessionId)) {
            return;
        }
        try {
            long executeAt = System.currentTimeMillis() + props.getEpisodicDebounceSeconds() * 1000L;
            debounceQueue().add(executeAt, userId + ":" + sessionId.trim());
        } catch (Exception e) {
            log.warn("[Episodic] 入队防抖失败 userId={}, sessionId={}, err={}", userId, sessionId, e.getMessage());
        }
    }

    @Scheduled(fixedDelay = 15_000L)
    public void pollDueExtractTasks() {
        if (!props.isEnabled() || !props.isEpisodicEnabled()) {
            return;
        }
        try {
            Collection<String> due = debounceQueue().valueRange(0, true, System.currentTimeMillis(), true, 0, 50);
            if (due == null || due.isEmpty()) {
                return;
            }
            for (String member : due) {
                int sep = member.indexOf(':');
                if (sep <= 0 || sep == member.length() - 1) {
                    debounceQueue().remove(member);
                    continue;
                }
                Long userId;
                try {
                    userId = Long.parseLong(member.substring(0, sep));
                } catch (NumberFormatException bad) {
                    debounceQueue().remove(member);
                    continue;
                }
                String sessionId = member.substring(sep + 1);
                dreamingExecutor.execute(() -> executeWithLock(userId, sessionId, member));
            }
        } catch (Exception e) {
            log.warn("[Episodic] 轮询防抖队列异常: {}", e.getMessage());
        }
    }

    @Scheduled(fixedDelay = 3_600_000L)
    public void cleanupExpiredMemories() {
        if (!props.isEnabled() || !props.isEpisodicEnabled()) {
            return;
        }
        try {
            int expired = episodicStore.markExpired();
            if (expired > 0) {
                log.info("[Episodic] 定时清理过期情景记忆 {} 条", expired);
            }
        } catch (Exception e) {
            log.warn("[Episodic] 清理过期情景记忆失败: {}", e.getMessage());
        }
    }

    void executeWithLock(Long userId, String sessionId, String member) {
        RLock lock = redissonClient.getLock(FeishuRedisKey.LTM_EPISODIC_LOCK.key(String.valueOf(userId)));
        boolean acquired = false;
        try {
            long leaseSec = FeishuRedisKey.LTM_EPISODIC_LOCK.getTtl() != null
                    ? FeishuRedisKey.LTM_EPISODIC_LOCK.getTtl().toSeconds()
                    : 60L;
            acquired = lock.tryLock(0, leaseSec, TimeUnit.SECONDS);
            if (!acquired) {
                return;
            }
            long roundStartMs = System.currentTimeMillis();
            boolean hasMore = extractor.extractForSession(userId, sessionId);
            if (hasMore) {
                debounceQueue().add(System.currentTimeMillis(), member);
            } else {
                Double scheduledAt = debounceQueue().getScore(member);
                if (scheduledAt == null || scheduledAt <= roundStartMs) {
                    debounceQueue().remove(member);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.warn("[Episodic] 抽取失败，60秒后重试 userId={}, sessionId={}, err={}",
                    userId, sessionId, e.getMessage());
            try {
                debounceQueue().add(System.currentTimeMillis() + 60_000L, member);
            } catch (Exception ignore) {
            }
        } finally {
            if (acquired && lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    private RScoredSortedSet<String> debounceQueue() {
        return redissonClient.getScoredSortedSet(
                FeishuRedisKey.LTM_EPISODIC_DEBOUNCE.getPrefix(), StringCodec.INSTANCE);
    }
}
