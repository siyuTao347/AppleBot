package com.example.AppleBot.memory;

import com.example.AppleBot.config.AppleMemoryProperties;
import com.example.AppleBot.enums.FeishuRedisKey;
import com.example.AppleBot.mapper.UserMemoryNoteMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RScoredSortedSet;
import org.redisson.api.RedissonClient;
import org.redisson.client.RedisException;
import org.redisson.client.codec.StringCodec;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

@Slf4j
@Component
@RequiredArgsConstructor
public class DreamingScheduler {
    private final RedissonClient redissonClient;
    private final MemoryDreamingService dreamingService;
    private final UserMemoryNoteMapper noteMapper;
    private final AppleMemoryProperties props;
    @Qualifier("dreamingExecutor")
    private final Executor dreamingExecutor;

    /**
     * 预约防抖做梦：覆盖写入执行时间戳，连续写入自动顺延（默认静默 5 分钟）
     */
    public void scheduleDebouncedDream(Long userId) {
        long executeAt = System.currentTimeMillis() + props.getDebounceSeconds() * 1000L;
        debounceQueue().add(executeAt, String.valueOf(userId));
    }

    /**
     * 异步入队
     */
    public void triggerImmediateDream(Long userId) {
        debounceQueue().add(System.currentTimeMillis(), String.valueOf(userId));
    }

    public void submitExplicitAsyncDream(Long userId) {
        dreamingExecutor.execute(() -> executeWithLock(userId, "EXPLICIT_SYNC", 3L));
    }

    public void runWithUserLockOrThrow(Long userId, Runnable action) {
        RLock lock = redissonClient.getLock(FeishuRedisKey.LTM_DREAM_LOCK.key(String.valueOf(userId)));
        boolean acquired = false;
        try {
            try {
                acquired = lock.tryLock(3, 30, TimeUnit.SECONDS);
            } catch (RedisException redisEx) {
                // Redis 不可用时后台做梦也会跳过，降级直接执行 DB 删除
                log.warn("[Dreaming] Redis 不可用，/forget 降级无锁执行 userId={}: {}", userId, redisEx.getMessage());
                action.run();
                return;
            }
            if (!acquired) {
                throw new IllegalStateException("记忆后台整理进行中，请几秒后再试");
            }
            action.run();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("操作被中断，请重试");
        } finally {
            if (acquired && lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    /** 清理用户待做梦防抖任务（用于 /forget 一键遗忘） */
    public void cancelPendingDream(Long userId) {
        try {
            debounceQueue().remove(String.valueOf(userId));
        } catch (Exception e) {
            log.warn("[Dreaming] 移除用户防抖任务失败 userId={}: {}", userId, e.getMessage());
        }
    }

    @Scheduled(fixedDelay = 10_000L)
    public void pollDueDreamTasks() {
        if (!props.isEnabled()) {
            return;
        }
        try {
            long now = System.currentTimeMillis();
            Collection<String> dueUsers = debounceQueue().valueRange(0, true,
                    now, true, 0, 50);
            if (dueUsers == null || dueUsers.isEmpty()) {
                return;
            }
            for (String dueUser : dueUsers) {
                Long userId = Long.parseLong(dueUser);
                dreamingExecutor.execute(() -> executeWithLock(userId, "DEBOUNCE_ASYNC", 0L));
            }
        } catch (Exception e) {
            log.warn("[Dreaming] 轮询防抖队列异常（Redis 不可用时由兜底扫描恢复）: {}", e.getMessage());
        }
    }

    /**
     * 防止未消化笔记永久停留
     */
    @Scheduled(fixedDelay = 3_600_000L)
    public void scanOrphanedUnprocessedNotes() {
        if (!props.isEnabled()) {
            return;
        }
        List<Long> userIds = noteMapper.selectUsersWithStaleUnprocessed(
                LocalDateTime.now().minusMinutes(15), 100);
        for (Long userId : userIds) {
            dreamingExecutor.execute(() -> executeWithLock(userId, "FALLBACK_SCAN", 0L));
        }
    }


    private void executeWithLock(Long userId, String triggerType,
                                 long lockWaitSeconds) {
        RLock lock = redissonClient.getLock(FeishuRedisKey.LTM_DREAM_LOCK.key(String.valueOf(userId)));
        boolean acquired = false;
        try {
            acquired = lock.tryLock(lockWaitSeconds, 60, TimeUnit.SECONDS);
            if (!acquired) {
                if ("EXPLICIT_SYNC" .equals(triggerType)) {
                    // /pref 恰逢后台正在整理时补入防抖队列，确保新笔记不丢失
                    safeScheduleRetry(userId, 5_000L);
                }
                log.info("[Dreaming] userId={} 正在整理中，跳过重复触发 trigger={}", userId, triggerType);
                return;
            }
            long roundStartMs = System.currentTimeMillis();
            MemoryDreamingService.ConsolidateOutcome outcome =
                    dreamingService.consolidateUserMemory(userId, triggerType);
            cleanupDebounceQueueAfterRound(userId, roundStartMs, outcome.hasMorePending());
        } catch (RedisException redisEx) {
            // Redis 自身不可用时不回写防抖队列，由每小时 MySQL 兜底任务自动补偿
            log.warn("[Dreaming] Redis 不可用，跳过本次 userId={} 调度等待兜底: {}", userId, redisEx.getMessage());
        } catch (Exception e) {
            log.error("[Dreaming] userId={} 执行异常，60秒后退避重试", userId, e);
            safeScheduleRetry(userId, 60_000L);
        } finally {
            if (acquired && lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    private void cleanupDebounceQueueAfterRound(Long userId, long roundStartMs,
                                                boolean hasMorePending) {
        if (hasMorePending) {
            // 单批上限 50 条未清完，立即续排下一批，避免干等 1 小时兜底任务
            safeScheduleRetry(userId, 0L);
            return;
        }
        String member = String.valueOf(userId);
        RScoredSortedSet<String> queue = debounceQueue();
        Double scheduledAt = queue.getScore(member);
        if (scheduledAt == null || scheduledAt <= roundStartMs) {
            queue.remove(member);
            // 极端竞态兜底：仅当 DB 仍有未消费笔记时才补回防抖队列，避免无待处理笔记时无限自调度
            if (noteMapper.countUnprocessedByUserId(userId) > 0) {
                safeScheduleRetry(userId, props.getDebounceSeconds() * 1000L);
            }
        }

    }

    private void safeScheduleRetry(Long userId, long delayMs) {
        try {
            debounceQueue().add(System.currentTimeMillis() + delayMs, String.valueOf(userId));
        } catch (Exception retryEx) {
            log.warn("[Dreaming] userId={} 重入防抖队列失败，将由兜底扫描恢复: {}", userId, retryEx.getMessage());
        }
    }

    private RScoredSortedSet<String> debounceQueue() {
        return redissonClient.getScoredSortedSet(
                FeishuRedisKey.LTM_DREAM_DEBOUNCE.getPrefix(), StringCodec.INSTANCE);
    }
}